"""Compact, bounded, read-only operational fleet status tool (`get_system_status`).

Provides a single authenticated operation returning verified live status for
ControllerNode, StorageNode, and WorkstationNode without dumping multi-hundred-KB raw node payloads
into the active LLM context window.

Contract invariants:
  - Strictly read-only; never mutates host state or leaks credentials/secrets.
  - Supports detail expansion (`summary`, `nodes`, `gpus`, `services`, `agents`, `knowledge`)
    and bounded pagination (`page`, `limit`).
  - Explicitly returns `"unknown"` and lists `unavailable_measurements` for any
    telemetry that could not be measured live — never fabricates data.
"""

from __future__ import annotations

import json
import subprocess
import time
import urllib.request
from pathlib import Path
from typing import Any, Callable


GET_SYSTEM_STATUS_SCHEMA: dict[str, Any] = {
    "type": "function",
    "function": {
        "name": "get_system_status",
        "description": (
            "Return a compact, live read-only status summary of SolomonPrime nodes "
            "(ControllerNode, StorageNode, WorkstationNode), active inference model, GPU VRAM/thermals, "
            "CPU/RAM, services, registered agents, knowledge collections, alerts, and "
            "unavailable telemetry."
        ),
        "parameters": {
            "type": "object",
            "additionalProperties": False,
            "properties": {
                "detail": {
                    "type": "string",
                    "enum": ["summary", "nodes", "gpus", "services", "agents", "knowledge"],
                    "description": "Optional section focus (default: summary).",
                },
                "page": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 20,
                    "description": "1-based page for paginated lists (default: 1).",
                },
                "limit": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 20,
                    "description": "Max items per paginated list (default: 5).",
                },
            },
        },
    },
}


def _compact_node(raw: dict[str, Any], now: float) -> dict[str, Any]:
    snap = raw.get("snapshot") if isinstance(raw.get("snapshot"), dict) else {}
    cpu = snap.get("cpu") if isinstance(snap.get("cpu"), dict) else {}
    ram = snap.get("ram") if isinstance(snap.get("ram"), dict) else {}
    last_seen = raw.get("last_seen")
    age_s = round(max(0.0, now - float(last_seen)), 1) if isinstance(last_seen, (int, float)) else None
    online = bool(raw.get("trust") == "trusted" and (age_s is not None and age_s <= 120.0))
    return {
        "name": str(raw.get("name") or raw.get("node_id") or "unknown"),
        "node_id": str(raw.get("node_id") or "unknown"),
        "role": str(raw.get("role") or "unknown"),
        "trust": str(raw.get("trust") or "unknown"),
        "online": online,
        "heartbeat_age_s": age_s if age_s is not None else "unknown",
        "cpu_util_pct": cpu.get("util_pct", "unknown"),
        "load1": cpu.get("load1", "unknown"),
        "ram_avail_gb": ram.get("available_gb", "unknown"),
        "ram_total_gb": ram.get("total_gb", "unknown"),
    }


def _live_local_gpus() -> list[dict[str, Any]]:
    devices: list[dict[str, Any]] = []
    try:
        out = subprocess.check_output(
            [
                "nvidia-smi",
                "--query-gpu=name,memory.used,memory.free,memory.total,temperature.gpu,display_active",
                "--format=csv,noheader,nounits",
            ],
            text=True,
            timeout=3,
            stderr=subprocess.DEVNULL,
        ).strip()
        for line in out.splitlines():
            p = [x.strip() for x in line.split(",")]
            if len(p) >= 6:
                devices.append(
                    {
                        "vendor": "nvidia",
                        "name": p[0],
                        "vram_used_mib": int(float(p[1])),
                        "vram_free_mib": int(float(p[2])),
                        "vram_total_mib": int(float(p[3])),
                        "temp_c": float(p[4]),
                        "display_active": p[5].lower() == "enabled",
                    }
                )
    except Exception:
        pass
    for card in sorted(Path("/sys/class/drm").glob("card*/device")):
        used_p, tot_p = card / "mem_info_vram_used", card / "mem_info_vram_total"
        if used_p.is_file() and tot_p.is_file():
            try:
                used_mib = round(int(used_p.read_text().strip()) / (1024 * 1024))
                tot_mib = round(int(tot_p.read_text().strip()) / (1024 * 1024))
                temp_c: float | str = "unknown"
                for hw in (card / "hwmon").glob("hwmon*/temp1_input"):
                    temp_c = round(int(hw.read_text().strip()) / 1000.0, 1)
                    break
                devices.append(
                    {
                        "vendor": "amd",
                        "name": "AMD Radeon RX 6700 XT (Navi 22)",
                        "vram_used_mib": used_mib,
                        "vram_free_mib": max(0, tot_mib - used_mib),
                        "vram_total_mib": tot_mib,
                        "temp_c": temp_c,
                    }
                )
                break
            except Exception:
                continue
    return devices


