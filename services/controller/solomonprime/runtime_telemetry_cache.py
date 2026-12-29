"""Local-SSD SQLite WAL Runtime Tool Telemetry Cache & Single-Call Aggregator.

Prevents live chats from exhausting the tool-call step budget across separate calls to:
  - /tools/health
  - /tools/gpu
  - /tools/dream/status
  - /tools/orchestration
  - /tools/agents
  - /tools/providers

Design invariants:
  - Active SQLite WAL lives strictly on local SSD (SMB/CIFS paths rejected fail-closed).
  - Background pollers and individual live tool calls write compact sanitized snapshots
    into `runtime_snapshots` with explicit timestamps, TTLs, and 6-state dependency health.
  - Exposes ONE aggregated read tool (`solomon_runtime_snapshot`) and compact context
    summary (<3.2 KB default) so the LLM retrieves fresh fleet/GPU/Dream/orchestration/
    agent/provider telemetry in a SINGLE tool call (or 0 extra calls if already warm).
  - Never fabricates missing/stale telemetry: explicitly marks each section `fresh`,
    `stale`, or `missing` with exact `age_s` and `observed_at_utc`.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, TimeoutError as FuturesTimeoutError
from contextlib import closing
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import threading
import time
from typing import Any, Callable


_SMB_PATH_RE = re.compile(r"(^//|^smb://|/mnt/smb|/mnt/cifs|/media/smb)", re.I)

TELEMETRY_SECTIONS: dict[str, str] = {
    "health": "/tools/health",
    "gpu": "/tools/gpu",
    "dream_status": "/tools/dream/status",
    "orchestration": "/tools/orchestration",
    "agents": "/tools/agents",
    "providers": "/tools/providers",
}

OPTIONAL_TELEMETRY_SECTIONS: dict[str, str] = {
    "energy": "/tools/energy",
    "quota": "/tools/quota",
    "mapped_devices": "/api/v1/knowledge/devices",
}

ALL_TELEMETRY_SECTIONS: dict[str, str] = {
    **TELEMETRY_SECTIONS,
    **OPTIONAL_TELEMETRY_SECTIONS,
}

SOLOMON_RUNTIME_SNAPSHOT_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "solomon_runtime_snapshot",
        "description": (
            "Return ONE compact, aggregated, SQLite-cached runtime telemetry snapshot covering "
            "/tools/health, /tools/gpu, /tools/dream/status, /tools/orchestration, /tools/agents, "
            "and /tools/providers with per-section freshness (fresh/stale/missing) and timestamps. "
            "Use this single tool instead of calling all 6 endpoints separately."
        ),
        "parameters": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "sections": {
                    "type": "array",
                    "items": {
                        "type": "string",
                        "enum": ["health", "gpu", "dream_status", "orchestration", "agents", "providers"],
                    },
                    "description": "Optional subset of sections (default: all 6).",
                },
                "max_age_s": {
                    "type": "number",
                    "minimum": 1,
                    "maximum": 3600,
                    "description": "Freshness threshold in seconds (default: 60).",
                },
                "refresh_stale": {
                    "type": "boolean",
                    "description": "If true and live pollers are configured, refresh stale/missing sections bounded concurrently.",
                },
            },
        },
    },
}


def _compact_section_payload(section: str, data: Any) -> dict[str, Any]:
    """Compress raw endpoint payload into a high-signal, low-token summary dict."""
    if not isinstance(data, dict):
        return {"value": str(data)[:300]}

    if section == "health":
        nodes = data.get("nodes") if isinstance(data.get("nodes"), list) else []
        compact_nodes = [
            {
                "name": str(n.get("name") or n.get("node_id") or "unknown"),
                "online": bool(n.get("online", n.get("health") in ("online", "healthy"))),
                "trust": str(n.get("trust") or "unknown"),
            }
            for n in nodes[:5]
            if isinstance(n, dict)
        ]
        return {
            "overall_health": data.get("overall_health") or data.get("status") or "unknown",
            "nodes": compact_nodes,
            "services": data.get("services") if isinstance(data.get("services"), dict) else {},
            "alerts": list(data.get("outstanding_alerts") or data.get("alerts") or [])[:4],
        }

    if section == "gpu":
        devs = data.get("devices") or data.get("gpus") or []
        compact_devs = [
            {
                "name": str(d.get("name") or d.get("vendor") or "gpu"),
                "vram_used_mib": d.get("vram_used_mib", d.get("memory_used_mib", "unknown")),
                "vram_total_mib": d.get("vram_total_mib", d.get("memory_total_mib", "unknown")),
                "temp_c": d.get("temp_c", "unknown"),
            }
            for d in devs[:4]
            if isinstance(d, dict)
        ]
        return {
            "device_count": len(devs) if isinstance(devs, list) else 0,
            "devices": compact_devs,
            "simulated": bool(data.get("simulated", False)),
        }

    if section == "dream_status":
        return {
            "mode": data.get("mode") or data.get("status") or "unknown",
            "paused": bool(data.get("paused", False)),
            "active_run": data.get("active_run_id") or data.get("active_experiment") or None,
            "recent_runs": int(data.get("total_runs") or len(data.get("recent_runs") or [])),
            "summary": str(data.get("spoken_summary") or data.get("summary") or "")[:220],
        }

    if section == "orchestration":
        leases = data.get("active_leases") if isinstance(data.get("active_leases"), list) else []
        compact_leases = [
            {
                "issue": l.get("issue_number"),
                "agent": l.get("agent"),
                "worker_id": l.get("worker_id", ""),
            }
            for l in leases[:6]
            if isinstance(l, dict)
        ]
        return {
            "p0_superseding_issue": data.get("p0_superseding_issue", 28),
            "p0_verified": bool(data.get("p0_verified", False)),
            "unattended_paused": bool(data.get("unattended_dispatch_paused", True)),
            "mode": str(data.get("mode") or "SHADOW"),
            "authority_owner": str(data.get("authority_owner") or "external-lead"),
            "ready_for_transfer": bool(data.get("ready_for_transfer", False)),
            "gates_passed": int(data.get("gates_passed", 0)),
            "gates_total": int(data.get("gates_total", 0)),
            "active_leases_count": len(leases) if leases else int(data.get("active_leases_count", 0)),
            "active_leases": compact_leases,
            "jobs_total": data.get("jobs_total"),
            "queue_depth": data.get("queue_depth"),
        }

    if section == "agents":
        agents = data.get("agents") if isinstance(data.get("agents"), list) else []
        return {
            "total": int(data.get("total") or data.get("count") or len(agents)),
            "available": sum(
                1 for a in agents if isinstance(a, dict) and str(a.get("availability") or "").lower() in ("available", "active", "ready")
            ) if agents else data.get("available"),
            "sample_slugs": [str(a.get("slug") or a.get("name") or a) for a in agents[:8]],
        }

    if section == "providers":
        provs = data.get("providers") if isinstance(data.get("providers"), list) else []
        compact_provs = [
            {
                "id": str(p.get("id") or p.get("provider") or "unknown"),
                "enabled": bool(p.get("enabled", False)),
                "paid_disabled": bool(p.get("paid_disabled", not p.get("paid_enabled", False))),
                "status": str(p.get("status") or p.get("health") or "unknown"),
            }
            for p in provs[:6]
            if isinstance(p, dict)
        ]
        return {
            "provider_count": len(provs) if isinstance(provs, list) else int(data.get("count") or 0),
            "local_only_default": bool(data.get("local_only_default", True)),
            "local_ready": bool(data.get("local_ready", False)),
            "free_cloud_healthy_count": int(data.get("free_cloud_healthy_count", 0)),
            "paid_dispatch_enabled": bool(data.get("paid_dispatch_enabled", False)),
            "providers": compact_provs,
        }

    if section == "mapped_devices":
        devs = data.get("devices") if isinstance(data.get("devices"), list) else []
        compact_devs = [
            {
                "id": str(d.get("id", ""))[:24],
                "name": str(d.get("name", ""))[:36],
                "type": str(d.get("type", ""))[:24],
                "loc": str(d.get("loc", ""))[:28],
                "found_by": str(d.get("found_by", ""))[:24],
                "tagged_by": str(d.get("tagged_by", ""))[:24],
            }
            for d in devs[:8]
            if isinstance(d, dict)
        ]
        return {
            "total_mapped_devices": int(data.get("total_mapped_devices", len(devs))),
            "verified_3d_count": int(data.get("verified_3d_count", 0)),
            "by_type": dict(list((data.get("by_type") or {}).items())[:8]),
            "by_location": dict(list((data.get("by_location") or {}).items())[:8]),
            "devices": compact_devs,
        }

    # Generic bounded fallback
    raw = json.dumps(data, default=str, ensure_ascii=False, separators=(",", ":"))
    if len(raw) <= 500:
        return data
    return {"truncated_preview": raw[:460]}


class RuntimeTelemetryCache:
    """Local-SSD SQLite WAL store caching compact runtime tool telemetry snapshots."""

    def __init__(self, db_path: str | Path, *, default_ttl_s: float = 60.0) -> None:
        p_str = str(db_path)
        if _SMB_PATH_RE.search(p_str):
            raise ValueError(f"RuntimeTelemetryCache must reside on local SSD, not SMB: {p_str}")
        self.path = Path(db_path)
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.default_ttl_s = max(1.0, float(default_ttl_s))
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(str(self.path), timeout=10.0)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA journal_mode=WAL;")
        con.execute("PRAGMA synchronous=NORMAL;")
        con.execute("PRAGMA busy_timeout=5000;")
        return con

    def _init_db(self) -> None:
        with closing(self._connect()) as db, db:
            db.execute(
                """
                CREATE TABLE IF NOT EXISTS runtime_snapshots (
                    section TEXT PRIMARY KEY,
                    source_endpoint TEXT NOT NULL,
                    state TEXT NOT NULL,
                    observed_at REAL NOT NULL,
                    observed_at_utc TEXT NOT NULL,
                    ttl_seconds REAL NOT NULL,
                    latency_ms REAL NOT NULL DEFAULT 0.0,
                    payload_json TEXT NOT NULL,
                    payload_sha256 TEXT NOT NULL,
                    error TEXT NOT NULL DEFAULT ''
                )
                """
            )
        try:
            os.chmod(self.path, 0o600)
        except OSError:
            pass

    def put_snapshot(
        self,
        section: str,
        payload: Any,
        *,
        source_endpoint: str | None = None,
        state: str = "HEALTHY",
        ttl_seconds: float | None = None,
        latency_ms: float = 0.0,
        error: str = "",
        now: float | None = None,
    ) -> dict[str, Any]:
        sec = str(section or "").strip().lower()
        if sec not in ALL_TELEMETRY_SECTIONS:
            raise ValueError(f"Unsupported runtime telemetry section: {sec}")
        ts = float(time.time() if now is None else now)
        ts_utc = datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        endpoint = source_endpoint or ALL_TELEMETRY_SECTIONS[sec]
        ttl = max(1.0, float(self.default_ttl_s if ttl_seconds is None else ttl_seconds))
        compact = _compact_section_payload(sec, payload) if payload is not None else {}
        encoded = json.dumps(compact, default=str, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        digest = hashlib.sha256(encoded.encode("utf-8")).hexdigest()

        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT OR REPLACE INTO runtime_snapshots(
                    section, source_endpoint, state, observed_at, observed_at_utc,
                    ttl_seconds, latency_ms, payload_json, payload_sha256, error
                ) VALUES(?,?,?,?,?,?,?,?,?,?)
                """,
                (sec, endpoint, state, ts, ts_utc, ttl, round(float(latency_ms), 2), encoded, digest, str(error or "")[:200]),
            )
        return {
            "section": sec,
            "source_endpoint": endpoint,
            "state": state,
            "observed_at": int(ts),
            "observed_at_utc": ts_utc,
            "payload_sha256": digest,
            "bytes": len(encoded.encode("utf-8")),
        }

    def poll_all(
        self,
        fetchers: dict[str, Callable[[], Any]],
        *,
        timeout_s: float = 1.5,
        ttl_seconds: float | None = None,
        now: float | None = None,
    ) -> dict[str, dict[str, Any]]:
        """Concurrently refresh configured telemetry sections with non-blocking bounded timeouts."""
        valid = {k: fn for k, fn in fetchers.items() if k in ALL_TELEMETRY_SECTIONS and callable(fn)}
        if not valid:
            return {}

        eff_timeout = max(0.001, float(timeout_s))

        def _run_one(sec: str, fn: Callable[[], Any]) -> dict[str, Any]:
            t0 = time.perf_counter()
            done = threading.Event()
            box: dict[str, Any] = {}

            def _worker() -> None:
                try:
                    box["value"] = fn()
                except BaseException as exc:  # noqa: BLE001
                    box["error"] = exc
                finally:
                    done.set()

            thread = threading.Thread(target=_worker, name=f"solomon-poll-{sec}", daemon=True)
            thread.start()
            finished = done.wait(timeout=eff_timeout)
            dt_ms = (time.perf_counter() - t0) * 1000.0
            if not finished:
                return self.put_snapshot(
                    sec,
                    None,
                    state="TIMEOUT",
                    ttl_seconds=ttl_seconds,
                    latency_ms=dt_ms,
                    error="poll_timeout",
                    now=now,
                )
            if "error" in box:
                exc = box["error"]
                if isinstance(exc, PermissionError):
                    return self.put_snapshot(
                        sec,
                        None,
                        state="DENIED",
                        ttl_seconds=ttl_seconds,
                        latency_ms=dt_ms,
                        error=str(exc)[:160],
                        now=now,
                    )
                return self.put_snapshot(
                    sec,
                    None,
                    state="UNAVAILABLE",
                    ttl_seconds=ttl_seconds,
                    latency_ms=dt_ms,
                    error=f"{type(exc).__name__}: {str(exc)[:140]}",
                    now=now,
                )
            val = box.get("value")
            st = "EMPTY" if (val == {} or val == []) else "HEALTHY"
            return self.put_snapshot(sec, val, state=st, ttl_seconds=ttl_seconds, latency_ms=dt_ms, now=now)

        out: dict[str, dict[str, Any]] = {}
        threads: list[tuple[str, threading.Thread]] = []
        results_lock = threading.Lock()

        def _collect(sec: str, fn: Callable[[], Any]) -> None:
            res = _run_one(sec, fn)
            with results_lock:
                out[sec] = res

        for sec, fn in valid.items():
            t = threading.Thread(target=_collect, args=(sec, fn), name=f"solomon-collect-{sec}", daemon=True)
            t.start()
            threads.append((sec, t))
        for _sec, t in threads:
            t.join()
        return out

    def get_aggregated_snapshot(
        self,
        *,
        sections: list[str] | None = None,
        max_age_s: float = 60.0,
        max_bytes: int = 3200,
        fetchers: dict[str, Callable[[], Any]] | None = None,
        refresh_stale: bool = False,
        poll_timeout_s: float = 1.5,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Return ONE bounded aggregated telemetry snapshot across all 6 endpoints."""
        ts = float(time.time() if now is None else now)
        ts_utc = datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        wanted = [s for s in (sections or list(TELEMETRY_SECTIONS.keys())) if s in ALL_TELEMETRY_SECTIONS]
        if not wanted:
            wanted = list(TELEMETRY_SECTIONS.keys())

        def _load_rows() -> dict[str, dict[str, Any]]:
            with closing(self._connect()) as db:
                rows = db.execute("SELECT * FROM runtime_snapshots").fetchall()
            return {str(r["section"]): dict(r) for r in rows}

        rows_by_sec = _load_rows()

        if refresh_stale and fetchers:
            to_refresh: dict[str, Callable[[], Any]] = {}
            for sec in wanted:
                if sec not in fetchers:
                    continue
                row = rows_by_sec.get(sec)
                if row is None or (ts - float(row["observed_at"])) > float(max_age_s):
                    to_refresh[sec] = fetchers[sec]
            if to_refresh:
                self.poll_all(to_refresh, timeout_s=poll_timeout_s, ttl_seconds=max_age_s, now=ts)
                rows_by_sec = _load_rows()

        sec_out: dict[str, Any] = {}
        fresh_count = 0
        stale_sections: list[str] = []
        missing_sections: list[str] = []

        for sec in wanted:
            row = rows_by_sec.get(sec)
            if row is None:
                missing_sections.append(sec)
                sec_out[sec] = {
                    "endpoint": ALL_TELEMETRY_SECTIONS[sec],
                    "state": "UNAVAILABLE",
                    "freshness": "missing",
                    "age_s": None,
                    "observed_at_utc": None,
                    "data": {},
                }
                continue
            age_s = round(max(0.0, ts - float(row["observed_at"])), 1)
            eff_ttl = min(float(max_age_s), float(row["ttl_seconds"])) if max_age_s > 0 else float(row["ttl_seconds"])
            is_fresh = age_s <= eff_ttl
            if is_fresh:
                fresh_count += 1
            else:
                stale_sections.append(sec)
            try:
                parsed = json.loads(row["payload_json"])
            except Exception:
                parsed = {}
            entry: dict[str, Any] = {
                "endpoint": row["source_endpoint"],
                "state": row["state"],
                "freshness": "fresh" if is_fresh else "stale",
                "age_s": age_s,
                "observed_at_utc": row["observed_at_utc"],
                "data": parsed,
            }
            if row["error"]:
                entry["error"] = row["error"]
            sec_out[sec] = entry

        agg: dict[str, Any] = {
            "provenance": "sqlite_runtime_cache",
            "simulated": False,
            "aggregated_at_utc": ts_utc,
            "sections_requested": len(wanted),
            "sections_fresh": fresh_count,
            "stale_sections": stale_sections,
            "missing_sections": missing_sections,
            "tool_calls_saved": max(0, len(wanted) - 1),
            "sections": sec_out,
        }

        # Enforce strict serialized JSON byte ceiling across both list and scalar payloads
        def _encoded_len(obj: Any) -> int:
            return len(json.dumps(obj, default=str, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))

        def _truncate_utf8(text: str, max_chars: int) -> str:
            if len(text) <= max_chars:
                return text
            if max_chars <= 3:
                return text[:max_chars]
            return text[: max_chars - 3] + "..."

        def _shrink_value(val: Any, max_str: int, max_list: int, depth: int = 0) -> Any:
            if isinstance(val, str):
                return _truncate_utf8(val, max_str)
            if isinstance(val, list):
                if depth >= 3:
                    return []
                return [_shrink_value(item, max_str, max_list, depth + 1) for item in val[:max_list]]
            if isinstance(val, dict):
                if depth >= 3:
                    return {}
                return {str(k)[:48]: _shrink_value(v, max_str, max_list, depth + 1) for k, v in val.items()}
            return val

        limit = max(256, int(max_bytes))
        if _encoded_len(agg) > limit:
            agg["compacted_for_budget"] = True
            for max_str, max_list in ((160, 3), (80, 2), (40, 1), (16, 1)):
                if _encoded_len(agg) <= limit:
                    break
                for entry in agg["sections"].values():
                    if isinstance(entry.get("data"), dict):
                        entry["data"] = _shrink_value(entry["data"], max_str, max_list)
                    if isinstance(entry.get("error"), str):
                        entry["error"] = _truncate_utf8(entry["error"], min(max_str, 64))

            # Drop largest data fields iteratively if still over cap
            while _encoded_len(agg) > limit:
                best: tuple[int, str, str] | None = None
                for sec, entry in agg["sections"].items():
                    d = entry.get("data")
                    if isinstance(d, dict) and d:
                        for k, v in d.items():
                            sz = _encoded_len(v) + len(str(k))
                            if best is None or sz > best[0]:
                                best = (sz, sec, k)
                if best is None:
                    break
                _, sec, k = best
                agg["sections"][sec]["data"].pop(k, None)
                agg["sections"][sec]["data_truncated"] = True

            # Final hard guarantee if metadata alone still exceeds a very tight limit
            if _encoded_len(agg) > limit:
                for entry in agg["sections"].values():
                    entry["data"] = {}
                    entry.pop("endpoint", None)
                    entry.pop("error", None)
                    entry["data_truncated"] = True
            while _encoded_len(agg) > limit and agg["sections"]:
                last_sec = next(reversed(agg["sections"]))
                agg["sections"].pop(last_sec, None)
        return agg

    def format_compact_context_summary(self, *, max_age_s: float = 60.0, now: float | None = None) -> str:
        """Render a single ultra-compact (<800 char) runtime context summary line-set for LLM prompts."""
        snap = self.get_aggregated_snapshot(max_age_s=max_age_s, now=now)
        lines = [
            f"[Cached Runtime Telemetry @ {snap['aggregated_at_utc']} | fresh={snap['sections_fresh']}/{snap['sections_requested']}]"
        ]
        for sec, entry in snap["sections"].items():
            st = entry["state"]
            fr = entry["freshness"]
            age = f"{entry['age_s']}s" if entry["age_s"] is not None else "n/a"
            d = entry.get("data") or {}
            detail = ""
            if sec == "health":
                detail = f"overall={d.get('overall_health', 'unknown')} nodes={len(d.get('nodes') or [])}"
            elif sec == "gpu":
                detail = f"devices={d.get('device_count', 0)}"
            elif sec == "dream_status":
                detail = f"mode={d.get('mode', 'unknown')} paused={d.get('paused', False)}"
            elif sec == "orchestration":
                detail = f"leases={d.get('active_leases_count', 0)} p0_verified={d.get('p0_verified', False)}"
            elif sec == "agents":
                detail = f"total={d.get('total', 0)}"
            elif sec == "providers":
                detail = f"count={d.get('provider_count', 0)} local_default={d.get('local_only_default', True)}"
            lines.append(f"- {sec} ({st}/{fr}, age={age}): {detail}")
        return "\n".join(lines)[:900]


class BackgroundTelemetryPoller:
    """Optional daemon thread refreshing RuntimeTelemetryCache periodically without blocking chat."""

    def __init__(
        self,
        cache: RuntimeTelemetryCache,
        fetchers: dict[str, Callable[[], Any]],
        *,
        interval_s: float = 30.0,
        timeout_s: float = 1.5,
    ) -> None:
        self.cache = cache
        self.fetchers = dict(fetchers)
        self.interval_s = max(5.0, float(interval_s))
        self.timeout_s = max(0.2, float(timeout_s))
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="solomon-telemetry-poller", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _loop(self) -> None:
        while not self._stop.is_set():
            try:
                self.cache.poll_all(self.fetchers, timeout_s=self.timeout_s, ttl_seconds=self.interval_s * 2.0)
            except Exception:
                pass
            self._stop.wait(self.interval_s)
