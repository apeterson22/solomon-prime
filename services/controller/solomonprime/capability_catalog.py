"""Automatic Capability Registration Catalog (Phase 10C).

Every existing and future SolomonPrime capability (cameras, Kinect, robotics,
farm sensors, Raspberry Pi nodes, ESP32, Bluetooth, Blender, OpenSCAD,
knowledge collections, external agents, model providers, Home Assistant, MQTT,
document services, infrastructure tools) must register a full typed declaration.

Invariants:
  - Complete authorized catalog stays OUTSIDE active LLM context.
  - `select_for_context()` injects only `verified_enabled` capabilities matching
    intent, principal authorization scopes, model compatibility, and token budget.
  - New integrations default to `disabled_unverified` until identity,
    compatibility, and permissions are explicitly verified.
"""

from __future__ import annotations

import json
import re
import time
from dataclasses import asdict, dataclass, field
from typing import Any


CAPABILITY_CATEGORIES: frozenset[str] = frozenset(
    {
        "camera",
        "kinect",
        "robotics",
        "farm_sensor",
        "raspberry_pi",
        "esp32",
        "bluetooth",
        "engineering_app",
        "blender",
        "openscad",
        "knowledge_collection",
        "external_agent",
        "model_provider",
        "home_assistant",
        "mqtt",
        "document_service",
        "infrastructure_tool",
    }
)

OPERATIONAL_STATUSES: frozenset[str] = frozenset(
    {"disabled_unverified", "verified_enabled", "degraded", "unavailable"}
)

SIDE_EFFECT_LEVELS: frozenset[str] = frozenset(
    {"none", "read_only", "mutating", "hardware_io"}
)

PRIVACY_CLASSES: frozenset[str] = frozenset(
    {"local_only_household", "local_only_operator", "internal_lan", "cloud_gated"}
)

# Measured staging defaults from Spatial Kit README tuning matrix
STAGING_CONFIG_DEFAULTS: dict[str, dict[str, Any]] = {
    "workstation_cad": {
        "default_worker": "compute-node",
        "gpu_policy": "GTX 970 reserved for display; Blender CPU Cycles (-t 2)",
        "openscad_path": "/usr/bin/openscad",
        "blender_path": "/usr/bin/blender",
    },
    "host_vision": {
        "cameras_per_bus": 1,
        "resolution": "640x480",
        "max_fps": 30,
        "exclude_metadata_interfaces": True,
    },
    "model_vision": {
        "preserve_resident_27b": True,
        "placement": "cpu_only_no_vram_eviction",
        "num_gpu": 0,
    },
    "openwebui_subagents": {
        "max_concurrent": 1,
        "max_async": 1,
        "max_iterations": 4,
        "max_output": 4000,
        "function_calling": "native",
    },
    "homecore_knowledge": {
        "credential_scope": "graph:read_only",
        "per_user_acl": True,
        "fallback_fixtures": False,
    },
    "homecore_spatial": {
        "require_calibrated_positions": True,
        "exclude_simulated_from_live": True,
        "default_ttl_s": 30,
    },
    "robotics": {
        "simulation_only": True,
        "physical_actuation_enabled": False,
        "require_physical_estop_before_motor": True,
    },
    "trainer_issue_13": {
        "device": "cpu_only",
        "max_cpu_cores": 1,
        "max_ram_mib": 512,
        "min_idle_seconds": 1200,
        "max_run_seconds": 600,
        "max_daily_seconds": 1800,
        "require_independent_validation": True,
    },
    "chat_tools": {
        "structured_tool_calls_only": True,
        "parse_assistant_text_as_tool": False,
        "single_receipt_idempotency": True,
    },
}


