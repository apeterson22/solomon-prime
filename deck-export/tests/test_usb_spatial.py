import pytest

from solomonprime.usb_spatial import (
    PassiveUSBRegistry,
    SensorReading,
    SpatialOccupancyReconciler,
)


def test_usb_passive_inventory_disconnect_recovery_and_write_guard():
    reg = PassiveUSBRegistry(stale_after_s=60.0)
    obs = [
        {"vendor_product": "2341:0043", "bus": "3", "dev": "2", "driver": "cdc_acm", "description": "Arduino Uno R3"},
        {"vendor_product": "303a:1001", "bus": "5", "dev": "3", "driver": "cdc_acm", "description": "Espressif JTAG"},
        {"vendor_product": "0b05:180a", "bus": "1", "dev": "3", "driver": "btusb", "description": "Broadcom BT"},
    ]
    r1 = reg.ingest_snapshot("controller-node", obs, now=100.0)
    assert len(r1["devices"]) == 3
    assert all(d["state"] == "connected" for d in r1["devices"])

    # Simulate Arduino disconnect
    r2 = reg.ingest_snapshot("controller-node", obs[1:], now=110.0)
    uno = next(d for d in r2["devices"] if d["vendor_product"] == "2341:0043")
    assert uno["state"] == "disconnected"
    assert uno["disconnect_count"] == 1

    # Simulate reconnect recovery
    r3 = reg.ingest_snapshot("controller-node", obs, now=120.0)
    uno2 = next(d for d in r3["devices"] if d["vendor_product"] == "2341:0043")
    assert uno2["state"] == "connected"
    assert uno2["recovery_count"] == 1

    # Write/control attempts always fail closed
    with pytest.raises(PermissionError):
        reg.attempt_write(uno2["stable_id"], "flash_firmware")


def test_spatial_occupancy_fail_closed_and_simulation_isolation():
    rec = SpatialOccupancyReconciler(max_age_s=60.0)

    # Missing evidence -> unknown, no automation
    assert rec.zone_state("workshop", now=100.0)["occupancy"] == "unknown"
    assert rec.evaluate_automation("workshop", now=100.0)["live_automation_triggered"] is False

    # Unauthenticated sensor rejected
    with pytest.raises(PermissionError):
        rec.ingest(SensorReading("mmw-bad", "workshop", True, 100.0, authenticated=False))

    # Conflicting live sensors -> unknown
    rec.ingest(SensorReading("mmw-1", "workshop", True, 100.0, authenticated=True))
    rec.ingest(SensorReading("mmw-2", "workshop", False, 100.0, authenticated=True))
    c = rec.zone_state("workshop", now=110.0)
    assert c["occupancy"] == "unknown"
    assert c["reason"] == "conflicting_sensor_readings"

    # Consensus -> occupied
    rec.ingest(SensorReading("mmw-2", "workshop", True, 112.0, authenticated=True))
    assert rec.zone_state("workshop", now=115.0)["occupancy"] == "occupied"

    # Stale reading -> unknown
    assert rec.zone_state("workshop", now=200.0)["occupancy"] == "unknown"

    # Isolated simulation never triggers live automation
    rec.ingest(SensorReading("sim-1", "workshop", True, 200.0, authenticated=True, simulated=True))
    sim = rec.evaluate_automation("workshop", simulated=True, now=201.0)
    assert sim["state"]["occupancy"] == "occupied"
    assert sim["live_automation_triggered"] is False
    assert rec.live_automation_events == []

    # Restart clears state -> unknown
    rec.reset_on_restart()
    assert rec.zone_state("workshop", now=202.0)["occupancy"] == "unknown"
