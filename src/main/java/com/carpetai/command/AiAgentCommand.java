package com.carpetai.command;

import com.carpetai.CarpetAiMod;
import com.carpetai.CarpetAiSettings;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.bridge.AiBridgeServer;
import com.carpetai.chat.ChatTriggerHandler;
import com.carpetai.skill.SkillManager;
import com.carpetai.perception.WorldPerception;
import com.carpetai.waypoint.WaypointManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/** Commands for bridge diagnostics and skill execution. */
public final class AiAgentCommand {
    private AiAgentCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext context) {
        var root = literal("aiagent").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS));
        root.then(literal("status").executes(c -> {
            CommandSourceStack source=c.getSource(); AiBridgeServer bridge=CarpetAiMod.getBridge();
            int bots=FakePlayerController.getFakePlayers(source.getServer()).size();
            String msg=bridge==null ? "[CarpetAI] Bridge: STOPPED | Enabled="+CarpetAiSettings.aiAgentEnabled+" | Bots="+bots :
                    String.format("[CarpetAI] Bridge: http://127.0.0.1:%d | SSE Clients=%d | Bots=%d",bridge.getPort(),bridge.getSseClientCount(),bots);
            source.sendSuccess(()->Component.literal(msg),false); return 1;
        }));
        root.then(literal("ask").then(argument("instruction",StringArgumentType.greedyString()).executes(c -> {
            ServerPlayer player=c.getSource().getPlayer(); if(player==null){c.getSource().sendFailure(Component.literal("Must be run by a player."));return 0;}
            String instruction=StringArgumentType.getString(c,"instruction");
            boolean handled=ChatTriggerHandler.handleIncomingChat(player,CarpetAiSettings.aiAgentChatPrefix+" "+instruction);
            if(handled)c.getSource().sendSuccess(()->Component.literal("[CarpetAI] Sent to AI agent: "+instruction),false); return handled?1:0;
        })));
        var skill=literal("skill");
        skill.then(literal("list").executes(c->{var all=SkillManager.get().skills(); c.getSource().sendSuccess(()->Component.literal("[CarpetAI] Skills ("+all.size()+"): "+all.stream().map(s->s.name()).toList()),false);return all.size();}));
        var skillArg=argument("skill",StringArgumentType.word())
                .suggests((c,builder)->SharedSuggestionProvider.suggest(SkillManager.get().skills().stream().map(s->s.name()),builder))
                .executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),java.util.Map.of()));
        skillArg.then(argument("player",StringArgumentType.word())
                .suggests((c,builder)->SharedSuggestionProvider.suggest(c.getSource().getServer().getPlayerList().getPlayers().stream().filter(p->!(p instanceof carpet.patches.EntityPlayerMPFake)).map(p->p.getName().getString()),builder))
                .executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),java.util.Map.of("player",StringArgumentType.getString(c,"player")))));
        skillArg.then(argument("x",IntegerArgumentType.integer()).then(argument("y",IntegerArgumentType.integer()).then(argument("z",IntegerArgumentType.integer())
                .executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),java.util.Map.of("x",IntegerArgumentType.getInteger(c,"x"),"y",IntegerArgumentType.getInteger(c,"y"),"z",IntegerArgumentType.getInteger(c,"z")))))));
        skillArg.then(argument("parameters",StringArgumentType.greedyString())
                .suggests((c,builder)->suggestSkillParams(c.getSource(),StringArgumentType.getString(c,"skill"),builder))
                .executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),parseSkillParams(StringArgumentType.getString(c,"parameters")))));
        var run=literal("run").then(argument("bot",StringArgumentType.word())
                .suggests((c,builder)->SharedSuggestionProvider.suggest(FakePlayerController.getFakePlayers(c.getSource().getServer()).stream().map(b->b.getName().getString()),builder))
                .then(skillArg));
        skill.then(run);
        skill.then(literal("insert").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).then(argument("skill",StringArgumentType.word()).suggests((c,b)->SharedSuggestionProvider.suggest(SkillManager.get().skills().stream().map(s->s.name()),b)).executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),java.util.Map.of(),true)).then(argument("parameters",StringArgumentType.greedyString()).suggests((c,b)->suggestSkillParams(c.getSource(),StringArgumentType.getString(c,"skill"),b)).executes(c->startSkill(c.getSource(),StringArgumentType.getString(c,"bot"),StringArgumentType.getString(c,"skill"),parseSkillParams(StringArgumentType.getString(c,"parameters")),true))))));
        skill.then(literal("enqueue").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).then(argument("priority",IntegerArgumentType.integer(0,100)).then(argument("skill",StringArgumentType.word()).suggests((c,b)->SharedSuggestionProvider.suggest(SkillManager.get().skills().stream().map(s->s.name()),b)).executes(c->enqueueSkill(c.getSource(),StringArgumentType.getString(c,"bot"),IntegerArgumentType.getInteger(c,"priority"),StringArgumentType.getString(c,"skill"),java.util.Map.of())).then(argument("parameters",StringArgumentType.greedyString()).suggests((c,b)->suggestSkillParams(c.getSource(),StringArgumentType.getString(c,"skill"),b)).executes(c->enqueueSkill(c.getSource(),StringArgumentType.getString(c,"bot"),IntegerArgumentType.getInteger(c,"priority"),StringArgumentType.getString(c,"skill"),parseSkillParams(StringArgumentType.getString(c,"parameters")))))))));
        skill.then(literal("stop").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).executes(c->{String bot=StringArgumentType.getString(c,"bot");boolean ok=SkillManager.get().stop(bot);c.getSource().sendSuccess(()->Component.literal(ok?"[CarpetAI] Stopped skill on "+bot:"[CarpetAI] No active skill for "+bot),false);return ok?1:0;})));
        skill.then(literal("status").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).executes(c->{String bot=StringArgumentType.getString(c,"bot");c.getSource().sendSuccess(()->Component.literal("[CarpetAI] "+bot+": "+SkillManager.get().status(bot)+" | queue="+SkillManager.get().queueStatus(bot)),false);return 1;})));
        skill.then(literal("skip").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).executes(c->{String bot=StringArgumentType.getString(c,"bot");boolean ok=SkillManager.get().skip(bot);c.getSource().sendSuccess(()->Component.literal(ok?"[CarpetAI] Skipping current action for "+bot:"[CarpetAI] No active skill for "+bot),false);return ok?1:0;})));
        skill.then(literal("process").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).executes(c->{String bot=StringArgumentType.getString(c,"bot");c.getSource().sendSuccess(()->Component.literal("[CarpetAI Process] "+bot+": "+SkillManager.get().process(bot)),false);return 1;})));
        skill.then(literal("debug").then(argument("bot",StringArgumentType.word())
                .suggests((c,builder)->SharedSuggestionProvider.suggest(FakePlayerController.getFakePlayers(c.getSource().getServer()).stream().map(b->b.getName().getString()),builder))
                .executes(c->{
                    String botName=StringArgumentType.getString(c,"bot");
                    var bot=FakePlayerController.findFakePlayer(c.getSource().getServer(),botName);
                    if(bot==null){c.getSource().sendFailure(Component.literal("[CarpetAI Debug] 找不到在線假人: "+botName));return 0;}
                    c.getSource().sendSuccess(()->Component.literal("[CarpetAI Debug] 即時狀態 | Skill="+SkillManager.get().status(botName)),false);
                    var state=WorldPerception.perceive(bot,WorldPerception.MAX_RADIUS);
                    String[] lines=new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(state).split("\\R");
                    for(String line:lines)c.getSource().sendSuccess(()->Component.literal(line),false);
                    return 1;
                })));
        skill.then(literal("reload").executes(c->{try{SkillManager.get().load(c.getSource().getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("carpetai").resolve("skills"));c.getSource().sendSuccess(()->Component.literal("[CarpetAI] Reloaded "+SkillManager.get().skills().size()+" skills"),false);return 1;}catch(java.io.IOException e){c.getSource().sendFailure(Component.literal("Skill reload failed: "+e.getMessage()));return 0;}}));
        skill.then(literal("board").then(argument("bot",StringArgumentType.word()).suggests((c,b)->suggestBots(c.getSource(),b)).executes(c->{
            String bot=StringArgumentType.getString(c,"bot"); var values=SkillManager.get().blackboard(bot);
            if(values.isEmpty()){c.getSource().sendSuccess(()->Component.literal("[CarpetAI Board] "+bot+" is empty"),false);return 1;}
            String json=new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(values);
            for(String line:json.split("\\R"))c.getSource().sendSuccess(()->Component.literal(line),false);return 1;
        })));
        root.then(skill);

        var waypoint = literal("waypoint");
        waypoint.then(literal("list").executes(c -> {
            var arr = WaypointManager.listJson();
            if (arr.isEmpty()) {
                c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] 目前尚未設定任何地標"), false);
                return 0;
            }
            c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] 地標列表 (" + arr.size() + "):"), false);
            for (var el : arr) {
                var o = el.getAsJsonObject();
                String line = " - " + o.get("name").getAsString() + " @ " + o.get("dimension").getAsString()
                        + " (" + Math.round(o.get("x").getAsDouble()) + ", " + Math.round(o.get("y").getAsDouble()) + ", " + Math.round(o.get("z").getAsDouble()) + ")";
                c.getSource().sendSuccess(() -> Component.literal(line), false);
            }
            return arr.size();
        }));
        waypoint.then(literal("set").then(argument("name", StringArgumentType.word())
                .executes(c -> {
                    ServerPlayer p = c.getSource().getPlayer();
                    if (p == null) {
                        c.getSource().sendFailure(Component.literal("請由玩家執行或明確指定 x y z 座標"));
                        return 0;
                    }
                    String name = StringArgumentType.getString(c, "name");
                    String dim = p.level().dimension().identifier().toString();
                    WaypointManager.set(name, dim, p.getX(), p.getY(), p.getZ(), p.getYRot(), p.getXRot());
                    c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] 已儲存地標 " + name + " -> (" + p.blockPosition().getX() + ", " + p.blockPosition().getY() + ", " + p.blockPosition().getZ() + ")"), false);
                    return 1;
                })
                .then(argument("x", IntegerArgumentType.integer())
                        .then(argument("y", IntegerArgumentType.integer())
                                .then(argument("z", IntegerArgumentType.integer())
                                        .executes(c -> {
                                            String name = StringArgumentType.getString(c, "name");
                                            int x = IntegerArgumentType.getInteger(c, "x");
                                            int y = IntegerArgumentType.getInteger(c, "y");
                                            int z = IntegerArgumentType.getInteger(c, "z");
                                            String dim = c.getSource().getLevel().dimension().identifier().toString();
                                            WaypointManager.set(name, dim, x + 0.5, y, z + 0.5, 0.0F, 0.0F);
                                            c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] 已儲存地標 " + name + " -> (" + x + ", " + y + ", " + z + ")"), false);
                                            return 1;
                                        }))))));
        waypoint.then(literal("remove").then(argument("name", StringArgumentType.word())
                .suggests((c, b) -> SharedSuggestionProvider.suggest(waypointNames(), b))
                .executes(c -> {
                    String name = StringArgumentType.getString(c, "name");
                    boolean removed = WaypointManager.remove(name);
                    if (!removed) {
                        c.getSource().sendFailure(Component.literal("[CarpetAI] 找不到地標: " + name));
                        return 0;
                    }
                    c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] 已移除地標: " + name), false);
                    return 1;
                })));
        root.then(waypoint);

        dispatcher.register(root);

        // Carpet owns /player. Brigadier merges same-named nodes, so this exact path
        // replaces Carpet's spawn execution while preserving its other /player actions.
        dispatcher.register(literal("player").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(argument("player", StringArgumentType.word())
                        .then(literal("spawn").executes(c -> {
                            String bot = StringArgumentType.getString(c, "player");
                            String near = c.getSource().getPlayer() == null ? "" : c.getSource().getPlayer().getName().getString();
                            JsonObject result = FakePlayerController.spawnBot(c.getSource().getServer(), bot, near);
                            if (!result.has("ok") || !result.get("ok").getAsBoolean()) {
                                c.getSource().sendFailure(Component.literal("[CarpetAI] " + result.get("error").getAsString()));
                                return 0;
                            }
                            c.getSource().sendSuccess(() -> Component.literal("[CarpetAI] Spawn requested for " + bot), false);
                            return 1;
                        }))));
    }

    private static int startSkill(CommandSourceStack source,String bot,String skill,java.util.Map<String,Object> params){
        return startSkill(source,bot,skill,params,false);
    }
    private static int startSkill(CommandSourceStack source,String bot,String skill,java.util.Map<String,Object> params,boolean insert){
        if(FakePlayerController.findFakePlayer(source.getServer(),bot)==null){source.sendFailure(Component.literal("Fake player not found: "+bot));return 0;}
        boolean started=insert?SkillManager.get().insert(source.getServer(),bot,skill,params,50):SkillManager.get().start(source.getServer(),bot,skill,params);
        if(!started){source.sendFailure(Component.literal("Skill not found: "+skill));return 0;}
        source.sendSuccess(()->Component.literal("[CarpetAI] "+(insert?"Inserted ":"Started ")+skill+" on "+bot),false);return 1;
    }
    private static int enqueueSkill(CommandSourceStack source,String bot,int priority,String skill,java.util.Map<String,Object> params){
        if(FakePlayerController.findFakePlayer(source.getServer(),bot)==null){source.sendFailure(Component.literal("Fake player not found: "+bot));return 0;}
        if(!SkillManager.get().enqueue(source.getServer(),bot,skill,params,priority)){source.sendFailure(Component.literal("Skill unavailable or queue is full (limit 15): "+skill));return 0;}
        source.sendSuccess(()->Component.literal("[CarpetAI] Queued "+skill+" priority="+priority+" for "+bot),false);return 1;
    }
    private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestBots(CommandSourceStack source,SuggestionsBuilder builder){return SharedSuggestionProvider.suggest(FakePlayerController.getFakePlayers(source.getServer()).stream().map(b->b.getName().getString()),builder);}

    private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> suggestSkillParams(CommandSourceStack source,String skill,SuggestionsBuilder builder){
        var def=SkillManager.get().definition(skill);
        if(def==null)return builder.buildFuture();
        String current=builder.getRemaining();
        int lastSpace=current.lastIndexOf(' ');
        SuggestionsBuilder tokenBuilder=builder.createOffset(builder.getStart()+lastSpace+1);
        String token=current.substring(lastSpace+1);
        java.util.Set<String> used=new java.util.HashSet<>();
        for(String part:current.split("\\s+"))if(part.contains("="))used.add(part.substring(0,part.indexOf('=')));
        java.util.List<String> suggestions=new java.util.ArrayList<>();
        for(var entry:def.params().entrySet())if(!used.contains(entry.getKey())){
            if(entry.getKey().equals("player")){
                for(var player:source.getServer().getPlayerList().getPlayers())if(!(player instanceof carpet.patches.EntityPlayerMPFake))suggestions.add("player="+player.getName().getString());
            }else if(entry.getKey().equals("waypoint")){
                for(String wpName:waypointNames())suggestions.add("waypoint="+wpName);
                suggestions.add("waypoint=");
            }else suggestions.add(entry.getKey()+"="+(entry.getValue().defaultValue()==null?"":entry.getValue().defaultValue()));
        }
        return SharedSuggestionProvider.suggest(suggestions,tokenBuilder);
    }

    private static java.util.List<String> waypointNames(){
        java.util.List<String> names=new java.util.ArrayList<>();
        for(var el:WaypointManager.listJson())names.add(el.getAsJsonObject().get("name").getAsString());
        return names;
    }
    private static java.util.Map<String,Object> parseSkillParams(String raw){
        java.util.Map<String,Object> result=new java.util.HashMap<>();
        for(String pair:raw.trim().split("\\s+")){
            int eq=pair.indexOf('='); if(eq<=0)continue;
            String key=pair.substring(0,eq), value=pair.substring(eq+1);
            try{result.put(key,Integer.parseInt(value));}catch(NumberFormatException ignored){result.put(key,value);}
        }
        return result;
    }
}
