"""Automatic P0 Context-Budget Recovery & Context Management for SolomonPrime.

Implements end-to-end automatic context management so operators never have to manually
shorten ordinary engineering instructions while preserving exact user intent, approval
arguments, and security policies without silent truncation:

  1. Dynamic tool schema selection (catalog stays outside active context).
  2. Lazy skill loading (externalizes verbose inline Markdown skill blocks on demand).
  3. Persistent task instructions outside the context window (local-SSD SQLite WAL only; never SMB).
  4. Selective memory retrieval (scores by lexical overlap + provenance, scales to headroom).
  5. Conversation summarization (deterministic local extractive summary of older turns).
  6. Paginated tool results (`ToolResultStore` + `solomon_read_tool_result` pagination tool).
  7. Reserved response capacity (adaptive output budget + strict safety margin).
  8. Safe oversized instruction ingestion (verbatim persistence + section index + preserved
     policies/approval arguments + `solomon_read_instruction` tool; never silently truncates).
  9. Sanitized context utilization telemetry recorded into TED (`ContextTelemetryStore`).
"""

from __future__ import annotations

import copy
import hashlib
import json
import os
import re
import sqlite3
import time
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

from .context_budget import (
    ContextBudgetError,
    MUTATING_TOOL_NAMES,
    SKILL_TO_REGISTERED_TOOL,
    coalesce_system_messages,
    deduplicate_tools,
    estimate_tokens,
    fit_request,
    measure_payload_breakdown,
    select_adaptive_output_budget,
    select_relevant_tools,
    tool_name,
)
from .context_telemetry import ContextTelemetryStore

_SMB_PATH_RE = re.compile(r"(^//|^smb://|/mnt/smb|/mnt/cifs|/media/smb)", re.I)

_APPROVAL_LINE_RE = re.compile(
    r"\b(approv(?:al|ed|e)|--approve-[a-z0-9_-]+|confirmed\s*[:=]\s*true|owner\s+approval|"
    r"explicit\s+approval|lease-[a-z0-9]+|ckpt-[a-z0-9]+|issue\s*#\d+|#\d+\b|commit\s+[0-9a-f]{7,40})\b",
    re.I,
)
_POLICY_LINE_RE = re.compile(
    r"\b(never\s+(?:truncate|bypass|promote|delete|overwrite|force|execute|publish|modify)|"
    r"do\s+not\s+(?:promote|restart|modify|delete|replay|truncate|substitute|publish|touch)|"
    r"must\s+not\b|no\s+production\s+promotion|read-?only|fail[- ]closed|preserve\b)\b",
    re.I,
)
_SKILL_BLOCK_RE = re.compile(
    r"(?ms)(?:^|\n)(?:#{1,4}\s*(?:Skill\b|solomon-(?:health|gpu|hardware|cost|improvement|knowledge|orchestration|calendar)\b)[^\n]*\n"
    r"(?:(?!\n\n(?:Authoritative system time:|Relevant retrieved memory|Context budget|Lazy skill index|\[Conversation Summary:|#{1,4}\s)).)*|"
    r"<skill\b[^>]*>.*?</skill>|"
    r"Skill\s+doc(?:umentation)?\s*[:\-][^\n]*(?:\n(?![\n#]).*)*)",
)
_HEADING_RE = re.compile(r"(?m)^(#{1,6}\s+.+|\d+\.\s+[A-Z].+)$")

SOLOMON_READ_INSTRUCTION_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "solomon_read_instruction",
        "description": (
            "Read a verbatim section or search within a persistent or oversized operator instruction "
            "stored outside the active context window by instruction_ref."
        ),
        "parameters": {
            "type": "object",
            "additionalProperties": False,
            "required": ["instruction_ref"],
            "properties": {
                "instruction_ref": {"type": "string", "description": "Reference ID (e.g. inst-xxxxxxxxxxxx)."},
                "section_index": {"type": "integer", "minimum": 0, "maximum": 500, "description": "0-based section index."},
                "query": {"type": "string", "description": "Optional keyword query to locate matching sections."},
                "max_chars": {"type": "integer", "minimum": 200, "maximum": 4000, "description": "Max excerpt chars (default 2400)."},
            },
        },
    },
}

