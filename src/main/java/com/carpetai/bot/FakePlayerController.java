package com.carpetai.bot;

import carpet.CarpetSettings;
import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import carpet.helpers.EntityPlayerActionPack.Action;
import carpet.helpers.EntityPlayerActionPack.ActionType;
import carpet.patches.EntityPlayerMPFake;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.carpetai.skill.SkillDefinition;
import com.carpetai.skill.SkillManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Thread-safe controller for inspecting and driving Carpet's {@link EntityPlayerMPFake}
 * and {@link EntityPlayerActionPack}. All public methods must be called on the server thread.
 */
public class FakePlayerController {
    private FakePlayerController() {}

    public static List<EntityPlayerMPFake> getFakePlayers(MinecraftServer server) {
        List<EntityPlayerMPFake> bots = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof EntityPlayerMPFake fake) {
                bots.add(fake);
            }
        }
        return bots;
    }

    public static EntityPlayerMPFake findFakePlayer(MinecraftServer server, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (player instanceof EntityPlayerMPFake fake) {
            return fake;
        }
        return null;
    }

    public static JsonArray listBotsJson(MinecraftServer server) {
        JsonArray arr = new JsonArray();
        for (EntityPlayerMPFake bot : getFakePlayers(server)) {
            arr.add(toBotStateJson(bot));
        }
        return arr;
    }

    public static JsonObject toBotStateJson(EntityPlayerMPFake bot) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", bot.getName().getString());
        obj.addProperty("uuid", bot.getStringUUID());
        obj.addProperty("dimension", bot.level().dimension().identifier().toString());
        obj.addProperty("x", round2(bot.getX()));
        obj.addProperty("y", round2(bot.getY()));
        obj.addProperty("z", round2(bot.getZ()));
        obj.addProperty("yaw", round2(bot.getYRot()));
        obj.addProperty("pitch", round2(bot.getXRot()));
        obj.addProperty("health", round2(bot.getHealth()));
        obj.addProperty("maxHealth", round2(bot.getMaxHealth()));
        obj.addProperty("food", bot.getFoodData().getFoodLevel());
        obj.addProperty("gamemode", bot.gameMode.getGameModeForPlayer().getName());
        obj.addProperty("sneaking", bot.isShiftKeyDown());
        obj.addProperty("sprinting", bot.isSprinting());
        obj.addProperty("isShadow", bot.isAShadow);

        ItemStack mainHand = bot.getMainHandItem();
        obj.addProperty("mainHandItem", mainHand.isEmpty() ? "air" : mainHand.getItem().toString());
        obj.addProperty("mainHandCount", mainHand.getCount());
        return obj;
    }

    public static JsonObject executeAction(MinecraftServer server, JsonObject req) {
        String cmd = getString(req, "command", "");
        String botName = getString(req, "bot", "");

        if (cmd.isBlank()) {
            return error("Missing required field 'command'");
        }

        return switch (cmd.toLowerCase(Locale.ROOT)) {
            case "spawn" -> handleSpawn(server, req, botName);
            case "kill", "disconnect" -> handleKill(server, req, botName);
            case "say", "chat" -> handleSay(server, req, botName);
            case "stop" -> handleStop(server, botName);
            case "look" -> handleLook(server, req, botName);
            case "move" -> handleMove(server, req, botName);
            case "action" -> handleAction(server, req, botName);
            case "hotbar" -> handleHotbar(server, req, botName);
            case "drop" -> handleDrop(server, req, botName);
            case "mount" -> handleMount(server, req, botName);
            case "dismount" -> handleDismount(server, botName);
            case "run_skill" -> handleRunSkill(server, req, botName);
            default -> error("Unknown command: " + cmd);
        };
    }

    /** Shared spawn entry used by the HTTP bridge and the intercepted /player spawn command. */
    public static JsonObject spawnBot(MinecraftServer server, String botName, String nearPlayer) {
        JsonObject request = new JsonObject();
        request.addProperty("command", "spawn");
        request.addProperty("bot", botName);
        request.addProperty("nearPlayer", nearPlayer == null ? "" : nearPlayer);
        request.addProperty("allowOffline", true);
        return handleSpawn(server, request, botName);
    }

    private static JsonObject handleSpawn(MinecraftServer server, JsonObject req, String botName) {
        if (botName.isBlank()) {
            return error("Missing 'bot' name for spawn");
        }
        if (botName.length() > 16) {
            return error("Bot name must be <= 16 characters");
        }
        if (!botName.matches("[A-Za-z0-9_]{1,16}")) {
            return error("Bot name may contain only letters, numbers, and underscores");
        }
        if (server.getPlayerList().getPlayerByName(botName) != null || EntityPlayerMPFake.isSpawningPlayer(botName)) {
            return error("Player or bot '" + botName + "' is already online or spawning");
        }

        // Default spawn location: near the referenced player, or overworld spawn
        ServerPlayer anchor = null;
        String nearPlayer = getString(req, "nearPlayer", "");
        if (!nearPlayer.isBlank()) {
            anchor = server.getPlayerList().getPlayerByName(nearPlayer);
        }
        if (anchor == null && !server.getPlayerList().getPlayers().isEmpty()) {
            anchor = server.getPlayerList().getPlayers().getFirst();
        }

        var level = anchor != null ? anchor.level() : server.overworld();
        Vec3 pos = anchor != null
                ? new Vec3(anchor.getX(), anchor.getY(), anchor.getZ())
                : new Vec3(0.5, level.getSeaLevel() + 1.0, 0.5);

        if (req.has("x") && req.has("y") && req.has("z")) {
            pos = new Vec3(req.get("x").getAsDouble(), req.get("y").getAsDouble(), req.get("z").getAsDouble());
        }

        double yaw = req.has("yaw") ? req.get("yaw").getAsDouble() : (anchor != null ? anchor.getYRot() : 0.0);
        double pitch = req.has("pitch") ? req.get("pitch").getAsDouble() : 0.0;

        String gmName = getString(req, "gamemode", "survival").toLowerCase(Locale.ROOT);
        GameType gameType = GameType.byName(gmName, GameType.SURVIVAL);
        boolean flying = req.has("flying") && req.get("flying").getAsBoolean();

        // Allow offline/arbitrary bot names if Carpet setting allows, otherwise createFake resolves UUID
        boolean prevOffline = CarpetSettings.allowSpawningOfflinePlayers;
        if (req.has("allowOffline") && req.get("allowOffline").getAsBoolean()) {
            CarpetSettings.allowSpawningOfflinePlayers = true;
        }
        boolean created;
        try {
            created = EntityPlayerMPFake.createFake(botName, server, pos, yaw, pitch, level.dimension(), gameType, flying);
        } finally {
            CarpetSettings.allowSpawningOfflinePlayers = prevOffline;
        }

        if (!created) {
            return error("Failed to spawn fake player '" + botName + "' (UUID resolution failed; try allowOffline=true or /carpet allowSpawningOfflinePlayers true)");
        }

        JsonObject res = ok("Spawn requested for bot '" + botName + "'");
        res.addProperty("bot", botName);
        return res;
    }

    private static JsonObject handleKill(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        String reason = getString(req, "reason", "Disconnected by AI Agent");
        bot.kill(Component.literal(reason));
        return ok("Removed fake player '" + botName + "'");
    }

    private static JsonObject handleSay(MinecraftServer server, JsonObject req, String botName) {
        String message = getString(req, "message", "");
        if (message.isBlank()) {
            return error("Missing 'message' for say");
        }
        if (message.length() > 160 || message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0) {
            return error("say messages must be at most 160 characters on one line");
        }
        String speaker = botName.isBlank() ? "AI-Bot" : botName;
        Component formatted = Component.literal("[" + speaker + "] ")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(message).withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(formatted, false);
        return ok("Message broadcast");
    }

    private static JsonObject handleStop(MinecraftServer server, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        actionPack(bot).stopAll();
        JsonObject res = ok("Stopped all actions for '" + botName + "'");
        res.add("state", toBotStateJson(bot));
        return res;
    }

    private static JsonObject handleLook(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        EntityPlayerActionPack ap = actionPack(bot);
        if (req.has("direction")) {
            Direction dir = Direction.byName(req.get("direction").getAsString().toLowerCase(Locale.ROOT));
            if (dir == null) {
                return error("Invalid direction: " + req.get("direction").getAsString());
            }
            ap.look(dir);
        } else if (req.has("targetPlayer")) {
            String targetName = req.get("targetPlayer").getAsString();
            ServerPlayer target = server.getPlayerList().getPlayerByName(targetName);
            if (target == null) {
                return error("Target player not found: " + targetName);
            }
            ap.lookAt(target.getEyePosition());
        } else if (req.has("x") && req.has("y") && req.has("z")) {
            ap.lookAt(new Vec3(req.get("x").getAsDouble(), req.get("y").getAsDouble(), req.get("z").getAsDouble()));
        } else if (req.has("yaw") && req.has("pitch")) {
            ap.look(req.get("yaw").getAsFloat(), req.get("pitch").getAsFloat());
        } else {
            return error("look requires 'direction', 'targetPlayer', 'x/y/z', or 'yaw/pitch'");
        }

        JsonObject res = ok("Updated look direction for '" + botName + "'");
        res.add("state", toBotStateJson(bot));
        return res;
    }

    private static JsonObject handleMove(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        EntityPlayerActionPack ap = actionPack(bot);
        if (req.has("forward")) {
            ap.setForward(req.get("forward").getAsFloat());
        }
        if (req.has("strafing")) {
            ap.setStrafing(req.get("strafing").getAsFloat());
        }
        if (req.has("sneak")) {
            ap.setSneaking(req.get("sneak").getAsBoolean());
        }
        if (req.has("sprint")) {
            ap.setSprinting(req.get("sprint").getAsBoolean());
        }
        JsonObject res = ok("Updated movement for '" + botName + "'");
        res.add("state", toBotStateJson(bot));
        return res;
    }

    private static JsonObject handleAction(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        String typeStr = getString(req, "actionType", "").toLowerCase(Locale.ROOT);
        ActionType actionType = switch (typeStr) {
            case "use" -> ActionType.USE;
            case "attack" -> ActionType.ATTACK;
            case "jump" -> ActionType.JUMP;
            case "drop", "dropitem" -> ActionType.DROP_ITEM;
            case "dropstack" -> ActionType.DROP_STACK;
            case "swaphands" -> ActionType.SWAP_HANDS;
            default -> null;
        };
        if (actionType == null) {
            return error("Unknown actionType: " + typeStr);
        }

        String mode = getString(req, "mode", "once").toLowerCase(Locale.ROOT);
        Action action = switch (mode) {
            case "once" -> Action.once();
            case "continuous" -> Action.continuous();
            case "interval" -> Action.interval(Math.max(1, req.has("interval") ? req.get("interval").getAsInt() : 20));
            case "stop" -> null;
            default -> Action.once();
        };

        actionPack(bot).start(actionType, action);
        JsonObject res = ok("Action " + typeStr + " (" + mode + ") applied to '" + botName + "'");
        res.add("state", toBotStateJson(bot));
        return res;
    }

    private static JsonObject handleHotbar(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        int slot = req.has("slot") ? req.get("slot").getAsInt() : 1;
        if (slot < 1 || slot > 9) {
            return error("Hotbar slot must be between 1 and 9");
        }
        actionPack(bot).setSlot(slot);
        return ok("Selected hotbar slot " + slot + " for '" + botName + "'");
    }

    private static JsonObject handleDrop(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        int slot = req.has("slot") ? req.get("slot").getAsInt() : -1;
        boolean dropAll = req.has("all") && req.get("all").getAsBoolean();
        actionPack(bot).drop(slot, dropAll);
        return ok("Dropped item(s) for '" + botName + "'");
    }

    private static JsonObject handleMount(MinecraftServer server, JsonObject req, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        boolean onlyRideables = !req.has("anything") || !req.get("anything").getAsBoolean();
        actionPack(bot).mount(onlyRideables);
        return ok("Mount attempted for '" + botName + "'");
    }

    private static JsonObject handleDismount(MinecraftServer server, String botName) {
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found: " + botName);
        }
        actionPack(bot).dismount();
        return ok("Dismounted '" + botName + "'");
    }

    private static JsonObject handleRunSkill(MinecraftServer server, JsonObject req, String botName) {
        if (findFakePlayer(server, botName) == null) {
            return error("Fake player not found: " + botName);
        }
        String skillName = getString(req, "skill", "");
        SkillManager manager = SkillManager.get();
        SkillDefinition definition = manager.definition(skillName);
        if (definition == null) {
            return error("Unknown skill: " + skillName);
        }

        java.util.Map<String, Object> params = new java.util.LinkedHashMap<>();
        if (req.has("params") && req.get("params").isJsonObject()) {
            req.getAsJsonObject("params").entrySet().forEach(entry -> params.put(entry.getKey(), jsonValue(entry.getValue())));
        }
        for (String supplied : params.keySet()) {
            if (!definition.params().containsKey(supplied)) {
                return error("Unknown parameter '" + supplied + "' for skill " + skillName);
            }
        }
        java.util.Map<String, Object> bound = definition.bindParams(params);
        for (var entry : definition.params().entrySet()) {
            if (entry.getValue().required() && !bound.containsKey(entry.getKey())) {
                return error("Missing required parameter '" + entry.getKey() + "' for skill " + skillName);
            }
        }

        boolean insert = req.has("insert") && req.get("insert").getAsBoolean();
        boolean started;
        if (insert) {
            int priority = req.has("priority") ? Math.clamp(req.get("priority").getAsInt(), 0, 100) : 50;
            started = manager.insert(server, botName, skillName, params, priority);
        } else {
            started = manager.start(server, botName, skillName, params);
        }
        if (!started) return error("Skill could not be started: " + skillName);
        JsonObject response = ok((insert ? "Inserted " : "Started ") + skillName + " for " + botName);
        response.addProperty("bot", botName);
        response.addProperty("skill", skillName);
        response.addProperty("status", manager.status(botName));
        return response;
    }

    private static Object jsonValue(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        if (value.isJsonPrimitive()) {
            var primitive = value.getAsJsonPrimitive();
            if (primitive.isBoolean()) return primitive.getAsBoolean();
            if (primitive.isNumber()) return primitive.getAsNumber();
            return primitive.getAsString();
        }
        if (value.isJsonArray()) {
            java.util.List<Object> values = new java.util.ArrayList<>();
            value.getAsJsonArray().forEach(element -> values.add(jsonValue(element)));
            return values;
        }
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
        value.getAsJsonObject().entrySet().forEach(entry -> values.put(entry.getKey(), jsonValue(entry.getValue())));
        return values;
    }

    public static EntityPlayerActionPack actionPack(EntityPlayerMPFake bot) {
        return ((ServerPlayerInterface) bot).getActionPack();
    }

    private static JsonObject ok(String message) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", true);
        obj.addProperty("message", message);
        return obj;
    }

    private static JsonObject error(String message) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", false);
        obj.addProperty("error", message);
        return obj;
    }

    private static String getString(JsonObject obj, String key, String fallback) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : fallback;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
