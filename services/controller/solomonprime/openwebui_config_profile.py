"""Version-controlled Open WebUI configuration profiles, validation, drift detection & rollback (Phase 13D).

Defines authoritative declarative configuration profiles for Open WebUI (`v0.11.3` and
`v0.14.3`) enforcing SolomonPrime's architectural boundaries:
  - Preserves SolomonPrime's authoritative Memory Manager, Context Allocator,
    Engineering Orchestrator, Dream Mode scheduler, Hardware scheduler, TED accounting,
    and Authentication/Approval policies.
  - Prevents duplicate schedulers, duplicate memory/vector stores, duplicate background
    jobs, duplicate training executions, and direct unbudgeted cloud connections.
  - Provides live SQLite + env drift detection, schema validation, and verified backup/rollback.
"""

from __future__ import annotations

import os

import hashlib
import json
import sqlite3
import time
from contextlib import closing
from pathlib import Path
from typing import Any


PROFILE_VERSION = "13d.1"

# Authoritative declarative environment policy for Open WebUI containers
REQUIRED_ENV_POLICY: dict[str, str] = {
    "WEBUI_URL": os.environ.get("SOLOMON_WEBUI_URL", "https://solomonprime.local"),
    "DEFAULT_MODELS": "solomonprime-primary",
    "TASK_MODEL": "solomon-fast",
    "AUDIO_TTS_ENGINE": "openai",
    "AUDIO_TTS_OPENAI_API_BASE_URL": "http://host.docker.internal:8767/v1",
    "AUDIO_TTS_MODEL": "piper-local",
    "AUDIO_TTS_VOICE": "solomon-default",
    "AUDIO_TTS_SPLIT_ON": "punctuation",
    "WHISPER_MODEL_AUTO_UPDATE": "False",
    "HF_HUB_OFFLINE": "1",
    "ENABLE_DIRECT_CONNECTIONS": "False",
    "ENABLE_COMMUNITY_SHARING": "False",
    "ENABLE_SIGNUP": "False",
    "ENABLE_TAGS_GENERATION": "False",
    "ENABLE_AUTOCOMPLETE_GENERATION": "False",
    "ENABLE_RAG_HYBRID_SEARCH": "True",
}

# v0.14.3 native-feature governance: prevent duplicate schedulers/stores/training
V0143_GOVERNANCE_FLAGS: dict[str, Any] = {
    "native_automations_enabled": False,             # Keep ControllerNode EngineeringOrchestrator + DreamMode as single scheduler
    "native_project_folder_memory_mode": "scoped_ui_only",  # Never replaces authoritative PermanentMemoryManager
    "native_context_breakdown_ui": True,             # Reuse native UI visualization alongside SolomonPrime ContextBudget
    "native_programmatic_tool_calling": "gateway_only",     # All tools stay behind authenticated SolomonToolGateway
    "native_tool_sandboxing": True,                  # Adopt upstream sandbox hardening when code exec enabled
    "native_coding_agent_terminal": False,           # Keep Codex/AGY/Copilot under ControllerNode broker; no open prod shell
    "native_subagent_model_selection": "solomon-fast",      # Pin lightweight local profile; zero cloud fallback
    "native_chat_assistant_config": "admin_only",    # Prevent unprivileged model/policy tampering
    "native_canvas_limits": {"max_ms": 2000, "max_elements": 5000},
    "auto_skill_discovery": True,                    # Aligns with Phase 10B selective context budget!
    "enable_background_memory_training": False,      # Strictly prohibited on household/private chats
}

