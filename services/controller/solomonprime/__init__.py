"""SolomonPrime Wave 2+ Controller Modules (Telemetry, Fleet, Agents, Providers, Energy & Device Knowledge Brain).

Single-authority controller/broker layer for SolomonPrime. The TypeScript gateway
in this repository acts strictly as a channel/client/UI edge adapter and must not
create a competing coordinator or job queue.
"""

from .device_knowledge_brain import (
    DeviceKnowledgeBrain,
    SOLOMON_DEVICE_BRAIN_SEARCH_SCHEMA,
    SOLOMON_DEVICE_BRAIN_UPSERT_SCHEMA,
    build_device_vector_document,
    derive_canonical_device_id,
)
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
    "DeviceKnowledgeBrain",
    "EnergyTracker",
    "ReadOnlyModelQuotaAdapter",
    "RuntimeTelemetryCache",
    "SOLOMON_DEVICE_BRAIN_SEARCH_SCHEMA",
    "SOLOMON_DEVICE_BRAIN_UPSERT_SCHEMA",
    "SOLOMON_RUNTIME_SNAPSHOT_SCHEMA",
    "TELEMETRY_SECTIONS",
    "build_device_vector_document",
    "derive_canonical_device_id",
]
