#!/usr/bin/env python3
"""
Carpet AI Agent - External YAML Skill Orchestrator (Zero external Python dependencies)

Connects to the Minecraft Carpet AI Bridge (default http://127.0.0.1:8765):
  - Subscribes to GET /events (SSE) for in-game chat commands, bot events, and skill lifecycle events
  - Dynamically discovers loaded YAML skills and named waypoints from GET /skills
  - Reads online FakePlayer states, inventory summaries, and active skill queues from GET /bots
  - Reads bounded nearby blocks/entities from GET /perception?bot=<name>
  - Dispatches high-level YAML skills to POST /skill (run, insert, enqueue, stop, skip, reload)
  - Dispatches instant lifecycle/waypoint actions to POST /action

Supported Modes (via environment variables or agent/.env):
  1. Gemini: set GEMINI_API_KEY (optional GEMINI_MODEL)
  2. Grok (xAI): set XAI_API_KEY (optional XAI_MODEL)
  3. Claude (Anthropic): set ANTHROPIC_API_KEY (optional ANTHROPIC_MODEL)
  4. OpenAI-compatible (OpenAI, OpenRouter, DeepSeek, Ollama, etc.):
       set OPENAI_API_KEY (optional OPENAI_BASE_URL, OPENAI_MODEL)
  5. Built-in offline rule-based YAML skill router (when no API key is set or --offline is passed)
"""

from __future__ import annotations

import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any


def load_dotenv_file() -> None:
    """Load key=value pairs from agent/.env into os.environ if not already set."""
    env_path = Path(__file__).resolve().parent / ".env"
    if not env_path.is_file():
        return
    for raw in env_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip('"').strip("'")
        if key and key not in os.environ:
            os.environ[key] = val


load_dotenv_file()

LLM_TIMEOUT = int(os.environ.get("CARPET_AI_LLM_TIMEOUT", "15"))
GEMINI_THINKING_BUDGET = int(os.environ.get("GEMINI_THINKING_BUDGET", "0"))
BRIDGE_URL = os.environ.get("CARPET_AI_BRIDGE", "http://127.0.0.1:8765").rstrip("/")
FORCE_OFFLINE = "--offline" in sys.argv

GEMINI_API_KEY = os.environ.get("GEMINI_API_KEY", "").strip()
GEMINI_MODEL = os.environ.get("GEMINI_MODEL", "gemini-3-flash-preview").strip()

XAI_API_KEY = (os.environ.get("XAI_API_KEY") or os.environ.get("GROK_API_KEY") or "").strip()
XAI_MODEL = os.environ.get("XAI_MODEL", "grok-3-mini").strip()

ANTHROPIC_API_KEY = os.environ.get("ANTHROPIC_API_KEY", "").strip()
ANTHROPIC_MODEL = os.environ.get("ANTHROPIC_MODEL", "claude-sonnet-4-20250514").strip()

OPENAI_API_KEY = os.environ.get("OPENAI_API_KEY", "").strip()
OPENAI_BASE_URL = os.environ.get("OPENAI_BASE_URL", "https://api.openai.com/v1").rstrip("/")
OPENAI_MODEL = os.environ.get("OPENAI_MODEL", "gpt-4o-mini").strip()

DAMAGE_COOLDOWN_SECONDS = 15.0
_last_damage_handled: dict[str, float] = {}

COMMON_CRAFT_ALIASES: dict[str, str] = {
    "工作台": "minecraft:crafting_table",
    "合成台": "minecraft:crafting_table",
    "橡木木板": "minecraft:oak_planks",
    "樺木木板": "minecraft:birch_planks",
    "杉木木板": "minecraft:spruce_planks",
    "木板": "minecraft:oak_planks",
    "木棒": "minecraft:stick",
    "木棍": "minecraft:stick",
    "火把": "minecraft:torch",
    "箱子": "minecraft:chest",
    "儲物箱": "minecraft:chest",
    "木桶": "minecraft:barrel",
    "熔爐": "minecraft:furnace",
    "釣竿": "minecraft:fishing_rod",
    "釣魚竿": "minecraft:fishing_rod",
    "木鎬": "minecraft:wooden_pickaxe",
    "石鎬": "minecraft:stone_pickaxe",
    "鐵鎬": "minecraft:iron_pickaxe",
    "鑽石鎬": "minecraft:diamond_pickaxe",
    "木斧": "minecraft:wooden_axe",
    "石斧": "minecraft:stone_axe",
    "鐵斧": "minecraft:iron_axe",
    "鑽石斧": "minecraft:diamond_axe",
    "木劍": "minecraft:wooden_sword",
    "石劍": "minecraft:stone_sword",
    "鐵劍": "minecraft:iron_sword",
    "鑽石劍": "minecraft:diamond_sword",
    "木鏟": "minecraft:wooden_shovel",
    "石鏟": "minecraft:stone_shovel",
    "鐵鏟": "minecraft:iron_shovel",
    "木鋤": "minecraft:wooden_hoe",
    "石鋤": "minecraft:stone_hoe",
    "鐵鋤": "minecraft:iron_hoe",
    "麵包": "minecraft:bread",
    "水桶": "minecraft:bucket",
    "鐵桶": "minecraft:bucket",
    "床": "minecraft:white_bed",
}