SOLOMON_READ_TOOL_RESULT_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "solomon_read_tool_result",
        "description": (
            "Retrieve a paginated slice or projected fields of a full structured tool result "
            "stored outside active context by result_ref."
        ),
        "parameters": {
            "type": "object",
            "additionalProperties": False,
            "required": ["result_ref"],
            "properties": {
                "result_ref": {"type": "string", "description": "Reference ID (e.g. tref-xxxxxxxxxxxx)."},
                "page": {"type": "integer", "minimum": 1, "maximum": 200},
                "page_size": {"type": "integer", "minimum": 1, "maximum": 50},
                "fields": {"type": "array", "items": {"type": "string"}},
            },
        },
    },
}


def _split_into_sections(text: str, *, max_section_chars: int = 1800) -> list[dict[str, Any]]:
    """Split text into verbatim, lossless indexed sections (preserving 100% of characters)."""
    raw = str(text or "")
    if not raw:
        return []

    spans: list[tuple[int, int, str]] = []
    matches = list(_HEADING_RE.finditer(raw))
    if len(matches) >= 2:
        if matches[0].start() > 0:
            spans.append((0, matches[0].start(), "Preamble"))
        for idx, m in enumerate(matches):
            start = m.start()
            end = matches[idx + 1].start() if idx + 1 < len(matches) else len(raw)
            title = m.group(1).strip().lstrip("#").strip()[:90]
            spans.append((start, end, title or f"Section {idx + 1}"))
    else:
        spans.append((0, len(raw), "Directive"))

    sections: list[dict[str, Any]] = []
    for start, end, title in spans:
        chunk = raw[start:end]
        if len(chunk) <= max_section_chars:
            sections.append(
                {
                    "index": len(sections),
                    "title": title,
                    "start": start,
                    "end": end,
                    "chars": len(chunk),
                    "tokens": estimate_tokens(chunk),
                    "preview": " ".join(chunk.strip().splitlines()[:2])[:140],
                    "text": chunk,
                }
            )
            continue
        # Sub-chunk large sections cleanly on newline boundaries without dropping a single byte
        pos = 0
        part = 1
        while pos < len(chunk):
            nxt = min(len(chunk), pos + max_section_chars)
            if nxt < len(chunk):
                nl = chunk.rfind("\n", pos + max_section_chars // 2, nxt)
                if nl != -1 and nl > pos:
                    nxt = nl + 1
            sub = chunk[pos:nxt]
            sections.append(
                {
                    "index": len(sections),
                    "title": f"{title} (part {part})",
                    "start": start + pos,
                    "end": start + nxt,
                    "chars": len(sub),
                    "tokens": estimate_tokens(sub),
                    "preview": " ".join(sub.strip().splitlines()[:2])[:140],
                    "text": sub,
                }
            )
            pos = nxt
            part += 1
    return sections


def extract_preserved_constraints(text: str, *, max_lines: int = 12, max_chars: int = 1400) -> dict[str, list[str]]:
    """Extract verbatim security policy & approval-argument lines so they are never lost."""
    policies: list[str] = []
    approvals: list[str] = []
    seen_p: set[str] = set()
    seen_a: set[str] = set()
    budget = 0

    for raw_ln in str(text or "").splitlines():
        ln = raw_ln.strip()
        if not ln or len(ln) < 6:
            continue
        clipped = ln[:220]
        if _POLICY_LINE_RE.search(ln) and clipped not in seen_p and len(policies) < max_lines:
            if budget + len(clipped) <= max_chars:
                seen_p.add(clipped)
                policies.append(clipped)
                budget += len(clipped)
        if _APPROVAL_LINE_RE.search(ln) and clipped not in seen_a and len(approvals) < max_lines:
            if budget + len(clipped) <= max_chars:
                seen_a.add(clipped)
                approvals.append(clipped)
                budget += len(clipped)
    return {"policies": policies, "approvals": approvals}


class PersistentInstructionStore:
    """Local-SSD SQLite WAL store for persistent task instructions & oversized directives."""

    def __init__(self, db_path: str | Path) -> None:
        p_str = str(db_path)
        if _SMB_PATH_RE.search(p_str):
            raise ValueError(f"PersistentInstructionStore must reside on local SSD, not SMB: {p_str}")
        self.path = Path(db_path)
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(str(self.path), timeout=15.0)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA journal_mode=WAL;")
        con.execute("PRAGMA synchronous=NORMAL;")
        con.execute("PRAGMA busy_timeout=5000;")
        return con

    def _init_db(self) -> None:
        with closing(self._connect()) as db, db:
            db.execute(
                """
                CREATE TABLE IF NOT EXISTS task_instructions (
                    instruction_ref TEXT PRIMARY KEY,
                    principal TEXT NOT NULL,
                    conversation_key TEXT NOT NULL DEFAULT '',
                    kind TEXT NOT NULL DEFAULT 'operator_directive',
                    title TEXT NOT NULL DEFAULT '',
                    sha256 TEXT NOT NULL,
                    total_chars INTEGER NOT NULL,
                    total_tokens INTEGER NOT NULL,
                    section_count INTEGER NOT NULL,
                    sections_json TEXT NOT NULL,
                    constraints_json TEXT NOT NULL,
                    full_text TEXT NOT NULL,
                    created_at_utc TEXT NOT NULL
                )
                """
            )
            db.execute(
                "CREATE INDEX IF NOT EXISTS idx_task_instructions_principal ON task_instructions(principal, created_at_utc)"
            )
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    def store_instruction(
        self,
        text: str,
        *,
        principal: str,
        conversation_key: str = "",
        kind: str = "operator_directive",
        title: str = "",
        now: float | None = None,
    ) -> dict[str, Any]:
        raw = str(text or "")
        digest = hashlib.sha256(f"{principal}|{raw}".encode("utf-8")).hexdigest()
        ref = f"inst-{digest[:12]}"
        ts_utc = datetime.fromtimestamp(time.time() if now is None else float(now), tz=timezone.utc).strftime(
            "%Y-%m-%dT%H:%M:%SZ"
        )
        sections = _split_into_sections(raw)
        section_index = [
            {k: v for k, v in s.items() if k != "text"}
            for s in sections
        ]
        constraints = extract_preserved_constraints(raw)
        total_tokens = estimate_tokens(raw)
        first_line = next((ln.strip() for ln in raw.splitlines() if ln.strip()), "")[:90]
        resolved_title = (title or first_line or "Operator Directive").strip()

        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT OR IGNORE INTO task_instructions(
                    instruction_ref, principal, conversation_key, kind, title,
                    sha256, total_chars, total_tokens, section_count,
                    sections_json, constraints_json, full_text, created_at_utc
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    ref,
                    principal,
                    conversation_key,
                    kind,
                    resolved_title,
                    digest,
                    len(raw),
                    total_tokens,
                    len(sections),
                    json.dumps(section_index, ensure_ascii=False, separators=(",", ":")),
                    json.dumps(constraints, ensure_ascii=False, separators=(",", ":")),
                    raw,
                    ts_utc,
                ),
            )
        return {
            "instruction_ref": ref,
            "principal": principal,
            "conversation_key": conversation_key,
            "kind": kind,
            "title": resolved_title,
            "sha256": digest,
            "total_chars": len(raw),
            "total_tokens": total_tokens,
            "section_count": len(sections),
            "sections": section_index,
            "constraints": constraints,
            "created_at_utc": ts_utc,
        }

    def get_instruction(self, instruction_ref: str, *, principal: str | None = None) -> dict[str, Any] | None:
        ref = str(instruction_ref or "").strip()
        if not ref:
            return None
        with closing(self._connect()) as db:
            row = db.execute("SELECT * FROM task_instructions WHERE instruction_ref=?", (ref,)).fetchone()
        if row is None:
            return None
        if principal is not None and row["principal"] != principal:
            raise PermissionError(f"Actor '{principal}' is not authorized to access instruction '{ref}'")
        return {
            "instruction_ref": row["instruction_ref"],
            "principal": row["principal"],
            "conversation_key": row["conversation_key"],
            "kind": row["kind"],
            "title": row["title"],
            "sha256": row["sha256"],
            "total_chars": int(row["total_chars"]),
            "total_tokens": int(row["total_tokens"]),
            "section_count": int(row["section_count"]),
            "sections": json.loads(row["sections_json"]),
            "constraints": json.loads(row["constraints_json"]),
            "full_text": row["full_text"],
            "created_at_utc": row["created_at_utc"],
        }

    def read_section(
        self,
        instruction_ref: str,
        *,
        principal: str | None = None,
        section_index: int = 0,
        query: str = "",
        max_chars: int = 2400,
    ) -> dict[str, Any]:
        rec = self.get_instruction(instruction_ref, principal=principal)
        if rec is None:
            return {"ok": False, "error": "instruction_not_found", "instruction_ref": instruction_ref}
        full_text = rec["full_text"]
        sections = rec["sections"]
        cap = max(200, min(4000, int(max_chars)))

        q = str(query or "").strip().lower()
        if q:
            terms = [t for t in re.findall(r"[a-z0-9_-]{3,}", q)]
            scored: list[tuple[int, dict[str, Any]]] = []
            for s in sections:
                seg = full_text[s["start"] : s["end"]]
                low = seg.lower()
                hits = sum(1 for t in terms if t in low) if terms else (1 if q in low else 0)
                if hits > 0:
                    scored.append((hits, s))
            scored.sort(key=lambda x: (-x[0], x[1]["index"]))
            if not scored:
                return {
                    "ok": True,
                    "instruction_ref": rec["instruction_ref"],
                    "query": query,
                    "matches": [],
                    "total_sections": len(sections),
                }
            matches = []
            remaining = cap
            for _hits, s in scored[:4]:
                seg = full_text[s["start"] : s["end"]]
                excerpt = seg[:remaining]
                remaining = max(0, remaining - len(excerpt))
                matches.append({"section_index": s["index"], "title": s["title"], "text": excerpt})
                if remaining < 120:
                    break
            return {
                "ok": True,
                "instruction_ref": rec["instruction_ref"],
                "sha256": rec["sha256"],
                "query": query,
                "total_sections": len(sections),
                "matches": matches,
            }

        idx = max(0, min(int(section_index), max(0, len(sections) - 1)))
        if not sections:
            return {"ok": True, "instruction_ref": rec["instruction_ref"], "section_index": 0, "text": "", "total_sections": 0}
        s = sections[idx]
        seg = full_text[s["start"] : s["end"]]
        return {
            "ok": True,
            "instruction_ref": rec["instruction_ref"],
            "sha256": rec["sha256"],
            "section_index": idx,
            "total_sections": len(sections),
            "title": s["title"],
            "has_more": (idx + 1) < len(sections),
            "text": seg[:cap],
        }


