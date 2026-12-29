from __future__ import annotations

from pathlib import Path
import pytest

from solomonprime.mobile_ota_distribution import (
    MobileOtaError,
    MobileOtaStore,
    compute_file_sha256,
)


def _make_fake_apk(path: Path, payload: bytes = b"PK\x03\x04" + b"solomonprime-apk-body" * 16) -> Path:
    path.write_bytes(payload)
    return path


def test_mobile_ota_store_refuses_smb_paths() -> None:
    with pytest.raises(MobileOtaError):
        MobileOtaStore("/mnt/smb/solomon-ota")


def test_publish_and_resolve_verified_apk(tmp_path: Path) -> None:
    store = MobileOtaStore(tmp_path / "ota")
    src = _make_fake_apk(tmp_path / "build.apk")
    expected_sha = compute_file_sha256(src)

    entry = store.publish_apk(
        flavor="standardRemote",
        source_apk=src,
        version_name="2026.12.29",
        version_code=48,
        git_sha="1e8f427ff",
        release_notes="Dark Knight Sonar Matrix + Wireless OTA",
    )
    assert entry["sha256"] == expected_sha
    assert entry["flavor"] == "standardRemote"

    manifest = store.read_manifest()
    assert manifest["published_count"] == 1
    assert "standardRemote" in manifest["flavors"]

    resolved_path, resolved_entry = store.resolve_verified_apk("standardRemote")
    assert resolved_path.is_file()
    assert resolved_entry["sha256"] == expected_sha


def test_rejects_invalid_flavor_non_apk_and_tampered_artifact(tmp_path: Path) -> None:
    store = MobileOtaStore(tmp_path / "ota")
    src = _make_fake_apk(tmp_path / "good.apk")

    with pytest.raises(MobileOtaError):
        store.publish_apk(flavor="../evil", source_apk=src, version_name="1.0", version_code=1)

    bad = tmp_path / "not_an_apk.bin"
    bad.write_bytes(b"NOT_ZIP_HEADER" * 10)
    with pytest.raises(MobileOtaError):
        store.publish_apk(flavor="rootedEdge", source_apk=bad, version_name="1.0", version_code=1)

    store.publish_apk(flavor="rootedEdge", source_apk=src, version_name="1.0", version_code=1)
    # Tamper on-disk APK and confirm resolve_verified_apk fails closed
    on_disk = tmp_path / "ota" / "solomonprime-rootedEdge.apk"
    on_disk.write_bytes(b"PK\x03\x04" + b"tampered-bytes" * 20)
    with pytest.raises(MobileOtaError):
        store.resolve_verified_apk("rootedEdge")
