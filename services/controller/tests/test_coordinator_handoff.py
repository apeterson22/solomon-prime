"""Tests for Coordinator Handoff (#8/#9/#11/#16/#17/#19/#24) & Strict Free-Model Router."""

from __future__ import annotations

import sqlite3
from pathlib import Path

import pytest

from solomonprime.coordinator_handoff import (
    CoordinatorHandoffManager,
    CoordinatorPolicyError,
    FreeModelCoordinatorRouter,
    REQUIRED_HANDOFF_GATES,
)
from solomonprime.runtime_telemetry_cache import RuntimeTelemetryCache


def test_free_model_router_prefers_local_and_locks_out_paid_models() -> None:
    with pytest.raises(CoordinatorPolicyError):
        FreeModelCoordinatorRouter(paid_dispatch_enabled=True)

    router = FreeModelCoordinatorRouter(
        local_models=[
            {"id": "qwen2.5-coder:14b", "context_length": 32768, "supports_tools": True, "supports_coding": True},
            {"id": "qwen3.5:9b", "context_length": 32768, "supports_tools": True},
        ],
        free_cloud_models=[
            {"id": "vendor/big-free:free", "name": "Big Free", "context_length": 262144, "supported_parameters": ["tools"], "pricing": {"prompt": "0", "completion": "0"}},
            {"id": "vendor/paid-trap", "name": "Paid Trap", "context_length": 1000000, "supported_parameters": ["tools"], "pricing": {"prompt": "0.000002", "completion": "0.000004"}},
            {"id": "vendor/backup-free:free", "name": "Backup Free", "context_length": 200000, "supported_parameters": ["tools"], "pricing": {"prompt": "0", "completion": "0"}},
        ],
    )

    # 1. Local coding model preferred when local context fits
    r1 = router.select_route(task_kind="code_fix", min_context_tokens=16000, prefer_coding=True, now=1000.0)
    assert r1["ok"] is True
    assert r1["tier"] == "local"
    assert r1["model_id"] == "qwen2.5-coder:14b"
    assert r1["cost_usd_estimate"] == 0.0

    # 2. Large context (>32k) fails over strictly to verified $0.00 free cloud model (never paid-trap!)
    r2 = router.select_route(task_kind="repo_audit", min_context_tokens=128000, now=1000.0)
    assert r2["ok"] is True
    assert r2["tier"] == "free_cloud"
    assert r2["model_id"] == "vendor/big-free:free"
    assert r2["paid_dispatch_enabled"] is False

    # 3. Circuit breaker trips after 3 errors -> fails over cleanly to backup free model
    for _ in range(3):
        router.record_outcome("vendor/big-free:free", ok=False, error="HTTP 429", now=1005.0)
    r3 = router.select_route(task_kind="repo_audit", min_context_tokens=128000, now=1010.0)
    assert r3["ok"] is True
    assert r3["model_id"] == "vendor/backup-free:free"

    # 4. If all free cloud models trip & local too small -> clean refusal, ZERO paid fallback
    for _ in range(3):
        router.record_outcome("vendor/backup-free:free", ok=False, error="HTTP 503", now=1012.0)
    r4 = router.select_route(task_kind="repo_audit", min_context_tokens=128000, now=1015.0)
    assert r4["ok"] is False
    assert r4["paid_dispatch_enabled"] is False


