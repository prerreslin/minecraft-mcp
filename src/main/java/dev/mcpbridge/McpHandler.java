package dev.mcpbridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** MCP Streamable HTTP transport, JSON responses only (no SSE stream). */
final class McpHandler implements HttpHandler {
    private static final Pattern LOCAL_ORIGIN = Pattern.compile("https?://(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?");

    private final Tools tools;

    McpHandler(Tools tools) {
        this.tools = tools;
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        try {
            // Blocks DNS-rebinding / web pages posting to localhost.
            String origin = ex.getRequestHeaders().getFirst("Origin");
            if (origin != null && !LOCAL_ORIGIN.matcher(origin).matches()) {
                send(ex, 403, null);
                return;
            }
            if (!"POST".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().add("Allow", "POST");
                send(ex, 405, null);
                return;
            }
            // A web page can post text/plain across origins without asking first, not JSON.
            String type = ex.getRequestHeaders().getFirst("Content-Type");
            if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                send(ex, 415, null);
                return;
            }
            JsonObject req;
            try {
                req = JsonParser.parseString(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (RuntimeException e) {
                send(ex, 400, error(JsonNull.INSTANCE, -32700, "Parse error"));
                return;
            }
            if (!req.has("id")) {
                send(ex, 202, null);
                return;
            }
            send(ex, 200, dispatch(req));
        } catch (Throwable e) {
            McpBridge.LOG.error("MCP request failed", e);
            send(ex, 500, null);
        } finally {
            ex.close();
        }
    }

    private JsonObject dispatch(JsonObject req) {
        JsonElement id = req.get("id");
        String method = req.has("method") ? req.get("method").getAsString() : "";
        JsonObject params = req.has("params") ? req.getAsJsonObject("params") : new JsonObject();
        JsonObject result = switch (method) {
            case "initialize" -> initialize(params);
            case "ping" -> new JsonObject();
            case "tools/list" -> tools.list();
            case "tools/call" -> tools.call(
                    params.get("name").getAsString(),
                    params.has("arguments") ? params.getAsJsonObject("arguments") : new JsonObject());
            default -> null;
        };
        if (result == null) return error(id, -32601, "Method not found: " + method);
        JsonObject res = new JsonObject();
        res.addProperty("jsonrpc", "2.0");
        res.add("id", id);
        res.add("result", result);
        return res;
    }

    private static JsonObject initialize(JsonObject params) {
        JsonObject r = new JsonObject();
        // Only basic tools are used, which every protocol revision supports, so echo the client's version.
        r.addProperty("protocolVersion", params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : "2025-06-18");
        JsonObject caps = new JsonObject();
        caps.add("tools", new JsonObject());
        r.add("capabilities", caps);
        JsonObject info = new JsonObject();
        info.addProperty("name", "minecraft");
        info.addProperty("version", "1.3.1");
        r.add("serverInfo", info);
        r.addProperty("instructions", """
                Controls a live Minecraft 1.20.1 world. +x east, +z south, +y up.
                Checking: scene answers most questions without a picture; batch joins steps into one call; skip instead of waiting; look compare:"*" for regressions; reload after editing packs.
                Building: find_blocks for modded ids, one large build call (ops, layers, copy), view from two corners; never over existing builds unless asked, undo what went wrong.""");;
        return r;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message);
        JsonObject res = new JsonObject();
        res.addProperty("jsonrpc", "2.0");
        res.add("id", id);
        res.add("error", err);
        return res;
    }

    private static void send(HttpExchange ex, int status, JsonObject body) throws IOException {
        if (body == null) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }
}
