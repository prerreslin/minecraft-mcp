package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.*;

/** The scene tool: what is around a point, as text. */
final class Around {
    private static final int MAX_RADIUS = 48, BEHIND = 3000, LIMIT = 2500;
    private static final Direction[] SIDES = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
    private static final String[] COMPASS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    private record Seen(String label, Vec3 pos, AABB box, Scene.Thing thing) {}

    private final ServerLevel level;
    private final int x1, y1, z1, x2, y2, z2;
    private final Vec3 eye;
    private final Entity viewer;
    private final Map<BlockPos, VoxelShape> shapes = new HashMap<>();
    private final Set<BlockPos> room = new LinkedHashSet<>();

    private Around(ServerLevel level, Vec3 eye, int radius) {
        this.level = level;
        this.eye = eye;
        BlockPos c = BlockPos.containing(eye);
        x1 = c.getX() - radius;
        x2 = c.getX() + radius;
        z1 = c.getZ() - radius;
        z2 = c.getZ() + radius;
        y1 = Math.max(level.getMinBuildHeight(), c.getY() - Math.min(radius, 10));
        y2 = Math.max(y1, Math.min(level.getMaxBuildHeight() - 1, c.getY() + Math.min(radius, 12)));
        viewer = level.players().isEmpty() ? EntityType.MARKER.create(level) : level.players().get(0);
    }

    static String run(ServerLevel level, JsonObject a) {
        Vec3 eye;
        if (a.has("from")) {
            JsonArray p = a.getAsJsonArray("from");
            eye = new Vec3(p.get(0).getAsDouble(), p.get(1).getAsDouble(), p.get(2).getAsDouble());
            Tools.coord((long) eye.x, 'x');
            Tools.coord((long) eye.y, 'y');
            Tools.coord((long) eye.z, 'z');
        } else {
            List<ServerPlayer> players = level.players();
            if (players.isEmpty()) throw new IllegalArgumentException("Missing argument: from (no player in this dimension)");
            eye = players.get(0).getEyePosition();
        }
        int radius = a.has("radius") ? Math.max(4, Math.min(MAX_RADIUS, a.get("radius").getAsInt())) : 24;
        Around s = new Around(level, eye, radius);
        Tools.requireLoaded(level, s.x1, s.z1, s.x2, s.z2);
        return s.describe();
    }

    // ---- air

    private boolean inside(BlockPos p) {
        return p.getX() >= x1 && p.getX() <= x2 && p.getY() >= y1 && p.getY() <= y2 && p.getZ() >= z1 && p.getZ() <= z2;
    }

    private VoxelShape shape(BlockPos p) {
        return shapes.computeIfAbsent(p.immutable(), k -> level.getBlockState(k).getCollisionShape(level, k));
    }

    private boolean door(BlockPos p) {
        return level.getBlockState(p).getBlock() instanceof DoorBlock;
    }

    /** Air of a room: not a full block, not a door, and not a pane, bars, fence or wall, which leave gaps but do separate. */
    private boolean open(BlockPos p) {
        BlockState s = level.getBlockState(p);
        Block b = s.getBlock();
        if (b instanceof DoorBlock || b instanceof IronBarsBlock || b instanceof FenceBlock || b instanceof WallBlock) return false;
        if (b instanceof FenceGateBlock && !s.getValue(FenceGateBlock.OPEN)) return false;
        return !Block.isShapeFullBlock(shape(p));
    }

    private boolean pass(BlockPos a, Direction d) {
        BlockPos b = a.relative(d);
        return inside(b) && open(b) && !Shapes.mergedFaceOccludes(shape(a), shape(b), d);
    }

    /** At most two blocks across, seen along the moving direction. */
    private boolean narrow(BlockPos p, Direction moving) {
        Direction side = moving.getClockWise();
        int run = 1;
        for (Direction d : new Direction[]{side, side.getOpposite()})
            for (int i = 1; i < 3 && open(p.relative(d, i)); i++) run++;
        return run <= 2;
    }

