"""SolomonPrime Wave 2+ Controller Modules (Telemetry, Fleet, Agents, Providers, Energy, Device Brain & Coordinator Handoff).

Single-authority controller/broker layer for SolomonPrime. The TypeScript gateway
in this repository acts strictly as a channel/client/UI edge adapter and must not
create a competing coordinator or job queue.
"""

from .coordinator_handoff import (
    CoordinatorHandoffManager,
    CoordinatorPolicyError,
    FreeModelCoordinatorRouter,
    REQUIRED_HANDOFF_GATES,
    SOLOMON_COORDINATOR_STATUS_SCHEMA,
)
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
    "CoordinatorHandoffManager",
    "CoordinatorPolicyError",
    "DeviceKnowledgeBrain",
    "EnergyTracker",
    "FreeModelCoordinatorRouter",
    "REQUIRED_HANDOFF_GATES",
    "ReadOnlyModelQuotaAdapter",
    "RuntimeTelemetryCache",
    "SOLOMON_COORDINATOR_STATUS_SCHEMA",
    "SOLOMON_DEVICE_BRAIN_SEARCH_SCHEMA",
    "SOLOMON_DEVICE_BRAIN_UPSERT_SCHEMA",
    "SOLOMON_RUNTIME_SNAPSHOT_SCHEMA",
    "TELEMETRY_SECTIONS",
    "build_device_vector_document",
    "derive_canonical_device_id",
]
