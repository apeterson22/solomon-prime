"""Typed, bounded spatial readings and passive adapter contracts.

This module does not open devices. Adapters receive an operator-selected reader;
actuation is intentionally absent from the interface.
"""
from __future__ import annotations

from dataclasses import dataclass
import math
import time
from typing import Any, Callable


SOURCES = {"measured", "inferred", "simulated"}
KINDS = {"kinect_depth", "usb_camera", "esp32", "bluetooth", "wifi", "mmwave", "environmental"}
MAX_POINTS = 100_000


@dataclass(frozen=True)
class SpatialSample:
    device_id: str
    kind: str
    observed_at: float
    frame_id: str
    source: str
    confidence: float
    payload: dict[str, Any]

    def __post_init__(self):
        if not self.device_id or len(self.device_id) > 128 or self.kind not in KINDS:
            raise ValueError("invalid spatial device identity or kind")
        if self.source not in SOURCES or not math.isfinite(self.observed_at):
            raise ValueError("invalid source classification or timestamp")
        if not math.isfinite(self.confidence) or not 0 <= self.confidence <= 1:
            raise ValueError("confidence must be finite and within [0,1]")
        if not isinstance(self.payload, dict):
            raise ValueError("spatial payload must be a mapping")
        points = self.payload.get("points")
        if points is not None:
            if not isinstance(points, (list, tuple)) or len(points) > MAX_POINTS:
                raise ValueError("point cloud exceeds bounded sample size")
            for point in points:
                if len(point) != 3 or not all(math.isfinite(float(v)) for v in point):
                    raise ValueError("point cloud contains invalid coordinates")


def transform_point(point: tuple[float, float, float], matrix: tuple[tuple[float, ...], ...]):
    """Apply a validated homogeneous 4x4 transform to one XYZ point."""
    if len(matrix) != 4 or any(len(row) != 4 for row in matrix):
        raise ValueError("coordinate transform must be 4x4")
    values = tuple(float(x) for x in point) + (1.0,)
    result = tuple(sum(float(matrix[r][c]) * values[c] for c in range(4)) for r in range(4))
    if not all(math.isfinite(x) for x in result) or abs(result[3]) < 1e-12:
        raise ValueError("invalid transformed coordinate")
    return tuple(x / result[3] for x in result[:3])


class PassiveDeviceAdapter:
    """Adapter shell. Reader callback is supplied by a separately authorized integration."""
    def __init__(self, kind: str, reader: Callable[[], dict[str, Any]] | None = None):
        if kind not in KINDS:
            raise ValueError("unsupported device kind")
        self.kind, self.reader, self.connected = kind, reader, False

    def discover(self):
        return {"kind": self.kind, "available": self.reader is not None, "source": "adapter_configuration"}

    def identify(self):
        return {"kind": self.kind, "identity_confidence": 0.0, "verified": False}

    def capabilities(self):
        return {"read": self.reader is not None, "self_test": self.reader is not None, "write": False, "actuation": False}

    def health(self):
        return {"connected": self.connected, "kind": self.kind}

    def connect(self):
        if self.reader is None:
            raise RuntimeError("no authorized read-only device source configured")
        self.connected = True

    def read(self, *, device_id: str, frame_id: str = "sensor") -> SpatialSample:
        if not self.connected or self.reader is None:
            raise RuntimeError("adapter is disconnected")
        item = self.reader()
        return SpatialSample(device_id=device_id, kind=self.kind,
            observed_at=float(item.get("observed_at", time.time())), frame_id=frame_id,
            source=item.get("source", "measured"), confidence=float(item.get("confidence", 1.0)),
            payload=item.get("payload", {}))

    def self_test(self):
        sample = self.read(device_id="self-test")
        return {"ok": True, "kind": self.kind, "source": sample.source}

    def disconnect(self):
        self.connected = False


class KinectDepthAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("kinect_depth", reader)
class USBCameraAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("usb_camera", reader)
class ESP32TelemetryAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("esp32", reader)
class BluetoothMeasurementAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("bluetooth", reader)
class WiFiMeasurementAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("wifi", reader)
class MmWaveAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("mmwave", reader)
class EnvironmentalAdapter(PassiveDeviceAdapter):
    def __init__(self, reader=None): super().__init__("environmental", reader)
