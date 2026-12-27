package dev.mcpbridge;

import com.mojang.brigadier.ParseResults;
import net.minecraft.Util;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** Watches server ticks for wait and skip; skip also makes the server run them without pauses. */
final class Ticks {
    record Done(boolean met, boolean timedOut, int ticks, double seconds) {}

    private static final class Job {
        MinecraftServer server;
        BooleanSupplier until;
        int max;
        boolean fast;
        volatile int ticks;
        final CompletableFuture<Boolean> met = new CompletableFuture<>();
    }

    private static volatile Job job;
    // SRG names; the helper maps them in a dev run.
    private static final Field NEXT_TICK = ObfuscationReflectionHelper.findField(MinecraftServer.class, "f_129726_");
    private static final Field FLOATING = ObfuscationReflectionHelper.findField(ServerGamePacketListenerImpl.class, "f_9737_");
    private static final Field FLOATING_VEHICLE = ObfuscationReflectionHelper.findField(ServerGamePacketListenerImpl.class, "f_9739_");

    static {
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ServerTickEvent e) -> {
            Job j = job;
            if (j == null || e.phase != TickEvent.Phase.END || e.getServer() != j.server) return;
            try {
                j.ticks++;
                if (j.fast) hurry(j.server);
                boolean met = j.until != null && j.until.getAsBoolean();
                if (met || j.ticks >= j.max) {
                    job = null;
                    j.met.complete(met);
                }
            } catch (Throwable t) { // never into the game loop
                job = null;
                j.met.completeExceptionally(t);
            }
        });
    }

    /**
     * The next tick is due now: the server does not sleep, and as it is never behind, vanilla skips no ticks.
     * The flying kick counts ticks, while the client sends its position in real time.
     */
    private static void hurry(MinecraftServer server) {
        try {
            NEXT_TICK.setLong(server, Util.getMillis());
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                FLOATING.setInt(p.connection, 0);
                FLOATING_VEHICLE.setInt(p.connection, 0);
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An "if ..." or "unless ..." tail of /execute. Server thread only. */
    static BooleanSupplier condition(MinecraftServer server, String condition) {
        String command = condition.startsWith("execute ") ? condition : "execute " + condition;
        CommandSourceStack source = server.createCommandSourceStack().withPermission(4).withSuppressedOutput();
        ParseResults<CommandSourceStack> parsed = server.getCommands().getDispatcher().parse(command, source);
        if (Commands.getParseException(parsed) != null || parsed.getContext().getLastChild().getCommand() == null)
            throw new IllegalArgumentException("Bad execute condition: " + condition);
        return () -> server.getCommands().performPrefixedCommand(source, command) > 0;
    }

    /** Call off the game threads. Stops when the condition holds, after max ticks, or after the real time limit. */
    static Done run(MinecraftServer server, String until, int max, boolean fast, long millis)
            throws InterruptedException, ExecutionException, TimeoutException {
        Job j = new Job();
        j.server = server;
        j.max = max;
        j.fast = fast;
        long start = System.nanoTime();
        try {
            server.submit(() -> {
                if (j.met.isDone()) return; // the caller gave up
                if (job != null) throw new IllegalArgumentException("Another skip or wait is running");
                if (until != null) j.until = condition(server, until);
                if (j.until != null && j.until.getAsBoolean()) j.met.complete(true);
                else {
                    job = j;
                    if (fast) hurry(server);
                }
            }).get(60, TimeUnit.SECONDS);
            boolean met = false, timedOut = false;
            try {
                met = j.met.get(millis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                timedOut = true;
            }
            return new Done(met, timedOut, j.ticks, (System.nanoTime() - start) / 1e9);
        } finally {
            j.met.cancel(false);
            if (job == j) job = null;
        }
    }
}
