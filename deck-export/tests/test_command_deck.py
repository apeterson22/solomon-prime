"""Unit and API tests for Phase 9A Command Deck, camera honesty, and Blender/OpenSCAD integration."""

from __future__ import annotations

from pathlib import Path
import pytest

from solomonprime.cad_visualization import (
    DEFAULT_SOLOMON_NODE_SCAD,
    build_broker_cad_job_manifest,
    discover_cad_engines,
)
from solomonprime.camera_preview import CameraPreviewManager, discover_cameras
from solomonprime.command_deck import (
    CommandDeckStore,
    VERIFIED_NAVIGATION_DIRECTORY,
    collect_command_deck_snapshot,
    search_navigation,
)


def test_navigation_directory_role_filtering_and_verified_routes():
    assert len(VERIFIED_NAVIGATION_DIRECTORY) >= 15
    assert all(item["verified_route"] is True for item in VERIFIED_NAVIGATION_DIRECTORY)

    admin_items = search_navigation("admin", role="admin")
    user_items = search_navigation("admin", role="user")
    assert any(i["id"] == "owui-admin-users" for i in admin_items)
    assert not any(i["role"] == "admin" for i in user_items)

    voice_hits = search_navigation("piper", role="user")
    assert any(i["id"] == "deck-voice" for i in voice_hits)


def test_command_deck_store_projects_conversations_and_preferences(tmp_path: Path):
    store = CommandDeckStore(tmp_path / "deck.db")

    # Project spaces are strictly owner-scoped
    p_operator = store.create_project("operator", "Ops Space", default_agent="codex", pinned=True)
    store.create_project("member", "Member Space")
    assert [p["name"] for p in store.list_projects("operator")] == ["Ops Space"]
    assert [p["name"] for p in store.list_projects("member")] == ["Member Space"]

    # Persistent conversation organization + agent/model/project filtering
    store.upsert_conversation(
        "operator",
        "c1",
        title="Voice Latency Audit",
        project_id=p_operator["id"],
        model="solomonprime-local",
        agent="agy",
        folder="Voice",
        tags=["Piper", "Whisper"],
        pinned=True,
    )
    store.upsert_conversation(
        "operator",
        "c2",
        title="Broker Review",
        project_id=p_operator["id"],
        model="Solomon Prime Pilot",
        agent="codex",
        folder="Ops",
        tags=["broker"],
    )
    assert [c["chat_id"] for c in store.list_conversations("operator", agent="agy")] == ["c1"]
    assert [c["chat_id"] for c in store.list_conversations("operator", model="Solomon Prime Pilot")] == ["c2"]
    assert [c["chat_id"] for c in store.list_conversations("operator", query="whisper")] == ["c1"]
    assert store.list_conversations("member") == []

    # Configurable panels & themes persist cleanly
    prefs = store.save_preferences(
        "operator",
        {
            "theme": "light",
            "panel_order": ["gpu-workstation", "fleet-health"],
            "hidden_panels": ["media-cad"],
            "voice_preset": "solomon-calm",
        },
    )
    assert prefs["theme"] == "light"
    assert prefs["panel_order"][:2] == ["gpu-workstation", "fleet-health"]
    assert prefs["hidden_panels"] == ["media-cad"]
    assert prefs["voice_preset"] == "solomon-calm"

    with pytest.raises(ValueError):
        store.save_preferences("operator", {"theme": "invalid-theme"})


def test_camera_honesty_and_explicit_consent(tmp_path: Path):
    empty_dev = tmp_path / "dev_empty"
    empty_dev.mkdir()
    inv = discover_cameras(dev_root=empty_dev, sys_v4l_root=tmp_path / "sys_empty")
    assert inv["simulated"] is False
    assert inv["available"] is False
    assert inv["devices"] == []

    mgr = CameraPreviewManager(dev_root=empty_dev, sys_v4l_root=tmp_path / "sys_empty")
    assert mgr.status()["indicator"] == "NO_CAMERA_ATTACHED"
    with pytest.raises(PermissionError):
        mgr.authorize_capture("/dev/video0", operator="operator", explicit_consent=False)
    with pytest.raises(FileNotFoundError):
        mgr.authorize_capture("/dev/video0", operator="operator", explicit_consent=True)

    # Mock attached device node validates explicit consent + capture indicator + stop
    fake_dev = tmp_path / "dev_cam"
    fake_dev.mkdir()
    (fake_dev / "video0").write_bytes(b"")
    fake_sys = tmp_path / "sys_cam" / "video0"
    fake_sys.mkdir(parents=True)
    (fake_sys / "name").write_text("USB Test Cam\n", encoding="utf-8")

    mgr2 = CameraPreviewManager(dev_root=fake_dev, sys_v4l_root=tmp_path / "sys_cam")
    assert mgr2.status()["indicator"] == "READY_STANDBY"
    sess = mgr2.authorize_capture(str(fake_dev / "video0"), operator="operator", explicit_consent=True)
    assert sess["indicator_visible"] is True
    assert mgr2.status()["capture_active"] is True
    assert mgr2.status()["indicator"] == "CAPTURE_ACTIVE"
    mgr2.stop_capture(str(fake_dev / "video0"))
    assert mgr2.status()["capture_active"] is False


def test_cad_engine_discovery_and_broker_manifest():
    info = discover_cad_engines()
    assert info["simulated"] is False
    assert "blender" in info and "openscad" in info

    m = build_broker_cad_job_manifest(kind="openscad", source=DEFAULT_SOLOMON_NODE_SCAD, actor="operator")
    assert m["kind"] == "openscad"
    assert m["allow_network"] is False
    with pytest.raises(ValueError):
        build_broker_cad_job_manifest(kind="shell", source="id")


def test_snapshot_never_fabricates_live_telemetry(tmp_path: Path):
    snap = collect_command_deck_snapshot(
        broker=None,
        watch_state_path=tmp_path / "missing-watch.json",
        camera_manager=CameraPreviewManager(dev_root=tmp_path, sys_v4l_root=tmp_path),
    )
    assert snap["watchdog"]["status"] == "unknown"
    assert snap["fleet"]["source"] == "unavailable"
    assert snap["broker"]["source"] == "unavailable"
    assert snap["spatial"]["simulated"] is False
    assert snap["spatial"]["mmwave_attached"] is False
