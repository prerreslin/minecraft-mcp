package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns the arguments of the build tool into blocks to place. Reads the world, never changes it. */
final class Blueprint {
    private static final int MAX_BLOCKS = 250_000;
    private static final long LIMIT = 30_000_000;
    private static final Pattern LAYER = Pattern.compile("y=(-?\\d+)(?:\\.\\.(-?\\d+))?");
    private static final Pattern REPEATED = Pattern.compile("(.+?)(?:\\*(\\d+))?");
    private static final List<BlockState> AIR = List.of(Blocks.AIR.defaultBlockState());

    /** World position -> state. Later operations overwrite earlier ones. */
    final Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();

    private interface Shape {
        boolean contains(int x, int y, int z);
    }

    private final ServerLevel level;
    private final BlockPos origin;
    private final Map<String, List<BlockState>> specs = new HashMap<>();

    Blueprint(ServerLevel level, JsonObject a) {
        this.level = level;
        JsonArray o = Tools.required(a, "origin").getAsJsonArray();
        if (o.size() != 3) throw new IllegalArgumentException("origin must be [x, y, z]");
        origin = new BlockPos(Tools.coord(o.get(0), 'x'), Tools.coord(o.get(1), 'y'), Tools.coord(o.get(2), 'z'));
        specs.put(".", AIR);
        if (a.has("palette")) {
            for (Map.Entry<String, JsonElement> e : a.getAsJsonObject("palette").entrySet()) {
                if (e.getKey().length() != 1 || "._*=".contains(e.getKey()) || Character.isWhitespace(e.getKey().charAt(0)))
                    throw new IllegalArgumentException("Palette key must be one non-space character except . _ * = but is '" + e.getKey() + "'");
                specs.put(e.getKey(), parseSpec(e.getValue().getAsString()));
            }
        }
        if (a.has("layers")) layers(a.get("layers").getAsString());
        if (a.has("ops")) {
            for (JsonElement e : a.getAsJsonArray("ops")) {
                String op = e.getAsString();
                try {
                    op(op.trim().split("\\s+"));
                } catch (NumberFormatException | IndexOutOfBoundsException ex) {
                    throw new IllegalArgumentException("Wrong or missing number in op '" + op + "'");
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("Op '" + op + "': " + ex.getMessage());
                }
            }
        }
    }

