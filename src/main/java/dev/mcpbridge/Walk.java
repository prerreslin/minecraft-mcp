package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/** Where a survival player can physically get: Dijkstra over feet positions on a 0.25 grid, using real collision boxes. */
final class Walk {
    private static final long MAX_CELLS = 2_000_000;
    private static final int MAX_NODES = 1_500_000, MAX_OUT = 6000;
    private static final double EYE = 1.62, TALL = 1.8, CROUCH = 1.5, JUMP = 1.25, STEP = 0.6, G = 0.25, E = 1e-4;

    private static final class Node {
        final double x, y, z;
        Node parent;
        String how = "start";
        int cost;
        boolean done;

        Node(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        Vec3 pos() {
            return new Vec3(x, y, z);
        }
    }

    private final ServerLevel level;
    private final int x1, y1, z1, x2, y2, z2;
    private final Map<Long, List<AABB>> shapes = new HashMap<>();
    private final Map<Long, Node> nodes = new HashMap<>();
    private final PriorityQueue<Node> queue = new PriorityQueue<>(Comparator.comparingInt(n -> n.cost));
    private final List<Node> reached = new ArrayList<>();

    /** Diagnosis only: doors, gates and trapdoors do not collide, to find out which of them is in the way. */
    private boolean doorsOpen;
    private Walk opened;
    private Vec3 start;

    private Walk(ServerLevel level, int[] b) {
        this.level = level;
        x1 = b[0];
        y1 = b[1];
        z1 = b[2];
        x2 = b[3];
        y2 = b[4];
        z2 = b[5];
    }

    /** A finished search inside the box, for callers that want reach and standing places. */
    static Walk flooded(ServerLevel level, int[] box, Vec3 from) {
        Walk w = new Walk(level, box);
        w.flood(from);
        return w;
    }

    List<Vec3> standing() {
        return reached.stream().filter(n -> supported(n.x, n.y, n.z)).map(Node::pos).toList();
    }

    static String run(ServerLevel level, JsonObject a) {
        List<ServerPlayer> players = level.players();
        Vec3 from = a.has("from") ? point(a, "from") : players.isEmpty() ? null : players.get(0).position();
        if (from == null) throw new IllegalArgumentException("Missing argument: from (no player in this dimension)");
        String[] keys = {"x1", "y1", "z1", "x2", "y2", "z2"};
        int[] b = new int[6];
        double[] c = {from.x, from.y, from.z};
        for (int i = 0; i < 6; i++)
            b[i] = a.has(keys[i]) ? Tools.coord(a.get(keys[i]), "xyz".charAt(i % 3)) : (int) Math.floor(c[i % 3]) + (i < 3 ? -48 : 48);
        for (int i = 0; i < 3; i++)
            if (b[i] > b[i + 3]) {
                int t = b[i];
                b[i] = b[i + 3];
                b[i + 3] = t;
            }
        b[1] = Math.max(b[1], level.getMinBuildHeight());
        b[4] = Math.max(b[1], Math.min(b[4], level.getMaxBuildHeight() + 2));
        long cells = (b[3] - b[0] + 1L) * (b[4] - b[1] + 1L) * (b[5] - b[2] + 1L);
        if (cells > MAX_CELLS) throw new IllegalArgumentException("Box has " + cells + " cells, max is " + MAX_CELLS);
        Tools.requireLoaded(level, b[0], b[2], b[3], b[5]);
        Walk w = new Walk(level, b);
        w.start = from;
        w.flood(from);
        return w.report(a);
    }

    private static Vec3 point(JsonObject a, String key) {
        JsonArray p = a.getAsJsonArray(key);
        Vec3 v = new Vec3(p.get(0).getAsDouble(), p.get(1).getAsDouble(), p.get(2).getAsDouble());
        Tools.coord((long) v.x, 'x');
        Tools.coord((long) v.y, 'y');
        Tools.coord((long) v.z, 'z');
        return v;
    }

    // ---- collision

