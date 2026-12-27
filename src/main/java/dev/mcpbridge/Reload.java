package dev.mcpbridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** /reload plus, on a client, a resource reload that re-reads the world's resources.zip. */
final class Reload {
    private static final int TIMEOUT = 180, MAX_LINES = 20;
    private static final Pattern IMPORTANT = Pattern.compile("(?i)model|texture|function|pars|couldn't|failed to load");

    /** Collects warnings and errors while attached to the root logger. */
    private static final class Tap extends AbstractAppender {
        final Map<String, Integer> lines = Collections.synchronizedMap(new LinkedHashMap<>());

        Tap() {
            super("mcpbridge-reload", null, null, true, Property.EMPTY_ARRAY);
        }

        @Override
        public void append(LogEvent e) {
            if (!e.getLevel().isMoreSpecificThan(Level.WARN)) return;
            String s = e.getMessage().getFormattedMessage();
            if (s.startsWith("Can't keep up")) return; // the reload itself
            Throwable t = e.getThrown();
            if (t != null) {
                while (t.getCause() != null) t = t.getCause();
                s += ": " + t.getMessage();
            }
            s = s.replaceAll("\\s+", " ").trim();
            lines.merge(s.length() > 220 ? s.substring(0, 220) + "..." : s, 1, Integer::sum);
        }
    }

    static String run(MinecraftServer server, boolean data, boolean resources) throws InterruptedException {
        Logger root = (Logger) LogManager.getRootLogger();
        Tap tap = new Tap();
        tap.start();
        root.addAppender(tap);
        StringBuilder out = new StringBuilder();
        try {
            if (data) out.append(timed("data", () -> data(server)));
            if (resources) out.append(FMLEnvironment.dist == Dist.CLIENT ? timed("resources", () -> Client.resources(server))
                    : "resources: no client here, only data can be reloaded\n");
        } finally {
            root.removeAppender(tap);
            tap.stop();
        }
        List<Map.Entry<String, Integer>> lines;
        synchronized (tap.lines) {
            lines = new ArrayList<>(tap.lines.entrySet());
        }
        lines.sort(Comparator.comparing(e -> !IMPORTANT.matcher(e.getKey()).find()));
        out.append(lines.isEmpty() ? "no warnings or errors logged" : "warnings and errors logged:");
        for (var e : lines.subList(0, Math.min(MAX_LINES, lines.size())))
            out.append("\n ").append(e.getKey()).append(e.getValue() > 1 ? " x" + e.getValue() : "");
        if (lines.size() > MAX_LINES) out.append("\n ... ").append(lines.size() - MAX_LINES).append(" more in the log");
        return out.toString();
    }

    private interface Step {
        String run() throws Exception;
    }

    private static String timed(String what, Step step) throws InterruptedException {
        long start = System.nanoTime();
        String note;
        try {
            note = step.run();
        } catch (InterruptedException e) {
            throw e;
        } catch (TimeoutException e) {
            note = "still not finished after " + TIMEOUT + " s";
        } catch (Exception e) {
            McpBridge.LOG.error("Reload of {} failed", what, e);
            note = "FAILED: " + (e.getCause() != null ? e.getCause() : e);
        }
        return String.format(Locale.ROOT, "%s: %.1f s%s\n", what, (System.nanoTime() - start) / 1e9, note.isEmpty() ? "" : ", " + note);
    }

    /** What /reload does, but with a future to wait for. */
    private static String data(MinecraftServer server) throws InterruptedException, ExecutionException, TimeoutException {
        server.submit(() -> {
            PackRepository packs = server.getPackRepository();
            Collection<String> selected = new ArrayList<>(packs.getSelectedIds());
            packs.reload();
            Collection<String> disabled = server.getWorldData().getDataConfiguration().dataPacks().getDisabled();
            for (String id : packs.getAvailableIds())
                if (!disabled.contains(id) && !selected.contains(id)) selected.add(id);
            return server.reloadResources(selected);
        }).get(60, TimeUnit.SECONDS).get(TIMEOUT, TimeUnit.SECONDS);
        return "";
    }

    /** Separate so that a dedicated server never loads client classes. */
    private static final class Client {
        static String resources(MinecraftServer server) throws Exception {
            Minecraft mc = Minecraft.getInstance();
            Path zip = server.getWorldPath(LevelResource.MAP_RESOURCE_FILE);
            boolean world = Files.isRegularFile(zip);
            // Registering the world pack again also picks up a zip that appeared after the world was opened.
            CompletableFuture<?> done = Look.submit(() -> world ? mc.getDownloadedPackSource().setServerPack(zip.toFile(), PackSource.WORLD)
                    : mc.reloadResourcePacks());
            long end = System.currentTimeMillis() + TIMEOUT * 1000L;
            // A failed reload never completes the future: the overlay is gone then.
            for (int idle = 0; !done.isDone(); Thread.sleep(250)) {
                if (System.currentTimeMillis() > end) throw new TimeoutException();
                idle = Look.submit(() -> mc.getOverlay() instanceof LoadingOverlay) ? 0 : idle + 1;
                if (idle > 20) return "FAILED, see the errors below";
            }
            done.get();
            return world ? "world resources.zip re-read" : "no resources.zip in the world folder";
        }
    }
}