COMMON_ORE_ALIASES: dict[str, str] = {
    "煤": "minecraft:coal_ore,minecraft:deepslate_coal_ore",
    "鐵": "minecraft:iron_ore,minecraft:deepslate_iron_ore",
    "銅": "minecraft:copper_ore,minecraft:deepslate_copper_ore",
    "金": "minecraft:gold_ore,minecraft:deepslate_gold_ore,minecraft:nether_gold_ore",
    "鑽石": "minecraft:diamond_ore,minecraft:deepslate_diamond_ore",
    "紅石": "minecraft:redstone_ore,minecraft:deepslate_redstone_ore",
    "青金石": "minecraft:lapis_ore,minecraft:deepslate_lapis_ore",
    "綠寶石": "minecraft:emerald_ore,minecraft:deepslate_emerald_ore",
    "石英": "minecraft:nether_quartz_ore",
    "遠古遺骸": "minecraft:ancient_debris",
}

BASE_SYSTEM_PROMPT = """You are an AI orchestrator controlling Minecraft Carpet FakePlayers (bots) primarily by invoking deterministic server-side YAML skills.
You receive JSON context containing:
  - "event": the triggering Minecraft event (player chat command, bot damage/death)
  - "onlineBots": active fake players with coordinates, health/food, inventory item totals, and active/queued YAML skill state
  - "nearby": bounded perception around the target bot (keyBlocks such as chests/crafting_table/furnaces/ores/crops, nearby entities, signs, alerts)

Respond ONLY with a valid JSON object (no markdown fences):
{
  "reply": "concise Traditional Chinese in-game reply to the player (or empty string)",
  "actions": [
    // Ordered list of actions. ALWAYS prefer high-level "skill" actions over low-level movement/attack!
  ]
}

### 1. High-Level YAML Skill Actions (PREFERRED — sent to POST /skill)
{
  "command": "skill",
  "mode": "run",          // "run" (replace current skill) | "insert" (pause current skill, run this, then resume) | "enqueue" (add to queue) | "stop" | "skip"
  "bot": "Bot",
  "skill": "<skill_name>",
  "priority": 50,         // optional (0-100) for "insert" or "enqueue"; higher runs first
  "args": {               // skill parameters matching the skill's declared params
    "key": "value"
  }
}
- For multi-step plans (e.g. "first chop 4 wood, then craft planks, then come back"):
  use `"mode": "run"` on the FIRST skill, and `"mode": "enqueue"` with descending priorities (e.g. 90, 80, 70) on subsequent skills so they execute sequentially!
- For temporary urgent tasks while another skill is active (e.g. "eat something first then keep working"):
  use `"mode": "insert"`.
- Always pass full namespaced IDs for items/blocks (e.g. `"minecraft:oak_planks"`, `"minecraft:iron_ingot"`), or supported category filters for `mine_vein` (`"log"`, `"ore"`, `"minecraft:coal_ore,minecraft:deepslate_coal_ore"`).
- When interacting with containers (`read_container`, `inventory`, `save`, `take`) or placing/mining specific blocks, use exact `x`, `y`, `z` coordinates from `"nearby.keyBlocks"` or the user's message.

### 2. Named Waypoint Actions (sent to POST /action)
- Save waypoint: `{"command": "waypoint", "mode": "set", "name": "home", "nearPlayer": "<sender>"}` (or explicit `"x"`, `"y"`, `"z"`)
- Remove waypoint: `{"command": "waypoint", "mode": "remove", "name": "home"}`

### 3. Instant Lifecycle / Low-Level Bot Actions (sent to POST /action)
Use ONLY for spawning/despawning or instant one-shot controls without a YAML skill:
- `{"command": "spawn", "bot": "Bot", "nearPlayer": "<sender>", "allowOffline": true}`
- `{"command": "kill", "bot": "Bot"}`
- `{"command": "stop", "bot": "Bot"}` (stops both movement and active YAML skills)
- `{"command": "look", "bot": "Bot", "targetPlayer": "<sender>"}` (or `"direction": "north|south|east|west|up|down"`)
- `{"command": "hotbar", "bot": "Bot", "slot": 1}`
- `{"command": "drop", "bot": "Bot", "slot": -1, "all": true}`
- `{"command": "mount", "bot": "Bot"}` / `{"command": "dismount", "bot": "Bot"}`

IMPORTANT: If the target bot is NOT currently in `onlineBots` and the user asks it to perform a task, include a `spawn` action FIRST, followed immediately by the `skill` action(s) in the same `actions` array.
"""


def format_skill_catalogue(skills: list[dict[str, Any]], waypoints: list[dict[str, Any]]) -> str:
    lines = ["\n### Loaded YAML Skills Catalogue"]
    if not skills:
        lines.append("(No YAML skills reported by bridge; reload with mode='reload' if needed.)")
    else:
        for s in skills:
            name = s.get("name", "")
            desc = s.get("description", "")
            params = s.get("params") or {}
            param_parts: list[str] = []
            for p_name, spec in params.items():
                if isinstance(spec, dict):
                    p_type = spec.get("type", "string")
                    req = spec.get("required", False)
                    default = spec.get("default")
                    if req and default is None:
                        param_parts.append(f"{p_name}*:{p_type}")
                    else:
                        param_parts.append(f"{p_name}:{p_type}={default}")
                else:
                    param_parts.append(f"{p_name}={spec}")
            sig = f"{name}({', '.join(param_parts)})" if param_parts else f"{name}()"
            lines.append(f"- {sig}: {desc}")

    lines.append("\n### Saved Named Waypoints")
    if not waypoints:
        lines.append("(None saved yet)")
    else:
        for wp in waypoints:
            lines.append(
                f"- {wp.get('name')} @ {wp.get('dimension')} "
                f"({round(wp.get('x', 0))}, {round(wp.get('y', 0))}, {round(wp.get('z', 0))})"
            )
    return "\n".join(lines)


