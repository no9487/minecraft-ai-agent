# Carpet AI Skills

YAML skills are loaded from the active world's save directory:

```text
<world save>/carpetai/skills/
```

Create the directory if it does not exist, or let the mod populate it automatically: bundled default `.yaml` skills are exported to `<world save>/carpetai/skills/` on server load and on `/aiagent skill reload` whenever a file does not already exist (existing user-modified files are never overwritten).

## Minimal example

Copy [`hello_bot.yaml`](hello_bot.yaml) to `<world save>/carpetai/skills/hello_bot.yaml`:

```yaml
name: hello_bot
description: Turn toward a fixed position and report completion
steps:
  - action: look_at
    args:
      x: 10
      y: 65
      z: -4
  - action: say
    args:
      message: "Hello from a YAML skill!"
```

Supported composition forms are `sequence`, `fallback`, `call`, and `repeat`. Skill parameters and variable substitution are experimental; the current in-game `run` command starts skills with their declared defaults and does not accept parameter overrides:

```yaml
name: parent_example
steps:
  - sequence:
      - action: wait_ticks
        args: {ticks: 20}
      - call: hello_bot
  - fallback:
      - action: move_to
        args: {x: 10, y: 65, z: -4, tolerance: 1}
      - action: say
        args: {message: "The navigation branch failed."}
```

The retained behavior primitives are:

- `wait` / `wait_ticks` with `ticks`
- `say` with `message`
- `move_to`, `safe_move_to`, or `fast_move_to` with `x`, `y`, `z`, optional `tolerance`
- `look_at` with `x`, `y`, `z`
- `hand`, `eat`, `use`, `attack`, `inventory`, `set_var`
- `mine_block` / `break_block` (realistic survival mining with tool auto-selection and crack animation), `place_block`, `plant_crop` / `replant`, `has_seed`
- `craft` (2×2 inventory crafting and 3×3 nearby `minecraft:crafting_table` recipe crafting)
- `find_water` / `find_fishing_spot` and `fish_once` / `fish` (casts fishing rod, detects bites via `FishingHookAccessor`, reels in)
- `find_block`, `reset_block_targets`, `skip_block_target`, `counter_reached`
- `resolve_waypoint` / `get_waypoint` and `set_waypoint` (reads/writes named locations in `config/carpetai/waypoints.json`)
- `stop` and `swim_stroke` for basic control
- `inspect_surroundings` / `perceive` for sensor snapshots
- `read_container` / `inspect_container` to read a nearby container's slots and item counts into the blackboard
- sensing/predicate actions used by YAML compositions: `find_hostile`, `find_drop`, `find_player`, `find_bed`, `find_safe_block`, `is_night`, `needs_food`, and `idle_timeout`; hunt helpers `reset_hunt_targets` and `skip_hunt_target` track unreachable mobs per run
- `query_entity_data` to snapshot an entity's server-side entity data into the blackboard as SNBT text
- `queue_report` for reporting scheduler state

Complex behavior is expressed in YAML using `loop`, `repeat`, `sequence`, `fallback`, and `call`. Composite skills include `collect_drops`, `follow_player`, `kill_monster`, `garrison`, `home`, `find_safe_place`, `fish`, `mine_vein`, `chop_wood`, `craft`, `farm`, and `go_to_waypoint`. They compose sensor actions with the retained movement/item/combat/gathering/crafting actions; these are no longer implemented as monolithic Java behavior handlers. `inventory` transfers items between the bot's 36 main/hotbar slots and a nearby container.

## Commands

- `/aiagent skill list` — list loaded skills
- `/aiagent skill run <bot> <skill>` — start a skill on an online Carpet fake player; this interrupts/replaces the current skill
- `/aiagent skill insert <bot> <skill> [key=value ...]` — suspend current work and resume it after inserted skill completes
- `/aiagent skill enqueue <bot> <priority> <skill> [key=value ...]` — schedule a task (queue limit 15)
- `/aiagent skill run <bot> follow_player <player>` — run with a player target (Tab-completed)
- `/aiagent skill run <bot> safe_move_to <x> <y> <z>` — run with destination coordinates
- `/aiagent skill run <bot> <skill> <key=value ...>` — pass YAML parameters; Tab suggests parameter keys and player values
- `/aiagent skill board <bot>` — inspect shared values for that bot
- `/aiagent skill status <bot>` — show its current call path and tick count
- `/aiagent skill process <bot>` — show current action runtime, active/suspended skills, and queue
- `/aiagent skill skip <bot>` — abort the current atomic action and advance to the next step
- `/aiagent skill debug <bot>` — print current bot, inventory, nearby entities/blocks, alerts, and active skill state directly in chat (no external agent required)
- `/aiagent skill stop <bot>` — abort its current skill
- `/aiagent skill reload` — export any missing bundled defaults and reload YAML files from the active world
- `/aiagent waypoint set <name> [<x> <y> <z>]` — save a named waypoint at your position or explicit coordinates
- `/aiagent waypoint list` — list saved waypoints
- `/aiagent waypoint remove <name>` — delete a saved waypoint

## Included examples

