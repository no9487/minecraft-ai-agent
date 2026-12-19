package com.carpetai.skill;

import carpet.patches.EntityPlayerMPFake;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.mixin.FishingHookAccessor;
import com.carpetai.nav.SimpleNavigator;
import com.carpetai.perception.WorldPerception;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Server-thread implementations for block scanning, survival mining, block placement,
 * farming/replanting, and fishing (via {@link FishingHookAccessor}).
 */
final class SkillWorldActions {
    private static final List<String> OVERWORLD_SEEDS = List.of(
            "minecraft:wheat_seeds",
            "minecraft:carrot",
            "minecraft:potato",
            "minecraft:beetroot_seeds",
            "minecraft:melon_seeds",
            "minecraft:pumpkin_seeds",
            "minecraft:torchflower_seeds",
            "minecraft:pitcher_pod"
    );

    private SkillWorldActions() {}

    static void resetBlockTargets(SkillContext c, Map<String, Object> args) {
        c.vars().put("skipped_blocks", new HashSet<String>());
        if (!bool(args, "keep_counts", false)) {
            c.vars().put("mined_count", 0);
            c.vars().put("placed_count", 0);
            c.vars().put("planted_count", 0);
            c.vars().put("fish_caught_count", 0);
        }
        long now = System.currentTimeMillis();
        c.vars().put("last_block_at", now);
        c.vars().put("last_crop_at", now);
        c.vars().put("last_farm_at", now);
        c.vars().put("last_plant_at", now);
        c.vars().put("last_fish_at", now);
    }

    static void skipBlockTarget(SkillContext c, Map<String, Object> args) {
        String prefix = str(args, "prefix", "block");
        Object x = args.containsKey("x") ? args.get("x") : c.vars().get(prefix + "_x");
        Object y = args.containsKey("y") ? args.get("y") : c.vars().get(prefix + "_y");
        Object z = args.containsKey("z") ? args.get("z") : c.vars().get(prefix + "_z");
        if (x == null || y == null || z == null) {
            return;
        }
        String key = x + "," + y + "," + z;
        Set<String> skipped = new HashSet<>();
        if (c.vars().get("skipped_blocks") instanceof Collection<?> existing) {
            for (Object item : existing) {
                if (item instanceof String s) {
                    skipped.add(s);
                }
            }
        }
        skipped.add(key);
        c.vars().put("skipped_blocks", skipped);
        c.vars().put("last_skipped_block", key);
    }

