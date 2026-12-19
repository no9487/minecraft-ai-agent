package com.carpetai.chat;

import carpet.patches.EntityPlayerMPFake;
import com.carpetai.CarpetAiMod;
import com.carpetai.CarpetAiSettings;
import com.carpetai.bot.FakePlayerController;
import com.carpetai.bridge.AiBridgeServer;
import com.carpetai.skill.SkillManager;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;

/**
 * Listens to in-game player chat messages and forwards natural language instructions
 * addressed to the AI prefix (e.g. {@code @bot ...}) or to an active fake player ({@code @<botName> ...})
 * to the external AI bridge.
 */
public final class ChatTriggerHandler {
    private ChatTriggerHandler() {}

    public static void register() {
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (!CarpetAiSettings.aiAgentEnabled) {
                return;
            }
            if (sender instanceof EntityPlayerMPFake) {
                return;
            }
            String raw = message.decoratedContent().getString();
            handleIncomingChat(sender, raw);
        });
    }

    public static boolean handleIncomingChat(ServerPlayer sender, String rawMessage) {
        if (rawMessage == null || rawMessage.isBlank()) {
            return false;
        }
        MinecraftServer server = sender.level().getServer();
        String trimmed = rawMessage.trim();

        ParsedTrigger parsed = parseTrigger(server, trimmed);
        if (parsed == null) {
            return false;
        }

        if (CarpetAiSettings.aiAgentRequireOp && !Commands.LEVEL_GAMEMASTERS.check(sender.permissions())) {
            sender.sendSystemMessage(Component.literal("[CarpetAI] You do not have permission to control AI bots."));
            return false;
        }

        // Immediate local safety stop so the bot freezes right away even before external AI responds
        String lowerInstr = parsed.instruction().toLowerCase(Locale.ROOT);
        if (lowerInstr.equals("stop") || lowerInstr.equals("停") || lowerInstr.equals("停止") || lowerInstr.equals("停下")) {
            SkillManager.get().stop(parsed.botName());
            EntityPlayerMPFake bot = FakePlayerController.findFakePlayer(server, parsed.botName());
            if (bot != null) {
                FakePlayerController.actionPack(bot).stopAll();
            }
        }

        AiBridgeServer bridge = CarpetAiMod.getBridge();
        if (bridge == null) {
            sender.sendSystemMessage(Component.literal("[CarpetAI] Bridge server is not running."));
            return true;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("sender", sender.getName().getString());
        payload.addProperty("senderUuid", sender.getStringUUID());
        payload.addProperty("bot", parsed.botName());
        payload.addProperty("instruction", parsed.instruction());
        payload.addProperty("rawMessage", rawMessage);
        payload.addProperty("dimension", sender.level().dimension().identifier().toString());
        payload.addProperty("senderX", Math.round(sender.getX() * 100.0) / 100.0);
        payload.addProperty("senderY", Math.round(sender.getY() * 100.0) / 100.0);
        payload.addProperty("senderZ", Math.round(sender.getZ() * 100.0) / 100.0);

        bridge.publishEvent("chat_command", payload);
        return true;
    }

    private static ParsedTrigger parseTrigger(MinecraftServer server, String trimmed) {
        String prefix = CarpetAiSettings.aiAgentChatPrefix == null ? "@bot" : CarpetAiSettings.aiAgentChatPrefix.trim();
        if (!prefix.isEmpty() && trimmed.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
            String rest = trimmed.substring(prefix.length()).trim();
            if (rest.isEmpty()) {
                return null;
            }
            return new ParsedTrigger(CarpetAiSettings.aiAgentDefaultBot, rest);
        }

        // Also match @<activeBotName> <instruction>
        if (trimmed.startsWith("@")) {
            int spaceIdx = trimmed.indexOf(' ');
            if (spaceIdx > 1) {
                String targetName = trimmed.substring(1, spaceIdx).trim();
                String rest = trimmed.substring(spaceIdx + 1).trim();
                if (!rest.isEmpty() && FakePlayerController.findFakePlayer(server, targetName) != null) {
                    return new ParsedTrigger(targetName, rest);
                }
            }
        }
        return null;
    }

    private record ParsedTrigger(String botName, String instruction) {}
}
