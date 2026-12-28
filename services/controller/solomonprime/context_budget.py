"""Context budgeting, selective tool loading, and safe single-system coalescing.

Repairs the Phase 10B production ContextBudgetError caused by unconditionally
injecting all 26 controller tools (~9 KB), duplicating system instructions/skills
across Open WebUI and the controller (~16 KB), and using an overly pessimistic
UTF-8/3 estimate on JSON payloads.

Security & safety invariants:
  - Never disables context protection.
  - Never truncates the latest user instructions, policy rules, or approval arguments.
  - Never automatically retries state-changing (mutating/execution) tools on overflow.
  - Coalesces multiple system messages into ONE leading messages[0] for Qwen3.5 Jinja.
"""

from __future__ import annotations

import copy
import json
import re
import time
from datetime import datetime, timezone
from typing import Any, Callable


class ContextBudgetError(ValueError):
    """Raised when even after safe pruning the request exceeds the backend context limit."""


READONLY_OPERATIONAL_NAMES = frozenset(
    {
        "get_system_status",
        "solomon_list_nodes",
        "solomon_local_hardware",
        "solomon_memory_search",
        "solomon_health",
        "solomon_gpu",
        "solomon_cost",
        "solomon_hardware",
        "solomon_knowledge_search",
        "solomon_improvement",
        "solomon_jobs",
        "solomon_orchestration",
        "solomon_dream_status",
        "solomon_agents",
        "solomon_agent_dispatch",
        "solomon_providers",
        "solomon_sessions",
        "solomon_session_attach",
        "solomon_session_events",
        "solomon_chat_health_dispatch",
        "solomon_read_instruction",
        "solomon_read_tool_result",
        "solomon_runtime_snapshot",
    }
)

MUTATING_TOOL_NAMES = frozenset(
    {
        "solomon_development_request_promotion",
        "solomon_development_propose",
        "solomon_development_validate",
        "solomon_development_request_apply",
        "solomon_development_apply",
        "solomon_development_build",
        "solomon_development_build_status",
        "solomon_host_inspect",
        "solomon_request_job",
        "solomon_execute_approved_job",
        "solomon_devices",
        "solomon_device_lab_plan",
        "solomon_request_serial_exchange",
        "solomon_execute_device_action",
        "solomon_draft",
        "solomon_dream_control",
        "solomon_session_action",
    }
)

_OPERATIONAL_RE = re.compile(
    r"\b(status|health|controller-node|storage-node|compute-node|nodes?|gpu|vram|memory|ram|cpu|"
    r"services?|agents?|knowledge|collections?|model|inference|telemetry|alert|watchdog|"
    r"operational|briefing|morning|hardware|connected|unavailable|independently)\b",
    re.I,
)
_STORAGE_RE = re.compile(r"\b(storage|disk|mount|drive|duplicate|filesystem|nvme|sata|toshiba)\b", re.I)
_CALENDAR_RE = re.compile(r"\b(calendar|schedule|appointment|meeting|event|reminder|today|tomorrow)\b", re.I)
_DEV_READ_RE = re.compile(r"\b(repo|repository|code|source|file|goal|experiment|job\s+status|jobs?|broker)\b", re.I)
_DREAM_RE = re.compile(r"\b(dream\s+mode|dreaming|training|train|learn|learned|last\s+night|experiments?|improved|improvement|pause\s+your\s+training|resume\s+training)\b", re.I)
_EXECUTION_RE = re.compile(
    r"\b(execute|submit\s+job|run\s+job|apply\s+patch|propose\s+patch|promote|build\s+project|"
    r"serial\s+exchange|device\s+action|approval|approve|draft\s+task|delegate)\b",
    re.I,
)
_MEMORY_RE = re.compile(r"\b(remember|memory|memories|knowledge|document|search|citation|vault|context)\b", re.I)
# Short follow-up operator authorizations (e.g. "Yes to all", "Proceed", "Run all four")
# MUST inherit read-only tool selection from prior conversation turns instead of stripping tools[].
_FOLLOWUP_AUTH_RE = re.compile(
    r"^\s*(?:yes(?:\s+to\s+all)?|yep|yeah|sure|ok(?:ay)?|proceed|go\s+ahead|continue|"
    r"run\s+(?:them|all(?:\s+\w+)?)|do\s+(?:it|all(?:\s+\w+)?)|approved|authorize[d]?|"
    r"all\s+(?:four|three|two|of\s+them)|check\s+all)\b[.!\s]*$",
    re.I,
)