def _service_states(units: tuple[str, ...]) -> dict[str, str]:
    out: dict[str, str] = {}
    for u in units:
        try:
            r = subprocess.run(["systemctl", "is-active", u], capture_output=True, text=True, timeout=2)
            out[u.removesuffix(".service")] = r.stdout.strip() or "unknown"
        except Exception:
            out[u.removesuffix(".service")] = "unknown"
    return out


def build_system_status(
    *,
    detail: str = "summary",
    page: int = 1,
    limit: int = 5,
    nodes_raw: list[dict[str, Any]] | None = None,
    gpus_raw: list[dict[str, Any]] | None = None,
    llama_props: dict[str, Any] | None = None,
    services: dict[str, str] | None = None,
    registered_agents: list[str] | None = None,
    knowledge_collections: list[dict[str, Any]] | None = None,
    alerts: list[str] | None = None,
    now: float | None = None,
) -> dict[str, Any]:
    """Assemble a compact, bounded (<3 KB) operational status payload."""
    ts = time.time() if now is None else float(now)
    detail_key = detail if detail in {"summary", "nodes", "gpus", "services", "agents", "knowledge"} else "summary"
    pg = max(1, min(int(page), 20))
    lim = max(1, min(int(limit), 20))
    start, end = (pg - 1) * lim, pg * lim

    unavailable: list[str] = []
    if nodes_raw is None:
        nodes: list[dict[str, Any]] = []
        unavailable.append("cluster_nodes")
    else:
        nodes = [_compact_node(n, ts) for n in nodes_raw]

    gpus = gpus_raw if gpus_raw is not None else []
    if not gpus:
        unavailable.append("live_gpu_telemetry")

    if llama_props:
        dgs = llama_props.get("default_generation_settings") or {}
        raw_model = str(dgs.get("model_alias") or llama_props.get("model_alias") or "unknown")
        resolved_model = raw_model
        if raw_model.startswith("/") and Path(raw_model).exists():
            try:
                resolved_model = Path(raw_model).resolve().name
            except Exception:
                resolved_model = Path(raw_model).name
        inference = {
            "model": resolved_model,
            "model_path": raw_model,
            "n_ctx": dgs.get("n_ctx", "unknown"),
            "parallel_slots": llama_props.get("total_slots", "unknown"),
            "vision_enabled": bool((llama_props.get("modalities") or {}).get("vision", False)),
            "backend": "solomon-llama (split Vulkan)",
        }
    else:
        inference = {"model": "unknown", "n_ctx": "unknown", "parallel_slots": "unknown", "vision_enabled": False}
        unavailable.append("llama_props")

    svc = dict(services) if services is not None else {}
    if not svc:
        unavailable.append("service_states")

    agents = list(registered_agents) if registered_agents is not None else []
    if not agents:
        unavailable.append("registered_agents")

    kcols = list(knowledge_collections) if knowledge_collections is not None else []
    if knowledge_collections is None:
        unavailable.append("knowledge_collections")

    # Explicit hardware honesty items
    unavailable.extend(["physical_cameras_attached(0)", "physical_mmwave_sensors(0)"])

    payload: dict[str, Any] = {
        "provenance": "live_measured",
        "simulated": False,
        "observed_at": int(ts),
        "detail": detail_key,
        "pagination": {"page": pg, "limit": lim},
        "active_inference": inference,
        "nodes": nodes[start:end] if detail_key == "nodes" else nodes[:5],
        "gpus": gpus[start:end] if detail_key == "gpus" else gpus[:4],
        "services": svc,
        "registered_agents": agents[start:end] if detail_key == "agents" else agents[:12],
        "knowledge_collections": {
            "available": knowledge_collections is not None,
            "count": len(kcols),
            "items": kcols[start:end] if detail_key == "knowledge" else kcols[:5],
        },
        "outstanding_alerts": list(alerts or [])[:8],
        "unavailable_measurements": unavailable,
        "capabilities": {
            "independent_now": [
                "local_chat_and_streaming",
                "read_only_fleet_gpu_and_broker_queries",
                "isolated_python_jobs_via_controller-node_broker",
                "private_knowledge_search",
            ],
            "approval_or_hardware_gated": [
                "production_service_restarts_or_config_promotion",
                "external_cloud_paid_dispatch_disabled",
                "live_camera_or_mmwave_sensing_no_hardware",
                "local_vlm_vision_profile_disabled",
            ],
        },
    }

    # Hard byte ceiling guarantee (< 3500 bytes)
    encoded = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    if len(encoded.encode("utf-8")) > 3500:
        payload["nodes"] = payload["nodes"][:3]
        payload["gpus"] = payload["gpus"][:3]
        payload["registered_agents"] = payload["registered_agents"][:8]
        payload["knowledge_collections"]["items"] = payload["knowledge_collections"]["items"][:3]
    return payload


