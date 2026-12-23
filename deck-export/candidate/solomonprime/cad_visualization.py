"""Blender and OpenSCAD visualization integration (workstation GTX 970 & ControllerNode broker).

Supports:
  - Honest detection of installed local Blender & OpenSCAD binaries and GTX 970 reservation
  - Safe, bounded, no-shell isolated OpenSCAD/Blender preview rendering to PNG
  - ControllerNode JobSubmitRequest manifest generation for remote bounded CAD jobs
"""

from __future__ import annotations

import hashlib
import os
import shutil
import subprocess
import tempfile
import time
from pathlib import Path
from typing import Any


MAX_CAD_SOURCE_BYTES = 64 * 1024

DEFAULT_SOLOMON_NODE_SCAD = """// Solomon Prime parametric workstation chassis preview (synthetic test geometry)
$fn = 48;
difference() {
    union() {
        cube([44, 28, 12], center=true);
        translate([0, 0, 8]) cylinder(h=8, r1=10, r2=6, center=true);
    }
    translate([0, 0, 8]) cylinder(h=10, r=4, center=true);
    for (x = [-14, 0, 14]) {
        translate([x, 0, -2]) cube([6, 30, 4], center=true);
    }
}
"""


def _probe_binary(
    path: str | None,
    args: list[str],
    *,
    env_extra: dict[str, str] | None = None,
    timeout_s: float = 4.0,
) -> dict[str, Any]:
    """Probe a CAD binary honestly; fail closed on non-zero exit, snap confinement, or timeout."""
    if not path:
        return {
            "installed": False,
            "ready": False,
            "probe_ok": False,
            "failure_class": "absent_package",
            "path": None,
            "version": None,
            "error": "Binary not installed on this host.",
            "remediation": "Install native package or dispatch bounded CAD job to workstation node.",
        }
    # Snap binaries fail under systemd NoNewPrivileges=true (snap-confine setuid blocked)
    if "/snap/" in path:
        return {
            "installed": True,
            "ready": False,
            "probe_ok": False,
            "failure_class": "confinement_failure",
            "path": path,
            "version": None,
            "error": "Snap binary blocked by service confinement (snap-confine incompatible with NoNewPrivileges=true).",
            "remediation": "Install native non-snap deb package (apt install openscad) or route CAD renders to workstation node.",
        }
    env = dict(os.environ)
    if env_extra:
        env.update(env_extra)
    try:
        r = subprocess.run([path, *args], capture_output=True, text=True, timeout=timeout_s, env=env, check=False)
        out_line = ((r.stdout or "").strip() or (r.stderr or "").strip()).splitlines()
        first = out_line[0].strip() if out_line else ""
        if r.returncode != 0 or "snap-confine" in first.lower() or "permission denied" in first.lower():
            f_cls = "confinement_failure" if "snap-confine" in first.lower() else "access_denial"
            return {
                "installed": True,
                "ready": False,
                "probe_ok": False,
                "returncode": r.returncode,
                "failure_class": f_cls,
                "path": path,
                "version": None,
                "error": first[:200] or f"Probe exited with code {r.returncode}",
                "remediation": "Verify binary permissions/confinement under service user before enabling Ready state.",
            }
        return {
            "installed": True,
            "ready": True,
            "probe_ok": True,
            "returncode": 0,
            "failure_class": "ready",
            "path": path,
            "version": first[:120] or "ok",
            "error": None,
            "remediation": "",
        }
    except subprocess.TimeoutExpired:
        return {
            "installed": True,
            "ready": False,
            "probe_ok": False,
            "failure_class": "confinement_failure",
            "path": path,
            "version": None,
            "error": f"Probe timed out after {timeout_s}s under headless service environment.",
            "remediation": "Ensure headless QT_QPA_PLATFORM=offscreen works without X11/snapd hangs.",
        }
    except Exception as exc:
        return {
            "installed": True,
            "ready": False,
            "probe_ok": False,
            "failure_class": "access_denial",
            "path": path,
            "version": None,
            "error": f"{type(exc).__name__}: {exc}",
            "remediation": "Inspect service user execution permissions.",
        }


def discover_workstation_gpu() -> dict[str, Any]:
    """Read-only LOCAL workstation GPU check — NEVER attributes non-workstation inference GPUs as GTX 970."""
    try:
        out = subprocess.check_output(
            [
                "nvidia-smi",
                "--query-gpu=name,uuid,pci.bus_id,memory.used,memory.total,display_active,temperature.gpu",
                "--format=csv,noheader,nounits",
            ],
            text=True,
            timeout=3,
            stderr=subprocess.DEVNULL,
        ).strip()
        if out:
            for line in out.splitlines():
                parts = [p.strip() for p in line.split(",")]
                if len(parts) >= 7:
                    name = parts[0]
                    is_gtx970 = "970" in name
                    display_on = parts[5].lower() == "enabled"
                    # Fail closed: do NOT claim a headless inference card (e.g. ControllerNode GTX 1070) as workstation_gpu!
                    if not (is_gtx970 or display_on):
                        continue
                    return {
                        "source": "live_local_workstation",
                        "simulated": False,
                        "verified": True,
                        "name": name,
                        "uuid": parts[1],
                        "pci_bus_id": parts[2],
                        "vram_used_mb": int(float(parts[3])),
                        "vram_total_mb": int(float(parts[4])),
                        "display_active": display_on,
                        "temp_c": float(parts[6]),
                        "reserved_for_visualization": True,
                        "llm_inference_blocked": True,
                    }
    except Exception:
        pass
    return {
        "source": "unavailable_on_this_host",
        "simulated": False,
        "verified": False,
        "reserved_for_visualization": False,
        "reason": "No local workstation visualization GPU detected on this host; resolve via authenticated fleet telemetry.",
    }