def test_coordinator_leases_rebind_idempotency_quarantine_and_shadow_handoff(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        CoordinatorHandoffManager("/mnt/smb/solomon/coord.db")

    router = FreeModelCoordinatorRouter(
        local_models=[{"id": "qwen2.5-coder:14b", "context_length": 32768, "supports_tools": True}],
        free_cloud_models=[
            {"id": "openrouter/free", "name": "Free Router", "context_length": 200000, "pricing": {"prompt": "0", "completion": "0"}},
        ],
    )
    db_path = tmp_path / "coord.db"
    mgr = CoordinatorHandoffManager(db_path=db_path, router=router)

    with sqlite3.connect(db_path) as con:
        assert str(con.execute("PRAGMA journal_mode").fetchone()[0]).lower() == "wal"

    # #16: Exclusive 1-worker-per-role lease
    lease = mgr.claim_role_lease(role="integrator", holder_id="worker-a", session_id="sess-1", now=1000.0)
    assert lease["state"] == "ACTIVE"
    with pytest.raises(CoordinatorPolicyError):
        mgr.claim_role_lease(role="integrator", holder_id="worker-b", session_id="sess-2", now=1010.0)

    # #9 / T19: 98% quota hold -> broker-only resume token -> authenticated rebind (single-use)
    held = mgr.checkpoint_and_hold(role="integrator", holder_id="worker-a", quota_pct=98.5, checkpoint_id="ckpt-001", acknowledged=True, now=1020.0)
    assert held["state"] == "HELD_CHECKPOINT"

    with pytest.raises(CoordinatorPolicyError):
        mgr.authorize_broker_resume(role="integrator", expected_checkpoint_id="ckpt-001", fresh_quota_pct=98.2, now=1030.0)

    auth = mgr.authorize_broker_resume(role="integrator", expected_checkpoint_id="ckpt-001", fresh_quota_pct=12.0, now=1040.0)
    tok = auth["resume_token"]

    # Spoofed holder rejected
    with pytest.raises(CoordinatorPolicyError):
        mgr.rebind_worker_session(role="integrator", holder_id="spoof-x", new_session_id="sess-bad", resume_token=tok, now=1045.0)

    rebound = mgr.rebind_worker_session(role="integrator", holder_id="worker-a", new_session_id="sess-2", resume_token=tok, now=1050.0)
    assert rebound["state"] == "ACTIVE"
    assert rebound["session_id"] == "sess-2"

    # Replay of consumed token rejected
    with pytest.raises(CoordinatorPolicyError):
        mgr.rebind_worker_session(role="integrator", holder_id="worker-a", new_session_id="sess-3", resume_token=tok, now=1055.0)

    # #19: Pre-send idempotent progress receipts prevent duplicates after crash
    i1 = mgr.record_progress_intent(receipt_key="pr-43-step-1", role="integrator", holder_id="worker-a", summary_text="Verified build", now=1060.0)
    assert i1["should_send"] is True and i1["already_recorded"] is False
    mgr.mark_progress_delivered("pr-43-step-1", external_ref="comment-999", now=1061.0)
    i2 = mgr.record_progress_intent(receipt_key="pr-43-step-1", role="integrator", holder_id="worker-a", summary_text="Verified build", now=1062.0)
    assert i2["already_recorded"] is True and i2["should_send"] is False

    # #17: Malformed reply quarantined without crashing supervisor
    bad = mgr.ingest_worker_reply(role="integrator", holder_id="worker-a", raw_reply="{truncated json", now=1070.0)
    assert bad["accepted"] is False and bad["quarantined"] is True
    good = mgr.ingest_worker_reply(role="integrator", holder_id="worker-a", raw_reply='{"status":"ok","done":true}', now=1071.0)
    assert good["accepted"] is True

    # #11: Shadow -> Active handoff gate requires all gates + explicit owner approval + supports reverse transfer
    assert mgr.handoff_status(now=1080.0)["mode"] == "SHADOW"
    with pytest.raises(CoordinatorPolicyError):
        mgr.transfer_authority(owner_approved=True, now=1080.0)

    for g in REQUIRED_HANDOFF_GATES:
        mgr.record_gate(g, passed=True, evidence_ref=f"ev-{g}", verified_by="independent-verifier", now=1085.0)

    with pytest.raises(CoordinatorPolicyError):
        mgr.transfer_authority(owner_approved=False, now=1086.0)

    active = mgr.transfer_authority(owner_approved=True, new_owner="solomonprime", now=1090.0)
    assert active["mode"] == "ACTIVE"

    # Sync to RuntimeTelemetryCache
    cache = RuntimeTelemetryCache(tmp_path / "telemetry.db")
    snap = mgr.sync_to_runtime_cache(cache, now=1095.0)
    assert snap["mode"] == "ACTIVE"
    cached = cache.get_aggregated_snapshot(sections=["orchestration", "providers"], now=1096.0)
    assert cached["sections"]["orchestration"]["data"]["mode"] == "ACTIVE"
    assert cached["sections"]["providers"]["data"]["paid_dispatch_enabled"] is False

    # Reverse transfer restores SHADOW immediately
    rev = mgr.reverse_transfer(reason="owner_takeback", now=1100.0)
    assert rev["mode"] == "SHADOW"

    # Fleet node dedication policy: dedicated sensor/kiosk allowed continuous; personal daily driver strictly blocked
    dedicated = mgr.register_fleet_node_policy(
        node_id="edge-sensor-node-1",
        fleet_role="DEDICATED_SENSOR_NODE",
        room_label="Secondary Room",
        continuous_sensor_allowed=True,
        camera_ids=["rear-0", "front-1"],
        now=1110.0,
    )
    assert dedicated["continuous_sensor_allowed"] is True
    with pytest.raises(CoordinatorPolicyError):
        mgr.register_fleet_node_policy(
            node_id="personal-phone-1",
            fleet_role="PERSONAL_DAILY_DRIVER",
            continuous_sensor_allowed=True,
            now=1115.0,
        )
    personal = mgr.register_fleet_node_policy(
        node_id="personal-phone-1",
        fleet_role="PERSONAL_DAILY_DRIVER",
        continuous_sensor_allowed=False,
        on_demand_camera_grant=False,
        now=1116.0,
    )
    assert personal["fleet_role"] == "PERSONAL_DAILY_DRIVER"
    assert len(mgr.list_fleet_node_policies()) == 2