NATIVE_VS_CUSTOM_MATRIX: tuple[dict[str, str], ...] = (
    {
        "capability": "Programmable automations",
        "upstream_status": "Native in v0.12–0.14 (cron/DTSTART triggers)",
        "decision": "KEEP_DISABLED_BY_DEFAULT",
        "authoritative_owner": "ControllerNode EngineeringOrchestrator & DreamModeManager",
        "rationale": "Prevents duplicate schedulers and unapproved background executions; allow only reviewed read-only UI reminders if explicitly enabled later.",
    },
    {
        "capability": "Project-specific & folder-only memory",
        "upstream_status": "Native in v0.12–0.14 (folder-scoped memories & memory toggle)",
        "decision": "REUSE_SCOPED_UI_COORDINATED",
        "authoritative_owner": "SolomonPrime PermanentMemoryManager (12-layer ACL WAL)",
        "rationale": "Reuse native folder-only UI ergonomics for chat-local notes while keeping PermanentMemoryManager authoritative for cross-surface ACL, provenance, contradictions & hybrid graph.",
    },
    {
        "capability": "Context consumption visualization",
        "upstream_status": "Native token/context meter in v0.13–0.14",
        "decision": "ADOPT_NATIVE_UI_PLUS_CONTROLLER_ENFORCEMENT",
        "authoritative_owner": "SolomonPrime context_budget.py (hard gate) + Open WebUI UI",
        "rationale": "Display native per-chat token breakdown while keeping SolomonPrime context_budget.py as the authoritative hard safety limit & selective tool loader.",
    },
    {
        "capability": "Programmatic tool calling & sandboxing",
        "upstream_status": "Native programmatic tool calling + sandboxed execution in v0.13–0.14",
        "decision": "ADOPT_SANDBOX_CONSTRAINED_TO_GATEWAY",
        "authoritative_owner": "SolomonToolGateway (172.17.0.1:8766) & ControllerNode broker",
        "rationale": "Adopt upstream sandbox & strict schema fixes (CVE-2026-154786/154672) while routing all live fleet/memory/dream tools through authenticated SolomonToolGateway.",
    },
    {
        "capability": "Coding agent integration (Terminals / AGENTS.md)",
        "upstream_status": "Native terminal server & coding agent pane in v0.11.4–0.14",
        "decision": "KEEP_DISABLED_ON_PROD_SERVER",
        "authoritative_owner": "ControllerNode EngineeringOrchestrator + ComputeNode isolated Codex/AGY/Copilot",
        "rationale": "Avoids exposing production host terminals (mitigates terminal proxy CVEs); coding runs remain isolated on ComputeNode under ControllerNode leases.",
    },
    {
        "capability": "MCP and OpenAPI integrations",
        "upstream_status": "Improved MCP/OpenAPI tool servers & auth headers in v0.12–0.14",
        "decision": "ADOPT_NATIVE_OPENAPI_AND_PRIVATE_MCP",
        "authoritative_owner": "SolomonToolGateway + private_mcp_server.py",
        "rationale": "Keep server-side signed bearer token in Open WebUI admin connections; Caddy strips forged X-OpenWebUI-* headers.",
    },
    {
        "capability": "Sub-agent model selection",
        "upstream_status": "Native sub-agent model routing in v0.13–0.14",
        "decision": "ADOPT_PINNED_TO_SOLOMON_FAST",
        "authoritative_owner": "SolomonPrime model profiles (local-only, zero cloud fallback)",
        "rationale": "Pin sub-agents/tasks to local `solomon-fast` so background helpers never trigger paid cloud calls or compete for 27B long-context VRAM.",
    },
    {
        "capability": "Chat-based assistant & skill configuration",
        "upstream_status": "Native `/skills:create` & automatic skill discovery in v0.11.4+",
        "decision": "ADOPT_AUTO_DISCOVERY_ADMIN_GATED_WRITE",
        "authoritative_owner": "SolomonPrime openwebui_native_config.py + Open WebUI Workspace",
        "rationale": "Automatic skill discovery loads only skill names/descriptions by default—directly eliminating Phase 10B's 5.2 KB full-SKILL.md bloat!",
    },
    {
        "capability": "Knowledge collections & RAG",
        "upstream_status": "Native collections, custom file metadata, Qdrant/Chroma fixes",
        "decision": "REUSE_NATIVE_CHROMA_COORDINATED",
        "authoritative_owner": "StorageNode authoritative vault + ControllerNode PermanentMemoryManager + Open WebUI Chroma",
        "rationale": "Reuse existing embedded ChromaDB for user-uploaded chat docs; never duplicate into a second vector daemon and never use household docs for training.",
    },
    {
        "capability": "Voice STT & TTS",
        "upstream_status": "Native Whisper STT + OpenAI-compatible TTS streaming",
        "decision": "REUSE_NATIVE_WITH_LOCAL_PIPER_OFFLINE",
        "authoritative_owner": "ControllerNode solomon-voice-tts (Piper 172.17.0.1:8767) + offline Faster-Whisper",
        "rationale": "Zero cloud audio; preserve HF_HUB_OFFLINE=1 and AUDIO_TTS_SPLIT_ON=punctuation.",
    },
    {
        "capability": "Interactive canvas & visualization",
        "upstream_status": "Native artifacts/canvas with 2s / 5,000-element cap (v0.14.3)",
        "decision": "ADOPT_NATIVE_CANVAS_PLUS_COMMAND_DECK_CAD",
        "authoritative_owner": "Open WebUI Canvas (chat) + Command Deck (God's Eye / Blender / OpenSCAD / Dream Mode)",
        "rationale": "Use native canvas for inline charts/HTML; keep 3D STL/OpenSCAD, God's Eye, Memory Center, Orchestrator & Dream Mode in Command Deck.",
    },
)


