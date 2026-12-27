package dev.mcpbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector4f;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Client only: saved views of look and their comparison with the world as it is now. */
final class Regress {
    private static final int CHUNKS = 3;

    record Answer(String text, byte[] png) {}

    static Answer save(Path dir, JsonObject a, String name, List<Scene.Thing> things) throws InterruptedException {
        Look.Frame first = Look.frame(a, things, true);
        Thread.sleep(600); // textures animate and things move between the two
        JsonObject camera = first.camera();
        Look.Frame second = Look.frame(camera, things, true);
        JsonObject meta = new JsonObject();
        meta.add("camera", camera);
        meta.addProperty("time", Look.submit(Regress::timeOfDay));
        meta.addProperty("dimension", Look.submit(() -> Minecraft.getInstance().level.dimension().location().toString()));
        meta.add("chunks", array(Look.submit(() -> chunks(camera))));
        meta.add("unstable", array(Sheet.tiles(first.picture(), second.picture())));
        byte[] png = Sheet.png(first.picture());
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(name + ".png"), png);
            Files.writeString(dir.resolve(name + ".json"), meta.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Answer("saved view " + name + ", " + first.text(), png);
    }

    static Answer compare(Path dir, String name, Supplier<List<Scene.Thing>> things) throws InterruptedException {
        if (!name.equals("*")) return one(dir, name, things, true);
        List<String> names = new ArrayList<>(saved(dir)), old = saved(dir.getParent());
        old.stream().filter(n -> !names.contains(n)).forEach(names::add);
        if (names.isEmpty()) throw new IllegalArgumentException("No saved views in this world");
        StringBuilder out = new StringBuilder();
        int changed = 0, skipped = 0;
        for (String n : names) {
            String line;
            try {
                line = one(dir, n, things, false).text();
            } catch (RuntimeException e) { // one broken view must not hide the others
                line = n + ": NOT COMPARED, " + e.getMessage();
            }
            if (line.equals(n + ": unchanged")) continue;
            if (line.startsWith(n + ": NOT COMPARED")) skipped++;
            else changed++;
            out.append('\n').append(line);
        }
        return new Answer(names.size() + " views: " + changed + " changed, " + skipped + " not compared, "
                + (names.size() - changed - skipped) + " unchanged" + out, null);
    }

