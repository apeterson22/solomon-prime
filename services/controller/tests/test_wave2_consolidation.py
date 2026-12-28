"""Wave 2 Consolidation acceptance tests (Issues #12, #20, #22, #23, #24, #25)."""

from __future__ import annotations

import json
import sqlite3
from pathlib import Path

import pytest

from solomonprime.agent_registry import AgentRegistry
from solomonprime.capability_catalog import CapabilityDeclaration, CapabilityRegistry, build_default_catalog
from solomonprime.context_budget import (
    ContextBudgetError,
    coalesce_system_messages,
    select_relevant_tools,
)
from solomonprime.context_manager import AutomaticContextManager
from solomonprime.context_telemetry import ContextTelemetryStore, sanitize_telemetry_record
from solomonprime.energy import EnergyTracker
from solomonprime.gpu_attribution import GpuAttributionTracker
from solomonprime.memory_manager import MemoryPrincipal, PermanentMemoryManager
from solomonprime.openrouter_provider import OpenRouterFreeProvider, parse_free_openrouter_catalog
from solomonprime.openwebui_config_profile import build_profile_snapshot
from solomonprime.quota_adapter import ReadOnlyModelQuotaAdapter
from solomonprime.runtime_telemetry_cache import (
    RuntimeTelemetryCache,
    SOLOMON_RUNTIME_SNAPSHOT_SCHEMA,
    TELEMETRY_SECTIONS,
)


def test_runtime_telemetry_cache_wal_and_single_call_budget(tmp_path: Path) -> None:
    db_path = tmp_path / "runtime-telemetry-cache.db"
    cache = RuntimeTelemetryCache(db_path=db_path)

    with sqlite3.connect(db_path) as conn:
        mode = conn.execute("PRAGMA journal_mode").fetchone()[0]
    assert str(mode).lower() == "wal"

    # Reject SMB/network storage paths per Phase 10B/10C
    with pytest.raises(ValueError):
        RuntimeTelemetryCache(db_path="/mnt/smb/solomon/runtime-telemetry-cache.db")

    sample_sections = {
        "health": {"ok": True, "services_active": 7, "services_total": 7},
        "gpu": {"devices": [{"node": "controller-node", "name": "GTX 1070", "util_pct": 12}]},
        "dream_status": {"state": "idle", "last_run_ok": True},
        "orchestration": {"open_issues": 24, "active_leases": 3},
        "agents": {"registered": 18, "healthy": 18},
        "providers": {"local_ready": True, "paid_dispatch_enabled": False, "openrouter_free_count": 0},
    }
    for sec, payload in sample_sections.items():
        cache.put_snapshot(sec, payload, source_endpoint=f"/tools/{sec}", now=1000.0)

    snap = cache.get_aggregated_snapshot(now=1005.0, max_bytes=3200)
    assert len(snap["sections"]) == len(TELEMETRY_SECTIONS)
    assert all(snap["sections"][sec]["freshness"] == "fresh" for sec in TELEMETRY_SECTIONS)
    assert len(json.dumps(snap, separators=(",", ":")).encode("utf-8")) <= 3200
    assert SOLOMON_RUNTIME_SNAPSHOT_SCHEMA["function"]["name"] == "solomon_runtime_snapshot"

    summary = cache.format_compact_context_summary(now=1005.0)
    assert "health" in summary and "gpu" in summary


def test_poll_all_error_isolation(tmp_path: Path) -> None:
    cache = RuntimeTelemetryCache(db_path=tmp_path / "poller.db")
    calls: list[str] = []

    def ok_health() -> dict[str, object]:
        calls.append("health")
        return {"ok": True}

    def failing_gpu() -> dict[str, object]:
        calls.append("gpu")
        raise RuntimeError("gpu probe timeout")

    results = cache.poll_all({"health": ok_health, "gpu": failing_gpu}, now=1000.0)
    assert set(calls) == {"health", "gpu"}
    assert results["health"]["state"] == "HEALTHY"
    assert results["gpu"]["state"] != "HEALTHY"

    snap = cache.get_aggregated_snapshot(sections=["health", "gpu"], now=1002.0)
    assert snap["sections"]["health"]["freshness"] == "fresh"