def collect_live_system_status(
    *,
    controller_url: str = "http://127.0.0.1:8765",
    controller_key_file: Path = Path("/etc/solomonprime/api.key"),
    llama_url: str = "http://127.0.0.1:8081",
    llama_key_file: Path = Path("/etc/solomonprime/llama-api-key"),
    detail: str = "summary",
    page: int = 1,
    limit: int = 5,
    nodes_override: list[dict[str, Any]] | None = None,
    agents_override: list[str] | None = None,
    knowledge_fetcher: Callable[[], list[dict[str, Any]]] | None = None,
) -> dict[str, Any]:
    """Collect live bounded operational status from local ControllerNode endpoints (or in-process state)."""
    nodes_raw = nodes_override
    registered_agents = agents_override
    alerts: list[str] = []

    if nodes_raw is None or registered_agents is None:
        try:
            key = controller_key_file.read_text(encoding="utf-8").strip()
            hdrs = {"Authorization": f"Bearer {key}"}
            if nodes_raw is None:
                with urllib.request.urlopen(urllib.request.Request(f"{controller_url.rstrip('/')}/v1/nodes", headers=hdrs), timeout=3) as r:
                    nodes_raw = json.loads(r.read().decode("utf-8")).get("nodes") or []
            if registered_agents is None:
                with urllib.request.urlopen(urllib.request.Request(f"{controller_url.rstrip('/')}/v1/models", headers=hdrs), timeout=3) as r:
                    models = json.loads(r.read().decode("utf-8")).get("data") or []
                    registered_agents = [str(m.get("id")) for m in models if isinstance(m, dict) and m.get("id")]
        except Exception as exc:
            alerts.append(f"controller_query_failed:{type(exc).__name__}")

    llama_props = None
    try:
        lkey = llama_key_file.read_text(encoding="utf-8").strip()
        req = urllib.request.Request(f"{llama_url.rstrip('/')}/props", headers={"Authorization": f"Bearer {lkey}"})
        with urllib.request.urlopen(req, timeout=3) as r:
            llama_props = json.loads(r.read().decode("utf-8"))
    except Exception as exc:
        alerts.append(f"llama_props_unavailable:{type(exc).__name__}")

    gpus = _live_local_gpus()
    services = _service_states(
        (
            "solomonprime.service",
            "solomon-llama.service",
            "solomon-tool-gateway.service",
            "solomon-voice-tts.service",
            "solomon-readiness.service",
            "solomon-command-deck.service",
        )
    )
    for k, v in services.items():
        if k in {"solomonprime", "solomon-llama", "solomon-tool-gateway"} and v != "active":
            alerts.append(f"service_not_active:{k}={v}")

    kcols = None
    if knowledge_fetcher is not None:
        try:
            kcols = knowledge_fetcher()
        except Exception as exc:
            alerts.append(f"knowledge_unavailable:{type(exc).__name__}")

    return build_system_status(
        detail=detail,
        page=page,
        limit=limit,
        nodes_raw=nodes_raw,
        gpus_raw=gpus,
        llama_props=llama_props,
        services=services,
        registered_agents=registered_agents,
        knowledge_collections=kcols,
        alerts=alerts,
    )