def externalize_lazy_skills(
    system_text: str,
    user_text: str,
    *,
    registered_tools: set[str] | None = None,
) -> tuple[str, dict[str, Any]]:
    """Strip eager verbose skill documentation blocks unless actively referenced; leave compact index."""
    raw = str(system_text or "")
    low_user = str(user_text or "").lower()
    externalized: list[str] = []

    def _repl(match: re.Match[str]) -> str:
        block = match.group(0)
        # Never strip short blocks or blocks containing security policies
        if len(block) < 260 or _POLICY_LINE_RE.search(block):
            return block
        # Keep block if user explicitly asks for this skill's name
        low_block = block.lower()
        for sid in SKILL_TO_REGISTERED_TOOL:
            if sid in low_block and sid in low_user:
                return block
        first = next((ln.strip() for ln in block.splitlines() if ln.strip()), "skill")[:60]
        externalized.append(first)
        return ""

    cleaned = _SKILL_BLOCK_RE.sub(_repl, raw)
    # Also strip repeated verbose "Skill doc excerpt ..." padding if present
    cleaned = re.sub(r"(?:Skill doc excerpt\s+){8,}", "[lazy skill documentation externalized] ", cleaned)
    cleaned = re.sub(r"\n{3,}", "\n\n", cleaned).strip()

    if externalized or len(cleaned) < len(raw):
        reg = registered_tools or set(SKILL_TO_REGISTERED_TOOL.values())
        idx_pairs = [
            f"{sid}->{tname}"
            for sid, tname in sorted(SKILL_TO_REGISTERED_TOOL.items())
            if tname in reg
        ]
        if idx_pairs and "Lazy skill index:" not in cleaned:
            cleaned = f"{cleaned}\n\nLazy skill index (load via declared tools): {', '.join(idx_pairs)}."

    return cleaned, {
        "skills_externalized_count": len(externalized) + (1 if len(cleaned) < len(raw) and not externalized else 0),
        "saved_chars": max(0, len(raw) - len(cleaned)),
    }