def build_system_prompt(skills: list[dict[str, Any]], waypoints: list[dict[str, Any]]) -> str:
    return BASE_SYSTEM_PROMPT + format_skill_catalogue(skills, waypoints)


def parse_json_text(text: str) -> dict[str, Any]:
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    return json.loads(cleaned)


def http_get_json(path: str, timeout: int = 5) -> dict[str, Any]:
    req = urllib.request.Request(
        f"{BRIDGE_URL}{path}",
        headers={"User-Agent": "carpet-ai-agent/0.2"},
        method="GET",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def http_post_json(
    url: str,
    payload: dict[str, Any],
    headers: dict[str, str] | None = None,
    timeout: int = 90,
) -> dict[str, Any]:
    data = json.dumps(payload).encode("utf-8")
    hdrs = {
        "Content-Type": "application/json; charset=utf-8",
        "User-Agent": "carpet-ai-agent/0.2",
    }
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, headers=hdrs, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            err_obj = json.loads(raw)
            err_obj.setdefault("_http_status", e.code)
            return err_obj
        except Exception:
            return {"ok": False, "_http_status": e.code, "error": f"HTTP {e.code}: {raw}"}


def send_bot_action(action: dict[str, Any]) -> dict[str, Any]:
    cmd = str(action.get("command", "")).lower()
    if cmd == "skill" or (not cmd and "skill" in action):
        payload = dict(action)
        payload.pop("command", None)
        payload.setdefault("mode", "run")
        res = http_post_json(f"{BRIDGE_URL}/skill", payload, timeout=10)
        label = f"skill:{payload.get('mode')}:{payload.get('skill', '')}"
    else:
        res = http_post_json(f"{BRIDGE_URL}/action", action, timeout=10)
        label = f"action:{cmd}"
    print(f"  -> {label}: {json.dumps(res, ensure_ascii=False)}")
    return res


def wait_for_bot_online(bot_name: str, timeout_sec: float = 1.8) -> bool:
    deadline = time.monotonic() + timeout_sec
    target = bot_name.lower()
    while time.monotonic() < deadline:
        try:
            bots = http_get_json("/bots", timeout=3).get("bots", [])
            if any(str(b.get("name", "")).lower() == target for b in bots):
                return True
        except Exception:
            pass
        time.sleep(0.15)
    return False


def compact_perception(raw_perception: dict[str, Any]) -> dict[str, Any]:
    return {
        "alerts": raw_perception.get("alerts", {}),
        "frontTarget": raw_perception.get("frontTarget", {}),
        "keyBlocks": (raw_perception.get("keyBlocks") or [])[:25],
        "entities": (raw_perception.get("entities") or [])[:15],
        "signs": (raw_perception.get("signs") or [])[:8],
    }


def fetch_bridge_context(target_bot: str) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]], dict[str, Any]]:
    bots: list[dict[str, Any]] = []
    skills: list[dict[str, Any]] = []
    waypoints: list[dict[str, Any]] = []
    nearby: dict[str, Any] = {}

    try:
        bots = http_get_json("/bots").get("bots", [])
    except Exception as e:
        print(f"Failed to query /bots: {e}")

    try:
        skills_resp = http_get_json("/skills")
        skills = skills_resp.get("skills", [])
        waypoints = skills_resp.get("waypoints", [])
    except Exception as e:
        print(f"Failed to query /skills: {e}")

    online_names = {str(b.get("name", "")).lower() for b in bots}
    if target_bot and target_bot.lower() in online_names:
        try:
            q = urllib.parse.urlencode({"bot": target_bot, "radius": 16})
            perc_resp = http_get_json(f"/perception?{q}")
            if perc_resp.get("ok") and isinstance(perc_resp.get("perception"), dict):
                nearby = compact_perception(perc_resp["perception"])
        except Exception as e:
            print(f"Failed to query /perception for {target_bot}: {e}")

    return bots, skills, waypoints, nearby


def ensure_ok(resp: dict[str, Any], provider: str) -> None:
    if "_http_status" in resp or "error" in resp:
        status = resp.get("_http_status", "?")
        err = resp.get("error", resp)
        raise RuntimeError(f"{provider} HTTP {status}: {err}")


