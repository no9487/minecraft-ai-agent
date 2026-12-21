package com.carpetai.skill;

import com.carpetai.bot.FakePlayerController;
import com.carpetai.perception.WorldPerception;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.server.MinecraftServer;

/**
 * Per-bot non-blocking task scheduler and shared skill blackboards.
 *
 * <p>This manager is intentionally server-thread confined; its maps are not synchronized. Tick
 * callbacks and Brigadier commands already run on the server thread. HTTP bridge actions and skill
 * catalog reads must be marshalled through {@code server.submit(...)}.
 */
public final class SkillManager {
  private static final SkillManager INSTANCE = new SkillManager();

  public static SkillManager get() {
    return INSTANCE;
  }

  private final SkillRegistry registry = new SkillRegistry();
  private final Map<String, Task> tasks = new HashMap<>();
  private final Map<String, Deque<Task>> suspended = new HashMap<>();
  private final Map<String, java.util.PriorityQueue<QueuedSkill>> queues = new HashMap<>();
  private long enqueueSequence;
  private final Map<String, Map<String, Object>> blackboards = new HashMap<>();
  private long serverTicks;
  private static final int PERSISTENT_REFRESH_TICKS = 12_000;
  private static final int FAST_PERCEPTION_INTERVAL_TICKS = 20;
  private final Map<String, Long> lastFastPerception = new HashMap<>();
  private final Map<String, Long> lastSafetyInsert = new HashMap<>();

  private SkillManager() {}

  public void load(Path dir) throws IOException {
    registry.load(dir);
  }

  public Collection<SkillDefinition> skills() {
    return registry.all();
  }

  public SkillDefinition definition(String skill) {
    return registry.get(skill);
  }

  public Map<String, Object> blackboard(String bot) {
    return blackboards.computeIfAbsent(bot, k -> new HashMap<>());
  }

  /** Starting a new explicit task interrupts and replaces the bot's current task. */
  public boolean start(
      MinecraftServer server, String bot, String skill, Map<String, Object> params) {
    SkillDefinition d = registry.get(skill);
    if (d == null) return false;
    cancel(bot);
    Map<String, Object> bound = d.bindParams(params);
    Task task = createTask(server, bot, skill, bound, d.steps());
    if (task == null) return false;
    tasks.put(bot, task);
    task.ctx.chatGoal(skill);
    return true;
  }

  public boolean insert(
      MinecraftServer server, String bot, String skill, Map<String, Object> params, int priority) {
    SkillDefinition d = registry.get(skill);
    if (d == null) return false;
    Task current = tasks.remove(bot);
    if (current != null) {
      suspended.computeIfAbsent(bot, k -> new ArrayDeque<>()).push(current);
      blackboard(bot).put("return_point", current.skill);
      blackboard(bot).put("insert_priority", priority);
    }
    Task inserted = createTask(server, bot, skill, d.bindParams(params), d.steps());
    if (inserted == null) return false;
    tasks.put(bot, inserted);
    inserted.ctx.chatGoal("插入技能 " + skill);
    return true;
  }

  public boolean enqueue(
      MinecraftServer server, String bot, String skill, Map<String, Object> params, int priority) {
    SkillDefinition d = registry.get(skill);
    if (d == null) return false;
    var q =
        queues.computeIfAbsent(
            bot,
            k ->
                new java.util.PriorityQueue<>(
                    java.util.Comparator.comparingInt(QueuedSkill::priority)
                        .reversed()
                        .thenComparingLong(QueuedSkill::order)));
    if (q.size() >= 15) return false;
    q.add(new QueuedSkill(skill, d.bindParams(params), priority, enqueueSequence++));
    if (!tasks.containsKey(bot)) startNextQueued(server, bot);
    return true;
  }

  private void startNextQueued(MinecraftServer server, String bot) {
    var q = queues.get(bot);
    if (q == null || q.isEmpty()) return;
    QueuedSkill item = q.poll();
    Task next = createTask(server, bot, item.skill, item.params, registry.get(item.skill).steps());
    if (next != null) {
      tasks.put(bot, next);
      next.ctx.chatGoal("佇列執行 " + item.skill);
    }
  }

