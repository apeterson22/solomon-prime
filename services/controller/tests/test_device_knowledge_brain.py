"""Tests for Device Knowledge Brain (Spatial Device Registry + Vector/FTS5/Graph Memory)."""

from __future__ import annotations

import json
import sqlite3
from pathlib import Path

import pytest

from solomonprime.device_knowledge_brain import (
    DeviceKnowledgeBrain,
    SOLOMON_DEVICE_BRAIN_SEARCH_SCHEMA,
    SOLOMON_DEVICE_BRAIN_UPSERT_SCHEMA,
)
from solomonprime.memory_manager import MemoryPrincipal, PermanentMemoryManager
from solomonprime.runtime_telemetry_cache import RuntimeTelemetryCache


def test_device_knowledge_brain_wal_and_smb_rejection(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        DeviceKnowledgeBrain("/mnt/smb/solomon/device-brain.db")

    db_path = tmp_path / "device-brain.db"
    brain = DeviceKnowledgeBrain(db_path=db_path, memory_db_path=tmp_path / "memory.db")
    with sqlite3.connect(db_path) as con:
        mode = con.execute("PRAGMA journal_mode").fetchone()[0]
    assert str(mode).lower() == "wal"
    assert SOLOMON_DEVICE_BRAIN_SEARCH_SCHEMA["function"]["name"] == "solomon_device_knowledge_search"
    assert SOLOMON_DEVICE_BRAIN_UPSERT_SCHEMA["function"]["name"] == "solomon_device_knowledge_upsert"


def test_upsert_tags_location_attribution_vector_search_and_graph(tmp_path: Path) -> None:
    mem = PermanentMemoryManager(tmp_path / "solomon-memory.db")
    brain = DeviceKnowledgeBrain(tmp_path / "device-brain.db", memory_manager=mem)

    owner = MemoryPrincipal(user_id="owner-1", groups=("household",), is_admin=True)
    household_member = MemoryPrincipal(user_id="member-2", groups=("household",), is_admin=False)
    outsider = MemoryPrincipal(user_id="guest-9", groups=("guests",), is_admin=False)

    # 1. Phone node discovers & tags a Biometric Ring in Living Room with calibrated 3D coords
    ring = brain.upsert_mapped_device(
        owner_id="owner-1",
        display_name="Smart Biometric Ring",
        device_type="BIOMETRIC_RING",
        hardware_fingerprint="ble-ring-sample-fingerprint-001",
        transport="ble",
        vendor_oui="SampleVendor",
        location_label="Living Room",
        floor_or_zone="Main Floor",
        x_meters=1.8,
        y_meters=2.4,
        z_meters=0.9,
        uncertainty_meters=0.35,
        position_provenance="calibrated_3d",
        position_verified=True,
        discovered_by="mobile-node-a",
        tagged_by="operator-primary",
        contact_alias="Primary Wearer",
        notes="Tracked near sofa table during BLE survey",
        tags=["wearable", "health"],
        capabilities=["heart_rate", "spo2", "battery"],
        service_uuids=["0000180d-0000-1000-8000-00805f9b34fb"],
        rf_metadata={"rssi_dbm": -58, "band": "2.4GHz", "wavelength_cm": 12.2},
        acl_groups=("household",),
        now=1000.0,
    )
    assert ring["device_id"].startswith("dev-")
    assert ring["discovered_by"] == "mobile-node-a"
    assert ring["tagged_by"] == "operator-primary"
    assert ring["location_label"] == "Living Room"
    assert ring["position_verified"] is True
    assert ring["memory_id"].startswith("mem-")

    # 2. Second phone discovers an unlocated Wi-Fi router in Office (must stay position_verified=False)
    router = brain.upsert_mapped_device(
        owner_id="owner-1",
        display_name="Office Mesh Router 5G",
        device_type="WIFI_ROUTER",
        hardware_fingerprint="wifi-ap-sample-002",
        transport="wifi",
        location_label="Home Office",
        floor_or_zone="Upper Floor",
        position_provenance="unlocated_signal",
        position_verified=True,  # Should be forced False because no calibrated coords!
        discovered_by="mobile-node-b",
        tagged_by="operator-secondary",
        rf_metadata={"rssi_dbm": -44, "frequency_mhz": 5180, "channel": 36, "band": "5GHz"},
        acl_groups=("household",),
        now=1010.0,
    )
    assert router["position_verified"] is False
    assert router["position_provenance"] == "unlocated_signal"

    # 3. Hybrid natural-language vector + FTS5 search finds the ring by location + synonym + actor
    hit = brain.search_devices(household_member, "wearable biometric ring in living room found by mobile-node-a")
    assert hit["count"] >= 1
    assert hit["results"][0]["device_id"] == ring["device_id"]
    assert hit["results"][0]["discovered_by"] == "mobile-node-a"
    assert hit["results"][0]["tagged_by"] == "operator-primary"
    # Knowledge graph edges should connect device -> location, discoverer, tagger, device-type
    edge_targets = {e["target"] for e in hit["graph_neighbors"]}
    assert "location:Living Room" in edge_targets
    assert "discovered-by:mobile-node-a" in edge_targets
    assert "tagged-by:operator-primary" in edge_targets

    # 4. Faceted filter by tagged_by & 3D proximity works accurately
    by_tagger = brain.search_devices(owner, tagged_by="operator-secondary")
    assert [r["device_id"] for r in by_tagger["results"]] == [router["device_id"]]

    near = brain.search_devices(owner, near_xyz=(2.0, 2.5, 1.0, 1.0))
    assert [r["device_id"] for r in near["results"]] == [ring["device_id"]]
    assert near["results"][0]["distance_meters"] < 1.0

    # 5. Strict ACL enforcement: outsider receives ZERO devices
    denied = brain.search_devices(outsider, "biometric ring living room")
    assert denied["count"] == 0
    assert brain.get_device(outsider, ring["device_id"]) is None

    # 6. Re-sighting by another node preserves original discovered_by while updating tagged_by & version
    updated = brain.upsert_mapped_device(
        owner_id="owner-1",
        display_name="Smart Biometric Ring",
        device_type="BIOMETRIC_RING",
        hardware_fingerprint="ble-ring-sample-fingerprint-001",
        transport="ble",
        location_label="Bedroom Nightstand",
        discovered_by="mobile-node-c",
        tagged_by="operator-curator",
        now=1100.0,
    )
    assert updated["device_id"] == ring["device_id"]
    assert updated["discovered_by"] == "mobile-node-a"  # Original finder preserved!
    assert updated["last_seen_by"] == "mobile-node-c"
    assert updated["tagged_by"] == "operator-curator"
    assert updated["location_label"] == "Bedroom Nightstand"
    assert updated["sighting_count"] == 2
    assert updated["version"] == 2
    assert updated["memory_id"] != ring["memory_id"]  # Superseded cleanly in PermanentMemoryManager

    detail = brain.get_device(owner, ring["device_id"])
    assert detail is not None
    assert len(detail["recent_sightings"]) == 2

    # 7. PermanentMemoryManager direct search (used by all of SolomonPrime chat/agents) recalls the device!
    brain_recall = mem.search(household_member, "Bedroom Nightstand biometric ring operator-curator")
    assert brain_recall["count"] >= 1
    assert any("Bedroom Nightstand" in r["excerpt"] for r in brain_recall["results"])

    # 8. Global awareness sync into RuntimeTelemetryCache obeys strict UTF-8 byte budget
    cache = RuntimeTelemetryCache(tmp_path / "telemetry.db")
    summary = brain.sync_to_runtime_cache(cache, household_member, max_bytes=1200, now=1200.0)
    assert summary["total_mapped_devices"] == 2
    assert len(json.dumps(summary, separators=(",", ":")).encode("utf-8")) <= 1200
    cached = cache.get_aggregated_snapshot(sections=["mapped_devices"], now=1205.0)
    assert cached["sections"]["mapped_devices"]["data"]["total_mapped_devices"] == 2

    # 9. Verify zero automatic training flag on stored spatial memories
    with sqlite3.connect(tmp_path / "solomon-memory.db") as con:
        rows = con.execute("SELECT allow_training FROM memories WHERE project_space='device-knowledge-brain'").fetchall()
    assert rows and all(r[0] == 0 for r in rows)