    private List<AABB> boxes(int x, int y, int z) {
        return shapes.computeIfAbsent(BlockPos.asLong(x, y, z), k -> {
            BlockPos p = new BlockPos(x, y, z);
            if (!level.hasChunk(x >> 4, z >> 4)) return List.of(new AABB(p));
            if (doorsOpen && closedDoor(level.getBlockState(p))) return List.of();
            return level.getBlockState(p).getCollisionShape(level, p).toAabbs().stream().map(bb -> bb.move(p)).toList();
        });
    }

    private boolean fits(double x, double y, double z, double height) {
        AABB me = new AABB(x - .3 + E, y + E, z - .3 + E, x + .3 - E, y + height - E, z + .3 - E);
        for (int bx = floor(me.minX); bx <= floor(me.maxX); bx++)
            for (int bz = floor(me.minZ); bz <= floor(me.maxZ); bz++)
                for (int by = floor(me.minY) - 1; by <= floor(me.maxY); by++) // -1: fences are 1.5 tall
                    for (AABB box : boxes(bx, by, bz))
                        if (box.intersects(me)) return false;
        return true;
    }

    /** Collision boxes under the footprint with their top in [lo, hi]. */
    private List<AABB> tops(double x, double z, double lo, double hi) {
        List<AABB> out = new ArrayList<>();
        for (int bx = floor(x - .3 + E); bx <= floor(x + .3 - E); bx++)
            for (int bz = floor(z - .3 + E); bz <= floor(z + .3 - E); bz++)
                for (int by = floor(lo) - 2; by <= floor(hi); by++)
                    for (AABB box : boxes(bx, by, bz))
                        if (box.maxY >= lo - E && box.maxY <= hi + E && box.maxX > x - .3 + E && box.minX < x + .3 - E
                                && box.maxZ > z - .3 + E && box.minZ < z + .3 - E) out.add(box);
        return out;
    }

    private boolean climbable(double x, double y, double z) {
        return level.getBlockState(BlockPos.containing(x, y + E, z)).is(BlockTags.CLIMBABLE);
    }

    private boolean supported(double x, double y, double z) {
        return !tops(x, z, y, y).isEmpty();
    }

    private static boolean closedDoor(BlockState s) {
        return (s.getBlock() instanceof DoorBlock || s.getBlock() instanceof FenceGateBlock || s.getBlock() instanceof TrapDoorBlock)
                && !s.getValue(BlockStateProperties.OPEN);
    }

    private Walk opened() {
        if (opened == null) {
            opened = new Walk(level, new int[]{x1, y1, z1, x2, y2, z2});
            opened.doorsOpen = true;
            opened.flood(start);
        }
        return opened;
    }

    /** The closed doors the path to n goes through, named. */
    private String doorsOn(Node n) {
        Set<String> out = new LinkedHashSet<>();
        for (Node p = n; p != null; p = p.parent) {
            AABB me = new AABB(p.x - .3, p.y + E, p.z - .3, p.x + .3, p.y + TALL, p.z + .3);
            for (BlockPos b : BlockPos.betweenClosed(floor(me.minX), floor(me.minY), floor(me.minZ), floor(me.maxX), floor(me.maxY), floor(me.maxZ))) {
                BlockState s = level.getBlockState(b);
                if (!closedDoor(s) || s.getCollisionShape(level, b).toAabbs().stream().noneMatch(box -> box.move(b).intersects(me))) continue;
                BlockPos door = s.getBlock() instanceof DoorBlock && s.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER ? b.below() : b.immutable();
                out.add(id(s) + " " + door.getX() + " " + door.getY() + " " + door.getZ() + (id(s).contains("iron") ? " (needs power)" : ""));
            }
        }
        return String.join(", ", out);
    }

    // ---- search

    private boolean inside(double x, double y, double z) {
        return x >= x1 && x < x2 + 1 && y >= y1 && y <= y2 + 1 && z >= z1 && z < z2 + 1;
    }

    private void offer(Node from, double x, double y, double z, String how, int cost) {
        if (!inside(x, y, z) || nodes.size() >= MAX_NODES) return;
        long key = ((long) Math.round((x - x1) / G) << 40) | ((long) Math.round((z - z1) / G) << 20) | Math.round((y - y1) * 16);
        Node n = nodes.computeIfAbsent(key, k -> new Node(x, y, z));
        int total = from == null ? 0 : from.cost + cost;
        if (n.done || n.parent != null && n.cost <= total) return;
        n.parent = from;
        n.how = how;
        n.cost = total;
        queue.add(n);
    }