  public String queueStatus(String bot) {
    var q = queues.get(bot);
    if (q == null || q.isEmpty()) return "[]";
    return q.stream()
        .sorted(
            java.util.Comparator.comparingInt(QueuedSkill::priority)
                .reversed()
                .thenComparingLong(QueuedSkill::order))
        .map(x -> x.skill + "(priority=" + x.priority + ")")
        .toList()
        .toString();
  }

  private Task createTask(
      MinecraftServer server,
      String bot,
      String skill,
      Map<String, Object> params,
      List<SkillStep> steps) {
    SkillContext ctx = new SkillContext(server, bot, blackboard(bot));
    if (params.containsKey("x") && params.containsKey("y") && params.containsKey("z"))
      blackboard(bot)
          .put("task_target", params.get("x") + "," + params.get("y") + "," + params.get("z"));
    else if (params.containsKey("player")) blackboard(bot).put("task_target", params.get("player"));
    if (!ctx.pushCall(skill, params)) return null;
    return new Task(
        skill,
        ctx,
        new SkillStep.SequenceStep(steps).instantiate(ctx, registry),
        Map.copyOf(params),
        serverTicks);
  }

  public boolean stop(String bot) {
    boolean had = tasks.containsKey(bot) || suspended.containsKey(bot) || queues.containsKey(bot);
    cancel(bot);
    queues.remove(bot);
    return had;
  }

  private void cancel(String bot) {
    Task t = tasks.remove(bot);
    if (t != null) t.node.abort(t.ctx);
    Deque<Task> stack = suspended.remove(bot);
    if (stack != null) for (Task s : stack) s.node.abort(s.ctx);
  }

  public String status(String bot) {
    Task t = tasks.get(bot);
    return t == null
        ? "idle"
        : t.skill + ": " + t.ctx.callStackString() + " (" + t.ctx.totalTicks() + " ticks)";
  }

  public boolean skip(String bot) {
    Task t = tasks.get(bot);
    if (t == null) return false;
    t.ctx.requestSkip();
    return true;
  }

  public String process(String bot) {
    Task t = tasks.get(bot);
    List<String> waiting =
        Optional.ofNullable(suspended.get(bot))
            .map(stack -> stack.stream().map(Task::skill).toList())
            .orElse(List.of());
    return t == null
        ? "idle | suspended=" + waiting + " | queue=" + queueStatus(bot)
        : "skill="
            + t.skill
            + " | action="
            + t.ctx.currentAction()
            + " | action_ms="
            + t.ctx.actionElapsedMs()
            + " | skill_ticks="
            + t.ctx.totalTicks()
            + " | suspended="
            + waiting
            + " | queue="
            + queueStatus(bot);
  }

