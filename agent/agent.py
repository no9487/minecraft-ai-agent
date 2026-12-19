#!/usr/bin/env python3
"""
Carpet AI Agent - Phase 1 External Agent Example (Zero external Python dependencies)

Connects to the Minecraft Carpet AI Bridge (http://127.0.0.1:8765):
  - Subscribes to /events (SSE) for in-game chat commands and bot events
  - Queries /bots for active Carpet FakePlayers
  - Sends structured JSON actions to POST /action

Supported LLM Modes (via environment variables or agent/.env):
  1. Gemini: set GEMINI_API_KEY (optional GEMINI_MODEL, defaults to gemini-3.8-flash)
  2. Grok (xAI): set XAI_API_KEY (optional XAI_MODEL, defaults to grok-3-mini)
  3. Claude (Anthropic): set ANTHROPIC_API_KEY (optional ANTHROPIC_MODEL)
  4. OpenAI-compatible (OpenAI, OpenRouter, DeepSeek, Ollama, etc.):
       set OPENAI_API_KEY (optional OPENAI_BASE_URL, OPENAI_MODEL)
  5. Built-in offline rule-based demo mode (when no API key is configured)
"""

from __future__ import annotations

import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any


def load_dotenv_file() -> None:
    """Load key=value pairs from agent/.env into os.environ if not already set."""
    env_path = Path(__file__).resolve().parent / ".env"
    if not env_path.is_file():
        return
    for raw in env_path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip('"').strip("'")
        if key and key not in os.environ:
            os.environ[key] = val


load_dotenv_file()

BRIDGE_URL = os.environ.get("CARPET_AI_BRIDGE", "http://127.0.0.1:8765").rstrip("/")

GEMINI_API_KEY = os.environ.get("GEMINI_API_KEY", "").strip()
GEMINI_MODEL = os.environ.get("GEMINI_MODEL", "gemini-3.8-flash").strip()

XAI_API_KEY = (os.environ.get("XAI_API_KEY") or os.environ.get("GROK_API_KEY") or "").strip()
XAI_MODEL = os.environ.get("XAI_MODEL", "grok-3-mini").strip()

ANTHROPIC_API_KEY = os.environ.get("ANTHROPIC_API_KEY", "").strip()
ANTHROPIC_MODEL = os.environ.get("ANTHROPIC_MODEL", "claude-sonnet-4-20250514").strip()

OPENAI_API_KEY = os.environ.get("OPENAI_API_KEY", "").strip()
OPENAI_BASE_URL = os.environ.get("OPENAI_BASE_URL", "https://api.openai.com/v1").rstrip("/")
OPENAI_MODEL = os.environ.get("OPENAI_MODEL", "gpt-4o-mini").strip()

SYSTEM_PROMPT = """You are an AI agent controlling a Minecraft Carpet FakePlayer (bot).
You receive JSON events from Minecraft (chat commands from players, bot damage/death events, and current bot states).
Respond ONLY with a valid JSON object (no markdown fences) containing:
{
  "reply": "optional short chat message to send in-game, or empty string",
  "actions": [
    // array of action objects for POST /action, e.g.:
    // {"command": "spawn", "bot": "Bot", "nearPlayer": "<sender>", "allowOffline": true}
    // {"command": "kill", "bot": "Bot"}
    // {"command": "stop", "bot": "Bot"}
    // {"command": "look", "bot": "Bot", "targetPlayer": "<sender>"}
    // {"command": "look", "bot": "Bot", "direction": "north|south|east|west|up|down"}
    // {"command": "move", "bot": "Bot", "forward": 1.0, "strafing": 0.0, "sneak": false, "sprint": false}
    // {"command": "action", "bot": "Bot", "actionType": "attack|use|jump|drop|dropStack|swapHands", "mode": "once|continuous|interval|stop", "interval": 20}
    // {"command": "hotbar", "bot": "Bot", "slot": 1}
  ]
}
Keep actions safe and concise. If the bot is not online yet and the user asks it to do something, spawn it near the sender first.
"""


def parse_json_text(text: str) -> dict[str, Any]:
    cleaned = text.strip()
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    return json.loads(cleaned)