def list_gemini_models() -> list[str]:
    try:
        req = urllib.request.Request(
            f"https://generativelanguage.googleapis.com/v1beta/models?key={GEMINI_API_KEY}",
            headers={"User-Agent": "carpet-ai-agent/0.2"},
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        models = []
        for m in data.get("models", []):
            if "generateContent" in m.get("supportedGenerationMethods", []):
                name = m.get("name", "")
                if name.startswith("models/"):
                    name = name[len("models/"):]
                models.append(name)
        return models
    except Exception:
        return []


def _call_gemini_single_model(model_name: str, system_prompt: str, user_prompt: str) -> dict[str, Any]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_name}:generateContent?key={GEMINI_API_KEY}"
    gen_cfg: dict[str, Any] = {
        "responseMimeType": "application/json",
        "temperature": 0.2,
    }
    if GEMINI_THINKING_BUDGET >= 0 and ("2.5" in model_name or "3" in model_name or "latest" in model_name):
        gen_cfg["thinkingConfig"] = {"thinkingBudget": GEMINI_THINKING_BUDGET}
    body = {
        "systemInstruction": {"parts": [{"text": system_prompt}]},
        "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
        "generationConfig": gen_cfg,
    }
    resp = http_post_json(url, body, timeout=LLM_TIMEOUT)
    if resp.get("_http_status") == 400 and "thinkingConfig" in gen_cfg:
        gen_cfg.pop("thinkingConfig", None)
        resp = http_post_json(url, body, timeout=LLM_TIMEOUT)
    return resp


def call_gemini(system_prompt: str, user_prompt: str) -> dict[str, Any]:
    candidates: list[str] = []
    for m in [GEMINI_MODEL, "gemini-3-flash-preview", "gemini-flash-lite-latest", "gemini-flash-latest"]:
        if m and m not in candidates:
            candidates.append(m)

    last_err = ""
    resp: dict[str, Any] = {}
    for idx, model_name in enumerate(candidates):
        try:
            resp = _call_gemini_single_model(model_name, system_prompt, user_prompt)
        except (TimeoutError, urllib.error.URLError) as e:
            last_err = f"{model_name} timeout/network error: {e}"
            if idx + 1 < len(candidates):
                print(f"  [Gemini failover] {last_err} -> retrying with {candidates[idx + 1]}...")
                continue
            raise RuntimeError(last_err) from e

        status = resp.get("_http_status")
        if status in {429, 500, 502, 503, 504} and idx + 1 < len(candidates):
            print(f"  [Gemini failover] {model_name} returned HTTP {status} -> retrying with {candidates[idx + 1]}...")
            continue
        if status == 404:
            if idx + 1 < len(candidates):
                print(f"  [Gemini failover] {model_name} not found (404) -> retrying with {candidates[idx + 1]}...")
                continue
            avail = list_gemini_models()
            hint = f" | Available models: {', '.join(avail[:8])}" if avail else ""
            raise RuntimeError(f"Gemini model '{model_name}' not found (404){hint}")
        ensure_ok(resp, f"Gemini ({model_name})")
        raw_parts = resp["candidates"][0]["content"]["parts"]
        text_parts = [p.get("text", "") for p in raw_parts if not p.get("thought") and "text" in p]
        text = text_parts[-1] if text_parts else raw_parts[-1]["text"]
        return parse_json_text(text)

    ensure_ok(resp, "Gemini")
    raise RuntimeError(last_err or "Gemini request failed")


def call_openai_compatible(system_prompt: str, user_prompt: str, base_url: str, api_key: str, model: str, provider: str) -> dict[str, Any]:
    url = f"{base_url}/chat/completions"
    body = {
        "model": model,
        "temperature": 0.2,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
    }
    resp = http_post_json(url, body, headers={"Authorization": f"Bearer {api_key}"})
    ensure_ok(resp, provider)
    text = resp["choices"][0]["message"]["content"]
    return parse_json_text(text)


def call_claude(system_prompt: str, user_prompt: str) -> dict[str, Any]:
    url = "https://api.anthropic.com/v1/messages"
    body = {
        "model": ANTHROPIC_MODEL,
        "max_tokens": 1024,
        "temperature": 0.2,
        "system": system_prompt,
        "messages": [
            {"role": "user", "content": user_prompt},
        ],
    }
    resp = http_post_json(
        url,
        body,
        headers={
            "x-api-key": ANTHROPIC_API_KEY,
            "anthropic-version": "2023-06-01",
        },
    )
    ensure_ok(resp, "Claude")
    parts = [b.get("text", "") for b in resp.get("content", []) if b.get("type") == "text"]
    return parse_json_text("\n".join(parts))


def active_mode_name() -> str:
    if FORCE_OFFLINE:
        return "Offline Skill Router (--offline)"
    if GEMINI_API_KEY:
        return f"Gemini ({GEMINI_MODEL})"
    if XAI_API_KEY:
        return f"Grok/xAI ({XAI_MODEL})"
    if ANTHROPIC_API_KEY:
        return f"Claude ({ANTHROPIC_MODEL})"
    if OPENAI_API_KEY:
        return f"OpenAI-Compatible ({OPENAI_MODEL} @ {OPENAI_BASE_URL})"
    return "Offline Skill Router"


def has_llm_configured() -> bool:
    if FORCE_OFFLINE:
        return False
    return bool(GEMINI_API_KEY or XAI_API_KEY or ANTHROPIC_API_KEY or OPENAI_API_KEY)