    private static List<String> saved(Path folder) {
        try (Stream<Path> files = Files.isDirectory(folder) ? Files.list(folder) : Stream.<Path>empty()) {
            return files.map(p -> p.getFileName().toString()).filter(f -> f.endsWith(".json")).map(f -> f.substring(0, f.length() - 5)).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Answer one(Path dir, String name, Supplier<List<Scene.Thing>> things, boolean picture) throws InterruptedException {
        JsonObject meta;
        BufferedImage old;
        try {
            // 1.3.0 kept views of all worlds together and drew them full bright.
            if (!Files.exists(dir.resolve(name + ".json")) && Files.exists(dir.getParent().resolve(name + ".json")))
                return new Answer(name + ": NOT COMPARED, saved by an older version, save it again", null);
            if (!Files.exists(dir.resolve(name + ".json"))) throw new IllegalArgumentException("No saved view " + name);
            meta = JsonParser.parseString(Files.readString(dir.resolve(name + ".json"))).getAsJsonObject();
            old = Sheet.read(Files.readAllBytes(dir.resolve(name + ".png")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String not = Look.submit(() -> missing(meta));
        if (not != null) return new Answer(name + ": NOT COMPARED, " + not, null);
        JsonObject camera = meta.getAsJsonObject("camera");
        List<Scene.Thing> overlay = camera.get("solid").getAsBoolean() ? things.get() : List.of();
        Look.Frame now = Look.frame(camera, overlay, true);
        if (now.picture().getWidth() != old.getWidth() || now.picture().getHeight() != old.getHeight())
            return new Answer(name + ": NOT COMPARED, saved picture has another size", null);
        Set<Integer> unstable = new HashSet<>();
        meta.getAsJsonArray("unstable").forEach(e -> unstable.add(e.getAsInt()));
        Set<Integer> changed = Sheet.tiles(old, now.picture());
        changed.removeAll(unstable);
        if (!changed.isEmpty()) { // particles and passing mobs: it must differ twice
            Thread.sleep(500);
            now = Look.frame(camera, overlay, true);
            changed.retainAll(Sheet.tiles(old, now.picture()));
        }
        if (changed.isEmpty()) return new Answer(name + ": unchanged", null);
        Rectangle box = Sheet.bounds(old, changed);
        StringBuilder text = new StringBuilder(name + ": " + String.format(Locale.ROOT, "%.1f", Sheet.percent(old, now.picture(), changed))
                + "% changed, box " + box.x + "," + box.y + ".." + (box.x + box.width) + "," + (box.y + box.height)
                + " of " + old.getWidth() + "x" + old.getHeight());
        List<String> in = new ArrayList<>();
        for (Scene.Thing t : things.get()) {
            Vec3 p = t.interaction() ? t.box().getCenter() : t.pos();
            for (int i = 0; i < now.shots().size(); i++) {
                Look.Shot s = now.shots().get(i);
                Vector4f c = s.clip(p);
                if (c.w <= 0 || c.z < -c.w || c.z > c.w) continue;
                int[] xy = s.screen(c);
                if (xy[0] < 0 || xy[1] < 0 || xy[0] >= s.w || xy[1] >= s.h || !box.contains(xy[0] + i % 2 * s.w, xy[1] + i / 2 * s.h)) continue;
                in.add(t.describe());
                break;
            }
        }
        if (!in.isEmpty())
            text.append("; in it: ").append(String.join("; ", in.subList(0, Math.min(6, in.size())))).append(in.size() > 6 ? "; +" + (in.size() - 6) : "");
        long then = meta.get("time").getAsLong(), time = Look.submit(Regress::timeOfDay);
        if (!camera.get("bright").getAsBoolean() && Math.abs(then - time) > 500)
            text.append("; the time of day differs (").append(then).append(" saved, ").append(time).append(" now), which changes sky light");
        if (!picture) return new Answer(text.toString(), null);
        return new Answer(text + "\npicture: old | new", Sheet.png(Sheet.pair(old, now.picture(), box)));
    }

    private static long timeOfDay() {
        return Minecraft.getInstance().level.getDayTime() % 24000;
    }

    /** Why the view cannot be drawn faithfully now, or null. Render thread. */
    private static String missing(JsonObject meta) {
        var level = Minecraft.getInstance().level;
        if (level == null) return "the client is not in a world";
        String dimension = meta.get("dimension").getAsString();
        if (!level.dimension().location().toString().equals(dimension)) return "saved in " + dimension;
        JsonArray c = meta.getAsJsonArray("chunks");
        int absent = 0;
        for (int i = 0; i < c.size(); i += 2)
            if (!level.getChunkSource().hasChunk(c.get(i).getAsInt(), c.get(i + 1).getAsInt())) absent++;
        if (absent == 0) return null;
        JsonObject camera = meta.getAsJsonObject("camera");
        return absent + " chunks of the view are not loaded, move the player closer to "
                + (camera.has("pos") ? camera.get("pos") : "[" + camera.get("x1") + "," + camera.get("y1") + "," + camera.get("z1") + "]");
    }

    /** Loaded chunks the view depends on, as x,z pairs: the cut box, or what is near and not behind the eye. Render thread. */
    private static List<Integer> chunks(JsonObject camera) {
        var source = Minecraft.getInstance().level.getChunkSource();
        List<Integer> out = new ArrayList<>();
        int x1, z1, x2, z2;
        Vec3 eye = null, ahead = null;
        if (camera.has("pos")) {
            JsonArray p = camera.getAsJsonArray("pos");
            eye = new Vec3(p.get(0).getAsDouble(), 0, p.get(2).getAsDouble());
            if (camera.get("mode").getAsString().equals("eye")) ahead = Vec3.directionFromRotation(0, camera.get("yaw").getAsFloat());
            x1 = ((int) Math.floor(eye.x) >> 4) - CHUNKS;
            z1 = ((int) Math.floor(eye.z) >> 4) - CHUNKS;
            x2 = x1 + 2 * CHUNKS;
            z2 = z1 + 2 * CHUNKS;
        } else {
            x1 = Math.min(camera.get("x1").getAsInt(), camera.get("x2").getAsInt()) >> 4;
            z1 = Math.min(camera.get("z1").getAsInt(), camera.get("z2").getAsInt()) >> 4;
            x2 = Math.max(camera.get("x1").getAsInt(), camera.get("x2").getAsInt()) >> 4;
            z2 = Math.max(camera.get("z1").getAsInt(), camera.get("z2").getAsInt()) >> 4;
        }
        for (int x = x1; x <= x2; x++)
            for (int z = z1; z <= z2; z++) {
                if (ahead != null && new Vec3(x * 16 + 8 - eye.x, 0, z * 16 + 8 - eye.z).dot(ahead) < -12) continue;
                if (source.hasChunk(x, z)) {
                    out.add(x);
                    out.add(z);
                }
            }
        return out;
    }

    private static JsonArray array(Collection<Integer> values) {
        JsonArray a = new JsonArray();
        values.forEach(a::add);
        return a;
    }
}
