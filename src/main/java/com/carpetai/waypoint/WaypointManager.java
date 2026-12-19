package com.carpetai.waypoint;

import com.carpetai.CarpetAiMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stores named world waypoints (e.g. "home", "warehouse", "farm") in config/carpetai/waypoints.json
 * so both players and nested skills can refer to locations by name.
 */
public final class WaypointManager {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, Waypoint> WAYPOINTS = new ConcurrentHashMap<>();

    private WaypointManager() {}

    public static Path configDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("carpetai");
    }

    private static Path filePath() {
        return configDir().resolve("waypoints.json");
    }

    public static synchronized void load() {
        WAYPOINTS.clear();
        Path path = filePath();
        if (!Files.isRegularFile(path)) {
            return;
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            for (String key : root.keySet()) {
                JsonObject obj = root.getAsJsonObject(key);
                WAYPOINTS.put(key, new Waypoint(
                        key,
                        obj.get("dimension").getAsString(),
                        obj.get("x").getAsDouble(),
                        obj.get("y").getAsDouble(),
                        obj.get("z").getAsDouble(),
                        obj.has("yaw") ? obj.get("yaw").getAsFloat() : 0.0F,
                        obj.has("pitch") ? obj.get("pitch").getAsFloat() : 0.0F
                ));
            }
        } catch (Exception e) {
            CarpetAiMod.LOGGER.warn("Failed to load waypoints from {}", path, e);
        }
    }

    public static synchronized void save() {
        Path path = filePath();
        try {
            Files.createDirectories(path.getParent());
            JsonObject root = new JsonObject();
            for (Waypoint wp : WAYPOINTS.values()) {
                JsonObject obj = new JsonObject();
                obj.addProperty("dimension", wp.dimension());
                obj.addProperty("x", wp.x());
                obj.addProperty("y", wp.y());
                obj.addProperty("z", wp.z());
                obj.addProperty("yaw", wp.yaw());
                obj.addProperty("pitch", wp.pitch());
                root.add(wp.name(), obj);
            }
            Files.writeString(path, GSON.toJson(root), StandardCharsets.UTF_8);
        } catch (IOException e) {
            CarpetAiMod.LOGGER.warn("Failed to save waypoints to {}", path, e);
        }
    }

    public static void set(String name, String dimension, double x, double y, double z, float yaw, float pitch) {
        WAYPOINTS.put(name, new Waypoint(name, dimension, x, y, z, yaw, pitch));
        save();
    }

    public static Waypoint get(String name) {
        return name == null ? null : WAYPOINTS.get(name);
    }

    public static boolean remove(String name) {
        Waypoint removed = WAYPOINTS.remove(name);
        if (removed != null) {
            save();
            return true;
        }
        return false;
    }

    public static JsonArray listJson() {
        JsonArray arr = new JsonArray();
        for (Waypoint wp : WAYPOINTS.values()) {
            JsonObject obj = new JsonObject();
            obj.addProperty("name", wp.name());
            obj.addProperty("dimension", wp.dimension());
            obj.addProperty("x", wp.x());
            obj.addProperty("y", wp.y());
            obj.addProperty("z", wp.z());
            arr.add(obj);
        }
        return arr;
    }

    public record Waypoint(String name, String dimension, double x, double y, double z, float yaw, float pitch) {}
}