    private void flood(Vec3 from) {
        double sx = Math.round(from.x / G) * G, sz = Math.round(from.z / G) * G;
        start:
        for (double r : new double[]{0, G, 2 * G})
            for (double[] d : new double[][]{{0, 0}, {r, 0}, {-r, 0}, {0, r}, {0, -r}})
                for (double up : new double[]{0, .5, 1}) {
                    double x = sx + d[0], z = sz + d[1], y = from.y + up;
                    if (!fits(x, y, z, CROUCH)) continue;
                    if (!climbable(x, y, z)) {
                        double ground = tops(x, z, y1 - 1, y).stream().mapToDouble(t -> t.maxY).max().orElse(Double.NaN);
                        if (Double.isNaN(ground)) continue;
                        y = ground;
                    }
                    offer(null, x, y, z, "start", 0);
                    if (!queue.isEmpty()) break start;
                }
        if (queue.isEmpty()) throw new IllegalArgumentException("Nowhere to stand at 'from' (inside a block, or nothing below inside the box)");
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (Node n; (n = queue.poll()) != null; ) {
            if (n.done) continue;
            n.done = true;
            reached.add(n);
            boolean onLadder = climbable(n.x, n.y, n.z), grounded = supported(n.x, n.y, n.z);
            if (onLadder) {
                if (fits(n.x, n.y + G, n.z, TALL)) offer(n, n.x, n.y + G, n.z, "climb", 1);
                if (fits(n.x, n.y - G, n.z, TALL)) offer(n, n.x, n.y - G, n.z, "climb", 1);
            }
            if (grounded && !onLadder) // jump into a ladder that starts above the floor
                for (double up = G; up <= 1; up += G)
                    if (climbable(n.x, n.y + up, n.z) && fits(n.x, n.y + up, n.z, TALL)) {
                        offer(n, n.x, n.y + up, n.z, "jump", 6);
                        break;
                    }
            for (int[] d : dirs) {
                boolean floorNearby = move(n, n.x + d[0] * G, n.z + d[1] * G, grounded ? JUMP : STEP);
                if (!floorNearby && grounded) gap(n, d[0], d[1]);
            }
        }
    }

    /** One grid step. Returns whether there is ground about level with the start, else it is an edge. */
    private boolean move(Node n, double x, double z, double rise) {
        boolean near = false;
        if (climbable(x, n.y, z) && fits(x, n.y, z, TALL)) {
            offer(n, x, n.y, z, "walk", 1);
            near = true;
        }
        double[] heights = tops(x, z, Math.max(y1 - 1, n.y - 24), n.y + rise).stream().mapToDouble(t -> t.maxY).distinct().sorted().toArray();
        for (int i = heights.length - 1; i >= 0; i--) {
            double h = heights[i], dh = h - n.y;
            double need = dh >= 0 ? TALL : TALL - dh; // falling needs the column above the landing free
            boolean crouch = false;
            if (!fits(x, h, z, need) || dh > E && !fits(n.x, h, n.z, TALL)) {
                if (Math.abs(dh) > STEP + E || !fits(x, h, z, CROUCH) || dh > E && !fits(n.x, h, n.z, CROUCH)) continue;
                crouch = true;
            }
            String how = crouch ? "crouch" : dh > STEP + E ? "jump" : dh < -STEP - E ? "drop " + fmt(-dh) : Math.abs(dh) > E ? "step" : "walk";
            offer(n, x, h, z, how, crouch ? 10 : dh > STEP + E ? 6 : dh < -STEP - E ? 3 + (int) -dh * 2 : 1);
            if (Math.abs(dh) <= STEP + E) near = true;
            if (dh < -STEP) break; // the first floor below is where one lands
        }
        return near;
    }