def http_get_json(path: str) -> dict[str, Any]:
    req = urllib.request.Request(
        f"{BRIDGE_URL}{path}",
        headers={"User-Agent": "carpet-ai-agent/0.1"},
        method="GET",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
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
        "User-Agent": "carpet-ai-agent/0.1",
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
    res = http_post_json(f"{BRIDGE_URL}/action", action, timeout=10)
    print(f"  -> action {action.get('command')}: {res}")
    return res


def ensure_ok(resp: dict[str, Any], provider: str) -> None:
    if "_http_status" in resp or "error" in resp:
        status = resp.get("_http_status", "?")
        err = resp.get("error", resp)
        raise RuntimeError(f"{provider} HTTP {status}: {err}")


def list_gemini_models() -> list[str]:
    try:
        req = urllib.request.Request(
            f"https://generativelanguage.googleapis.com/v1beta/models?key={GEMINI_API_KEY}",
            headers={"User-Agent": "carpet-ai-agent/0.1"},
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


def call_gemini(user_prompt: str) -> dict[str, Any]:
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{GEMINI_MODEL}:generateContent?key={GEMINI_API_KEY}"
    body = {
        "systemInstruction": {"parts": [{"text": SYSTEM_PROMPT}]},
        "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
        "generationConfig": {"responseMimeType": "application/json", "temperature": 0.2},
    }
    resp = http_post_json(url, body)
    if resp.get("_http_status") == 404:
        avail = list_gemini_models()
        hint = f" | Available models: {', '.join(avail[:8])}" if avail else ""
        raise RuntimeError(f"Gemini model '{GEMINI_MODEL}' not found (404){hint}")
    ensure_ok(resp, "Gemini")
    text = resp["candidates"][0]["content"]["parts"][0]["text"]
    return parse_json_text(text)


def call_openai_compatible(user_prompt: str, base_url: str, api_key: str, model: str, provider: str) -> dict[str, Any]:
    url = f"{base_url}/chat/completions"
    body = {
        "model": model,
        "temperature": 0.2,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": user_prompt},
        ],
    }
    resp = http_post_json(url, body, headers={"Authorization": f"Bearer {api_key}"})
    ensure_ok(resp, provider)
    text = resp["choices"][0]["message"]["content"]
    return parse_json_text(text)


def call_claude(user_prompt: str) -> dict[str, Any]:
    url = "https://api.anthropic.com/v1/messages"
    body = {
        "model": ANTHROPIC_MODEL,
        "max_tokens": 1024,
        "temperature": 0.2,
        "system": SYSTEM_PROMPT,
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
    if GEMINI_API_KEY:
        return f"Gemini ({GEMINI_MODEL})"
    if XAI_API_KEY:
        return f"Grok/xAI ({XAI_MODEL})"
    if ANTHROPIC_API_KEY:
        return f"Claude ({ANTHROPIC_MODEL})"
    if OPENAI_API_KEY:
        return f"OpenAI-Compatible ({OPENAI_MODEL} @ {OPENAI_BASE_URL})"
    return "Offline Rule Demo"


def has_llm_configured() -> bool:
    return bool(GEMINI_API_KEY or XAI_API_KEY or ANTHROPIC_API_KEY or OPENAI_API_KEY)


def call_active_llm(prompt: str) -> dict[str, Any]:
    if GEMINI_API_KEY:
        return call_gemini(prompt)
    if XAI_API_KEY:
        return call_openai_compatible(prompt, "https://api.x.ai/v1", XAI_API_KEY, XAI_MODEL, "Grok/xAI")
    if ANTHROPIC_API_KEY:
        return call_claude(prompt)
    return call_openai_compatible(prompt, OPENAI_BASE_URL, OPENAI_API_KEY, OPENAI_MODEL, "OpenAI")


def rule_based_fallback(event: dict[str, Any], bots: list[dict[str, Any]]) -> dict[str, Any]:
    ev_type = event.get("type", "")
    data = event.get("data", {})

    if ev_type == "bot_damaged":
        bot_name = data.get("name", "Bot")
        attacker = data.get("attacker", "unknown")
        hp = data.get("health", "?")
        return {
            "reply": f"我受到 {attacker} 的攻擊！剩餘血量 {hp}",
            "actions": [{"command": "action", "bot": bot_name, "actionType": "jump", "mode": "once"}],
        }

    if ev_type != "chat_command":
        return {"reply": "", "actions": []}

    bot_name = data.get("bot", "Bot")
    sender = data.get("sender", "")
    instr = data.get("instruction", "").strip()
    lower = instr.lower()
    online_names = {b["name"].lower() for b in bots}
    is_online = bot_name.lower() in online_names

    actions: list[dict[str, Any]] = []
    reply = ""

    if any(k in lower for k in ["spawn", "上線", "出來", "召喚", "過來"]):
        if not is_online:
            actions.append({"command": "spawn", "bot": bot_name, "nearPlayer": sender, "allowOffline": True})
            reply = f"已於 {sender} 附近生成假人 {bot_name}！"
        else:
            actions.append({"command": "look", "bot": bot_name, "targetPlayer": sender})
            reply = f"{bot_name} 已在線上，正面向 {sender}。"
    elif any(k in lower for k in ["kill", "下線", "離開", "滾", "bye"]):
        actions.append({"command": "kill", "bot": bot_name})
        reply = f"再見，{bot_name} 已下線。"
    elif any(k in lower for k in ["stop", "停", "別動"]):
        actions.append({"command": "stop", "bot": bot_name})
        reply = f"{bot_name} 已停止所有動作。"
    elif any(k in lower for k in ["看我", "look at me", "面向我"]):
        actions.append({"command": "look", "bot": bot_name, "targetPlayer": sender})
        reply = f"{bot_name} 正在看著 {sender}。"
    elif any(k in lower for k in ["持續攻擊", "一直打", "attack continuous"]):
        actions.append({"command": "action", "bot": bot_name, "actionType": "attack", "mode": "continuous"})
        reply = f"{bot_name} 開始持續攻擊。"
    elif any(k in lower for k in ["攻擊", "打", "attack"]):
        actions.append({"command": "action", "bot": bot_name, "actionType": "attack", "mode": "once"})
        reply = f"{bot_name} 執行攻擊一次。"
    elif any(k in lower for k in ["持續使用", "一直右鍵", "use continuous"]):
        actions.append({"command": "action", "bot": bot_name, "actionType": "use", "mode": "continuous"})
        reply = f"{bot_name} 開始持續右鍵使用。"
    elif any(k in lower for k in ["使用", "右鍵", "use"]):
        actions.append({"command": "action", "bot": bot_name, "actionType": "use", "mode": "once"})
        reply = f"{bot_name} 執行右鍵使用一次。"
    elif any(k in lower for k in ["跳", "jump"]):
        actions.append({"command": "action", "bot": bot_name, "actionType": "jump", "mode": "once"})
        reply = f"{bot_name} 跳了一下。"
    elif any(k in lower for k in ["前進", "往前", "forward"]):
        actions.append({"command": "move", "bot": bot_name, "forward": 1.0})
        reply = f"{bot_name} 開始向前移動（輸入 @bot 停 可停止）。"
    elif m := re.match(r"^(?:hotbar|切換欄位)\s*(\d)$", lower):
        slot = int(m.group(1))
        actions.append({"command": "hotbar", "bot": bot_name, "slot": slot})
        reply = f"{bot_name} 已切換至快捷欄第 {slot} 格。"
    else:
        reply = f"收到指令「{instr}」（目前為離線關鍵字模式，請確認終端機環境變數或 agent/.env 已設定 API Key）。"

    return {"reply": reply, "actions": actions}


def process_event(event: dict[str, Any]) -> None:
    ev_type = event.get("type", "")
    if ev_type not in {"chat_command", "bot_damaged", "bot_died"}:
        return

    print(f"[EVENT] {ev_type}: {json.dumps(event.get('data', {}), ensure_ascii=False)}")
    try:
        bots_resp = http_get_json("/bots")
        bots = bots_resp.get("bots", [])
    except Exception as e:
        print(f"Failed to query /bots: {e}")
        bots = []

    prompt = json.dumps({"event": event, "onlineBots": bots}, ensure_ascii=False)
    llm_error: str | None = None
    if has_llm_configured():
        try:
            t0 = time.monotonic()
            print(f"  Calling {active_mode_name()}...")
            plan = call_active_llm(prompt)
            print(f"  LLM responded in {time.monotonic() - t0:.2f}s")
        except Exception as e:
            llm_error = str(e)
            print(f"LLM planning failed: {llm_error}")
            plan = {"reply": f"LLM 呼叫失敗（{active_mode_name()}）：{llm_error[:140]}", "actions": []}
    else:
        plan = rule_based_fallback(event, bots)

    bot_name = event.get("data", {}).get("bot") or event.get("data", {}).get("name") or "Bot"
    for action in plan.get("actions", []):
        send_bot_action(action)
        if action.get("command") == "spawn":
            time.sleep(0.2)

    reply = (plan.get("reply") or "").strip()
    if reply:
        send_bot_action({"command": "say", "bot": bot_name, "message": reply})


def stream_events() -> None:
    print(f"Carpet AI Agent starting in [{active_mode_name()}] mode -> {BRIDGE_URL}")

    while True:
        try:
            req = urllib.request.Request(
                f"{BRIDGE_URL}/events",
                headers={"Accept": "text/event-stream", "User-Agent": "carpet-ai-agent/0.1"},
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


def run_self_test() -> None:
    print(f"Active mode: {active_mode_name()}")
    if GEMINI_API_KEY:
        avail = list_gemini_models()
        print(f"Available Gemini models ({len(avail)}): {', '.join(avail[:12])}")
    if not has_llm_configured():
        print("No API key configured; testing offline rule parser...")
        print(rule_based_fallback({"type": "chat_command", "data": {"bot": "Bot", "sender": "Player", "instruction": "上線"}}, []))
        return
    sample = json.dumps({
        "event": {"type": "chat_command", "data": {"bot": "Bot", "sender": "Player", "instruction": "上線"}},
        "onlineBots": [],
    }, ensure_ascii=False)
    t0 = time.monotonic()
    print("Sending test prompt to LLM...")
    res = call_active_llm(sample)
    print(f"OK in {time.monotonic() - t0:.2f}s -> {json.dumps(res, ensure_ascii=False)}")


if __name__ == "__main__":
    if "--test-llm" in sys.argv:
        run_self_test()
    else:
        stream_events()
