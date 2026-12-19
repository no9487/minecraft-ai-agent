package com.carpetai.skill;

import com.carpetai.bot.FakePlayerController;
import com.carpetai.nav.SimpleNavigator;
import com.carpetai.perception.WorldPerception;
import com.carpetai.waypoint.WaypointManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.Container;
import net.minecraft.world.Nameable;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import java.util.Map;
import java.util.List;
import java.util.TreeMap;

/** Small server-thread-only atomic operations used by YAML skills. */
public final class SkillPrimitives {
    private SkillPrimitives() {}
    public static SkillStep.RuntimeNode createRuntime(String name, Map<String,Object> args, SkillContext ctx) {
        if ("mine_block".equals(name) || "break_block".equals(name)) {
            return SkillWorldActions.createMiningRuntime(args);
        }
        if ("fish_once".equals(name) || "fish".equals(name)) {
            return SkillWorldActions.createFishingRuntime(args);
        }
        return new SkillStep.RuntimeNode() {
            private SimpleNavigator.NavSession nav;
            private BlockPos navGoal;
            private boolean done;
            private int waitUntil = -1;
            private int collectStartTick = -1;
            private int huntLastAttack = -100;
            private int huntFoodLevel = -1;
            private int huntEatStart = -1;
            private int huntRecoveryStart = -1;
            private int huntNoEventStart = -1;
            private SkillStep.RuntimeNode garrisonHunt;
            private boolean garrisonCallPushed;
            private boolean homeBedUsed;
            private BlockPos cachedBed;
            private int nextBedScanTick;
            private List<BlockPos> safeCandidates;
            private int safeCandidateIndex;
            public SkillStatus tick(SkillContext c) {
                if (done) return SkillStatus.SUCCESS;
                c.beginAction(name);
                if(c.consumeSkip()){abort(c);done=true;return SkillStatus.SUCCESS;}
                var bot=c.bot(); if(bot==null){c.setError("假人不在線上: "+c.botName()); return SkillStatus.FAILURE;}
                try {
                    switch(name) {
                        case "wait", "wait_ticks" -> { int ticks=num(args,"ticks",1); if(waitUntil<0) waitUntil=c.totalTicks()+Math.max(1,ticks); if(c.totalTicks()<waitUntil) return SkillStatus.RUNNING; }
                        case "say" -> c.chatReply(str(args,"message",""));
                        case "inspect_surroundings", "perceive" -> {
                            JsonObject view=WorldPerception.perceive(bot, num(args,"radius",16));
                            c.vars().put("last_inspect", view);
                            c.vars().put("last_inspect_summary", "座標="+bot.blockPosition()+" 維度="+bot.level().dimension().identifier()+
                                    " 血量="+view.getAsJsonObject("self").get("health").getAsString()+" 飢餓="+view.getAsJsonObject("self").get("food").getAsString()+
                                    " entities="+view.getAsJsonArray("entities").size()+" keyBlocks="+view.getAsJsonArray("keyBlocks").size());
                            JsonObject self=view.getAsJsonObject("self");
                            c.chatReply("環境快照：座標="+bot.blockPosition()+" 維度="+bot.level().dimension().identifier()+
                                    " 血量="+self.get("health").getAsString()+" 飢餓="+self.get("food").getAsString()+
                                    " 附近實體="+view.getAsJsonArray("entities").size()+" 重點方塊="+view.getAsJsonArray("keyBlocks").size()+
                                    " 警示="+view.getAsJsonObject("alerts"));
                        }
                        case "set_var" -> { String key=str(args,"key",""); if(key.isBlank()){c.setError("set_var 需要 key");return SkillStatus.FAILURE;} c.vars().put(key,args.get("value")); }
                        case "queue_report" -> c.chatReply("執行中="+com.carpetai.skill.SkillManager.get().status(c.botName())+" | 待辦="+com.carpetai.skill.SkillManager.get().queueStatus(c.botName())+" | 目標="+c.vars().getOrDefault("task_target","未指定"));
                        case "stop" -> FakePlayerController.actionPack(bot).stopAll();
                        case "swim_stroke" -> {
                            if(!bot.isInWater()){FakePlayerController.actionPack(bot).stopMovement();c.setError("假人已離水");return SkillStatus.FAILURE;}
                            var pack=FakePlayerController.actionPack(bot);
                            pack.setForward(1.0F);
                            pack.start(carpet.helpers.EntityPlayerActionPack.ActionType.JUMP,carpet.helpers.EntityPlayerActionPack.Action.once());
                        }
                        case "is_in_water" -> {if(!bot.isInWater()){c.setError("假人不在水中");return SkillStatus.FAILURE;}}
                        case "move_to" -> { BlockPos goal=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ())); if(nav==null) nav=new SimpleNavigator.NavSession(goal,num(args,"tolerance",1),false); var r=nav.tick(bot); if(r==SimpleNavigator.NavSession.Result.RUNNING)return SkillStatus.RUNNING; if(r==SimpleNavigator.NavSession.Result.FAILED){c.setError("無法抵達座標 "+goal);return SkillStatus.FAILURE;} }
                        case "safe_move_to" -> { BlockPos goal=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ())); if(nav==null) nav=new SimpleNavigator.NavSession(goal,num(args,"tolerance",1),false); var r=nav.tick(bot); if(r==SimpleNavigator.NavSession.Result.RUNNING)return SkillStatus.RUNNING; if(r==SimpleNavigator.NavSession.Result.FAILED){c.setError("安全尋路無法抵達座標 "+goal);return SkillStatus.FAILURE;} }
                        case "fast_move_to" -> { BlockPos goal=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ())); if(nav==null)nav=new SimpleNavigator.NavSession(goal,num(args,"tolerance",1),true); var r=nav.tick(bot); if(r==SimpleNavigator.NavSession.Result.RUNNING)return SkillStatus.RUNNING;if(r==SimpleNavigator.NavSession.Result.FAILED){c.setError("快速移動無法抵達座標 "+goal);return SkillStatus.FAILURE;} }
                        case "look_at" -> FakePlayerController.actionPack(bot).lookAt(new Vec3(num(args,"x",0)+.5,num(args,"y",0)+.5,num(args,"z",0)+.5));
                        case "hand" -> {String item=SkillCrafting.normalizeId(str(args,"item",""));var inv=bot.getInventory();int found=-1;for(int slot=0;slot<inv.getContainerSize();slot++)if(!inv.getItem(slot).isEmpty()&&com.carpetai.perception.WorldPerception.itemId(inv.getItem(slot)).equals(item)){found=slot;break;}if(found<0){c.setError("背包找不到物品: "+item);return SkillStatus.FAILURE;}if(found<9)FakePlayerController.actionPack(bot).setSlot(found+1);else{int selected=inv.getSelectedSlot();net.minecraft.world.item.ItemStack swap=inv.getItem(selected);inv.setItem(selected,inv.getItem(found));inv.setItem(found,swap);}}
                        case "eat" -> {var inv=bot.getInventory();int foodSlot=-1;for(int slot=0;slot<inv.getContainerSize();slot++)if(!inv.getItem(slot).isEmpty()&&isFood(com.carpetai.perception.WorldPerception.itemId(inv.getItem(slot)))){foodSlot=slot;break;}if(foodSlot<0){c.setError("背包沒有可辨識的食物");return SkillStatus.FAILURE;}if(foodSlot>=9){int selected=inv.getSelectedSlot();net.minecraft.world.item.ItemStack swap=inv.getItem(selected);inv.setItem(selected,inv.getItem(foodSlot));inv.setItem(foodSlot,swap);foodSlot=selected;}FakePlayerController.actionPack(bot).setSlot(foodSlot+1);if(bot.getFoodData().getFoodLevel()>=20){c.setError("飢餓值已滿");return SkillStatus.FAILURE;}FakePlayerController.actionPack(bot).start(carpet.helpers.EntityPlayerActionPack.ActionType.USE,carpet.helpers.EntityPlayerActionPack.Action.once());}
                        case "attack" -> {String targetName=str(args,"target","");String targetUuid=str(args,"target_uuid","");var target=bot.level().getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,bot.getBoundingBox().inflate(num(args,"radius",16)),e->e.isAlive()&&e!=bot&&(targetUuid.isBlank()||e.getUUID().toString().equalsIgnoreCase(targetUuid))&&(targetName.isBlank()||e.getName().getString().equalsIgnoreCase(targetName)||com.carpetai.perception.WorldPerception.entityTypeId(e).equals(targetName))).stream().min(java.util.Comparator.comparingDouble(bot::distanceToSqr)).orElse(null);if(target==null){c.setError("找不到指定攻擊目標: "+targetName+" "+targetUuid);return SkillStatus.FAILURE;}FakePlayerController.actionPack(bot).lookAt(target.getEyePosition());FakePlayerController.actionPack(bot).start(carpet.helpers.EntityPlayerActionPack.ActionType.ATTACK,carpet.helpers.EntityPlayerActionPack.Action.once());}
                        case "use" -> {BlockPos pos=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ()));if(bot.level().getBlockState(pos).isAir()){c.setError("指定座標沒有可互動方塊: "+pos);return SkillStatus.FAILURE;}bot.gameMode.useItemOn(bot,bot.level(),bot.getMainHandItem(),net.minecraft.world.InteractionHand.MAIN_HAND,new net.minecraft.world.phys.BlockHitResult(pos.getCenter(),net.minecraft.core.Direction.UP,pos,false));}
                        case "read_container", "inspect_container" -> {
                            BlockPos pos=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ()));
                            if(!bot.level().hasChunkAt(pos)){c.setError("容器所在區塊尚未載入: "+pos);return SkillStatus.FAILURE;}
                            double range=bot.getContainerInteractionRange()+1.0;
                            if(bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos))>range*range){c.setError("容器超出假人的互動距離: "+pos);return SkillStatus.FAILURE;}
                            var state=bot.level().getBlockState(pos);
                            BlockEntity blockEntity=bot.level().getBlockEntity(pos);
                            Container container;
                            String source="block_entity";
                            if(state.is(Blocks.ENDER_CHEST)){
                                container=bot.getEnderChestInventory();
                                source="bot_ender_chest_inventory";
                            }else if(blockEntity instanceof Container found){
                                container=found;
                                if(state.getBlock() instanceof ChestBlock chestBlock){
                                    Container combined=ChestBlock.getContainer(chestBlock,state,bot.level(),pos,false);
                                    if(combined!=null)container=combined;
                                }
                            }else{
                                c.setError("指定方塊不是可讀取的容器: "+WorldPerception.blockId(state.getBlock()));
                                return SkillStatus.FAILURE;
                            }
                            if(blockEntity instanceof BaseContainerBlockEntity||state.is(Blocks.ENDER_CHEST)){
                                AbstractContainerMenu menu=createContainerMenu(bot,state,blockEntity);
                                if(menu==null){c.setError("容器上鎖或目前無法開啟: "+pos);return SkillStatus.FAILURE;}
                                menu.removed(bot);
                            }
                            JsonObject snapshot=containerSnapshot(bot,pos,state.getBlock(),blockEntity,container,source);
                            String boardKey=str(args,"key","container_data");
                            if(boardKey.isBlank())boardKey="container_data";
                            c.vars().put(boardKey,snapshot);
                            c.vars().put(boardKey+"_summary",snapshot.get("summary").getAsString());
                            c.vars().put(boardKey+"_read_at",bot.level().getGameTime());
                            c.chatReply("已讀取容器 "+pos+"，物品槽 "+snapshot.get("occupiedSlots").getAsInt()+" / "+snapshot.get("slotCount").getAsInt()+"；黑板鍵="+boardKey);
                        }
                        case "inventory" -> {
                            BlockPos pos=new BlockPos(num(args,"x",bot.blockPosition().getX()),num(args,"y",bot.blockPosition().getY()),num(args,"z",bot.blockPosition().getZ()));
                            if(!bot.level().hasChunkAt(pos)){c.setError("容器所在區塊尚未載入: "+pos);return SkillStatus.FAILURE;}
                            double range=bot.getContainerInteractionRange()+1.0;
                            if(bot.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos))>range*range){c.setError("容器超出假人的互動距離: "+pos);return SkillStatus.FAILURE;}
                            var state=bot.level().getBlockState(pos);
                            BlockEntity blockEntity=bot.level().getBlockEntity(pos);
                            AbstractContainerMenu menu=createContainerMenu(bot,state,blockEntity);
                            if(menu==null){c.setError("指定方塊不是可操作的容器，或容器上鎖: "+WorldPerception.blockId(state.getBlock()));return SkillStatus.FAILURE;}
                            try{
                                int containerSlots=menu.slots.size()-36;
                                if(containerSlots<=0){c.setError("容器 Menu 沒有可用的物品槽");return SkillStatus.FAILURE;}
                                String direction=str(args,"direction","deposit").toLowerCase(java.util.Locale.ROOT);
                                Boolean toContainer=switch(direction){case "deposit","store","to_container"->true;case "withdraw","take","from_container"->false;default->null;};
                                if(toContainer==null){c.setError("direction 必須是 deposit 或 withdraw");return SkillStatus.FAILURE;}
                                String itemFilter=str(args,"item","all");
                                int requested=num(args,"count",-1);
                                if(requested==0){c.setError("count 必須是正數或 -1（全部）");return SkillStatus.FAILURE;}
                                int destinationSlot=num(args,"slot",-1);
                                int destinationSlotCount=toContainer?containerSlots:36;
                                if(destinationSlot < -1||destinationSlot>=destinationSlotCount){c.setError("目標欄位超出範圍: slot="+destinationSlot+"，可用範圍為 -1 到 "+(destinationSlotCount-1));return SkillStatus.FAILURE;}
                                int limit=requested<0?Integer.MAX_VALUE:requested;
                                TransferResult transfer=transferInventory(bot,menu,containerSlots,toContainer,itemFilter,limit,destinationSlot);
                                if(transfer.moved()==0){c.setError("沒有符合條件且可轉移的物品: "+itemFilter);return SkillStatus.FAILURE;}
                                String boardKey=str(args,"key","inventory_transfer");
                                if(boardKey.isBlank())boardKey="inventory_transfer";
                                JsonObject report=new JsonObject();
                                report.addProperty("direction",toContainer?"deposit":"withdraw");
                                report.addProperty("x",pos.getX());report.addProperty("y",pos.getY());report.addProperty("z",pos.getZ());
                                report.addProperty("block",WorldPerception.blockId(state.getBlock()));
                                report.addProperty("itemFilter",itemFilter);report.addProperty("requestedCount",requested);
                                report.addProperty("destinationSlot",destinationSlot);
                                report.addProperty("movedCount",transfer.moved());report.addProperty("dimension",bot.level().dimension().identifier().toString());
                                JsonObject movedItems=new JsonObject();transfer.items().forEach((id,count)->movedItems.addProperty(id,count));report.add("items",movedItems);
                                report.addProperty("tick",bot.level().getGameTime());
                                c.vars().put(boardKey,report);
                                c.vars().put(boardKey+"_summary","方向="+(toContainer?"存入":"取出")+"，總數="+transfer.moved()+"，物品="+movedItems);
                                c.chatReply("容器物品轉移完成："+(toContainer?"存入":"取出")+" "+transfer.moved()+" 件，目標欄位="+(destinationSlot<0?"自動":destinationSlot)+"；黑板鍵="+boardKey);
                            }finally{
                                menu.removed(bot);
                            }
                        }
                        case "reset_hunt_targets" -> {c.vars().put("hunt_skipped_targets",new java.util.HashSet<String>());c.vars().put("last_hostile_at",System.currentTimeMillis());}
                        case "skip_hunt_target" -> {Object raw=c.vars().get("hunt_target_uuid");if(raw instanceof String uuid&&!uuid.isBlank()){java.util.HashSet<String> skipped=new java.util.HashSet<>();Object existing=c.vars().get("hunt_skipped_targets");if(existing instanceof java.util.Collection<?> collection)for(Object value:collection)if(value instanceof String id)skipped.add(id);skipped.add(uuid);c.vars().put("hunt_skipped_targets",skipped);c.vars().put("last_skipped_hunt_target",uuid);}}
                        case "find_hostile" -> {Object skippedValue=c.vars().get("hunt_skipped_targets");java.util.Set<?> skipped=skippedValue instanceof java.util.Set<?> set?set:java.util.Set.of();var target=bot.level().getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,bot.getBoundingBox().inflate(num(args,"radius",16)),e->e.isAlive()&&e!=bot&&e.getType().getCategory()==net.minecraft.world.entity.MobCategory.MONSTER&&!skipped.contains(e.getUUID().toString())).stream().min(java.util.Comparator.comparingDouble(bot::distanceToSqr)).orElse(null);if(target==null){c.vars().putIfAbsent("last_hostile_at",System.currentTimeMillis());c.setError("附近找不到可追擊的敵對生物");return SkillStatus.FAILURE;}c.vars().put("last_hostile_at",System.currentTimeMillis());c.vars().put("hunt_target",target.getName().getString());c.vars().put("hunt_target_type",com.carpetai.perception.WorldPerception.entityTypeId(target));c.vars().put("hunt_target_uuid",target.getUUID().toString());c.vars().put("hunt_x",target.blockPosition().getX());c.vars().put("hunt_y",target.blockPosition().getY());c.vars().put("hunt_z",target.blockPosition().getZ());}
                        case "find_drop" -> {var target=bot.level().getEntitiesOfClass(ItemEntity.class,bot.getBoundingBox().inflate(num(args,"radius",16)),ItemEntity::isAlive).stream().min(java.util.Comparator.comparingDouble(bot::distanceToSqr)).orElse(null);if(target==null){c.vars().putIfAbsent("last_drop_at",System.currentTimeMillis());c.setError("附近沒有掉落物");return SkillStatus.FAILURE;}c.vars().put("last_drop_at",System.currentTimeMillis());c.vars().put("drop_x",target.blockPosition().getX());c.vars().put("drop_y",target.blockPosition().getY());c.vars().put("drop_z",target.blockPosition().getZ());c.vars().put("drop_item",com.carpetai.perception.WorldPerception.itemId(target.getItem()));}
                        case "find_player" -> {String playerName=str(args,"player","");var player=playerName.isBlank()?c.server().getPlayerList().getPlayers().stream().filter(p->!(p instanceof carpet.patches.EntityPlayerMPFake)).min(java.util.Comparator.comparingDouble(bot::distanceToSqr)).orElse(null):c.server().getPlayerList().getPlayerByName(playerName);if(player==null||player instanceof carpet.patches.EntityPlayerMPFake){c.setError("找不到目標玩家: "+playerName);return SkillStatus.FAILURE;}c.vars().put("target_player",player.getName().getString());c.vars().put("target_x",player.blockPosition().getX());c.vars().put("target_y",player.blockPosition().getY());c.vars().put("target_z",player.blockPosition().getZ());}
                        case "find_bed" -> {BlockPos bed=findNearbyBed(bot,num(args,"radius",16));if(bed==null){c.setError("附近找不到床");return SkillStatus.FAILURE;}c.vars().put("bed_x",bed.getX());c.vars().put("bed_y",bed.getY());c.vars().put("bed_z",bed.getZ());}
                        case "is_night" -> {long time=Math.floorMod(bot.level().getOverworldClockTime(),24000L);if(time<13000||time>=23000){c.setError("現在不是夜晚");return SkillStatus.FAILURE;}}
                        case "find_safe_block" -> {var candidates=findSafeCandidates(bot,num(args,"radius",12));if(candidates.isEmpty()){c.setError("附近找不到安全方塊");return SkillStatus.FAILURE;}BlockPos safe=candidates.getFirst();c.vars().put("safe_x",safe.getX());c.vars().put("safe_y",safe.getY());c.vars().put("safe_z",safe.getZ());}
                        case "needs_food" -> {if(bot.getFoodData().getFoodLevel()>num(args,"food_below",10)&&bot.getHealth()>num(args,"health_below",8)){c.setError("目前不需要補給");return SkillStatus.FAILURE;}}
                        case "idle_timeout" -> {String timer=str(args,"timer","last_hostile_at");c.vars().putIfAbsent(timer,System.currentTimeMillis());long since=c.vars().get(timer) instanceof Number n?n.longValue():System.currentTimeMillis();if(System.currentTimeMillis()-since<num(args,"seconds",60)*1000L){c.setError("still active");return SkillStatus.FAILURE;}}
                        case "query_entity_data" -> {
                            String selector=str(args,"target","self");net.minecraft.world.entity.Entity entity;
                            if(selector.equalsIgnoreCase("self")||selector.equalsIgnoreCase("@s"))entity=bot;
                            else entity=bot.level().getEntities(bot,bot.getBoundingBox().inflate(num(args,"radius",16)),e->e.isAlive()&&(e.getName().getString().equalsIgnoreCase(selector)||com.carpetai.perception.WorldPerception.entityTypeId(e).equals(selector))).stream().min(java.util.Comparator.comparingDouble(bot::distanceToSqr)).orElse(null);
                            if(entity==null){c.setError("找不到要查詢的實體: "+selector);return SkillStatus.FAILURE;}
                            var output=net.minecraft.world.level.storage.TagValueOutput.createWithContext(net.minecraft.util.ProblemReporter.DISCARDING,bot.level().registryAccess());
                            entity.saveWithoutId(output);
                            var nbt=output.buildResult();
                            nbt.putString("id",com.carpetai.perception.WorldPerception.entityTypeId(entity));
                            String boardKey=str(args,"key","entity_data");
                            c.vars().put(boardKey,nbt.toString());
                            c.vars().put(boardKey+"_type",com.carpetai.perception.WorldPerception.entityTypeId(entity));
                            c.vars().put(boardKey+"_name",entity.getName().getString());
                            c.vars().put(boardKey+"_queried_at",System.currentTimeMillis());
                        }
                        case "reset_block_targets" -> SkillWorldActions.resetBlockTargets(c,args);
                        case "skip_block_target" -> SkillWorldActions.skipBlockTarget(c,args);
                        case "find_block" -> { if(SkillWorldActions.findBlock(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "find_water", "find_fishing_spot" -> { if(SkillWorldActions.findWater(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "place_block" -> { if(SkillWorldActions.placeBlock(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "plant_crop", "replant" -> { if(SkillWorldActions.plantCrop(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "has_seed" -> { if(SkillWorldActions.hasSeed(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "craft" -> { if(SkillCrafting.craft(c,bot,args)==SkillStatus.FAILURE) return SkillStatus.FAILURE; }
                        case "resolve_waypoint", "get_waypoint" -> {
                            String wpName=str(args,"waypoint",str(args,"name","")).trim();
                            if(wpName.isEmpty()){c.setError("未指定地標名稱");return SkillStatus.FAILURE;}
                            WaypointManager.Waypoint wp=WaypointManager.get(wpName);
                            if(wp==null){c.setError("找不到地標: "+wpName);return SkillStatus.FAILURE;}
                            String botDim=bot.level().dimension().identifier().toString();
                            if(!wp.dimension().equals(botDim)){c.setError("地標 "+wpName+" 位於不同維度 ("+wp.dimension()+")");return SkillStatus.FAILURE;}
                            String prefix=str(args,"prefix","wp").trim();
                            if(prefix.isEmpty())prefix="wp";
                            c.vars().put(prefix+"_x",(int)Math.floor(wp.x()));
                            c.vars().put(prefix+"_y",(int)Math.floor(wp.y()));
                            c.vars().put(prefix+"_z",(int)Math.floor(wp.z()));
                            c.vars().put(prefix+"_name",wp.name());
                            c.vars().put(prefix+"_dimension",wp.dimension());
                        }
                        case "set_waypoint" -> {
                            String wpName=str(args,"waypoint",str(args,"name","")).trim();
                            if(wpName.isEmpty()){c.setError("set_waypoint 需要指定地標名稱");return SkillStatus.FAILURE;}
                            double wx=args.containsKey("x")?num(args,"x",bot.blockPosition().getX())+0.5:bot.getX();
                            double wy=args.containsKey("y")?num(args,"y",bot.blockPosition().getY()):bot.getY();
                            double wz=args.containsKey("z")?num(args,"z",bot.blockPosition().getZ())+0.5:bot.getZ();
                            String dim=bot.level().dimension().identifier().toString();
                            WaypointManager.set(wpName,dim,wx,wy,wz,bot.getYRot(),bot.getXRot());
                            c.chatReply("已設定地標 "+wpName+" -> ("+(int)Math.floor(wx)+", "+(int)Math.floor(wy)+", "+(int)Math.floor(wz)+")");
                        }
                        case "counter_reached" -> {
                            String key=str(args,"key","mined_count");
                            int current=c.vars().get(key) instanceof Number n?n.intValue():0;
                            int target=num(args,"target",1);
                            boolean reached=target>0&&current>=target;
                            if(!reached){
                                String idleTimer=str(args,"idle_timer","");
                                int idleSeconds=num(args,"idle_seconds",0);
                                if(!idleTimer.isBlank()&&idleSeconds>0){
                                    long since=c.vars().get(idleTimer) instanceof Number n?n.longValue():System.currentTimeMillis();
                                    if(System.currentTimeMillis()-since>=idleSeconds*1000L)reached=true;
                                }
                            }
                            if(!reached){c.setError("counter not reached");return SkillStatus.FAILURE;}
                        }
                        default -> { c.setError("未知原子技能: "+name); return SkillStatus.FAILURE; }
                    }
                    done=true; return SkillStatus.SUCCESS;
                } catch(Exception e){c.setError(name+": "+e.getMessage());return SkillStatus.FAILURE;}
            }
            public void abort(SkillContext c){if(garrisonHunt!=null)garrisonHunt.abort(c);if(garrisonCallPushed){c.popCall();garrisonCallPushed=false;}var b=c.bot();if(b!=null)FakePlayerController.actionPack(b).stopAll();}
        };
    }
    private static int num(Map<String,Object> m,String k,int d){
        Object v=m.get(k);
        if(v instanceof Number n)return n.intValue();
        if(v!=null){
            try{return (int)Math.floor(Double.parseDouble(String.valueOf(v).trim()));}catch(NumberFormatException ignored){}
        }
        return d;
    }
    private static String str(Map<String,Object> m,String k,String d){return String.valueOf(m.getOrDefault(k,d));}
    private static AbstractContainerMenu createContainerMenu(carpet.patches.EntityPlayerMPFake bot,net.minecraft.world.level.block.state.BlockState state,BlockEntity blockEntity){
        if(state.is(Blocks.ENDER_CHEST)&&blockEntity instanceof EnderChestBlockEntity enderChest){
            var enderInventory=bot.getEnderChestInventory();
            enderInventory.setActiveChest(enderChest);
            return ChestMenu.threeRows(0,bot.getInventory(),enderInventory);
        }
        if(blockEntity instanceof BaseContainerBlockEntity container){
            if(state.getBlock() instanceof ChestBlock chestBlock){
                if(!container.canOpen(bot))return null;
                BlockPos partnerPos=ChestBlock.getConnectedBlockPos(container.getBlockPos(),state);
                if(!partnerPos.equals(container.getBlockPos())&&bot.level().hasChunkAt(partnerPos)
                        &&bot.level().getBlockEntity(partnerPos) instanceof BaseContainerBlockEntity partner&&!partner.canOpen(bot))return null;
                Container chest=ChestBlock.getContainer(chestBlock,state,bot.level(),container.getBlockPos(),false);
                if(chest==null)return null;
                return switch(chest.getContainerSize()){
                    case 27 -> ChestMenu.threeRows(0,bot.getInventory(),chest);
                    case 54 -> ChestMenu.sixRows(0,bot.getInventory(),chest);
                    default -> null;
                };
            }
            return container.createMenu(0,bot.getInventory(),bot);
        }
        return null;
    }
    private static TransferResult transferInventory(carpet.patches.EntityPlayerMPFake bot,AbstractContainerMenu menu,int containerSlots,boolean toContainer,String itemFilter,int limit,int destinationSlot){
        int sourceStart=toContainer?containerSlots:0;
        int sourceEnd=toContainer?menu.slots.size():containerSlots;
        int destinationStart=toContainer?0:containerSlots;
        int destinationEnd=toContainer?containerSlots:menu.slots.size();
        Map<String,Integer> movedItems=new TreeMap<>();
        int moved=0;
        boolean allItems=itemFilter.isBlank()||itemFilter.equalsIgnoreCase("all");
        for(int sourceIndex=sourceStart;sourceIndex<sourceEnd&&moved<limit;sourceIndex++){
            Slot source=menu.slots.get(sourceIndex);
            ItemStack sourceStack=source.getItem();
            if(sourceStack.isEmpty()||(!allItems&&!WorldPerception.itemId(sourceStack).equals(itemFilter))
                    ||!source.isActive()||!source.allowModification(bot)||!source.mayPickup(bot))continue;
            int requested=Math.min(sourceStack.getCount(),limit-moved);
            ItemStack original=sourceStack.copy();
            ItemStack extracted=source.safeTake(requested,requested,bot);
            if(extracted.isEmpty())continue;
            String itemId=WorldPerception.itemId(extracted);
            ItemStack pending=extracted.copy();
            int inserted=0;
            for(int destinationIndex=destinationStart;destinationIndex<destinationEnd&&!pending.isEmpty();destinationIndex++){
                Slot destination=menu.slots.get(destinationIndex);
                if(destinationSlot>=0&&destination.getContainerSlot()!=destinationSlot)continue;
                if(!destination.isActive()||!destination.allowModification(bot)||!destination.mayPlace(pending))continue;
                ItemStack present=destination.getItem();
                if(!present.isEmpty()&&!ItemStack.isSameItemSameComponents(present,pending))continue;
                int capacity=destination.getMaxStackSize(pending)-(present.isEmpty()?0:present.getCount());
                if(capacity<=0)continue;
                int offerCount=Math.min(pending.getCount(),capacity);
                ItemStack offered=pending.copyWithCount(offerCount);
                ItemStack remainder=destination.safeInsert(offered,offerCount);
                int accepted=offerCount-(remainder.isEmpty()?0:remainder.getCount());
                if(accepted>0){pending.shrink(accepted);inserted+=accepted;}
            }
            if(inserted<extracted.getCount())source.setByPlayer(original.copyWithCount(original.getCount()-inserted));
            if(inserted>0){moved+=inserted;movedItems.merge(itemId,inserted,Integer::sum);}
        }
        return new TransferResult(moved,Map.copyOf(movedItems));
    }
    private record TransferResult(int moved,Map<String,Integer> items){}
    private static JsonObject containerSnapshot(carpet.patches.EntityPlayerMPFake bot,BlockPos pos,net.minecraft.world.level.block.Block block,BlockEntity blockEntity,Container container,String source){
        JsonObject result=new JsonObject();
        result.addProperty("x",pos.getX());result.addProperty("y",pos.getY());result.addProperty("z",pos.getZ());
        result.addProperty("block",WorldPerception.blockId(block));result.addProperty("source",source);
        result.addProperty("dimension",bot.level().dimension().identifier().toString());
        if(blockEntity instanceof Nameable nameable)result.addProperty("name",nameable.getName().getString());
        int occupied=0,totalItems=0;
        JsonArray slots=new JsonArray();
        Map<String,Integer> totals=new TreeMap<>();
        for(int i=0;i<container.getContainerSize();i++){
            var stack=container.getItem(i);
            JsonObject slot=WorldPerception.stackSummary(stack);slot.addProperty("slot",i);slots.add(slot);
            if(!stack.isEmpty()){
                occupied++;totalItems+=stack.getCount();
                totals.merge(WorldPerception.itemId(stack),stack.getCount(),Integer::sum);
            }
        }
        JsonObject itemCounts=new JsonObject();totals.forEach((item,count)->itemCounts.addProperty(item,count));
        result.addProperty("slotCount",container.getContainerSize());result.addProperty("occupiedSlots",occupied);
        result.addProperty("emptySlots",container.getContainerSize()-occupied);result.addProperty("totalItemCount",totalItems);
        result.add("itemCounts",itemCounts);result.add("slots",slots);
        if(blockEntity instanceof AbstractFurnaceBlockEntity furnace){
            AbstractContainerMenu menu=furnace.createMenu(0,bot.getInventory(),bot);
            try{if(menu instanceof AbstractFurnaceMenu furnaceMenu){
                    JsonObject processing=new JsonObject();
                    processing.addProperty("lit",furnaceMenu.isLit());
                    processing.addProperty("fuelRemainingFraction",furnaceMenu.getLitProgress());
                    processing.addProperty("cookProgress",furnaceMenu.getBurnProgress());
                    result.add("processing",processing);
                }}finally{if(menu!=null)menu.removed(bot);}
        }else if(blockEntity instanceof BrewingStandBlockEntity brewing){
            AbstractContainerMenu menu=brewing.createMenu(0,bot.getInventory(),bot);
            try{if(menu instanceof BrewingStandMenu brewingMenu){
                    JsonObject processing=new JsonObject();
                    processing.addProperty("fuel",brewingMenu.getFuel());
                    processing.addProperty("brewingTicks",brewingMenu.getBrewingTicks());
                    result.add("processing",processing);
                }}finally{if(menu!=null)menu.removed(bot);}
        }
        result.addProperty("summary",totals.isEmpty()?"容器為空":"物品種類="+totals.size()+"，物品總數="+totalItems+"，已佔用槽位="+occupied);
        return result;
    }
    private static boolean isFood(String id){return id.matches("minecraft:(apple|golden_apple|enchanted_golden_apple|bread|carrot|potato|baked_potato|beetroot|beetroot_soup|dried_kelp|melon_slice|sweet_berries|glow_berries|cookie|pumpkin_pie|mushroom_stew|rabbit_stew|suspicious_stew|cooked_beef|beef|cooked_porkchop|porkchop|cooked_chicken|chicken|cooked_mutton|mutton|cooked_rabbit|rabbit|cooked_cod|cod|cooked_salmon|salmon|tropical_fish|pufferfish|rotten_flesh|spider_eye)");}
    private static int findFoodSlot(carpet.patches.EntityPlayerMPFake bot){var inv=bot.getInventory();for(int i=0;i<inv.getContainerSize();i++)if(!inv.getItem(i).isEmpty()&&isFood(com.carpetai.perception.WorldPerception.itemId(inv.getItem(i))))return i;return -1;}
    private static BlockPos findNearbyBed(carpet.patches.EntityPlayerMPFake bot,int radius){BlockPos origin=bot.blockPosition();BlockPos best=null;double bestDist=Double.MAX_VALUE;for(int x=-radius;x<=radius;x++)for(int z=-radius;z<=radius;z++)for(int y=-6;y<=6;y++){BlockPos p=origin.offset(x,y,z);if(bot.level().hasChunkAt(p)&&bot.level().getBlockState(p).getBlock() instanceof net.minecraft.world.level.block.BedBlock){double d=origin.distSqr(p);if(d<bestDist){best=p;bestDist=d;}}}return best;}
    private static List<BlockPos> findSafeCandidates(carpet.patches.EntityPlayerMPFake bot,int radius){BlockPos origin=bot.blockPosition();List<BlockPos> candidates=new java.util.ArrayList<>();var hostiles=bot.level().getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class,bot.getBoundingBox().inflate(radius+8),e->e.isAlive()&&e.getType().getCategory()==net.minecraft.world.entity.MobCategory.MONSTER);for(int x=-radius;x<=radius;x++)for(int z=-radius;z<=radius;z++)for(int y=-4;y<=6;y++){BlockPos p=origin.offset(x,y,z);if(!bot.level().hasChunkAt(p)||!bot.level().getBlockState(p.below()).blocksMotion()||SimpleNavigator.isHazard(bot.level().getBlockState(p.below()))||!SimpleNavigator.isStandable(bot.level(),p))continue;boolean hostile=hostiles.stream().anyMatch(e->e.distanceToSqr(Vec3.atCenterOf(p))<9);if(!hostile)candidates.add(p);}candidates.sort(java.util.Comparator.comparingDouble(origin::distSqr));return candidates;}
}