def select_memory_for_budget(
    system_text: str,
    user_text: str,
    *,
    max_memory_chars: int = 900,
) -> tuple[str, dict[str, Any]]:
    """Selectively retain highest-relevance memory/knowledge lines within a dynamic char budget."""
    marker = "Relevant retrieved memory (use only when pertinent; provenance is preserved in the memory store):"
    if marker not in system_text:
        return system_text, {"memory_total_lines": 0, "memory_selected_lines": 0, "memory_omitted_lines": 0}

    head, tail = system_text.split(marker, 1)
    # Stop memory section at double newline if additional system instructions follow it
    if "\n\n" in tail:
        mem_part, rest = tail.split("\n\n", 1)
        rest = "\n\n" + rest
    else:
        mem_part, rest = tail, ""

    lines = [ln.strip() for ln in mem_part.splitlines() if ln.strip()]
    if not lines:
        return system_text, {"memory_total_lines": 0, "memory_selected_lines": 0, "memory_omitted_lines": 0}

    if max_memory_chars <= 0:
        rebuilt = (head.rstrip() + "\n" + rest.lstrip()).strip()
        return rebuilt, {
            "memory_total_lines": len(lines),
            "memory_selected_lines": 0,
            "memory_omitted_lines": len(lines),
        }

    terms = {
        t.lower()
        for t in re.findall(r"[A-Za-z0-9_-]{4,}", str(user_text or ""))
        if t.lower() not in {"this", "that", "with", "from", "what", "when", "where", "your", "have", "will", "should"}
    }

    scored: list[tuple[int, int, str]] = []
    for idx, ln in enumerate(lines):
        low = ln.lower()
        overlap = sum(1 for t in terms if t in low) if terms else 0
        prov_bonus = 2 if "[approved-knowledge/" in low else 0
        scored.append((overlap * 3 + prov_bonus, -idx, ln))
    scored.sort(reverse=True)

    chosen: list[str] = []
    used = 0
    for _score, _neg_idx, ln in scored:
        add_len = len(ln) + 1
        if used + add_len <= max_memory_chars:
            chosen.append(ln)
            used += add_len
        elif not chosen and max_memory_chars >= 120:
            chosen.append(ln[: max_memory_chars - 3] + "...")
            used = max_memory_chars
            break

    omitted = max(0, len(lines) - len(chosen))
    mem_block = "\n".join(chosen)
    if omitted:
        mem_block += f"\n[{omitted} lower-relevance memory entries omitted for context budget]"
    rebuilt = f"{head.rstrip()}\n\n{marker}\n{mem_block}{rest}".strip()
    return rebuilt, {
        "memory_total_lines": len(lines),
        "memory_selected_lines": len(chosen),
        "memory_omitted_lines": omitted,
    }