    static SkillStatus findBlock(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        String filter = str(args, "block", "").trim();
        if (filter.isEmpty()) {
            c.setError("find_block 需要指定 block（例如 log、ore、mature_crop、minecraft:coal_ore）");
            return SkillStatus.FAILURE;
        }
        int radius = Math.max(1, Math.min(24, num(args, "radius", 16)));
        String prefix = str(args, "prefix", "block").trim();
        if (prefix.isEmpty()) {
            prefix = "block";
        }
        boolean ignoreSkipped = bool(args, "ignore_skipped", false);
        Set<?> skipped = (!ignoreSkipped && c.vars().get("skipped_blocks") instanceof Set<?> set) ? set : Set.of();

        ServerLevel level = bot.level();
        BlockPos origin = bot.blockPosition();
        int minY = Math.max(level.getMinY(), origin.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, origin.getY() + radius);

        BlockPos bestPos = null;
        String bestId = "";
        double bestScore = Double.MAX_VALUE;
        boolean preferLowerY = filter.equalsIgnoreCase("log") || filter.equalsIgnoreCase("logs") || filter.equalsIgnoreCase("#logs");

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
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
                    String posKey = x + "," + y + "," + z;
                    if (skipped.contains(posKey)) {
                        continue;
                    }
                    if (!matchesBlockFilter(level, cursor, state, filter)) {
                        continue;
                    }
                    double score = origin.distSqr(cursor);
                    if (preferLowerY && y > origin.getY()) {
                        score += (y - origin.getY()) * 2.5;
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        bestPos = cursor.immutable();
                        bestId = WorldPerception.blockId(state.getBlock());
                    }
                }
            }
        }

        String timerKey = "last_" + prefix + "_at";
        if (bestPos == null) {
            c.vars().putIfAbsent("last_block_at", System.currentTimeMillis());
            c.vars().putIfAbsent(timerKey, System.currentTimeMillis());
            c.setError("附近半徑 " + radius + " 內找不到符合的方塊: " + filter);
            return SkillStatus.FAILURE;
        }

        long now = System.currentTimeMillis();
        c.vars().put("last_block_at", now);
        c.vars().put(timerKey, now);
        c.vars().put(prefix + "_x", bestPos.getX());
        c.vars().put(prefix + "_y", bestPos.getY());
        c.vars().put(prefix + "_z", bestPos.getZ());
        c.vars().put(prefix + "_id", bestId);
        return SkillStatus.SUCCESS;
    }

    private static boolean matchesBlockFilter(ServerLevel level, BlockPos pos, BlockState state, String rawFilter) {
        String lower = rawFilter.trim().toLowerCase(Locale.ROOT);
        Block block = state.getBlock();
        String id = WorldPerception.blockId(block);

        switch (lower) {
            case "log", "logs", "#logs" -> {
                return state.is(BlockTags.LOGS);
            }
            case "ore", "ores", "#ores" -> {
                return id.endsWith("_ore") || state.is(Blocks.ANCIENT_DEBRIS);
            }
            case "mature_crop", "crop", "crops" -> {
                if (block instanceof CropBlock crop) {
                    return crop.isMaxAge(state);
                }
                if (block instanceof NetherWartBlock) {
                    return state.getValue(NetherWartBlock.AGE) >= 3;
                }
                if (state.is(Blocks.SUGAR_CANE)) {
                    return level.getBlockState(pos.below()).is(Blocks.SUGAR_CANE);
                }
                return state.is(Blocks.MELON) || state.is(Blocks.PUMPKIN);
            }
            case "farmland_empty", "empty_farmland" -> {
                return (state.is(Blocks.FARMLAND) || state.is(Blocks.SOUL_SAND)) && level.getBlockState(pos.above()).isAir();
            }
            case "crafting_table" -> {
                return state.is(Blocks.CRAFTING_TABLE);
            }
            case "furnace" -> {
                return state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE) || state.is(Blocks.SMOKER);
            }
            case "storage", "chest", "container" -> {
                return state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL) || id.endsWith("shulker_box");
            }
            case "water" -> {
                return state.is(Blocks.WATER) && level.getBlockState(pos.above()).isAir();
            }
        }

        for (String token : lower.split(",")) {
            String part = token.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (part.startsWith("#")) {
                String tagStr = SkillCrafting.normalizeId(part).substring(1);
                Identifier tagId = Identifier.tryParse(tagStr);
                if (tagId != null && state.is(TagKey.create(Registries.BLOCK, tagId))) {
                    return true;
                }
            } else {
                String normalized = SkillCrafting.normalizeId(part);
                if (id.equals(normalized)) {
                    return true;
                }
            }
        }
        return false;
    }

    static SkillStatus findWater(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        int radius = Math.max(2, Math.min(24, num(args, "radius", 12)));
        ServerLevel level = bot.level();
        BlockPos origin = bot.blockPosition();
        int minY = Math.max(level.getMinY(), origin.getY() - 6);
        int maxY = Math.min(level.getMaxY() - 2, origin.getY() + 6);

        BlockPos bestWater = null;
        BlockPos bestShore = null;
        double bestScore = -1e9;

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = origin.getX() + dx;
                int z = origin.getZ() + dz;
                if (!level.hasChunkAt(x, z)) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    BlockPos wp = new BlockPos(x, y, z);
                    if (!level.getBlockState(wp).is(Blocks.WATER) || !level.getBlockState(wp.above()).isAir()) {
                        continue;
                    }
                    int waterNeighbors = 0;
                    for (int nx = -1; nx <= 1; nx++) {
                        for (int nz = -1; nz <= 1; nz++) {
                            if ((nx != 0 || nz != 0) && level.getBlockState(wp.offset(nx, 0, nz)).is(Blocks.WATER)) {
                                waterNeighbors++;
                            }
                        }
                    }
                    BlockPos shore = findNearestDryShore(level, origin, wp);
                    if (shore == null) {
                        continue;
                    }
                    double distPenalty = Math.sqrt(origin.distSqr(shore));
                    double score = waterNeighbors * 3.0 - distPenalty;
                    if (score > bestScore) {
                        bestScore = score;
                        bestWater = wp;
                        bestShore = shore;
                    }
                }
            }
        }

        if (bestWater == null || bestShore == null) {
            c.setError("附近半徑 " + radius + " 內找不到適合釣魚的水域與岸邊站點");
            return SkillStatus.FAILURE;
        }

        c.vars().put("water_x", bestWater.getX());
        c.vars().put("water_y", bestWater.getY());
        c.vars().put("water_z", bestWater.getZ());
        c.vars().put("shore_x", bestShore.getX());
        c.vars().put("shore_y", bestShore.getY());
        c.vars().put("shore_z", bestShore.getZ());
        return SkillStatus.SUCCESS;
    }

    private static BlockPos findNearestDryShore(ServerLevel level, BlockPos botOrigin, BlockPos waterPos) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                double horizSq = dx * dx + dz * dz;
                if (horizSq < 2.0 || horizSq > 18.0) {
                    continue;
                }
                for (int dy = 0; dy <= 3; dy++) {
                    BlockPos cand = waterPos.offset(dx, dy, dz);
                    if (!level.hasChunkAt(cand)) {
                        continue;
                    }
                    if (level.getBlockState(cand).is(Blocks.WATER) || level.getBlockState(cand.below()).is(Blocks.WATER)) {
                        continue;
                    }
                    if (!SimpleNavigator.isStandable(level, cand)) {
                        continue;
                    }
                    double d = botOrigin.distSqr(cand);
                    if (d < bestDist) {
                        bestDist = d;
                        best = cand;
                    }
                }
            }
        }
        return best;
    }

    static SkillStatus placeBlock(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        ServerLevel level = bot.level();
        BlockPos pos = new BlockPos(
                num(args, "x", bot.blockPosition().getX()),
                num(args, "y", bot.blockPosition().getY()),
                num(args, "z", bot.blockPosition().getZ())
        );
        if (!level.hasChunkAt(pos)) {
            c.setError("目標區塊尚未載入: " + pos);
            return SkillStatus.FAILURE;
        }
        if (!bot.isWithinBlockInteractionRange(pos, 1.5)) {
            c.setError("目標放置座標超出互動距離: " + pos);
            return SkillStatus.FAILURE;
        }

        String rawItem = str(args, "item", "").trim();
        String normalizedItem = SkillCrafting.normalizeId(rawItem);
        int slot = findBlockItemSlot(bot.getInventory(), normalizedItem);
        if (slot < 0) {
            c.setError("背包找不到可放置的方塊物品: " + (rawItem.isEmpty() ? "任意方塊" : normalizedItem));
            return SkillStatus.FAILURE;
        }

        ItemStack chosen = bot.getInventory().getItem(slot);
        Block targetBlock = ((BlockItem) chosen.getItem()).getBlock();
        BlockState existing = level.getBlockState(pos);
        if (existing.is(targetBlock)) {
            return SkillStatus.SUCCESS;
        }
        if (!existing.isAir() && !existing.canBeReplaced()) {
            c.setError("目標座標已被其他方塊佔用: " + WorldPerception.blockId(existing.getBlock()));
            return SkillStatus.FAILURE;
        }
        if (bot.getBoundingBox().deflate(0.02).intersects(new AABB(pos))) {
            c.setError("假人正站在目標放置座標上，無法放置方塊: " + pos);
            return SkillStatus.FAILURE;
        }

        equipSlotToMainHand(bot, slot);
        FakePlayerController.actionPack(bot).lookAt(pos.getCenter());

        BlockHitResult hit = buildPlacementHit(level, pos);
        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        bot.swing(InteractionHand.MAIN_HAND, true);

        BlockState after = level.getBlockState(pos);
        if (after.isAir()) {
            c.setError("放置方塊失敗（可能缺少支撐面或受保護）: " + pos);
            return SkillStatus.FAILURE;
        }

        int placed = (c.vars().get("placed_count") instanceof Number n ? n.intValue() : 0) + 1;
        c.vars().put("placed_count", placed);
        c.vars().put("last_placed_block", WorldPerception.blockId(after.getBlock()));
        return SkillStatus.SUCCESS;
    }

    private static BlockHitResult buildPlacementHit(ServerLevel level, BlockPos targetPos) {
        Direction[] order = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.UP};
        for (Direction neighborDir : order) {
            BlockPos neighbor = targetPos.relative(neighborDir);
            BlockState ns = level.getBlockState(neighbor);
            if (!ns.isAir() && !ns.canBeReplaced()) {
                Direction clickFace = neighborDir.getOpposite();
                Vec3 hitVec = Vec3.atCenterOf(neighbor).add(
                        clickFace.getStepX() * 0.5,
                        clickFace.getStepY() * 0.5,
                        clickFace.getStepZ() * 0.5
                );
                return new BlockHitResult(hitVec, clickFace, neighbor, false);
            }
        }
        return new BlockHitResult(targetPos.getCenter(), Direction.UP, targetPos, false);
    }

    static SkillStatus hasSeed(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        String seedFilter = SkillCrafting.normalizeId(str(args, "seed", "auto"));
        int slot = findSeedSlot(bot.getInventory(), seedFilter, false, str(c.vars(), "crop_id", ""));
        if (slot < 0) {
            slot = findSeedSlot(bot.getInventory(), seedFilter, true, str(c.vars(), "crop_id", ""));
        }
        if (slot < 0) {
            c.setError("背包沒有可播種的種子或作物");
            return SkillStatus.FAILURE;
        }
        return SkillStatus.SUCCESS;
    }

    static SkillStatus plantCrop(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        ServerLevel level = bot.level();
        BlockPos rawPos = new BlockPos(
                num(args, "x", bot.blockPosition().getX()),
                num(args, "y", bot.blockPosition().getY()),
                num(args, "z", bot.blockPosition().getZ())
        );
        if (!level.hasChunkAt(rawPos)) {
            c.setError("農地區塊尚未載入: " + rawPos);
            return SkillStatus.FAILURE;
        }

        BlockPos soilPos;
        BlockState atRaw = level.getBlockState(rawPos);
        if (atRaw.is(Blocks.FARMLAND) || atRaw.is(Blocks.SOUL_SAND)) {
            soilPos = rawPos;
        } else if (level.getBlockState(rawPos.below()).is(Blocks.FARMLAND) || level.getBlockState(rawPos.below()).is(Blocks.SOUL_SAND)) {
            soilPos = rawPos.below();
        } else {
            c.setError("指定座標不是耕地或靈魂砂: " + rawPos);
            return SkillStatus.FAILURE;
        }

        BlockPos cropPos = soilPos.above();
        if (!level.getBlockState(cropPos).isAir()) {
            return SkillStatus.SUCCESS;
        }
        if (!bot.isWithinBlockInteractionRange(soilPos, 1.5)) {
            c.setError("耕地超出互動距離: " + soilPos);
            return SkillStatus.FAILURE;
        }

        boolean soulSand = level.getBlockState(soilPos).is(Blocks.SOUL_SAND);
        String seedFilter = SkillCrafting.normalizeId(str(args, "seed", "auto"));
        String lastCropId = str(c.vars(), "crop_id", "");
        int seedSlot = findSeedSlot(bot.getInventory(), seedFilter, soulSand, lastCropId);
        if (seedSlot < 0) {
            c.setError("背包沒有適合此耕地的種子: " + (seedFilter.isEmpty() ? "auto" : seedFilter));
            return SkillStatus.FAILURE;
        }

        equipSlotToMainHand(bot, seedSlot);
        Vec3 topCenter = Vec3.atCenterOf(soilPos).add(0.0, 0.5, 0.0);
        FakePlayerController.actionPack(bot).lookAt(topCenter);
        BlockHitResult hit = new BlockHitResult(topCenter, Direction.UP, soilPos, false);
        bot.gameMode.useItemOn(bot, level, bot.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        bot.swing(InteractionHand.MAIN_HAND, true);

        if (level.getBlockState(cropPos).isAir()) {
            c.setError("播種失敗: " + cropPos);
            return SkillStatus.FAILURE;
        }

        int planted = (c.vars().get("planted_count") instanceof Number n ? n.intValue() : 0) + 1;
        c.vars().put("planted_count", planted);
        c.vars().put("last_plant_at", System.currentTimeMillis());
        return SkillStatus.SUCCESS;
    }

    static SkillStep.RuntimeNode createMiningRuntime(Map<String, Object> args) {
        return new SkillStep.RuntimeNode() {
            private BlockPos targetPos;
            private float progress;
            private boolean started;
            private boolean finished;
            private String targetBlockId = "";

            @Override
            public SkillStatus tick(SkillContext c) {
                if (finished) {
                    return SkillStatus.SUCCESS;
                }
                c.beginAction("mine_block");
                if (c.consumeSkip()) {
                    abort(c);
                    finished = true;
                    return SkillStatus.SUCCESS;
                }
                EntityPlayerMPFake bot = c.bot();
                if (bot == null) {
                    c.setError("假人不在線上: " + c.botName());
                    return SkillStatus.FAILURE;
                }

                ServerLevel level = bot.level();
                if (targetPos == null) {
                    targetPos = new BlockPos(
                            num(args, "x", bot.blockPosition().getX()),
                            num(args, "y", bot.blockPosition().getY()),
                            num(args, "z", bot.blockPosition().getZ())
                    );
                }
                if (!level.hasChunkAt(targetPos)) {
                    c.setError("目標方塊區塊尚未載入: " + targetPos);
                    return SkillStatus.FAILURE;
                }
                if (!bot.isWithinBlockInteractionRange(targetPos, 1.5)) {
                    c.setError("目標方塊超出挖掘距離: " + targetPos);
                    return SkillStatus.FAILURE;
                }

                BlockState state = level.getBlockState(targetPos);
                if (state.isAir() || !state.getFluidState().isEmpty() && state.getDestroySpeed(level, targetPos) <= 0.0F && !state.blocksMotion()) {
                    if (started) {
                        clearCrack(bot);
                        recordMineSuccess(c, targetBlockId);
                        finished = true;
                        return SkillStatus.SUCCESS;
                    }
                    c.setError("指定座標沒有可挖掘的方塊: " + targetPos);
                    return SkillStatus.FAILURE;
                }

                targetBlockId = WorldPerception.blockId(state.getBlock());
                if (state.getDestroySpeed(level, targetPos) < 0.0F) {
                    c.setError("此方塊無法破壞: " + targetBlockId);
                    return SkillStatus.FAILURE;
                }

                boolean autoTool = bool(args, "auto_tool", true);
                boolean requireTool = bool(args, "require_tool", true);
                if (!started) {
                    if (autoTool) {
                        selectBestTool(bot, state);
                    }
                    if (requireTool && !bot.gameMode.isCreative() && state.requiresCorrectToolForDrops()
                            && !bot.getMainHandItem().isCorrectToolForDrops(state)) {
                        c.setError("背包缺少可採集此方塊的合適工具: " + targetBlockId);
                        return SkillStatus.FAILURE;
                    }
                    started = true;
                }

                FakePlayerController.actionPack(bot).lookAt(targetPos.getCenter());
                bot.swing(InteractionHand.MAIN_HAND, true);

                if (bot.gameMode.isCreative()) {
                    bot.gameMode.destroyBlock(targetPos);
                    recordMineSuccess(c, targetBlockId);
                    finished = true;
                    return SkillStatus.SUCCESS;
                }

                float delta = state.getDestroyProgress(bot, level, targetPos);
                if (delta <= 0.0F) {
                    clearCrack(bot);
                    c.setError("目前狀態無法對該方塊造成挖掘進度: " + targetBlockId);
                    return SkillStatus.FAILURE;
                }

                progress += delta;
                if (progress >= 1.0F) {
                    clearCrack(bot);
                    bot.gameMode.destroyBlock(targetPos);
                    recordMineSuccess(c, targetBlockId);
                    finished = true;
                    return SkillStatus.SUCCESS;
                }

                int stage = Math.min(9, (int) (progress * 10.0F));
                level.destroyBlockProgress(bot.getId(), targetPos, stage);
                return SkillStatus.RUNNING;
            }

            private void recordMineSuccess(SkillContext c, String blockId) {
                int mined = (c.vars().get("mined_count") instanceof Number n ? n.intValue() : 0) + 1;
                c.vars().put("mined_count", mined);
                c.vars().put("last_mined_block", blockId);
                c.vars().put("last_block_at", System.currentTimeMillis());
            }

            private void clearCrack(EntityPlayerMPFake bot) {
                if (targetPos != null) {
                    bot.level().destroyBlockProgress(bot.getId(), targetPos, -1);
                }
            }

            @Override
            public void abort(SkillContext c) {
                EntityPlayerMPFake bot = c.bot();
                if (bot != null) {
                    clearCrack(bot);
                    FakePlayerController.actionPack(bot).stopAll();
                }
            }
        };
    }

    static SkillStep.RuntimeNode createFishingRuntime(Map<String, Object> args) {
        return new SkillStep.RuntimeNode() {
            private int phase = 0; // 0=aim, 1=wait-hook, 2=wait-bite, 3=wait-pickup
            private int phaseTicks = 0;
            private Vec3 aimTarget;
            private boolean finished;

            @Override
            public SkillStatus tick(SkillContext c) {
                if (finished) {
                    return SkillStatus.SUCCESS;
                }
                c.beginAction("fish_once");
                if (c.consumeSkip()) {
                    abort(c);
                    finished = true;
                    return SkillStatus.SUCCESS;
                }
                EntityPlayerMPFake bot = c.bot();
                if (bot == null) {
                    c.setError("假人不在線上: " + c.botName());
                    return SkillStatus.FAILURE;
                }

                int rodSlot = findExactItemSlot(bot.getInventory(), "minecraft:fishing_rod");
                if (rodSlot < 0) {
                    c.setError("背包找不到釣竿 (minecraft:fishing_rod)");
                    return SkillStatus.FAILURE;
                }
                equipSlotToMainHand(bot, rodSlot);

                if (aimTarget == null) {
                    BlockPos water = resolveWaterTarget(c, bot, args);
                    if (water == null) {
                        c.setError("附近找不到可拋竿的水面");
                        return SkillStatus.FAILURE;
                    }
                    aimTarget = new Vec3(water.getX() + 0.5, water.getY() + 0.85, water.getZ() + 0.5);
                }

                FakePlayerController.actionPack(bot).lookAt(aimTarget);
                phaseTicks++;

                switch (phase) {
                    case 0 -> {
                        if (bot.fishing != null) {
                            bot.fishing.discard();
                            bot.fishing = null;
                        }
                        if (phaseTicks >= 3) {
                            bot.gameMode.useItem(bot, bot.level(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            phase = 1;
                            phaseTicks = 0;
                        }
                        return SkillStatus.RUNNING;
                    }
                    case 1 -> {
                        if (bot.fishing != null && bot.fishing.isAlive()) {
                            phase = 2;
                            phaseTicks = 0;
                            return SkillStatus.RUNNING;
                        }
                        if (phaseTicks > 15) {
                            c.setError("拋竿失敗，未產生釣魚浮標");
                            return SkillStatus.FAILURE;
                        }
                        return SkillStatus.RUNNING;
                    }
                    case 2 -> {
                        FishingHook hook = bot.fishing;
                        if (hook == null || !hook.isAlive()) {
                            c.setError("釣魚浮標已消失");
                            return SkillStatus.FAILURE;
                        }
                        if (phaseTicks > 30 && hook.onGround() && !hook.isInWater()) {
                            hook.discard();
                            bot.fishing = null;
                            c.setError("釣魚浮標落在陸地上，未進入水中");
                            return SkillStatus.FAILURE;
                        }
                        FishingHookAccessor accessor = (FishingHookAccessor) hook;
                        if (accessor.carpetai$isBiting()) {
                            bot.gameMode.useItem(bot, bot.level(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                            bot.swing(InteractionHand.MAIN_HAND, true);
                            int caught = (c.vars().get("fish_caught_count") instanceof Number n ? n.intValue() : 0) + 1;
                            c.vars().put("fish_caught_count", caught);
                            c.vars().put("last_fish_at", System.currentTimeMillis());
                            phase = 3;
                            phaseTicks = 0;
                            return SkillStatus.RUNNING;
                        }
                        int timeoutTicks = Math.max(100, num(args, "timeout_ticks", 900));
                        if (phaseTicks > timeoutTicks) {
                            bot.gameMode.useItem(bot, bot.level(), bot.getMainHandItem(), InteractionHand.MAIN_HAND);
                            c.setError("等待魚咬鉤逾時 (" + timeoutTicks + " ticks)");
                            return SkillStatus.FAILURE;
                        }
                        return SkillStatus.RUNNING;
                    }
                    case 3 -> {
                        if (phaseTicks >= 12) {
                            finished = true;
                            return SkillStatus.SUCCESS;
                        }
                        return SkillStatus.RUNNING;
                    }
                    default -> {
                        return SkillStatus.FAILURE;
                    }
                }
            }

            @Override
            public void abort(SkillContext c) {
                EntityPlayerMPFake bot = c.bot();
                if (bot != null) {
                    if (bot.fishing != null) {
                        bot.fishing.discard();
                        bot.fishing = null;
                    }
                    FakePlayerController.actionPack(bot).stopAll();
                }
            }
        };
    }

    private static BlockPos resolveWaterTarget(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        if (args.containsKey("x") && args.containsKey("y") && args.containsKey("z")) {
            return new BlockPos(num(args, "x", 0), num(args, "y", 0), num(args, "z", 0));
        }
        if (c.vars().get("water_x") instanceof Number wx
                && c.vars().get("water_y") instanceof Number wy
                && c.vars().get("water_z") instanceof Number wz) {
            BlockPos cached = new BlockPos(wx.intValue(), wy.intValue(), wz.intValue());
            if (bot.blockPosition().distSqr(cached) <= 100.0 && bot.level().getBlockState(cached).is(Blocks.WATER)) {
                return cached;
            }
        }
        ServerLevel level = bot.level();
        BlockPos origin = bot.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -8; dx <= 8; dx++) {
            for (int dz = -8; dz <= 8; dz++) {
                for (int dy = -4; dy <= 2; dy++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (level.hasChunkAt(p) && level.getBlockState(p).is(Blocks.WATER) && level.getBlockState(p.above()).isAir()) {
                        double d = origin.distSqr(p);
                        if (d >= 2.0 && d < bestDist) {
                            bestDist = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static void selectBestTool(EntityPlayerMPFake bot, BlockState state) {
        Inventory inv = bot.getInventory();
        int bestSlot = inv.getSelectedSlot();
        float bestScore = scoreToolForBlock(inv.getItem(bestSlot), state);

        for (int i = 0; i < 36; i++) {
            float score = scoreToolForBlock(inv.getItem(i), state);
            if (score > bestScore + 0.01F) {
                bestScore = score;
                bestSlot = i;
            }
        }
        if (bestSlot != inv.getSelectedSlot()) {
            equipSlotToMainHand(bot, bestSlot);
        }
    }

    private static float scoreToolForBlock(ItemStack stack, BlockState state) {
        if (stack.isEmpty()) {
            return 1.05F; // Prefer empty hand over damaging irrelevant tools when speed is 1.0
        }
        if (stack.isDamageableItem() && (stack.getMaxDamage() - stack.getDamageValue()) <= 1) {
            return 0.01F; // Preserve tools at 1 durability
        }
        float speed = stack.getDestroySpeed(state);
        boolean correct = stack.isCorrectToolForDrops(state);
        if (correct) {
            return 1000.0F + speed;
        }
        if (speed > 1.0F) {
            return 10.0F + speed;
        }
        return stack.isDamageableItem() ? 0.5F : 1.0F;
    }

    static void equipSlotToMainHand(EntityPlayerMPFake bot, int slot) {
        Inventory inv = bot.getInventory();
        if (slot < 0 || slot >= 36) {
            return;
        }
        if (slot < 9) {
            FakePlayerController.actionPack(bot).setSlot(slot + 1);
        } else {
            int selected = inv.getSelectedSlot();
            ItemStack swap = inv.getItem(selected);
            inv.setItem(selected, inv.getItem(slot));
            inv.setItem(slot, swap);
        }
    }

    private static int findExactItemSlot(Inventory inv, String itemId) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && WorldPerception.itemId(st).equals(itemId)) {
                return i;
            }
        }
        return -1;
    }

    private static int findBlockItemSlot(Inventory inv, String normalizedItem) {
        boolean any = normalizedItem.isEmpty() || normalizedItem.equals("any") || normalizedItem.equals("all") || normalizedItem.equals("auto");
        int selected = inv.getSelectedSlot();
        ItemStack held = inv.getItem(selected);
        if (!held.isEmpty() && held.getItem() instanceof BlockItem
                && (any || WorldPerception.itemId(held).equals(normalizedItem))) {
            return selected;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() instanceof BlockItem
                    && (any || WorldPerception.itemId(st).equals(normalizedItem))) {
                return i;
            }
        }
        return -1;
    }

    private static int findSeedSlot(Inventory inv, String seedFilter, boolean soulSand, String preferredCropId) {
        if (!seedFilter.isEmpty() && !seedFilter.equals("auto") && !seedFilter.equals("any")) {
            return findExactItemSlot(inv, seedFilter);
        }
        if (soulSand) {
            return findExactItemSlot(inv, "minecraft:nether_wart");
        }
        String preferredSeed = switch (preferredCropId) {
            case "minecraft:wheat" -> "minecraft:wheat_seeds";
            case "minecraft:carrots" -> "minecraft:carrot";
            case "minecraft:potatoes" -> "minecraft:potato";
            case "minecraft:beetroots" -> "minecraft:beetroot_seeds";
            default -> "";
        };
        if (!preferredSeed.isEmpty()) {
            int slot = findExactItemSlot(inv, preferredSeed);
            if (slot >= 0) {
                return slot;
            }
        }
        for (String candidate : OVERWORLD_SEEDS) {
            int slot = findExactItemSlot(inv, candidate);
            if (slot >= 0) {
                return slot;
            }
        }
        return -1;
    }

    private static int num(Map<String, Object> m, String k, int d) {
        Object v = m.get(k);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return d;
    }

    private static boolean bool(Map<String, Object> m, String k, boolean d) {
        Object v = m.get(k);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v != null) {
            String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
            if (s.equals("true") || s.equals("1") || s.equals("yes")) {
                return true;
            }
            if (s.equals("false") || s.equals("0") || s.equals("no")) {
                return false;
            }
        }
        return d;
    }

    private static String str(Map<String, Object> m, String k, String d) {
        Object v = m.get(k);
        return v == null ? d : String.valueOf(v);
    }
}
