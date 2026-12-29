"""SolomonPrime Local-SSD Mobile OTA APK Registry & Distribution Router.

Allows SolomonPrime's primary controller to publish and serve SHA-256-verified Android builds
(`standardRemote` for phones/tablets and `rootedEdge` for API-24+ dedicated edge nodes)
over authenticated LAN or Tailscale HTTPS so wireless rooms/barns stay updated without USB.

Enforces Phase 10B/10C architectural rules:
  - Local-SSD storage only (refuses SMB/CIFS mounts).
  - Strict flavor allowlist (`standardRemote`, `rootedEdge`) — blocks path traversal.
  - Verifies ZIP/APK magic (`PK`) and recomputes SHA-256 digest before publishing & serving.
  - Zero binary `.apk` files in Git; runtime artifacts live under `/var/lib/solomonprime/ota/`.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import tempfile
import time
from pathlib import Path
from typing import Any, Callable

_SMB_PATH_RE = re.compile(r"(^//|^smb://|/mnt/smb|/mnt/cifs|/media/smb)", re.I)
_FLAVOR_TO_FILENAME: dict[str, str] = {
    "standardRemote": "solomonprime-standardRemote.apk",
    "rootedEdge": "solomonprime-rootedEdge.apk",
}
ALLOWED_OTA_FLAVORS: frozenset[str] = frozenset(_FLAVOR_TO_FILENAME.keys())
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


class MobileOtaError(ValueError):
    """Raised when an OTA publish or download violates flavor, path, or integrity checks."""


def compute_file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def verify_apk_magic(path: Path) -> bool:
    if not path.is_file() or path.stat().st_size < 64:
        return False
    with path.open("rb") as f:
        head = f.read(4)
    return head[:2] == b"PK"


class MobileOtaStore:
    """Manages SHA-256-verified mobile APK artifacts and manifest.json on local SSD."""

    def __init__(self, ota_dir: Path | str) -> None:
        raw = str(ota_dir)
        if _SMB_PATH_RE.search(raw):
            raise MobileOtaError(f"MobileOtaStore must reside on local SSD, not SMB/CIFS: {raw}")
        self.ota_dir = Path(ota_dir)
        self.ota_dir.mkdir(parents=True, exist_ok=True)
        self.manifest_path = self.ota_dir / "manifest.json"

    def read_manifest(self) -> dict[str, Any]:
        if not self.manifest_path.is_file():
            return {"ok": True, "published_count": 0, "flavors": {}, "updated_at_s": None}
        try:
            data = json.loads(self.manifest_path.read_text(encoding="utf-8"))
            flavors = data.get("flavors") if isinstance(data.get("flavors"), dict) else {}
            return {
                "ok": True,
                "published_count": len(flavors),
                "flavors": flavors,
                "updated_at_s": data.get("updated_at_s"),
            }
        except Exception:
            return {"ok": True, "published_count": 0, "flavors": {}, "updated_at_s": None}

    def publish_apk(
        self,
        *,
        flavor: str,
        source_apk: Path | str,
        version_name: str,
        version_code: int,
        git_sha: str = "",
        release_notes: str = "",
        now: float | None = None,
    ) -> dict[str, Any]:
        clean_flavor = (flavor or "").strip()
        target_name = _FLAVOR_TO_FILENAME.get(clean_flavor)
        if target_name is None:
            raise MobileOtaError(f"Unsupported OTA flavor '{clean_flavor}'; allowed={sorted(ALLOWED_OTA_FLAVORS)}")
        canonical_flavor = "rootedEdge" if clean_flavor == "rootedEdge" else "standardRemote"
        src = Path(source_apk)
        if not verify_apk_magic(src):
            raise MobileOtaError(f"Refusing non-APK or empty artifact: {src}")

        ts = time.time() if now is None else float(now)
        digest = compute_file_sha256(src)
        size_bytes = src.stat().st_size
        target_path = self.ota_dir / target_name

        # Atomic copy onto same directory so active readers never see a half-written APK
        fd, tmp_str = tempfile.mkstemp(prefix=f".{target_name}.", dir=str(self.ota_dir))
        os.close(fd)
        tmp_path = Path(tmp_str)
        try:
            shutil.copyfile(src, tmp_path)
            os.chmod(tmp_path, 0o600)
            if compute_file_sha256(tmp_path) != digest:
                raise MobileOtaError("Post-copy SHA-256 verification failed")
            os.replace(tmp_path, target_path)
        finally:
            if tmp_path.exists():
                tmp_path.unlink(missing_ok=True)

        current = self.read_manifest()
        flavors = dict(current.get("flavors") or {})
        entry = {
            "flavor": canonical_flavor,
            "filename": target_name,
            "version_name": str(version_name).strip() or "0.0.0",
            "version_code": int(version_code),
            "git_sha": str(git_sha).strip()[:40],
            "sha256": digest,
            "size_bytes": int(size_bytes),
            "published_at_s": ts,
            "release_notes": str(release_notes).strip()[:500],
            "download_path": f"/api/v1/mobile/ota/download/{canonical_flavor}",
        }
        flavors[canonical_flavor] = entry
        manifest_doc = {
            "ok": True,
            "published_count": len(flavors),
            "updated_at_s": ts,
            "flavors": flavors,
        }
        m_tmp = self.ota_dir / ".manifest.json.tmp"
        m_tmp.write_text(json.dumps(manifest_doc, indent=2, sort_keys=True), encoding="utf-8")
        os.chmod(m_tmp, 0o600)
        os.replace(m_tmp, self.manifest_path)
        return entry

    def resolve_verified_apk(self, flavor: str) -> tuple[Path, dict[str, Any]]:
        clean_flavor = (flavor or "").strip()
        if clean_flavor == "rootedEdge":
            canonical_flavor = "rootedEdge"
            apk_path = (self.ota_dir / "solomonprime-rootedEdge.apk").resolve()
        elif clean_flavor == "standardRemote":
            canonical_flavor = "standardRemote"
            apk_path = (self.ota_dir / "solomonprime-standardRemote.apk").resolve()
        else:
            raise MobileOtaError("Unsupported OTA flavor")
        manifest = self.read_manifest()
        entry = (manifest.get("flavors") or {}).get(canonical_flavor)
        if not isinstance(entry, dict):
            raise FileNotFoundError(f"No published OTA build for flavor '{canonical_flavor}'")
        expected_sha = str(entry.get("sha256") or "").lower()
        if not _SHA256_RE.match(expected_sha):
            raise MobileOtaError("Corrupt manifest SHA-256")
        if apk_path.parent != self.ota_dir.resolve() or not apk_path.is_file():
            raise FileNotFoundError(f"APK file missing for flavor '{canonical_flavor}'")
        actual_sha = compute_file_sha256(apk_path)
        if actual_sha != expected_sha:
            raise MobileOtaError("On-disk APK SHA-256 mismatch; refusing to serve")
        return apk_path, entry


def create_mobile_ota_router(*, state_dir: Path, require_scope: Callable[[str], Any]) -> tuple[Any, MobileOtaStore]:
    from fastapi import APIRouter, Depends, HTTPException
    from fastapi.responses import FileResponse

    store = MobileOtaStore(Path(state_dir) / "ota")
    router = APIRouter(prefix="/api/v1/mobile/ota", tags=["mobile-ota"])

    @router.get("/manifest")
    def get_ota_manifest(_: None = Depends(require_scope("chat"))) -> dict[str, Any]:
        return store.read_manifest()

    @router.get("/download/{flavor}")
    def download_ota_apk(flavor: str, _: None = Depends(require_scope("chat"))) -> FileResponse:
        safe_filename = _FLAVOR_TO_FILENAME.get((flavor or "").strip())
        if safe_filename is None:
            raise HTTPException(status_code=400, detail="Unsupported OTA flavor")
        canonical_flavor = "rootedEdge" if flavor.strip() == "rootedEdge" else "standardRemote"
        try:
            apk_path, entry = store.resolve_verified_apk(canonical_flavor)
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from None
        except MobileOtaError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from None
        return FileResponse(
            path=str(apk_path),
            media_type="application/vnd.android.package-archive",
            filename=safe_filename,
            headers={"X-Solomon-Sha256": str(entry["sha256"])},
        )

    return router, store