  public void tick(MinecraftServer server) {
    serverTicks++;
    if (serverTicks % FAST_PERCEPTION_INTERVAL_TICKS == 0) {
      for (var bot : FakePlayerController.getFakePlayers(server)) refreshFastPerception(bot);
    }
    if (serverTicks % 600 == 0)
      for (var bot : FakePlayerController.getFakePlayers(server)) {
        Map<String, Object> board = blackboard(bot.getName().getString());
        var snapshot = WorldPerception.perceive(bot, WorldPerception.MAX_RADIUS);
        board.put("last_inspect", snapshot);
        board.put(
            "last_inspect_summary",
            snapshot.getAsJsonObject("self").toString()
                + " | alerts="
                + snapshot.getAsJsonObject("alerts"));
        board.put("last_inspect_tick", serverTicks);
      }
    for (var bot : FakePlayerController.getFakePlayers(server)) {
      String name = bot.getName().getString();
      Task active = tasks.get(name);
      boolean negativeEffect =
          bot.getActiveEffects().stream()
              .anyMatch(effect -> !effect.getEffect().value().isBeneficial());
      boolean danger =
          bot.isOnFire() || bot.getHealth() <= 6 || bot.getAirSupply() < 80 || negativeEffect;
      boolean stuck =
          active != null
              && "move_to".equals(active.ctx.currentAction())
              && active.ctx.actionElapsedMs() > 30_000;
      if (active != null && active.skill.equals("find_safe_place")) {
      } else if ((danger || stuck)
          && serverTicks - lastSafetyInsert.getOrDefault(name, -(long) PERSISTENT_REFRESH_TICKS)
              >= PERSISTENT_REFRESH_TICKS) {
        SkillDefinition safety = registry.get("find_safe_place");
        if (safety != null) {
          if (active != null) suspended.computeIfAbsent(name, k -> new ArrayDeque<>()).push(active);
          Task rescue =
              createTask(
                  server, name, "find_safe_place", safety.bindParams(Map.of()), safety.steps());
          if (rescue != null) {
            tasks.put(name, rescue);
            active = rescue;
            lastSafetyInsert.put(name, serverTicks);
            rescue.ctx.chatGoal("安全避險");
          }
        }
      }
      if (active != null && active.skill.equals("swim") && !bot.isInWater()) {
        tasks.remove(name);
        active.ctx.popCall();
        Deque<Task> stack = suspended.get(name);
        if (stack != null && !stack.isEmpty()) tasks.put(name, stack.pop());
        if (stack != null && stack.isEmpty()) suspended.remove(name);
        continue;
      }
      if (bot.isInWater() && (active == null || !active.skill.equals("swim"))) {
        if (active != null) suspended.computeIfAbsent(name, k -> new ArrayDeque<>()).push(active);
        SkillDefinition swimDefinition = registry.get("swim");
        Task swim =
            swimDefinition == null
                ? null
                : createTask(
                    server,
                    name,
                    "swim",
                    swimDefinition.bindParams(Map.of()),
                    swimDefinition.steps());
        if (swim != null) tasks.put(name, swim);
        active = swim;
      }
      if (active == null) continue;
      if (Optional.ofNullable(suspended.get(name)).map(Deque::isEmpty).orElse(true)
          && isPersistent(active.skill)
          && serverTicks - active.startedTick >= PERSISTENT_REFRESH_TICKS) {
        Task refreshed =
            createTask(
                server, name, active.skill, active.params, registry.get(active.skill).steps());
        if (refreshed != null) {
          tasks.put(name, refreshed);
          active = refreshed;
        }
      }
      active.ctx.incrementTick();
      SkillStatus result = active.node.tick(active.ctx);
      if (result != SkillStatus.RUNNING) {
        tasks.remove(name);
        active.ctx.popCall();
        if (active.skill.equals("swim")) {
          Deque<Task> stack = suspended.get(name);
          if (stack != null && !stack.isEmpty()) tasks.put(name, stack.pop());
          if (stack != null && stack.isEmpty()) suspended.remove(name);
        } else {
          Deque<Task> stack = suspended.get(name);
          if (stack != null && !stack.isEmpty()) tasks.put(name, stack.pop());
          else startNextQueued(server, name);
          if (stack != null && stack.isEmpty()) suspended.remove(name);
          if (result == SkillStatus.SUCCESS)
            active.ctx.chatDone(
                active.ctx.lastReport().isBlank() ? "技能完成" : active.ctx.lastReport());
          else
            active.ctx.chatFail(active.ctx.lastError().isBlank() ? "技能失敗" : active.ctx.lastError());
        }
      }
    }
  }

  /** Refresh the always-on lightweight perception snapshot immediately, such as after damage. */
  public void refreshFastPerception(carpet.patches.EntityPlayerMPFake bot) {
    blackboard(bot.getName().getString()).put("fast_perception", WorldPerception.perceiveFast(bot));
    lastFastPerception.put(bot.getName().getString(), serverTicks);
  }

  private static boolean isPersistent(String skill) {
    return skill.equals("home") || skill.equals("garrison") || skill.equals("follow_player");
  }

  private record Task(
      String skill,
      SkillContext ctx,
      SkillStep.RuntimeNode node,
      Map<String, Object> params,
      long startedTick) {}

  private record QueuedSkill(String skill, Map<String, Object> params, int priority, long order) {}
}