def summarize_evicted_turns(evicted: list[dict[str, Any]], *, max_chars: int = 1200) -> str:
    """Create a deterministic, local extractive summary of older evicted turns (zero fabrication)."""
    user_topics: list[str] = []
    decisions: list[str] = []
    tool_refs: list[str] = []
    user_turns = 0
    asst_turns = 0

    for m in evicted:
        if not isinstance(m, dict):
            continue
        role = m.get("role")
        content = str(m.get("content") or "").strip()
        if role == "user" and content:
            user_turns += 1
            first = " ".join(content.splitlines()[:2])[:140]
            user_topics.append(first)
            for ln in content.splitlines():
                s = ln.strip()
                if s and (_APPROVAL_LINE_RE.search(s) or _POLICY_LINE_RE.search(s)):
                    decisions.append(s[:160])
        elif role == "assistant" and content:
            asst_turns += 1
            for ln in content.splitlines():
                s = ln.strip()
                if s and _APPROVAL_LINE_RE.search(s):
                    decisions.append(s[:140])
        elif role == "tool" and content:
            try:
                obj = json.loads(content)
                if isinstance(obj, dict) and obj.get("result_ref"):
                    tool_refs.append(f"{m.get('name') or obj.get('tool')}:{obj['result_ref']}")
            except Exception:
                pass

    parts = [f"[Conversation Summary: {user_turns} earlier user turn(s) and {asst_turns} assistant turn(s) compacted]"]
    if user_topics:
        parts.append("Prior topics: " + " | ".join(user_topics[:5]))
    if decisions:
        dedup_dec = list(dict.fromkeys(decisions))[:4]
        parts.append("Preserved constraints/approvals: " + " ; ".join(dedup_dec))
    if tool_refs:
        dedup_refs = list(dict.fromkeys(tool_refs))[:6]
        parts.append("Prior tool result_refs: " + ", ".join(dedup_refs))
    summary = "\n".join(parts)
    if len(summary) > max_chars:
        summary = summary[: max_chars - 3].rsplit(" ", 1)[0] + "..."
    return summary


