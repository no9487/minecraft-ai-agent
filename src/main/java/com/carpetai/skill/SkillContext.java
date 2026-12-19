package com.carpetai.skill;

import carpet.patches.EntityPlayerMPFake;
import com.carpetai.CarpetAiSettings;
import com.carpetai.bot.FakePlayerController;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Execution context (blackboard, call stack, parameter resolution, and tiered chat output)
 * shared across nested skill invocations for a single bot task.
 */
public final class SkillContext {
    public static final int MAX_CALL_DEPTH = 16;
    private static final Pattern VAR_PATTERN = Pattern.compile("\\$\\{([^}]+)}");

    private final MinecraftServer server;
    private final String botName;
    private final Map<String, Object> vars;
    private final Deque<String> callStack = new ArrayDeque<>();
    private final Deque<Map<String, Object>> paramFrames = new ArrayDeque<>();
    private final long startedAtMs = System.currentTimeMillis();

    private int totalTicks = 0;
    private String lastError = "";
    private String lastReport = "";
    private String currentAction = "idle";
    private long actionStartedAtMs = System.currentTimeMillis();
    private boolean skipRequested;

    public SkillContext(MinecraftServer server, String botName) {
        this(server, botName, new HashMap<>());
    }

    public SkillContext(MinecraftServer server, String botName, Map<String, Object> sharedVars) {
        this.server = server;
        this.botName = botName;
        this.vars = sharedVars;
    }

    public MinecraftServer server() {
        return server;
    }

    public String botName() {
        return botName;
    }

    public EntityPlayerMPFake bot() {
        return FakePlayerController.findFakePlayer(server, botName);
    }

    public Map<String, Object> vars() {
        return vars;
    }

    public List<String> callStackSnapshot() {
        return new ArrayList<>(callStack);
    }

    public String callStackString() {
        if (callStack.isEmpty()) {
            return "<idle>";
        }
        List<String> list = new ArrayList<>(callStack);
        java.util.Collections.reverse(list);
        return String.join(" > ", list);
    }

    public int depth() {
        return callStack.size();
    }

    public boolean pushCall(String skillName, Map<String, Object> resolvedParams) {
        if (callStack.size() >= MAX_CALL_DEPTH) {
            setError("Exceeded max nested skill depth (" + MAX_CALL_DEPTH + ")");
            return false;
        }
        if (callStack.contains(skillName)) {
            setError("Cyclic skill call detected: " + skillName);
            return false;
        }
        callStack.push(skillName);
        paramFrames.push(resolvedParams == null ? Map.of() : resolvedParams);
        return true;
    }

    public void popCall() {
        if (!callStack.isEmpty()) {
            callStack.pop();
        }
        if (!paramFrames.isEmpty()) {
            paramFrames.pop();
        }
    }

    public Map<String, Object> currentParams() {
        return paramFrames.isEmpty() ? Map.of() : paramFrames.peek();
    }

    public void incrementTick() {
        totalTicks++;
    }

    public int totalTicks() {
        return totalTicks;
    }

    public long elapsedMs() {
        return System.currentTimeMillis() - startedAtMs;
    }

    public String lastError() {
        return lastError;
    }

    public void setError(String error) {
        this.lastError = error == null ? "" : error;
    }

    public String lastReport() {
        return lastReport;
    }

    public void beginAction(String action){if(!currentAction.equals(action)){currentAction=action;actionStartedAtMs=System.currentTimeMillis();}}
    public String currentAction(){return currentAction;}
    public long actionElapsedMs(){return System.currentTimeMillis()-actionStartedAtMs;}
    public void requestSkip(){skipRequested=true;}
    public boolean consumeSkip(){if(!skipRequested)return false;skipRequested=false;return true;}

    public void chatGoal(String message) {
        lastReport = message;
        if (CarpetAiSettings.aiAgentVerboseStatus) {
            broadcast("目標", ChatFormatting.YELLOW, message);
        }
    }

    public void chatStatus(String message) {
        lastReport = message;
        if (CarpetAiSettings.aiAgentVerboseStatus) {
            broadcast("進度", ChatFormatting.GRAY, message);
        }
    }

    public void chatDone(String message) {
        lastReport = message;
        broadcast("完成", ChatFormatting.GREEN, message);
    }

    public void chatFail(String message) {
        lastReport = message;
        broadcast("失敗", ChatFormatting.RED, message);
    }

    public void chatReply(String message) {
        lastReport = message;
        broadcast("聊天", ChatFormatting.AQUA, message);
    }

    private void broadcast(String tag, ChatFormatting color, String message) {
        Component comp = Component.literal("[" + botName + " -> " + tag + "] ")
                .withStyle(color)
                .append(Component.literal(message).withStyle(ChatFormatting.WHITE));
        server.getPlayerList().broadcastSystemMessage(comp, false);
    }

    /**
     * Resolves {@code ${params.x}}, {@code ${vars.y}}, {@code ${error}}, and simple {@code * N}
     * arithmetic expressions inside parameter values.
     */
    public Object resolveValue(Object raw) {
        if (raw instanceof String s) {
            return resolveStringValue(s);
        }
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new HashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), resolveValue(e.getValue()));
            }
            return out;
        }
        if (raw instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolveValue(item));
            }
            return out;
        }
        return raw;
    }

    public String resolveString(String input) {
        if (input == null) {
            return "";
        }
        Object resolved = resolveStringValue(input);
        return resolved == null ? "" : String.valueOf(resolved);
    }

    private Object resolveStringValue(String s) {
        Matcher full = VAR_PATTERN.matcher(s.trim());
        if (full.matches()) {
            return evalExpr(full.group(1).trim());
        }
        Matcher m = VAR_PATTERN.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object val = evalExpr(m.group(1).trim());
            m.appendReplacement(sb, Matcher.quoteReplacement(val == null ? "" : String.valueOf(val)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private Object evalExpr(String expr) {
        // Support simple multiplication: "params.count * 3"
        int mulIdx = expr.indexOf('*');
        if (mulIdx > 0) {
            Object left = evalExpr(expr.substring(0, mulIdx).trim());
            Object right = evalExpr(expr.substring(mulIdx + 1).trim());
            if (left instanceof Number ln && right instanceof Number rn) {
                if (ln instanceof Double || rn instanceof Double || ln instanceof Float || rn instanceof Float) {
                    return ln.doubleValue() * rn.doubleValue();
                }
                return ln.intValue() * rn.intValue();
            }
        }
        try {
            return Integer.parseInt(expr);
        } catch (NumberFormatException ignored) {
        }
        if (expr.equals("error")) {
            return lastError;
        }
        if (expr.startsWith("params.")) {
            return currentParams().get(expr.substring("params.".length()));
        }
        if (expr.startsWith("vars.")) {
            return vars.get(expr.substring("vars.".length()));
        }
        if (currentParams().containsKey(expr)) {
            return currentParams().get(expr);
        }
        return vars.get(expr);
    }
}