def call_active_llm(system_prompt: str, user_prompt: str) -> dict[str, Any]:
    if GEMINI_API_KEY:
        return call_gemini(system_prompt, user_prompt)
    if XAI_API_KEY:
        return call_openai_compatible(system_prompt, user_prompt, "https://api.x.ai/v1", XAI_API_KEY, XAI_MODEL, "Grok/xAI")
    if ANTHROPIC_API_KEY:
        return call_claude(system_prompt, user_prompt)
    return call_openai_compatible(system_prompt, user_prompt, OPENAI_BASE_URL, OPENAI_API_KEY, OPENAI_MODEL, "OpenAI")


def _extract_first_int(text: str, default: int) -> int:
    m = re.search(r"(\d+)", text)
    return int(m.group(1)) if m else default


def _parse_kv_args(raw: str) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for token in raw.split():
        if "=" not in token:
            continue
        k, v = token.split("=", 1)
        k = k.strip()
        v = v.strip()
        if not k:
            continue
        if v.lower() in {"true", "false"}:
            out[k] = v.lower() == "true"
        else:
            try:
                out[k] = int(v)
            except ValueError:
                out[k] = v
    return out


def rule_based_fallback(
    event: dict[str, Any],
    bots: list[dict[str, Any]],
    skills: list[dict[str, Any]] | None = None,
    waypoints: list[dict[str, Any]] | None = None,
    nearby: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Deterministic natural-language router mapping player commands directly to YAML skills."""
    ev_type = event.get("type", "")
    data = event.get("data", {})

    if ev_type == "bot_damaged":
        bot_name = data.get("name", "Bot")
        attacker = data.get("attacker", "")
        hp = data.get("health", "?")
        if attacker:
            return {
                "reply": f"受到 {attacker} 攻擊（血量 {hp}），啟動戰鬥防衛腳本！",
                "actions": [{"command": "skill", "mode": "insert", "bot": bot_name, "skill": "kill_monster", "args": {"radius": 12}}],
            }
        return {"reply": "", "actions": []}

    if ev_type != "chat_command":
        return {"reply": "", "actions": []}

    bot_name = data.get("bot", "Bot")
    sender = data.get("sender", "")
    instr = data.get("instruction", "").strip()
    lower = instr.lower()
    online_names = {str(b.get("name", "")).lower() for b in bots}
    is_online = bot_name.lower() in online_names
    loaded_skill_names = {str(s.get("name", "")) for s in (skills or [])}

    actions: list[dict[str, Any]] = []
    reply = ""

    def ensure_spawned() -> None:
        if not is_online:
            actions.append({"command": "spawn", "bot": bot_name, "nearPlayer": sender, "allowOffline": True})

    def schedule_skill(skill_name: str, args: dict[str, Any] | None = None, mode: str = "run") -> None:
        ensure_spawned()
        actions.append({
            "command": "skill",
            "mode": mode,
            "bot": bot_name,
            "skill": skill_name,
            "args": args or {},
        })

    # 1. Explicit direct skill invocation: "skill <name> [k=v ...]" or "執行 <name> [k=v ...]"
    if m := re.match(r"^(?:skill|執行|呼叫|run)\s+([a-zA-Z0-9_]+)(?:\s+(.*))?$", instr, flags=re.IGNORECASE):
        sk = m.group(1)
        kv = _parse_kv_args(m.group(2) or "")
        schedule_skill(sk, kv)
        return {"reply": f"正在執行腳本 {sk} {kv if kv else ''}".strip(), "actions": actions}

    # 2. Lifecycle & Stop / Skip
    if any(k in lower for k in ["kill", "下線", "離開", "滾", "bye"]):
        actions.append({"command": "kill", "bot": bot_name})
        return {"reply": f"再見，{bot_name} 已下線。", "actions": actions}

    if lower in {"stop", "停", "停止", "停下", "別動"} or any(k in lower for k in ["停止動作", "停止腳本"]):
        actions.append({"command": "stop", "bot": bot_name})
        return {"reply": f"{bot_name} 已停止所有腳本與動作。", "actions": actions}

    if any(k in lower for k in ["skip", "跳過"]):
        actions.append({"command": "skill", "mode": "skip", "bot": bot_name})
        return {"reply": f"已要求 {bot_name} 跳過當前步驟。", "actions": actions}

    if any(k in lower for k in ["spawn", "上線", "出來", "召喚"]):
        if not is_online:
            actions.append({"command": "spawn", "bot": bot_name, "nearPlayer": sender, "allowOffline": True})
            reply = f"已於 {sender} 附近生成假人 {bot_name}！"
        else:
            actions.append({"command": "look", "bot": bot_name, "targetPlayer": sender})
            reply = f"{bot_name} 已在線上，正面向 {sender}。"
        return {"reply": reply, "actions": actions}

    # 3. Waypoint set / navigation
    if m := re.search(r"(?:設地標|設定地標|把這裡設為|紀錄地標)\s*([a-zA-Z0-9_\u4e00-\u9fff]+)", instr):
        wp_name = "home" if m.group(1) in {"家", "據點"} else m.group(1)
        actions.append({"command": "waypoint", "mode": "set", "name": wp_name, "nearPlayer": sender or bot_name})
        return {"reply": f"已將目前位置設為地標「{wp_name}」。", "actions": actions}

    if m := re.search(r"(?:去地標|前往地標|前往|goto)\s+([a-zA-Z0-9_\u4e00-\u9fff]+)", instr, flags=re.IGNORECASE):
        wp_name = "home" if m.group(1) in {"家", "據點"} else m.group(1)
        schedule_skill("go_to_waypoint", {"waypoint": wp_name})
        return {"reply": f"正在前往地標「{wp_name}」。", "actions": actions}

    # 4. Gathering: Wood / Mining
    if any(k in lower for k in ["砍樹", "伐木", "砍木", "挖木", "chop"]) or (
        "砍" in instr and any(w in instr for w in ["木", "樹", "原木"])
    ):
        count = _extract_first_int(instr, 8)
        schedule_skill("chop_wood", {"count": count})
        return {"reply": f"開始執行伐木腳本（目標 {count} 個原木）。", "actions": actions}

    if any(k in lower for k in ["挖", "採集", "mine"]):
        if coords := re.findall(r"(-?\d+)", instr):
            if len(coords) >= 3 and any(k in lower for k in ["座標", "方塊", "mine_block"]):
                x, y, z = int(coords[0]), int(coords[1]), int(coords[2])
                schedule_skill("mine_block", {"x": x, "y": y, "z": z})
                return {"reply": f"前往挖掘座標 ({x}, {y}, {z})。", "actions": actions}
        block_filter = "ore"
        for zh_name, block_ids in COMMON_ORE_ALIASES.items():
            if zh_name in instr:
                block_filter = block_ids
                break
        if m_id := re.search(r"(minecraft:[a-z0-9_]+)", lower):
            block_filter = m_id.group(1)
        count = _extract_first_int(instr, 8)
        schedule_skill("mine_vein", {"block": block_filter, "count": count})
        return {"reply": f"開始執行採礦腳本（目標 {block_filter} x{count}）。", "actions": actions}

    # 5. Fishing & Farming
    if any(k in lower for k in ["釣魚", "去釣", "fish"]) or ("釣" in instr and "魚" in instr):
        count = _extract_first_int(instr, 5)
        schedule_skill("fish", {"count": count})
        return {"reply": f"開始執行釣魚腳本（目標 {count} 次）。", "actions": actions}

    if any(k in lower for k in ["種田", "農耕", "收割", "收菜", "農場", "farm"]):
        schedule_skill("farm", {"radius": 16})
        return {"reply": "開始執行農耕收割與補種腳本。", "actions": actions}

    # 6. Crafting
    if any(k in lower for k in ["合成", "製作", "craft"]):
        target_item = ""
        if m_id := re.search(r"(minecraft:[a-z0-9_]+)", lower):
            target_item = m_id.group(1)
        else:
            for alias, item_id in sorted(COMMON_CRAFT_ALIASES.items(), key=lambda kv: len(kv[0]), reverse=True):
                if alias in instr:
                    target_item = item_id
                    break
        if not target_item:
            return {"reply": "請指定要合成的物品（例如：@bot 合成 16 木板 或 minecraft:stick）。", "actions": []}
        count = _extract_first_int(instr, 1)
        schedule_skill("craft", {"item": target_item, "count": count})
        return {"reply": f"開始執行合成腳本：{target_item} x{count}。", "actions": actions}

    # 7. Containers
    if any(k in lower for k in ["看箱子", "檢查箱子", "讀取容器", "read_container"]):
        storage = next(
            (b for b in (nearby or {}).get("keyBlocks", []) if b.get("role") == "storage"),
            None,
        )
        if storage:
            schedule_skill("read_container", {"x": storage["x"], "y": storage["y"], "z": storage["z"]})
            return {"reply": f"正在讀取附近容器 ({storage['x']}, {storage['y']}, {storage['z']})。", "actions": actions}
        return {"reply": "附近沒有偵測到箱子或木桶，請靠近容器或提供座標。", "actions": []}

    # 8. Movement, Follow, Combat, Survival
    if any(k in lower for k in ["跟隨", "跟著", "跟我", "過來", "follow"]):
        schedule_skill("follow_player", {"player": sender})
        return {"reply": f"開始跟隨 {sender}。", "actions": actions}

    if any(k in lower for k in ["打怪", "殺怪", "清怪", "狩獵", "保護", "hunt", "kill_monster"]):
        schedule_skill("kill_monster", {"radius": 16})
        return {"reply": "開始執行周圍敵對生物狩獵腳本。", "actions": actions}

    if any(k in lower for k in ["撿", "掉落物", "collect", "pickup"]):
        schedule_skill("collect_drops", {"radius": 16})
        return {"reply": "開始撿取附近掉落物。", "actions": actions}

    if any(k in lower for k in ["駐守", "守衛", "警戒", "garrison"]):
        wp_names = {str(w.get("name", "")) for w in (waypoints or [])}
        if "garrison" in wp_names:
            schedule_skill("garrison", {"waypoint": "garrison"})
        else:
            sx = int(round(data.get("senderX", 0)))
            sy = int(round(data.get("senderY", 64)))
            sz = int(round(data.get("senderZ", 0)))
            schedule_skill("garrison", {"x": sx, "y": sy, "z": sz})
        return {"reply": "開始於指定位置駐守警戒。", "actions": actions}

    if any(k in lower for k in ["回家", "睡覺", "回據點", "home"]):
        wp_names = {str(w.get("name", "")) for w in (waypoints or [])}
        args: dict[str, Any] = {"waypoint": "home"} if "home" in wp_names else {}
        schedule_skill("home", args)
        return {"reply": "開始執行回家與夜間睡眠腳本。", "actions": actions}

    if any(k in lower for k in ["避難", "躲", "安全", "safe"]):
        schedule_skill("find_safe_place", {"radius": 12}, mode="insert")
        return {"reply": "正在尋找安全地點避險！", "actions": actions}

    if any(k in lower for k in ["吃", "進食", "飢餓", "eat"]):
        schedule_skill("eat", {}, mode="insert")
        return {"reply": "嘗試從背包取食物進食。", "actions": actions}

    if any(k in lower for k in ["觀察", "環境", "偵測", "狀態", "inspect"]):
        schedule_skill("inspect_surroundings", {"radius": 16})
        return {"reply": "正在掃描周圍環境。", "actions": actions}

    if any(k in lower for k in ["看我", "look at me", "面向我"]):
        ensure_spawned()
        actions.append({"command": "look", "bot": bot_name, "targetPlayer": sender})
        return {"reply": f"{bot_name} 正面向 {sender}。", "actions": actions}

    if instr in loaded_skill_names:
        schedule_skill(instr, {})
        return {"reply": f"開始執行腳本 {instr}。", "actions": actions}

    return {
        "reply": f"收到「{instr}」（離線腳本路由模式：支援砍樹、挖礦、釣魚、種田、合成、跟隨、打怪、撿東西、駐守、回家、設地標，或輸入 `執行 <技能名> 參數=值`）。",
        "actions": [],
    }


def should_handle_event(event: dict[str, Any], bots_by_name: dict[str, dict[str, Any]]) -> bool:
    ev_type = event.get("type", "")
    data = event.get("data", {})

    if ev_type == "skill_finished":
        print(f"[SKILL OK] bot={data.get('bot')} skill={data.get('skill')} ticks={data.get('ticks')} report={data.get('report', '')}")
        return False

    if ev_type == "skill_failed":
        print(f"[SKILL FAIL] bot={data.get('bot')} skill={data.get('skill')} error={data.get('error', '')}")
        return False

    if ev_type == "chat_command":
        return True

    if ev_type == "bot_died":
        print(f"[BOT DIED] {json.dumps(data, ensure_ascii=False)}")
        return False

    if ev_type == "bot_damaged":
        bot_name = str(data.get("name", "Bot"))
        bot_state = bots_by_name.get(bot_name.lower(), {})
        active_skill = str((bot_state.get("skill") or {}).get("skill", ""))
        if active_skill in {"kill_monster", "garrison", "find_safe_place", "swim"}:
            return False
        now = time.monotonic()
        if now - _last_damage_handled.get(bot_name.lower(), 0.0) < DAMAGE_COOLDOWN_SECONDS:
            return False
        _last_damage_handled[bot_name.lower()] = now
        return True

    return False


def execute_plan_actions(bot_name: str, actions: list[dict[str, Any]]) -> list[str]:
    errors: list[str] = []
    for action in actions:
        if not isinstance(action, dict):
            continue
        action.setdefault("bot", bot_name)
        res = send_bot_action(action)
        if not res.get("ok", False):
            err_msg = str(res.get("error", "未知錯誤"))
            errors.append(err_msg)
        if str(action.get("command", "")).lower() == "spawn" and res.get("ok", False):
            spawned_name = str(action.get("bot", bot_name))
            wait_for_bot_online(spawned_name)
    return errors


def process_event(event: dict[str, Any]) -> None:
    ev_type = event.get("type", "")
    if ev_type not in {"chat_command", "bot_damaged", "bot_died", "skill_finished", "skill_failed"}:
        return

    data = event.get("data", {})
    target_bot = str(data.get("bot") or data.get("name") or "Bot")

    if ev_type in {"skill_finished", "skill_failed", "bot_died"}:
        should_handle_event(event, {})
        return

    bots, skills, waypoints, nearby = fetch_bridge_context(target_bot)
    bots_by_name = {str(b.get("name", "")).lower(): b for b in bots}
    if not should_handle_event(event, bots_by_name):
        return

    print(f"[EVENT] {ev_type}: {json.dumps(data, ensure_ascii=False)}")

    if has_llm_configured():
        system_prompt = build_system_prompt(skills, waypoints)
        user_payload: dict[str, Any] = {
            "event": event,
            "onlineBots": bots,
        }
        if nearby:
            user_payload["nearby"] = nearby
        prompt = json.dumps(user_payload, ensure_ascii=False)
        try:
            t0 = time.monotonic()
            print(f"  Calling {active_mode_name()} (loaded {len(skills)} skills, {len(waypoints)} waypoints)...")
            plan = call_active_llm(system_prompt, prompt)
            print(f"  LLM responded in {time.monotonic() - t0:.2f}s")
        except Exception as e:
            llm_error = str(e)
            print(f"  LLM planning failed ({llm_error}); falling back to local skill router.")
            plan = rule_based_fallback(event, bots, skills, waypoints, nearby)
            if not plan.get("actions"):
                plan["reply"] = f"LLM 呼叫失敗，且離線路由無法解析：{llm_error[:120]}"
    else:
        plan = rule_based_fallback(event, bots, skills, waypoints, nearby)

    actions_list = plan.get("actions", [])
    errors = execute_plan_actions(target_bot, actions_list)

    speaker_bot = target_bot
    for act in actions_list:
        if isinstance(act, dict) and act.get("bot"):
            speaker_bot = str(act["bot"])
            break

    reply = (plan.get("reply") or "").strip()
    if errors and not reply:
        reply = f"執行時發生錯誤：{'; '.join(errors[:2])}"
    elif errors:
        reply = f"{reply}（注意：{'; '.join(errors[:2])}）"

    if reply:
        send_bot_action({"command": "say", "bot": speaker_bot, "message": reply})


def stream_events() -> None:
    print(f"Carpet AI Agent starting in [{active_mode_name()}] mode -> {BRIDGE_URL}")

    while True:
        try:
            try:
                skills_info = http_get_json("/skills")
                print(
                    f"Bridge ready: {len(skills_info.get('skills', []))} YAML skills, "
                    f"{len(skills_info.get('waypoints', []))} waypoints available."
                )
            except Exception:
                pass

            req = urllib.request.Request(
                f"{BRIDGE_URL}/events",
                headers={"Accept": "text/event-stream", "User-Agent": "carpet-ai-agent/0.2"},
            )
            with urllib.request.urlopen(req, timeout=None) as resp:
                print("Connected to SSE event stream.")
                data_lines: list[str] = []
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
                    if line == "":
                        if data_lines:
                            payload_str = "\n".join(data_lines)
                            data_lines.clear()
                            try:
                                event = json.loads(payload_str)
                                process_event(event)
                            except Exception as e:
                                print(f"Error handling SSE payload: {e}")
                    elif line.startswith("data:"):
                        data_lines.append(line[5:].lstrip())
        except urllib.error.URLError as e:
            print(f"Bridge unreachable ({e}); retrying in 3s...")
            time.sleep(3)
        except KeyboardInterrupt:
            print("\nAgent stopped.")
            sys.exit(0)
        except Exception as e:
            print(f"SSE stream error ({e}); reconnecting in 3s...")
            time.sleep(3)


def run_rule_self_test() -> None:
    print("=== Testing Offline YAML Skill Router ===")
    cases = [
        "幫我砍 12 個木頭",
        "去挖 10 個鐵礦",
        "去釣 3 條魚",
        "幫我收割農田",
        "合成 16 木板",
        "跟著我",
        "去打怪",
        "把這裡設為家",
        "回家睡覺",
        "執行 save x=10 y=64 z=-5 item=minecraft:iron_ingot count=8",
    ]
    sample_wps = [{"name": "home", "dimension": "minecraft:overworld", "x": 10, "y": 64, "z": -5}]
    for text in cases:
        ev = {"type": "chat_command", "data": {"bot": "Bot", "sender": "Player", "instruction": text}}
        plan = rule_based_fallback(ev, [], [], sample_wps, {})
        print(f"  [{text}] -> {json.dumps(plan, ensure_ascii=False)}")


def run_list_skills() -> None:
    bots, skills, waypoints, _ = fetch_bridge_context("")
    print(f"Online bots ({len(bots)}): {[b.get('name') for b in bots]}")
    print(format_skill_catalogue(skills, waypoints))


def run_llm_self_test() -> None:
    print(f"Active mode: {active_mode_name()}")
    if GEMINI_API_KEY:
        avail = list_gemini_models()
        print(f"Available Gemini models ({len(avail)}): {', '.join(avail[:12])}")
    if not has_llm_configured():
        print("No API key configured; running offline rule router test instead...")
        run_rule_self_test()
        return

    sample_skills = [
        {"name": "chop_wood", "description": "Chop nearby tree logs up to count and collect drops", "params": {"count": {"type": "int", "default": 8, "required": False}}},
        {"name": "craft", "description": "Walk to nearby crafting table if available and craft item", "params": {"item": {"type": "string", "default": None, "required": True}, "count": {"type": "int", "default": 1, "required": False}}},
        {"name": "fish", "description": "Find nearby open water and catch count fish", "params": {"count": {"type": "int", "default": 5, "required": False}}},
        {"name": "follow_player", "description": "Continuously follow target player", "params": {"player": {"type": "string", "default": "Player", "required": False}}},
    ]
    sys_prompt = build_system_prompt(sample_skills, [{"name": "home", "dimension": "minecraft:overworld", "x": 0, "y": 64, "z": 0}])
    sample_user = json.dumps({
        "event": {"type": "chat_command", "data": {"bot": "Bot", "sender": "Player", "instruction": "上線幫我砍 4 個木頭，然後合成 16 個橡木木板"}},
        "onlineBots": [],
    }, ensure_ascii=False)
    t0 = time.monotonic()
    print("Sending skill orchestration test prompt to LLM...")
    res = call_active_llm(sys_prompt, sample_user)
    print(f"OK in {time.monotonic() - t0:.2f}s -> {json.dumps(res, ensure_ascii=False)}")


if __name__ == "__main__":
    if "--test-rules" in sys.argv:
        run_rule_self_test()
    elif "--list-skills" in sys.argv:
        run_list_skills()
    elif "--test-llm" in sys.argv:
        run_llm_self_test()
    else:
        stream_events()
