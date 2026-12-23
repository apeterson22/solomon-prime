"""Per-Host Service-Identity Capability Audit & Degraded-State Matrix (Issue #26).

Reproduces capability checks under the actual runtime service identity without elevating
privileges, separating:
  - ready (verified working!)
  - access_denial (PermissionError / HTTP 401 / missing scoped credential)
  - confinement_failure (e.g., Snap snap-confine under systemd NoNewPrivileges=true)
  - absent_hardware (e.g., 0 physical /dev/video* cameras)
  - absent_package (binary not installed on this host)
  - stale_sample (watchdog or heartbeat older than threshold)
  - disconnected_service (endpoint unreachable)
"""

from __future__ import annotations

import os
from pathlib import Path
import socket
import time
from typing import Any


FAILURE_CLASSES = frozenset(
    {
        "ready",
        "access_denial",
        "confinement_failure",
        "absent_hardware",
        "absent_package",
        "stale_sample",
        "disconnected_service",
    }
)


def build_service_access_matrix(
    *,
    watchdog: dict[str, Any] | None = None,
    gpu_attribution: dict[str, Any] | None = None,
    cad: dict[str, Any] | None = None,
    cameras: dict[str, Any] | None = None,
    knowledge: dict[str, Any] | None = None,
    broker: dict[str, Any] | None = None,
    memory_integrity: dict[str, Any] | None = None,
    host_name: str | None = None,
) -> dict[str, Any]:
    """Assemble precise, non-fabricating per-capability service access states and corrective actions."""
    host = host_name or socket.gethostname()
    uid = os.getuid()
    entries: list[dict[str, Any]] = []

    # 1. Watchdog
    wd = watchdog or {}
    wd_st = str(wd.get("status") or "unknown")
    if wd_st == "ready":
        entries.append(
            _entry("watchdog", "Independent Watchdog", "ready", f"Fresh sample ({wd.get('age_s', '?')}s old)", "")
        )
    elif wd_st in ("incident", "degraded"):
        entries.append(
            _entry("watchdog", "Independent Watchdog", "disconnected_service", f"Watchdog reported {wd_st}", "Inspect peer readiness TLS service and watchdog journal.")
        )
    else:
        entries.append(
            _entry("watchdog", "Independent Watchdog", "stale_sample", "Watchdog state missing or stale (fail-closed unknown)", "Ensure StorageNode watchdog uses public CA cert (/usr/local/share/ca-certificates/) and Command Deck passes --watch-state.")
        )

    # 2. Cross-Host GPU Attribution & Workstation Reservation
    ga = gpu_attribution or {}
    wk = ga.get("workstation_reservation") or {}
    if wk.get("verified"):
        entries.append(
            _entry("gpus_workstation", "Workstation GPU Reservation", "ready", f"Verified {wk.get('name')} on {wk.get('node_name')} ({wk.get('pci_bus_id')})", "")
        )
    else:
        f_cls = "stale_sample" if wk.get("freshness") in {"stale", "conflict"} else "disconnected_service"
        entries.append(
            _entry("gpus_workstation", "Workstation GPU Reservation", f_cls, str(wk.get("reason") or "Workstation GPU unverified"), "Confirm workstation-node node heartbeat is fresh and matches bound PCI/UUID.")
        )

    inf_devs = ga.get("inference_devices") or []
    inf_verified = [d for d in inf_devs if d.get("verified")]
    if inf_verified:
        entries.append(
            _entry("gpus_inference", "Inference GPUs", "ready", f"{len(inf_verified)}/{len(inf_devs)} verified fresh on controller", "")
        )
    else:
        entries.append(
            _entry("gpus_inference", "Inference GPUs", "stale_sample" if inf_devs else "disconnected_service", "No verified fresh inference GPU observations", "Verify controller /v1/nodes telemetry freshness.")
        )

    # 3. CAD Rendering (OpenSCAD & Blender)
    cd = cad or {}
    for eng_key, label in (("openscad", "OpenSCAD Headless Render"), ("blender", "Blender 3D Engine")):
        eng = cd.get(eng_key) if isinstance(cd.get(eng_key), dict) else {}
        if eng.get("ready"):
            entries.append(_entry(f"cad_{eng_key}", label, "ready", f"Verified ({eng.get('version') or 'ok'})", ""))
        else:
            f_cls = str(eng.get("failure_class") or ("absent_package" if not eng.get("installed") else "confinement_failure"))
            if f_cls not in FAILURE_CLASSES:
                f_cls = "confinement_failure"
            entries.append(
                _entry(
                    f"cad_{eng_key}",
                    label,
                    f_cls,
                    str(eng.get("error") or ("Not installed on controller host" if not eng.get("installed") else "Probe/render failed")),
                    str(eng.get("remediation") or "Install native non-snap package or dispatch bounded CAD render job to workstation-node."),
                )
            )

    # 4. Cameras
    cam = cameras or {}
    if cam.get("available"):
        entries.append(_entry("cameras", "Local V4L2 Cameras", "ready", f"{cam.get('device_count', 0)} device(s) detected", ""))
    else:
        entries.append(_entry("cameras", "Local V4L2 Cameras", "absent_hardware", "0 physical /dev/video* devices attached", "Attach a USB camera if local preview is desired; capture stays opt-in."))

    # 5. StorageNode Knowledge Graph & Local Memory Index
    kg = knowledge or {}
    if kg.get("available"):
        entries.append(
            _entry("knowledge_graph", "Authoritative Knowledge Graph", "ready", f"{len(kg.get('nodes') or [])} nodes / {len(kg.get('edges') or [])} edges (ACL enforced)", "")
        )
    else:
        err = str(kg.get("error") or "")
        f_cls = "access_denial" if ("401" in err or "key" in err.lower() or "auth" in err.lower() or "token" in err.lower()) else "disconnected_service"
        entries.append(
            _entry(
                "knowledge_graph",
                "Authoritative Knowledge Graph",
                f_cls,
                err or "Scoped read-only StorageNode knowledge credential not provisioned on controller",
                "Provision a scoped read-only StorageNode knowledge token (0640 root:solomon) and pass --homecore-knowledge-key-file.",
            )
        )

    mem = memory_integrity or {}
    if mem.get("ok"):
        entries.append(
            _entry("memory_index", "Permanent Memory SQLite WAL", "ready", f"{mem.get('total_memories', 0)} memories indexed (FTS5={mem.get('fts_ok', True)})", "")
        )
    elif mem:
        entries.append(_entry("memory_index", "Permanent Memory SQLite WAL", "disconnected_service", "Integrity check failed or unavailable", "Run memory integrity check and verify local SSD permissions."))

    # 6. Single-Authority Broker & Workers
    br = broker or {}
    if br.get("available"):
        entries.append(_entry("broker_worker", "Single-Authority Job Broker", "ready", f"Online ({len(br.get('jobs') or [])} recent jobs visible)", ""))
    else:
        entries.append(_entry("broker_worker", "Single-Authority Job Broker", "disconnected_service", str(br.get("error") or "Broker unreachable"), "Check solomonprime.service and api.key permissions (0640 root:solomon)."))

    summary = {
        "ready": sum(1 for e in entries if e["status"] == "ready"),
        "degraded": sum(1 for e in entries if e["status"] != "ready"),
        "by_class": {},
    }
    for e in entries:
        summary["by_class"][e["status"]] = summary["by_class"].get(e["status"], 0) + 1

    return {
        "observed_at": int(time.time()),
        "host": host,
        "service_uid": uid,
        "summary": summary,
        "capabilities": entries,
    }


def _entry(cap_id: str, label: str, status: str, detail: str, remediation: str) -> dict[str, Any]:
    return {
        "id": cap_id,
        "label": label,
        "status": status if status in FAILURE_CLASSES else "disconnected_service",
        "ready": status == "ready",
        "detail": detail,
        "corrective_action": remediation,
    }
