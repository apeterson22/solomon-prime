"""Authoritative Cross-Host GPU Attribution, Freshness & Reservation Binding (Issue #25).

Corrects cross-host GPU misattribution where a controller's inference GPU (ControllerNode GTX 1070)
could be displayed in the workstation reservation card or global badge.

Invariants:
- Joins strictly on (authenticated_node_id, device_uuid OR normalized host-scoped PCI address).
- NEVER selects by list position, bare PCI slot alone, vendor, or role.
- Binds hardware reservations to verified (node_id, pci/uuid, expected_model) hardware.
- Includes source, collected_at, heartbeat_age_s, and freshness (fresh | stale | unknown | conflict).
- Fails closed on stale samples, disconnected hosts, duplicate IDs, conflicts, or timestamp replays,
  and excludes unverified devices from scheduling (`exclude_from_scheduling=True`).
- Tracks bounded real measured trend history per host_scoped_id (zero synthetic data).
"""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import re
import time
from typing import Any


DEFAULT_MAX_HEARTBEAT_AGE_S = 60.0
MAX_TREND_POINTS = 24


def normalize_pci(raw: Any) -> str:
    """Normalize PCI bus address to lowercase 8-hex-domain form (e.g. 00000000:01:00.0 -> 0000:01:00.0)."""
    s = str(raw or "").strip().lower()
    if not s:
        return ""
    m = re.match(r"^(?:0{0,4})([0-9a-f]{4}):([0-9a-f]{2}):([0-9a-f]{2})\.([0-7])$", s)
    if m:
        return f"{m.group(1)}:{m.group(2)}:{m.group(3)}.{m.group(4)}"
    m2 = re.match(r"^([0-9a-f]{2}):([0-9a-f]{2})\.([0-7])$", s)
    if m2:
        return f"0000:{m2.group(1)}:{m2.group(2)}.{m2.group(3)}"
    return s


@dataclass(frozen=True)
class HardwareReservationRule:
    reservation_id: str
    purpose: str
    node_id: str
    node_name: str
    pci: str
    uuid: str = ""
    expected_name_token: str = ""
    expected_vram_mb: int = 0
    block_llm_inference: bool = True


DEFAULT_RESERVATIONS: tuple[HardwareReservationRule, ...] = (
    HardwareReservationRule(
        reservation_id="workstation-visualization-gtx970",
        purpose="workstation_visualization",
        node_id="workstation-node-01",
        node_name="workstation-node",
        pci="0000:01:00.0",
        uuid="GPU-00000000-0000-0000-0000-000000000001",
        expected_name_token="GTX 970",
        expected_vram_mb=4096,
        block_llm_inference=True,
    ),
)


