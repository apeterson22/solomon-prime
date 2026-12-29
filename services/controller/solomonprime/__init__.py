"""SolomonPrime Wave 2 Controller Modules (Telemetry, Fleet, Agents, Providers & Energy).

Single-authority controller/broker layer for SolomonPrime. The TypeScript gateway
in this repository acts strictly as a channel/client/UI edge adapter and must not
create a competing coordinator or job queue.
"""

from .runtime_telemetry_cache import (
    BackgroundTelemetryPoller,
    RuntimeTelemetryCache,
    SOLOMON_RUNTIME_SNAPSHOT_SCHEMA,
    TELEMETRY_SECTIONS,
)
from .energy import EnergyTracker
from .quota_adapter import ReadOnlyModelQuotaAdapter

__all__ = [
    "BackgroundTelemetryPoller",
    "EnergyTracker",
    "ReadOnlyModelQuotaAdapter",
    "RuntimeTelemetryCache",
    "SOLOMON_RUNTIME_SNAPSHOT_SCHEMA",
    "TELEMETRY_SECTIONS",
]
