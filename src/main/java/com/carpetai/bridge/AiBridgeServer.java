package com.carpetai.bridge;

import com.carpetai.CarpetAiMod;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.perception.WorldPerception;
import com.carpetai.skill.SkillManager;
import com.carpetai.waypoint.WaypointManager;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedded HTTP + Server-Sent Events (SSE) bridge bound to localhost so an external
 * AI agent can observe Minecraft events and invoke fake player actions safely.
 */
public class AiBridgeServer {
    private static final Gson GSON = new GsonBuilder().create();
    private static final int MAX_RECENT_EVENTS = 100;

    private final MinecraftServer mcServer;
    private final int port;
    private HttpServer httpServer;
    private ExecutorService executor;
    private final List<SseClient> sseClients = new CopyOnWriteArrayList<>();
    private final Deque<JsonObject> recentEvents = new ArrayDeque<>();
    private final AtomicLong eventSeq = new AtomicLong(0);

    public AiBridgeServer(MinecraftServer mcServer, int port) {
        this.mcServer = mcServer;
        this.port = port;
    }

    public void start() throws IOException {
        if (httpServer != null) {
            return;
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        httpServer.setExecutor(executor);

        httpServer.createContext("/health", this::handleHealth);
        httpServer.createContext("/bots", this::handleBots);
        httpServer.createContext("/action", this::handleAction);
        httpServer.createContext("/skills", this::handleSkills);
        httpServer.createContext("/skills/status", this::handleSkillsStatus);
        httpServer.createContext("/skill", this::handleSkillAction);
        httpServer.createContext("/perception", this::handlePerception);
        httpServer.createContext("/waypoints", this::handleWaypoints);
        httpServer.createContext("/events", this::handleEventsSse);
        httpServer.createContext("/events/recent", this::handleRecentEvents);

        httpServer.start();
        CarpetAiMod.LOGGER.info("Carpet AI Bridge listening on http://127.0.0.1:{}", port);
    }

    public void stop() {
        for (SseClient client : sseClients) {
            client.close();
        }
        sseClients.clear();
        if (httpServer != null) {
            httpServer.stop(0);
            httpServer = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        CarpetAiMod.LOGGER.info("Carpet AI Bridge stopped.");
    }

    public int getPort() {
        return port;
    }

    public int getSseClientCount() {
        return sseClients.size();
    }

    public void publishEvent(String eventType, JsonObject payload) {
        JsonObject envelope = new JsonObject();
        long id = eventSeq.incrementAndGet();
        envelope.addProperty("id", id);
        envelope.addProperty("type", eventType);
        envelope.addProperty("timestamp", Instant.now().toString());
        envelope.add("data", payload);

        synchronized (recentEvents) {
            recentEvents.addLast(envelope);
            while (recentEvents.size() > MAX_RECENT_EVENTS) {
                recentEvents.removeFirst();
            }
        }

        String sseFrame = "id: " + id + "\nevent: " + eventType + "\ndata: " + GSON.toJson(envelope) + "\n\n";
        byte[] bytes = sseFrame.getBytes(StandardCharsets.UTF_8);

        for (SseClient client : sseClients) {
            if (!client.send(bytes)) {
                sseClients.remove(client);
                client.close();
            }
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", true);
        obj.addProperty("port", port);
        obj.addProperty("sseClients", sseClients.size());
        obj.addProperty("serverRunning", mcServer.isRunning());
        sendJson(exchange, 200, obj);
    }

    private void handleBots(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        try {
            JsonArray bots = mcServer.submit(() -> FakePlayerController.listBotsJson(mcServer)).get(3, TimeUnit.SECONDS);
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.add("bots", bots);
            sendJson(exchange, 200, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Server query failed: " + e.getMessage()));
        }
    }

    private void handleAction(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonObject req;
        try {
            req = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            sendJson(exchange, 400, errorJson("Invalid JSON body: " + e.getMessage()));
            return;
        }

        try {
            JsonObject res = mcServer.submit(() -> FakePlayerController.executeAction(mcServer, req)).get(5, TimeUnit.SECONDS);
            int status = res.has("ok") && res.get("ok").getAsBoolean() ? 200 : 400;
            sendJson(exchange, status, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Server action execution failed: " + e.getMessage()));
        }
    }

    private void handleSkills(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        try {
            JsonObject res = mcServer.submit(() -> {
                JsonObject obj = new JsonObject();
                obj.addProperty("ok", true);
                obj.add("skills", SkillManager.get().listSkillsJson());
                obj.add("waypoints", WaypointManager.listJson());
                return obj;
            }).get(3, TimeUnit.SECONDS);
            sendJson(exchange, 200, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Skills query failed: " + e.getMessage()));
        }
    }

    private void handleSkillsStatus(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String botName = query.getOrDefault("bot", "").trim();
        boolean full = "true".equalsIgnoreCase(query.get("full")) || "1".equals(query.get("full"));

        try {
            JsonObject res = mcServer.submit(() -> {
                JsonObject obj = new JsonObject();
                obj.addProperty("ok", true);
                if (!botName.isBlank()) {
                    obj.add("state", SkillManager.get().botSkillStateJson(botName, full));
                } else {
                    JsonArray arr = new JsonArray();
                    for (var bot : FakePlayerController.getFakePlayers(mcServer)) {
                        arr.add(SkillManager.get().botSkillStateJson(bot.getName().getString(), full));
                    }
                    obj.add("bots", arr);
                }
                return obj;
            }).get(3, TimeUnit.SECONDS);
            sendJson(exchange, 200, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Skill status query failed: " + e.getMessage()));
        }
    }

    private void handleSkillAction(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonObject req;
        try {
            req = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            sendJson(exchange, 400, errorJson("Invalid JSON body: " + e.getMessage()));
            return;
        }
        try {
            JsonObject res = mcServer.submit(() -> FakePlayerController.executeSkillRequest(mcServer, req)).get(5, TimeUnit.SECONDS);
            int status = res.has("ok") && res.get("ok").getAsBoolean() ? 200 : 400;
            sendJson(exchange, status, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Skill execution failed: " + e.getMessage()));
        }
    }

    private void handlePerception(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String botName = query.getOrDefault("bot", "").trim();
        int radius = WorldPerception.DEFAULT_RADIUS;
        if (query.containsKey("radius")) {
            try {
                radius = Integer.parseInt(query.get("radius"));
            } catch (NumberFormatException ignored) {
            }
        }
        final int finalRadius = radius;
        try {
            JsonObject res = mcServer.submit(() -> {
                var targetBot = !botName.isBlank()
                        ? FakePlayerController.findFakePlayer(mcServer, botName)
                        : FakePlayerController.getFakePlayers(mcServer).stream().findFirst().orElse(null);
                if (targetBot == null) {
                    return errorJson(botName.isBlank() ? "No online fake players" : "Fake player not found: " + botName);
                }
                JsonObject obj = new JsonObject();
                obj.addProperty("ok", true);
                obj.add("perception", WorldPerception.perceive(targetBot, finalRadius));
                return obj;
            }).get(4, TimeUnit.SECONDS);
            int status = res.has("ok") && res.get("ok").getAsBoolean() ? 200 : 404;
            sendJson(exchange, status, res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Perception query failed: " + e.getMessage()));
        }
    }

    private void handleWaypoints(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.add("waypoints", WaypointManager.listJson());
        sendJson(exchange, 200, res);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> out = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return out;
        }
        for (String part : rawQuery.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8);
            String v = URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    private void handleRecentEvents(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        JsonArray arr = new JsonArray();
        synchronized (recentEvents) {
            for (JsonObject ev : recentEvents) {
                arr.add(ev);
            }
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.add("events", arr);
        sendJson(exchange, 200, res);
    }

    private void handleEventsSse(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.sendResponseHeaders(200, 0);

        SseClient client = new SseClient(exchange);
        sseClients.add(client);

        byte[] hello = (": connected to Carpet AI Bridge\n\n").getBytes(StandardCharsets.UTF_8);
        if (!client.send(hello)) {
            sseClients.remove(client);
            client.close();
        }
    }

    private void sendJson(HttpExchange exchange, int status, JsonObject body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static JsonObject errorJson(String msg) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", false);
        obj.addProperty("error", msg);
        return obj;
    }

    private static final class SseClient {
        private final HttpExchange exchange;
        private final OutputStream out;

        SseClient(HttpExchange exchange) {
            this.exchange = exchange;
            this.out = exchange.getResponseBody();
        }

        synchronized boolean send(byte[] data) {
            try {
                out.write(data);
                out.flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        void close() {
            try {
                exchange.close();
            } catch (Exception ignored) {
            }
        }
    }
}