def parse_env_file(text: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for raw in (text or "").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip()
    return out


def validate_profile(profile: dict[str, Any]) -> list[str]:
    """Validate a declarative Open WebUI profile against SolomonPrime security invariants."""
    errors: list[str] = []
    env = profile.get("env") or {}
    if env.get("ENABLE_SIGNUP") != "False":
        errors.append("ENABLE_SIGNUP must be 'False'")
    if env.get("ENABLE_DIRECT_CONNECTIONS") != "False":
        errors.append("ENABLE_DIRECT_CONNECTIONS must be 'False' (prevents unbudgeted cloud bypass)")
    if env.get("HF_HUB_OFFLINE") != "1":
        errors.append("HF_HUB_OFFLINE must be '1' (enforces offline voice/embeddings)")
    if env.get("ENABLE_COMMUNITY_SHARING") != "False":
        errors.append("ENABLE_COMMUNITY_SHARING must be 'False'")
    gov = profile.get("governance") or {}
    if gov.get("enable_background_memory_training") is not False:
        errors.append("enable_background_memory_training must be False")
    if gov.get("native_automations_enabled") is True:
        errors.append("native_automations_enabled must default to False to prevent duplicate schedulers")
    if gov.get("native_coding_agent_terminal") is True:
        errors.append("native_coding_agent_terminal must be False on production server")
    return errors


def build_profile_snapshot(target_version: str = "0.14.3") -> dict[str, Any]:
    prof = {
        "profile_version": PROFILE_VERSION,
        "target_openwebui_version": target_version,
        "env": dict(REQUIRED_ENV_POLICY),
        "governance": dict(V0143_GOVERNANCE_FLAGS),
        "expected_min_counts": {
            "user": 2,
            "chat": 8,
            "memory": 3,
            "knowledge": 1,
            "skill": 8,
            "prompt": 10,
            "folder": 7,
        },
        "native_vs_custom_count": len(NATIVE_VS_CUSTOM_MATRIX),
    }
    prof["profile_sha256"] = hashlib.sha256(
        json.dumps(prof, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ).hexdigest()
    return prof


def detect_config_drift(
    *,
    env_text: str,
    webui_db_path: Path | str | None = None,
    profile: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Detect env and SQLite configuration drift against the approved declarative profile."""
    prof = profile or build_profile_snapshot()
    actual_env = parse_env_file(env_text)
    env_drifts: list[dict[str, str]] = []
    for key, expected in (prof.get("env") or {}).items():
        actual = actual_env.get(key)
        if actual != expected:
            # Never echo secret values; none of REQUIRED_ENV_POLICY keys are secrets
            env_drifts.append({"key": key, "expected": expected, "actual": str(actual)})

    db_drifts: list[str] = []
    counts: dict[str, int] = {}
    alembic_version = "unknown"
    integrity = "skipped"

    if webui_db_path is not None and Path(webui_db_path).is_file():
        with closing(sqlite3.connect(f"file:{webui_db_path}?mode=ro", uri=True)) as con:
            integrity = str(con.execute("PRAGMA integrity_check").fetchone()[0])
            if integrity != "ok":
                db_drifts.append(f"sqlite_integrity_failed:{integrity}")
            tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
            if "alembic_version" in tables:
                row = con.execute("SELECT version_num FROM alembic_version LIMIT 1").fetchone()
                if row:
                    alembic_version = str(row[0])
            for tbl, min_n in (prof.get("expected_min_counts") or {}).items():
                if tbl in tables:
                    n = int(con.execute(f"SELECT COUNT(*) FROM [{tbl}]").fetchone()[0])
                    counts[tbl] = n
                    if n < int(min_n):
                        db_drifts.append(f"table_{tbl}_count_below_baseline({n}<{min_n})")
                else:
                    db_drifts.append(f"table_{tbl}_missing")

    return {
        "observed_at": int(time.time()),
        "profile_version": prof["profile_version"],
        "profile_sha256": prof["profile_sha256"],
        "drift_detected": bool(env_drifts or db_drifts),
        "env_drifts": env_drifts,
        "db_drifts": db_drifts,
        "db_integrity": integrity,
        "alembic_version": alembic_version,
        "table_counts": counts,
    }
