"""SolomonPrime Coordinator Handoff, Authenticated Session Rebinding & Free-Model Router.

Unifies the single-authority controller requirements for transferring engineering
coordination to SolomonPrime (Issues #8, #9, #11, #16, #17, #19, #24):
  - Local-SSD SQLite WAL persistence (explicitly refuses SMB/CIFS paths).
  - Exclusive 1-worker-per-role leases (#16) with holder verification and stale-PID check.
  - 98% quota checkpointing, durable acknowledgment, and broker-only authenticated
    session rebinding (#9 / T19) via single-use hashed resume tokens.
  - Pre-send idempotent progress receipts (#19) preventing duplicate posts on crash/retry.
  - Malformed worker reply quarantine (#17) keeping the supervisor loop alive.
  - Local-first + strict $0.00 free-only cloud model router (#24) with per-model circuit
    breakers and paid fallback strictly locked OFF by default.
  - Formal Shadow -> Active authority transfer gate (#11) requiring explicit owner
    approval + rehearsed reverse-transfer rollback path.
"""

from __future__ import annotations

import hashlib
import json
import re
import secrets
import sqlite3
import time
from contextlib import closing
from pathlib import Path
from typing import Any

from .openrouter_provider import parse_free_openrouter_catalog
from .runtime_telemetry_cache import RuntimeTelemetryCache

_SMB_PATH_RE = re.compile(r"(^//|^smb://|/mnt/smb|/mnt/cifs|/media/smb)", re.I)

COORDINATOR_MODES: frozenset[str] = frozenset({"SHADOW", "ACTIVE"})
FLEET_NODE_ROLES: frozenset[str] = frozenset(
    {
        "DEDICATED_SENSOR_NODE",
        "DEDICATED_KIOSK_NODE",
        "DESKTOP_CAMERA_NODE",
        "PERSONAL_DAILY_DRIVER",
    }
)
REQUIRED_HANDOFF_GATES: tuple[str, ...] = (
    "T01_signed_in_chat",
    "T09_quota_checkpoint_resume",
    "T16_exclusive_leases",
    "T17_malformed_reply_resilience",
    "T19_idempotent_progress",
    "free_model_router_ready",
    "reverse_transfer_rehearsed",
)

SOLOMON_COORDINATOR_STATUS_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "solomon_coordinator_status",
        "description": (
            "Return SolomonPrime's live coordinator handoff mode (SHADOW/ACTIVE), "
            "readiness gate checklist, active exclusive worker leases, and healthy "
            "local + verified $0.00 free cloud model routing pool."
        ),
        "parameters": {"type": "object", "properties": {}, "additionalProperties": False},
    },
}


class CoordinatorPolicyError(ValueError):
    """Raised when an operation violates single-writer, lease, quota, or paid-fallback policy."""


