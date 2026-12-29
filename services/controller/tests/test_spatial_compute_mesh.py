"""Unit tests for DistributedSpatialBrainMesh (4D wireframe fusion, compute sharding, replica sync)."""

from __future__ import annotations

from pathlib import Path

import pytest

from services.controller.solomonprime.spatial_compute_mesh import DistributedSpatialBrainMesh


def test_compute_dispatch_offloads_heavy_fusion_to_gpu_worker_and_reads_to_secondary(tmp_path: Path):
    mesh = DistributedSpatialBrainMesh(tmp_path / "spatial-primary.db")
    now = 1_798_600_000.0
    mesh.register_compute_node(node_id="ctrl-primary", tier="primary_brain", cpu_cores=8, gpu_vram_mb=8192, gpu_busy_pct=90.0, now=now)
    mesh.register_compute_node(node_id="ctrl-secondary", tier="secondary_brain", cpu_cores=8, gpu_vram_mb=0, now=now)
    mesh.register_compute_node(node_id="gpu-worker-1", tier="spatial_compute", cpu_cores=16, gpu_vram_mb=12288, gpu_busy_pct=10.0, now=now)
    mesh.register_compute_node(node_id="barn-tablet-1", tier="edge_collector", cpu_cores=4, now=now)

    # Heavy spatial fusion offloads to spatial_compute worker so primary LLM VRAM is untouched
    fusion_plan = mesh.plan_compute_dispatch("wall_fusion_solver", now=now)
    assert fusion_plan["ok"] is True
    assert fusion_plan["assigned_node_id"] == "gpu-worker-1"
    assert fusion_plan["assigned_tier"] == "spatial_compute"
    assert fusion_plan["fallback_used"] is False

    # Read scaling routes to secondary_brain
    read_plan = mesh.plan_compute_dispatch("knowledge_read_shard", now=now)
    assert read_plan["assigned_node_id"] == "ctrl-secondary"

    # Authoritative writes always stay on primary_brain
    write_plan = mesh.plan_compute_dispatch("authoritative_write", now=now)
    assert write_plan["assigned_node_id"] == "ctrl-primary"

    # If spatial_compute worker goes offline, gracefully falls back to secondary_brain
    mesh.register_compute_node(node_id="gpu-worker-1", tier="spatial_compute", healthy=False, now=now)
    fallback_plan = mesh.plan_compute_dispatch("rf_tomography", now=now)
    assert fallback_plan["ok"] is True
    assert fallback_plan["assigned_node_id"] == "ctrl-secondary"
    assert fallback_plan["fallback_used"] is True


def test_4d_wireframe_fusion_and_checksummed_secondary_brain_replication(tmp_path: Path):
    primary = DistributedSpatialBrainMesh(tmp_path / "primary.db")
    secondary = DistributedSpatialBrainMesh(tmp_path / "secondary.db")

    primary.upsert_wall_segment(
        label="Living Room North Sonic",
        zone="House Core",
        x1=-2.0,
        y1=3.0,
        x2=2.0,
        y2=3.0,
        provenance="sonic_echo",
        confidence=0.65,
        source_node="galaxy-s6",
        observed_at_s=1000.0,
    )
    primary.upsert_wall_segment(
        label="Living Room North WiFi",
        zone="House Core",
        x1=-1.8,
        y1=3.2,
        x2=2.1,
        y2=3.1,
        provenance="wifi_attenuation",
        confidence=0.55,
        source_node="asus-z01rd",
        observed_at_s=2000.0,
    )

    # 4D temporal query at t=1500 returns only the first observation
    snap_early = primary.query_4d_snapshot(at_timestamp_s=1500.0, zone="House Core")
    assert snap_early["wall_count"] == 1

    # Fuse multi-node observations into higher-confidence wireframe wall
    fused = primary.fuse_multi_node_walls(zone="House Core", now=3000.0)
    assert fused["ok"] is True
    assert fused["fused_created"] == 1
    assert fused["fused_walls"][0]["confidence"] > 0.80
    assert fused["fused_walls"][0]["provenance"] == "sonic_echo"

    # Export SHA-256 delta and replicate cleanly to secondary brain
    delta = primary.export_replica_delta(since_seq=0)
    assert delta["count"] == 3
    rep = secondary.apply_replica_delta(delta)
    assert rep["ok"] is True
    assert rep["applied"] == 3
    assert secondary.query_4d_snapshot(zone="House Core")["wall_count"] == 3

    # Tampered replica delta fails closed
    bad_delta = dict(delta)
    bad_delta["sha256"] = "0" * 64
    with pytest.raises(ValueError, match="SHA-256 mismatch"):
        secondary.apply_replica_delta(bad_delta)


def test_rejects_smb_sqlite_path():
    with pytest.raises(ValueError, match="local SSD only"):
        DistributedSpatialBrainMesh("/mnt/smb/solomon-spatial.db")


def test_reconstructs_objects_and_tracks_live_rf_and_vibration_motion_without_faking(tmp_path: Path):
    mesh = DistributedSpatialBrainMesh(tmp_path / "scene4d.db")
    t0 = 1_798_610_000.0
    mesh.register_compute_node(node_id="primary-1", tier="primary_brain", now=t0)
    mesh.register_compute_node(node_id="gpu-1", tier="spatial_compute", gpu_vram_mb=12288, now=t0)

    # Steady baseline RSSI samples -> ZERO fake motion tracks
    for dt in (0.0, 2.0, 4.0):
        mesh.ingest_signal_sample(node_id="galaxy-s6", target_key="ap-5ghz", zone="Living Room", rssi_dbm=-54.0, x_m=0.0, y_m=0.0, observed_at_s=t0 + dt)
    assert mesh.detect_live_motion_tracks(zone="Living Room", now=t0 + 5.0) == []

    # Person walks across 5GHz RF path (9 dB RSSI drop + footstep vibration) -> genuine 4D motion track!
    mesh.ingest_signal_sample(node_id="galaxy-s6", target_key="ap-5ghz", zone="Living Room", rssi_dbm=-63.5, x_m=1.2, y_m=0.5, observed_at_s=t0 + 6.0)
    mesh.ingest_signal_sample(node_id="asus-z01rd", target_key="ap-5ghz", zone="Living Room", rssi_dbm=-62.0, vibration_g=0.42, x_m=2.8, y_m=1.1, observed_at_s=t0 + 8.0)

    scene = mesh.build_4d_house_scene(
        brain_devices=[
            {
                "device_id": "tv-living",
                "display_name": "Living Room TV",
                "device_type": "TV_DISPLAY",
                "location_label": "Living Room",
                "x_meters": 0.0,
                "y_meters": 3.0,
                "z_meters": 1.1,
                "discovered_by": "Flip 5",
                "tagged_by": "Owner",
            }
        ],
        zone="Living Room",
        now=t0 + 10.0,
    )
    assert scene["stats"]["objects_total"] == 1
    assert scene["objects"][0]["wireframe_box_m"]["width"] == 1.20
    assert scene["stats"]["active_motion_tracks"] == 1
    track = scene["motion_tracks"][0]
    assert "rf_rssi_delta" in track["modalities"]
    assert "vibration" in track["modalities"]
    assert track["estimated_speed_mps"] > 0.5
    assert scene["compute_cluster"]["wall_fusion_route"]["assigned_node_id"] == "gpu-1"

