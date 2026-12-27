package dev.mcpbridge;

import com.mojang.logging.LogUtils;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Mod(McpBridge.MODID)
public class McpBridge {
    public static final String MODID = "mcpbridge";
    static final Logger LOG = LogUtils.getLogger();
    static final int PORT = Integer.getInteger("mcpbridge.port", 25599);

    private HttpServer http;
    /** Set while perf has the player elsewhere as a spectator. Server thread only. */
    static volatile Runnable putBack;

    public McpBridge() {
        MinecraftForge.EVENT_BUS.register(this);
    }

    static void putBack() {
        Runnable r = putBack;
        putBack = null;
        if (r != null) r.run();
    }

    /**
     * Requests run on their own thread: HttpServer.stop() joins the dispatcher thread from the server thread,
     * and a request running there while it waits for the server thread would freeze the game.
     */
    static HttpServer serve(int port, HttpHandler handler) throws IOException {
        // Loopback only: run_command executes with op permissions.
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port), 0);
        http.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mcpbridge");
            t.setDaemon(true);
            return t;
        }));
        http.createContext("/mcp", handler);
        http.start();
        return http;
    }

    /** Interrupts the request in progress, so that a skip, wait or sleep ends now. */
    static void close(HttpServer http) {
        http.stop(0);
        ((ExecutorService) http.getExecutor()).shutdownNow();
    }

    @SubscribeEvent
    public void onLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        putBack(); // before the player is saved
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        try {
            http = serve(PORT, new McpHandler(new Tools(event.getServer())));
            LOG.info("MCP Bridge listening on http://127.0.0.1:{}/mcp", PORT);
        } catch (IOException e) {
            LOG.error("MCP Bridge could not bind port {}", PORT, e);
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        putBack();
        if (http != null) {
            close(http);
            http = null;
        }
    }
}