    /** Running jump over a hole of up to 3 blocks, straight along an axis. */
    private void gap(Node n, int dx, int dz) {
        if (!fits(n.x, n.y + 1, n.z, TALL)) return;
        for (double d = .75; d <= 3.5 + E; d += G) {
            double x = n.x + dx * d, z = n.z + dz * d;
            double up = d <= 2.5 ? 1 : 0;
            double h = tops(x, z, n.y - 2, n.y + up).stream().mapToDouble(t -> t.maxY).max().orElse(Double.NaN);
            double over = Double.isNaN(h) ? n.y : Math.max(n.y, h);
            if (!fits(x, over + .05, z, TALL)) return; // wall in the way
            // Short distances are covered by plain walking and jumping.
            if (!Double.isNaN(h) && d > 1 && fits(x, h, z, TALL)) {
                offer(n, x, h, z, "jump gap", 20);
                return;
            }
        }
    }

    // ---- report

    private String report(JsonObject a) {
        double reach = a.has("reach") ? a.get("reach").getAsDouble() : 3.0;
        Set<BlockPos> cells = new HashSet<>();
        TreeSet<Integer> levels = new TreeSet<>();
        Map<BlockPos, String> hidden = new HashMap<>();
        int minX = x2, maxX = x1, minY = y2, maxY = y1, minZ = z2, maxZ = z1;
        for (Node n : reached) {
            if (climbable(n.x, n.y, n.z)) {
                BlockPos p = BlockPos.containing(n.x, n.y + E, n.z);
                if (Scene.invisible.test(level.getBlockState(p))) hidden.put(p, "climb on");
            }
            List<AABB> under = tops(n.x, n.z, n.y, n.y);
            if (under.isEmpty()) continue;
            BlockPos cell = BlockPos.containing(n.x, n.y + E, n.z);
            cells.add(cell);
            levels.add(cell.getY());
            minX = Math.min(minX, cell.getX());
            maxX = Math.max(maxX, cell.getX());
            minY = Math.min(minY, cell.getY());
            maxY = Math.max(maxY, cell.getY());
            minZ = Math.min(minZ, cell.getZ());
            maxZ = Math.max(maxZ, cell.getZ());
            // Invisible only if nothing visible also holds the player here.
            if (under.stream().allMatch(t -> Scene.invisible.test(level.getBlockState(support(t)))))
                for (AABB t : under) hidden.put(support(t), "stand on");
        }
        StringBuilder out = new StringBuilder();
        Node s = reached.get(0);
        out.append("from ").append(fmt(s.pos())).append(": ").append(cells.size()).append(" standing cells, y levels ").append(list(levels, 20))
                .append(", bounds ").append(minX).append(' ').append(minY).append(' ').append(minZ).append(" .. ")
                .append(maxX).append(' ').append(maxY).append(' ').append(maxZ);
        if (nodes.size() >= MAX_NODES) out.append(" (search limit hit, use a smaller box)");

        if (a.has("to")) route(out, point(a, "to"));

        if (!hidden.isEmpty()) {
            out.append("\nInvisible support (").append(hidden.size()).append(" blocks, a human sees nothing there):");
            List<BlockPos> ps = new ArrayList<>(hidden.keySet());
            ps.sort(Comparator.<BlockPos>comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ).thenComparingInt(BlockPos::getX));
            List<String> runs = new ArrayList<>();
            for (int i = 0, j; i < ps.size(); i = j) { // runs along x
                BlockPos p = ps.get(i);
                String kind = hidden.get(p), id = id(level.getBlockState(p));
                for (j = i + 1; j < ps.size() && ps.get(j).equals(p.east(j - i)) && hidden.get(ps.get(j)).equals(kind) && id(level.getBlockState(ps.get(j))).equals(id); j++) ;
                runs.add("\n " + kind + " " + id + " x=" + p.getX() + (j - i > 1 ? ".." + (p.getX() + j - i - 1) : "") + " y=" + p.getY() + " z=" + p.getZ());
            }
            for (int i = 0; i < Math.min(20, runs.size()); i++) out.append(runs.get(i));
            if (runs.size() > 20) out.append("\n ... ").append(runs.size() - 20).append(" more runs");
        }

