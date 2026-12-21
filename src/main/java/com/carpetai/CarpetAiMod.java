package com.carpetai;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import carpet.api.settings.SettingsManager;
import carpet.patches.EntityPlayerMPFake;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.bridge.AiBridgeServer;
import com.carpetai.chat.ChatTriggerHandler;
import com.carpetai.command.AiAgentCommand;
import com.carpetai.skill.SkillManager;
import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;

public class CarpetAiMod implements ModInitializer, CarpetExtension {
    public static final String MOD_ID = "carpetai";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static SettingsManager settingsManager;
    private static volatile AiBridgeServer bridgeServer;
    private static volatile MinecraftServer activeServer;

    @Override
    public void onInitialize() {
        String version = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("0.1.0");
        settingsManager = new SettingsManager(version, MOD_ID, "Carpet AI Agent");
        CarpetServer.manageExtension(this);

        ChatTriggerHandler.register();
        ServerTickEvents.END_SERVER_TICK.register(server -> SkillManager.get().tick(server));
        registerEntityEvents();
        LOGGER.info("Carpet AI Agent initialized (version {})", version);
    }

    @Override
    public void onGameStarted() {
        settingsManager.parseSettingsClass(CarpetAiSettings.class);
        settingsManager.registerRuleObserver((source, changedRule, userInput) -> {
            MinecraftServer server = activeServer;
            if (server == null) {
                return;
            }
            String ruleName = changedRule.name();
            if ("aiAgentEnabled".equals(ruleName) || "aiAgentPort".equals(ruleName)) {
                server.execute(() -> {
                    if (!CarpetAiSettings.aiAgentEnabled) {
                        stopBridge();
                    } else if (bridgeServer == null || bridgeServer.getPort() != CarpetAiSettings.aiAgentPort) {
                        startBridge(server);
                    }
                });
            }
        });
    }

    @Override
    public SettingsManager extensionSettingsManager() {
        return settingsManager;
    }

    @Override
    public void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext commandBuildContext) {
        AiAgentCommand.register(dispatcher, commandBuildContext);
    }

    @Override
    public void onServerLoaded(MinecraftServer server) {
        try {
            SkillManager.get().load(server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("carpetai").resolve("skills"));
        } catch (IOException e) {
            LOGGER.error("Failed to load skills", e);
        }
        if (CarpetAiSettings.aiAgentEnabled) {
            startBridge(server);
        }
        activeServer = server;
    }

    @Override
    public void onServerClosed(MinecraftServer server) {
        activeServer = null;
        stopBridge();
    }

    @Override
    public void onPlayerLoggedIn(ServerPlayer player) {
        if (player instanceof EntityPlayerMPFake fake && bridgeServer != null) {
            bridgeServer.publishEvent("bot_spawned", FakePlayerController.toBotStateJson(fake));
            return;
        }
        player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                "[CarpetAI] 在專案資料夾的終端機執行以下指令以啟動 Python Agent（可複製）： py agent/agent.py"));
    }

    @Override
    public void onPlayerLoggedOut(ServerPlayer player) {
        if (player instanceof EntityPlayerMPFake fake && bridgeServer != null) {
            JsonObject payload = new JsonObject();
            payload.addProperty("name", fake.getName().getString());
            payload.addProperty("uuid", fake.getStringUUID());
            bridgeServer.publishEvent("bot_removed", payload);
        }
    }

    @Override
    public Map<String, String> canHasTranslations(String lang) {
        if ("zh_tw".equals(lang) || "zh_cn".equals(lang)) {
            return Map.of(
                    "carpetai.category.ai_agent", "AI Agent",
                    "carpetai.rule.aiAgentEnabled.desc", "啟用或停用外部 AI Agent HTTP/SSE 橋接伺服器",
                    "carpetai.rule.aiAgentPort.desc", "外部 AI Agent 橋接伺服器的本機監聽埠號 (修改後立即重啟生效)",
                    "carpetai.rule.aiAgentChatPrefix.desc", "聊天欄呼叫 AI 假人的自然語言前綴",
                    "carpetai.rule.aiAgentDefaultBot.desc", "使用預設前綴時控制或生成的預設假人名稱",
                    "carpetai.rule.aiAgentRequireOp.desc", "是否只允許管理員 (OP) 透過聊天欄控制 AI 假人",
                    "carpetai.rule.aiAgentVerboseStatus.desc", "是否在遊戲聊天中顯示技能執行中的詳細進度"
            );
        }
        return Map.of(
                "carpetai.category.ai_agent", "AI Agent",
                "carpetai.rule.aiAgentEnabled.desc", "Enable or disable the external AI Agent HTTP/SSE bridge server",
                "carpetai.rule.aiAgentPort.desc", "Localhost port used by the AI Agent HTTP/SSE bridge server",
                "carpetai.rule.aiAgentChatPrefix.desc", "Chat prefix used to trigger natural language AI bot commands",
                "carpetai.rule.aiAgentDefaultBot.desc", "Default fake player name targeted when using the chat prefix",
                "carpetai.rule.aiAgentRequireOp.desc", "Require gamemaster/OP permissions to trigger AI bots from chat",
                "carpetai.rule.aiAgentVerboseStatus.desc", "Show detailed skill execution progress in game chat"
        );
    }

    @Override
    public String version() {
        return MOD_ID;
    }

    public static AiBridgeServer getBridge() {
        return bridgeServer;
    }

    private static synchronized void startBridge(MinecraftServer server) {
        stopBridge();
        AiBridgeServer bridge = new AiBridgeServer(server, CarpetAiSettings.aiAgentPort);
        try {
            bridge.start();
            bridgeServer = bridge;
        } catch (IOException e) {
            LOGGER.error("Failed to start Carpet AI Bridge on port {}", CarpetAiSettings.aiAgentPort, e);
        }
    }

    private static synchronized void stopBridge() {
        if (bridgeServer != null) {
            bridgeServer.stop();
            bridgeServer = null;
        }
    }

    private static void registerEntityEvents() {
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamageTaken, damageTaken, blocked) -> {
            if (entity instanceof EntityPlayerMPFake fake) {
                SkillManager.get().refreshFastPerception(fake);
            }
            if (entity instanceof EntityPlayerMPFake fake && bridgeServer != null) {
                JsonObject payload = FakePlayerController.toBotStateJson(fake);
                payload.addProperty("damage", damageTaken);
                payload.addProperty("blocked", blocked);
                payload.addProperty("damageType", source.getMsgId());
                if (source.getEntity() != null) {
                    payload.addProperty("attacker", source.getEntity().getName().getString());
                }
                bridgeServer.publishEvent("bot_damaged", payload);
            }
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (entity instanceof EntityPlayerMPFake fake && bridgeServer != null) {
                JsonObject payload = new JsonObject();
                payload.addProperty("name", fake.getName().getString());
                payload.addProperty("cause", damageSource.getMsgId());
                bridgeServer.publishEvent("bot_died", payload);
            }
        });
    }
}
