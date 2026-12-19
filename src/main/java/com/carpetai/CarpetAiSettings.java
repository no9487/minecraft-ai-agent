package com.carpetai;

import carpet.api.settings.Rule;
import carpet.api.settings.RuleCategory;

public class CarpetAiSettings {
    public static final String AI_CATEGORY = "ai_agent";

    @Rule(
            categories = {AI_CATEGORY, RuleCategory.FEATURE}
    )
    public static boolean aiAgentEnabled = true;

    @Rule(
            categories = {AI_CATEGORY, RuleCategory.COMMAND},
            options = {"8765", "8766", "9000"},
            strict = false
    )
    public static int aiAgentPort = 8765;

    @Rule(
            categories = {AI_CATEGORY, RuleCategory.FEATURE},
            options = {"@bot", "!bot", "#ai"},
            strict = false
    )
    public static String aiAgentChatPrefix = "@bot";

    @Rule(
            categories = {AI_CATEGORY, RuleCategory.FEATURE},
            options = {"Bot", "AlexBot", "SteveBot"},
            strict = false
    )
    public static String aiAgentDefaultBot = "Bot";

    @Rule(
            categories = {AI_CATEGORY, RuleCategory.FEATURE}
    )
    public static boolean aiAgentRequireOp = false;

    @Rule(categories = {AI_CATEGORY, RuleCategory.FEATURE})
    public static boolean aiAgentVerboseStatus = false;
}