        List<Scene.Thing> targets = new ArrayList<>(Scene.things(level, new AABB(x1, y1, z1, x2 + 1, y2 + 1, z2 + 1), false));
        targets.sort(Comparator.comparingDouble(t -> t.pos().distanceToSqr(s.pos())));
        out.append("\nInteractions in box: ").append(targets.size()).append(" (reach ").append(fmt(reach)).append(")");
        Entity viewer = level.players().isEmpty() ? EntityType.MARKER.create(level) : level.players().get(0);
        int shown = 0;
        for (Scene.Thing t : targets) {
            if (out.length() > MAX_OUT - 300) break;
            String result = reachOf(t, reach, viewer);
            if (!result.startsWith("REACHABLE")) result += behindDoor(t, reach, viewer);
            out.append("\n ").append(t.describe()).append(" at ").append(fmt(t.pos())).append(": ").append(result);
            shown++;
        }
        if (shown < targets.size()) out.append("\n ... ").append(targets.size() - shown).append(" more, use a smaller box");
        return out.length() > MAX_OUT ? out.substring(0, MAX_OUT) + " ..." : out.toString();
    }

    private String behindDoor(Scene.Thing t, double reach, Entity viewer) {
        for (Node n : opened().reached) {
            Vec3 eye = n.pos().add(0, EYE, 0), hit = clamp(eye, t.box());
            if (eye.distanceTo(hit) > reach) continue;
            String doors = doorsOn(n);
            if (!doors.isEmpty()) return "; behind closed " + doors;
        }
        return "";
    }

    String reachOf(Scene.Thing t, double reach, Entity viewer) {
        AABB box = t.box();
        List<Node> close = new ArrayList<>();
        Node best = null;
        double bestDist = Double.MAX_VALUE;
        for (Node n : reached) {
            Vec3 eye = n.pos().add(0, EYE, 0);
            double d = eye.distanceTo(clamp(eye, box));
            if (d < bestDist) {
                bestDist = d;
                best = n;
            }
            if (d <= reach) close.add(n); // already in order of cost
        }
        for (int i = 0; i < close.size(); i += Math.max(1, close.size() / 200)) {
            Node n = close.get(i);
            Vec3 eye = n.pos().add(0, EYE, 0), hit = clamp(eye, box);
            if (blocked(eye, hit, ClipContext.Block.COLLIDER, viewer) == null) {
                String visual = blocked(eye, hit, ClipContext.Block.VISUAL, viewer);
                return "REACHABLE from " + fmt(n.pos()) + ", " + fmt(eye.distanceTo(hit)) + " away, " + effort(n)
                        + (visual == null ? "" : ", view blocked by " + visual);
            }
        }
        if (!close.isEmpty()) {
            Vec3 eye = close.get(0).pos().add(0, EYE, 0);
            return "NO: in range from " + fmt(close.get(0).pos()) + " but " + blocked(eye, clamp(eye, box), ClipContext.Block.COLLIDER, viewer) + " is between";
        }
        Vec3 eye = best.pos().add(0, EYE, 0), hit = clamp(eye, box);
        double flat = Math.hypot(hit.x - eye.x, hit.z - eye.z);
        double up = flat < reach ? hit.y - eye.y - Math.sqrt(reach * reach - flat * flat) : 0;
        return "NO: nearest standing point " + fmt(best.pos()) + " is " + fmt(bestDist) + " blocks away"
                + (up > 0 ? " (needs up " + fmt(up) + ")" : "");
    }

    private String blocked(Vec3 eye, Vec3 to, ClipContext.Block mode, Entity viewer) {
        BlockHitResult hit = level.clip(mode == ClipContext.Block.VISUAL ? Scene.sight(eye, to, viewer)
                : new ClipContext(eye, to, mode, ClipContext.Fluid.NONE, viewer));
        if (hit.getType() == HitResult.Type.MISS) return null;
        return id(level.getBlockState(hit.getBlockPos())) + " " + hit.getBlockPos().toShortString();
    }

