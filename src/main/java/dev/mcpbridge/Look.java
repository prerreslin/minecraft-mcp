package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import net.minecraft.client.Camera;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.common.MinecraftForge;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.List;

/** Client only: renders the real world off screen with its own camera. Never load this class on a dedicated server. */
final class Look {
    private static final int MAX_SIZE = 1600, MAX_SIDE_BLOCKS = 256;
    private static final double OVERLAY_RANGE = 24;
    private static boolean rendering;

    static {
        MinecraftForge.EVENT_BUS.addListener((ViewportEvent.RenderFog e) -> {
            if (!rendering) return;
            e.setNearPlaneDistance(100_000);
            e.setFarPlaneDistance(200_000);
            e.setCanceled(true); // Forge applies the distances only to a cancelled event
        });
        Scene.invisible = Look::drawsNothing;
    }

    record Result(String text, byte[] png) {}

    static void init() {
        // Runs the static block, so walk also learns about empty models.
    }

    record Frame(BufferedImage picture, String text, List<Shot> shots, JsonObject camera) {}

    record Paused(boolean onLostFocus, boolean menu) {}

    /** A paused singleplayer game runs no ticks. */
    static Paused unpause() {
        return submit(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            Paused old = new Paused(mc.options.pauseOnLostFocus, screen != null && screen.isPauseScreen());
            mc.options.pauseOnLostFocus = false;
            if (old.menu()) mc.setScreen(null);
            return old;
        });
    }

    /** The player who paused gets the pause menu back, not a game running on unattended. */
    static void restorePause(Paused old) {
        submit(() -> {
            Minecraft mc = Minecraft.getInstance();
            mc.options.pauseOnLostFocus = old.onLostFocus();
            if (old.menu() && mc.level != null && mc.screen == null) mc.pauseGame(false);
            return null;
        });
    }

    private static boolean unseen(BlockState s) {
        return s.isAir() || drawsNothing(s);
    }

    private static boolean drawsNothing(BlockState s) {
        if (!s.getFluidState().isEmpty()) return false;
        if (s.getRenderShape() == RenderShape.INVISIBLE) return true;
        if (s.getRenderShape() != RenderShape.MODEL) return false;
        var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(s);
        RandomSource random = RandomSource.create(0);
        for (Direction d : Direction.values()) if (!model.getQuads(s, d, random).isEmpty()) return false;
        return model.getQuads(s, null, random).isEmpty();
    }

    /** One camera and its picture. */
    static final class Shot {
        Vec3 eye;
        float yaw, pitch;
        int w, h;
        boolean ortho, detached, bright;
        Matrix4f projection, cull;
        final Matrix4f viewProjection = new Matrix4f();
        BufferedImage image;
        float[] depth; // bottom row first, as GL gives it
        AABB box; // overlay limit for a cut

        /** World point under a pixel, or null for sky. */
        Vec3 unproject(int px, int py) {
            float d = depth[(h - 1 - py) * w + px];
            if (d >= 1) return null;
            Vector4f v = new Vector4f((px + .5f) / w * 2 - 1, 1 - (py + .5f) / h * 2, d * 2 - 1, 1);
            viewProjection.invert(new Matrix4f()).transform(v);
            return eye.add(v.x / v.w, v.y / v.w, v.z / v.w);
        }

        Vector4f clip(Vec3 p) {
            return viewProjection.transform(new Vector4f((float) (p.x - eye.x), (float) (p.y - eye.y), (float) (p.z - eye.z), 1));
        }

        int[] screen(Vector4f c) {
            return new int[]{Math.round((c.x / c.w + 1) / 2 * w), Math.round((1 - c.y / c.w) / 2 * h)};
        }

        /** Line between world points, cut at the near and far planes. */
        void line(Graphics2D g, Vec3 a, Vec3 b) {
            Vector4f p = clip(a), q = clip(b);
            for (int sign = -1; sign <= 1; sign += 2) {
                float dp = p.w - sign * p.z, dq = q.w - sign * q.z; // >= 0 is inside
                if (dp < 0 && dq < 0) return;
                if (dp < 0) p.lerp(q, dp / (dp - dq));
                else if (dq < 0) q.lerp(p, dq / (dq - dp));
            }
            if (p.w <= 0 || q.w <= 0) return;
            int[] s = screen(p), t = screen(q);
            g.drawLine(s[0], s[1], t[0], t[1]);
        }

        void box(Graphics2D g, AABB b) {
            for (int i = 0; i < 8; i++)
                for (int bit = 1; bit < 8; bit <<= 1)
                    if ((i & bit) == 0) line(g, corner(b, i), corner(b, i | bit));
        }

        private static Vec3 corner(AABB b, int i) {
            return new Vec3((i & 1) == 0 ? b.minX : b.maxX, (i & 2) == 0 ? b.minY : b.maxY, (i & 4) == 0 ? b.minZ : b.maxZ);
        }

        void label(Graphics2D g, Vec3 p, String text) {
            Vector4f c = clip(p);
            if (c.w <= 0 || c.z < -c.w || c.z > c.w) return;
            int[] s = screen(c);
            text(g, text, s[0], s[1]);
        }
    }

    private static void text(Graphics2D g, String s, int x, int y) {
        Color color = g.getColor();
        g.setColor(Color.BLACK);
        g.drawString(s, x + 1, y + 1);
        g.setColor(color);
        g.drawString(s, x, y);
    }

    /** Runs on the render thread and waits. */
    static <T> T submit(java.util.function.Supplier<T> task) {
        try {
            return Minecraft.getInstance().submit(task).get(45, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            McpBridge.LOG.error("Client task failed", c);
            throw new IllegalArgumentException(c.getMessage() != null ? c.getMessage() : c.toString());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt(); // the world is closing
            throw new IllegalArgumentException("Client did not answer in time: " + e);
        }
    }

    static Result run(JsonObject a, List<Scene.Thing> things) {
        Frame f = frame(a, things, false);
        return new Result(f.text(), Sheet.png(f.picture()));
    }

    /** stable: for regression pictures, without what changes by itself (clouds, sky, the player, darkness by default). */
    static Frame frame(JsonObject a, List<Scene.Thing> things, boolean stable) {
        return submit(() -> {
            var clouds = Minecraft.getInstance().options.cloudStatus();
            CloudStatus old = clouds.get();
            try {
                if (stable) clouds.set(CloudStatus.OFF);
                return onRenderThread(a, things, stable);
            } finally {
                clouds.set(old);
            }
        });
    }

    private static Frame onRenderThread(JsonObject a, List<Scene.Thing> things, boolean stable) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) throw new IllegalArgumentException("The client is not in a world");
        if (Minecraft.useShaderTransparency()) throw new IllegalArgumentException("look needs graphics Fancy or Fast, not Fabulous");
        String mode = a.has("mode") ? a.get("mode").getAsString() : "eye";
        boolean solid = a.has("solid") && a.get("solid").getAsBoolean();
        boolean bright = a.has("bright") ? a.get("bright").getAsBoolean() : mode.equals("cut");
        int size = a.has("size") ? Math.max(128, Math.min(MAX_SIZE, a.get("size").getAsInt())) : 640;
        StringBuilder text = new StringBuilder();
        BufferedImage picture;
        Shot main = null;
        List<Shot> shots = new ArrayList<>();
        JsonObject camera = new JsonObject();
        camera.addProperty("mode", mode);
        camera.addProperty("size", size);
        camera.addProperty("bright", bright);
        camera.addProperty("solid", solid);
        if (mode.equals("cut")) {
            main = cut(a, size, text);
            main.bright = bright;
            if (stable) main.detached = false;
            for (String key : new String[]{"x1", "y1", "z1", "x2", "y2", "z2"}) camera.add(key, a.get(key));
            camera.addProperty("from", a.has("from") ? a.get("from").getAsString() : "s");
            shots.add(main);
            render(main);
            background(main);
            picture = main.image;
            Graphics2D g = graphics(picture);
            sectionFill(main, g);
            if (solid) overlay(main, g, things);
            ruler(main, g);
            g.dispose();
        } else if (mode.equals("eye") || mode.equals("pano")) {
            Vec3 own = mc.player.getEyePosition(1);
            Vec3 eye = a.has("pos") ? vec(a, "pos") : own;
            float yaw = a.has("yaw") ? a.get("yaw").getAsFloat() : mc.player.getYRot();
            float pitch = a.has("pitch") ? a.get("pitch").getAsFloat() : mode.equals("pano") ? 0 : mc.player.getXRot();
            if (a.has("at")) {
                Vec3 d = vec(a, "at").subtract(eye);
                yaw = (float) Math.toDegrees(Math.atan2(-d.x, d.z));
                pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.hypot(d.x, d.z)));
            }
            float fov = a.has("fov") ? Math.max(10, Math.min(140, a.get("fov").getAsFloat())) : 70;
            boolean pano = mode.equals("pano");
            JsonArray pos = new JsonArray();
            pos.add(eye.x);
            pos.add(eye.y);
            pos.add(eye.z);
            camera.add("pos", pos);
            camera.addProperty("yaw", yaw);
            camera.addProperty("pitch", pitch);
            camera.addProperty("fov", fov);
            int w = pano ? size / 2 : size, h = w * 9 / 16;
            picture = new BufferedImage(pano ? w * 2 : w, pano ? h * 2 : h, BufferedImage.TYPE_INT_RGB);
            Graphics2D sheet = picture.createGraphics();
            for (int i = 0; i < (pano ? 4 : 1); i++) {
                Shot s = new Shot();
                s.eye = eye;
                s.yaw = pano ? new float[]{0, 90, 180, -90}[i] : yaw;
                s.pitch = pitch;
                s.w = w;
                s.h = h;
                s.bright = bright;
                s.detached = !stable && eye.distanceToSqr(own) > .25;
                float far = mc.gameRenderer.getDepthFar();
                s.projection = new Matrix4f().setPerspective((float) Math.toRadians(fov), (float) w / h, .05f, far);
                s.cull = new Matrix4f().setPerspective((float) Math.toRadians(Math.max(fov, 70)), (float) w / h, .05f, far);
                render(s);
                shots.add(s);
                if (stable) background(s);
                Graphics2D g = graphics(s.image);
                if (solid) overlay(s, g, things);
                if (pano) {
                    g.setColor(Color.WHITE);
                    text(g, "yaw " + (int) s.yaw + " " + new String[]{"south +z", "west -x", "north -z", "east +x"}[i], 6, 16);
                }
                g.dispose();
                sheet.drawImage(s.image, (i % 2) * w, (i / 2) * h, null);
                if (i == 0) main = s;
            }
            sheet.dispose();
            text.append(mode).append(" from ").append(Walk.fmt(eye)).append(pano ? "" : " yaw " + Walk.fmt(yaw) + " pitch " + Walk.fmt(pitch))
                    .append(", fov ").append(Walk.fmt(fov)).append(bright ? ", full bright" : "");
        } else throw new IllegalArgumentException("Unknown mode: " + mode);
        if (solid) text.append("\noverlay: red = invisible collision, green = climbable, yellow = interaction, cyan = player");
        if (mode.equals("cut")) {
            for (String x : new String[]{"x1", "x2"})
                for (String z : new String[]{"z1", "z2"}) outside(a.get(x).getAsDouble(), a.get(z).getAsDouble(), text);
        } else {
            outside(main.eye.x, main.eye.z, text);
            if (a.has("at")) outside(vec(a, "at").x, vec(a, "at").z, text);
        }
        if (!stable) points(a, main, things, picture, text);
        return new Frame(picture, text.toString(), shots, camera);
    }

    /** The client only holds and draws the chunks around the player, wherever the camera is. */
    private static void outside(double x, double z, StringBuilder text) {
        Minecraft mc = Minecraft.getInstance();
        int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4, distance = mc.options.getEffectiveRenderDistance();
        if (mc.level.getChunkSource().hasChunk(cx, cz)
                && Math.max(Math.abs(cx - mc.player.chunkPosition().x), Math.abs(cz - mc.player.chunkPosition().z)) <= distance) return;
        String warning = "\nWARNING: part of the view is outside the " + distance + " chunks drawn around the player, what is missing there may still exist";
        if (text.indexOf(warning) < 0) text.append(warning);
    }

    private static Vec3 vec(JsonObject a, String key) {
        JsonArray p = a.getAsJsonArray(key);
        return new Vec3(p.get(0).getAsDouble(), p.get(1).getAsDouble(), p.get(2).getAsDouble());
    }

    /** Orthographic camera on the near face of the box. */
    private static Shot cut(JsonObject a, int size, StringBuilder text) {
        int[] c = new int[6];
        String[] keys = {"x1", "y1", "z1", "x2", "y2", "z2"};
        for (int i = 0; i < 6; i++) c[i] = Tools.coord(Tools.required(a, keys[i]), "xyz".charAt(i % 3));
        AABB box = new AABB(Math.min(c[0], c[3]), Math.min(c[1], c[4]), Math.min(c[2], c[5]),
                Math.max(c[0], c[3]) + 1, Math.max(c[1], c[4]) + 1, Math.max(c[2], c[5]) + 1);
        double dx = box.getXsize(), dy = box.getYsize(), dz = box.getZsize();
        if (Math.max(dx, Math.max(dy, dz)) > MAX_SIDE_BLOCKS) throw new IllegalArgumentException("Box side max is " + MAX_SIDE_BLOCKS);
        String from = a.has("from") ? a.get("from").getAsString() : "s";
        Vec3 mid = box.getCenter();
        Shot s = new Shot();
        s.ortho = s.detached = true;
        s.box = box;
        double wide, high, deep;
        switch (from) {
            case "n" -> { s.yaw = 0; s.eye = new Vec3(mid.x, mid.y, box.minZ); wide = dx; high = dy; deep = dz; }
            case "s" -> { s.yaw = 180; s.eye = new Vec3(mid.x, mid.y, box.maxZ); wide = dx; high = dy; deep = dz; }
            case "w" -> { s.yaw = -90; s.eye = new Vec3(box.minX, mid.y, mid.z); wide = dz; high = dy; deep = dx; }
            case "e" -> { s.yaw = 90; s.eye = new Vec3(box.maxX, mid.y, mid.z); wide = dz; high = dy; deep = dx; }
            case "top" -> { s.yaw = 180; s.pitch = 90; s.eye = new Vec3(mid.x, box.maxY, mid.z); wide = dx; high = dz; deep = dy; }
            default -> throw new IllegalArgumentException("from must be n, e, s, w or top");
        }
        double scale = size / Math.max(wide, high);
        s.w = Math.max(64, (int) Math.round(wide * scale));
        s.h = Math.max(64, (int) Math.round(high * scale));
        float hw = (float) wide / 2, hh = (float) high / 2;
        s.projection = new Matrix4f().setOrtho(-hw, hw, -hh, hh, 0, (float) deep);
        // Wider than the picture: vanilla loops forever if the cube around the camera does not fit in the frustum.
        float cw = Math.max(hw, 40), ch = Math.max(hh, 40);
        s.cull = new Matrix4f().setOrtho(-cw, cw, -ch, ch, -64, (float) deep + 64);
        text.append("cut ").append(Walk.fmt(box.minX)).append(' ').append(Walk.fmt(box.minY)).append(' ').append(Walk.fmt(box.minZ))
                .append(" .. ").append(Walk.fmt(box.maxX - 1)).append(' ').append(Walk.fmt(box.maxY - 1)).append(' ').append(Walk.fmt(box.maxZ - 1))
                .append(" from ").append(from).append(", ").append(Walk.fmt(Math.round(scale))).append(" px per block");
        return s;
    }

    // ---- rendering

    /** By type, not by name: names differ between dev and production. */
    static List<Field> fields(Class<?> owner, Class<?> type) {
        List<Field> out = new ArrayList<>();
        for (Field f : owner.getDeclaredFields())
            if (f.getType() == type && !Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true);
                out.add(f);
            }
        return out;
    }

    private static final class OwnCamera extends Camera {
        OwnCamera(Shot s) {
            Minecraft mc = Minecraft.getInstance();
            setup(mc.level, mc.player, s.detached, false, mc.getFrameTime());
            setRotation(s.yaw, s.pitch);
            setPosition(s.eye);
        }
    }

    private static void render(Shot s) {
        Minecraft mc = Minecraft.getInstance();
        LevelRenderer levels = mc.levelRenderer;
        TextureTarget target = new TextureTarget(s.w, s.h, true, Minecraft.ON_OSX);
        RenderTarget oldMain = mc.getMainRenderTarget();
        Matrix4f oldProjection = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting oldSorting = RenderSystem.getVertexSorting();
        boolean oldCull = mc.smartCull;
        Field mainField = fields(Minecraft.class, RenderTarget.class).get(0);
        Map<Field, Object> extra = new HashMap<>(); // outline and transparency buffers are window sized
        LightTexture lightmap = mc.gameRenderer.lightTexture();
        DynamicTexture lightTexture = null;
        int[] oldLight = null;
        PoseStack modelView = RenderSystem.getModelViewStack();
        modelView.pushPose();
        try {
            modelView.setIdentity();
            RenderSystem.applyModelViewMatrix();
            for (Field f : fields(LevelRenderer.class, RenderTarget.class)) {
                extra.put(f, f.get(levels));
                f.set(levels, null);
            }
            mainField.set(mc, target);
            mc.smartCull = false;
            rendering = true;
            lightmap.updateLightTexture(mc.getFrameTime());
            if (s.bright) {
                lightTexture = (DynamicTexture) fields(LightTexture.class, DynamicTexture.class).get(0).get(lightmap);
                NativeImage light = lightTexture.getPixels();
                oldLight = new int[light.getWidth() * light.getHeight()];
                for (int y = 0; y < light.getHeight(); y++)
                    for (int x = 0; x < light.getWidth(); x++) {
                        oldLight[y * light.getWidth() + x] = light.getPixelRGBA(x, y);
                        light.setPixelRGBA(x, y, -1);
                    }
                lightTexture.upload();
            }
            Camera camera = new OwnCamera(s);
            PoseStack pose = new PoseStack();
            pose.mulPose(Axis.XP.rotationDegrees(s.pitch));
            pose.mulPose(Axis.YP.rotationDegrees(s.yaw + 180));
            s.viewProjection.set(s.projection).mul(pose.last().pose());
            RenderSystem.setProjectionMatrix(s.projection, s.ortho ? VertexSorting.ORTHOGRAPHIC_Z : VertexSorting.DISTANCE_TO_ORIGIN);
            RenderSystem.setInverseViewRotationMatrix(new Matrix3f(pose.last().normal()).invert());
            levels.needsUpdate();
            long end = System.currentTimeMillis() + 6000;
            // Sections compile in the background: draw until the queue stays empty.
            for (int frame = 0, calm = 0; frame < 200 && calm < 4 && System.currentTimeMillis() < end; frame++) {
                target.bindWrite(true);
                levels.prepareCullFrustum(pose, s.eye, s.cull);
                levels.renderLevel(pose, mc.getFrameTime(), System.nanoTime() + 50_000_000, false, camera, mc.gameRenderer, lightmap, s.projection);
                mc.renderBuffers().bufferSource().endBatch();
                calm = frame >= 3 && levels.hasRenderedAllChunks() ? calm + 1 : 0;
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            target.bindWrite(true);
            java.nio.FloatBuffer depth = org.lwjgl.BufferUtils.createFloatBuffer(s.w * s.h);
            GL11.glReadPixels(0, 0, s.w, s.h, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, depth);
            s.depth = new float[s.w * s.h];
            depth.get(s.depth);
            try (NativeImage shot = Screenshot.takeScreenshot(target)) {
                s.image = new BufferedImage(s.w, s.h, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < s.h; y++)
                    for (int x = 0; x < s.w; x++) {
                        int p = shot.getPixelRGBA(x, y); // ABGR
                        s.image.setRGB(x, y, (p & 0xFF) << 16 | (p & 0xFF00) | (p >> 16 & 0xFF));
                    }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        } finally {
            rendering = false;
            mc.smartCull = oldCull;
            try {
                mainField.set(mc, oldMain);
                for (var f : extra.entrySet()) f.getKey().set(levels, f.getValue());
            } catch (IllegalAccessException e) {
                McpBridge.LOG.error("look could not restore the renderer", e);
            }
            if (oldLight != null) {
                NativeImage light = lightTexture.getPixels();
                for (int i = 0; i < oldLight.length; i++) light.setPixelRGBA(i % light.getWidth(), i / light.getWidth(), oldLight[i]);
                lightTexture.upload();
            }
            modelView.popPose();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(oldProjection, oldSorting);
            levels.needsUpdate();
            target.destroyBuffers();
            oldMain.bindWrite(true);
        }
    }

    // ---- drawing on top

    private static Graphics2D graphics(BufferedImage image) {
        Graphics2D g = image.createGraphics();
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        g.setStroke(new BasicStroke(1.5f));
        return g;
    }

    /** A cut has no sky: pixels with nothing behind them get a plain dark color. */
    private static void background(Shot s) {
        for (int y = 0; y < s.h; y++)
            for (int x = 0; x < s.w; x++)
                if (s.depth[(s.h - 1 - y) * s.w + x] >= 1) s.image.setRGB(x, y, 0x1C1C24);
    }

    /** Solid blocks sliced by the near plane have no face to draw there, so they are filled with their map color. */
    private static void sectionFill(Shot s, Graphics2D g) {
        Minecraft mc = Minecraft.getInstance();
        Direction in = s.pitch == 90 ? Direction.DOWN : Direction.fromYRot(s.yaw);
        AABB slice = s.box;
        switch (in) {
            case SOUTH -> slice = slice.setMaxZ(slice.minZ + 1);
            case NORTH -> slice = slice.setMinZ(slice.maxZ - 1);
            case EAST -> slice = slice.setMaxX(slice.minX + 1);
            case WEST -> slice = slice.setMinX(slice.maxX - 1);
            default -> slice = slice.setMinY(slice.maxY - 1);
        }
        for (BlockPos p : BlockPos.betweenClosed((int) slice.minX, (int) slice.minY, (int) slice.minZ, (int) slice.maxX - 1, (int) slice.maxY - 1, (int) slice.maxZ - 1)) {
            BlockPos before = p.relative(in.getOpposite());
            BlockState state = mc.level.getBlockState(p);
            if (!state.isSolidRender(mc.level, p) || !mc.level.getBlockState(before).isSolidRender(mc.level, before)) continue;
            Vec3 c = Vec3.atCenterOf(p).subtract(in.getStepX() * .499, in.getStepY() * .499, in.getStepZ() * .499);
            Vec3 u = in.getAxis() == Direction.Axis.X ? new Vec3(0, 0, .5) : new Vec3(.5, 0, 0);
            Vec3 v = in.getAxis() == Direction.Axis.Y ? new Vec3(0, 0, .5) : new Vec3(0, .5, 0);
            Polygon poly = new Polygon();
            for (Vec3 corner : new Vec3[]{c.add(u).add(v), c.add(u).subtract(v), c.subtract(u).subtract(v), c.subtract(u).add(v)}) {
                int[] xy = s.screen(s.clip(corner));
                poly.addPoint(xy[0], xy[1]);
            }
            Color map = new Color(state.getMapColor(mc.level, p).col);
            g.setColor(map.darker().darker());
            g.fillPolygon(poly);
            g.setColor(map.darker());
            g.drawPolygon(poly);
        }
    }

    private static void overlay(Shot s, Graphics2D g, List<Scene.Thing> things) {
        Minecraft mc = Minecraft.getInstance();
        AABB area = s.box != null ? s.box : AABB.ofSize(s.eye, 2 * OVERLAY_RANGE, 2 * OVERLAY_RANGE, 2 * OVERLAY_RANGE);
        if (area.getXsize() * area.getYsize() * area.getZsize() > 500_000) return;
        for (BlockPos p : BlockPos.betweenClosed((int) Math.floor(area.minX), (int) Math.floor(area.minY), (int) Math.floor(area.minZ),
                (int) Math.ceil(area.maxX) - 1, (int) Math.ceil(area.maxY) - 1, (int) Math.ceil(area.maxZ) - 1)) {
            BlockState state = mc.level.getBlockState(p);
            if (state.isAir()) continue;
            boolean climb = state.is(BlockTags.CLIMBABLE);
            VoxelShape shape = climb ? state.getShape(mc.level, p) : state.getCollisionShape(mc.level, p);
            if (shape.isEmpty() || !climb && !drawsNothing(state)) continue;
            g.setColor(climb ? Color.GREEN : new Color(255, 60, 60, 150));
            for (AABB b : shape.toAabbs()) s.box(g, b.move(p));
        }
        for (Scene.Thing t : things) {
            if (!t.interaction() || !t.box().intersects(area)) continue;
            g.setColor(Color.YELLOW);
            s.box(g, t.box());
            s.label(g, t.box().getCenter(), !t.name().isEmpty() ? t.name() : t.zid() != null ? "zid " + t.zid() : t.tags());
        }
        g.setColor(Color.CYAN);
        for (var player : mc.level.players())
            if ((s.detached || player != mc.player) && player.getBoundingBox().intersects(area)) {
                s.box(g, player.getBoundingBox());
                s.label(g, player.position().add(0, player.getBbHeight() + .2, 0), player.getGameProfile().getName());
            }
    }

    /** Numbers of the two in-plane axes along the top and left edges of a cut. */
    private static void ruler(Shot s, Graphics2D g) {
        AABB b = s.box;
        int axisU = Math.abs(s.yaw) == 90 && s.pitch == 0 ? 2 : 0, axisV = s.pitch == 90 ? 2 : 1;
        double[] lo = {b.minX, b.minY, b.minZ}, hi = {b.maxX, b.maxY, b.maxZ};
        double pixels = s.w / (hi[axisU] - lo[axisU]);
        int step = pixels >= 28 ? 1 : pixels >= 14 ? 2 : pixels >= 6 ? 5 : 10;
        g.setColor(new Color(0, 0, 0, 150));
        g.fillRect(0, 0, s.w, 18);
        g.fillRect(0, 18, 32, s.h - 18);
        g.setColor(Color.WHITE);
        for (int axis : new int[]{axisU, axisV})
            for (int i = (int) lo[axis]; i < hi[axis]; i++) {
                if (Math.floorMod(i, step) != 0) continue;
                int[] mid = onAxis(s, axis, i + .5), edge = onAxis(s, axis, i);
                if (axis == axisU) {
                    if (mid[0] > 36) text(g, Integer.toString(i), mid[0] - 10, 13);
                    g.drawLine(edge[0], 18, edge[0], 23);
                } else if (mid[1] > 24) {
                    text(g, Integer.toString(i), 2, mid[1] + 4);
                    g.drawLine(32, edge[1], 37, edge[1]);
                }
            }
        g.setColor(Color.ORANGE);
        text(g, "xyz".charAt(axisU) + "/" + "xyz".charAt(axisV), 2, 13);
    }

    private static int[] onAxis(Shot s, int axis, double value) {
        double[] p = {s.eye.x, s.eye.y, s.eye.z};
        p[axis] = value;
        return s.screen(s.clip(new Vec3(p[0], p[1], p[2])));
    }

    /** What is under the asked pixels. */
    private static void points(JsonObject a, Shot s, List<Scene.Thing> things, BufferedImage picture, StringBuilder text) {
        List<int[]> pixels = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (a.has("points"))
            for (JsonElement e : a.getAsJsonArray("points")) {
                if (pixels.size() >= 20) break;
                pixels.add(new int[]{e.getAsJsonArray().get(0).getAsInt(), e.getAsJsonArray().get(1).getAsInt()});
                names.add("p" + pixels.size());
            }
        int n = a.has("grid") ? Math.max(0, Math.min(6, a.get("grid").getAsInt())) : 0;
        for (int row = 0; row < n; row++)
            for (int col = 0; col < n; col++) {
                pixels.add(new int[]{(2 * col + 1) * s.w / (2 * n), (2 * row + 1) * s.h / (2 * n)});
                names.add((char) ('A' + col) + "" + (row + 1));
            }
        if (pixels.isEmpty()) return;
        if (picture.getWidth() != s.w) text.append("\npoints refer to the top left frame (yaw 0)");
        Graphics2D g = graphics(picture);
        Minecraft mc = Minecraft.getInstance();
        for (int i = 0; i < pixels.size(); i++) {
            int x = pixels.get(i)[0], y = pixels.get(i)[1];
            text.append('\n').append(names.get(i)).append(" (").append(x).append(',').append(y).append("): ");
            if (x < 0 || y < 0 || x >= s.w || y >= s.h) {
                text.append("outside the picture");
                continue;
            }
            g.setColor(Color.MAGENTA);
            g.fillOval(x - 3, y - 3, 6, 6);
            g.setColor(Color.WHITE);
            text(g, names.get(i), x + 4, y - 4);
            Vec3 p = s.unproject(x, y);
            if (p == null) {
                text.append("sky / nothing");
                continue;
            }
            Vec3 from = s.eye, dir;
            if (s.ortho) { // parallel rays
                dir = Vec3.directionFromRotation(s.pitch, s.yaw);
                from = p.subtract(dir.scale(p.subtract(s.eye).dot(dir)));
            } else dir = p.subtract(from).normalize();
            // The block just behind the pixel, else just in front of it; invisible ones are not what one sees.
            BlockPos pos = BlockPos.containing(p.add(dir.scale(.01)));
            if (unseen(mc.level.getBlockState(pos))) pos = BlockPos.containing(p.subtract(dir.scale(.01)));
            BlockState state = mc.level.getBlockState(pos);
            text.append(Walk.fmt(from.distanceTo(p))).append(" m, at ").append(Walk.fmt(p)).append(", ")
                    .append(unseen(state) ? "entity surface (no visible block)" : "block " + Walk.id(state) + " " + pos.toShortString());
            Scene.Thing near = null;
            double best = 1.5;
            for (Scene.Thing t : things) {
                double d = t.interaction() ? Math.sqrt(t.box().distanceToSqr(p)) : p.distanceTo(t.pos());
                if (d < best) {
                    best = d;
                    near = t;
                }
            }
            if (near != null) text.append("; near ").append(near.describe()).append(" (").append(Walk.fmt(best)).append(")");
        }
        g.dispose();
    }
}
