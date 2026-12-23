"""Public-safe unit tests for cross-host GPU attribution, CAD honesty, and service access matrix."""

from __future__ import annotations

import json
from pathlib import Path

from solomonprime.cad_visualization import _probe_binary
from solomonprime.command_deck import collect_command_deck_snapshot
from solomonprime.gpu_attribution import GpuAttributionTracker, normalize_pci
from solomonprime.service_access import build_service_access_matrix


def _synthetic_nodes(ts: float) -> list[dict]:
    return [
        {
            "node_id": "controller-node-01",
            "name": "controller-node",
            "role": "controller",
            "trust": "trusted",
            "last_seen": ts - 4.0,
            "snapshot": {
                "gpus": [
                    {"vendor": "amd", "name": "Synthetic AMD GPU", "vram_total_mb": 12272, "vram_free_mb": 2546, "temp_c": 42.0, "util_pct": 0.0, "pci": "0000:03:00.0"},
                    {"vendor": "nvidia", "name": "NVIDIA GeForce GTX 1070", "uuid": "GPU-00000000-0000-0000-0000-000000000002", "vram_total_mb": 8192, "vram_free_mb": 810, "temp_c": 46.0, "util_pct": 0.0, "pci": "00000000:04:00.0"},
                ]
            },
        },
        {
            "node_id": "workstation-node-01",
            "name": "workstation-node",
            "role": "node",
            "trust": "trusted",
            "last_seen": ts - 2.0,
            "snapshot": {
                "gpus": [
                    {"vendor": "nvidia", "name": "NVIDIA GeForce GTX 970", "uuid": "GPU-00000000-0000-0000-0000-000000000001", "vram_total_mb": 4096, "vram_free_mb": 3625, "temp_c": 37.0, "util_pct": 5.0, "pci": "00000000:01:00.0"},
                ]
            },
        },
        {
            "node_id": "storage-node-01",
            "name": "storage-node",
            "role": "node",
            "trust": "trusted",
            "last_seen": ts - 5.0,
            "snapshot": {"gpus": []},
        },
    ]


def test_gpu_attribution_disconnect_reordering_replay_conflict_and_recovery() -> None:
    assert normalize_pci("00000000:01:00.0") == "0000:01:00.0"
    tracker = GpuAttributionTracker(max_age_s=60.0)
    t0 = 1800000100.0

    r1 = tracker.resolve(_synthetic_nodes(t0), now=t0)
    wk = r1["workstation_reservation"]
    assert wk["verified"] is True
    assert wk["node_id"] == "workstation-node-01"
    assert wk["pci_bus_id"] == "0000:01:00.0"
    assert len(r1["inference_devices"]) == 2

    reordered = list(reversed(_synthetic_nodes(t0 + 10.0)))
    r2 = tracker.resolve(reordered, now=t0 + 10.0)
    assert r2["workstation_reservation"]["verified"] is True
    assert len(r2["workstation_reservation"]["trend"]) == 2

    no_wk = [n for n in _synthetic_nodes(t0 + 20.0) if n["node_id"] != "workstation-node-01"]
    r3 = tracker.resolve(no_wk, now=t0 + 20.0)
    assert r3["workstation_reservation"]["verified"] is False
    assert r3["workstation_reservation"]["status"] == "disconnected"
    assert "1070" not in json.dumps(r3["workstation_reservation"])

    stale_nodes = _synthetic_nodes(t0 + 20.0)
    stale_nodes[1]["last_seen"] = t0 - 120.0
    assert tracker.resolve(stale_nodes, now=t0 + 20.0)["workstation_reservation"]["freshness"] == "stale"

    replay_nodes = _synthetic_nodes(t0 + 25.0)
    replay_nodes[1]["last_seen"] = t0 - 1.0
    assert tracker.resolve(replay_nodes, now=t0 + 25.0)["workstation_reservation"]["freshness"] == "conflict"

    spoof_nodes = _synthetic_nodes(t0 + 30.0)
    spoof_nodes[1]["snapshot"]["gpus"][0]["name"] = "NVIDIA GeForce GTX 1070"
    assert tracker.resolve(spoof_nodes, now=t0 + 30.0)["workstation_reservation"]["verified"] is False

    assert tracker.resolve(_synthetic_nodes(t0 + 40.0), now=t0 + 40.0)["workstation_reservation"]["verified"] is True


def test_service_access_matrix_and_zero_fabricated_kg_fixtures(tmp_path: Path) -> None:
    snap = collect_command_deck_snapshot(
        broker=None,
        watch_state_path=tmp_path / "missing-watch.json",
        nodes_fetcher=lambda: _synthetic_nodes(1800000200.0),
    )
    assert snap["knowledge"].get("nodes", []) == []
    assert snap["knowledge"].get("simulated", False) is False

    mat = build_service_access_matrix(
        watchdog={"status": "unknown"},
        gpu_attribution=snap["gpu_attribution"],
        cad={"openscad": {"installed": True, "ready": False, "failure_class": "confinement_failure"}, "blender": {"installed": False, "ready": False}},
        cameras={"available": False, "device_count": 0},
        knowledge=snap["knowledge"],
        broker=snap["broker"],
        host_name="controller-node",
    )
    by_cap = {c["id"]: c["status"] for c in mat["capabilities"]}
    assert by_cap["watchdog"] == "stale_sample"
    assert by_cap["cad_openscad"] == "confinement_failure"
    assert by_cap["cad_blender"] == "absent_package"
    assert by_cap["cameras"] == "absent_hardware"