def discover_cad_engines(*, verify_render: bool = False) -> dict[str, Any]:
    """Discover real local Blender and OpenSCAD binaries on this host without faking Ready on probe failures."""
    blender_info = _probe_binary(shutil.which("blender"), ["--version"])
    openscad_info = _probe_binary(
        shutil.which("openscad"),
        ["--version"],
        env_extra={"QT_QPA_PLATFORM": "offscreen"},
    )
    if verify_render and openscad_info.get("probe_ok"):
        try:
            with tempfile.TemporaryDirectory(prefix="solomon-scad-probe-") as td:
                r = render_openscad_preview(DEFAULT_SOLOMON_NODE_SCAD, output_png=Path(td) / "probe.png", imgsize="160,120", timeout_s=10.0)
                openscad_info["render_verified"] = bool(r.get("ok") and r.get("bytes", 0) > 100)
                openscad_info["render_probe_ms"] = r.get("elapsed_ms")
        except Exception as exc:
            openscad_info["ready"] = False
            openscad_info["render_verified"] = False
            openscad_info["failure_class"] = "confinement_failure"
            openscad_info["error"] = f"Disposable headless render failed: {exc}"
    return {
        "source": "live",
        "simulated": False,
        "blender": blender_info,
        "openscad": openscad_info,
        "workstation_gpu": discover_workstation_gpu(),
        "observed_at": int(time.time()),
    }


def render_openscad_preview(
    scad_source: str,
    *,
    output_png: Path,
    imgsize: str = "800,600",
    timeout_s: float = 25.0,
) -> dict[str, Any]:
    """Render a bounded OpenSCAD source string to a PNG preview without shell execution."""
    if not isinstance(scad_source, str) or not scad_source.strip():
        raise ValueError("OpenSCAD source is required")
    if len(scad_source.encode("utf-8")) > MAX_CAD_SOURCE_BYTES:
        raise ValueError("OpenSCAD source exceeds 64 KiB limit")
    openscad = shutil.which("openscad")
    if not openscad:
        raise RuntimeError("OpenSCAD is not installed on this host")

    output_png = Path(output_png)
    output_png.parent.mkdir(parents=True, exist_ok=True)
    t0 = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="solomon-scad-") as td:
        src_path = Path(td) / "model.scad"
        src_path.write_text(scad_source, encoding="utf-8")
        env = dict(os.environ)
        env.setdefault("QT_QPA_PLATFORM", "offscreen")
        proc = subprocess.run(
            [
                openscad,
                "--autocenter",
                "--viewall",
                f"--imgsize={imgsize}",
                "--colorscheme=Tomorrow Night",
                "-o",
                str(output_png),
                str(src_path),
            ],
            capture_output=True,
            text=True,
            timeout=timeout_s,
            env=env,
            check=False,
        )
        # Fallback if DISPLAY is available and offscreen lacked OpenGL context
        if (proc.returncode != 0 or not output_png.is_file() or output_png.stat().st_size == 0) and os.environ.get("DISPLAY"):
            proc = subprocess.run(
                [
                    openscad,
                    "--autocenter",
                    "--viewall",
                    f"--imgsize={imgsize}",
                    "--colorscheme=Tomorrow Night",
                    "-o",
                    str(output_png),
                    str(src_path),
                ],
                capture_output=True,
                text=True,
                timeout=timeout_s,
                check=False,
            )
    elapsed_ms = round((time.monotonic() - t0) * 1000.0, 1)
    if proc.returncode != 0 or not output_png.is_file() or output_png.stat().st_size == 0:
        raise RuntimeError(f"OpenSCAD render failed (rc={proc.returncode}): {(proc.stderr or '')[:240]}")
    raw = output_png.read_bytes()
    return {
        "ok": True,
        "engine": "openscad",
        "output_path": str(output_png),
        "bytes": len(raw),
        "sha256": hashlib.sha256(raw).hexdigest(),
        "elapsed_ms": elapsed_ms,
    }


def build_broker_cad_job_manifest(
    *,
    kind: str,
    source: str,
    actor: str = "operator",
    locality_node_id: str = "",
) -> dict[str, Any]:
    """Build a ControllerNode JobSubmitRequest-compatible payload for Blender or OpenSCAD."""
    if kind not in {"blender", "openscad"}:
        raise ValueError("CAD job kind must be 'blender' or 'openscad'")
    if not isinstance(source, str) or not source.strip() or len(source.encode("utf-8")) > MAX_CAD_SOURCE_BYTES:
        raise ValueError("Invalid CAD source")
    return {
        "actor": actor,
        "kind": kind,
        "workload_kind": f"cad_{kind}_visualization",
        "risk": "reversible",
        "priority": "background",
        "source": source,
        "allow_network": False,
        "stateful": False,
        "resources": {
            "locality_node_id": locality_node_id,
            "min_ram_gb": 1.0,
            "max_runtime_seconds": 120,
            "max_memory_gb": 2.0,
            "max_cpu_cores": 2.0,
            "max_disk_gb": 1.0,
        },
        "metadata": {"visualization": True, "engine": kind},
    }