class AutomaticContextManager:
    """Orchestrates automatic context-budget recovery, persistent instructions & TED telemetry."""

    def __init__(
        self,
        *,
        state_dir: str | Path,
        telemetry_store: ContextTelemetryStore | None = None,
        instruction_store: PersistentInstructionStore | None = None,
    ) -> None:
        self.state_dir = Path(state_dir)
        self.instruction_store = instruction_store or PersistentInstructionStore(
            self.state_dir / "task-instructions.db"
        )
        self.telemetry_store = telemetry_store or ContextTelemetryStore(
            self.state_dir / "context-telemetry.db"
        )

    def prepare_request(
        self,
        payload: dict[str, Any],
        *,
        actor: str,
        limit: int = 8192,
        mode: str | None = None,
        conversation_key: str = "",
        registered_tools: set[str] | None = None,
        tokenizer_fn: Callable[[str], int] | None = None,
        allow_oversized_ingestion: bool = True,
    ) -> tuple[dict[str, Any], dict[str, Any]]:
        """Automatically recover context budget while preserving exact intent, policies & approvals."""
        p = copy.deepcopy(payload)
        raw_messages = list(p.get("messages") or [])
        if not isinstance(raw_messages, list):
            raise ContextBudgetError("messages must be a list")

        last_user_idx = -1
        last_user_text = ""
        for idx in range(len(raw_messages) - 1, -1, -1):
            m = raw_messages[idx]
            if isinstance(m, dict) and m.get("role") == "user" and isinstance(m.get("content"), str):
                last_user_idx = idx
                last_user_text = m["content"]
                break

        # 1. Coalesce multiple system messages + lazy skill externalization
        messages = coalesce_system_messages(raw_messages, max_controller_memory_chars=4000)
        lazy_meta = {"skills_externalized_count": 0, "saved_chars": 0}
        if messages and messages[0].get("role") == "system":
            sys_clean, lazy_meta = externalize_lazy_skills(
                str(messages[0].get("content") or ""),
                last_user_text,
                registered_tools=registered_tools,
            )
            messages[0] = {**messages[0], "content": sys_clean}

        # 2. Dynamic tool schema selection (catalog outside active context)
        raw_tools = p.get("tools")
        if isinstance(raw_tools, list) and raw_tools:
            deduped = deduplicate_tools(raw_tools)
            if len(deduped) > 6:
                p["tools"] = select_relevant_tools(last_user_text, deduped, messages=messages, max_tools=6)
            else:
                p["tools"] = deduped
            if not p["tools"]:
                p.pop("tools", None)
                p.pop("tool_choice", None)

        # 3. Calculate reserved response capacity & prompt budget
        safety_margin = 512
        pre_budget = select_adaptive_output_budget(p, limit=limit, prompt_tokens=0, safety_margin=safety_margin, mode=mode)
        min_output_reserve = min(pre_budget["target"], 1024 if limit >= 4096 else 256)
        prompt_budget = max(256, int(limit) - min_output_reserve - safety_margin)

        # 4. Dynamic selective memory retrieval scaled to remaining headroom
        user_tokens = estimate_tokens(last_user_text, tokenizer_fn=tokenizer_fn)
        mem_char_cap = 900 if user_tokens < (prompt_budget * 0.45) else (360 if user_tokens < (prompt_budget * 0.70) else 0)
        mem_meta = {"memory_total_lines": 0, "memory_selected_lines": 0, "memory_omitted_lines": 0}
        if messages and messages[0].get("role") == "system":
            sys_mem, mem_meta = select_memory_for_budget(
                str(messages[0].get("content") or ""),
                last_user_text,
                max_memory_chars=mem_char_cap,
            )
            messages[0] = {**messages[0], "content": sys_mem}

        def _cur_tokens(msgs: list[dict[str, Any]], tools_list: list[dict[str, Any]] | None) -> int:
            return estimate_tokens(
                {"messages": msgs, "tools": tools_list or [], "tool_choice": p.get("tool_choice")},
                tokenizer_fn=tokenizer_fn,
            )

        # 5. Deterministic conversation summarization of older turns if history pushes over budget
        evicted_messages: list[dict[str, Any]] = []
        turns_summarized = 0
        while _cur_tokens(messages, p.get("tools")) > prompt_budget:
            user_indices = [i for i, m in enumerate(messages) if isinstance(m, dict) and m.get("role") == "user"]
            if len(user_indices) < 2:
                break
            start, end = user_indices[0], user_indices[1]
            chunk = messages[start:end]
            kept_sys = [m for m in chunk if isinstance(m, dict) and m.get("role") in ("system", "developer")]
            evicted_messages.extend(m for m in chunk if m not in kept_sys)
            messages[start:end] = kept_sys
            turns_summarized += 1

        if evicted_messages:
            summary_block = summarize_evicted_turns(evicted_messages, max_chars=900)
            insert_at = 1 if (messages and messages[0].get("role") == "system") else 0
            # Keep summary as a leading user context note (single messages[0] invariant for Qwen3.5 Jinja!)
            if messages and messages[0].get("role") == "system":
                messages[0] = {
                    **messages[0],
                    "content": f"{messages[0]['content']}\n\n{summary_block}",
                }
            else:
                messages.insert(insert_at, {"role": "system", "content": summary_block})

        # 6. Check if tool result messages need pagination notice + tool binding
        has_paginated_ref = False
        for m in messages:
            if isinstance(m, dict) and m.get("role") == "tool" and "tref-" in str(m.get("content") or ""):
                has_paginated_ref = True
                break
        if has_paginated_ref:
            cur_tools = list(p.get("tools") or [])
            if not any(tool_name(t) == "solomon_read_tool_result" for t in cur_tools):
                cur_tools.append(SOLOMON_READ_TOOL_RESULT_SCHEMA)
                p["tools"] = cur_tools
                p.setdefault("tool_choice", "auto")

        # 7. Safe oversized instruction ingestion if the latest directive STILL exceeds prompt budget!
        oversized_ref = ""
        oversized_sections = 0
        oversized_original_tokens = 0
        if allow_oversized_ingestion and _cur_tokens(messages, p.get("tools")) > prompt_budget:
            # Find latest user message in compacted `messages`
            cur_last_user_idx = -1
            for idx in range(len(messages) - 1, -1, -1):
                if isinstance(messages[idx], dict) and messages[idx].get("role") == "user":
                    cur_last_user_idx = idx
                    break
            if cur_last_user_idx != -1:
                full_directive = str(messages[cur_last_user_idx].get("content") or "")
                oversized_original_tokens = estimate_tokens(full_directive, tokenizer_fn=tokenizer_fn)
                if oversized_original_tokens > max(300, int(prompt_budget * 0.4)):
                    stored = self.instruction_store.store_instruction(
                        full_directive,
                        principal=actor,
                        conversation_key=conversation_key,
                        kind="oversized_operator_directive",
                    )
                    oversized_ref = stored["instruction_ref"]
                    oversized_sections = stored["section_count"]
                    constraints = stored["constraints"]

                    outline_lines = [
                        f"  [{s['index']}] {s['title']} ({s['tokens']} tok): {s['preview']}"
                        for s in stored["sections"][:18]
                    ]
                    if len(stored["sections"]) > 18:
                        outline_lines.append(f"  ... (+{len(stored['sections']) - 18} more sections available via solomon_read_instruction)")

                    preserved_parts = [
                        f"[SAFE OVERSIZED INSTRUCTION INGESTED — NOT TRUNCATED]",
                        f"instruction_ref: {oversized_ref} | sha256: {stored['sha256'][:16]} | "
                        f"total_chars: {stored['total_chars']} | total_tokens: {stored['total_tokens']} | sections: {oversized_sections}",
                        "The complete verbatim operator directive is persisted safely on local SSD outside active context. "
                        "Use solomon_read_instruction(instruction_ref, section_index=...) to inspect any section verbatim.",
                    ]
                    if constraints["policies"]:
                        preserved_parts.append(
                            "VERBATIM SECURITY POLICIES PRESERVED:\n"
                            + "\n".join(f"- {ln}" for ln in constraints["policies"])
                        )
                    if constraints["approvals"]:
                        preserved_parts.append(
                            "VERBATIM APPROVAL ARGUMENTS & REFERENCES PRESERVED:\n"
                            + "\n".join(f"- {ln}" for ln in constraints["approvals"])
                        )
                    # Include opening intent + closing directive verbatim (up to safe headroom)
                    opening = full_directive[:900].strip()
                    closing_txt = full_directive[-500:].strip() if len(full_directive) > 1500 else ""
                    preserved_parts.append("OPENING INTENT (VERBATIM):\n" + opening)
                    if closing_txt:
                        preserved_parts.append("CLOSING DIRECTIVE (VERBATIM):\n" + closing_txt)
                    preserved_parts.append("SECTION INDEX:\n" + "\n".join(outline_lines))

                    messages[cur_last_user_idx] = {
                        **messages[cur_last_user_idx],
                        "content": "\n\n".join(preserved_parts),
                    }
                    # Bind solomon_read_instruction into tools[] so the model can fetch sections verbatim!
                    cur_tools = list(p.get("tools") or [])
                    if not any(tool_name(t) == "solomon_read_instruction" for t in cur_tools):
                        cur_tools.insert(0, SOLOMON_READ_INSTRUCTION_SCHEMA)
                    # Keep tool set compact under tight budget
                    ro_tools = [t for t in cur_tools if tool_name(t) not in MUTATING_TOOL_NAMES]
                    p["tools"] = (ro_tools or cur_tools)[:5]
                    p["tool_choice"] = "auto"

        # 8. Final strict fit_request verification (preserves ContextBudgetError if irreducible core exceeds limit!)
        p["messages"] = messages
        fitted = fit_request(p, limit=limit, tokenizer_fn=tokenizer_fn, max_tools=6, mode=mode)
        bd = measure_payload_breakdown(fitted, tokenizer_fn=tokenizer_fn)
        reserved_output = int(fitted.get("max_completion_tokens") or fitted.get("max_tokens") or 0)
        utilization_pct = round(100.0 * (bd["total_tokens"] + reserved_output) / max(1, int(limit)), 2)

        meta = {
            "context_capacity": int(limit),
            "reserved_output_tokens": reserved_output,
            "safety_margin_tokens": safety_margin,
            "prompt_tokens_estimated": bd["total_tokens"],
            "utilization_pct": utilization_pct,
            "compaction_applied": bool(
                turns_summarized
                or lazy_meta["skills_externalized_count"]
                or mem_meta["memory_omitted_lines"]
                or oversized_ref
            ),
            "history_turns_summarized": turns_summarized,
            "skills_externalized_count": lazy_meta["skills_externalized_count"],
            "skills_saved_chars": lazy_meta["saved_chars"],
            "memory_total_lines": mem_meta["memory_total_lines"],
            "memory_selected_lines": mem_meta["memory_selected_lines"],
            "memory_omitted_lines": mem_meta["memory_omitted_lines"],
            "oversized_instruction_ingested": bool(oversized_ref),
            "oversized_instruction_ref": oversized_ref,
            "oversized_instruction_sections": oversized_sections,
            "oversized_original_tokens": oversized_original_tokens,
            "tool_schema_count": bd["tool_schema_count"],
            "tool_schema_names": bd["tool_schema_names"],
            "breakdown": bd,
        }
        return fitted, meta

    def record_turn_telemetry(
        self,
        *,
        surface: str = "open_webui",
        model_id: str = "solomonprime",
        context_meta: dict[str, Any] | None = None,
        context_capacity: int = 8192,
        output_tokens: int = 0,
        context_rejected: bool = False,
        tool_exec_success: bool = True,
        inference_latency_ms: float = 0.0,
        cache_hit: bool = False,
    ) -> int:
        """Persist strictly sanitized context utilization telemetry to TED (`ContextTelemetryStore`)."""
        cm = context_meta or {}
        bd = cm.get("breakdown") if isinstance(cm.get("breakdown"), dict) else {}
        hist_tokens = max(
            0,
            int(bd.get("total_tokens") or 0)
            - int(bd.get("system_tokens") or 0)
            - int(bd.get("current_user_tokens") or 0)
            - int(bd.get("tool_schema_tokens") or 0),
        )
        return self.telemetry_store.record_event(
            {
                "surface": surface,
                "model_id": model_id,
                "input_tokens_system": int(bd.get("system_tokens") or 0),
                "input_tokens_history": hist_tokens,
                "input_tokens_memory": int(cm.get("memory_selected_lines") or 0) * 20,
                "input_tokens_knowledge": 0,
                "input_tokens_tool_schemas": int(bd.get("tool_schema_tokens") or 0),
                "input_tokens_tool_results": int(bd.get("tool_result_bytes") or 0) // 4,
                "input_tokens_user": int(bd.get("current_user_tokens") or 0),
                "output_tokens": int(output_tokens or 0),
                "context_capacity": int(cm.get("context_capacity") or context_capacity),
                "context_rejected": bool(context_rejected),
                "cache_hit": bool(cache_hit),
                "memory_hits": int(cm.get("memory_selected_lines") or 0),
                "tool_selected_count": int(cm.get("tool_schema_count") or 0),
                "tool_exec_success": bool(tool_exec_success),
                "inference_latency_ms": round(float(inference_latency_ms), 2),
                "provider_cost_usd": 0.0,
            }
        )
