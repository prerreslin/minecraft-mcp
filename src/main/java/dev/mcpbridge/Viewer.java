package dev.mcpbridge;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/** Snapshot of a box, drawn by casting one ray per pixel against the real block shapes. */
final class Viewer implements BlockGetter {
    private static final int SKY = 0x20242C;
    private static final int MAX_SCALE = 32;
    private static final int ERROR = 0xFF00FF;

    /** FlowingFluid.getShape caches in a plain IdentityHashMap, which is not safe from parallel threads. */
    private static final class Ray extends ClipContext {
        Ray(Vec3 from, Vec3 to) {
            super(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, null);
        }

        @Override
        public VoxelShape getFluidShape(FluidState state, BlockGetter level, BlockPos pos) {
            return state.isEmpty() ? Shapes.empty() : Shapes.box(0, 0, 0, 1, state.getOwnHeight(), 1);
        }
    }

    record Picture(byte[] png, String caption) {}

    private final int x1, y1, z1, sx, sy, sz, minY, height;
    private final BlockState[] states;

    /** Call on the server thread. */
    Viewer(ServerLevel level, int x1, int y1, int z1, int x2, int y2, int z2) {
        this.x1 = x1;
        this.y1 = y1;
        this.z1 = z1;
        sx = x2 - x1 + 1;
        sy = y2 - y1 + 1;
        sz = z2 - z1 + 1;
        minY = level.getMinBuildHeight();
        height = level.getHeight();
        states = new BlockState[sx * sy * sz];
        int i = 0;
        for (int x = x1; x <= x2; x++)
            for (int y = y1; y <= y2; y++)
                for (int z = z1; z <= z2; z++) {
                    BlockState s = level.getBlockState(new BlockPos(x, y, z));
                    // Grass outlines are near-full cubes and would hide the ground.
                    boolean grass = s.getBlock() instanceof TallGrassBlock || s.getBlock() instanceof DoublePlantBlock;
                    states[i++] = grass ? Blocks.AIR.defaultBlockState() : s;
                }
    }