def test_energy_tracker_wal_and_ted_wh_reconciliation(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        EnergyTracker(tmp_path / "energy.yaml", "/mnt/smb/energy.db")

    tracker = EnergyTracker(tmp_path / "energy.yaml", tmp_path / "energy.db")
    with sqlite3.connect(tmp_path / "energy.db") as conn:
        mode = conn.execute("PRAGMA journal_mode").fetchone()[0]
    assert str(mode).lower() == "wal"

    tracker.configure(
        {
            "utility": "Local Co-op",
            "provider_id": "local-coop",
            "schedule": "RS",
            "marginal_usd_per_kwh": 0.12,
            "fixed_service_charge_usd_per_month": 25.0,
            "effective_date": "2026-12-01",
            "updater_type": "manual",
        }
    )

    # Integrate 120W over 300s (0.01 kWh = 10 Wh => $0.0012 at $0.12/kWh)
    tracker.record_sample([{"source": "nvidia-smi", "device": "GPU0", "watts": 120.0}], now=1000.0)
    tracker.record_sample([{"source": "nvidia-smi", "device": "GPU0", "watts": 120.0}], now=1300.0)

    ted = tracker.ted_summary(now=1305.0)
    assert ted["state"] == "component_metered_estimate"
    assert ted["coverage"] == "component_metered_estimate"
    assert ted["live_watts"] == 120.0
    assert ted["wh_today"] == pytest.approx(10.0, rel=1e-4)
    assert ted["cost_usd_today"] == pytest.approx(0.0012, rel=1e-4)
    assert ted["whole_system_meter_present"] is False

    # Feed TED energy summary into RuntimeTelemetryCache under optional "energy" section
    cache = RuntimeTelemetryCache(db_path=tmp_path / "cache.db")
    cache.put_snapshot("energy", ted, source_endpoint="/tools/energy", now=1305.0)
    snap = cache.get_aggregated_snapshot(sections=["energy"], now=1306.0)
    assert snap["sections"]["energy"]["data"]["wh_today"] == pytest.approx(10.0, rel=1e-4)


def test_read_only_model_quota_adapter_and_cache_integration(tmp_path: Path) -> None:
    repo_root = Path(__file__).resolve().parents[3]
    registry_path = repo_root / "tools" / "model-quota" / "model-registry.yaml"
    assert registry_path.exists()

    state_file = tmp_path / "model-quota.json"
    state_payload = {
        "current_model": "ollama/qwen3.5:4b",
        "total_tokens_today": 12450,
        "total_requests_today": 17,
        "daily_cost": 0.0,
        "health_checks": {
            "openrouter/example:free": {"errors": 4, "total_calls": 5},
            "ollama/qwen3.5:4b": {"errors": 0, "total_calls": 12},
        },
    }
    state_file.write_text(json.dumps(state_payload), encoding="utf-8")
    before_bytes = state_file.read_bytes()

    adapter = ReadOnlyModelQuotaAdapter(registry_path=registry_path, state_path=state_file)
    snap = adapter.snapshot()
    assert snap["read_only"] is True
    assert snap["bypasses_broker_quota"] is False
    assert snap["registry_present"] is True
    assert snap["state_present"] is True
    assert snap["free_cloud_count"] >= 1
    assert snap["local_model_count"] >= 1
    assert snap["degraded_models"] == ["openrouter/example:free"]
    assert snap["daily_cost_usd"] == 0.0
    # Strictly read-only: state file untouched
    assert state_file.read_bytes() == before_bytes

    cache = RuntimeTelemetryCache(db_path=tmp_path / "quota-cache.db")
    cache.put_snapshot("quota", snap, source_endpoint="/tools/quota", now=2000.0)
    cached = cache.get_aggregated_snapshot(sections=["quota"], now=2001.0)
    assert cached["sections"]["quota"]["data"]["bypasses_broker_quota"] is False


def test_agent_registry_has_18_first_party_agents(tmp_path: Path) -> None:
    registry = AgentRegistry(db_path=tmp_path / "agents.db")
    registry.seed_default_agents()
    agents = registry.list_agents()
    assert len(agents) == 18


def test_openrouter_strict_free_only_catalog_and_paid_disabled(tmp_path: Path) -> None:
    raw_models = [
        {"id": "vendor/free-model:free", "name": "Free", "context_length": 32768, "pricing": {"prompt": "0", "completion": "0"}},
        {"id": "vendor/paid-model", "name": "Paid", "context_length": 32768, "pricing": {"prompt": "0.000001", "completion": "0.000002"}},
        {"id": "vendor/sneaky:free", "name": "Sneaky", "context_length": 32768, "pricing": {"prompt": "0", "completion": "0.000001"}},
    ]
    parsed = parse_free_openrouter_catalog(raw_models)
    assert len(parsed) == 1
    assert parsed[0]["id"] == "vendor/free-model:free"
    assert parsed[0]["verified_zero_price"] is True

    provider = OpenRouterFreeProvider(
        db_path=tmp_path / "openrouter.db",
        key_file=tmp_path / "missing.key",
        cloud_config_path=tmp_path / "missing.yaml",
        switches_path=tmp_path / "switches.json",
    )
    overview = provider.overview()
    assert overview["policy_mode"] == "free_only"
    assert overview["paid_fallback_allowed"] is False
    assert overview["billable_extras_allowed"] is False
    assert overview["ted_usage"]["zero_paid_spend_enforced"] is True


def test_gpu_attribution_prevents_cross_host_misattribution() -> None:
    tracker = GpuAttributionTracker()
    report = tracker.resolve(
        nodes=[
            {
                "node_id": "controller-node-01",
                "name": "controller-node",
                "status": "online",
                "gpus": [{"name": "NVIDIA GeForce GTX 1070", "pci_bus_id": "0000:01:00.0", "vram_total_mb": 8192}],
            },
            {
                "node_id": "compute-node-01",
                "name": "compute-node",
                "status": "online",
                "gpus": [{"name": "NVIDIA GeForce GTX 970", "pci_bus_id": "0000:02:00.0", "vram_total_mb": 4096}],
            },
        ]
    )
    devices = report["devices"]
    assert len(devices) == 2
    by_node = {d["node_name"]: d for d in devices}
    assert by_node["controller-node"]["name"] == "NVIDIA GeForce GTX 1070"
    assert by_node["compute-node"]["name"] == "NVIDIA GeForce GTX 970"
    assert by_node["controller-node"]["node_id"] != by_node["compute-node"]["node_id"]


def test_capability_catalog_defaults_to_disabled_unverified() -> None:
    catalog = build_default_catalog()
    assert catalog.summary()["total_registered"] > 0

    reg = CapabilityRegistry()
    decl = CapabilityDeclaration(
        capability_id="test.unverified.sensor",
        version="1.0.0",
        category="farm_sensor",
        description="Unverified integration",
        authorization_scopes=("read",),
        context_requirements={},
        input_schema={"type": "object", "properties": {}},
        output_schema={"type": "object", "properties": {}},
        estimated_token_cost=64,
        resource_requirements={"gpu": False},
        availability="available",
        privacy_classification="local_only_operator",
        supported_models=("local",),
        execution_timeout_s=5.0,
        side_effects="read_only",
        health_check="noop",
    )
    entry = reg.register(decl)
    assert entry.operational_status == "disabled_unverified"


def test_memory_manager_local_ssd_wal_and_acl_isolation(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        PermanentMemoryManager(db_path="/mnt/smb/solomon-memory.db")

    mm = PermanentMemoryManager(db_path=tmp_path / "solomon-memory.db")
    alice = MemoryPrincipal(user_id="alice", groups=("engineering",), is_admin=True)
    bob = MemoryPrincipal(user_id="bob", groups=("guest",), is_admin=False)

    rec = mm.put_memory(
        layer="semantic",
        owner_id="alice",
        content="Private engineering design note for Alice",
        title="Alpha design",
        project_space="alpha",
        household_scope="private",
    )
    assert rec["memory_id"]

    alice_hits = mm.search(alice, "engineering design", project_space="alpha")
    assert len(alice_hits["results"]) >= 1

    bob_hits = mm.search(bob, "engineering design", project_space="alpha")
    assert bob_hits["results"] == []


def test_context_manager_and_sanitized_telemetry(tmp_path: Path) -> None:
    # Single leading messages[0] invariant
    coalesced = coalesce_system_messages(
        [
            {"role": "system", "content": "System policy A"},
            {"role": "user", "content": "Hello"},
            {"role": "system", "content": "System policy B"},
        ]
    )
    assert coalesced[0]["role"] == "system"
    assert sum(1 for m in coalesced if m["role"] == "system") == 1

    assert issubclass(ContextBudgetError, Exception)

    # Selective tool loading keeps irrelevant tools out of context
    tools = [
        {"type": "function", "function": {"name": "solomon_runtime_snapshot", "description": "Read status health gpu"}},
        {"type": "function", "function": {"name": "unrelated_calendar_tool", "description": "Schedule dentist"}},
    ]
    selected = select_relevant_tools("Check system health and GPU status", tools, max_tools=1)
    assert len(selected) == 1
    assert selected[0]["function"]["name"] == "solomon_runtime_snapshot"

    telemetry = ContextTelemetryStore(db_path=tmp_path / "context-telemetry.db")
    mgr = AutomaticContextManager(state_dir=tmp_path / "ctx", telemetry_store=telemetry)
    long_directive = "Implement Wave 2 telemetry cleanly. " + ("detail " * 400)
    prepared, meta = mgr.prepare_request(
        {
            "messages": [
                {"role": "system", "content": "Follow security policy strictly."},
                {"role": "user", "content": long_directive},
            ],
            "tools": tools,
        },
        actor="owner",
        limit=2048,
        conversation_key="conv-wave2-test",
    )
    assert prepared["messages"][0]["role"] == "system"
    assert meta["prompt_tokens_estimated"] <= 2048

    sanitized = sanitize_telemetry_record(
        {
            "conversation_id": "conv-wave2-test",
            "prompt": "TOP SECRET USER PROMPT",
            "api_key": "sk-or-v1-secret123456",
            "prompt_tokens": 512,
        }
    )
    serialized = json.dumps(sanitized)
    assert "TOP SECRET USER PROMPT" not in serialized
    assert "sk-or-v1-secret123456" not in serialized


def test_openwebui_v014_profile_keeps_unsafe_native_features_disabled() -> None:
    snap = build_profile_snapshot("0.14.3")
    raw = json.dumps(snap)
    assert '"native_automations_enabled": false' in raw.lower()
    assert '"native_coding_agent_terminal": false' in raw.lower()


def test_runtime_telemetry_cache_nonblocking_timeout_and_strict_byte_cap(tmp_path: Path) -> None:
    import time as _time

    cache = RuntimeTelemetryCache(db_path=tmp_path / "edge.db")
    now = 1_798_435_000.0

    def slow_fetcher() -> dict[str, str]:
        _time.sleep(0.20)
        return {"overall_health": "HEALTHY"}

    t0 = _time.perf_counter()
    res = cache.poll_all({"health": slow_fetcher}, timeout_s=0.02, now=now)
    elapsed_ms = (_time.perf_counter() - t0) * 1000.0
    assert res["health"]["state"] == "TIMEOUT"
    assert elapsed_ms < 120.0, f"poll_all blocked: {elapsed_ms:.1f}ms"

    huge = "X" * 4500
    for sec in TELEMETRY_SECTIONS:
        cache.put_snapshot(
            sec,
            {"overall_health": huge, "mode": huge, "note": huge, "outstanding_alerts": [huge] * 5},
            now=now,
        )
    snap = cache.get_aggregated_snapshot(max_age_s=60.0, max_bytes=3200, now=now + 1.0)
    raw = json.dumps(snap, default=str, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    assert snap.get("compacted_for_budget") is True
    assert len(raw) <= 3200, f"exceeded 3200 bytes: got {len(raw)}"

