package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Client only: frame times of the running game, with and without display entities, and what the displays draw. */
final class Perf {
    private static volatile List<Long> frames; // non-null while measuring
    private static long last;

    static {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.RenderTickEvent e) -> {
            if (e.phase != TickEvent.Phase.END) return;
            long now = System.nanoTime();
            List<Long> list = frames;
            if (list != null && last != 0) list.add(now - last);
            last = list == null ? 0 : now;
        });
    }

    private record Stats(double mean, double worst, int count) {
        String text() {
            return String.format(Locale.ROOT, "%.2f ms (%.0f fps), 1%% worst %.2f ms (%.0f fps), %d frames", mean, 1000 / mean, worst, 1000 / worst, count);
        }
    }

    private static final class Model {
        String key;
        int quads, loaded, drawn;
        final Set<String> tags = new TreeSet<>();
    }

    private static final int MAX_POINTS = 12;

    private record Report(double mean, String line, String text) {}

    private record Back(ServerPlayer player, ServerLevel level, Vec3 pos, float yaw, float pitch, GameType mode) {}

    /** Called off the game threads: it waits while the game runs. */
    static String run(JsonObject a, MinecraftServer server) {
        double seconds = a.has("seconds") ? Math.max(.5, Math.min(20, a.get("seconds").getAsDouble())) : a.has("points") ? 2 : 3;
        int top = a.has("top") ? Math.max(1, Math.min(50, a.get("top").getAsInt())) : 15;
        if (Minecraft.getInstance().level == null || Minecraft.getInstance().player == null)
            throw new IllegalArgumentException("The client is not in a world");
        // Once around everything: the game has to run between the points too.
        Look.Paused pause = Look.unpause();
        try {
            return a.has("points") ? points(a.getAsJsonArray("points"), seconds, top, server) : measureHere(seconds, top, server).text();
        } finally {
            Look.restorePause(pause);
        }
    }

    /** Moves the player, as a spectator, to every point and puts them back. */
    private static String points(JsonArray points, double seconds, int top, MinecraftServer server) {
        if (points.isEmpty() || points.size() > MAX_POINTS) throw new IllegalArgumentException("points: 1 to " + MAX_POINTS);
        List<double[]> list = new ArrayList<>();
        for (JsonElement e : points) {
            JsonArray p = e.getAsJsonArray();
            if (p.size() != 5) throw new IllegalArgumentException("A point is [x,y,z,yaw,pitch]");
            double[] v = new double[5];
            for (int i = 0; i < 5; i++) v[i] = p.get(i).getAsDouble();
            for (int i = 0; i < 3; i++) Tools.coord((long) v[i], "xyz".charAt(i));
            list.add(v);
        }
        Back back = await(server.submit(() -> {
            if (server.getPlayerList().getPlayers().isEmpty()) throw new IllegalArgumentException("No player in the world yet");
            ServerPlayer p = server.getPlayerList().getPlayers().get(0);
            return new Back(p, p.serverLevel(), p.position(), p.getYRot(), p.getXRot(), p.gameMode.getGameModeForPlayer());
        }));
        StringBuilder out = new StringBuilder();
        Report worst = null;
        int worstAt = 0;
        try {
            await(server.submit(() -> {
                McpBridge.putBack = () -> {
                    back.player.teleportTo(back.level, back.pos.x, back.pos.y, back.pos.z, back.yaw, back.pitch);
                    back.player.setGameMode(back.mode);
                };
                back.player.setGameMode(GameType.SPECTATOR);
            }));
            for (int i = 0; i < list.size(); i++) {
                double[] v = list.get(i);
                await(server.submit(() -> back.player.teleportTo(back.level, v[0], v[1], v[2], (float) v[3], (float) v[4])));
                settle(new Vec3(v[0], v[1], v[2]));
                Report r = measureHere(seconds, top, server);
                out.append(i + 1).append(' ').append(Walk.fmt(new Vec3(v[0], v[1], v[2]))).append(" yaw ").append(Walk.fmt(v[3]))
                        .append(" pitch ").append(Walk.fmt(v[4])).append(": ").append(r.line).append('\n');
                if (worst == null || r.mean > worst.mean) {
                    worst = r;
                    worstAt = i + 1;
                }
            }
        } finally {
            server.submit(McpBridge::putBack); // not waited for: the server may be closing
        }
        return out + "worst is point " + worstAt + ":\n" + worst.text;
    }

    /** Until the client is there and has built what it sees. */
    private static void settle(Vec3 target) {
        Minecraft mc = Minecraft.getInstance();
        long end = System.currentTimeMillis() + 8000;
        try {
            do Thread.sleep(500);
            while (System.currentTimeMillis() < end && !Look.submit(() -> mc.player.position().distanceToSqr(target) < 4 && mc.levelRenderer.hasRenderedAllChunks()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted");
        }
    }

    private static Report measureHere(double seconds, int top, MinecraftServer server) {
        Minecraft mc = Minecraft.getInstance();
        Stats with, without;
        Map<Field, Object> renderers = new HashMap<>();
        try {
            Look.submit(() -> {
                mc.getWindow().updateVsync(false);
                mc.getWindow().setFramerateLimit(260); // 260 = unlimited
                return null;
            });
            with = measure(seconds);
            Look.submit(() -> hideDisplays(mc.getEntityRenderDispatcher(), renderers));
            without = measure(seconds);
        } finally {
            frames = null;
            Look.submit(() -> {
                renderers.forEach((f, old) -> {
                    try {
                        f.set(mc.getEntityRenderDispatcher(), old);
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                });
                mc.getWindow().updateVsync(mc.options.enableVsync().get());
                mc.getWindow().setFramerateLimit(mc.options.framerateLimit().get());
                return null;
            });
        }

        Map<UUID, Model> displays = new HashMap<>();
        Map<String, Model> models = new LinkedHashMap<>();
        int[] total = Look.submit(() -> count(displays, models));
        // Tags are not sent to clients, ask the integrated server.
        await(server.submit(() -> {
            for (ServerLevel level : server.getAllLevels())
                displays.forEach((id, m) -> {
                    Entity e = level.getEntity(id);
                    if (e != null) m.tags.addAll(e.getTags());
                });
        }));

        StringBuilder out = new StringBuilder("frame: " + with.text()
                + "\nwithout display entities: " + without.text()
                + String.format(Locale.ROOT, "\ndisplays cost %.2f ms of %.2f ms (%.0f%%)", with.mean - without.mean, with.mean, 100 * (with.mean - without.mean) / with.mean)
                + String.format(Locale.ROOT, "\nserver tick: %.2f ms (budget 50)", server.getAverageTickTime())
                + "\nitem_display: " + total[0] + " loaded, " + total[1] + " drawn from here, " + total[2] + " quads per frame (" + total[3] + " loaded)"
                + "\ntop models by drawn quads (drawn x quads each = sum, loaded, model, tags):");
        models.values().stream().sorted(Comparator.<Model>comparingLong(m -> (long) m.drawn * m.quads).thenComparingLong(m -> (long) m.loaded * m.quads).reversed())
                .limit(top).forEach(m -> {
                    String tags = String.join(",", m.tags);
                    out.append("\n ").append(m.drawn).append(" x ").append(m.quads).append(" = ").append(m.drawn * m.quads).append(", ").append(m.loaded)
                            .append(" loaded, ").append(m.key).append(tags.isEmpty() ? "" : ", " + (tags.length() > 90 ? tags.substring(0, 90) + "..." : tags));
                });
        String line = String.format(Locale.ROOT, "%.2f ms (%.0f fps), 1%% worst %.2f ms, displays %.2f ms, %d drawn, %d quads",
                with.mean, 1000 / with.mean, with.worst, with.mean - without.mean, total[1], total[2]);
        return new Report(with.mean, line, out.toString());
    }

    /** Unlike join, ends when the request is interrupted. */
    private static <T> T await(Future<T> f) {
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

    private static Stats measure(double seconds) {
        try {
            Thread.sleep(700); // let the change settle
            frames = Collections.synchronizedList(new ArrayList<>());
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted");
        }
        long[] t;
        synchronized (frames) {
            t = frames.stream().mapToLong(Long::longValue).sorted().toArray();
        }
        frames = null;
        if (t.length == 0) throw new IllegalStateException("The client drew no frames (window minimized?)");
        int slow = Math.max(1, t.length / 100);
        return new Stats(Arrays.stream(t).average().orElse(0) / 1e6, Arrays.stream(t, t.length - slow, t.length).average().orElse(0) / 1e6, t.length);
    }

    /** Swaps the display renderers for the marker's, which draws nothing. */
    private static Void hideDisplays(EntityRenderDispatcher dispatcher, Map<Field, Object> saved) {
        try {
            for (Field f : Look.fields(EntityRenderDispatcher.class, Map.class)) {
                Map<Object, Object> map = new HashMap<>((Map<?, ?>) f.get(dispatcher));
                Object nothing = map.get(EntityType.MARKER);
                if (nothing == null) continue;
                saved.put(f, f.get(dispatcher));
                for (EntityType<?> type : List.of(EntityType.ITEM_DISPLAY, EntityType.BLOCK_DISPLAY, EntityType.TEXT_DISPLAY)) map.put(type, nothing);
                f.set(dispatcher, map);
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        if (saved.isEmpty()) throw new IllegalStateException("Entity renderer map not found");
        return null;
    }

    /** loaded, drawn, drawn quads, loaded quads. */
    private static int[] count(Map<UUID, Model> displays, Map<String, Model> models) {
        Minecraft mc = Minecraft.getInstance();
        Frustum frustum = null;
        try {
            for (Field f : Look.fields(LevelRenderer.class, Frustum.class))
                if (frustum == null) frustum = (Frustum) f.get(mc.levelRenderer);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        Vec3 eye = mc.gameRenderer.getMainCamera().getPosition();
        int[] total = new int[4];
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof Display.ItemDisplay)) continue;
            ItemStack stack = e.getSlot(0).get();
            int data = stack.hasTag() ? stack.getTag().getInt("CustomModelData") : 0;
            String key = stack.getItem() + (data != 0 ? " cmd=" + data : "");
            Model m = models.computeIfAbsent(key, k -> {
                Model n = new Model();
                n.key = k;
                n.quads = quads(mc.getItemRenderer().getModel(stack, mc.level, null, 0));
                return n;
            });
            displays.put(e.getUUID(), m);
            m.loaded++;
            total[0]++;
            total[3] += m.quads;
            if (frustum != null && mc.getEntityRenderDispatcher().shouldRender(e, frustum, eye.x, eye.y, eye.z)) {
                m.drawn++;
                total[1]++;
                total[2] += m.quads;
            }
        }
        return total;
    }

    private static int quads(BakedModel model) {
        RandomSource random = RandomSource.create(0);
        int n = model.getQuads(null, null, random).size();
        for (Direction d : Direction.values()) n += model.getQuads(null, d, random).size();
        return n;
    }
}