    private static String effort(Node n) {
        Map<String, Integer> count = new TreeMap<>();
        for (Node p = n; p.parent != null; p = p.parent) {
            String kind = p.how.startsWith("drop") ? (p.y < p.parent.y - 3 ? "drop over 3" : "drop") : p.how;
            if (kind.equals("walk") || kind.equals("step")) continue;
            // A ladder or a crawl counts once however many grid steps it takes.
            if ((kind.equals("climb") || kind.equals("crouch")) && p.parent.how.equals(p.how)) continue;
            count.merge(kind, 1, Integer::sum);
        }
        return count.isEmpty() ? "by walking" : "needs " + count;
    }

    private void route(StringBuilder out, Vec3 to) {
        Node best = reached.stream().min(Comparator.comparingDouble(n -> n.pos().distanceToSqr(to))).orElseThrow();
        if (Math.hypot(best.x - to.x, best.z - to.z) <= .6 && Math.abs(best.y - to.y) <= .6) {
            out.append("\nRoute to ").append(fmt(to)).append(" (").append(effort(best)).append("):");
        } else {
            out.append("\n'to' ").append(fmt(to)).append(" NOT reachable (block there: ").append(id(level.getBlockState(BlockPos.containing(to))))
                    .append(", ").append(fits(to.x, to.y, to.z, TALL) ? "room to stand" : "no room to stand")
                    .append(", ").append(supported(to.x, to.y, to.z) ? "has floor" : "no floor at that height")
                    .append("). Closest reachable ").append(fmt(best.pos())).append(", ").append(fmt(best.pos().distanceTo(to))).append(" short:");
            Node through = opened().reached.stream().min(Comparator.comparingDouble(n -> n.pos().distanceToSqr(to))).orElseThrow();
            if (Math.hypot(through.x - to.x, through.z - to.z) <= .6 && Math.abs(through.y - to.y) <= .6 && !doorsOn(through).isEmpty())
                out.append("\n behind closed ").append(doorsOn(through));
        }
        List<Node> path = new ArrayList<>();
        for (Node n = best; n != null; n = n.parent) path.add(n);
        Collections.reverse(path);
        // One waypoint per change of action, and every few blocks of plain walking (the grid path zigzags).
        List<String> legs = new ArrayList<>();
        Vec3 last = path.get(0).pos();
        for (int i = 1; i < path.size(); i++) {
            String how = leg(path.get(i).how);
            if (i + 1 < path.size() && leg(path.get(i + 1).how).equals(how) && (how.equals("climb") || how.equals("crouch")
                    || how.equals("walk") && path.get(i).pos().distanceTo(last) < 4)) continue;
            last = path.get(i).pos();
            legs.add(how + " to " + fmt(last));
        }
        int n = legs.size();
        for (int i = 0; i < n; i++) {
            if (n > 30 && i == 15) {
                out.append("\n ... ").append(n - 30).append(" legs ...");
                i = n - 15;
            }
            out.append("\n ").append(legs.get(i));
        }
    }

    private static String leg(String how) {
        return how.equals("step") ? "walk" : how;
    }

    private static BlockPos support(AABB top) {
        return BlockPos.containing((top.minX + top.maxX) / 2, top.minY + E, (top.minZ + top.maxZ) / 2);
    }

    private static Vec3 clamp(Vec3 p, AABB b) {
        return new Vec3(Math.max(b.minX, Math.min(b.maxX, p.x)), Math.max(b.minY, Math.min(b.maxY, p.y)), Math.max(b.minZ, Math.min(b.maxZ, p.z)));
    }

    private static int floor(double d) {
        return (int) Math.floor(d);
    }

    private static String list(Collection<Integer> values, int max) {
        List<Integer> v = new ArrayList<>(values);
        return v.size() <= max ? v.toString() : v.subList(0, max) + " +" + (v.size() - max);
    }

    static String id(BlockState s) {
        return BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString().replace("minecraft:", "");
    }

    static String fmt(double d) {
        return d == Math.rint(d) ? Long.toString((long) d) : String.format(Locale.ROOT, "%.2f", d).replaceAll("0$", "");
    }

    static String fmt(Vec3 v) {
        return "[" + fmt(v.x) + "," + fmt(v.y) + "," + fmt(v.z) + "]";
    }
}
