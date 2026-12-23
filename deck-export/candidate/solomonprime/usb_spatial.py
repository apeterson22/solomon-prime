"""Scoped passive USB peripheral adapters and fail-closed spatial occupancy reconciler.

USB adapters strictly forbid raw writes, firmware flashing, recording, or active
controls without explicit operator authorization. Spatial occupancy treats missing,
stale, or conflicting sensor evidence as 'unknown' and isolates simulations from
live automations.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import time
from typing import Any


KNOWN_USB_ADAPTERS: dict[str, dict[str, str]] = {
    "2341:0043": {
        "adapter": "arduino_uno_r3",
        "device_class": "microcontroller_cdc_acm",
        "expected_driver": "cdc_acm",
        "passive_validation": "Verify USB descriptor and /dev/ttyACM* kernel bind without opening serial port",
    },
    "04d9:b534": {
        "adapter": "holtek_lgt8f328p",
        "device_class": "microcontroller_usb",
        "expected_driver": "usbhid_or_serial",
        "passive_validation": "Verify USB enumeration and bus stability across reconnects",
    },
    "303a:1001": {
        "adapter": "espressif_jtag_serial",
        "device_class": "esp32_debug_bridge",
        "expected_driver": "cdc_acm",
        "passive_validation": "Inspect USB JTAG/serial interface descriptors read-only without flashing",
    },
    "0b05:180a": {
        "adapter": "broadcom_bt4_le",
        "device_class": "bluetooth_adapter",
        "expected_driver": "btusb",
        "passive_validation": "Query HCI controller state read-only without pairing or transmitting",
    },
}


@dataclass
class PeripheralRecord:
    stable_id: str
    host: str
    vendor_product: str
    adapter: str
    device_class: str
    driver: str
    descriptor_claims: str
    tested_capabilities: tuple[str, ...]
    state: str  # connected | degraded | disconnected
    last_seen: float
    disconnect_count: int = 0
    recovery_count: int = 0


class PassiveUSBRegistry:
    """Tracks passive USB peripheral health and disconnect/reconnect recovery."""

    def __init__(self, stale_after_s: float = 120.0) -> None:
        self._stale_after_s = float(stale_after_s)
        self._devices: dict[str, PeripheralRecord] = {}

    def ingest_snapshot(
        self,
        host: str,
        observed: list[dict[str, Any]],
        *,
        now: float | None = None,
    ) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        seen_ids: set[str] = set()
        for item in observed:
            vp = str(item.get("vendor_product") or "").lower().strip()
            meta = KNOWN_USB_ADAPTERS.get(vp)
            if not meta:
                continue
            bus_port = str(item.get("stable_id") or f"{host}:{vp}:{item.get('bus','0')}-{item.get('dev','0')}")
            seen_ids.add(bus_port)
            driver = str(item.get("driver") or "unbound")
            prev = self._devices.get(bus_port)
            if prev is not None and prev.state == "disconnected":
                prev.recovery_count += 1
            state = "connected" if driver and driver != "unbound" else "degraded"
            self._devices[bus_port] = PeripheralRecord(
                stable_id=bus_port,
                host=host,
                vendor_product=vp,
                adapter=meta["adapter"],
                device_class=meta["device_class"],
                driver=driver,
                descriptor_claims=str(item.get("description") or "")[:160],
                tested_capabilities=("passive_descriptor_inventory",),
                state=state,
                last_seen=ts,
                disconnect_count=prev.disconnect_count if prev else 0,
                recovery_count=prev.recovery_count if prev else 0,
            )

        for sid, rec in self._devices.items():
            if rec.host == host and sid not in seen_ids and rec.state != "disconnected":
                rec.state = "disconnected"
                rec.disconnect_count += 1

        return self.report(now=ts)

    def attempt_write(self, stable_id: str, command: str) -> None:
        raise PermissionError(
            f"passive USB adapter forbids write/control '{command}' on {stable_id}"
        )

    def report(self, *, now: float | None = None) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        out = []
        for rec in sorted(self._devices.values(), key=lambda r: r.stable_id):
            effective_state = rec.state
            if effective_state == "connected" and (ts - rec.last_seen) > self._stale_after_s:
                effective_state = "stale"
            out.append(
                {
                    "stable_id": rec.stable_id,
                    "host": rec.host,
                    "vendor_product": rec.vendor_product,
                    "adapter": rec.adapter,
                    "device_class": rec.device_class,
                    "driver": rec.driver,
                    "descriptor_claims": rec.descriptor_claims,
                    "tested_capabilities": list(rec.tested_capabilities),
                    "state": effective_state,
                    "last_seen": rec.last_seen,
                    "disconnect_count": rec.disconnect_count,
                    "recovery_count": rec.recovery_count,
                    "passive_only": True,
                }
            )
        return {"observed_at": ts, "passive_only": True, "devices": out}


@dataclass(frozen=True)
class SensorReading:
    sensor_id: str
    zone: str
    occupied: bool
    observed_at: float
    authenticated: bool
    simulated: bool = False


class SpatialOccupancyReconciler:
    """Fail-closed occupancy state across mmWave/spatial sensors with isolated simulation."""

    def __init__(self, *, max_age_s: float = 60.0) -> None:
        self._max_age_s = float(max_age_s)
        self._live_readings: dict[str, SensorReading] = {}
        self._sim_readings: dict[str, SensorReading] = {}
        self._automation_events: list[dict[str, Any]] = []

    def ingest(self, reading: SensorReading) -> None:
        if not reading.authenticated:
            raise PermissionError(f"unauthenticated sensor reading from {reading.sensor_id}")
        target = self._sim_readings if reading.simulated else self._live_readings
        target[reading.sensor_id] = reading

    def reset_on_restart(self) -> None:
        """After restart, prior sensor states are discarded so occupancy defaults to unknown."""
        self._live_readings.clear()
        self._sim_readings.clear()

    def zone_state(
        self,
        zone: str,
        *,
        simulated: bool = False,
        now: float | None = None,
    ) -> dict[str, Any]:
        ts = time.time() if now is None else float(now)
        store = self._sim_readings if simulated else self._live_readings
        fresh = [
            r
            for r in store.values()
            if r.zone == zone and (ts - r.observed_at) <= self._max_age_s and (r.observed_at - ts) <= 10.0
        ]
        if not fresh:
            return {
                "zone": zone,
                "occupancy": "unknown",
                "reason": "missing_or_stale_evidence",
                "simulated": simulated,
                "sensor_count": 0,
            }
        values = {r.occupied for r in fresh}
        if len(values) > 1:
            return {
                "zone": zone,
                "occupancy": "unknown",
                "reason": "conflicting_sensor_readings",
                "simulated": simulated,
                "sensor_count": len(fresh),
            }
        occupied = next(iter(values))
        return {
            "zone": zone,
            "occupancy": "occupied" if occupied else "vacant",
            "reason": "verified_fresh_consensus",
            "simulated": simulated,
            "sensor_count": len(fresh),
        }

    def evaluate_automation(
        self, zone: str, *, simulated: bool = False, now: float | None = None
    ) -> dict[str, Any]:
        state = self.zone_state(zone, simulated=simulated, now=now)
        if simulated:
            return {
                "live_automation_triggered": False,
                "reason": "simulation_isolated",
                "state": state,
            }
        if state["occupancy"] == "unknown":
            return {
                "live_automation_triggered": False,
                "reason": state["reason"],
                "state": state,
            }
        ev = {
            "zone": zone,
            "occupancy": state["occupancy"],
            "at": time.time() if now is None else float(now),
        }
        self._automation_events.append(ev)
        return {
            "live_automation_triggered": True,
            "reason": "verified_live_evidence",
            "state": state,
        }

    @property
    def live_automation_events(self) -> list[dict[str, Any]]:
        return list(self._automation_events)
