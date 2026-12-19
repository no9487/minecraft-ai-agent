package com.carpetai.bot;

import carpet.CarpetSettings;
import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import carpet.helpers.EntityPlayerActionPack.Action;
import carpet.helpers.EntityPlayerActionPack.ActionType;
import carpet.patches.EntityPlayerMPFake;
import com.carpetai.perception.WorldPerception;
import com.carpetai.skill.SkillManager;
import com.carpetai.waypoint.WaypointManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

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
        obj.addProperty("mainHandItem", mainHand.isEmpty() ? "minecraft:air" : WorldPerception.itemId(mainHand));
        obj.addProperty("mainHandCount", mainHand.getCount());

        var inv = bot.getInventory();
        Map<String, Integer> itemTotals = new TreeMap<>();
        int emptyMainSlots = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                emptyMainSlots++;
            } else {
                itemTotals.merge(WorldPerception.itemId(st), st.getCount(), Integer::sum);
            }
        }
        JsonObject invJson = new JsonObject();
        itemTotals.forEach(invJson::addProperty);
        obj.addProperty("emptyMainSlots", emptyMainSlots);
        obj.add("inventory", invJson);
        obj.add("skill", SkillManager.get().botSkillStateJson(bot.getName().getString(), false));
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
            case "skill" -> executeSkillRequest(server, req);
            case "waypoint" -> handleWaypoint(server, req, botName);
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
        String speaker = botName.isBlank() ? "AI-Bot" : botName;
        Component formatted = Component.literal("[" + speaker + "] ")
                .withStyle(ChatFormatting.AQUA)
                .append(Component.literal(message).withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(formatted, false);
        return ok("Message broadcast");
    }

    private static JsonObject handleStop(MinecraftServer server, String botName) {
        boolean stoppedSkill = !botName.isBlank() && SkillManager.get().stop(botName);
        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            if (stoppedSkill) {
                return ok("Cleared queued/active skills for offline bot '" + botName + "'");
            }
            return error("Fake player not found: " + botName);
        }
        actionPack(bot).stopAll();
        JsonObject res = ok("Stopped all actions and skills for '" + botName + "'");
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

    /** Executes a YAML skill scheduling operation (run, insert, enqueue, stop, skip, reload) on the server thread. */
    public static JsonObject executeSkillRequest(MinecraftServer server, JsonObject req) {
        String mode = getString(req, "mode", "run").trim().toLowerCase(Locale.ROOT);
        if ("reload".equals(mode)) {
            try {
                SkillManager.get().load(server.getWorldPath(LevelResource.ROOT).resolve("carpetai").resolve("skills"));
                JsonObject res = ok("Reloaded " + SkillManager.get().skills().size() + " skills");
                res.addProperty("count", SkillManager.get().skills().size());
                return res;
            } catch (IOException e) {
                return error("Failed to reload skills: " + e.getMessage());
            }
        }

        String botName = getString(req, "bot", "").trim();
        if (botName.isBlank()) {
            return error("Missing required field 'bot'");
        }

        if ("stop".equals(mode) || "cancel".equals(mode)) {
            boolean had = SkillManager.get().stop(botName);
            EntityPlayerMPFake bot = findFakePlayer(server, botName);
            if (bot != null) {
                actionPack(bot).stopAll();
            }
            JsonObject res = ok(had ? "Stopped active/queued skills on '" + botName + "'" : "No active skill on '" + botName + "'");
            res.add("skillState", SkillManager.get().botSkillStateJson(botName, false));
            return res;
        }

        if ("skip".equals(mode)) {
            boolean skipped = SkillManager.get().skip(botName);
            if (!skipped) {
                return error("No active skill to skip on '" + botName + "'");
            }
            JsonObject res = ok("Requested skip for current atomic action on '" + botName + "'");
            res.add("skillState", SkillManager.get().botSkillStateJson(botName, false));
            return res;
        }

        EntityPlayerMPFake bot = findFakePlayer(server, botName);
        if (bot == null) {
            return error("Fake player not found or offline: " + botName);
        }

        String skillName = getString(req, "skill", "").trim();
        if (skillName.isBlank()) {
            return error("Missing required field 'skill'");
        }
        if (SkillManager.get().definition(skillName) == null) {
            return error("Unknown YAML skill: " + skillName);
        }

        Map<String, Object> params = extractParamsMap(req);
        int priority = req.has("priority") && req.get("priority").isJsonPrimitive()
                ? Math.max(0, Math.min(100, req.get("priority").getAsInt()))
                : 50;

        boolean accepted = switch (mode) {
            case "run", "start" -> SkillManager.get().start(server, botName, skillName, params);
            case "insert" -> SkillManager.get().insert(server, botName, skillName, params, priority);
            case "enqueue", "queue" -> SkillManager.get().enqueue(server, botName, skillName, params, priority);
            default -> false;
        };

        if (!accepted) {
            return error("Failed to " + mode + " skill '" + skillName + "' on '" + botName + "' (queue may be full or invalid mode)");
        }

        JsonObject res = ok("Skill '" + skillName + "' (" + mode + ") scheduled for '" + botName + "'");
        res.addProperty("bot", botName);
        res.addProperty("skill", skillName);
        res.addProperty("mode", mode);
        res.add("skillState", SkillManager.get().botSkillStateJson(botName, false));
        return res;
    }

    private static Map<String, Object> extractParamsMap(JsonObject req) {
        JsonObject raw = null;
        if (req.has("args") && req.get("args").isJsonObject()) {
            raw = req.getAsJsonObject("args");
        } else if (req.has("params") && req.get("params").isJsonObject()) {
            raw = req.getAsJsonObject("params");
        }
        if (raw == null) {
            return Map.of();
        }
        Map<String, Object> map = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : raw.entrySet()) {
            JsonElement el = entry.getValue();
            if (el == null || el.isJsonNull()) {
                continue;
            }
            if (el.isJsonPrimitive()) {
                JsonPrimitive prim = el.getAsJsonPrimitive();
                if (prim.isBoolean()) {
                    map.put(entry.getKey(), prim.getAsBoolean());
                } else if (prim.isNumber()) {
                    double d = prim.getAsDouble();
                    if (d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                        map.put(entry.getKey(), (int) d);
                    } else {
                        map.put(entry.getKey(), d);
                    }
                } else {
                    map.put(entry.getKey(), prim.getAsString());
                }
            } else {
                map.put(entry.getKey(), el.toString());
            }
        }
        return map;
    }

    private static JsonObject handleWaypoint(MinecraftServer server, JsonObject req, String botName) {
        String mode = getString(req, "mode", "list").trim().toLowerCase(Locale.ROOT);
        if ("list".equals(mode)) {
            JsonObject res = ok("Listed waypoints");
            res.add("waypoints", WaypointManager.listJson());
            return res;
        }
        String name = getString(req, "name", getString(req, "waypoint", "")).trim();
        if (name.isBlank()) {
            return error("Missing waypoint 'name'");
        }
        if ("remove".equals(mode) || "delete".equals(mode)) {
            boolean removed = WaypointManager.remove(name);
            return removed ? ok("Removed waypoint '" + name + "'") : error("Waypoint not found: " + name);
        }
        if ("set".equals(mode)) {
            String anchorName = getString(req, "nearPlayer", botName);
            ServerPlayer anchor = anchorName.isBlank() ? null : server.getPlayerList().getPlayerByName(anchorName);
            double x = req.has("x") ? req.get("x").getAsDouble() : (anchor != null ? anchor.getX() : Double.NaN);
            double y = req.has("y") ? req.get("y").getAsDouble() : (anchor != null ? anchor.getY() : Double.NaN);
            double z = req.has("z") ? req.get("z").getAsDouble() : (anchor != null ? anchor.getZ() : Double.NaN);
            if (Double.isNaN(x) || Double.isNaN(y) || Double.isNaN(z)) {
                return error("waypoint set requires x/y/z or an online bot/nearPlayer");
            }
            String dim = getString(req, "dimension",
                    anchor != null ? anchor.level().dimension().identifier().toString()
                            : server.overworld().dimension().identifier().toString());
            float yaw = anchor != null ? anchor.getYRot() : 0.0F;
            float pitch = anchor != null ? anchor.getXRot() : 0.0F;
            WaypointManager.set(name, dim, x, y, z, yaw, pitch);
            JsonObject res = ok("Saved waypoint '" + name + "'");
            res.add("waypoints", WaypointManager.listJson());
            return res;
        }
        return error("Unknown waypoint mode: " + mode);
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
