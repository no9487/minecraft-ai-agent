package com.carpetai.skill;

import carpet.patches.EntityPlayerMPFake;
import com.carpetai.perception.WorldPerception;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.PlacementInfo;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Server-thread crafting helper supporting 2x2 personal inventory recipes and
 * 3x3 nearby crafting table recipes using Minecraft's RecipeManager.
 */
final class SkillCrafting {
    private SkillCrafting() {}

    static String normalizeId(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || trimmed.equals("all") || trimmed.equals("any") || trimmed.equals("auto")) {
            return trimmed;
        }
        if (trimmed.startsWith("#")) {
            String body = trimmed.substring(1);
            return "#" + (body.contains(":") ? body : "minecraft:" + body);
        }
        return trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
    }

    static SkillStatus craft(SkillContext c, EntityPlayerMPFake bot, Map<String, Object> args) {
        String rawTarget = String.valueOf(args.getOrDefault("item", "")).trim();
        if (rawTarget.isEmpty()) {
            c.setError("craft 需要指定目標物品 item（例如 minecraft:oak_planks）");
            return SkillStatus.FAILURE;
        }
        String targetItem = normalizeId(rawTarget);
        String rawRecipeFilter = String.valueOf(args.getOrDefault("recipe", "")).trim();
        String recipeFilter = rawRecipeFilter.isEmpty() ? "" : normalizeId(rawRecipeFilter);
        int requestedCount = args.get("count") instanceof Number n ? n.intValue() : parseInt(args.get("count"), 1);
        if (requestedCount <= 0) {
            c.setError("craft 的 count 必須為正整數");
            return SkillStatus.FAILURE;
        }

        ServerLevel level = bot.level();
        boolean hasTable = findNearbyCraftingTable(bot) != null;

        Collection<RecipeHolder<?>> allRecipes = c.server().getRecipeManager().getRecipes();
        List<RecipeHolder<CraftingRecipe>> matchingRecipes = new ArrayList<>();
        boolean blockedByTable = false;

        for (RecipeHolder<?> holder : allRecipes) {
            if (!(holder.value() instanceof CraftingRecipe craftingRecipe)) {
                continue;
            }
            String recipeId = holder.id().identifier().toString();
            if (!recipeFilter.isEmpty() && !recipeId.equals(recipeFilter)) {
                continue;
            }
            ItemStack sampleOutput = probeRecipeOutput(craftingRecipe, level);
            if (sampleOutput.isEmpty() || !WorldPerception.itemId(sampleOutput).equals(targetItem)) {
                continue;
            }
            boolean needsTable = requiresCraftingTable(craftingRecipe);
            if (needsTable && !hasTable) {
                blockedByTable = true;
                continue;
            }
            @SuppressWarnings("unchecked")
            RecipeHolder<CraftingRecipe> typed = (RecipeHolder<CraftingRecipe>) holder;
            matchingRecipes.add(typed);
        }

        if (matchingRecipes.isEmpty()) {
            if (blockedByTable) {
                c.setError("合成 " + targetItem + " 需要 3x3 工作台，但互動範圍內沒有工作台 (minecraft:crafting_table)");
            } else {
                c.setError("找不到可合成此物品的配方: " + targetItem);
            }
            return SkillStatus.FAILURE;
        }

        int totalCrafted = 0;
        int batches = 0;
        boolean usedTable = false;
        String usedRecipeId = "";

        while (totalCrafted < requestedCount) {
            CraftBatch batch = null;
            for (RecipeHolder<CraftingRecipe> holder : matchingRecipes) {
                batch = planSingleBatch(holder, bot.getInventory(), level);
                if (batch != null) {
                    break;
                }
            }
            if (batch == null) {
                break;
            }

            Inventory inv = bot.getInventory();
            for (int slotIndex : batch.consumedSlots()) {
                inv.removeItem(slotIndex, 1);
            }
            NonNullList<ItemStack> remainders = batch.holder().value().getRemainingItems(batch.input());
            for (ItemStack rem : remainders) {
                if (!rem.isEmpty()) {
                    inv.placeItemBackInInventory(rem.copy());
                }
            }

            ItemStack produced = batch.output().copy();
            int count = produced.getCount();
            inv.placeItemBackInInventory(produced);

            totalCrafted += count;
            batches++;
            usedTable = usedTable || requiresCraftingTable(batch.holder().value());
            usedRecipeId = batch.holder().id().identifier().toString();
        }

        if (totalCrafted == 0) {
            c.setError("背包材料不足，無法合成: " + targetItem);
            return SkillStatus.FAILURE;
        }

        String boardKey = String.valueOf(args.getOrDefault("key", "craft_result")).trim();
        if (boardKey.isEmpty()) {
            boardKey = "craft_result";
        }
        JsonObject report = new JsonObject();
        report.addProperty("item", targetItem);
        report.addProperty("recipe", usedRecipeId);
        report.addProperty("requestedCount", requestedCount);
        report.addProperty("craftedCount", totalCrafted);
        report.addProperty("batches", batches);
        report.addProperty("usedCraftingTable", usedTable);
        report.addProperty("tick", level.getGameTime());

        c.vars().put(boardKey, report);
        c.vars().put(boardKey + "_summary", "合成 " + targetItem + " x" + totalCrafted + "（批次=" + batches + "）");
        c.chatReply("合成完成：" + targetItem + " x" + totalCrafted + "（共 " + batches + " 次）");
        return SkillStatus.SUCCESS;
    }

    static BlockPos findNearbyCraftingTable(EntityPlayerMPFake bot) {
        ServerLevel level = bot.level();
        BlockPos origin = bot.blockPosition();
        int r = 6;
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (!level.hasChunkAt(p) || !bot.isWithinBlockInteractionRange(p, 1.5)) {
                        continue;
                    }
                    if (level.getBlockState(p).is(Blocks.CRAFTING_TABLE)) {
                        double d = origin.distSqr(p);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static boolean requiresCraftingTable(CraftingRecipe recipe) {
        if (recipe instanceof ShapedRecipe shaped) {
            return shaped.getWidth() > 2 || shaped.getHeight() > 2;
        }
        PlacementInfo info = recipe.placementInfo();
        return !info.isImpossibleToPlace() && info.ingredients().size() > 4;
    }

    private static ItemStack probeRecipeOutput(CraftingRecipe recipe, ServerLevel level) {
        try {
            if (recipe instanceof ShapedRecipe shaped) {
                int w = shaped.getWidth();
                int h = shaped.getHeight();
                List<Optional<Ingredient>> opts = shaped.getIngredients();
                List<ItemStack> grid = new ArrayList<>(w * h);
                for (int i = 0; i < w * h; i++) {
                    Optional<Ingredient> opt = i < opts.size() ? opts.get(i) : Optional.empty();
                    grid.add(opt.map(SkillCrafting::sampleIngredientStack).orElse(ItemStack.EMPTY));
                }
                CraftingInput input = CraftingInput.of(w, h, grid);
                return shaped.matches(input, level) ? shaped.assemble(input) : ItemStack.EMPTY;
            }

            PlacementInfo info = recipe.placementInfo();
            if (info.isImpossibleToPlace() || info.ingredients().isEmpty()) {
                return ItemStack.EMPTY;
            }
            List<Ingredient> ings = info.ingredients();
            int dim = ings.size() <= 4 ? 2 : 3;
            List<ItemStack> grid = new ArrayList<>(dim * dim);
            for (int i = 0; i < dim * dim; i++) {
                grid.add(i < ings.size() ? sampleIngredientStack(ings.get(i)) : ItemStack.EMPTY);
            }
            CraftingInput input = CraftingInput.of(dim, dim, grid);
            return recipe.matches(input, level) ? recipe.assemble(input) : ItemStack.EMPTY;
        } catch (Exception e) {
            return ItemStack.EMPTY;
        }
    }

    private static ItemStack sampleIngredientStack(Ingredient ingredient) {
        return ingredient.items().findFirst().map(ItemStack::new).orElse(ItemStack.EMPTY);
    }

    private static CraftBatch planSingleBatch(RecipeHolder<CraftingRecipe> holder, Inventory inv, ServerLevel level) {
        CraftingRecipe recipe = holder.value();
        ItemStack[] sim = new ItemStack[36];
        for (int i = 0; i < 36; i++) {
            sim[i] = inv.getItem(i).copy();
        }

        List<Integer> consumedSlots = new ArrayList<>();
        CraftingInput input;

        if (recipe instanceof ShapedRecipe shaped) {
            int w = shaped.getWidth();
            int h = shaped.getHeight();
            List<Optional<Ingredient>> opts = shaped.getIngredients();
            List<ItemStack> grid = new ArrayList<>(w * h);
            for (int i = 0; i < w * h; i++) {
                Optional<Ingredient> opt = i < opts.size() ? opts.get(i) : Optional.empty();
                if (opt.isEmpty()) {
                    grid.add(ItemStack.EMPTY);
                    continue;
                }
                int foundSlot = takeMatchingFromSim(sim, opt.get());
                if (foundSlot < 0) {
                    return null;
                }
                consumedSlots.add(foundSlot);
                grid.add(inv.getItem(foundSlot).copyWithCount(1));
            }
            input = CraftingInput.of(w, h, grid);
        } else {
            PlacementInfo info = recipe.placementInfo();
            if (info.isImpossibleToPlace() || info.ingredients().isEmpty()) {
                return null;
            }
            List<Ingredient> ings = info.ingredients();
            int dim = ings.size() <= 4 ? 2 : 3;
            List<ItemStack> grid = new ArrayList<>(dim * dim);
            for (int i = 0; i < dim * dim; i++) {
                if (i >= ings.size()) {
                    grid.add(ItemStack.EMPTY);
                    continue;
                }
                int foundSlot = takeMatchingFromSim(sim, ings.get(i));
                if (foundSlot < 0) {
                    return null;
                }
                consumedSlots.add(foundSlot);
                grid.add(inv.getItem(foundSlot).copyWithCount(1));
            }
            input = CraftingInput.of(dim, dim, grid);
        }

        if (!recipe.matches(input, level)) {
            return null;
        }
        ItemStack output = recipe.assemble(input);
        if (output.isEmpty()) {
            return null;
        }
        return new CraftBatch(holder, input, output, consumedSlots);
    }

    private static int takeMatchingFromSim(ItemStack[] sim, Ingredient ingredient) {
        for (int i = 0; i < sim.length; i++) {
            if (!sim[i].isEmpty() && ingredient.test(sim[i])) {
                sim[i].shrink(1);
                return i;
            }
        }
        return -1;
    }

    private static int parseInt(Object raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private record CraftBatch(
            RecipeHolder<CraftingRecipe> holder,
            CraftingInput input,
            ItemStack output,
            List<Integer> consumedSlots
    ) {}
}