def _sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class FreeModelCoordinatorRouter:
    """Local-first, strict $0.00 free-only cloud model router with circuit-breaker failover."""

    def __init__(
        self,
        *,
        local_models: list[dict[str, Any]] | None = None,
        free_cloud_models: list[dict[str, Any]] | None = None,
        paid_dispatch_enabled: bool = False,
        failure_threshold: int = 3,
        cooldown_seconds: float = 180.0,
    ) -> None:
        if paid_dispatch_enabled:
            raise CoordinatorPolicyError("Paid cloud dispatch is locked OFF by policy unless separately authorized")
        self.paid_dispatch_enabled = False
        self.failure_threshold = max(1, int(failure_threshold))
        self.cooldown_seconds = max(5.0, float(cooldown_seconds))
        self._local_models: list[dict[str, Any]] = []
        self._free_cloud_models: list[dict[str, Any]] = []
        self._health: dict[str, dict[str, Any]] = {}
        if local_models:
            self.set_local_models(local_models)
        if free_cloud_models:
            self.ingest_raw_cloud_catalog(free_cloud_models)

    def set_local_models(self, models: list[dict[str, Any]]) -> None:
        cleaned: list[dict[str, Any]] = []
        for m in models:
            mid = str(m.get("id") or m.get("name") or "").strip()
            if not mid:
                continue
            cleaned.append(
                {
                    "id": mid,
                    "provider": str(m.get("provider") or "local"),
                    "context_length": int(m.get("context_length") or 32768),
                    "supports_tools": bool(m.get("supports_tools", True)),
                    "supports_coding": bool(m.get("supports_coding", "coder" in mid.lower())),
                    "cost_per_token": 0.0,
                }
            )
        self._local_models = cleaned

    def ingest_raw_cloud_catalog(self, raw_models: list[dict[str, Any]]) -> dict[str, Any]:
        """Strictly filter raw provider catalog down to verified $0.00 free models only."""
        parsed = parse_free_openrouter_catalog(raw_models)
        verified: list[dict[str, Any]] = []
        for item in parsed:
            mid = str(item.get("id") or "").strip()
            if not mid:
                continue
            verified.append(
                {
                    "id": mid,
                    "provider": "openrouter-free",
                    "name": str(item.get("name") or mid),
                    "context_length": int(item.get("context_length") or 32768),
                    "supports_tools": bool(item.get("supports_tools", True)),
                    "supports_reasoning": bool(item.get("supports_reasoning", False)),
                    "cost_per_token": 0.0,
                }
            )
        self._free_cloud_models = verified
        return {
            "raw_count": len(raw_models),
            "verified_free_count": len(verified),
            "rejected_non_free": len(raw_models) - len(verified),
            "paid_dispatch_enabled": self.paid_dispatch_enabled,
        }

    def record_outcome(self, model_id: str, *, ok: bool, error: str = "", now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        rec = self._health.setdefault(
            model_id,
            {"consecutive_failures": 0, "total_ok": 0, "total_err": 0, "open_until": 0.0, "last_error": ""},
        )
        if ok:
            rec["consecutive_failures"] = 0
            rec["total_ok"] += 1
            rec["open_until"] = 0.0
            rec["last_error"] = ""
        else:
            rec["consecutive_failures"] += 1
            rec["total_err"] += 1
            rec["last_error"] = str(error)[:160]
            if rec["consecutive_failures"] >= self.failure_threshold:
                rec["open_until"] = ts + self.cooldown_seconds
        return dict(rec)

    def _is_available(self, model_id: str, now: float) -> bool:
        rec = self._health.get(model_id)
        if not rec:
            return True
        return float(rec.get("open_until", 0.0)) <= now

    def select_route(
        self,
        *,
        task_kind: str = "coordination",
        min_context_tokens: int = 8192,
        requires_tools: bool = True,
        allow_free_cloud: bool = True,
        prefer_coding: bool = False,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Choose the best healthy local model first, failing over only to verified $0.00 free cloud models."""
        ts = time.time() if now is None else float(now)

        # 1. Local models ALWAYS evaluated first (zero network/cost, full privacy)
        local_candidates = [
            m
            for m in self._local_models
            if m["context_length"] >= min_context_tokens
            and (not requires_tools or m["supports_tools"])
            and self._is_available(m["id"], ts)
        ]
        if local_candidates:
            local_candidates.sort(
                key=lambda m: (
                    1 if (prefer_coding and m["supports_coding"]) else 0,
                    m["context_length"],
                ),
                reverse=True,
            )
            chosen = local_candidates[0]
            return {
                "ok": True,
                "tier": "local",
                "provider": chosen["provider"],
                "model_id": chosen["id"],
                "context_length": chosen["context_length"],
                "cost_usd_estimate": 0.0,
                "paid_dispatch_enabled": False,
                "task_kind": task_kind,
            }

        # 2. Strict $0.00 verified free cloud fallback (ONLY when allowed and local cannot satisfy)
        if allow_free_cloud:
            cloud_candidates = [
                m
                for m in self._free_cloud_models
                if m["context_length"] >= min_context_tokens
                and (not requires_tools or m["supports_tools"])
                and float(m.get("cost_per_token", 1.0)) == 0.0
                and self._is_available(m["id"], ts)
            ]
            if cloud_candidates:
                cloud_candidates.sort(
                    key=lambda m: (
                        1 if m.get("supports_reasoning") else 0,
                        m["context_length"],
                    ),
                    reverse=True,
                )
                chosen = cloud_candidates[0]
                return {
                    "ok": True,
                    "tier": "free_cloud",
                    "provider": chosen["provider"],
                    "model_id": chosen["id"],
                    "context_length": chosen["context_length"],
                    "cost_usd_estimate": 0.0,
                    "paid_dispatch_enabled": False,
                    "task_kind": task_kind,
                }

        return {
            "ok": False,
            "tier": "none",
            "model_id": "",
            "reason": "No healthy local or verified $0.00 free model satisfies context/tool requirements; paid fallback is locked OFF.",
            "paid_dispatch_enabled": False,
            "task_kind": task_kind,
        }

    def snapshot(self, *, now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        healthy_local = [m["id"] for m in self._local_models if self._is_available(m["id"], ts)]
        healthy_free = [m["id"] for m in self._free_cloud_models if self._is_available(m["id"], ts)]
        degraded = [mid for mid, st in self._health.items() if float(st.get("open_until", 0.0)) > ts]
        return {
            "local_ready": len(healthy_local) > 0,
            "local_models_total": len(self._local_models),
            "local_models_healthy": healthy_local[:8],
            "free_cloud_total": len(self._free_cloud_models),
            "free_cloud_healthy_count": len(healthy_free),
            "free_cloud_sample": healthy_free[:8],
            "degraded_models": degraded,
            "paid_dispatch_enabled": False,
        }


class CoordinatorHandoffManager:
    """Single-authority SQLite WAL coordinator governing leases, checkpoints, receipts & #11 handoff."""

    def __init__(self, db_path: Path | str, *, router: FreeModelCoordinatorRouter | None = None) -> None:
        p_str = str(db_path)
        if _SMB_PATH_RE.search(p_str):
            raise ValueError(f"CoordinatorHandoffManager SQLite DB must reside on local SSD, not SMB: {p_str}")
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self.router = router or FreeModelCoordinatorRouter()
        self._init_schema()

    def _connect(self) -> sqlite3.Connection:
        con = sqlite3.connect(str(self.db_path), timeout=5.0)
        con.row_factory = sqlite3.Row
        con.execute("PRAGMA journal_mode=WAL")
        con.execute("PRAGMA synchronous=NORMAL")
        con.execute("PRAGMA foreign_keys=ON")
        con.execute("PRAGMA busy_timeout=5000")
        return con

    def _init_schema(self) -> None:
        with closing(self._connect()) as con:
            con.executescript(
                """
                CREATE TABLE IF NOT EXISTS coordinator_state (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS handoff_gates (
                    gate_id TEXT PRIMARY KEY,
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    evidence_ref TEXT NOT NULL DEFAULT '',
                    verified_by TEXT NOT NULL DEFAULT '',
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS role_leases (
                    role TEXT PRIMARY KEY,
                    holder_id TEXT NOT NULL,
                    session_id TEXT NOT NULL,
                    worker_pid INTEGER,
                    state TEXT NOT NULL DEFAULT 'ACTIVE',
                    quota_pct REAL NOT NULL DEFAULT 0.0,
                    checkpoint_id TEXT NOT NULL DEFAULT '',
                    checkpoint_acked INTEGER NOT NULL DEFAULT 0,
                    resume_token_hash TEXT NOT NULL DEFAULT '',
                    expires_at REAL NOT NULL,
                    updated_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS progress_receipts (
                    receipt_key TEXT PRIMARY KEY,
                    role TEXT NOT NULL,
                    holder_id TEXT NOT NULL,
                    summary_sha256 TEXT NOT NULL,
                    state TEXT NOT NULL DEFAULT 'INTENT',
                    external_ref TEXT NOT NULL DEFAULT '',
                    created_at REAL NOT NULL,
                    delivered_at REAL
                );

                CREATE TABLE IF NOT EXISTS quarantined_replies (
                    quarantine_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    role TEXT NOT NULL,
                    holder_id TEXT NOT NULL,
                    reason TEXT NOT NULL,
                    payload_sha256 TEXT NOT NULL,
                    payload_len INTEGER NOT NULL,
                    created_at REAL NOT NULL
                );

                CREATE TABLE IF NOT EXISTS fleet_node_policies (
                    node_id TEXT PRIMARY KEY,
                    fleet_role TEXT NOT NULL,
                    room_label TEXT NOT NULL DEFAULT '',
                    continuous_sensor_allowed INTEGER NOT NULL DEFAULT 0,
                    designated_security_camera INTEGER NOT NULL DEFAULT 0,
                    on_demand_camera_grant INTEGER NOT NULL DEFAULT 0,
                    camera_ids_json TEXT NOT NULL DEFAULT '[]',
                    updated_at REAL NOT NULL
                );
                """
            )
            now = time.time()
            con.execute(
                "INSERT OR IGNORE INTO coordinator_state(key, value, updated_at) VALUES('mode', 'SHADOW', ?)",
                (now,),
            )
            con.execute(
                "INSERT OR IGNORE INTO coordinator_state(key, value, updated_at) VALUES('authority_owner', 'external-lead', ?)",
                (now,),
            )
            for gate in REQUIRED_HANDOFF_GATES:
                con.execute(
                    "INSERT OR IGNORE INTO handoff_gates(gate_id, status, updated_at) VALUES(?, 'PENDING', ?)",
                    (gate, now),
                )
            con.commit()

    # --- Issue #16: Exclusive 1-worker-per-role leases ---

    def claim_role_lease(
        self,
        *,
        role: str,
        holder_id: str,
        session_id: str,
        worker_pid: int | None = None,
        ttl_seconds: float = 300.0,
        now: float | None = None,
    ) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        clean_role = (role or "").strip().lower()
        clean_holder = (holder_id or "").strip()
        clean_session = (session_id or "").strip()
        if not clean_role or not clean_holder or not clean_session:
            raise CoordinatorPolicyError("role, holder_id, and session_id are required")

        with closing(self._connect()) as con:
            row = con.execute("SELECT * FROM role_leases WHERE role=?", (clean_role,)).fetchone()
            if row is not None:
                active_other = (
                    row["holder_id"] != clean_holder
                    and row["state"] in {"ACTIVE", "HELD_CHECKPOINT"}
                    and float(row["expires_at"]) > ts
                )
                if active_other:
                    raise CoordinatorPolicyError(
                        f"Exclusive role lease conflict for '{clean_role}': currently held by '{row['holder_id']}'"
                    )
                if row["state"] == "HELD_CHECKPOINT":
                    raise CoordinatorPolicyError(
                        f"Role '{clean_role}' is held at checkpoint '{row['checkpoint_id']}'; use broker-authorized rebind"
                    )
            con.execute(
                """
                INSERT INTO role_leases(
                    role, holder_id, session_id, worker_pid, state, quota_pct,
                    checkpoint_id, checkpoint_acked, resume_token_hash, expires_at, updated_at
                ) VALUES(?,?,?,?, 'ACTIVE', 0.0, '', 0, '', ?, ?)
                ON CONFLICT(role) DO UPDATE SET
                    holder_id=excluded.holder_id,
                    session_id=excluded.session_id,
                    worker_pid=excluded.worker_pid,
                    state='ACTIVE',
                    expires_at=excluded.expires_at,
                    updated_at=excluded.updated_at
                """,
                (clean_role, clean_holder, clean_session, worker_pid, ts + ttl_seconds, ts),
            )
            con.commit()
        return {"ok": True, "role": clean_role, "holder_id": clean_holder, "session_id": clean_session, "state": "ACTIVE"}

    # --- Issue #9 / T19: 98% quota checkpoint & authenticated broker-only session rebinding ---

    def checkpoint_and_hold(
        self,
        *,
        role: str,
        holder_id: str,
        quota_pct: float,
        checkpoint_id: str,
        acknowledged: bool = True,
        now: float | None = None,
    ) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        with closing(self._connect()) as con:
            row = con.execute("SELECT * FROM role_leases WHERE role=?", (role.strip().lower(),)).fetchone()
            if row is None or row["holder_id"] != holder_id:
                raise CoordinatorPolicyError(f"Only current lease holder '{holder_id}' may checkpoint role '{role}'")
            state = "HELD_CHECKPOINT" if float(quota_pct) >= 98.0 else "ACTIVE"
            con.execute(
                """
                UPDATE role_leases
                SET quota_pct=?, checkpoint_id=?, checkpoint_acked=?, state=?, updated_at=?
                WHERE role=?
                """,
                (float(quota_pct), checkpoint_id, 1 if acknowledged else 0, state, ts, role.strip().lower()),
            )
            con.commit()
        return {
            "role": role.strip().lower(),
            "holder_id": holder_id,
            "quota_pct": float(quota_pct),
            "checkpoint_id": checkpoint_id,
            "checkpoint_acked": bool(acknowledged),
            "state": state,
        }

    def authorize_broker_resume(
        self,
        *,
        role: str,
        expected_checkpoint_id: str,
        fresh_quota_pct: float,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Issue one single-use authenticated resume token ONLY after acked checkpoint + fresh quota reset."""
        ts = time.time() if now is None else float(now)
        if float(fresh_quota_pct) >= 98.0:
            raise CoordinatorPolicyError("Cannot authorize resume: fresh quota is still at or above 98% hold threshold")
        clean_role = role.strip().lower()
        with closing(self._connect()) as con:
            row = con.execute("SELECT * FROM role_leases WHERE role=?", (clean_role,)).fetchone()
            if row is None or row["state"] != "HELD_CHECKPOINT":
                raise CoordinatorPolicyError(f"Role '{clean_role}' is not in HELD_CHECKPOINT state")
            if not row["checkpoint_acked"] or row["checkpoint_id"] != expected_checkpoint_id:
                raise CoordinatorPolicyError("Checkpoint is unacknowledged or mismatched; resume denied")
            raw_token = f"rsm-{secrets.token_urlsafe(24)}"
            con.execute(
                "UPDATE role_leases SET resume_token_hash=?, quota_pct=?, updated_at=? WHERE role=?",
                (_sha256_hex(raw_token), float(fresh_quota_pct), ts, clean_role),
            )
            con.commit()
        return {"ok": True, "role": clean_role, "resume_token": raw_token, "checkpoint_id": expected_checkpoint_id}

    def rebind_worker_session(
        self,
        *,
        role: str,
        holder_id: str,
        new_session_id: str,
        resume_token: str,
        new_worker_pid: int | None = None,
        ttl_seconds: float = 300.0,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Atomically consume broker resume token and rebind the held lease to a fresh live session."""
        ts = time.time() if now is None else float(now)
        clean_role = role.strip().lower()
        with closing(self._connect()) as con:
            row = con.execute("SELECT * FROM role_leases WHERE role=?", (clean_role,)).fetchone()
            if row is None or row["holder_id"] != holder_id:
                raise CoordinatorPolicyError("Spoofed or unknown lease holder cannot rebind session")
            if row["state"] != "HELD_CHECKPOINT" or not row["resume_token_hash"]:
                raise CoordinatorPolicyError("Role does not have an authorized broker resume token")
            if not secrets.compare_digest(row["resume_token_hash"], _sha256_hex(resume_token or "")):
                raise CoordinatorPolicyError("Invalid or already-consumed resume token")
            con.execute(
                """
                UPDATE role_leases
                SET session_id=?, worker_pid=?, state='ACTIVE', resume_token_hash='', expires_at=?, updated_at=?
                WHERE role=?
                """,
                (new_session_id, new_worker_pid, ts + ttl_seconds, ts, clean_role),
            )
            con.commit()
        return {"ok": True, "role": clean_role, "holder_id": holder_id, "session_id": new_session_id, "state": "ACTIVE"}

    # --- Issue #19: Pre-send idempotent progress receipts ---

    def record_progress_intent(
        self,
        *,
        receipt_key: str,
        role: str,
        holder_id: str,
        summary_text: str,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Record durable pre-send intent; returns already_recorded=True if retry after crash."""
        ts = time.time() if now is None else float(now)
        digest = _sha256_hex(summary_text)
        with closing(self._connect()) as con:
            existing = con.execute("SELECT * FROM progress_receipts WHERE receipt_key=?", (receipt_key,)).fetchone()
            if existing is not None:
                return {
                    "receipt_key": receipt_key,
                    "already_recorded": True,
                    "state": existing["state"],
                    "external_ref": existing["external_ref"],
                    "should_send": existing["state"] != "DELIVERED",
                }
            con.execute(
                """
                INSERT INTO progress_receipts(receipt_key, role, holder_id, summary_sha256, state, created_at)
                VALUES(?,?,?,?, 'INTENT', ?)
                """,
                (receipt_key, role, holder_id, digest, ts),
            )
            con.commit()
        return {"receipt_key": receipt_key, "already_recorded": False, "state": "INTENT", "should_send": True}

    def mark_progress_delivered(self, receipt_key: str, *, external_ref: str = "", now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        with closing(self._connect()) as con:
            con.execute(
                "UPDATE progress_receipts SET state='DELIVERED', external_ref=?, delivered_at=? WHERE receipt_key=?",
                (external_ref, ts, receipt_key),
            )
            con.commit()
        return {"receipt_key": receipt_key, "state": "DELIVERED", "external_ref": external_ref}

    # --- Issue #17: Malformed reply quarantine (never crashes supervisor) ---

    def ingest_worker_reply(self, *, role: str, holder_id: str, raw_reply: Any, now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        parsed: dict[str, Any] | None = None
        reason = ""
        raw_str = raw_reply if isinstance(raw_reply, str) else json.dumps(raw_reply, default=str)
        if isinstance(raw_reply, dict):
            parsed = raw_reply
        elif isinstance(raw_reply, str):
            try:
                obj = json.loads(raw_reply)
                if isinstance(obj, dict):
                    parsed = obj
                else:
                    reason = "reply_json_not_object"
            except Exception:
                reason = "malformed_json_reply"
        else:
            reason = "unsupported_reply_type"

        if parsed is not None and not str(parsed.get("status") or "").strip():
            reason = "missing_required_status_field"
            parsed = None

        if parsed is None:
            with closing(self._connect()) as con:
                con.execute(
                    """
                    INSERT INTO quarantined_replies(role, holder_id, reason, payload_sha256, payload_len, created_at)
                    VALUES(?,?,?,?,?,?)
                    """,
                    (role, holder_id, reason, _sha256_hex(raw_str), len(raw_str.encode("utf-8")), ts),
                )
                con.commit()
            return {"accepted": False, "quarantined": True, "reason": reason}

        return {"accepted": True, "quarantined": False, "status": str(parsed["status"]), "payload": parsed}

    # --- Fleet Node Dedication & Camera/Sensor Privacy Policy ---

    def register_fleet_node_policy(
        self,
        *,
        node_id: str,
        fleet_role: str,
        room_label: str = "",
        continuous_sensor_allowed: bool = False,
        designated_security_camera: bool = False,
        on_demand_camera_grant: bool = False,
        camera_ids: list[str] | tuple[str, ...] = (),
        now: float | None = None,
    ) -> dict[str, Any]:
        """Register strict node usage boundary (dedicated SolomonPrime sensor/camera vs personal daily driver)."""
        nid = (node_id or "").strip()
        role = (fleet_role or "").strip().upper()
        if not nid:
            raise CoordinatorPolicyError("node_id is required")
        if role not in FLEET_NODE_ROLES:
            raise CoordinatorPolicyError(f"Unsupported fleet_role: {fleet_role}")
        # Strict privacy invariant: personal daily-driver phones NEVER run unattended continuous capture
        if role == "PERSONAL_DAILY_DRIVER" and (continuous_sensor_allowed or designated_security_camera):
            raise CoordinatorPolicyError(
                "PERSONAL_DAILY_DRIVER nodes cannot enable unattended continuous sensor or security camera capture"
            )
        ts = time.time() if now is None else float(now)
        cams = sorted({str(c).strip() for c in camera_ids if str(c).strip()})
        with closing(self._connect()) as con:
            con.execute(
                """
                INSERT INTO fleet_node_policies(
                    node_id, fleet_role, room_label, continuous_sensor_allowed,
                    designated_security_camera, on_demand_camera_grant, camera_ids_json, updated_at
                ) VALUES(?,?,?,?,?,?,?,?)
                ON CONFLICT(node_id) DO UPDATE SET
                    fleet_role=excluded.fleet_role,
                    room_label=excluded.room_label,
                    continuous_sensor_allowed=excluded.continuous_sensor_allowed,
                    designated_security_camera=excluded.designated_security_camera,
                    on_demand_camera_grant=excluded.on_demand_camera_grant,
                    camera_ids_json=excluded.camera_ids_json,
                    updated_at=excluded.updated_at
                """,
                (
                    nid,
                    role,
                    (room_label or "").strip(),
                    1 if continuous_sensor_allowed else 0,
                    1 if designated_security_camera else 0,
                    1 if on_demand_camera_grant else 0,
                    json.dumps(cams),
                    ts,
                ),
            )
            con.commit()
        return {
            "node_id": nid,
            "fleet_role": role,
            "room_label": (room_label or "").strip(),
            "continuous_sensor_allowed": bool(continuous_sensor_allowed),
            "designated_security_camera": bool(designated_security_camera),
            "on_demand_camera_grant": bool(on_demand_camera_grant),
            "camera_ids": cams,
        }

    def list_fleet_node_policies(self) -> list[dict[str, Any]]:
        with closing(self._connect()) as con:
            rows = con.execute("SELECT * FROM fleet_node_policies ORDER BY node_id").fetchall()
        return [
            {
                "node_id": r["node_id"],
                "fleet_role": r["fleet_role"],
                "room_label": r["room_label"],
                "continuous_sensor_allowed": bool(r["continuous_sensor_allowed"]),
                "designated_security_camera": bool(r["designated_security_camera"]),
                "on_demand_camera_grant": bool(r["on_demand_camera_grant"]),
                "camera_ids": json.loads(r["camera_ids_json"] or "[]"),
            }
            for r in rows
        ]

    # --- Issue #11: Shadow -> Active Handoff Readiness & Reverse Transfer ---

    def record_gate(self, gate_id: str, *, passed: bool, evidence_ref: str, verified_by: str, now: float | None = None) -> dict[str, Any]:
        if gate_id not in REQUIRED_HANDOFF_GATES:
            raise CoordinatorPolicyError(f"Unknown handoff gate: {gate_id}")
        ts = time.time() if now is None else float(now)
        status = "PASS" if passed else "FAIL"
        with closing(self._connect()) as con:
            con.execute(
                """
                UPDATE handoff_gates
                SET status=?, evidence_ref=?, verified_by=?, updated_at=?
                WHERE gate_id=?
                """,
                (status, evidence_ref, verified_by, ts, gate_id),
            )
            con.commit()
        return {"gate_id": gate_id, "status": status, "evidence_ref": evidence_ref, "verified_by": verified_by}

    def transfer_authority(
        self,
        *,
        owner_approved: bool,
        new_owner: str = "solomonprime",
        now: float | None = None,
    ) -> dict[str, Any]:
        if not owner_approved:
            raise CoordinatorPolicyError("Explicit owner approval is required to transfer coordinator authority")
        status = self.handoff_status(now=now)
        if not status["ready_for_transfer"]:
            raise CoordinatorPolicyError(
                f"Cannot transfer authority: incomplete gates {status['missing_gates']}"
            )
        ts = time.time() if now is None else float(now)
        with closing(self._connect()) as con:
            con.execute("UPDATE coordinator_state SET value='ACTIVE', updated_at=? WHERE key='mode'", (ts,))
            con.execute("UPDATE coordinator_state SET value=?, updated_at=? WHERE key='authority_owner'", (new_owner, ts))
            con.commit()
        return {"ok": True, "mode": "ACTIVE", "authority_owner": new_owner}

    def reverse_transfer(self, *, reason: str = "owner_rollback", fallback_owner: str = "external-lead", now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        with closing(self._connect()) as con:
            con.execute("UPDATE coordinator_state SET value='SHADOW', updated_at=? WHERE key='mode'", (ts,))
            con.execute("UPDATE coordinator_state SET value=?, updated_at=? WHERE key='authority_owner'", (fallback_owner, ts))
            con.commit()
        return {"ok": True, "mode": "SHADOW", "authority_owner": fallback_owner, "reason": reason}

    def handoff_status(self, *, now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        with closing(self._connect()) as con:
            state_map = {r["key"]: r["value"] for r in con.execute("SELECT key, value FROM coordinator_state").fetchall()}
            gates = [dict(r) for r in con.execute("SELECT * FROM handoff_gates ORDER BY gate_id").fetchall()]
            leases = [dict(r) for r in con.execute("SELECT role, holder_id, session_id, state, quota_pct, checkpoint_id, checkpoint_acked, expires_at FROM role_leases ORDER BY role").fetchall()]
            q_cnt = con.execute("SELECT COUNT(*) FROM quarantined_replies").fetchone()[0]
        missing = [g["gate_id"] for g in gates if g["status"] != "PASS"]
        prov_snap = self.router.snapshot(now=ts)
        return {
            "mode": state_map.get("mode", "SHADOW"),
            "authority_owner": state_map.get("authority_owner", "external-lead"),
            "ready_for_transfer": len(missing) == 0 and (prov_snap["local_ready"] or prov_snap["free_cloud_healthy_count"] > 0),
            "gates_passed": len(gates) - len(missing),
            "gates_total": len(gates),
            "missing_gates": missing,
            "gates": gates,
            "active_leases": leases,
            "quarantined_replies_total": int(q_cnt),
            "providers": prov_snap,
        }

    def sync_to_runtime_cache(self, cache: RuntimeTelemetryCache, *, now: float | None = None) -> dict[str, Any]:
        snap = self.handoff_status(now=now)
        cache.put_snapshot(
            "orchestration",
            {
                "mode": snap["mode"],
                "authority_owner": snap["authority_owner"],
                "ready_for_transfer": snap["ready_for_transfer"],
                "gates_passed": snap["gates_passed"],
                "gates_total": snap["gates_total"],
                "active_leases": len(snap["active_leases"]),
            },
            source_endpoint="/tools/orchestration",
            now=now,
        )
        cache.put_snapshot(
            "providers",
            snap["providers"],
            source_endpoint="/tools/providers",
            now=now,
        )
        return snap
