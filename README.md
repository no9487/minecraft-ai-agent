# Carpet AI Agent

Fabric 26.1 mod connecting Carpet fake players to an external Python agent. The Java mod provides an HTTP/SSE bridge, bot controls, bounded world perception, navigation utilities, and an early YAML skill runner. The current skill runner is a small prototype; it does not yet implement the full gathering, crafting, storage, farming, combat, and survival skill catalogue.

## Requirements

- Minecraft Java Edition 26.1
- Java 25 or newer to run Minecraft and build the mod
- Fabric Loader 0.20.1 or newer
- Fabric API for Minecraft 26.1
- Carpet for Minecraft 26.1 (the mod depends on Carpet's fake-player APIs)
- Python 3.10+ for `agent/agent.py` (standard library only)

The mod JAR does not bundle Fabric Loader, Fabric API, or Carpet. It does bundle SnakeYAML for parsing skill files. Gson comes from Minecraft.

## Build

From PowerShell in the repository directory:

```powershell
java -version
.\gradlew.bat build
```

Use a Java 25 JDK. The distributable is written to `build/libs/carpet-ai-agent-<version>.jar`. Install that JAR alongside Fabric API and Carpet in the game/server `mods` directory. The sources JAR is not the mod to install.

## Run the external agent

Start a Minecraft world/server with the mod, then open a terminal in this repository and run:

```powershell
python agent/agent.py
```

The bridge defaults to `http://127.0.0.1:8765` and requires a shared `CARPET_AI_BRIDGE_TOKEN` of at least 32 characters. Set it in the Minecraft server process environment before starting the server, and add the same value to `agent/.env`. A browser or other local client must also send it in the `X-Carpet-AI-Token` header. The server rejects non-local `Origin` headers. Copy [`agent/.env.example`](agent/.env.example) to `agent/.env` if needed, then fill in the token and provider configuration. Keep `.env` private and never put API keys in the example file.

In PowerShell, generate a token with `python -c "import secrets; print(secrets.token_hex(32))"`, set it in the current shell before launching the server with `$env:CARPET_AI_BRIDGE_TOKEN = "<generated-value>"`, and put the same value in `agent/.env`. A Minecraft launcher started from another process will not inherit that shell variable; configure the variable for the launcher process or the user environment before starting it. The default `/carpetai aiAgentRequireOp` setting is `true`, so only operators can trigger `@bot` chat requests unless an administrator changes that rule.

Configure the provider API key and a model name that the provider currently supports. The project intentionally does not hard-code model defaults. Gemini requests use the `x-goog-api-key` header rather than a query parameter. Without an API key, the example agent uses simple keyword rules. Set `CARPET_AI_BRIDGE` to change the bridge URL.

## In-game commands

Commands require gamemaster/OP permission.

- `/aiagent status` — bridge and fake-player status
- `/aiagent ask <text>` — send a prompt through the configured chat prefix
- `/aiagent skill list` — list loaded YAML skills
- `/aiagent skill run <bot> <skill>` — run a skill on an online fake player; Tab suggests online bots and loaded skills
- `/aiagent skill run <bot> follow_player <player>` — pass a follow target; player names are Tab-completed
- `/aiagent skill run <bot> safe_move_to <x> <y> <z>` — pass a navigation destination
- `/aiagent skill run <bot> <skill> <key=value ...>` — pass YAML-defined parameters; Tab suggests available parameter keys and player names
- `/aiagent skill insert <bot> <skill> [key=value ...]` — suspend the current skill, run this skill, then return to it
- `/aiagent skill enqueue <bot> <priority> <skill> [key=value ...]` — add a prioritized item to the 15-entry queue
- `/aiagent skill board <bot>` — inspect the per-bot shared skill blackboard
- `/aiagent skill process <bot>` — report current action and its elapsed time, suspended skills, and queue
- `/aiagent skill skip <bot>` — abort the current atomic action and continue at the next step
- `/aiagent skill status <bot>` — show active skill call path and elapsed ticks
- `/aiagent skill debug <bot>` — print an immediate radius-16 perception snapshot and active skill status in chat; works locally without the Python agent or HTTP bridge
- `/aiagent skill stop <bot>` — abort the active skill
- `/aiagent skill reload` — reload skills from the active world
- `/player <name> spawn` — Carpet-style spawn command routed through this mod's fake-player controller

Player chat can address the configured default bot with `@bot <instruction>`. The default prefix and bot name are configurable with `/carpetai aiAgentChatPrefix` and `/carpetai aiAgentDefaultBot`. A direct `@<bot-name> <instruction>` trigger is recognized for an online fake player. Natural-language chat triggers require the external Python agent for planning, except the immediate stop keyword.

## YAML skills

Skills load from the active world's save directory:

```text
<world save>/carpetai/skills/*.yaml
```

The repository's [`skills/`](skills/README.md) directory contains examples; it is not scanned directly by the running mod. Copy desired YAML files to the active world's folder, then run `/aiagent skill reload`.

`fast_move_to`, `safe_move_to`, `look_at`, `move_to`, `hand`, `eat`, `use`, `attack`, `say`, `wait_ticks`, and `set_var` are behavior primitives. Sensor/predicate actions (`inspect_surroundings`, `find_hostile`, `find_drop`, `find_player`, `find_bed`, `find_safe_block`, `is_night`, `needs_food`, and `idle_timeout`) provide observations and conditions. `collect_drops`, `follow_player`, `kill_monster`, `garrison`, `home`, `find_safe_place`, and `swim` are YAML compositions using `loop`, `sequence`, `fallback`, and `call`; the Java runtime no longer has monolithic handlers for those behaviors. Water entry suspends the running skill and executes the loaded `swim` YAML skill, then resumes the suspended skill after leaving water. Crafting, containers, farming, fishing, building, and mining are still not implemented.

`kill_monster` ends after 60 seconds with no hostile mob detected. `garrison` polls its location and calls the hunt skill when hostiles appear, then resumes guarding. `home` returns to its configured coordinates and its YAML loop checks for night, finds a nearby bed, and uses it.

The `query_entity_data` action snapshots server-side entity save data into the shared blackboard as SNBT text. Use `/aiagent skill run Bot query_entity_data target=Zombie key=mob_data` to query the nearest matching entity within the configured radius, or use `target=self` for the bot; read it with `/aiagent skill board Bot`.

`skip` skips only the currently executing atomic action. `process` reports that action's elapsed wall-clock time plus the active/suspended task and queue. The scheduler automatically inserts `find_safe_place` for fire, health ≤ 6, air supply < 80, a harmful effect, or a movement action stuck for over 30 seconds; it retries at most every 10 minutes. Persistent `home`, `garrison`, and `follow_player` tasks are rebuilt every 10 minutes when not suspended. Inserted tasks preserve the original runtime node and resume it after the insert completes.

Navigation uses all eight neighboring cells for flat and one-block-down movement; one-block-up neighbors are jumped. Gap links use 3D Euclidean distances within ±0.3 of 2 or 3 blocks and require a clear three-block swept corridor. Two-block gaps use walk-jump except uphill, which uses run-jump; three-block gaps use run-jump on level ground/uphill and walk-jump downhill. When a run segment transitions to a walking segment, the bot pauses briefly. A diagonal one-block climb has A* cost 1.6. If the bot stays within a 3×3×3 block neighborhood for over 5 seconds, the navigator recalculates the path.

Example test after copying `skills/hello_bot.yaml`:

```text
/aiagent skill reload
/aiagent skill list
/aiagent skill run Bot hello_bot
```

`Bot` must already be an online Carpet fake player. See [`skills/README.md`](skills/README.md) for the examples and their coordinates.

## Bridge API

The HTTP bridge binds to loopback by default. Endpoints:

- `GET /health` — bridge health and SSE client count
- `GET /bots` — online fake-player state
- `GET /skills` — loaded skill names, descriptions, and parameter definitions
- `GET /events` — SSE stream
- `GET /events/recent` — recent event history
- `POST /action` — execute an authorized JSON bot action, including `run_skill`

All endpoints require `X-Carpet-AI-Token`. Actions must include the `eventId` from a recent `chat_command` or `bot_damaged` event and target that event's bot; each event authorizes at most 12 actions for five minutes. Action bodies are limited to 16 KiB, and bot speech is limited to 160 characters and one message per two seconds. The server runs bot actions and skill requests on the Minecraft server thread. The bridge binds only to loopback; do not expose it to untrusted networks. Change its port with `/carpetai aiAgentPort <port>`.

## Troubleshooting

- `java -version` must report Java 25 or newer for the build.
- If `/aiagent skill list` is empty, check that YAML files are in the active world's `carpetai/skills` folder and run `/aiagent skill reload`.
- If chat commands are received but no plan is produced, confirm `py agent/agent.py` is running and the bridge URL/port match.
- If the bridge fails to start, set `CARPET_AI_BRIDGE_TOKEN` in the Minecraft server process environment and make sure the same token is in `agent/.env`.
- Choose a model name that is currently available for the configured provider; the model catalog changes over time.
- Make sure Fabric API and Carpet versions match Minecraft 26.1.
