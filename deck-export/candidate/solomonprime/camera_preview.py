"""Authorized local camera discovery, explicit capture indicators, and bounded preview.

Security & honesty invariants:
  - Never fabricates simulated video or fake cameras when no /dev/video* exists.
  - Requires explicit operator authorization token/flag before opening any device.
  - Zero continuous background recording: bounded single-frame snapshot only.
  - Tracks explicit capture_active state for visible UI capture indicators.
"""

from __future__ import annotations

import shutil
import subprocess
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class CameraDevice:
    device_path: str
    name: str
    driver: str
    readable: bool


def discover_cameras(
    *,
    dev_root: Path = Path("/dev"),
    sys_v4l_root: Path = Path("/sys/class/video4linux"),
) -> dict[str, Any]:
    """Discover real local V4L2 video capture devices (never simulated)."""
    devices: list[dict[str, Any]] = []
    if dev_root.is_dir():
        for node in sorted(dev_root.glob("video*")):
            if not node.name.startswith("video"):
                continue
            sys_entry = sys_v4l_root / node.name
            name = node.name
            driver = "v4l2"
            if (sys_entry / "name").is_file():
                try:
                    name = (sys_entry / "name").read_text(encoding="utf-8", errors="replace").strip() or node.name
                except OSError:
                    pass
            try:
                readable = node.exists() and bool(node.stat())
            except OSError:
                readable = False
            devices.append(
                {
                    "device_path": str(node),
                    "name": name,
                    "driver": driver,
                    "readable": readable,
                }
            )
    return {
        "source": "live",
        "simulated": False,
        "available": len(devices) > 0,
        "device_count": len(devices),
        "devices": devices,
        "ffmpeg_available": shutil.which("ffmpeg") is not None,
        "observed_at": int(time.time()),
    }


class CameraPreviewManager:
    """Explicitly authorized, single-frame camera preview controller with capture indicator."""

    def __init__(
        self,
        *,
        dev_root: Path = Path("/dev"),
        sys_v4l_root: Path = Path("/sys/class/video4linux"),
    ) -> None:
        self._dev_root = dev_root
        self._sys_v4l_root = sys_v4l_root
        self._active_sessions: dict[str, dict[str, Any]] = {}

    def status(self) -> dict[str, Any]:
        inv = discover_cameras(dev_root=self._dev_root, sys_v4l_root=self._sys_v4l_root)
        active = list(self._active_sessions.values())
        return {
            **inv,
            "capture_active": len(active) > 0,
            "active_sessions": active,
            "indicator": "CAPTURE_ACTIVE" if active else ("READY_STANDBY" if inv["available"] else "NO_CAMERA_ATTACHED"),
        }

    def authorize_capture(self, device_path: str, *, operator: str, explicit_consent: bool) -> dict[str, Any]:
        if not explicit_consent:
            raise PermissionError("Explicit operator consent is required to activate camera preview")
        if not operator or not isinstance(operator, str):
            raise ValueError("Authenticated operator identity is required")
        inv = discover_cameras(dev_root=self._dev_root, sys_v4l_root=self._sys_v4l_root)
        known = {d["device_path"]: d for d in inv["devices"]}
        if device_path not in known:
            raise FileNotFoundError(f"Camera device not attached or not available: {device_path}")
        session = {
            "device_path": device_path,
            "device_name": known[device_path]["name"],
            "operator": operator,
            "started_at": int(time.time()),
            "mode": "bounded_preview_no_recording",
            "indicator_visible": True,
        }
        self._active_sessions[device_path] = session
        return session

    def stop_capture(self, device_path: str) -> dict[str, Any]:
        removed = self._active_sessions.pop(device_path, None)
        return {"device_path": device_path, "stopped": removed is not None, "capture_active": bool(self._active_sessions)}

    def capture_single_frame_jpeg(self, device_path: str, *, operator: str, timeout_s: float = 5.0) -> bytes:
        session = self._active_sessions.get(device_path)
        if not session or session.get("operator") != operator:
            raise PermissionError("Camera preview is not currently authorized for this operator")
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            raise RuntimeError("ffmpeg is not installed for bounded V4L2 frame capture")
        proc = subprocess.run(
            [
                ffmpeg,
                "-hide_banner",
                "-loglevel",
                "error",
                "-f",
                "v4l2",
                "-i",
                device_path,
                "-frames:v",
                "1",
                "-f",
                "image2pipe",
                "-vcodec",
                "mjpeg",
                "-",
            ],
            capture_output=True,
            timeout=timeout_s,
            check=False,
        )
        if proc.returncode != 0 or not proc.stdout.startswith(b"\xff\xd8"):
            raise RuntimeError(f"Camera frame capture failed (rc={proc.returncode})")
        return proc.stdout
