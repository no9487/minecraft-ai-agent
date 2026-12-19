package com.carpetai.bridge;

import com.carpetai.CarpetAiMod;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.skill.SkillDefinition;
import com.carpetai.skill.SkillManager;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedded HTTP + Server-Sent Events (SSE) bridge bound to localhost so an external
 * AI agent can observe Minecraft events and invoke fake player actions safely.
 */
public class AiBridgeServer {
    private static final Gson GSON = new GsonBuilder().create();
    private static final int MAX_RECENT_EVENTS = 100;
    private static final int MAX_ACTION_BODY_BYTES = 16 * 1024;
    private static final int MAX_ACTIONS_PER_EVENT = 12;
    private static final long ACTION_GRANT_LIFETIME_MS = TimeUnit.MINUTES.toMillis(5);
    private static final String TOKEN_HEADER = "X-Carpet-AI-Token";

    private final MinecraftServer mcServer;
    private final int port;
    private final Map<Long, ActionGrant> actionGrants = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSayAt = new ConcurrentHashMap<>();
    private HttpServer httpServer;
    private ExecutorService executor;
    private String authToken;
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
        authToken = System.getenv("CARPET_AI_BRIDGE_TOKEN");
        if (authToken != null) authToken = authToken.trim();
        if (authToken == null || authToken.length() < 32) {
            authToken = null;
            throw new IOException("Set CARPET_AI_BRIDGE_TOKEN to a shared secret of at least 32 characters before starting the bridge.");
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        httpServer.setExecutor(executor);

        httpServer.createContext("/health", this::handleHealth);
        httpServer.createContext("/bots", this::handleBots);
        httpServer.createContext("/skills", this::handleSkills);
        httpServer.createContext("/action", this::handleAction);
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
        registerActionGrant(id, eventType, payload);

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
        if (!authorize(exchange)) return;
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
        if (!authorize(exchange)) return;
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
        if (!authorize(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        String body;
        try {
            body = readLimitedBody(exchange, MAX_ACTION_BODY_BYTES);
        } catch (BodyTooLargeException e) {
            exchange.getRequestBody().close();
            sendJson(exchange, 413, errorJson("Request body exceeds 16 KiB"));
            return;
        }
        JsonObject req;
        try {
            req = JsonParser.parseString(body).getAsJsonObject();
        } catch (Exception e) {
            sendJson(exchange, 400, errorJson("Invalid JSON body: " + e.getMessage()));
            return;
        }

        String validationError = validateActionGrant(req);
        if (validationError != null) {
            sendJson(exchange, 403, errorJson(validationError));
            return;
        }
        if ("say".equalsIgnoreCase(stringValue(req, "command")) || "chat".equalsIgnoreCase(stringValue(req, "command"))) {
            String sayError = validateSay(req);
            if (sayError != null) {
                sendJson(exchange, 429, errorJson(sayError));
                return;
            }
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

    private void handleRecentEvents(HttpExchange exchange) throws IOException {
        if (!authorize(exchange)) return;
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
        if (!authorize(exchange)) return;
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

    private void handleSkills(HttpExchange exchange) throws IOException {
        if (!authorize(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        try {
            JsonArray skills = mcServer.submit(this::skillCatalogJson).get(3, TimeUnit.SECONDS);
            JsonObject response = new JsonObject();
            response.addProperty("ok", true);
            response.add("skills", skills);
            sendJson(exchange, 200, response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendJson(exchange, 500, errorJson("Interrupted"));
        } catch (ExecutionException | TimeoutException e) {
            sendJson(exchange, 500, errorJson("Skill query failed: " + e.getMessage()));
        }
    }

    private JsonArray skillCatalogJson() {
        JsonArray skills = new JsonArray();
        for (SkillDefinition definition : SkillManager.get().skills()) {
            JsonObject skill = new JsonObject();
            skill.addProperty("name", definition.name());
            skill.addProperty("description", definition.description());
            JsonObject params = new JsonObject();
            definition.params().forEach((name, spec) -> {
                JsonObject param = new JsonObject();
                param.addProperty("type", spec.type());
                param.addProperty("required", spec.required());
                if (spec.defaultValue() != null) param.add("default", GSON.toJsonTree(spec.defaultValue()));
                params.add(name, param);
            });
            skill.add("params", params);
            skills.add(skill);
        }
        return skills;
    }

    private boolean authorize(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !isAllowedOrigin(origin)) {
            sendJson(exchange, 403, errorJson("Origin is not allowed"));
            return false;
        }
        String supplied = exchange.getRequestHeaders().getFirst(TOKEN_HEADER);
        if (supplied == null || !MessageDigest.isEqual(
                authToken.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            sendJson(exchange, 401, errorJson("Missing or invalid bridge token"));
            return false;
        }
        return true;
    }

    private boolean isAllowedOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            String host = uri.getHost();
            boolean localHost = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host);
            return "http".equalsIgnoreCase(uri.getScheme()) && localHost && uri.getPort() == port;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void registerActionGrant(long id, String eventType, JsonObject payload) {
        if (!"chat_command".equals(eventType) && !"bot_damaged".equals(eventType)) return;
        long now = System.currentTimeMillis();
        actionGrants.entrySet().removeIf(entry -> entry.getValue().expiresAt < now || entry.getValue().uses.get() >= MAX_ACTIONS_PER_EVENT);
        String bot = payload.has("bot") ? payload.get("bot").getAsString() : "";
        if (bot.isBlank() && payload.has("name")) bot = payload.get("name").getAsString();
        String sender = payload.has("sender") ? payload.get("sender").getAsString() : "";
        if (!bot.isBlank()) actionGrants.put(id, new ActionGrant(bot, sender, now + ACTION_GRANT_LIFETIME_MS));
    }

    private String validateActionGrant(JsonObject req) {
        if (!req.has("eventId") || !req.get("eventId").isJsonPrimitive()) return "Missing eventId for action authorization";
        long eventId;
        try {
            eventId = req.get("eventId").getAsLong();
        } catch (RuntimeException e) {
            return "Invalid eventId";
        }
        ActionGrant grant = actionGrants.get(eventId);
        if (grant == null || grant.expiresAt < System.currentTimeMillis()) return "Action authorization expired";
        String requestedBot = stringValue(req, "bot");
        if (!grant.bot.equalsIgnoreCase(requestedBot)) return "Action target does not match the event bot";
        if ("look".equalsIgnoreCase(stringValue(req, "command")) && req.has("targetPlayer")
                && !grant.sender.isBlank() && !grant.sender.equalsIgnoreCase(stringValue(req, "targetPlayer"))) {
            return "Look target does not match the requesting player";
        }
        if ("spawn".equalsIgnoreCase(stringValue(req, "command")) && req.has("nearPlayer")
                && !grant.sender.isBlank() && !grant.sender.equalsIgnoreCase(stringValue(req, "nearPlayer"))) {
            return "Spawn anchor does not match the requesting player";
        }
        int uses;
        do {
            uses = grant.uses.get();
            if (uses >= MAX_ACTIONS_PER_EVENT) return "Action limit reached for event";
        } while (!grant.uses.compareAndSet(uses, uses + 1));
        return null;
    }

    private String validateSay(JsonObject req) {
        String message = stringValue(req, "message");
        if (message.length() > 160 || message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0) {
            return "say messages must be at most 160 characters on one line";
        }
        String bot = stringValue(req, "bot").toLowerCase(java.util.Locale.ROOT);
        long now = System.currentTimeMillis();
        Long previous = lastSayAt.putIfAbsent(bot, now);
        if (previous != null) {
            if (now - previous < 2000 || !lastSayAt.replace(bot, previous, now)) return "say is rate limited to one message every 2 seconds per bot";
        }
        return null;
    }

    private static String readLimitedBody(HttpExchange exchange, int maxBytes) throws IOException, BodyTooLargeException {
        String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLength != null) {
            try {
                if (Long.parseLong(contentLength) > maxBytes) throw new BodyTooLargeException();
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Content-Length", e);
            }
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        byte[] chunk = new byte[4096];
        int read;
        while ((read = exchange.getRequestBody().read(chunk)) != -1) {
            if (buffer.size() + read > maxBytes) throw new BodyTooLargeException();
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static String stringValue(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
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

    private static final class ActionGrant {
        private final String bot;
        private final String sender;
        private final long expiresAt;
        private final AtomicInteger uses = new AtomicInteger();

        private ActionGrant(String bot, String sender, long expiresAt) {
            this.bot = bot;
            this.sender = sender;
            this.expiresAt = expiresAt;
        }
    }

    private static final class BodyTooLargeException extends Exception {}

    private final class SseClient {
        private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(128);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final HttpExchange exchange;
        private final OutputStream out;
        private final Thread writer;

        SseClient(HttpExchange exchange) {
            this.exchange = exchange;
            this.out = exchange.getResponseBody();
            this.writer = Thread.ofVirtual().name("carpet-ai-sse-writer").unstarted(this::writeLoop);
            this.writer.start();
        }

        boolean send(byte[] data) {
            return !closed.get() && queue.offer(data);
        }

        private void writeLoop() {
            try {
                while (!closed.get()) {
                    byte[] data = queue.poll(15, TimeUnit.SECONDS);
                    if (data == null) data = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
                    out.write(data);
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                sseClients.remove(this);
                close();
            }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            writer.interrupt();
            try {
                exchange.close();
            } catch (Exception ignored) {
            }
        }
    }
}