- `hello_bot.yaml` — basic chat, wait, and look example
- `go_to_point.yaml` — navigate to a sample coordinate and report arrival
- `wait_and_report.yaml` — report active task, target, and pending queue; when inserted, returns to the suspended skill
- `stop_and_report.yaml` — stop movement and report
- `inspect_surroundings.yaml` — report a compact live sensor/survival snapshot
- `read_container.yaml` — read a nearby chest, barrel, shulker box, furnace, hopper, or other container into the blackboard
- `inventory.yaml` — deposit items into a nearby container or withdraw them into the bot inventory
- `save.yaml` — store the requested item count in a selected container slot
- `take.yaml` — withdraw the requested item count into a selected player inventory slot
- `collect_drops.yaml` — collect nearby item entities through navigation and normal pickup
- `follow_player.yaml` — continuously follow the configured player (edit the default player name first)
- `safe_move_to.yaml` — navigate to configured coordinates (the command uses YAML defaults)
- `fast_move_to.yaml` — sprint/jump along the path to coordinates
- `eat.yaml` — select a recognized food and use it
- `hand.yaml` — select/swap the specified item into the hotbar
- `use.yaml` — use the held item on the block at coordinates
- `attack.yaml` — attack the nearest entity matching a name or entity ID
- `kill_monster.yaml` — find hostile mobs, skip individual targets when navigation fails, attack reachable targets, and eat when health/hunger crosses its configured threshold
- `garrison.yaml` — remain at a named waypoint or coordinates, detect nearby hostile mobs, run the hunt behavior, then return to guarding
- `home.yaml` — idle at a named waypoint or coordinates and find/use a nearby bed at night
- `go_to_waypoint.yaml` — navigate safely to a saved named waypoint (`waypoint=home`, etc.)
- `fish.yaml` — locate nearby open water and dry shore, walk to shore, and catch `count` fish
- `mine_block.yaml` — walk within reach of `(x, y, z)`, equip the best tool, and mine the block
- `mine_vein.yaml` — search and mine matching blocks (`ore`, `log`, `#minecraft:logs`, `coal_ore,deepslate_coal_ore`, etc.) up to `count`, skipping unreachable targets and collecting drops
- `chop_wood.yaml` — chop up to `count` nearby tree logs (works bare-handed or with an axe) and collect drops
- `place_block.yaml` — walk within reach of `(x, y, z)` and place an item block from inventory
- `craft.yaml` — walk to a nearby crafting table if present and craft `count` of `item` (2×2 or 3×3 recipes)
- `farm.yaml` — harvest mature crops, replant seeds immediately, collect drops, and fill empty farmland

Per-bot blackboard values are shared across skills during the server session. `inspect_surroundings` writes the latest full perception object to `last_inspect` and a short text version to `last_inspect_summary`. `set_var` lets a skill publish another key/value. Inspect the board using `/aiagent skill board <bot>`.

`read_container` does not take or move items. It requires the target chunk to be loaded and the container to be within interaction range. It writes slot contents, aggregate item counts, and container coordinates/type to `container_data` by default; pass `key=<name>` to use another blackboard key. Furnace and smoker snapshots include lit/fuel/cook progress, and brewing stands include fuel and brewing ticks. Ender chests read the bot's personal ender chest inventory. Reading a container with an unopened loot table can generate its contents, as it does when a player opens it. For example: `/aiagent skill run Bot read_container x=120 y=64 z=-30`, then `/aiagent skill board Bot`.

`inventory` uses the server-created container menu and slot rules; it does not issue item-giving commands. `direction=deposit` moves from the bot inventory into the container; `direction=withdraw` moves from the container into the bot inventory. `item` accepts a namespaced item ID or `all`; `count` is the total transfer limit, with `-1` meaning all matching items. `slot` selects the destination slot: for deposits it is a zero-based container slot, and for withdrawals it is the bot inventory slot (`0–8` hotbar, `9–35` main inventory); `-1` chooses any compatible slot. A partial transfer succeeds when the destination runs out of space. Results are recorded under `inventory_transfer` by default. Examples: `/aiagent skill run Bot inventory x=120 y=64 z=-30 direction=deposit item=minecraft:iron_ingot count=32 slot=3` and `/aiagent skill run Bot inventory x=120 y=64 z=-30 direction=withdraw item=minecraft:iron_ingot count=16 slot=0`.

The `save` and `take` skills wrap `inventory` with a fixed direction and require `x`, `y`, `z`, and an exact item ID. Both accept `count` (default `1`) and `slot` (default `-1`, automatic compatible slot). Example: `/aiagent skill run Bot save x=120 y=64 z=-30 item=minecraft:iron_ingot count=32 slot=3`; to retrieve 16 iron ingots into hotbar slot 0, run `/aiagent skill run Bot take x=120 y=64 z=-30 item=minecraft:iron_ingot count=16 slot=0`.

If a bot enters water while a skill is running, the scheduler suspends that skill, runs the built-in swimming behavior, and resumes the suspended skill after leaving the water. Starting another skill interrupts and replaces the active one. Perception is also refreshed silently every 600 server ticks (about 30 seconds).

`find_safe_place` is automatically inserted for critical damage, fire, low air, harmful status effects, or a movement action stuck over 30 seconds. Long-running `home`, `garrison`, and `follow_player` tasks are refreshed every 10 minutes when not suspended. Inserted skills resume the original runtime step after completion.

Copy the desired `.yaml` files into the active world's `carpetai/skills/` directory. Edit the sample coordinates to match your world before running navigation/look examples.

## Test

With a Carpet fake player named `Bot` online and `hello_bot.yaml` saved in the active world's skills folder, run:

```text
/aiagent skill run Bot hello_bot
```

`Bot` should turn toward the configured coordinates and broadcast the sample message. Skill commands require gamemaster/OP permission.
