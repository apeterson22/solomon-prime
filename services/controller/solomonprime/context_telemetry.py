"""Sanitized Context & Memory Telemetry for Self-Improvement and TED (Phase 10C).

Records strictly structured, sanitized metrics (counts, latencies, utilization,
cache hit rates, tool selection/execution accuracy, storage/GPU/energy/cost) into
local SSD SQLite WAL. NEVER logs raw private prompts, credentials, household
documents, or sensitive tool payloads.

Also provides `can_run_idle_experiment()` to pause background self-improvement
whenever interactive conversations, GPU/RAM pressure, or rejection rates demand it.
"""

from __future__ import annotations

import json
import sqlite3
import time
from contextlib import closing
from pathlib import Path
from typing import Any


CLIENT_SURFACES: frozenset[str] = frozenset(
    {
        "open_webui",
        "command_deck",
        "voice",
        "direct_api",
        "mcp",
        "agent",
        "scheduled",
        "research",
        "retrieval",
        "vision",
        "spatial",
    }
)

FORBIDDEN_TELEMETRY_KEYS: frozenset[str] = frozenset(
    {"prompt", "messages", "content", "raw_text", "password", "secret", "api_key", "token", "authorization", "tool_output"}
)


def sanitize_telemetry_record(raw: dict[str, Any]) -> dict[str, Any]:
    """Strip any forbidden raw-text or credential keys before persistence."""
    return {k: v for k, v in raw.items() if str(k).lower() not in FORBIDDEN_TELEMETRY_KEYS}