class GpuAttributionTracker:
    """Tracks monotonic host-scoped GPU observations, detects replay/conflicts, and keeps real trends."""

    def __init__(
        self,
        *,
        reservations: tuple[HardwareReservationRule, ...] = DEFAULT_RESERVATIONS,
        max_age_s: float = DEFAULT_MAX_HEARTBEAT_AGE_S,
    ) -> None:
        self.reservations = reservations
        self.max_age_s = float(max_age_s)
        self._last_observed: dict[str, float] = {}
        self._trends: dict[str, deque[dict[str, Any]]] = {}

    def resolve(
        self,
        nodes: list[dict[str, Any]],
        *,
        source: str = "controller-node-controller:/v1/nodes",
        now: float | None = None,
    ) -> dict[str, Any]:
        ts_now = time.time() if now is None else float(now)
        devices: list[dict[str, Any]] = []
        seen_scoped_ids: set[str] = set()
        seen_uuids: dict[str, str] = {}
        conflicts: list[str] = []

        for node in nodes or []:
            if not isinstance(node, dict):
                continue
            node_id = str(node.get("node_id") or "").strip()
            node_name = str(node.get("name") or node_id or "unknown").strip()
            trust = str(node.get("trust") or "unknown").strip().lower()
            role = str(node.get("role") or "unknown").strip()

            # Compute authentic collection timestamp & age
            raw_last_seen = node.get("last_seen")
            if isinstance(raw_last_seen, (int, float)) and raw_last_seen > 0:
                collected_at = float(raw_last_seen)
                age_s = round(ts_now - collected_at, 1)
            elif isinstance(node.get("heartbeat_age_s"), (int, float)):
                age_s = round(float(node["heartbeat_age_s"]), 1)
                collected_at = ts_now - age_s
            else:
                collected_at = 0.0
                age_s = -1.0

            snap = node.get("snapshot") if isinstance(node.get("snapshot"), dict) else {}
            raw_gpus = node.get("gpus") if isinstance(node.get("gpus"), list) else (snap.get("gpus") if isinstance(snap.get("gpus"), list) else [])

            for gpu in raw_gpus:
                if not isinstance(gpu, dict):
                    continue
                pci = normalize_pci(gpu.get("pci") or gpu.get("pci_bus_id"))
                uuid = str(gpu.get("uuid") or "").strip()
                name = str(gpu.get("name") or "").strip() or "Unknown GPU"
                vendor = str(gpu.get("vendor") or "").strip().lower() or ("nvidia" if "nvidia" in name.lower() else ("amd" if "amd" in name.lower() or "navi" in name.lower() else "unknown"))

                # Compute VRAM cleanly from total/used or total/free
                vram_total = _as_int(gpu.get("vram_total_mb") or gpu.get("memory_total_mb"))
                vram_used = _as_int(gpu.get("vram_used_mb") or gpu.get("memory_used_mb"))
                vram_free = _as_int(gpu.get("vram_free_mb") or gpu.get("memory_free_mb"))
                if vram_used is None and vram_total is not None and vram_free is not None:
                    vram_used = max(0, vram_total - vram_free)
                if vram_free is None and vram_total is not None and vram_used is not None:
                    vram_free = max(0, vram_total - vram_used)

                temp_c = _as_float(gpu.get("temp_c") or gpu.get("temperature_c"))
                util_pct = _as_float(gpu.get("util_pct") or gpu.get("utilization_pct"))

                # Join strictly on authenticated node_id + (uuid or host-scoped pci)
                identity_token = uuid or pci
                reasons: list[str] = []
                if not node_id:
                    reasons.append("missing_authenticated_node_id")
                if trust != "trusted":
                    reasons.append(f"untrusted_node:{trust}")
                if not identity_token:
                    reasons.append("missing_uuid_and_pci")

                host_scoped_id = f"{node_id}::{identity_token}" if (node_id and identity_token) else ""

                # Detect duplicate / conflicting identity in same snapshot
                if host_scoped_id:
                    if host_scoped_id in seen_scoped_ids:
                        reasons.append("duplicate_host_scoped_device_id")
                        conflicts.append(f"Duplicate device {host_scoped_id} in snapshot")
                    seen_scoped_ids.add(host_scoped_id)
                if uuid:
                    prev_node = seen_uuids.get(uuid)
                    if prev_node is not None and prev_node != node_id:
                        reasons.append(f"uuid_cross_host_conflict:{prev_node}")
                        conflicts.append(f"UUID {uuid} reported on both {prev_node} and {node_id}")
                    seen_uuids[uuid] = node_id

                # Freshness & replay detection
                if collected_at <= 0 or age_s < -5.0:
                    freshness = "unknown"
                    reasons.append("invalid_or_future_timestamp")
                elif age_s > self.max_age_s:
                    freshness = "stale"
                    reasons.append(f"stale_heartbeat:{age_s}s>{self.max_age_s}s")
                else:
                    prev_ts = self._last_observed.get(host_scoped_id, 0.0) if host_scoped_id else 0.0
                    if host_scoped_id and prev_ts > 0 and collected_at + 1.0 < prev_ts:
                        freshness = "conflict"
                        reasons.append(f"replay_out_of_order:{int(collected_at)}<{int(prev_ts)}")
                        conflicts.append(f"Replay detected for {host_scoped_id}")
                    else:
                        freshness = "fresh"
                        if host_scoped_id:
                            self._last_observed[host_scoped_id] = max(prev_ts, collected_at)

                if any(r.startswith(("duplicate_", "uuid_cross_host", "replay_")) for r in reasons):
                    freshness = "conflict"

                verified = freshness == "fresh" and not reasons
                # Match reservation strictly by (node_id + pci/uuid + expected model token)
                matched_res: HardwareReservationRule | None = None
                for rule in self.reservations:
                    if node_id != rule.node_id:
                        continue
                    pci_ok = bool(rule.pci and pci and pci == normalize_pci(rule.pci))
                    uuid_ok = bool(rule.uuid and uuid and uuid == rule.uuid)
                    if not (pci_ok or uuid_ok):
                        continue
                    if rule.expected_name_token and rule.expected_name_token.lower() not in name.lower():
                        reasons.append(f"reservation_model_mismatch:expected={rule.expected_name_token}")
                        freshness = "conflict"
                        verified = False
                        conflicts.append(f"Reservation {rule.reservation_id} model mismatch on {host_scoped_id}: {name}")
                        continue
                    if rule.expected_vram_mb and vram_total is not None and abs(vram_total - rule.expected_vram_mb) > 512:
                        reasons.append(f"reservation_vram_mismatch:got={vram_total}")
                        freshness = "conflict"
                        verified = False
                        continue
                    matched_res = rule
                    break

                # Record real measured trend point only when verified fresh
                trend: list[dict[str, Any]] = []
                if host_scoped_id:
                    dq = self._trends.setdefault(host_scoped_id, deque(maxlen=MAX_TREND_POINTS))
                    if verified and vram_total and vram_used is not None:
                        vram_pct = round((vram_used / max(vram_total, 1)) * 100.0, 1)
                        if not dq or dq[-1]["ts"] != int(collected_at):
                            dq.append({"ts": int(collected_at), "vram_pct": vram_pct, "temp_c": temp_c, "util_pct": util_pct})
                    trend = list(dq)

                display_name = "AMD Radeon RX 6700 XT (Navi 22)" if "navi 22" in name.lower() else name
                workload_class = (
                    "workstation_visualization"
                    if matched_res is not None
                    else ("inference_serving" if node_id == "controller-node-01" else "compute_unassigned")
                )
                devices.append(
                    {
                        "host_scoped_id": host_scoped_id or f"unverified::{node_name}::{name}",
                        "node_id": node_id,
                        "node_name": node_name,
                        "node_role": role,
                        "trust": trust,
                        "name": display_name,
                        "raw_name": name,
                        "vendor": vendor,
                        "pci": pci,
                        "uuid": uuid,
                        "driver": str(gpu.get("driver") or ""),
                        "vram_total_mb": vram_total,
                        "vram_used_mb": vram_used,
                        "vram_free_mb": vram_free,
                        "vram_used_pct": round((vram_used / vram_total) * 100.0, 1) if (vram_total and vram_used is not None) else None,
                        "temp_c": temp_c,
                        "util_pct": util_pct,
                        "source": source,
                        "collected_at": int(collected_at) if collected_at > 0 else 0,
                        "heartbeat_age_s": age_s if age_s >= 0 else None,
                        "freshness": freshness,
                        "verified": verified,
                        "exclude_from_scheduling": (not verified) or (matched_res is not None and matched_res.block_llm_inference),
                        "reservation_id": matched_res.reservation_id if matched_res else "",
                        "reserved_for_visualization": bool(matched_res and matched_res.purpose == "workstation_visualization" and verified),
                        "llm_inference_blocked": bool(matched_res and matched_res.block_llm_inference),
                        "workload_class": workload_class,
                        "issues": reasons,
                        "trend": trend,
                    }
                )

        # Resolve the explicit workstation reservation status (NEVER substitutes ControllerNode GPUs!)
        wk_rule = self.reservations[0] if self.reservations else None
        workstation_reservation: dict[str, Any]
        if wk_rule is not None:
            matched_dev = next((d for d in devices if d["reservation_id"] == wk_rule.reservation_id), None)
            if matched_dev is not None and matched_dev["verified"]:
                workstation_reservation = {
                    "reservation_id": wk_rule.reservation_id,
                    "status": "verified",
                    "freshness": matched_dev["freshness"],
                    "verified": True,
                    "reserved_for_visualization": True,
                    "llm_inference_blocked": True,
                    "node_id": matched_dev["node_id"],
                    "node_name": matched_dev["node_name"],
                    "host_scoped_id": matched_dev["host_scoped_id"],
                    "name": matched_dev["name"],
                    "pci_bus_id": matched_dev["pci"],
                    "uuid": matched_dev["uuid"],
                    "vram_used_mb": matched_dev["vram_used_mb"],
                    "vram_total_mb": matched_dev["vram_total_mb"],
                    "temp_c": matched_dev["temp_c"],
                    "util_pct": matched_dev["util_pct"],
                    "source": matched_dev["source"],
                    "collected_at": matched_dev["collected_at"],
                    "heartbeat_age_s": matched_dev["heartbeat_age_s"],
                    "trend": matched_dev["trend"],
                }
            elif matched_dev is not None:
                workstation_reservation = {
                    "reservation_id": wk_rule.reservation_id,
                    "status": matched_dev["freshness"],
                    "freshness": matched_dev["freshness"],
                    "verified": False,
                    "reserved_for_visualization": False,
                    "llm_inference_blocked": True,
                    "node_id": wk_rule.node_id,
                    "node_name": wk_rule.node_name,
                    "host_scoped_id": matched_dev["host_scoped_id"],
                    "name": matched_dev["name"],
                    "pci_bus_id": matched_dev["pci"],
                    "source": matched_dev["source"],
                    "collected_at": matched_dev["collected_at"],
                    "heartbeat_age_s": matched_dev["heartbeat_age_s"],
                    "reason": ", ".join(matched_dev["issues"]) or "unverified_workstation_gpu",
                    "trend": matched_dev["trend"],
                }
            else:
                workstation_reservation = {
                    "reservation_id": wk_rule.reservation_id,
                    "status": "disconnected",
                    "freshness": "unknown",
                    "verified": False,
                    "reserved_for_visualization": False,
                    "llm_inference_blocked": True,
                    "node_id": wk_rule.node_id,
                    "node_name": wk_rule.node_name,
                    "expected_device": f"{wk_rule.expected_name_token} ({wk_rule.pci})",
                    "source": source,
                    "collected_at": 0,
                    "heartbeat_age_s": None,
                    "reason": f"Bound workstation host {wk_rule.node_id} ({wk_rule.pci}) not present in authenticated node telemetry.",
                }
        else:
            workstation_reservation = {"status": "unconfigured", "verified": False, "freshness": "unknown"}

        devices.sort(key=lambda d: (0 if d["reserved_for_visualization"] else 1, d["node_name"], d["pci"]))
        return {
            "observed_at": int(ts_now),
            "source": source,
            "simulated": False,
            "max_age_s": self.max_age_s,
            "join_key": "authenticated_node_id + (device_uuid | normalized_pci)",
            "devices": devices,
            "workstation_reservation": workstation_reservation,
            "inference_devices": [d for d in devices if d["workload_class"] == "inference_serving"],
            "schedulable_count": sum(1 for d in devices if not d["exclude_from_scheduling"]),
            "unverified_excluded_count": sum(1 for d in devices if not d["verified"]),
            "conflicts": conflicts,
        }


def _as_int(v: Any) -> int | None:
    if isinstance(v, bool) or v is None:
        return None
    try:
        return int(round(float(v)))
    except (TypeError, ValueError):
        return None


def _as_float(v: Any) -> float | None:
    if isinstance(v, bool) or v is None:
        return None
    try:
        return round(float(v), 1)
    except (TypeError, ValueError):
        return None
