package com.carpetai.perception;

import carpet.patches.EntityPlayerMPFake;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Provides bounded, LLM-friendly environment perception within a configurable radius
 * (default r=16 blocks) around a {@link EntityPlayerMPFake}, including F3 debug info,
 * raycast target, nearby entities, block summary, key functional blocks, signs, item frames,
 * and self/inventory status.
 */
public final class WorldPerception {
    public static final int DEFAULT_RADIUS = 16;
    public static final int MAX_RADIUS = 16;

    private WorldPerception() {}

    /** Lightweight always-on snapshot: nearby entities and immediate survival state only. */
    public static JsonObject perceiveFast(EntityPlayerMPFake bot) {
        var box = bot.getBoundingBox().inflate(3.0, 0.0, 3.0).expandTowards(0.0, 4.0, 0.0);
        JsonArray entities = new JsonArray();
        int hostileCount = 0;
        for (Entity entity : bot.level().getEntities(bot, box, e -> e.isAlive())) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", entity.getName().getString());
            entry.addProperty("type", entityTypeId(entity));
            entry.addProperty("x", round2(entity.getX()));
            entry.addProperty("y", round2(entity.getY()));
            entry.addProperty("z", round2(entity.getZ()));
            entry.addProperty("distance", round2(Math.sqrt(bot.distanceToSqr(entity))));
            if (entity instanceof LivingEntity living) {
                entry.addProperty("health", round2(living.getHealth()));
                boolean hostile = living.getType().getCategory() == MobCategory.MONSTER;
                entry.addProperty("hostile", hostile);
                if (hostile) hostileCount++;
            }
            entities.add(entry);
        }
        JsonObject result = new JsonObject();
        result.addProperty("tick", bot.level().getServer().getTickCount());
        result.add("entities", entities);
        JsonObject self = new JsonObject();
        self.addProperty("health", round2(bot.getHealth()));
        self.addProperty("food", bot.getFoodData().getFoodLevel());
        self.addProperty("onFire", bot.isOnFire());
        self.addProperty("airSupply", bot.getAirSupply());
        result.add("self", self);
        JsonObject alerts = new JsonObject();
        alerts.addProperty("hostilesNearby", hostileCount);
        alerts.add("onFire", self.get("onFire"));
        result.add("alerts", alerts);
        return result;
    }

    public static JsonObject perceive(EntityPlayerMPFake bot, int requestedRadius) {
        int radius = Math.max(1, Math.min(MAX_RADIUS, requestedRadius));
        ServerLevel level = bot.level();
        BlockPos origin = bot.blockPosition();

        JsonObject root = new JsonObject();
        root.addProperty("bot", bot.getName().getString());
        root.addProperty("radius", radius);
        root.add("self", buildSelfJson(bot));
        root.add("debug", buildDebugJson(bot, level, origin));
        root.add("frontTarget", buildFrontTargetJson(bot, level));

        EntitiesScan entitiesScan = scanEntities(bot, level, radius);
        root.add("entities", entitiesScan.entities);
        root.add("itemFrames", entitiesScan.itemFrames);

        BlocksScan blocksScan = scanBlocks(level, origin, radius);
        root.add("blockCounts", blocksScan.topCounts);
        root.add("keyBlocks", blocksScan.keyBlocks);
        root.add("signs", blocksScan.signs);

        JsonObject alerts = new JsonObject();
        alerts.addProperty("lowHealth", bot.getHealth() <= 8.0F);
        alerts.addProperty("lowFood", bot.getFoodData().getFoodLevel() <= 10);
        alerts.addProperty("onFire", bot.isOnFire());
        alerts.addProperty("hostilesNearby", entitiesScan.hostileCount);
        alerts.addProperty("dropsNearby", entitiesScan.dropCount);
        alerts.addProperty("underFeet", blockId(level.getBlockState(origin.below()).getBlock()));
        root.add("alerts", alerts);

        return root;
    }

    public static JsonObject buildSelfJson(EntityPlayerMPFake bot) {
        JsonObject self = new JsonObject();
        self.addProperty("health", round2(bot.getHealth()));
        self.addProperty("maxHealth", round2(bot.getMaxHealth()));
        self.addProperty("food", bot.getFoodData().getFoodLevel());
        self.addProperty("saturation", round2(bot.getFoodData().getSaturationLevel()));
        self.addProperty("xpLevel", bot.experienceLevel);
        self.addProperty("airSupply", bot.getAirSupply());
        self.addProperty("onFire", bot.isOnFire());
        self.addProperty("sneaking", bot.isShiftKeyDown());
        self.addProperty("sprinting", bot.isSprinting());
        self.addProperty("gamemode", bot.gameMode.getGameModeForPlayer().getName());
        self.add("mainHand", stackSummary(bot.getMainHandItem()));
        self.add("offHand", stackSummary(bot.getOffhandItem()));

        Inventory inv = bot.getInventory();
        self.addProperty("selectedSlot", inv.getSelectedSlot() + 1);

        Map<String, Integer> totals = new HashMap<>();
        JsonArray slots = new JsonArray();
        int emptySlots = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                if (i < 36) {
                    emptySlots++;
                }
                continue;
            }
            String id = itemId(st);
            totals.merge(id, st.getCount(), Integer::sum);

            JsonObject slotObj = stackSummary(st);
            slotObj.addProperty("slot", i);
            slots.add(slotObj);
        }
        self.addProperty("emptyMainSlots", emptySlots);

        JsonObject totalCounts = new JsonObject();
        totals.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> totalCounts.addProperty(e.getKey(), e.getValue()));
        self.add("inventoryTotals", totalCounts);
        self.add("inventorySlots", slots);

        JsonArray effects = new JsonArray();
        bot.getActiveEffects().forEach(eff -> {
            JsonObject eo = new JsonObject();
            eo.addProperty("effect", eff.getDescriptionId());
            eo.addProperty("amplifier", eff.getAmplifier());
            eo.addProperty("durationTicks", eff.getDuration());
            effects.add(eo);
        });
        self.add("effects", effects);
        return self;
    }

    public static JsonObject buildDebugJson(EntityPlayerMPFake bot, ServerLevel level, BlockPos pos) {
        JsonObject dbg = new JsonObject();
        dbg.addProperty("x", round2(bot.getX()));
        dbg.addProperty("y", round2(bot.getY()));
        dbg.addProperty("z", round2(bot.getZ()));
        dbg.addProperty("blockX", pos.getX());
        dbg.addProperty("blockY", pos.getY());
        dbg.addProperty("blockZ", pos.getZ());
        dbg.addProperty("yaw", round2(bot.getYRot()));
        dbg.addProperty("pitch", round2(bot.getXRot()));
        dbg.addProperty("dimension", level.dimension().identifier().toString());
        String biome = level.getBiome(pos).unwrapKey()
                .map(k -> k.identifier().toString())
                .orElse("unknown");
        dbg.addProperty("biome", biome);
        dbg.addProperty("chunkX", pos.getX() >> 4);
        dbg.addProperty("chunkZ", pos.getZ() >> 4);
        dbg.addProperty("blockLight", level.getBrightness(LightLayer.BLOCK, pos));
        dbg.addProperty("skyLight", level.getBrightness(LightLayer.SKY, pos));
        dbg.addProperty("skyDarken", level.getSkyDarken());
        long clockTime = level.getOverworldClockTime();
        dbg.addProperty("overworldTime", clockTime);
        dbg.addProperty("timeOfDay", clockTime % 24000L);
        dbg.addProperty("isBrightOutside", level.isBrightOutside());
        dbg.addProperty("isRaining", level.isRaining());
        dbg.addProperty("isThundering", level.isThundering());
        return dbg;
    }

    public static JsonObject buildFrontTargetJson(EntityPlayerMPFake bot, ServerLevel level) {
        double reach = bot.gameMode.isCreative() ? 5.0 : 4.5;
        HitResult hit = bot.pick(reach, 1.0F, false);
        JsonObject obj = new JsonObject();
        obj.addProperty("hitType", hit.getType().name());
        if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
            BlockPos bp = bhr.getBlockPos();
            BlockState state = level.getBlockState(bp);
            obj.addProperty("block", blockId(state.getBlock()));
            obj.addProperty("x", bp.getX());
            obj.addProperty("y", bp.getY());
            obj.addProperty("z", bp.getZ());
            obj.addProperty("face", bhr.getDirection().getName());
            obj.addProperty("distance", round2(Math.sqrt(bot.distanceToSqr(bp.getCenter()))));
            if (!state.getProperties().isEmpty()) {
                JsonObject props = new JsonObject();
                for (Property<?> prop : state.getProperties()) {
                    props.addProperty(prop.getName(), state.getValue(prop).toString());
                }
                obj.add("properties", props);
            }
            BlockEntity be = level.getBlockEntity(bp);
            if (be instanceof SignBlockEntity sign) {
                obj.add("sign", readSignJson(sign, bp));
            }
        } else if (hit instanceof EntityHitResult ehr && hit.getType() == HitResult.Type.ENTITY) {
            Entity e = ehr.getEntity();
            obj.addProperty("entityType", entityTypeId(e));
            obj.addProperty("entityName", e.getName().getString());
            obj.addProperty("distance", round2(bot.distanceTo(e)));
        }
        return obj;
    }

    private static EntitiesScan scanEntities(EntityPlayerMPFake bot, ServerLevel level, int radius) {
        AABB box = bot.getBoundingBox().inflate(radius);
        List<Entity> found = level.getEntities(bot, box, e -> e != bot && e.isAlive());
        found.sort(Comparator.comparingDouble(bot::distanceToSqr));

        JsonArray entities = new JsonArray();
        JsonArray itemFrames = new JsonArray();
        int hostileCount = 0;
        int dropCount = 0;

        for (Entity e : found) {
            if (e instanceof ItemFrame frame) {
                JsonObject fo = new JsonObject();
                BlockPos fp = frame.blockPosition();
                fo.addProperty("x", fp.getX());
                fo.addProperty("y", fp.getY());
                fo.addProperty("z", fp.getZ());
                fo.addProperty("facing", frame.getDirection().getName());
                fo.addProperty("rotation", frame.getRotation());
                fo.add("item", stackSummary(frame.getItem()));
                fo.addProperty("distance", round2(bot.distanceTo(frame)));
                itemFrames.add(fo);
            }

            boolean isHostile = e.getType().getCategory() == MobCategory.MONSTER;
            if (isHostile) {
                hostileCount++;
            }
            if (e instanceof ItemEntity) {
                dropCount++;
            }

            if (entities.size() >= 64) {
                continue;
            }
            JsonObject eo = new JsonObject();
            eo.addProperty("type", entityTypeId(e));
            eo.addProperty("name", e.getName().getString());
            eo.addProperty("x", round2(e.getX()));
            eo.addProperty("y", round2(e.getY()));
            eo.addProperty("z", round2(e.getZ()));
            eo.addProperty("distance", round2(bot.distanceTo(e)));
            if (e instanceof Player p) {
                eo.addProperty("category", p instanceof EntityPlayerMPFake ? "fake_player" : "player");
            } else if (isHostile) {
                eo.addProperty("category", "hostile");
            } else if (e instanceof ItemEntity ie) {
                eo.addProperty("category", "item_drop");
                eo.add("item", stackSummary(ie.getItem()));
            } else if (e instanceof ItemFrame) {
                eo.addProperty("category", "item_frame");
            } else {
                eo.addProperty("category", e.getType().getCategory().getName());
            }
            if (e instanceof LivingEntity le) {
                eo.addProperty("health", round2(le.getHealth()));
            }
            entities.add(eo);
        }

        return new EntitiesScan(entities, itemFrames, hostileCount, dropCount);
    }

    private static BlocksScan scanBlocks(ServerLevel level, BlockPos origin, int radius) {
        Map<String, Integer> counts = new HashMap<>();
        List<KeyBlockEntry> keyList = new ArrayList<>();
        JsonArray signs = new JsonArray();

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY(), origin.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, origin.getY() + radius);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = origin.getX() + dx;
                int z = origin.getZ() + dz;
                if (!level.hasChunkAt(x, z)) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) {
                        continue;
                    }
                    String id = blockId(state.getBlock());
                    counts.merge(id, 1, Integer::sum);

                    BlockEntity be = state.hasBlockEntity() ? level.getBlockEntity(cursor) : null;
                    if (be instanceof SignBlockEntity sign) {
                        signs.add(readSignJson(sign, cursor.immutable()));
                    }

                    String role = classifyKeyBlock(state, id);
                    if (role != null) {
                        double distSq = origin.distSqr(cursor);
                        keyList.add(new KeyBlockEntry(cursor.immutable(), id, role, state, distSq));
                    }
                }
            }
        }

        keyList.sort(Comparator.comparingDouble(k -> k.distSq));
        JsonArray keyBlocks = new JsonArray();
        int limit = Math.min(120, keyList.size());
        for (int i = 0; i < limit; i++) {
            KeyBlockEntry k = keyList.get(i);
            JsonObject ko = new JsonObject();
            ko.addProperty("block", k.id);
            ko.addProperty("role", k.role);
            ko.addProperty("x", k.pos.getX());
            ko.addProperty("y", k.pos.getY());
            ko.addProperty("z", k.pos.getZ());
            ko.addProperty("distance", round2(Math.sqrt(k.distSq)));
            if (k.state.getBlock() instanceof CropBlock crop) {
                ko.addProperty("mature", crop.isMaxAge(k.state));
            }
            keyBlocks.add(ko);
        }

        JsonObject topCounts = new JsonObject();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(20)
                .forEach(e -> topCounts.addProperty(e.getKey(), e.getValue()));

        return new BlocksScan(topCounts, keyBlocks, signs);
    }

    private static String classifyKeyBlock(BlockState state, String id) {
        Block b = state.getBlock();
        if (b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.BARREL || id.endsWith("shulker_box")) {
            return "storage";
        }
        if (b == Blocks.FURNACE || b == Blocks.BLAST_FURNACE || b == Blocks.SMOKER) {
            return "furnace";
        }
        if (b == Blocks.CRAFTING_TABLE) {
            return "crafting_table";
        }
        if (b == Blocks.ANVIL || b == Blocks.CHIPPED_ANVIL || b == Blocks.DAMAGED_ANVIL
                || b == Blocks.ENCHANTING_TABLE || b == Blocks.BREWING_STAND || b == Blocks.COMPOSTER
                || b == Blocks.GRINDSTONE || b == Blocks.SMITHING_TABLE || b == Blocks.STONECUTTER) {
            return "workstation";
        }
        if (b instanceof BedBlock) {
            return "bed";
        }
        if (b instanceof CropBlock || b == Blocks.FARMLAND || b == Blocks.MELON || b == Blocks.PUMPKIN || b == Blocks.SUGAR_CANE) {
            return "farm";
        }
        if (id.endsWith("_ore") || b == Blocks.ANCIENT_DEBRIS) {
            return "ore";
        }
        if (state.is(BlockTags.LOGS)) {
            return "log";
        }
        if (b == Blocks.LAVA) {
            return "hazard_lava";
        }
        if (b == Blocks.WATER) {
            return "water";
        }
        if (b instanceof LeverBlock || b instanceof ButtonBlock || b instanceof DoorBlock) {
            return "redstone_or_door";
        }
        if (b == Blocks.NETHER_PORTAL || b == Blocks.END_PORTAL) {
            return "portal";
        }
        return null;
    }

    public static JsonObject readSignJson(SignBlockEntity sign, BlockPos pos) {
        JsonObject so = new JsonObject();
        so.addProperty("x", pos.getX());
        so.addProperty("y", pos.getY());
        so.addProperty("z", pos.getZ());
        so.add("front", signTextLines(sign.getFrontText()));
        so.add("back", signTextLines(sign.getBackText()));
        return so;
    }

    private static JsonArray signTextLines(SignText text) {
        JsonArray arr = new JsonArray();
        for (Component c : text.getMessages(false)) {
            String s = c.getString();
            if (!s.isEmpty()) {
                arr.add(s);
            }
        }
        return arr;
    }

    public static JsonObject stackSummary(ItemStack stack) {
        JsonObject obj = new JsonObject();
        if (stack.isEmpty()) {
            obj.addProperty("item", "minecraft:air");
            obj.addProperty("count", 0);
            return obj;
        }
        obj.addProperty("item", itemId(stack));
        obj.addProperty("count", stack.getCount());
        if (stack.isDamageableItem()) {
            int max = stack.getMaxDamage();
            int dmg = stack.getDamageValue();
            obj.addProperty("durability", max - dmg);
            obj.addProperty("maxDurability", max);
        }
        return obj;
    }

    public static String itemId(ItemStack stack) {
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id.toString();
    }

    public static String blockId(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        return id.toString();
    }

    public static String entityTypeId(Entity entity) {
        Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        return id.toString();
    }

    private static double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }

    private record EntitiesScan(JsonArray entities, JsonArray itemFrames, int hostileCount, int dropCount) {}

    private record BlocksScan(JsonObject topCounts, JsonArray keyBlocks, JsonArray signs) {}

    private record KeyBlockEntry(BlockPos pos, String id, String role, BlockState state, double distSq) {}
}
