package dev.mcpbridge;

import com.google.common.base.Suppliers;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Clearable;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class Tools {
    private static final int MAX_SCAN = 100_000;
    private static final int MAX_VIEW = 2_000_000;
    private static final int MAX_TERRAIN = 512;
    private static final int MAX_TEXT = 40_000;
    private static final int MAX_FOUND = 80;
    private static final int WATER = Integer.MIN_VALUE;
    private static final int GAP = Integer.MAX_VALUE;
    private static final long MAX_XZ = 30_000_000, MAX_Y = 4096;
    private static final int MAX_UNDO_CHANGES = 2_000_000;
    private static final String HEIGHT_CHARS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    // Without . _ * = and digits, which the layers format uses itself.
    private static final String PALETTE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#@%&+$!?^~";
    private static final int UNDO_DEPTH = 30;
    private static final int MAX_SKIP = 12_000, MAX_OUTPUT = 4000;
    private static final long SKIP_MILLIS = 300_000;
    private static final Pattern VIEW_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private static final String BOX = """
            "x1":{"type":"integer"},"y1":{"type":"integer"},"z1":{"type":"integer"},"x2":{"type":"integer"},"y2":{"type":"integer"},"z2":{"type":"integer"},"dimension":{"type":"string"}""";

    private static final String SCHEMAS = """
            [
             {"name":"get_players","description":"Online players: name, dimension, position, facing, block they look at (up to 64 away).",
              "inputSchema":{"type":"object","properties":{}}},
             {"name":"view","description":"Picture of a box, true block shapes, map colors (orthographic). About width*height/750 tokens. Shrink the box to see inside. Max 2,000,000 blocks.",
              "inputSchema":{"type":"object","properties":{@BOX@,
                "from":{"type":"string","enum":["se","sw","ne","nw","n","e","s","w","top"],"description":"Side the camera stands on. Diagonals are isometric (default se), n/e/s/w flat facades, top a plan with north up."},
                "size":{"type":"integer","minimum":128,"maximum":1024,"description":"Longest side in pixels, default 512."}},
               "required":["x1","y1","z1","x2","y2","z2"]}},
             {"name":"terrain","description":"Height map of an area (max 512x512): one character per column = surface height above the printed base, ~ = water, space = not loaded. Use it to choose a site.",
              "inputSchema":{"type":"object","properties":{
                "x1":{"type":"integer"},"z1":{"type":"integer"},"x2":{"type":"integer"},"z2":{"type":"integer"},
                "step":{"type":"integer","minimum":1,"description":"Sample every Nth column; default keeps the map within 64x64."},
                "dimension":{"type":"string"}},
               "required":["x1","z1","x2","z2"]}},
             {"name":"get_blocks","description":"Exact blocks of a box (max 100,000) as palette + layers, the same format build takes. Block states only: chest items, signs etc. are not read (entries having them are marked).",
              "inputSchema":{"type":"object","properties":{@BOX@},
               "required":["x1","y1","z1","x2","y2","z2"]}},
             {"name":"find_blocks","description":"Search block ids, mods included. All words must occur in the id, e.g. \\"oak roof\\". A single match also lists its states. Never guess modded ids.",
              "inputSchema":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}},
             {"name":"build","description":"Place blocks, checked first, one undo step (max 250,000). Coordinates relative to origin; layers first, then ops. BLOCK = palette char or oak_stairs[facing=east]; a*3|b = weighted mix. ops:\\nset BLOCK x y z ...\\nfill BLOCK x1 y1 z1 x2 y2 z2 [MODE]\\nellipsoid BLOCK cx cy cz rx ry rz [MODE]\\ncylinder|cone BLOCK cx y cz rx rz height [MODE]\\nline BLOCK x1 y1 z1 x2 y2 z2\\ncopy x1 y1 z1 x2 y2 z2 toX toY toZ [90|180|270|flipx|flipz] (to = lowest corner)\\nMODE: hollow, outline (inside untouched), walls.",
              "inputSchema":{"type":"object","properties":{
                "origin":{"type":"array","items":{"type":"integer"},"minItems":3,"maxItems":3},
                "palette":{"type":"object","additionalProperties":{"type":"string"},"description":"One character -> block. Built in: . = air, _ = leave as is."},
                "layers":{"type":"string","description":"y=0 or y=0..3 starts a layer (or equal layers); then one line per z, one character per x. ROW*3 repeats a row. Example: y=0\\nAAA*3\\ny=1..3\\nAAA\\nA.A\\nAAA"},
                "ops":{"type":"array","items":{"type":"string"}},
                "dimension":{"type":"string"}},
               "required":["origin"]}},
             {"name":"look","description":"Real game picture from any point, player not moved (needs a client). eye, pano (4 directions) or cut (orthographic section of a box with ruler). points/grid name what is under a pixel. save stores a regression view; compare re-renders it: one line if unchanged, else %, box, things and old|new crop (tolerance: 8x8 tile with 12+ pixels off by >24/255). compare \\"*\\" checks all.",
              "inputSchema":{"type":"object","properties":{
                "mode":{"type":"string","enum":["eye","pano","cut"],"description":"Default eye."},
                "pos":{"type":"array","items":{"type":"number"},"description":"Camera eye x,y,z; default the player's eye."},
                "yaw":{"type":"number"},"pitch":{"type":"number"},
                "at":{"type":"array","items":{"type":"number"},"description":"Point to look at, instead of yaw/pitch."},
                "fov":{"type":"number","description":"Vertical, default 70."},
                "size":{"type":"integer","maximum":1600,"description":"Width in px (cut: longest side), default 640."},
                @BOX@,
                "from":{"type":"string","enum":["n","e","s","w","top"],"description":"cut: side the camera stands on, default s."},
                "bright":{"type":"boolean","description":"Ignore darkness. Default true for cut only; saved views show real light, so a broken lamp is a change."},
                "solid":{"type":"boolean","description":"Wire boxes: invisible collision red, climbable green, interactions yellow, players cyan."},
                "save":{"type":"string","description":"Store as view NAME (letters, digits, _ -)."},
                "compare":{"type":"string","description":"View NAME or *; other arguments are not needed."},
                "points":{"type":"array","items":{"type":"array","items":{"type":"integer"}},"maxItems":20,"description":"Pixels [x,y] to identify."},
                "grid":{"type":"integer","maximum":6,"description":"Identify an n x n raster of points."}}}},
             {"name":"walk","description":"Where a survival player can get from a point (steps, jumps, gaps, drops, ladders), which interactions can be clicked and why not, invisible footholds, route to a point. Closed doors block and are named.",
              "inputSchema":{"type":"object","properties":{
                "from":{"type":"array","items":{"type":"number"},"description":"Feet x,y,z; default the player's."},
                "to":{"type":"array","items":{"type":"number"}},
                @BOX@,
                "reach":{"type":"number","description":"Default 3.0 (survival entity reach)."}}}},
             {"name":"perf","description":"Client frame time (mean, 1% worst) with and without display entities, server tick, heaviest item_display models. About 2*seconds+2. points: up to 12 [x,y,z,yaw,pitch] in one call, a line each plus the worst in detail; player is put back.",
              "inputSchema":{"type":"object","properties":{"seconds":{"type":"number","description":"Per measurement, default 3."},"top":{"type":"integer","description":"Models listed, default 15."},"points":{"type":"array","items":{"type":"array","items":{"type":"number"}},"maxItems":12}}}},
             {"name":"run_command","description":"Run any server command as op, e.g. \\"time set day\\". Returns its output. NOT undoable.",
              "inputSchema":{"type":"object","properties":{"command":{"type":"string"}},"required":["command"]}},
             {"name":"batch","description":"Several actions in one call, in order. step: {tool,args} | {cmd:\\"command\\"} | {wait:\\"if score ...\\",timeout:s} (/execute condition, polled each tick) | {sleep:s}. Pictures go into one numbered sheet (sheet:false = separate). Short numbered text, repeats collapse.",
              "inputSchema":{"type":"object","properties":{"steps":{"type":"array","items":{"type":"object"}},"sheet":{"type":"boolean","description":"Default true."},"stop_on_error":{"type":"boolean","description":"Default true."},"timeout":{"type":"number","description":"Whole batch, s, default 300, max 600."}},"required":["steps"]}},
             {"name":"skip","description":"Run server ticks as fast as possible, so timers and cutscenes need no real waiting. Reports time and tick rate.",
              "inputSchema":{"type":"object","properties":{"ticks":{"type":"integer","maximum":12000,"description":"Default 12000 with until."},"until":{"type":"string","description":"/execute condition: stop at the first tick where it holds."}}}},
             {"name":"reload","description":"/reload and, on a client, resource reload including the world's resources.zip; waits and lists missing models/textures and datapack errors. Default both.",
              "inputSchema":{"type":"object","properties":{"data":{"type":"boolean"},"resources":{"type":"boolean"}}}},
             {"name":"scene","description":"Text answer to what is around: room size and exits with what is behind, doors, ladders, stairs, light, interactions and named things with direction, distance, visible or hidden by what, hand reach. Use before look.",
              "inputSchema":{"type":"object","properties":{"from":{"type":"array","items":{"type":"number"},"description":"Eye x,y,z; default the player's."},"radius":{"type":"integer","maximum":48,"description":"Default 24."},"dimension":{"type":"string"}}}},
             {"name":"undo","description":"Revert the last builds (30 kept). Restores blocks and their block entity data (chest items).",
              "inputSchema":{"type":"object","properties":{"steps":{"type":"integer","minimum":1,"description":"Default 1."}}}}
            ]""".replace("@BOX@", BOX);

    private record Change(ServerLevel level, BlockPos pos, BlockState old, CompoundTag nbt) {}

    private final MinecraftServer server;
    // Touched only on the server thread.
    private final Deque<List<Change>> history = new ArrayDeque<>();
    private int historySize;

    Tools(MinecraftServer server) {
        this.server = server;
    }

    JsonObject list() {
        JsonObject r = new JsonObject();
        r.add("tools", JsonParser.parseString(SCHEMAS));
        return r;
    }

    JsonObject call(String name, JsonObject args) {
        try {
            if (name.equals("batch")) return batch(args);
            if (name.equals("skip")) return skip(args, SKIP_MILLIS);
            if (name.equals("reload"))
                return result(Reload.run(server, flag(args, "data", true), flag(args, "resources", true)), false);
            if (name.equals("view")) return view(args);
            if (name.equals("look")) return look(args);
            if (name.equals("perf"))
                return FMLEnvironment.dist == Dist.CLIENT ? result(Perf.run(args, server), false) : noClient("perf");
            String text = server.submit(() -> switch (name) {
                case "get_players" -> getPlayers();
                case "terrain" -> terrain(args);
                case "get_blocks" -> getBlocks(args);
                case "find_blocks" -> findBlocks(args);
                case "build" -> build(args);
                case "run_command" -> runCommand(args);
                case "undo" -> undo(args);
                case "walk" -> walk(args);
                case "scene" -> scene(args);
                default -> throw new IllegalArgumentException("Unknown tool: " + name);
            }).get(60, TimeUnit.SECONDS);
            return result(text, false);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            return result(cause.getMessage() != null ? cause.getMessage() : cause.toString(), true);
        } catch (TimeoutException e) {
            return result("Timed out after 60s; the operation may still finish in game.", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result("Interrupted", true);
        } catch (RuntimeException e) {
            return result(e.getMessage() != null ? e.getMessage() : e.toString(), true);
        }
    }

    /** Only the snapshot runs on the server thread, so the game does not freeze while the picture is drawn. */
    private JsonObject view(JsonObject a) throws InterruptedException, ExecutionException, TimeoutException {
        String from = a.has("from") ? a.get("from").getAsString() : "se";
        int size = a.has("size") ? Math.max(128, Math.min(1024, a.get("size").getAsInt())) : 512;
        Viewer viewer = server.submit(() -> {
            Box b = Box.of(a, MAX_VIEW);
            requireLoaded(level(a), b.x1, b.z1, b.x2, b.z2);
            return new Viewer(level(a), b.x1, b.y1, b.z1, b.x2, b.y2, b.z2);
        }).get(60, TimeUnit.SECONDS);
        Viewer.Picture pic = viewer.render(from, size);
        return picture(pic.caption(), pic.png());
    }

    private String walk(JsonObject a) {
        if (FMLEnvironment.dist == Dist.CLIENT) Look.init();
        return Walk.run(level(a), a);
    }

    private static JsonObject noClient(String tool) {
        return result(tool + " needs a game client in the same process; this is a dedicated server.", true);
    }

    private String scene(JsonObject a) {
        if (FMLEnvironment.dist == Dist.CLIENT) Look.init();
        return Around.run(level(a), a);
    }

    static boolean flag(JsonObject a, String key, boolean otherwise) {
        return a.has(key) ? a.get(key).getAsBoolean() : otherwise;
    }

    private static String viewName(JsonObject a, String key, boolean all) {
        String name = a.get(key).getAsString();
        if (!VIEW_NAME.matcher(name).matches() && !(all && name.equals("*")))
            throw new IllegalArgumentException("Bad view name '" + name + "': letters, digits, _ and - only, at most 64");
        return name;
    }

    private JsonObject look(JsonObject a) throws InterruptedException, ExecutionException, TimeoutException {
        String save = a.has("save") ? viewName(a, "save", false) : null;
        String compare = a.has("compare") ? viewName(a, "compare", true) : null;
        if (FMLEnvironment.dist != Dist.CLIENT) return noClient("look");
        if (compare != null) {
            // Asked for only once per call, and off the render thread.
            Supplier<List<Scene.Thing>> things = Suppliers.memoize(this::nearThings)::get;
            Regress.Answer answer = Regress.compare(views(), compare, things);
            return answer.png() == null ? result(answer.text(), false) : picture(answer.text(), answer.png());
        }
        // Serialising every display costs; only the overlay and pixel names need them.
        List<Scene.Thing> things = save != null || a.has("points") || a.has("grid") || flag(a, "solid", false) ? nearThings() : List.of();
        if (save != null) {
            Regress.Answer answer = Regress.save(views(), a, save, things);
            return picture(answer.text(), answer.png());
        }
        Look.Result pic = Look.run(a, things);
        return picture(pic.text(), pic.png());
    }

    /** Saved views belong to one world. */
    private Path views() {
        Path world = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().getFileName();
        return FMLPaths.GAMEDIR.get().resolve("mcpbridge_views").resolve(world.toString());
    }

    private List<Scene.Thing> nearThings() {
        var f = server.submit(() -> {
            List<ServerPlayer> players = server.getPlayerList().getPlayers();
            if (players.isEmpty()) throw new IllegalArgumentException("No player in the world yet");
            return Scene.things(players.get(0).serverLevel(), players.get(0).getBoundingBox().inflate(160), true);
        });
        try {
            return f.get(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted");
        } catch (ExecutionException e) {
            throw new IllegalArgumentException(e.getCause().getMessage());
        } catch (TimeoutException e) {
            throw new IllegalStateException("The server did not answer in time");
        }
    }

    private JsonObject skip(JsonObject a, long millis) throws InterruptedException, ExecutionException, TimeoutException {
        String until = a.has("until") ? a.get("until").getAsString() : null;
        int ticks = a.has("ticks") ? a.get("ticks").getAsInt() : until != null ? MAX_SKIP : 0;
        if (ticks < 1 || ticks > MAX_SKIP) throw new IllegalArgumentException("ticks must be 1.." + MAX_SKIP);
        Ticks.Done d = ticks(until, ticks, true, millis);
        String text = String.format(Locale.ROOT, "%s%d ticks in %.1f s (%.0f ticks/s)", until == null ? "ran " : d.met() ? "condition holds after " : "condition still false after ",
                d.ticks(), d.seconds(), d.ticks() / Math.max(d.seconds(), .001));
        if (d.timedOut()) text += ", stopped by the time limit" + (d.ticks() == 0 ? " (is the game paused?)" : "");
        return result(text, d.timedOut() || until != null && !d.met());
    }

    private Ticks.Done ticks(String until, int max, boolean fast, long millis) throws InterruptedException, ExecutionException, TimeoutException {
        boolean client = FMLEnvironment.dist == Dist.CLIENT;
        Look.Paused pause = client ? Look.unpause() : null;
        try {
            return Ticks.run(server, until, max, fast, millis);
        } finally {
            if (client) Look.restorePause(pause);
        }
    }

    /** One line of a batch report; identical neighbours are joined. */
    private static final class Line {
        final int from;
        int to;
        final String body;

        Line(int number, String body) {
            from = to = number;
            this.body = body;
        }
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    private JsonObject batch(JsonObject a) throws InterruptedException {
        JsonArray steps = required(a, "steps").getAsJsonArray();
        boolean sheet = flag(a, "sheet", true), stop = flag(a, "stop_on_error", true);
        double limit = a.has("timeout") ? Math.max(1, Math.min(600, a.get("timeout").getAsDouble())) : 300;
        long end = System.currentTimeMillis() + (long) (limit * 1000);
        for (JsonElement e : steps)
            if (e.getAsJsonObject().has("tool") && e.getAsJsonObject().get("tool").getAsString().equals("batch"))
                throw new IllegalArgumentException("batch inside batch is not allowed");
        List<Line> lines = new ArrayList<>();
        List<JsonObject> images = new ArrayList<>();
        List<String> captions = new ArrayList<>();
        boolean failed = false;
        String halt = null;
        int i = 0;
        while (i < steps.size() && halt == null) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException(); // the world is closing
            long left = end - System.currentTimeMillis();
            if (left <= 0) {
                halt = "time limit of " + Walk.fmt(limit) + " s";
                break;
            }
            JsonObject step = steps.get(i++).getAsJsonObject();
            String body;
            boolean error = false;
            try {
                if (step.has("cmd")) {
                    Command c = server.submit(() -> command(step.get("cmd").getAsString())).get(60, TimeUnit.SECONDS);
                    error = c.failed;
                    String out = c.output.replace('\n', ' ');
                    body = "/" + cut(step.get("cmd").getAsString().replaceFirst("^/", ""), 60) + " => " + cut(out, error ? 500 : 120);
                } else if (step.has("wait")) {
                    double s = step.has("timeout") ? Math.max(0, Math.min(60, step.get("timeout").getAsDouble())) : 30;
                    Ticks.Done d = ticks(step.get("wait").getAsString(), Integer.MAX_VALUE, false, Math.min(left, (long) (s * 1000)));
                    error = !d.met();
                    body = "wait " + cut(step.get("wait").getAsString(), 60) + ": " + (d.met() ? d.ticks() + " ticks" : "TIMEOUT after " + d.ticks() + " ticks");
                } else if (step.has("sleep")) {
                    double s = Math.max(0, Math.min(60, step.get("sleep").getAsDouble()));
                    Thread.sleep(Math.min(left, (long) (s * 1000)));
                    body = "slept " + Walk.fmt(s) + " s";
                } else {
                    String tool = required(step, "tool").getAsString();
                    JsonObject args = step.has("args") ? step.getAsJsonObject("args") : new JsonObject();
                    JsonObject r = tool.equals("skip") ? skip(args, Math.min(left, SKIP_MILLIS)) : call(tool, args);
                    error = r.get("isError").getAsBoolean();
                    body = tool + ": ";
                    for (JsonElement c : r.getAsJsonArray("content")) {
                        JsonObject item = c.getAsJsonObject();
                        if (item.get("type").getAsString().equals("text")) body += cut(item.get("text").getAsString(), 4000);
                        else {
                            images.add(item);
                            captions.add(i + " " + tool);
                        }
                    }
                }
            } catch (ExecutionException e) {
                error = true;
                body = String.valueOf(e.getCause().getMessage());
            } catch (TimeoutException e) {
                error = true;
                body = "timed out; it may still finish in game";
            } catch (RuntimeException e) {
                error = true;
                body = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            if (error) {
                body = "ERROR " + body;
                failed = true;
                if (stop) halt = "stopped at the error";
            }
            Line last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
            if (last != null && last.body.equals(body)) last.to = i;
            else lines.add(new Line(i, body));
        }
        StringBuilder text = new StringBuilder();
        for (Line l : lines)
            text.append(text.length() == 0 ? "" : "\n").append(l.from).append(l.to > l.from ? "-" + l.to : "").append(' ').append(l.body)
                    .append(l.to > l.from ? " x" + (l.to - l.from + 1) : "");
        if (halt != null && i < steps.size()) text.append("\n").append(halt).append(", steps ").append(i + 1).append("..").append(steps.size()).append(" not run");
        JsonObject r = result(text.toString(), failed);
        JsonArray content = r.getAsJsonArray("content");
        if (!sheet || images.size() == 1) images.forEach(content::add);
        else if (!images.isEmpty()) {
            List<BufferedImage> pictures = images.stream().map(x -> Sheet.read(Base64.getDecoder().decode(x.get("data").getAsString()))).toList();
            content.add(picture("", Sheet.png(Sheet.contact(pictures, captions))).getAsJsonArray("content").get(1));
        }
        return r;
    }

    private static JsonObject picture(String text, byte[] png) {
        JsonObject r = result(text, false);
        JsonObject img = new JsonObject();
        img.addProperty("type", "image");
        img.addProperty("data", Base64.getEncoder().encodeToString(png));
        img.addProperty("mimeType", "image/png");
        r.getAsJsonArray("content").add(img);
        return r;
    }

    private static JsonObject result(String text, boolean isError) {
        JsonObject item = new JsonObject();
        item.addProperty("type", "text");
        item.addProperty("text", text);
        JsonArray content = new JsonArray();
        content.add(item);
        JsonObject r = new JsonObject();
        r.add("content", content);
        r.addProperty("isError", isError);
        return r;
    }

    private String getPlayers() {
        JsonArray arr = new JsonArray();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", p.getGameProfile().getName());
            o.addProperty("dimension", p.serverLevel().dimension().location().toString());
            o.add("pos", xyz(p.blockPosition()));
            o.addProperty("facing", p.getDirection().getName());
            HitResult hit = p.pick(64, 1f, false);
            if (hit.getType() == HitResult.Type.BLOCK) o.add("looking_at", xyz(((BlockHitResult) hit).getBlockPos()));
            arr.add(o);
        }
        return arr.toString();
    }

    private String terrain(JsonObject a) {
        ServerLevel level = level(a);
        int ax = coord(required(a, "x1"), 'x'), az = coord(required(a, "z1"), 'z'), bx = coord(required(a, "x2"), 'x'), bz = coord(required(a, "z2"), 'z');
        int x1 = Math.min(ax, bx), x2 = Math.max(ax, bx), z1 = Math.min(az, bz), z2 = Math.max(az, bz);
        long side = Math.max((long) x2 - x1, (long) z2 - z1) + 1;
        if (side > MAX_TERRAIN) throw new IllegalArgumentException("Area side is " + side + ", max is " + MAX_TERRAIN);
        int step = a.has("step") ? (int) Math.max(1, Math.min(MAX_TERRAIN, a.get("step").getAsLong())) : (int) ((side + 63) / 64);
        long size = ((z2 - z1) / step + 1L) * ((x2 - x1) / step + 2L);
        if (size + 600 > MAX_TEXT) throw new IllegalArgumentException("Map would be about " + size + " characters, use a bigger step");

        List<int[]> rows = new ArrayList<>();
        Map<String, Integer> surface = new HashMap<>();
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        boolean gap = false;
        for (int z = z1; z <= z2; z += step) {
            int[] row = new int[(x2 - x1) / step + 1];
            for (int i = 0; i < row.length; i++) {
                int x = x1 + i * step;
                int y = level.hasChunk(x >> 4, z >> 4) ? level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1 : Integer.MIN_VALUE;
                if (y < level.getMinBuildHeight()) { // not loaded, or nothing but void
                    row[i] = GAP;
                    gap = true;
                    continue;
                }
                BlockState top = level.getBlockState(new BlockPos(x, y, z));
                surface.merge(describe(top.getBlock().defaultBlockState()), 1, Integer::sum);
                min = Math.min(min, y);
                max = Math.max(max, y);
                row[i] = top.getFluidState().is(FluidTags.WATER) ? WATER : y;
            }
            rows.add(row);
        }
        if (min > max) min = max = 0;
        // Tall areas get several blocks per character instead of running out of characters.
        int unit = (max - min) / HEIGHT_CHARS.length() + 1;
        StringBuilder out = new StringBuilder("base y=" + min + ", top y=" + max + ", digits " + HEIGHT_CHARS + ", one unit = " + unit + " block(s)"
                + (gap ? ", space = not loaded or void" : "")
                + "\nfirst character x=" + x1 + " z=" + z1 + ", step " + step + ", right=+x, down=+z\nsurface:");
        surface.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(6)
                .forEach(e -> out.append(' ').append(e.getKey()).append(' ').append(e.getValue()));
        for (int[] row : rows) {
            out.append('\n');
            for (int y : row) out.append(y == GAP ? ' ' : y == WATER ? '~' : HEIGHT_CHARS.charAt((y - min) / unit));
        }
        if (out.length() > MAX_TEXT) throw new IllegalArgumentException("Map is " + out.length() + " characters, use a bigger step");
        return out.toString();
    }

    private String getBlocks(JsonObject a) {
        ServerLevel level = level(a);
        Box box = Box.of(a, MAX_SCAN);
        requireLoaded(level, box.x1, box.z1, box.x2, box.z2);
        Map<BlockState, Character> palette = new LinkedHashMap<>();
        StringBuilder layers = new StringBuilder();
        String previous = null;
        int from = 0;
        for (int y = box.y1; y <= box.y2 + 1; y++) {
            String layer = y > box.y2 ? null : layer(level, box, y, palette);
            if (layer != null && layer.equals(previous)) continue;
            if (previous != null) {
                int last = y - 1 - box.y1;
                layers.append("\ny=").append(from).append(last > from ? ".." + last : "").append(previous);
            }
            previous = layer;
            from = y - box.y1;
        }
        StringBuilder out = new StringBuilder("origin " + box.x1 + " " + box.y1 + " " + box.z1 + " (.=air)");
        palette.forEach((state, c) -> out.append('\n').append(c).append(" = ").append(describe(state)).append(state.hasBlockEntity() ? "  (has block entity, contents not shown)" : ""));
        out.append(layers);
        if (out.length() > MAX_TEXT)
            throw new IllegalArgumentException("Result is " + out.length() + " characters, max is " + MAX_TEXT + ". Read a smaller box, or use view/terrain.");
        return out.toString();
    }

    private static String layer(ServerLevel level, Box box, int y, Map<BlockState, Character> palette) {
        StringBuilder out = new StringBuilder();
        String previous = null;
        int repeats = 0;
        for (int z = box.z1; z <= box.z2 + 1; z++) {
            String row = null;
            if (z <= box.z2) {
                StringBuilder b = new StringBuilder();
                for (int x = box.x1; x <= box.x2; x++) {
                    BlockState s = level.getBlockState(new BlockPos(x, y, z));
                    b.append(s.isAir() ? '.' : palette.computeIfAbsent(s, k -> paletteChar(palette.size())).charValue());
                }
                row = b.toString();
                if (row.equals(previous)) {
                    repeats++;
                    continue;
                }
            }
            if (previous != null) out.append('\n').append(previous).append(repeats > 1 ? "*" + repeats : "");
            previous = row;
            repeats = 1;
        }
        return out.toString();
    }

    private static char paletteChar(int i) {
        return i < PALETTE_CHARS.length() ? PALETTE_CHARS.charAt(i) : (char) (0x4E00 + i - PALETTE_CHARS.length());
    }

    /** Shortest text that parses back to the same state: no minecraft: prefix, only non-default properties. */
    private static String describe(BlockState s) {
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(s.getBlock());
        String name = id.getNamespace().equals("minecraft") ? id.getPath() : id.toString();
        BlockState def = s.getBlock().defaultBlockState();
        String props = s.getProperties().stream().filter(p -> !s.getValue(p).equals(def.getValue(p)))
                .map(p -> p.getName() + "=" + valueName(s, p)).collect(Collectors.joining(","));
        return props.isEmpty() ? name : name + "[" + props + "]";
    }

    private static <T extends Comparable<T>> String valueName(BlockState s, Property<T> p) {
        return p.getName(s.getValue(p));
    }

    private static <T extends Comparable<T>> String valueNames(Property<T> p) {
        return p.getPossibleValues().stream().map(p::getName).collect(Collectors.joining("|"));
    }

    private String findBlocks(JsonObject a) {
        String[] words = required(a, "query").getAsString().toLowerCase(Locale.ROOT).trim().split("\\s+");
        List<Block> found = BuiltInRegistries.BLOCK.stream().filter(b -> {
            String id = BuiltInRegistries.BLOCK.getKey(b).toString();
            return Arrays.stream(words).allMatch(id::contains);
        }).toList();
        if (found.isEmpty()) return "No blocks match";
        // Grouped by mod so the namespace is printed once.
        Map<String, List<String>> byMod = new LinkedHashMap<>();
        for (Block b : found.subList(0, Math.min(found.size(), MAX_FOUND))) {
            ResourceLocation id = BuiltInRegistries.BLOCK.getKey(b);
            byMod.computeIfAbsent(id.getNamespace(), k -> new ArrayList<>()).add(id.getPath());
        }
        StringBuilder out = new StringBuilder();
        byMod.forEach((mod, ids) -> out.append(mod).append(": ").append(String.join(" ", ids)).append('\n'));
        if (found.size() > MAX_FOUND) out.append(found.size() - MAX_FOUND).append(" more, add a word\n");
        if (found.size() == 1) {
            BlockState def = found.get(0).defaultBlockState();
            for (Property<?> p : def.getProperties())
                out.append(p.getName()).append('=').append(valueNames(p)).append(" (default ").append(valueName(def, p)).append(")\n");
        }
        return out.toString().trim();
    }

    private String build(JsonObject a) {
        ServerLevel level = level(a);
        // Everything is parsed here, so one bad line can't leave a half-built structure.
        Map<BlockPos, BlockState> plan = new Blueprint(level, a).blocks;
        Set<Long> chunks = new HashSet<>();
        for (BlockPos p : plan.keySet())
            if (chunks.add(ChunkPos.asLong(p))) requireLoaded(level, p.getX(), p.getZ(), p.getX(), p.getZ());
        List<Change> changes = new ArrayList<>();
        try {
            plan.forEach((pos, state) -> put(level, pos, state, changes));
        } finally {
            record(changes); // also when a modded block throws midway, so undo still works
        }
        StringBuilder lost = new StringBuilder();
        int missing = 0;
        for (Map.Entry<BlockPos, BlockState> e : plan.entrySet()) {
            if (level.getBlockState(e.getKey()).is(e.getValue().getBlock())) continue;
            if (++missing <= 5) lost.append("\n").append(describe(e.getValue())).append(" at ").append(e.getKey().toShortString());
        }
        return "Changed " + changes.size() + " of " + plan.size() + " blocks"
                + (missing == 0 ? "" : ". " + missing + " did not stay (no support or outside the world):" + lost);
    }

    private String runCommand(JsonObject a) {
        String out = command(required(a, "command").getAsString()).output;
        return out.length() <= MAX_OUTPUT ? out : out.substring(0, MAX_OUTPUT) + "... (" + (out.length() - MAX_OUTPUT) + " more characters)";
    }

    private record Command(String output, boolean failed) {}

    private Command command(String command) {
        StringBuilder out = new StringBuilder();
        boolean[] worked = {false};
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component c) { out.append(c.getString()).append('\n'); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        CommandSourceStack src = server.createCommandSourceStack().withSource(sink).withPermission(4)
                .withCallback((context, success, result) -> worked[0] |= success);
        server.getCommands().performPrefixedCommand(src, command);
        // Silence is not a failure (execute with nothing matched); a message without any success is.
        return new Command(out.isEmpty() ? "(no output)" : out.toString().trim(), !worked[0] && !out.isEmpty());
    }

    private String undo(JsonObject a) {
        int steps = a.has("steps") ? a.get("steps").getAsInt() : 1;
        int ops = 0, blocks = 0, failed = 0;
        for (; ops < steps && !history.isEmpty(); ops++) {
            List<Change> changes = history.pop();
            historySize -= changes.size();
            for (int i = changes.size() - 1; i >= 0; i--) {
                Change c = changes.get(i);
                try {
                    c.level.setBlock(c.pos, c.old, Block.UPDATE_CLIENTS);
                    if (c.nbt != null) {
                        BlockEntity be = c.level.getBlockEntity(c.pos);
                        if (be != null) {
                            be.load(c.nbt);
                            be.setChanged();
                        }
                    }
                    blocks++;
                } catch (RuntimeException e) { // one broken block must not lose the rest of the entry
                    failed++;
                    McpBridge.LOG.error("Undo failed at {}", c.pos, e);
                }
            }
        }
        return "Reverted " + ops + " operation(s), " + blocks + " blocks restored" + (failed == 0 ? "" : ", " + failed + " failed (see log)")
                + ". " + history.size() + " left in history.";
    }

    private static void put(ServerLevel level, BlockPos pos, BlockState state, List<Change> changes) {
        if (level.isOutsideBuildHeight(pos)) return;
        // Like /setblock: connect to blocks that are already there. Air means a missing support or other half, keep the block then.
        BlockState shaped = Block.updateFromNeighbourShapes(state, level, pos);
        if (!shaped.isAir()) state = shaped;
        BlockState old = level.getBlockState(pos);
        if (old == state) return;
        BlockEntity be = level.getBlockEntity(pos);
        CompoundTag nbt = be == null ? null : be.saveWithFullMetadata();
        if (be != null) Clearable.tryClear(be); // like /setblock: no item drops
        // UPDATE_CLIENTS: neighbors change shape (fences, panes) but redstone is not triggered while building.
        if (level.setBlock(pos, state, Block.UPDATE_CLIENTS)) changes.add(new Change(level, pos, old, nbt));
        else if (nbt != null) be.load(nbt);
    }

    private void record(List<Change> changes) {
        if (changes.isEmpty()) return;
        history.push(changes);
        historySize += changes.size();
        while (history.size() > 1 && (history.size() > UNDO_DEPTH || historySize > MAX_UNDO_CHANGES)) historySize -= history.removeLast().size();
    }

    /** Never loads or generates chunks. */
    static void requireLoaded(ServerLevel level, int x1, int z1, int x2, int z2) {
        for (int cx = x1 >> 4; cx <= x2 >> 4; cx++)
            for (int cz = z1 >> 4; cz <= z2 >> 4; cz++)
                if (!level.hasChunk(cx, cz)) throw new IllegalArgumentException("Area is not loaded, the player must be closer");
    }

    static int coord(JsonElement e, char axis) {
        return coord(e.getAsLong(), axis);
    }

    static int coord(long v, char axis) {
        long max = axis == 'y' ? MAX_Y : MAX_XZ;
        if (Math.abs(v) > max) throw new IllegalArgumentException(axis + " " + v + " is out of range, max is " + max);
        return (int) v;
    }

    private ServerLevel level(JsonObject a) {
        if (a.has("dimension")) {
            ResourceLocation id = new ResourceLocation(a.get("dimension").getAsString());
            ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
            if (level == null) throw new IllegalArgumentException("Unknown dimension: " + id);
            return level;
        }
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        return players.isEmpty() ? server.overworld() : players.get(0).serverLevel();
    }

    static BlockState parse(String block) {
        try {
            return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK.asLookup(), block, false).blockState();
        } catch (CommandSyntaxException e) {
            throw new IllegalArgumentException("Bad block '" + block + "': " + e.getMessage());
        }
    }

    static JsonElement required(JsonObject a, String key) {
        if (!a.has(key)) throw new IllegalArgumentException("Missing argument: " + key);
        return a.get(key);
    }

    private static JsonArray xyz(BlockPos p) {
        JsonArray arr = new JsonArray();
        arr.add(p.getX());
        arr.add(p.getY());
        arr.add(p.getZ());
        return arr;
    }

    private record Box(int x1, int y1, int z1, int x2, int y2, int z2) {
        static Box of(JsonObject a, int maxVolume) {
            int ax = coord(required(a, "x1"), 'x'), ay = coord(required(a, "y1"), 'y'), az = coord(required(a, "z1"), 'z');
            int bx = coord(required(a, "x2"), 'x'), by = coord(required(a, "y2"), 'y'), bz = coord(required(a, "z2"), 'z');
            Box box = new Box(Math.min(ax, bx), Math.min(ay, by), Math.min(az, bz), Math.max(ax, bx), Math.max(ay, by), Math.max(az, bz));
            long volume = (long) (box.x2 - box.x1 + 1) * (box.y2 - box.y1 + 1) * (box.z2 - box.z1 + 1);
            if (volume > maxVolume) throw new IllegalArgumentException("Box has " + volume + " blocks, max is " + maxVolume);
            return box;
        }
    }
}