class ContextTelemetryStore:
    """SQLite WAL store for sanitized context, memory, tool, and TED telemetry."""

    def __init__(self, db_path: Path | str) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(str(self.db_path), timeout=5.0)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA journal_mode=WAL")
        con.execute("PRAGMA synchronous=NORMAL")
        con.execute("PRAGMA busy_timeout=5000")
        return con

    def _init_schema(self) -> None:
        with closing(self._connect()) as con:
            con.executescript(
                """
                CREATE TABLE IF NOT EXISTS context_events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts REAL NOT NULL,
                    surface TEXT NOT NULL,
                    model_id TEXT NOT NULL,
                    input_tokens_system INTEGER NOT NULL DEFAULT 0,
                    input_tokens_history INTEGER NOT NULL DEFAULT 0,
                    input_tokens_memory INTEGER NOT NULL DEFAULT 0,
                    input_tokens_knowledge INTEGER NOT NULL DEFAULT 0,
                    input_tokens_tool_schemas INTEGER NOT NULL DEFAULT 0,
                    input_tokens_tool_results INTEGER NOT NULL DEFAULT 0,
                    input_tokens_user INTEGER NOT NULL DEFAULT 0,
                    output_tokens INTEGER NOT NULL DEFAULT 0,
                    context_capacity INTEGER NOT NULL DEFAULT 8192,
                    context_rejected INTEGER NOT NULL DEFAULT 0,
                    cache_hit INTEGER NOT NULL DEFAULT 0,
                    memory_hits INTEGER NOT NULL DEFAULT 0,
                    tool_selected_count INTEGER NOT NULL DEFAULT 0,
                    tool_exec_success INTEGER NOT NULL DEFAULT 1,
                    retrieval_latency_ms REAL NOT NULL DEFAULT 0.0,
                    inference_latency_ms REAL NOT NULL DEFAULT 0.0,
                    db_query_ms REAL NOT NULL DEFAULT 0.0,
                    storage_used_pct REAL NOT NULL DEFAULT 0.0,
                    cpu_pct REAL NOT NULL DEFAULT 0.0,
                    gpu_vram_pct REAL NOT NULL DEFAULT 0.0,
                    energy_wh REAL NOT NULL DEFAULT 0.0,
                    provider_cost_usd REAL NOT NULL DEFAULT 0.0
                );
                CREATE INDEX IF NOT EXISTS idx_ctx_events_ts ON context_events(ts);

                CREATE TABLE IF NOT EXISTS improvement_experiments (
                    experiment_id TEXT PRIMARY KEY,
                    ts REAL NOT NULL,
                    name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    baseline_ttft_ms REAL,
                    candidate_ttft_ms REAL,
                    baseline_tokens INTEGER,
                    candidate_tokens INTEGER,
                    summary TEXT NOT NULL,
                    rollback_ref TEXT NOT NULL DEFAULT ''
                );
                """
            )
            con.commit()

    def record_event(self, event: dict[str, Any]) -> int:
        clean = sanitize_telemetry_record(event)
        surface = str(clean.get("surface") or "direct_api")
        if surface not in CLIENT_SURFACES:
            surface = "direct_api"
        ts = float(clean.get("ts") or time.time())
        with closing(self._connect()) as con:
            cur = con.execute(
                """
                INSERT INTO context_events(
                    ts, surface, model_id,
                    input_tokens_system, input_tokens_history, input_tokens_memory,
                    input_tokens_knowledge, input_tokens_tool_schemas, input_tokens_tool_results,
                    input_tokens_user, output_tokens, context_capacity, context_rejected,
                    cache_hit, memory_hits, tool_selected_count, tool_exec_success,
                    retrieval_latency_ms, inference_latency_ms, db_query_ms,
                    storage_used_pct, cpu_pct, gpu_vram_pct, energy_wh, provider_cost_usd
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    ts,
                    surface,
                    str(clean.get("model_id") or "solomonprime-local"),
                    int(clean.get("input_tokens_system") or 0),
                    int(clean.get("input_tokens_history") or 0),
                    int(clean.get("input_tokens_memory") or 0),
                    int(clean.get("input_tokens_knowledge") or 0),
                    int(clean.get("input_tokens_tool_schemas") or 0),
                    int(clean.get("input_tokens_tool_results") or 0),
                    int(clean.get("input_tokens_user") or 0),
                    int(clean.get("output_tokens") or 0),
                    max(1, int(clean.get("context_capacity") or 8192)),
                    1 if clean.get("context_rejected") else 0,
                    1 if clean.get("cache_hit") else 0,
                    int(clean.get("memory_hits") or 0),
                    int(clean.get("tool_selected_count") or 0),
                    1 if clean.get("tool_exec_success", True) else 0,
                    float(clean.get("retrieval_latency_ms") or 0.0),
                    float(clean.get("inference_latency_ms") or 0.0),
                    float(clean.get("db_query_ms") or 0.0),
                    float(clean.get("storage_used_pct") or 0.0),
                    float(clean.get("cpu_pct") or 0.0),
                    float(clean.get("gpu_vram_pct") or 0.0),
                    float(clean.get("energy_wh") or 0.0),
                    float(clean.get("provider_cost_usd") or 0.0),
                ),
            )
            con.commit()
            return int(cur.lastrowid)

    def record_experiment(
        self,
        *,
        experiment_id: str,
        name: str,
        status: str,
        summary: str,
        baseline_ttft_ms: float | None = None,
        candidate_ttft_ms: float | None = None,
        baseline_tokens: int | None = None,
        candidate_tokens: int | None = None,
        rollback_ref: str = "",
    ) -> dict[str, Any]:
        ts = time.time()
        with closing(self._connect()) as con:
            con.execute(
                """
                INSERT OR REPLACE INTO improvement_experiments(
                    experiment_id, ts, name, status, baseline_ttft_ms, candidate_ttft_ms,
                    baseline_tokens, candidate_tokens, summary, rollback_ref
                ) VALUES(?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    experiment_id,
                    ts,
                    name,
                    status,
                    baseline_ttft_ms,
                    candidate_ttft_ms,
                    baseline_tokens,
                    candidate_tokens,
                    summary,
                    rollback_ref,
                ),
            )
            con.commit()
        return {"experiment_id": experiment_id, "status": status}

    def ted_summary(self, *, window_seconds: float = 86400.0, now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        since = ts - float(window_seconds)
        with closing(self._connect()) as con:
            rows = con.execute("SELECT * FROM context_events WHERE ts >= ? ORDER BY ts DESC", (since,)).fetchall()
            exps = [dict(r) for r in con.execute("SELECT * FROM improvement_experiments ORDER BY ts DESC LIMIT 20").fetchall()]

        n = len(rows)
        if n == 0:
            return {
                "window_seconds": window_seconds,
                "events": 0,
                "context_rejection_rate": 0.0,
                "cache_hit_rate": 0.0,
                "tool_exec_success_rate": 1.0,
                "avg_context_utilization_pct": 0.0,
                "tokens_by_category": {},
                "total_output_tokens": 0,
                "avg_inference_latency_ms": 0.0,
                "avg_retrieval_latency_ms": 0.0,
                "total_provider_cost_usd": 0.0,
                "total_energy_wh": 0.0,
                "experiments": exps,
            }

        cats = {
            "system": sum(r["input_tokens_system"] for r in rows),
            "history": sum(r["input_tokens_history"] for r in rows),
            "memory": sum(r["input_tokens_memory"] for r in rows),
            "knowledge": sum(r["input_tokens_knowledge"] for r in rows),
            "tool_schemas": sum(r["input_tokens_tool_schemas"] for r in rows),
            "tool_results": sum(r["input_tokens_tool_results"] for r in rows),
            "user": sum(r["input_tokens_user"] for r in rows),
        }
        utils = [
            100.0
            * (
                r["input_tokens_system"]
                + r["input_tokens_history"]
                + r["input_tokens_memory"]
                + r["input_tokens_knowledge"]
                + r["input_tokens_tool_schemas"]
                + r["input_tokens_tool_results"]
                + r["input_tokens_user"]
                + r["output_tokens"]
            )
            / max(1, r["context_capacity"])
            for r in rows
        ]
        return {
            "window_seconds": window_seconds,
            "events": n,
            "context_rejection_rate": round(sum(r["context_rejected"] for r in rows) / n, 4),
            "cache_hit_rate": round(sum(r["cache_hit"] for r in rows) / n, 4),
            "tool_exec_success_rate": round(sum(r["tool_exec_success"] for r in rows) / n, 4),
            "avg_context_utilization_pct": round(sum(utils) / n, 2),
            "tokens_by_category": cats,
            "total_output_tokens": sum(r["output_tokens"] for r in rows),
            "avg_inference_latency_ms": round(sum(r["inference_latency_ms"] for r in rows) / n, 2),
            "avg_retrieval_latency_ms": round(sum(r["retrieval_latency_ms"] for r in rows) / n, 2),
            "total_provider_cost_usd": round(sum(r["provider_cost_usd"] for r in rows), 6),
            "total_energy_wh": round(sum(r["energy_wh"] for r in rows), 4),
            "experiments": exps,
        }


def can_run_idle_experiment(
    *,
    active_interactive_sessions: int,
    gpu_vram_free_mib: int,
    ram_avail_gb: float,
    recent_rejection_rate: float = 0.0,
    min_vram_free_mib: int = 1200,
    min_ram_avail_gb: float = 6.0,
) -> dict[str, Any]:
    """Pause background optimization whenever interactive demand or resource pressure requires it."""
    reasons: list[str] = []
    if active_interactive_sessions > 0:
        reasons.append(f"interactive_demand_active({active_interactive_sessions})")
    if gpu_vram_free_mib < min_vram_free_mib:
        reasons.append(f"low_gpu_vram_free({gpu_vram_free_mib}MiB<{min_vram_free_mib}MiB)")
    if ram_avail_gb < min_ram_avail_gb:
        reasons.append(f"low_ram_avail({ram_avail_gb}GB<{min_ram_avail_gb}GB)")
    if recent_rejection_rate > 0.05:
        reasons.append(f"elevated_context_rejection_rate({recent_rejection_rate})")
    return {"allowed": len(reasons) == 0, "pause_reasons": reasons}