    Picture render(String from, int size) {
        double cx = 0, cz = 0; // direction from the box to the camera
        for (char c : (from.equals("top") ? "s" : from).toCharArray()) {
            switch (c) {
                case 'n' -> cz--;
                case 's' -> cz++;
                case 'w' -> cx--;
                case 'e' -> cx++;
                default -> throw new IllegalArgumentException("Unknown side: " + from);
            }
        }
        double len = Math.hypot(cx, cz);
        if (len == 0) throw new IllegalArgumentException("Unknown side: " + from);
        cx /= len;
        cz /= len;
        double pitch = Math.toRadians(from.equals("top") ? 90 : from.length() == 2 ? 35 : 0);
        double sin = Math.sin(pitch), cos = Math.cos(pitch);
        Vec3 forward = new Vec3(-cx * cos, -sin, -cz * cos), right = new Vec3(cz, 0, -cx), up = new Vec3(-cx * sin, cos, -cz * sin);

        double w = Math.abs(right.x) * sx + Math.abs(right.z) * sz;
        double h = Math.abs(up.x) * sx + Math.abs(up.y) * sy + Math.abs(up.z) * sz;
        double scale = Math.min(MAX_SCALE, size / Math.max(w, h));
        int pw = Math.max(1, (int) Math.ceil(w * scale)), ph = Math.max(1, (int) Math.ceil(h * scale));
        Vec3 center = new Vec3(x1 + sx / 2.0, y1 + sy / 2.0, z1 + sz / 2.0);
        // Rays run from just outside the box to just outside the other side: one that starts inside a block reports the wrong face.
        Vec3 back = forward.scale(-(Math.sqrt((double) sx * sx + (double) sy * sy + (double) sz * sz) / 2 + 2));
        AABB bounds = new AABB(x1, y1, z1, x1 + sx, y1 + sy, z1 + sz);
        // Shapes are probed at 0.1% of the ray length, so the start must be further out than that.
        Vec3 nudge = forward.scale(back.length() * 0.005);
        double depth = Math.abs(forward.x) * sx + Math.abs(forward.y) * sy + Math.abs(forward.z) * sz;
        AtomicBoolean failed = new AtomicBoolean();

        BufferedImage img = new BufferedImage(pw, ph, BufferedImage.TYPE_INT_RGB);
        IntStream.range(0, ph).parallel().forEach(py -> {
            for (int px = 0; px < pw; px++) {
                Vec3 p = center.add(right.scale((px + 0.5 - pw / 2.0) / scale)).add(up.scale((ph / 2.0 - py - 0.5) / scale));
                Vec3 start = p.add(back), end = p.subtract(back);
                Optional<Vec3> in = bounds.clip(start, end), out = bounds.clip(end, start);
                if (in.isEmpty() || out.isEmpty()) {
                    img.setRGB(px, py, SKY);
                    continue;
                }
                try {
                    BlockHitResult hit = clip(new Ray(in.get().subtract(nudge), out.get().add(nudge)));
                    img.setRGB(px, py, hit.getType() == HitResult.Type.MISS ? SKY
                            : color(hit, scale, 0.5 + hit.getLocation().subtract(center).dot(forward) / depth));
                } catch (RuntimeException e) {
                    if (!failed.getAndSet(true)) McpBridge.LOG.error("view: a pixel failed", e);
                    img.setRGB(px, py, ERROR);
                }
            }
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(img, "png", out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // Lets the reader turn a world position into a pixel and back.
        String caption = String.format(Locale.ROOT, "from %s, %dx%d px, %.1f px per block; px = %.1f%+.2f*x%+.2f*z, py = %.1f%+.2f*x%+.2f*y%+.2f*z",
                from, pw, ph, scale,
                pw / 2.0 - center.dot(right) * scale, right.x * scale, right.z * scale,
                ph / 2.0 + center.dot(up) * scale, -up.x * scale, -up.y * scale, -up.z * scale)
                + (failed.get() ? "; magenta pixels = a block shape failed (see log)" : "");
        return new Picture(out.toByteArray(), caption);
    }

    /** far: 0 at the near side of the box, 1 at the far side. */
    private int color(BlockHitResult hit, double scale, double far) {
        BlockPos pos = hit.getBlockPos();
        BlockState s = getBlockState(pos);
        int rgb = s.getMapColor(this, pos).col;
        if (s.getLightEmission() > 0 && s.getFluidState().isEmpty()) rgb = 0xFFD860;
        else if (rgb == 0) rgb = 0xBFE3F0; // glass and other blocks without a map color
        Direction.Axis axis = hit.getDirection().getAxis();
        double light = hit.getDirection() == Direction.UP ? 1 : hit.getDirection() == Direction.DOWN ? 0.45 : axis == Direction.Axis.Z ? 0.82 : 0.64;
        light *= 1 - 0.4 * far; // otherwise a doorway looks like the wall around it in a flat view
        // Block edges, so blocks can be counted.
        if (scale >= 8) {
            Vec3 in = hit.getLocation().subtract(pos.getX(), pos.getY(), pos.getZ());
            double line = 0.6 / scale;
            for (Direction.Axis a : Direction.Axis.values())
                if (a != axis && (in.get(a) < line || in.get(a) > 1 - line)) light *= 0.85;
        }
        return (int) ((rgb >> 16 & 255) * light) << 16 | (int) ((rgb >> 8 & 255) * light) << 8 | (int) ((rgb & 255) * light);
    }

    @Override
    public BlockState getBlockState(BlockPos p) {
        int x = p.getX() - x1, y = p.getY() - y1, z = p.getZ() - z1;
        if (x < 0 || y < 0 || z < 0 || x >= sx || y >= sy || z >= sz) return Blocks.AIR.defaultBlockState();
        return states[(x * sy + y) * sz + z];
    }

    @Override
    public FluidState getFluidState(BlockPos p) {
        return getBlockState(p).getFluidState();
    }

    @Override
    public BlockEntity getBlockEntity(BlockPos p) {
        return null;
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public int getMinBuildHeight() {
        return minY;
    }
}