@dataclass
class CapabilityDeclaration:
    capability_id: str
    version: str
    category: str
    description: str
    authorization_scopes: tuple[str, ...]
    context_requirements: dict[str, Any]
    input_schema: dict[str, Any]
    output_schema: dict[str, Any]
    estimated_token_cost: int
    resource_requirements: dict[str, Any]
    availability: str
    privacy_classification: str
    supported_models: tuple[str, ...]
    execution_timeout_s: float
    side_effects: str
    health_check: str
    operational_status: str = "disabled_unverified"
    verified_identity: bool = False
    verified_compatibility: bool = False
    verified_permissions: bool = False
    keywords: tuple[str, ...] = ()
    registered_at: float = field(default_factory=time.time)
    verified_by: str = ""
    verified_at: float | None = None

    def validate(self) -> None:
        if not self.capability_id or not re.match(r"^[a-z0-9][a-z0-9._-]{1,63}$", self.capability_id):
            raise ValueError(f"Invalid capability_id: {self.capability_id!r}")
        if not self.version:
            raise ValueError("version is required")
        if self.category not in CAPABILITY_CATEGORIES:
            raise ValueError(f"Unsupported capability category: {self.category!r}")
        if self.side_effects not in SIDE_EFFECT_LEVELS:
            raise ValueError(f"Invalid side_effects level: {self.side_effects!r}")
        if self.privacy_classification not in PRIVACY_CLASSES:
            raise ValueError(f"Invalid privacy_classification: {self.privacy_classification!r}")
        if self.operational_status not in OPERATIONAL_STATUSES:
            raise ValueError(f"Invalid operational_status: {self.operational_status!r}")
        if self.estimated_token_cost < 0:
            raise ValueError("estimated_token_cost must be >= 0")
        if self.execution_timeout_s <= 0:
            raise ValueError("execution_timeout_s must be > 0")
        if self.operational_status == "verified_enabled" and not (
            self.verified_identity and self.verified_compatibility and self.verified_permissions
        ):
            raise ValueError(
                f"Capability {self.capability_id} cannot be verified_enabled until identity, "
                "compatibility, and permissions are all verified."
            )

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d["authorization_scopes"] = list(self.authorization_scopes)
        d["supported_models"] = list(self.supported_models)
        d["keywords"] = list(self.keywords)
        return d

    def to_openai_tool(self) -> dict[str, Any]:
        return {
            "type": "function",
            "function": {
                "name": self.capability_id.replace(".", "_").replace("-", "_"),
                "description": self.description,
                "parameters": self.input_schema or {"type": "object", "properties": {}},
            },
        }