def is_followup_authorization(text: str) -> bool:
    """Detect short follow-up confirmations like 'Yes to all' that authorize prior proposed diagnostics."""
    t = (text or "").strip()
    return bool(t and len(t) <= 80 and _FOLLOWUP_AUTH_RE.search(t))


def encoded_size(value: Any) -> int:
    return len(json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))


def estimate_tokens(value: Any, *, tokenizer_fn: Callable[[str], int] | None = None) -> int:
    """Measure tokens via real backend tokenizer when provided, else calibrated UTF-8 estimate."""
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    if tokenizer_fn is not None:
        try:
            n = int(tokenizer_fn(text))
            if n >= 0:
                return n
        except Exception:
            pass
    # Calibrated conservative estimate (~3.2 bytes/token vs naive 3.0; real Qwen3.5 is ~3.8-4.5 B/tok)
    raw_bytes = len(text.encode("utf-8"))
    return max(1, int((raw_bytes + 2) // 3.2)) if raw_bytes else 0


def overflow_limit(status: int, body: bytes | str) -> int | None:
    if status not in (400, 413, 422, 500):
        return None
    text = body.decode("utf-8", errors="replace") if isinstance(body, bytes) else str(body)
    match = re.search(r"available context size\s*\((\d+)\s*tokens", text, re.I)
    if match and "exceed" in text.lower():
        return int(match.group(1))
    return None


def tool_name(tool: dict[str, Any]) -> str:
    if not isinstance(tool, dict):
        return ""
    fn = tool.get("function")
    if isinstance(fn, dict) and isinstance(fn.get("name"), str):
        return fn["name"]
    return str(tool.get("name") or "")


def deduplicate_tools(tools: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Preserve first definition per unique tool name; never inject duplicate schemas."""
    seen: set[str] = set()
    out: list[dict[str, Any]] = []
    for t in tools:
        name = tool_name(t)
        if not name or name in seen:
            continue
        seen.add(name)
        out.append(t)
    return out


SKILL_TO_REGISTERED_TOOL: dict[str, str] = {
    "solomon-health": "solomon_health",
    "solomon-orchestration": "solomon_orchestration",
}


def resolve_skill_to_registered_tool(
    skill_name: str,
    registered_tools: dict[str, dict[str, Any]] | set[str] | list[dict[str, Any]],
) -> str | None:
    """Resolve an Open WebUI Markdown skill ID ONLY to an actual registered executable tool.

    Never treats Markdown skill descriptions as executable tools; returns None if the mapped
    executable tool is not present in the authenticated runtime registry.
    """
    key = str(skill_name or "").strip().lower()
    target = SKILL_TO_REGISTERED_TOOL.get(key)
    if not target:
        return None
    if isinstance(registered_tools, dict):
        return target if target in registered_tools else None
    if isinstance(registered_tools, set):
        return target if target in registered_tools else None
    names = {tool_name(t) for t in registered_tools}
    return target if target in names else None


def select_relevant_tools(
    user_text: str,
    catalog: list[dict[str, Any]],
    *,
    incoming_tools: list[dict[str, Any]] | None = None,
    messages: list[dict[str, Any]] | None = None,
    max_tools: int = 5,
    allow_execution: bool | None = None,
) -> list[dict[str, Any]]:
    """Select only the minimal relevant subset of tools from the complete authorized catalog.

    Keeps the full authorized tool catalog outside active inference context so a read-only
    operational status prompt never pays ~9 KB for 14 mutating/serial/dev execution tools.
    Deduplicates overlapping Open WebUI / controller tool definitions when `incoming_tools` is supplied.
    When `user_text` is a short follow-up authorization (e.g. "Yes to all") and `messages` is supplied,
    inherits read-only tool intent from recent conversation turns so `tools[]` is NEVER stripped on
    authorized follow-up diagnostic turns (fixes P0 raw XML `<tool_call>` regression).
    """
    combined = list(catalog)
    if incoming_tools:
        combined.extend(incoming_tools)
    unique = deduplicate_tools(combined)
    if not unique:
        return []
    by_name = {tool_name(t): t for t in unique}
    text = (user_text or "").strip()

    # Preserve read-only tool selection across short follow-up authorizations ("Yes to all", "Proceed", etc.)
    # without ever escalating mutating execution tools from prior assistant text!
    context_text = text
    if messages and is_followup_authorization(text):
        prior_parts: list[str] = []
        for m in reversed(messages[:-1] if len(messages) > 1 else []):
            if not isinstance(m, dict):
                continue
            if m.get("role") in ("user", "assistant"):
                c = str(m.get("content") or "").strip()
                if c:
                    prior_parts.append(c[:1200])
                if len(prior_parts) >= 3:
                    break
        if prior_parts:
            context_text = text + "\n" + "\n".join(prior_parts)

    explicit_exec = bool(_EXECUTION_RE.search(text)) if allow_execution is None else bool(allow_execution)
    wanted: list[str] = []

    if _OPERATIONAL_RE.search(context_text):
        # Include compact aggregated runtime snapshot + get_system_status / solomon_health / solomon_orchestration
        for name in ("solomon_runtime_snapshot", "get_system_status", "solomon_health", "solomon_orchestration"):
            if name in by_name:
                wanted.append(name)
        if not wanted:
            for name in ("solomon_gpu", "solomon_list_nodes", "solomon_local_hardware"):
                if name in by_name:
                    wanted.append(name)
    # Resolve explicit Markdown skill references strictly to registered executable tools
    low_ctx = context_text.lower()
    for skill_id in SKILL_TO_REGISTERED_TOOL:
        if skill_id in low_ctx:
            resolved = resolve_skill_to_registered_tool(skill_id, by_name)
            if resolved:
                wanted.append(resolved)
    if "inst-" in low_ctx or "instruction_ref" in low_ctx:
        if "solomon_read_instruction" in by_name:
            wanted.append("solomon_read_instruction")
    if "tref-" in low_ctx or "result_ref" in low_ctx:
        if "solomon_read_tool_result" in by_name:
            wanted.append("solomon_read_tool_result")
    if _MEMORY_RE.search(context_text):
        for name in ("solomon_knowledge_search", "solomon_memory_search"):
            if name in by_name:
                wanted.append(name)
    if _STORAGE_RE.search(context_text):
        for name in ("get_system_status", "solomon_storage_layout", "solomon_storage_duplicates"):
            if name in by_name:
                wanted.append(name)
    if _CALENDAR_RE.search(context_text):
        for name in ("solomon_calendar_events",):
            if name in by_name:
                wanted.append(name)
    if _DEV_READ_RE.search(context_text):
        for name in ("solomon_jobs", "solomon_orchestration", "solomon_sessions", "solomon_agents", "solomon_job_status", "solomon_list_goals", "solomon_list_experiments", "solomon_development_read", "solomon_development_search"):
            if name in by_name:
                wanted.append(name)
    if _DREAM_RE.search(context_text):
        for name in ("solomon_dream_status", "solomon_dream_control"):
            if name in by_name:
                if name == "solomon_dream_control" and not re.search(r"\b(pause|resume)\b", text, re.I):
                    continue
                wanted.append(name)
    if explicit_exec:
        for name in by_name:
            if name in MUTATING_TOOL_NAMES:
                wanted.append(name)

    # If get_system_status is present for an operational status query, prefer it over verbose raw node dumps
    if "get_system_status" in wanted and "solomon_list_nodes" in wanted and len(wanted) > max_tools:
        wanted = [n for n in wanted if n != "solomon_list_nodes"]

    selected: list[dict[str, Any]] = []
    seen: set[str] = set()
    for name in wanted:
        if name in by_name and name not in seen:
            seen.add(name)
            selected.append(by_name[name])
            if len(selected) >= max_tools:
                break
    return selected


def coalesce_system_messages(
    messages: list[dict[str, Any]],
    *,
    max_controller_memory_chars: int = 900,
) -> list[dict[str, Any]]:
    """Merge multiple system/developer instructions into ONE leading messages[0] without duplicates.

    Prevents Qwen3.5 Jinja `System message must be at the beginning` errors and eliminates
    duplicated instruction lines while preserving all policy & user instructions intact.
    """
    sys_blocks: list[str] = []
    other: list[dict[str, Any]] = []
    seen_lines: set[str] = set()

    for m in messages:
        if not isinstance(m, dict):
            continue
        if m.get("role") == "system" and isinstance(m.get("content"), str):
            raw = m["content"].strip()
            if not raw:
                continue
            # Bound verbose controller episodic memory dumps while preserving policies intact
            marker = "Relevant retrieved memory (use only when pertinent; provenance is preserved in the memory store):"
            if marker in raw:
                head, tail = raw.split(marker, 1)
                if len(tail) > max_controller_memory_chars:
                    tail = tail[:max_controller_memory_chars].rsplit("\n", 1)[0] + "\n[older memory entries omitted for context budget]"
                raw = head + marker + tail
            dedup_lines: list[str] = []
            for ln in raw.splitlines():
                key = ln.strip()
                if key and key in seen_lines and len(key) > 24:
                    continue
                if key and len(key) > 24:
                    seen_lines.add(key)
                dedup_lines.append(ln)
            cleaned = "\n".join(dedup_lines).strip()
            if cleaned:
                sys_blocks.append(cleaned)
        else:
            other.append(m)

    if sys_blocks:
        return [{"role": "system", "content": "\n\n".join(sys_blocks)}, *other]
    return other


def bound_tool_result(result: Any, *, max_bytes: int = 4000) -> str:
    """Serialize a tool result under a strict byte ceiling without corrupting JSON."""
    raw_str = json.dumps(result, default=str, ensure_ascii=False, separators=(",", ":"))
    raw_bytes = raw_str.encode("utf-8")
    if len(raw_bytes) <= max_bytes:
        return raw_str
    excerpt_cap = max(128, max_bytes - 240)
    while excerpt_cap >= 64:
        candidate = json.dumps(
            {
                "context_truncated": True,
                "original_bytes": len(raw_bytes),
                "notice": "Oversized tool result bounded for safe context budget; request detail/pagination for narrower view.",
                "excerpt": raw_bytes[:excerpt_cap].decode("utf-8", errors="ignore"),
            },
            ensure_ascii=False,
            separators=(",", ":"),
        )
        if len(candidate.encode("utf-8")) <= max_bytes:
            return candidate
        excerpt_cap = int(excerpt_cap * 0.85)
    return json.dumps({"context_truncated": True, "original_bytes": len(raw_bytes)}, separators=(",", ":"))


def payload_contains_mutating_tool_call(payload: dict[str, Any]) -> bool:
    """Return True if any assistant message in payload carries a mutating/state-changing tool call."""
    for m in payload.get("messages") or []:
        if not isinstance(m, dict):
            continue
        for call in m.get("tool_calls") or []:
            fn = call.get("function") if isinstance(call, dict) else None
            name = fn.get("name") if isinstance(fn, dict) else ""
            if name in MUTATING_TOOL_NAMES:
                return True
    return False


def measure_payload_breakdown(
    payload: dict[str, Any],
    *,
    tokenizer_fn: Callable[[str], int] | None = None,
) -> dict[str, Any]:
    """Return sanitized byte/token counts per section (never logs message contents or secrets)."""
    msgs = payload.get("messages") or []
    tools = payload.get("tools") or []
    sys_msgs = [m for m in msgs if isinstance(m, dict) and m.get("role") == "system"]
    user_msgs = [m for m in msgs if isinstance(m, dict) and m.get("role") == "user"]
    tool_msgs = [m for m in msgs if isinstance(m, dict) and m.get("role") == "tool"]
    asst_msgs = [m for m in msgs if isinstance(m, dict) and m.get("role") == "assistant"]
    return {
        "system_count": len(sys_msgs),
        "system_bytes": encoded_size(sys_msgs),
        "system_tokens": estimate_tokens(sys_msgs, tokenizer_fn=tokenizer_fn),
        "history_user_count": max(0, len(user_msgs) - 1),
        "current_user_bytes": encoded_size(user_msgs[-1:]) if user_msgs else 0,
        "current_user_tokens": estimate_tokens(user_msgs[-1:], tokenizer_fn=tokenizer_fn) if user_msgs else 0,
        "assistant_bytes": encoded_size(asst_msgs),
        "tool_result_count": len(tool_msgs),
        "tool_result_bytes": encoded_size(tool_msgs),
        "tool_schema_count": len(tools),
        "tool_schema_names": [tool_name(t) for t in tools],
        "tool_schema_bytes": encoded_size(tools),
        "tool_schema_tokens": estimate_tokens(tools, tokenizer_fn=tokenizer_fn),
        "total_bytes": encoded_size({"messages": msgs, "tools": tools, "tool_choice": payload.get("tool_choice")}),
        "total_tokens": estimate_tokens({"messages": msgs, "tools": tools, "tool_choice": payload.get("tool_choice")}, tokenizer_fn=tokenizer_fn),
    }


_TECHNICAL_PROMPT_RE = re.compile(
    r"\b(assessment|post-outage|outage|diagnostic|audit|architecture|implementation|benchmark|"
    r"remediation|migration|report|root\s+cause|rollback|inventory|telemetry|schema|codebase|"
    r"stack\s+trace|verification|acceptance|detailed|comprehensive|full\s+analysis)\b",
    re.I,
)
_VOICE_OR_FAST_MODELS = frozenset({"solomon-fast", "solomon-voice"})


def select_adaptive_output_budget(
    payload: dict[str, Any],
    *,
    limit: int = 8192,
    prompt_tokens: int = 0,
    safety_margin: int = 512,
    mode: str | None = None,
) -> dict[str, Any]:
    """Choose adaptive output token cap strictly within remaining context capacity.

    Budgets:
      - Voice / fast profiles: preserve explicit smaller limits (e.g., 384 / <=512).
      - Standard responses: target 2048 tokens.
      - Technical / diagnostic / report responses: target up to 4096 tokens.
      - Hard invariant: NEVER allocate more tokens than remain after prompt_tokens + safety_margin.
    """
    model = str(payload.get("model") or "").strip().lower()
    raw_req = payload.get("max_completion_tokens", payload.get("max_tokens"))
    explicit_req = raw_req if isinstance(raw_req, int) and not isinstance(raw_req, bool) and raw_req >= 1 else None

    last_user = ""
    for m in reversed(payload.get("messages") or []):
        if isinstance(m, dict) and m.get("role") == "user" and isinstance(m.get("content"), str):
            last_user = m["content"]
            break

    eff_mode = (mode or "").strip().lower()
    if not eff_mode:
        if model == "solomon-fast":
            eff_mode = "fast"
        elif model == "solomon-voice" or payload.get("voice_mode") is True:
            eff_mode = "voice"
        elif _TECHNICAL_PROMPT_RE.search(last_user) or model in {"solomon-developer", "solomon-engineer", "solomon-reasoning", "solomonprime-reviewed"}:
            eff_mode = "technical"
        else:
            eff_mode = "standard"

    if eff_mode == "fast":
        target = min(explicit_req, 512) if explicit_req is not None else 384
    elif eff_mode == "voice":
        target = min(explicit_req, 512) if explicit_req is not None else 512
    elif eff_mode == "technical":
        target = min(explicit_req, 4096) if explicit_req is not None else 4096
    else:
        target = min(explicit_req, 2048) if explicit_req is not None else 2048

    remaining = max(0, int(limit) - int(prompt_tokens) - int(safety_margin))
    # Cap strictly to remaining capacity when prompt_tokens is known (>0);
    # keep pre-pruning reserve reasonable (<= limit // 2) so prompt pruning stays healthy.
    if prompt_tokens > 0:
        allocated = min(target, remaining)
    else:
        allocated = min(target, max(256, int(limit) // 2))

    return {
        "mode": eff_mode,
        "requested": explicit_req,
        "target": target,
        "remaining_capacity": remaining,
        "allocated": max(0, allocated),
        "safety_margin": int(safety_margin),
    }


def _compact_tool_payload_structurally(raw_text: str, cap: int) -> str:
    """Compact JSON tool payloads without blindly chopping live nodes/gpus/services mid-JSON."""
    raw = raw_text.encode("utf-8")
    if len(raw) <= cap:
        return raw_text
    try:
        parsed = json.loads(raw_text)
    except Exception:
        parsed = None
    if isinstance(parsed, dict) and parsed.get("provenance") == "live_measured":
        compact = {
            "provenance": parsed.get("provenance"),
            "simulated": parsed.get("simulated", False),
            "observed_at": parsed.get("observed_at"),
            "observed_at_utc": parsed.get("observed_at_utc"),
            "active_inference": parsed.get("active_inference"),
            "nodes": (parsed.get("nodes") or [])[:4],
            "gpus": (parsed.get("gpus") or [])[:4],
            "services": parsed.get("services"),
            "unavailable_measurements": (parsed.get("unavailable_measurements") or [])[:6],
            "context_compacted": True,
        }
        encoded = json.dumps(compact, ensure_ascii=False, separators=(",", ":"))
        if len(encoded.encode("utf-8")) <= max(cap, 1200):
            return encoded
    return json.dumps(
        {
            "context_truncated": True,
            "notice": "Partial tool evidence; omitted content is not verified here. Request a narrower result if needed.",
            "excerpt": raw[:cap].decode("utf-8", errors="ignore"),
        },
        ensure_ascii=False,
    )


def fit_request(
    payload: dict[str, Any],
    limit: int = 8192,
    scale: float = 1.0,
    *,
    tokenizer_fn: Callable[[str], int] | None = None,
    max_tools: int = 5,
    mode: str | None = None,
    inject_clock: bool = False,
    now: float | None = None,
) -> dict[str, Any]:
    """Safely fit payload within `limit` tokens without truncating user instructions or policies."""
    p = copy.deepcopy(payload)
    messages = p.get("messages", [])
    if not isinstance(messages, list):
        raise ContextBudgetError("messages must be a list")

    # 1. Deduplicate and selectively filter tools before budgeting (preserving follow-up authorization context!)
    raw_tools = p.get("tools")
    if isinstance(raw_tools, list) and raw_tools:
        last_user = ""
        for m in reversed(messages):
            if isinstance(m, dict) and m.get("role") == "user" and isinstance(m.get("content"), str):
                last_user = m["content"]
                break
        deduped = deduplicate_tools(raw_tools)
        if len(deduped) > max_tools:
            p["tools"] = select_relevant_tools(last_user, deduped, messages=messages, max_tools=max_tools)
        else:
            p["tools"] = deduped
        if not p["tools"]:
            p.pop("tools", None)
            p.pop("tool_choice", None)

    # 2. Coalesce multiple system messages & optionally inject authoritative live UTC clock
    messages = coalesce_system_messages(messages)
    if inject_clock:
        clock_line = build_authoritative_clock_note(now=now)
        if messages and messages[0].get("role") == "system":
            if "Authoritative system time:" not in str(messages[0].get("content") or ""):
                messages[0] = {**messages[0], "content": f"{messages[0]['content']}\n\n{clock_line}"}
        else:
            messages.insert(0, {"role": "system", "content": clock_line})

    safety_margin = 512
    # Reserve at least the smaller of target output or 1024 during prompt pruning so long prompts
    # are not falsely rejected while still leaving full remaining capacity for adaptive output!
    pre_budget = select_adaptive_output_budget(p, limit=limit, prompt_tokens=0, safety_margin=safety_margin, mode=mode)
    min_output_reserve = min(pre_budget["target"], 1024 if limit >= 4096 else 256)
    token_budget = int(max(0, limit - min_output_reserve - safety_margin) * scale)

    def current_tokens() -> int:
        return estimate_tokens(
            {"messages": messages, "tools": p.get("tools", []), "tool_choice": p.get("tool_choice")},
            tokenizer_fn=tokenizer_fn,
        )

    # 3. Drop whole oldest user turns first (retaining policies & the latest user turn intact)
    removed = 0
    while current_tokens() > token_budget:
        users = [i for i, m in enumerate(messages) if m.get("role") == "user"]
        if len(users) < 2:
            break
        start, end = users[0], users[1]
        messages[start:end] = [m for m in messages[start:end] if m.get("role") in ("system", "developer")]
        removed += 1

    # 4. Progressively bound oversized tool result payloads (structurally preserving live telemetry!)
    clipped = 0
    for cap in (4000, 1800, 600):
        if current_tokens() <= token_budget:
            break
        for m in messages:
            if m.get("role") != "tool" or not isinstance(m.get("content"), str):
                continue
            raw = m["content"].encode("utf-8")
            if len(raw) <= cap:
                continue
            m["content"] = _compact_tool_payload_structurally(m["content"], cap)
            clipped += 1

    # 5. If still over budget and >1 tools attached, narrow tools strictly to top 2 read-only tools
    if current_tokens() > token_budget and isinstance(p.get("tools"), list) and len(p["tools"]) > 2:
        ro = [t for t in p["tools"] if tool_name(t) not in MUTATING_TOOL_NAMES]
        p["tools"] = (ro or p["tools"])[:2]

    if removed or clipped:
        notice = (
            "Context budget notice: older conversation turns or tool evidence were omitted "
            "from this request. Do not assume missing facts. Ask for clarification or retrieve narrower evidence when required."
        )
        if messages and messages[0].get("role") == "system":
            messages[0] = {**messages[0], "content": f"{messages[0]['content']}\n\n{notice}"}
        else:
            messages.insert(0, {"role": "system", "content": notice})

    final_prompt_tokens = current_tokens()
    if final_prompt_tokens > token_budget:
        raise ContextBudgetError(
            "The latest request, required instructions and tool schemas exceed the safe context budget. "
            "Shorten the current message or reduce attached context; no user instructions or approval arguments were truncated."
        )

    # 6. Allocate adaptive output tokens strictly within actual remaining capacity (never exceeding limit - prompt - margin)
    final_budget = select_adaptive_output_budget(
        {**p, "messages": messages},
        limit=int(limit * scale),
        prompt_tokens=final_prompt_tokens,
        safety_margin=safety_margin,
        mode=mode,
    )
    output = max(1, final_budget["allocated"])
    if "max_completion_tokens" in p:
        p["max_completion_tokens"] = output
        p.pop("max_tokens", None)
    else:
        p["max_tokens"] = output
    p["messages"] = messages
    return p


def normalize_finish_reason(raw_reason: Any) -> str:
    """Normalize provider/backend stop reasons BEFORE gateway mapping (never coerce length -> stop)."""
    if raw_reason is None:
        return "unknown"
    val = str(raw_reason).strip().lower()
    if val in {"stop", "eos", "end_turn", "stop_sequence"}:
        return "stop"
    if val in {"length", "max_tokens", "max_output_tokens", "truncated", "limit"}:
        return "length"
    if val in {"tool_calls", "function_call"}:
        return "tool_calls"
    if val in {"content_filter", "safety"}:
        return "content_filter"
    if val in {"timeout", "timed_out", "deadline_exceeded"}:
        return "timeout"
    if val in {"error", "failed", "cancelled", "canceled", "aborted"}:
        return "error"
    return "unknown"


def build_authoritative_clock_note(now: float | None = None) -> str:
    """Return an explicit UTC ISO-8601 clock line so models never hallucinate outdated dates."""
    ts = time.time() if now is None else float(now)
    dt_utc = datetime.fromtimestamp(ts, tz=timezone.utc)
    return (
        f"Authoritative system time: {dt_utc.strftime('%Y-%m-%d %H:%M:%S UTC')} "
        f"(epoch {int(ts)}). Use this clock and tool observed_at_utc fields; never invent dates."
    )


def build_buffered_sse_events(obj: dict[str, Any], *, now: float | None = None) -> list[dict[str, Any]]:
    """Convert a non-streaming backend OpenAI response into truthful SSE chunks.

    Preserves the actual normalized finish_reason (e.g. 'length' vs 'stop') and
    passes through backend usage counts instead of hardcoding 'stop' and dropping usage.
    """
    ts = int(time.time() if now is None else now)
    choice0 = ((obj.get("choices") or [{}])[0]) if isinstance(obj, dict) else {}
    msg = (choice0.get("message") or {}) if isinstance(choice0, dict) else {}
    text = str(msg.get("content") or "")
    raw_reason = choice0.get("finish_reason") if isinstance(choice0, dict) else None
    finish_reason = normalize_finish_reason(raw_reason)
    if finish_reason == "length" and text.strip():
        text = (
            text.rstrip()
            + "\n\n[PARTIAL RESPONSE: backend reached max_tokens output limit (finish_reason=length). "
            "Request continuation to complete remaining sections.]"
        )
    rid = str(obj.get("id") or f"chatcmpl-solomon-{ts}")
    model = str(obj.get("model") or "solomonprime")
    usage = obj.get("usage") if isinstance(obj.get("usage"), dict) else None
    first = {
        "id": rid,
        "object": "chat.completion.chunk",
        "created": ts,
        "model": model,
        "choices": [{"index": 0, "delta": {"role": "assistant", "content": text}, "finish_reason": None}],
    }
    last: dict[str, Any] = {
        "id": rid,
        "object": "chat.completion.chunk",
        "created": ts,
        "model": model,
        "choices": [{"index": 0, "delta": {}, "finish_reason": finish_reason}],
    }
    if usage is not None:
        last["usage"] = usage
    return [first, last]


async def bounded_send(
    payload: dict[str, Any],
    selected: Any,
    send: Callable[[dict[str, Any], Any], Any],
    *,
    limit: int = 8192,
    tokenizer_fn: Callable[[str], int] | None = None,
) -> tuple[int, bytes, str]:
    """Send with bounded context retry on overflow, NEVER auto-retrying state-changing tools."""
    cur_limit, scale = int(limit), 1.0
    max_attempts = 1 if payload_contains_mutating_tool_call(payload) else 4
    for _ in range(max_attempts):
        try:
            request = fit_request(payload, cur_limit, scale, tokenizer_fn=tokenizer_fn)
        except ContextBudgetError as exc:
            return (
                400,
                json.dumps({"error": {"type": "solomon_context_budget", "message": str(exc)}}).encode(),
                "application/json",
            )
        result = await send(request, selected)
        reported = overflow_limit(result[0], result[1])
        if reported is None:
            return result
        cur_limit = min(cur_limit, reported)
        scale *= 0.72
    return (
        400,
        json.dumps(
            {
                "error": {
                    "type": "solomon_context_budget",
                    "message": "The backend still reports context overflow after bounded retries. Start a shorter request; the original conversation is preserved.",
                }
            }
        ).encode(),
        "application/json",
    )