    /** Air connected to the seeds, not entering 'not'. Stops at max cells. */
    private Set<BlockPos> flood(Collection<BlockPos> seeds, Set<BlockPos> not, int max) {
        Set<BlockPos> out = new LinkedHashSet<>(seeds);
        Deque<BlockPos> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty() && out.size() < max) {
            BlockPos p = queue.poll();
            for (Direction d : Direction.values()) {
                BlockPos q = p.relative(d);
                if (!not.contains(q) && !out.contains(q) && pass(p, d)) {
                    out.add(q);
                    queue.add(q);
                }
            }
        }
        return out;
    }

    private record Opening(Set<BlockPos> cells, Set<BlockPos> behind) {}

    /** Floods the room, stopping where the width changes to or from two blocks; such a place is an exit if nothing leads around it. */
    private List<Opening> rooms(BlockPos start) {
        Deque<BlockPos> queue = new ArrayDeque<>(List.of(start));
        room.add(start);
        List<Opening> exits = new ArrayList<>();
        Set<BlockPos> closed = new HashSet<>();
        while (true) {
            Set<BlockPos> edge = new LinkedHashSet<>();
            while (!queue.isEmpty()) {
                BlockPos p = queue.poll();
                for (Direction d : Direction.values()) {
                    BlockPos q = p.relative(d);
                    if (room.contains(q) || closed.contains(q) || !pass(p, d)) continue;
                    if (d.getAxis().isHorizontal() && narrow(p, d) != narrow(q, d)) edge.add(q.immutable());
                    else {
                        room.add(q.immutable());
                        queue.add(q.immutable());
                    }
                }
            }
            edge.removeAll(room);
            if (edge.isEmpty()) return exits;
            while (!edge.isEmpty()) {
                Set<BlockPos> cells = new LinkedHashSet<>();
                Deque<BlockPos> grow = new ArrayDeque<>(List.of(edge.iterator().next()));
                cells.add(grow.peek());
                edge.remove(grow.peek());
                while (!grow.isEmpty()) {
                    BlockPos p = grow.poll();
                    for (Direction d : Direction.values())
                        if (edge.remove(p.relative(d))) {
                            cells.add(p.relative(d));
                            grow.add(p.relative(d));
                        }
                }
                List<BlockPos> seeds = new ArrayList<>();
                for (BlockPos p : cells)
                    for (Direction d : Direction.values()) {
                        BlockPos q = p.relative(d);
                        if (!cells.contains(q) && !room.contains(q) && pass(p, d)) seeds.add(q);
                    }
                Set<BlockPos> behind = flood(seeds, cells, BEHIND);
                if (behind.size() < 4 || behind.stream().anyMatch(room::contains)) {
                    for (BlockPos p : cells)
                        if (room.add(p)) queue.add(p);
                } else {
                    closed.addAll(cells);
                    exits.add(new Opening(cells, behind));
                }
            }
        }
    }

    // ---- words

    private String where(Vec3 p) {
        double dx = p.x - eye.x, dy = p.y - eye.y, dz = p.z - eye.z, flat = Math.hypot(dx, dz);
        long up = Math.round(Math.toDegrees(Math.atan2(dy, flat)));
        String way = flat < .7 ? (dy > 0 ? "above" : "below")
                : COMPASS[(int) Math.round(Math.toDegrees(Math.atan2(dx, -dz)) / 45) & 7] + (Math.abs(up) < 10 ? "" : (up > 0 ? " up " : " down ") + Math.abs(up));
        return way + " " + String.format(Locale.ROOT, "%.1f", Math.sqrt(flat * flat + dy * dy)) + "m";
    }

    private static String at(BlockPos p) {
        return "[" + p.getX() + "," + p.getY() + "," + p.getZ() + "]";
    }

    private static int[] bounds(Collection<BlockPos> cells) {
        int[] b = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (BlockPos p : cells) {
            int[] c = {p.getX(), p.getY(), p.getZ()};
            for (int i = 0; i < 3; i++) {
                b[i] = Math.min(b[i], c[i]);
                b[i + 3] = Math.max(b[i + 3], c[i]);
            }
        }
        return b;
    }

    private static String size(int[] b) {
        return (b[3] - b[0] + 1) + "x" + (b[4] - b[1] + 1) + "x" + (b[5] - b[2] + 1);
    }

    private String edges(Collection<BlockPos> cells) {
        Set<String> out = new LinkedHashSet<>();
        for (BlockPos p : cells) {
            if (p.getX() == x1) out.add("W");
            if (p.getX() == x2) out.add("E");
            if (p.getZ() == z1) out.add("N");
            if (p.getZ() == z2) out.add("S");
            if (p.getY() == y2) out.add("up");
            if (p.getY() == y1) out.add("down");
        }
        return String.join(",", out);
    }

    private String behind(Set<BlockPos> cells, List<Seen> things) {
        if (cells.isEmpty()) return "solid";
        String text = (cells.size() >= BEHIND || !edges(cells).isEmpty() ? "large space " : "room ") + size(bounds(cells))
                + (cells.stream().anyMatch(level::canSeeSky) ? ", open sky" : "");
        List<String> in = things.stream().filter(t -> cells.contains(BlockPos.containing(t.box().getCenter()))).map(Seen::label).distinct().limit(3).toList();
        return in.isEmpty() ? text : text + " with " + String.join(", ", in);
    }

    /** First block between the eye and the thing, or null if some part of it is seen. */
    private String hiddenBy(AABB box) {
        String first = null;
        Vec3 c = box.getCenter();
        for (Vec3 to : new Vec3[]{c, new Vec3(c.x, box.maxY - .05, c.z), new Vec3(c.x, box.minY + .05, c.z)}) {
            BlockHitResult hit = level.clip(Scene.sight(eye, to, viewer));
            if (hit.getType() == HitResult.Type.MISS || box.inflate(.05).contains(hit.getLocation())) return null;
            if (first == null) first = Walk.id(level.getBlockState(hit.getBlockPos())) + " " + at(hit.getBlockPos());
        }
        return first;
    }

    private List<Seen> things() {
        AABB area = new AABB(x1, y1, z1, x2 + 1, y2 + 1, z2 + 1);
        List<Seen> out = new ArrayList<>();
        for (Scene.Thing t : Scene.things(level, area, true)) {
            if (!t.interaction() && t.name().isEmpty() && t.tags().isEmpty()) continue;
            AABB box = t.interaction() ? t.box() : AABB.ofSize(t.pos(), .5, .5, .5);
            out.add(new Seen(label(t.interaction() ? "interaction" : "display " + t.item() + (t.model() != 0 ? " cmd=" + t.model() : ""),
                    t.name(), t.tags()), t.pos(), box, t));
        }
        for (Entity e : level.getEntities((Entity) null, area, e -> !(e instanceof Player) && !(e instanceof net.minecraft.world.entity.Interaction)
                && !(e instanceof net.minecraft.world.entity.Display.ItemDisplay) && (e instanceof LivingEntity || e.getCustomName() != null || !e.getTags().isEmpty()))) {
            out.add(new Seen(label(EntityType.getKey(e.getType()).toString().replace("minecraft:", ""),
                    e.getCustomName() == null ? "" : e.getCustomName().getString(), String.join(",", e.getTags())), e.position(), e.getBoundingBox(), null));
        }
        return out;
    }

    private static String label(String kind, String name, String tags) {
        return kind + (name.isEmpty() ? "" : " \"" + name + "\"") + (tags.isEmpty() ? "" : " tags=" + (tags.length() > 40 ? tags.substring(0, 40) + "..." : tags));
    }

    // ---- report

    private String describe() {
        BlockPos start = BlockPos.containing(eye);
        if (!open(start)) throw new IllegalArgumentException("'from' is inside " + Walk.id(level.getBlockState(start)));
        List<Opening> openings = rooms(start);
        List<Seen> things = things();
        Walk walk = null;
        try {
            walk = Walk.flooded(level, new int[]{x1, y1, z1, x2, y2, z2}, eye.subtract(0, 1.62, 0)); // from the feet: a low room has no space above the eye
        } catch (IllegalArgumentException e) {
            // nowhere to stand: no hand reach and no floor light
        }

        int[] b = bounds(room);
        StringBuilder out = new StringBuilder("eye " + Walk.fmt(eye) + "\nroom: " + size(b) + " (x y z) " + at(new BlockPos(b[0], b[1], b[2])) + ".."
                + at(new BlockPos(b[3], b[4], b[5])) + ", " + room.size() + " air");
        String edge = edges(room);
        if (!edge.isEmpty()) out.append(", goes past the radius: ").append(edge);
        if (level.canSeeSky(start)) out.append(", open sky above");

        // Doors around the room, by their lower half.
        Map<BlockPos, BlockPos> doors = new LinkedHashMap<>(); // lower half -> room cell next to it
        for (BlockPos p : room)
            for (Direction d : SIDES)
                if (door(p.relative(d))) {
                    BlockPos q = p.relative(d);
                    if (level.getBlockState(q).getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER) q = q.below();
                    doors.putIfAbsent(q.immutable(), p);
                }
        List<String> exits = new ArrayList<>();
        doors.forEach((pos, from) -> {
            BlockState s = level.getBlockState(pos);
            if (!(s.getBlock() instanceof DoorBlock)) return;
            Direction facing = s.getValue(DoorBlock.FACING);
            List<BlockPos> other = new ArrayList<>();
            for (Direction d : new Direction[]{facing, facing.getOpposite()})
                if (open(pos.relative(d)) && !room.contains(pos.relative(d))) other.add(pos.relative(d));
            exits.add(" " + where(Vec3.atCenterOf(pos.above())) + " " + Walk.id(s) + (s.getValue(DoorBlock.OPEN) ? " OPEN " : " closed ") + at(pos)
                    + " -> " + (other.isEmpty() ? "same room or solid" : behind(flood(other, room, BEHIND), things)));
        });
        for (Opening o : openings) {
            int[] c = bounds(o.cells());
            Vec3 mid = new Vec3((c[0] + c[3] + 1) / 2.0, (c[1] + c[4] + 1) / 2.0, (c[2] + c[5] + 1) / 2.0);
            exits.add(" " + where(mid) + " opening " + (Math.max(c[3] - c[0], c[5] - c[2]) + 1) + "x" + (c[4] - c[1] + 1) + " " + at(new BlockPos(c[0], c[1], c[2]))
                    + " -> " + behind(o.behind(), things));
        }
        out.append("\nexits: ").append(exits.isEmpty() ? "none" : exits.size());
        for (int i = 0; i < Math.min(8, exits.size()); i++) out.append('\n').append(exits.get(i));
        if (exits.size() > 8) out.append("\n +").append(exits.size() - 8);

        blocks(out, walk, doors.keySet());
        light(out, walk);

        // Things, identical ones together; those in this room first, then by distance.
        Map<String, List<Seen>> groups = new LinkedHashMap<>();
        things.sort(Comparator.<Seen, Boolean>comparing(t -> !room.contains(BlockPos.containing(t.box().getCenter())))
                .thenComparingDouble(t -> t.pos().distanceToSqr(eye)));
        for (Seen t : things) groups.computeIfAbsent(t.label(), k -> new ArrayList<>()).add(t);
        // Interactions are what a player uses: list them before the rest.
        List<List<Seen>> order = new ArrayList<>(groups.values());
        order.sort(Comparator.comparing(g -> !g.get(0).label().startsWith("interaction")));
        out.append("\nthings: ").append(things.size());
        int shown = 0;
        for (List<Seen> g : order) {
            if (out.length() > LIMIT - 250) break;
            Seen t = g.get(0);
            String hidden = hiddenBy(t.box());
            out.append("\n ").append(g.size() > 1 ? g.size() + "x " : "").append(t.label());
            List<String> zids = g.stream().filter(s -> s.thing() != null && s.thing().zid() != null).map(s -> s.thing().zid().toString()).limit(6).toList();
            if (!zids.isEmpty()) out.append(" zid=").append(String.join("/", zids));
            out.append(": ").append(g.size() > 1 ? "nearest " : "").append(where(t.box().getCenter())).append(", ")
                    .append(hidden == null ? "visible" : "hidden by " + hidden);
            if (walk != null && t.thing() != null && t.thing().interaction()) {
                String reach = walk.reachOf(t.thing(), 3.0, viewer);
                out.append(", hand ").append(reach.startsWith("REACHABLE") ? "yes" + reach.substring(9, reach.indexOf(']') + 1) : reach);
            }
            shown += g.size();
        }
        if (shown < things.size()) out.append("\n +").append(things.size() - shown).append(" more, use a smaller radius");
        return out.length() > LIMIT ? out.substring(0, LIMIT - 3) + "..." : out.toString();
    }

    /** Ladders, stairs and doors that do not border this room. */
    private void blocks(StringBuilder out, Walk walk, Set<BlockPos> roomDoors) {
        List<BlockPos> climb = new ArrayList<>();
        Set<BlockPos> stairs = new LinkedHashSet<>();
        int doors = 0, opened = 0;
        for (BlockPos p : BlockPos.betweenClosed(x1, y1, z1, x2, y2, z2)) {
            BlockState s = level.getBlockState(p);
            if (s.isAir()) continue;
            if (s.is(BlockTags.CLIMBABLE)) climb.add(p.immutable());
            else if (s.getBlock() instanceof StairBlock) stairs.add(p.immutable());
            else if (s.getBlock() instanceof DoorBlock && s.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER && !roomDoors.contains(p)) {
                doors++;
                if (s.getValue(DoorBlock.OPEN)) opened++;
            }
        }
        if (doors > 0) out.append("\nother doors in radius: ").append(doors).append(" (").append(opened).append(" open)");

        climb.sort(Comparator.<BlockPos>comparingDouble(p -> p.distToCenterSqr(eye)));
        Set<BlockPos> done = new HashSet<>();
        int listed = 0;
        for (BlockPos p : climb) {
            if (done.contains(p) || listed >= 3) continue;
            BlockPos low = p, high = p;
            while (level.getBlockState(low.below()).is(BlockTags.CLIMBABLE)) low = low.below();
            while (level.getBlockState(high.above()).is(BlockTags.CLIMBABLE)) high = high.above();
            for (BlockPos q = low; q.getY() <= high.getY(); q = q.above()) done.add(q);
            int top = high.getY(), x = p.getX(), z = p.getZ();
            boolean landing = walk != null && walk.standing().stream()
                    .anyMatch(n -> Math.abs(n.x - x - .5) < 1.6 && Math.abs(n.z - z - .5) < 1.6 && n.y >= top && n.y < top + 2);
            out.append("\nladder ").append(where(Vec3.atCenterOf(p))).append(" at ").append(x).append(',').append(z).append(" y ").append(low.getY())
                    .append("..").append(top).append(landing ? ", leads to a floor at y " + (top + 1) + " you can walk to" : ", no walkable floor at its top");
            listed++;
        }
        listed = 0;
        for (Iterator<BlockPos> it = stairs.iterator(); it.hasNext() && listed < 3; it = stairs.iterator()) {
            List<BlockPos> flight = new ArrayList<>(List.of(it.next()));
            stairs.remove(flight.get(0));
            for (int i = 0; i < flight.size(); i++)
                for (BlockPos q : BlockPos.betweenClosed(flight.get(i).offset(-1, -1, -1), flight.get(i).offset(1, 1, 1)))
                    if (stairs.remove(q)) flight.add(q.immutable());
            flight.sort(Comparator.comparingInt(BlockPos::getY));
            BlockPos low = flight.get(0), high = flight.get(flight.size() - 1);
            if (high.getY() == low.getY()) continue; // trim or furniture, leads nowhere
            out.append("\nstairs ").append(where(Vec3.atCenterOf(low))).append(": ").append(flight.size()).append(" blocks up ")
                    .append(level.getBlockState(low).getValue(StairBlock.FACING).getName()).append(" from ").append(at(low)).append(" to ").append(at(high));
            listed++;
        }
    }

    private void light(StringBuilder out, Walk walk) {
        if (walk == null) {
            out.append("\nnowhere to stand here");
            return;
        }
        BlockPos feet = null, darkest = null;
        int min = 16;
        for (Vec3 n : walk.standing()) {
            BlockPos p = BlockPos.containing(n.x, n.y + 1e-4, n.z);
            if (feet == null) feet = p;
            if (!room.contains(p)) continue;
            int light = level.getMaxLocalRawBrightness(p);
            if (light < min) {
                min = light;
                darkest = p;
            }
        }
        if (feet == null) return;
        out.append("\nlight at feet ").append(level.getMaxLocalRawBrightness(feet)).append(" (block ").append(level.getBrightness(LightLayer.BLOCK, feet))
                .append(", sky ").append(level.getBrightness(LightLayer.SKY, feet)).append(")");
        if (darkest != null) out.append(", darkest walkable ").append(min).append(" at ").append(at(darkest));
    }
}