class CapabilityRegistry:
    """Searchable capability catalog kept outside active inference context."""

    def __init__(self) -> None:
        self._items: dict[str, CapabilityDeclaration] = {}

    def register(self, decl: CapabilityDeclaration, *, allow_preverified: bool = False) -> CapabilityDeclaration:
        """Register a capability. New integrations default to disabled_unverified."""
        if not allow_preverified:
            decl.operational_status = "disabled_unverified"
            decl.verified_identity = False
            decl.verified_compatibility = False
            decl.verified_permissions = False
            decl.verified_by = ""
            decl.verified_at = None
        decl.validate()
        self._items[decl.capability_id] = decl
        return decl

    def verify_and_enable(
        self,
        capability_id: str,
        *,
        verifier_actor: str,
        identity_ok: bool,
        compatibility_ok: bool,
        permissions_ok: bool,
        availability: str = "online",
    ) -> CapabilityDeclaration:
        decl = self._items.get(capability_id)
        if decl is None:
            raise KeyError(f"Unknown capability: {capability_id}")
        decl.verified_identity = bool(identity_ok)
        decl.verified_compatibility = bool(compatibility_ok)
        decl.verified_permissions = bool(permissions_ok)
        decl.availability = availability
        if identity_ok and compatibility_ok and permissions_ok and availability == "online":
            decl.operational_status = "verified_enabled"
            decl.verified_by = verifier_actor
            decl.verified_at = time.time()
        elif availability != "online":
            decl.operational_status = "unavailable"
        else:
            decl.operational_status = "disabled_unverified"
        decl.validate()
        return decl

    def set_status(self, capability_id: str, status: str, *, availability: str | None = None) -> CapabilityDeclaration:
        decl = self._items.get(capability_id)
        if decl is None:
            raise KeyError(f"Unknown capability: {capability_id}")
        decl.operational_status = status
        if availability is not None:
            decl.availability = availability
        decl.validate()
        return decl

    def get(self, capability_id: str) -> CapabilityDeclaration | None:
        return self._items.get(capability_id)

    def search(
        self,
        query: str = "",
        *,
        category: str | None = None,
        only_enabled: bool = False,
    ) -> list[dict[str, Any]]:
        q = (query or "").strip().lower()
        out = []
        for decl in sorted(self._items.values(), key=lambda x: x.capability_id):
            if category and decl.category != category:
                continue
            if only_enabled and decl.operational_status != "verified_enabled":
                continue
            if q:
                hay = f"{decl.capability_id} {decl.category} {decl.description} {' '.join(decl.keywords)}".lower()
                if q not in hay and not any(tok in hay for tok in q.split() if len(tok) >= 3):
                    continue
            out.append(decl.to_dict())
        return out

    def select_for_context(
        self,
        query: str,
        *,
        principal_scopes: frozenset[str] | set[str],
        model_id: str = "solomonprime-local",
        token_budget: int = 900,
        max_tools: int = 5,
        allow_mutating: bool = False,
    ) -> list[CapabilityDeclaration]:
        """Select only verified, authorized, compatible capabilities fitting the token budget."""
        q_tokens = {t for t in re.findall(r"[a-z0-9_-]{3,}", (query or "").lower())}
        scored: list[tuple[int, CapabilityDeclaration]] = []
        for decl in self._items.values():
            if decl.operational_status != "verified_enabled":
                continue
            if decl.availability != "online":
                continue
            if not allow_mutating and decl.side_effects in {"mutating", "hardware_io"}:
                continue
            if decl.authorization_scopes and not any(s in principal_scopes for s in decl.authorization_scopes):
                continue
            if decl.supported_models and "*" not in decl.supported_models and model_id not in decl.supported_models:
                continue
            hay = set(re.findall(r"[a-z0-9_-]{3,}", f"{decl.capability_id} {decl.category} {decl.description} {' '.join(decl.keywords)}".lower()))
            overlap = len(q_tokens & hay)
            if overlap > 0:
                scored.append((overlap, decl))

        scored.sort(key=lambda pair: (-pair[0], pair[1].estimated_token_cost, pair[1].capability_id))
        chosen: list[CapabilityDeclaration] = []
        used_tokens = 0
        for _, decl in scored:
            if len(chosen) >= max_tools:
                break
            if used_tokens + decl.estimated_token_cost > token_budget:
                continue
            chosen.append(decl)
            used_tokens += decl.estimated_token_cost
        return chosen

    def apply_verified_test_results(
        self,
        evidence_by_id: dict[str, dict[str, Any]],
        *,
        verifier_actor: str = "stage-spatial-kit-20261223",
    ) -> dict[str, str]:
        """Replace blanket disabled_unverified with exact per-capability tested states without loosening safety gates."""
        updated: dict[str, str] = {}
        for cap_id, ev in evidence_by_id.items():
            decl = self._items.get(cap_id)
            if decl is None:
                continue
            target_status = str(ev.get("status") or "").strip()
            avail = str(ev.get("availability") or decl.availability)
            if "description" in ev and isinstance(ev["description"], str) and ev["description"].strip():
                decl.description = ev["description"].strip()
            if "health_check" in ev and isinstance(ev["health_check"], str) and ev["health_check"].strip():
                decl.health_check = ev["health_check"].strip()
            if target_status == "verified_enabled":
                # Safety gate: never allow verified_enabled unless all three verification flags are explicitly True
                self.verify_and_enable(
                    cap_id,
                    verifier_actor=verifier_actor,
                    identity_ok=bool(ev.get("identity_ok", False)),
                    compatibility_ok=bool(ev.get("compatibility_ok", False)),
                    permissions_ok=bool(ev.get("permissions_ok", False)),
                    availability=avail,
                )
            elif target_status in OPERATIONAL_STATUSES:
                self.set_status(cap_id, target_status, availability=avail)
            updated[cap_id] = decl.operational_status
        return updated

    def summary(self) -> dict[str, Any]:
        counts: dict[str, int] = {s: 0 for s in sorted(OPERATIONAL_STATUSES)}
        by_cat: dict[str, int] = {}
        for d in self._items.values():
            counts[d.operational_status] = counts.get(d.operational_status, 0) + 1
            by_cat[d.category] = by_cat.get(d.category, 0) + 1
        return {
            "total_registered": len(self._items),
            "by_status": counts,
            "by_category": by_cat,
            "catalog_token_cost_if_all_injected": sum(d.estimated_token_cost for d in self._items.values()),
        }


