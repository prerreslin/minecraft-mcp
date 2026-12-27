package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestAssertException;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Talks to the bridge over HTTP like a real client. Run: ./gradlew runGameTestServer, pictures land in run/. */
@GameTestHolder(McpBridge.MODID)
@PrefixGameTestTemplate(false)
public class BridgeTest {
    @GameTest(templateNamespace = "minecraft", template = "igloo/top", timeoutTicks = 1_000_000)
    public static void everyTool(GameTestHelper helper) {
        // The test world is normal terrain, so build high in the air where nothing is.
        BlockPos o = new BlockPos(helper.absolutePos(BlockPos.ZERO).getX(), 260, helper.absolutePos(BlockPos.ZERO).getZ());
        // Off the server thread, because the bridge answers from it.
        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
            check(o);
            walk(o);
            automation(o);
            audit(o);
        });
        // Not onEachTick: that books every tick up to the timeout and each tick walks the million entries.
        helper.startSequence().thenWaitUntil(() -> {
            if (!run.isDone()) throw new GameTestAssertException("still running");
            run.join();
        }).thenSucceed();
    }

    private static void check(BlockPos o) {
        String origin = "\"origin\":[" + o.getX() + "," + o.getY() + "," + o.getZ() + "]";
        String palette = "\"palette\":{\"A\":\"stone_bricks\",\"B\":\"oak_stairs[facing=east]\",\"C\":\"glass\"}";
        String layers = "y=0\nAAAAA*4\ny=1..2\nAB..C\nA....*2\nAAACA";

        // Round trip: get_blocks prints what build was given, so both use the same axes.
        expect(call("build", "{" + origin + "," + palette + ",\"layers\":\"" + layers.replace("\n", "\\n") + "\"}"), "of 60 blocks");
        String read = call("get_blocks", box(o, 0, 0, 0, 4, 2, 3));
        expect(read, "A = stone_bricks\nB = oak_stairs[facing=east]\nC = glass\n" + layers);

        // 90 clockwise moves (1,0) to (3,1) and turns east into south; flipx turns it into west.
        call("build", "{" + origin + ",\"ops\":[\"copy 0 0 0 4 2 3 10 0 0 90\",\"copy 0 0 0 4 2 3 20 0 0 flipx\"]}");
        expect(call("get_blocks", box(o, 13, 1, 1, 13, 1, 1)), "oak_stairs[facing=south]");
        expect(call("get_blocks", box(o, 23, 1, 0, 23, 1, 0)), "oak_stairs[facing=west]");
        call("undo", "{}");
        expect(call("get_blocks", box(o, 10, 0, 0, 24, 2, 4)), "(.=air)\ny=0..2\n...............*5");

        // One bad op and nothing at all is placed.
        expect(call("build", "{" + origin + ",\"ops\":[\"set gold_block 0 9 0\",\"fill nonsense_block 0 0 0 1 1 1\"]}"), "Bad block");
        expect(call("get_blocks", box(o, 0, 9, 0, 0, 9, 0)), "(.=air)\ny=0\n.");
        expect(call("build", "{" + origin + ",\"ops\":[\"fill stone 0 0 0 999 999 999\"]}"), "max is 250000");
        expect(call("build", "{" + origin + ",\"ops\":[\"fill stone 0 0\"]}"), "Wrong or missing number");
        expect(call("build", "{" + origin + ",\"ops\":[\"set stone 0 900 0\"]}"), "1 did not stay");

        expect(call("build", "{" + origin + ",\"ops\":[\"frobnicate stone 0 0 0\"]}"), "unknown op");
        expect(call("build", "{" + origin + ",\"palette\":{\" \":\"stone\"}}"), "Palette key");

        // Container contents survive a build over them and an undo, and nothing is dropped.
        String chest = (o.getX() + 7) + " " + o.getY() + " " + (o.getZ() + 7);
        call("run_command", "{\"command\":\"setblock " + chest + " chest\"}");
        call("run_command", "{\"command\":\"data merge block " + chest + " {Items:[{Slot:0b,id:'minecraft:diamond',Count:3b}]}\"}");
        expect(call("get_blocks", box(o, 7, 0, 7, 7, 0, 7)), "A = chest  (has block entity");
        expect(call("build", "{" + origin + ",\"ops\":[\"set stone 7 0 7\"]}"), "Changed 1 of 1");
        expect(call("run_command", "{\"command\":\"execute if entity @e[type=item,x=" + (o.getX() + 7) + ",y=" + o.getY() + ",z=" + (o.getZ() + 7) + ",distance=..6]\"}"), "Test failed");
        call("undo", "{}");
        expect(call("run_command", "{\"command\":\"data get block " + chest + " Items\"}"), "minecraft:diamond");
        call("run_command", "{\"command\":\"setblock " + chest + " air\"}");

        // A pane connects to a wall that was there first.
        call("build", "{" + origin + ",\"ops\":[\"set stone 7 0 7\"]}");
        call("build", "{" + origin + ",\"ops\":[\"set glass_pane 8 0 7\"]}");
        expect(call("get_blocks", box(o, 6, 0, 6, 9, 0, 8)), "glass_pane[west=true]");
        call("undo", "{\"steps\":2}");

        // Bad areas are refused fast, without loading anything.
        expect(call("get_blocks", "{\"x1\":-2000000000,\"y1\":0,\"z1\":0,\"x2\":2000000000,\"y2\":0,\"z2\":0}"), "out of range");
        long t0 = System.nanoTime();
        int far = o.getX() + 1_000_000;
        expect(call("get_blocks", "{\"x1\":" + far + ",\"y1\":0,\"z1\":0,\"x2\":" + (far + 5) + ",\"y2\":3,\"z2\":5}"), "Area is not loaded");
        expect(call("view", "{\"x1\":" + far + ",\"y1\":0,\"z1\":0,\"x2\":" + (far + 5) + ",\"y2\":3,\"z2\":5}"), "Area is not loaded");
        expect(call("build", "{\"origin\":[" + far + ",100,0],\"ops\":[\"set stone 0 0 0\"]}"), "Area is not loaded");
        expect(call("terrain", "{\"x1\":" + far + ",\"z1\":0,\"x2\":" + (far + 3) + ",\"z2\":3}"), "not loaded");
        if (System.nanoTime() - t0 > 5_000_000_000L) throw new AssertionError("unloaded area was not refused quickly");

        expect(call("find_blocks", "{\"query\":\"dark_oak stairs\"}"), "facing=north|south|west|east");
        expect(call("terrain", "{\"x1\":" + o.getX() + ",\"z1\":" + o.getZ() + ",\"x2\":" + (o.getX() + 9) + ",\"z2\":" + (o.getZ() + 9) + "}"), "right=+x");

        // A scene to look at.
        expect(call("build", "{" + origin + ",\"palette\":{\"W\":\"stone_bricks*4|cracked_stone_bricks|andesite\"},\"ops\":["
                + "\"fill grass_block -14 -1 -14 14 -1 14\",\"fill . 0 0 0 4 2 3\",\"cylinder W 0 0 0 6 6 14 hollow\",\"cylinder W 0 13 0 7 7 2 walls\","
                + "\"cone dark_oak_planks 0 15 0 8 8 11\",\"fill . -1 1 6 1 3 6\",\"set lantern 2 4 7 -2 4 7\",\"fill glass_pane 6 6 -1 6 9 1\","
                + "\"fill oak_log 11 0 -9 11 3 -9\",\"ellipsoid oak_leaves[persistent=true] 11 6 -9 3 3 3\","
                + "\"line spruce_fence -14 0 14 14 0 14\",\"fill water -13 -1 -13 -8 -1 -8\",\"fill oak_stairs[facing=north] -1 0 7 1 0 7\"]}"), "Changed");
        String scene = box(o, -14, -1, -14, 14, 27, 14);
        String cut = box(o, -14, -1, -14, 14, 8, 14); // open top: look inside the tower
        call("view", cut.substring(0, cut.length() - 1) + ",\"from\":\"sw\"}");
        for (String from : new String[]{"se", "nw", "s", "top"})
            call("view", scene.substring(0, scene.length() - 1) + ",\"from\":\"" + from + "\"}");
        McpBridge.LOG.info("BRIDGE TEST: scene as text is {} characters", call("get_blocks", scene).length());
    }

    private static String box(BlockPos o, int x1, int y1, int z1, int x2, int y2, int z2) {
        return "{\"x1\":" + (o.getX() + x1) + ",\"y1\":" + (o.getY() + y1) + ",\"z1\":" + (o.getZ() + z1)
                + ",\"x2\":" + (o.getX() + x2) + ",\"y2\":" + (o.getY() + y2) + ",\"z2\":" + (o.getZ() + z2) + "}";
    }

    /** A floor high in the air with a ladder, a high and a low interaction, a gap and an invisible step. */
    private static void walk(BlockPos o) {
        BlockPos w = o.above(30);
        int x = w.getX(), y = w.getY(), z = w.getZ();
        call("build", "{\"origin\":[" + x + "," + y + "," + z + "],\"ops\":[\"fill . -1 -2 -1 17 8 6\",\"fill stone 0 -1 0 10 -1 4\",\"fill stone 13 -1 0 17 -1 4\","
                + "\"fill stone 0 0 0 0 3 0\",\"fill ladder[facing=east] 1 0 0 1 3 0\",\"set barrier 15 0 2\"]}");
        String kill = "{\"command\":\"kill @e[type=interaction,x=" + x + ",y=" + y + ",z=" + z + ",distance=..30]\"}";
        call("run_command", kill); // left by a failed run
        String at = x + 7.5 + " " + (y + 5.2) + " " + (z + 2.5);
        call("run_command", "{\"command\":\"summon interaction " + at + " {width:1f,height:1f,Tags:[walk_high]}\"}");
        call("run_command", "{\"command\":\"summon interaction " + (x + 3.5) + " " + y + " " + (z + 3.5) + " {width:1f,height:1f,Tags:[walk_low]}\"}");
        String args = "\"from\":[" + (x + 2.5) + "," + y + "," + (z + 2.5) + "],\"x1\":" + (x - 1) + ",\"y1\":" + (y - 2) + ",\"z1\":" + (z - 1)
                + ",\"x2\":" + (x + 17) + ",\"y2\":" + (y + 8) + ",\"z2\":" + (z + 6);
        String ladder = call("walk", "{" + args + ",\"to\":[" + (x + .5) + "," + (y + 4) + "," + (z + .5) + "]}");
        expect(ladder, "Route to");
        expect(ladder, "climb");
        expect(line(ladder, "walk_high"), "NO: nearest standing point");
        expect(line(ladder, "walk_high"), "needs up");
        expect(line(ladder, "walk_low"), "REACHABLE");
        expect(ladder, "stand on barrier");
        expect(call("walk", "{" + args + ",\"to\":[" + (x + 14.5) + "," + y + "," + (z + 2.5) + "]}"), "jump gap");
        expect(call("walk", "{" + args + ",\"to\":[" + (x + 7.5) + "," + (y + 5) + "," + (z + 2.5) + "]}"), "NOT reachable");
        call("run_command", kill);
        call("undo", "{}");

        expect(call("look", "{}"), "dedicated server");
        expect(call("perf", "{}"), "dedicated server");
    }

    /** batch, wait, skip, scene, names and what a server without a client answers. */
    private static void automation(BlockPos o) {
        expect(call("batch", "{\"steps\":[{\"cmd\":\"time set 100\"},{\"cmd\":\"time set 100\"},{\"sleep\":0.1},{\"cmd\":\"nonsense\"},{\"cmd\":\"say no\"}]}"), "1-2 /time set 100 => ");
        String stopped = call("batch", "{\"steps\":[{\"cmd\":\"nonsense\"},{\"cmd\":\"say no\"}]}");
        expect(stopped, "1 ERROR");
        expect(stopped, "steps 2..2 not run");
        expect(call("batch", "{\"stop_on_error\":false,\"steps\":[{\"tool\":\"look\"},{\"cmd\":\"say yes\"}]}"), "2 /say yes");
        expect(call("batch", "{\"steps\":[{\"tool\":\"batch\",\"args\":{\"steps\":[]}}]}"), "not allowed");

        call("run_command", "{\"command\":\"scoreboard objectives add mcpt dummy\"}");
        call("run_command", "{\"command\":\"scoreboard players set #t mcpt 0\"}");
        expect(call("batch", "{\"steps\":[{\"wait\":\"if score #t mcpt matches 1\",\"timeout\":1}]}"), "TIMEOUT after");
        expect(call("batch", "{\"steps\":[{\"wait\":\"if score #t mcpt matches 0\"}]}"), "0 ticks");
        expect(call("batch", "{\"steps\":[{\"wait\":\"if nonsense\"}]}"), "Bad execute condition");

        String time = call("run_command", "{\"command\":\"time query gametime\"}");
        expect(call("skip", "{\"ticks\":600}"), "ran 600 ticks");
        long passed = number(call("run_command", "{\"command\":\"time query gametime\"}")) - number(time);
        if (passed < 600) throw new AssertionError("skip ran only " + passed + " ticks");
        expect(call("skip", "{\"until\":\"if score #t mcpt matches 0\"}"), "holds after 0 ticks");
        expect(call("skip", "{\"until\":\"if score #t mcpt matches 1\",\"ticks\":40}"), "still false after 40 ticks");
        expect(call("skip", "{\"ticks\":99999}"), "1..12000");
        call("run_command", "{\"command\":\"scoreboard objectives remove mcpt\"}");

        // A closed room with a door to a second one and something to click.
        BlockPos r = o.above(50);
        int x = r.getX(), y = r.getY(), z = r.getZ();
        call("build", "{\"origin\":[" + x + "," + y + "," + z + "],\"ops\":[\"fill stone 0 0 0 12 4 6 hollow\",\"fill stone 6 0 0 6 4 6\","
                + "\"set oak_door[facing=east,half=lower] 6 1 3\",\"set oak_door[facing=east,half=upper] 6 2 3\",\"set lantern 2 1 2\",\"set barrier 3 2 3\"]}");
        String at = x + 4.5 + " " + (y + 1) + " " + (z + 3.5);
        call("run_command", "{\"command\":\"summon interaction " + at + " {Tags:[scene_test]}\"}");
        String scene = call("scene", "{\"from\":[" + (x + 2.5) + "," + (y + 2.6) + "," + (z + 3.5) + "],\"radius\":12}");
        call("run_command", "{\"command\":\"kill @e[tag=scene_test]\"}");
        call("undo", "{}");
        expect(scene, "room: 5x3x5");
        expect(scene, "oak_door closed");
        expect(scene, "-> room 5x3x5");
        expect(line(scene, "scene_test"), "visible");
        expect(line(scene, "scene_test"), "hand yes");
        if (scene.length() > 2500) throw new AssertionError("scene is " + scene.length() + " characters");

        for (String bad : new String[]{"../x", "a/b", "", "a.b"}) {
            expect(call("look", "{\"save\":\"" + bad + "\"}"), "Bad view name");
            expect(call("look", "{\"compare\":\"" + bad + "\"}"), "Bad view name");
        }
        expect(call("look", "{\"compare\":\"*\"}"), "dedicated server");
        expect(call("look", "{\"save\":\"ok_1\"}"), "dedicated server");
        expect(call("perf", "{\"points\":[[0,0,0,0,0]]}"), "dedicated server");
        expect(call("reload", "{\"data\":true,\"resources\":true}"), "only data");

        BufferedImage a = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), b = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        b.setRGB(1, 1, -1); // a lone pixel is not a change
        if (!Sheet.tiles(a, b).isEmpty()) throw new AssertionError("noise counted as a change");
        for (int i = 16; i < 24; i++) for (int j = 8; j < 16; j++) b.setRGB(i, j, -1);
        expect(Sheet.bounds(a, Sheet.tiles(a, b)).toString(), "x=16,y=8,width=8,height=8");
        if (Sheet.contact(List.of(a, b, a), List.of("1", "2", "3")).getWidth() != 128) throw new AssertionError("contact sheet width");
    }

    /** Stopping under a running request, content type, output cap, and walk naming a door. */
    private static void audit(BlockPos o) {
        try {
            CompletableFuture<Boolean> started = new CompletableFuture<>(), interrupted = new CompletableFuture<>();
            var http = McpBridge.serve(McpBridge.PORT + 100, ex -> {
                started.complete(true);
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    interrupted.complete(true);
                }
            });
            HttpClient.newHttpClient().sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + (McpBridge.PORT + 100) + "/mcp")).build(), HttpResponse.BodyHandlers.ofString());
            started.get(5, TimeUnit.SECONDS);
            long t0 = System.nanoTime();
            McpBridge.close(http);
            if (System.nanoTime() - t0 > 3_000_000_000L) throw new AssertionError("stopping waited for the request");
            interrupted.get(3, TimeUnit.SECONDS);

            int status = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + McpBridge.PORT + "/mcp"))
                    .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode();
            if (status != 415) throw new AssertionError("text/plain got " + status);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        call("run_command", "{\"command\":\"summon marker " + o.getX() + " " + o.getY() + " " + o.getZ() + " {Tags:[long_" + "x".repeat(6000) + "]}\"}");
        String data = call("run_command", "{\"command\":\"data get entity @e[type=marker,limit=1]\"}");
        call("run_command", "{\"command\":\"kill @e[type=marker]\"}");
        expect(data, "more characters)");

        BlockPos r = o.below(30); // above o there is no room left under the build limit
        int x = r.getX(), y = r.getY(), z = r.getZ();
        call("build", "{\"origin\":[" + x + "," + y + "," + z + "],\"ops\":[\"fill stone 0 0 0 8 4 4 hollow\",\"fill stone 4 0 0 4 4 4\","
                + "\"set oak_door[facing=east,half=lower] 4 1 2\",\"set oak_door[facing=east,half=upper] 4 2 2\"]}");
        String walk = call("walk", "{\"from\":[" + (x + 2.5) + "," + (y + 1) + "," + (z + 2.5) + "],\"to\":[" + (x + 6.5) + "," + (y + 1) + "," + (z + 2.5) + "]}");
        call("undo", "{}");
        expect(walk, "NOT reachable");
        expect(walk, "behind closed oak_door " + (x + 4) + " " + (y + 1) + " " + (z + 2));
    }

    private static long number(String text) {
        return Long.parseLong(text.replaceAll("[^0-9]", ""));
    }

    private static String line(String text, String part) {
        return text.lines().filter(l -> l.contains(part)).findFirst().orElse("no line with " + part + " in:\n" + text);
    }

    private static void expect(String text, String part) {
        if (!text.contains(part)) throw new AssertionError("expected '" + part + "' in:\n" + text);
    }

    private static String call(String tool, String args) {
        try {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + args + "}}";
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + McpBridge.PORT + "/mcp"))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            long start = System.nanoTime();
            String res = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString()).body();
            JsonArray content = JsonParser.parseString(res).getAsJsonObject().getAsJsonObject("result").getAsJsonArray("content");
            String text = content.get(0).getAsJsonObject().get("text").getAsString();
            McpBridge.LOG.info("BRIDGE TEST {} {} ms: {}", tool, (System.nanoTime() - start) / 1_000_000, text.length() > 900 ? text.substring(0, 900) : text);
            if (content.size() > 1) {
                byte[] png = Base64.getDecoder().decode(content.get(1).getAsJsonObject().get("data").getAsString());
                Files.write(Path.of("view-" + text.split("[ ,]")[1] + ".png"), png);
            }
            return text;
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