    private void layers(String text) {
        int from = 0, to = -1, z = 0;
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            Matcher header = LAYER.matcher(line);
            if (header.matches()) {
                from = bounded(header.group(1));
                to = header.group(2) == null ? from : bounded(header.group(2));
                if (to < from) throw new IllegalArgumentException("Layer range is backwards: " + line);
                z = 0;
                continue;
            }
            if (to < from) throw new IllegalArgumentException("layers must start with y=0, got: " + line);
            Matcher row = REPEATED.matcher(line);
            if (!row.matches()) throw new IllegalArgumentException("Bad row: " + line);
            String cells = row.group(1);
            int repeats = row.group(2) == null ? 1 : Integer.parseInt(row.group(2));
            checkVolume((double) cells.length() * repeats * (to - from + 1.0));
            for (int end = z + repeats; z < end; z++)
                for (int x = 0; x < cells.length(); x++) {
                    char c = cells.charAt(x);
                    if (c == '_') continue;
                    List<BlockState> spec = specs.get(String.valueOf(c));
                    if (spec == null) throw new IllegalArgumentException("'" + c + "' in row " + line + " is not in the palette");
                    for (int y = from; y <= to; y++) place(x, y, z, spec);
                }
        }
    }

    private void op(String[] t) {
        if (!List.of("set", "fill", "ellipsoid", "cylinder", "cone", "line", "copy").contains(t[0]))
            throw new IllegalArgumentException("unknown op '" + t[0] + "', use set, fill, ellipsoid, cylinder, cone, line or copy");
        if (t[0].equals("copy")) {
            copy(t);
            return;
        }
        List<BlockState> block = spec(t[1]);
        switch (t[0]) {
            case "set" -> {
                if (t.length < 5 || (t.length - 2) % 3 != 0) throw new NumberFormatException();
                for (int i = 2; i < t.length; i += 3) place(num(t, i), num(t, i + 1), num(t, i + 2), block);
            }
            case "fill" -> {
                int x1 = Math.min(num(t, 2), num(t, 5)), y1 = Math.min(num(t, 3), num(t, 6)), z1 = Math.min(num(t, 4), num(t, 7));
                int x2 = Math.max(num(t, 2), num(t, 5)), y2 = Math.max(num(t, 3), num(t, 6)), z2 = Math.max(num(t, 4), num(t, 7));
                solid(x1, y1, z1, x2, y2, z2, block, mode(t),
                        (x, y, z) -> x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2);
            }
            case "ellipsoid" -> {
                double cx = dec(t, 2), cy = dec(t, 3), cz = dec(t, 4), rx = radius(t, 5), ry = radius(t, 6), rz = radius(t, 7);
                solid(floor(cx - rx), floor(cy - ry), floor(cz - rz), ceil(cx + rx), ceil(cy + ry), ceil(cz + rz), block, mode(t),
                        (x, y, z) -> sq((x - cx) / rx) + sq((y - cy) / ry) + sq((z - cz) / rz) <= 1);
            }
            case "cylinder", "cone" -> {
                double cx = dec(t, 2), cz = dec(t, 4), rx = radius(t, 5), rz = radius(t, 6);
                int y1 = num(t, 3), height = num(t, 7);
                if (height < 1) throw new IllegalArgumentException("height must be at least 1");
                boolean cone = t[0].equals("cone");
                solid(floor(cx - rx), y1, floor(cz - rz), ceil(cx + rx), y1 + height - 1, ceil(cz + rz), block, mode(t), (x, y, z) -> {
                    if (y < y1 || y >= y1 + height) return false;
                    double k = cone ? 1 - (double) (y - y1) / height : 1;
                    return sq((x - cx) / (rx * k)) + sq((z - cz) / (rz * k)) <= 1;
                });
            }
            case "line" -> {
                int x = num(t, 2), y = num(t, 3), z = num(t, 4), dx = num(t, 5) - x, dy = num(t, 6) - y, dz = num(t, 7) - z;
                int n = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
                checkVolume(n);
                for (int i = 0; i <= n; i++) {
                    double k = n == 0 ? 0 : (double) i / n;
                    place(x + (int) Math.round(dx * k), y + (int) Math.round(dy * k), z + (int) Math.round(dz * k), block);
                }
            }
            default -> throw new IllegalStateException(t[0]);
        }
    }

    private void copy(String[] t) {
        int x1 = Math.min(num(t, 1), num(t, 4)), y1 = Math.min(num(t, 2), num(t, 5)), z1 = Math.min(num(t, 3), num(t, 6));
        int sx = Math.abs(num(t, 1) - num(t, 4)) + 1, sy = Math.abs(num(t, 2) - num(t, 5)) + 1, sz = Math.abs(num(t, 3) - num(t, 6)) + 1;
        int toX = num(t, 7), toY = num(t, 8), toZ = num(t, 9);
        String turn = t.length > 10 ? t[10] : "";
        checkVolume((double) sx * sy * sz);
        Tools.requireLoaded(level, origin.getX() + x1, origin.getZ() + z1, origin.getX() + x1 + sx - 1, origin.getZ() + z1 + sz - 1);
        // Read all before placing: source and target may overlap.
        Map<BlockPos, BlockState> moved = new LinkedHashMap<>();
        for (int y = 0; y < sy; y++)
            for (int z = 0; z < sz; z++)
                for (int x = 0; x < sx; x++) {
                    BlockPos from = origin.offset(x1 + x, y1 + y, z1 + z);
                    BlockState s = blocks.containsKey(from) ? blocks.get(from) : level.getBlockState(from);
                    int nx = x, nz = z;
                    switch (turn) {
                        case "" -> { }
                        case "90" -> { nx = sz - 1 - z; nz = x; s = s.rotate(Rotation.CLOCKWISE_90); }
                        case "180" -> { nx = sx - 1 - x; nz = sz - 1 - z; s = s.rotate(Rotation.CLOCKWISE_180); }
                        case "270" -> { nx = z; nz = sx - 1 - x; s = s.rotate(Rotation.COUNTERCLOCKWISE_90); }
                        case "flipx" -> { nx = sx - 1 - x; s = s.mirror(Mirror.FRONT_BACK); }
                        case "flipz" -> { nz = sz - 1 - z; s = s.mirror(Mirror.LEFT_RIGHT); }
                        default -> throw new IllegalArgumentException("unknown turn " + turn);
                    }
                    moved.put(origin.offset(toX + nx, toY + y, toZ + nz), s);
                }
        blocks.putAll(moved);
        checkVolume(blocks.size());
    }

    private void solid(int x1, int y1, int z1, int x2, int y2, int z2, List<BlockState> block, String mode, Shape shape) {
        checkVolume(((double) x2 - x1 + 1) * ((double) y2 - y1 + 1) * ((double) z2 - z1 + 1));
        for (int y = y1; y <= y2; y++)
            for (int z = z1; z <= z2; z++)
                for (int x = x1; x <= x2; x++) {
                    if (!shape.contains(x, y, z)) continue;
                    boolean side = !shape.contains(x - 1, y, z) || !shape.contains(x + 1, y, z)
                            || !shape.contains(x, y, z - 1) || !shape.contains(x, y, z + 1);
                    boolean shell = side || !mode.equals("walls") && (!shape.contains(x, y - 1, z) || !shape.contains(x, y + 1, z));
                    if (shell || mode.isEmpty()) place(x, y, z, block);
                    else if (mode.equals("hollow")) place(x, y, z, AIR);
                }
    }

    private void place(int x, int y, int z, List<BlockState> spec) {
        blocks.put(origin.offset(x, y, z), spec.size() == 1 ? spec.get(0) : spec.get(level.random.nextInt(spec.size())));
        checkVolume(blocks.size());
    }

    private static void checkVolume(double n) {
        if (n > MAX_BLOCKS) throw new IllegalArgumentException((long) n + " blocks, max is " + MAX_BLOCKS);
    }

    private List<BlockState> spec(String s) {
        List<BlockState> known = specs.get(s);
        if (known == null) specs.put(s, known = parseSpec(s));
        return known;
    }

    /** "stone*3|andesite" -> stone, stone, stone, andesite. */
    private static List<BlockState> parseSpec(String s) {
        List<BlockState> out = new ArrayList<>();
        for (String part : s.split("\\|")) {
            Matcher m = REPEATED.matcher(part.trim());
            if (!m.matches()) throw new IllegalArgumentException("Bad block '" + s + "'");
            BlockState state = Tools.parse(m.group(1));
            int weight = m.group(2) == null ? 1 : Math.min(100, Integer.parseInt(m.group(2)));
            for (int i = 0; i < weight; i++) out.add(state);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("Bad block '" + s + "'");
        return out;
    }

    private static String mode(String[] t) {
        if (t.length <= 8) return "";
        if (!List.of("hollow", "outline", "walls").contains(t[8])) throw new IllegalArgumentException("unknown mode " + t[8]);
        return t[8];
    }

    private static int bounded(String s) {
        long v = Long.parseLong(s);
        if (Math.abs(v) > LIMIT) throw new IllegalArgumentException("number " + s + " is out of range, max is " + LIMIT);
        return (int) v;
    }

    private static int num(String[] t, int i) {
        return bounded(t[i]);
    }

    private static double dec(String[] t, int i) {
        double v = Double.parseDouble(t[i]);
        if (!(Math.abs(v) <= LIMIT)) throw new IllegalArgumentException("number " + t[i] + " is out of range, max is " + LIMIT);
        return v;
    }

    /** Half a block extra, so radius 3 spans 7 blocks and looks round. */
    private static double radius(String[] t, int i) {
        double r = dec(t, i);
        if (!(r >= 0)) throw new IllegalArgumentException("radius must not be negative");
        return r + 0.5;
    }

    private static double sq(double v) {
        return v * v;
    }

    private static int floor(double v) {
        return (int) Math.floor(v);
    }

    private static int ceil(double v) {
        return (int) Math.ceil(v);
    }
}