def build_default_catalog() -> CapabilityRegistry:
    """Seed the SolomonPrime capability catalog honestly (verified live vs disabled/unattached)."""
    reg = CapabilityRegistry()

    verified_live = [
        CapabilityDeclaration(
            capability_id="get_system_status",
            version="10b.1",
            category="infrastructure_tool",
            description="Compact read-only live status across ControllerNode, StorageNode, ComputeNode, GPUs, services, agents, and alerts.",
            authorization_scopes=("health",),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3500},
            input_schema={"type": "object", "properties": {"detail": {"type": "string"}, "page": {"type": "integer"}, "limit": {"type": "integer"}}},
            output_schema={"type": "object"},
            estimated_token_cost=145,
            resource_requirements={"host": "controller-node", "gpu": False},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/system_status",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("status", "health", "controller-node", "storage-node", "compute-node", "gpu", "vram", "memory", "services", "agents", "nodes"),
            verified_by="phase10b-controller",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.knowledge.search",
            version="10c.1",
            category="knowledge_collection",
            description="ACL-enforced hybrid BM25 + vector + knowledge graph search over authorized local collections.",
            authorization_scopes=("knowledge",),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3600},
            input_schema={"type": "object", "properties": {"q": {"type": "string"}, "limit": {"type": "integer"}}, "required": ["q"]},
            output_schema={"type": "object"},
            estimated_token_cost=120,
            resource_requirements={"host": "controller-node", "storage": "local_ssd"},
            availability="online",
            privacy_classification="local_only_household",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/knowledge/search",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("knowledge", "document", "search", "memory", "vault", "citation", "obsidian"),
            verified_by="phase10c-memory",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.broker.jobs",
            version="8.1",
            category="external_agent",
            description="Inspect ControllerNode single-authority broker jobs for Codex and AGY workers.",
            authorization_scopes=("health", "improvement"),
            context_requirements={"min_ctx": 4096},
            input_schema={"type": "object", "properties": {"limit": {"type": "integer"}}},
            output_schema={"type": "object"},
            estimated_token_cost=110,
            resource_requirements={"host": "controller-node"},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/jobs",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("jobs", "broker", "codex", "agy", "agent", "task"),
            verified_by="phase8-broker",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.engineering.orchestrator",
            version="12a.1",
            category="external_agent",
            description="Inspect ControllerNode continuous engineering queue: GitHub issues, persistent leases, agent quotas, checkpoints, shadow parity, and pending approvals.",
            authorization_scopes=("health", "improvement"),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3600},
            input_schema={"type": "object", "properties": {}},
            output_schema={"type": "object"},
            estimated_token_cost=125,
            resource_requirements={"host": "controller-node", "storage": "local_ssd"},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/orchestration",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("orchestration", "github", "issues", "leases", "quota", "checkpoints", "shadow", "approvals", "codex", "copilot", "agy"),
            verified_by="phase12a-orchestrator",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.dream.status",
            version="13b.1",
            category="infrastructure_tool",
            description="Read verified Dream Mode learning state, recent experiments, improvement delta, hardware caps, and checkpoints.",
            authorization_scopes=("health", "improvement"),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3500},
            input_schema={"type": "object", "properties": {"q": {"type": "string"}}},
            output_schema={"type": "object"},
            estimated_token_cost=120,
            resource_requirements={"host": "controller-node", "storage": "local_ssd"},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/dream/status",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("dream", "training", "learn", "learned", "experiments", "improved", "pause", "checkpoint"),
            verified_by="phase13b-dream-mode",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.agents.registry",
            version="14a.1",
            category="infrastructure_tool",
            description="Inspect persistent native SolomonPrime agents (18 profiles) and dispatch approved low-risk local tasks (cloud disabled).",
            authorization_scopes=("health", "improvement"),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3800},
            input_schema={"type": "object", "properties": {"q": {"type": "string"}, "category": {"type": "string"}}},
            output_schema={"type": "object"},
            estimated_token_cost=125,
            resource_requirements={"host": "controller-node", "storage": "local_ssd"},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/agents",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("agents", "native", "workforce", "ops", "tester", "architect", "dispatch", "local"),
            verified_by="phase14a-agents",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="solomon.providers.openrouter_free",
            version="14a.1",
            category="model_provider",
            description="Inspect server-side free-only OpenRouter connection health, dynamic zero-price model catalog, and TED usage (local remains default).",
            authorization_scopes=("cost", "health"),
            context_requirements={"min_ctx": 4096, "max_result_bytes": 3200},
            input_schema={"type": "object", "properties": {"modality": {"type": "string"}}},
            output_schema={"type": "object"},
            estimated_token_cost=110,
            resource_requirements={"host": "controller-node", "storage": "local_ssd"},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("*",),
            execution_timeout_s=5.0,
            side_effects="read_only",
            health_check="http://172.17.0.1:8766/tools/providers",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("openrouter", "provider", "providers", "free", "cloud", "catalog", "ted"),
            verified_by="phase14a-openrouter",
            verified_at=time.time(),
        ),
    ]
    for d in verified_live:
        reg.register(d, allow_preverified=True)

    # Per-capability honest status (replacing blanket disabled_unverified with exact tested/hardware states; safety gates intact)
    # 1) Verified safe local capabilities (explicitly tested in staging; approval/hardware safety gates preserved)
    stage_verified_safe = [
        CapabilityDeclaration(
            capability_id="cad.openscad.preview",
            version="2021.01",
            category="openscad",
            description="Native /usr/bin/openscad solid-to-STL generation on compute-node (NoNewPrivileges-safe, zero shell).",
            authorization_scopes=("hardware",),
            context_requirements={"min_ctx": 4096},
            input_schema={"type": "object", "properties": {}},
            output_schema={"type": "object"},
            estimated_token_cost=120,
            resource_requirements={"default_worker": "compute-node", "gpu": False},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("solomonprime-local",),
            execution_timeout_s=75.0,
            side_effects="read_only",
            health_check="compute-node:/usr/bin/openscad",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("openscad", "cad", "stl", "compute-node"),
            verified_by="stage-spatial-kit-20261223",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="cad.blender.render",
            version="5.0.1",
            category="blender",
            description="Native /usr/bin/blender CPU Cycles render on compute-node (-t 2; GTX 970 display & ControllerNode inference GPUs preserved).",
            authorization_scopes=("hardware",),
            context_requirements={"min_ctx": 4096},
            input_schema={"type": "object", "properties": {}},
            output_schema={"type": "object"},
            estimated_token_cost=130,
            resource_requirements={"default_worker": "compute-node", "device": "CPU", "threads": 2},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("solomonprime-local",),
            execution_timeout_s=90.0,
            side_effects="read_only",
            health_check="compute-node:/usr/bin/blender",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("blender", "cad", "cycles", "render", "compute-node"),
            verified_by="stage-spatial-kit-20261223",
            verified_at=time.time(),
        ),
        CapabilityDeclaration(
            capability_id="hardware.robotics.sim",
            version="1.0.0",
            category="robotics",
            description="Deterministic offline rover simulation & telemetry (physical motor actuation permanently gated pending hardware E-stop).",
            authorization_scopes=("hardware",),
            context_requirements={"min_ctx": 4096},
            input_schema={"type": "object", "properties": {}},
            output_schema={"type": "object"},
            estimated_token_cost=115,
            resource_requirements={"simulation_only": True, "physical_actuation": False},
            availability="online",
            privacy_classification="local_only_operator",
            supported_models=("solomonprime-local",),
            execution_timeout_s=15.0,
            side_effects="read_only",
            health_check="solomonprime.rover_sim:evaluate_policy",
            operational_status="verified_enabled",
            verified_identity=True,
            verified_compatibility=True,
            verified_permissions=True,
            keywords=("robotics", "rover", "simulation", "estop"),
            verified_by="stage-spatial-kit-20261223",
            verified_at=time.time(),
        ),
    ]
    for d in stage_verified_safe:
        reg.register(d, allow_preverified=True)

    # 2) Hardware-specific / policy-gated capabilities with exact tested states (no blanket disabled_unverified)
    non_enabled_matrix = [
        # Physical C210 verified on compute-node (/dev/video0 capture + /dev/video1 metadata collapsed); host capture stays opt-in/hardware_io
        ("hardware.camera.local", "camera", "Local V4L2 camera probe verified on compute-node (1 Logitech C210; 0 on controller-node/storage-node); capture requires explicit consent.", "hardware_io", "online", "degraded"),
        # Unattached hardware -> explicit 'unavailable'
        ("hardware.kinect.spatial", "kinect", "Kinect depth & spatial sensor adapter (no Kinect hardware attached on any node)", "hardware_io", "unavailable", "unavailable"),
        ("hardware.farm.sensors", "farm_sensor", "Operations & Estate environmental & soil sensors (no physical sensors enrolled yet)", "read_only", "unavailable", "unavailable"),
        ("hardware.rpi.nodes", "raspberry_pi", "Raspberry Pi edge nodes (no RPi nodes enrolled yet)", "read_only", "unavailable", "unavailable"),
        ("home.assistant.bridge", "home_assistant", "Home Assistant local bridge (not yet deployed on StorageNode)", "mutating", "unavailable", "unavailable"),
        ("home.mqtt.broker", "mqtt", "Local MQTT telemetry bus (not yet deployed on StorageNode)", "read_only", "unavailable", "unavailable"),
        # Policy-gated / unverified integrations -> remain 'disabled_unverified' (safety gates strictly preserved!)
        ("hardware.esp32.edge", "esp32", "ESP32 microcontroller telemetry (passive USB seen on ControllerNode; serial I/O remains unapproved)", "hardware_io", "offline", "disabled_unverified"),
        ("hardware.bluetooth.ble", "bluetooth", "Bluetooth LE passive beacon scanner (disabled until operator approval)", "read_only", "offline", "disabled_unverified"),
        ("provider.cloud.gated", "model_provider", "Budget-capped paid cloud model dispatch (explicitly disabled by zero-paid-fallback policy)", "read_only", "offline", "disabled_unverified"),
        ("solomon.dream.trainer.worker", "external_agent", "Issue #13 Dream Mode CPU specialist trainer (1 core, 512 MiB, idle 20m; gated on scheduler lease + independent validation)", "mutating", "offline", "disabled_unverified"),
    ]
    for cid, cat, desc, side_fx, avail, exact_status in non_enabled_matrix:
        decl = reg.register(
            CapabilityDeclaration(
                capability_id=cid,
                version="0.2.0",
                category=cat,
                description=desc,
                authorization_scopes=("hardware",),
                context_requirements={"min_ctx": 4096},
                input_schema={"type": "object", "properties": {}},
                output_schema={"type": "object"},
                estimated_token_cost=140,
                resource_requirements={"approval_required": True},
                availability=avail,
                privacy_classification="local_only_household",
                supported_models=("solomonprime-local",),
                execution_timeout_s=15.0,
                side_effects=side_fx,
                health_check="verified_inventory" if exact_status != "disabled_unverified" else "policy_gated",
                keywords=(cat, cid.split(".")[-1]),
            ),
            allow_preverified=False,
        )
        if exact_status != "disabled_unverified":
            reg.set_status(cid, exact_status, availability=avail)
    return reg
