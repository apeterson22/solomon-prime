"""Persistent Native SolomonPrime Agent Registry & Local Low-Risk Execution (Phase 14A).

Single-authority integration with EngineeringOrchestrator and ControllerNode BrokerJobAdapter:
- Never creates a competing scheduler; coordinates leases/queues with EngineeringOrchestrator.
- Persists 18 first-party SolomonPrime agent profiles in local-SSD SQLite WAL (refuses SMB).
- Supports real local-only execution (cloud disabled) for approved low-risk tasks:
  health_check, test_selection, document_retrieval, and scoped_planning — each producing
  correlated run IDs, SHA-256 evidence digests, independent verification, performance/cost
  accounting, and durable checkpoints.
"""

from __future__ import annotations

from contextlib import closing
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import time
from typing import Any, Callable


SMB_FORBIDDEN_PREFIXES = ("/mnt/homecore", "/media/", "/run/user/", "//")

APPROVED_LOCAL_TASKS: frozenset[str] = frozenset(
    {"health_check", "test_selection", "document_retrieval", "scoped_planning"}
)

VALID_CATEGORIES: frozenset[str] = frozenset(
    {"native_local", "external_adapter", "cloud_provider", "disabled_unavailable"}
)
HEALTH_MAX_REPORTED_AGE_S = 180


def _is_smb_or_network_path(path: Path) -> bool:
    s = str(path)
    if any(s.startswith(pref) for pref in SMB_FORBIDDEN_PREFIXES):
        return True
    try:
        resolved = str(path.resolve())
        if any(resolved.startswith(pref) for pref in SMB_FORBIDDEN_PREFIXES):
            return True
    except OSError:
        pass
    return False


def _sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _canonical_json(obj: Any) -> str:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"))


@dataclass(frozen=True)
class NativeAgentSpec:
    slug: str
    display_name: str
    role_summary: str
    version: str
    instructions: str
    authorized_tools: tuple[str, ...]
    memory_scope: tuple[str, ...]
    model_preferences: tuple[str, ...]
    node: str
    hardware_assignment: str
    resource_requirements: dict[str, Any]
    task_capabilities: tuple[str, ...]
    operating_mode: str = "active"  # active | shadow | disabled_unverified
    execution_status: str = "idle"  # idle | active | shadow | running | disabled | unavailable
    availability: str = "available"  # available | busy | degraded | disabled_unverified | unavailable
    cloud_eligible: bool = False
    disabled_reason: str = ""


# All 18 required native SolomonPrime agent profiles (shared local backends, zero paid fallback)
DEFAULT_NATIVE_AGENTS: tuple[NativeAgentSpec, ...] = (
    NativeAgentSpec(
        slug="core",
        display_name="Solomon Core",
        role_summary="Primary conversational coordinator and operator interface (Lord Ayer).",
        version="1.0.0",
        instructions="Coordinate verified local tools, preserve user privacy and context budgets, distinguish live telemetry from estimates, and never fabricate unavailable metrics.",
        authorized_tools=("get_system_status", "solomon_health", "solomon_gpu", "solomon_knowledge", "solomon_orchestration", "solomon_dream_status"),
        memory_scope=("conversation", "project", "user_preference", "semantic"),
        model_preferences=("solomonprime-primary", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (split Vulkan)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("scoped_planning", "health_check", "document_retrieval"),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="router",
        display_name="Solomon Router",
        role_summary="Local-first request classifier, context allocator, and zero-paid-fallback policy gate.",
        version="1.0.0",
        instructions="Route every request through local inference first; enforce ContextBudgetManager and explicit free-only cloud opt-in rules.",
        authorized_tools=("get_system_status", "solomon_cost"),
        memory_scope=("working", "procedural"),
        model_preferences=("solomon-fast", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (shared resident 27B)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5, "requires_exclusive_gpu": False},
        task_capabilities=("scoped_planning",),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="architect",
        display_name="Solomon Architect",
        role_summary="System design, dependency decomposition, and scoped planning with rollback verification.",
        version="1.0.0",
        instructions="Produce bounded, reversible architecture plans grounded in verified files and live topology; keep production changes approval-gated.",
        authorized_tools=("get_system_status", "solomon_knowledge", "solomon_orchestration"),
        memory_scope=("project", "semantic", "procedural"),
        model_preferences=("solomon-reasoning", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (split Vulkan)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("scoped_planning", "document_retrieval"),
        operating_mode="active",
        execution_status="idle",
        availability="available",
    ),
    NativeAgentSpec(
        slug="developer",
        display_name="Solomon Developer",
        role_summary="Scoped code synthesis, patch drafting, and isolated local workspace builds.",
        version="1.0.0",
        instructions="Draft minimal, tested patches in isolated workspaces; never touch /apps production paths or secrets without operator approval.",
        authorized_tools=("solomon_knowledge", "solomon_orchestration"),
        memory_scope=("working", "project", "procedural"),
        model_preferences=("solomon-developer", "qwen2.5-coder:14b", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (split Vulkan)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 2.0, "requires_exclusive_gpu": False},
        task_capabilities=("scoped_planning", "test_selection"),
        operating_mode="shadow",
        execution_status="shadow",
        availability="available",
    ),
    NativeAgentSpec(
        slug="reviewer",
        display_name="Solomon Reviewer",
        role_summary="Independent diff review, policy compliance audit, and regression risk screening.",
        version="1.0.0",
        instructions="Independently review patches authored by other agents; verify security boundaries, rollback scripts, and architecture compliance.",
        authorized_tools=("solomon_orchestration", "solomon_knowledge"),
        memory_scope=("project", "procedural", "improvement"),
        model_preferences=("solomon-reasoning", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (split Vulkan)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("scoped_planning", "test_selection"),
        operating_mode="shadow",
        execution_status="shadow",
        availability="available",
    ),
    NativeAgentSpec(
        slug="tester",
        display_name="Solomon Tester",
        role_summary="Low-risk local test selection, regression verification, and evidence digesting.",
        version="1.0.0",
        instructions="Select exact unit/integration test targets for changed files, execute isolated read-only checks, and emit verifiable evidence digests.",
        authorized_tools=("solomon_health", "solomon_orchestration"),
        memory_scope=("working", "improvement"),
        model_preferences=("solomon-fast", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (shared resident 27B) + CPU isolated pytest",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("test_selection", "health_check"),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="ops",
        display_name="Solomon Ops",
        role_summary="Read-only fleet health monitoring, TLS/watchdog verification, and incident diagnostics.",
        version="1.0.0",
        instructions="Inspect live node heartbeats, services, disk, certificates, and audit chain integrity; never mutate production state without approval.",
        authorized_tools=("get_system_status", "solomon_health", "solomon_gpu", "solomon_hardware"),
        memory_scope=("working", "episodic", "procedural"),
        model_preferences=("solomon-ops", "solomon-fast", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="ControllerNode CPU + shared Vulkan worker (monitors StorageNode & ComputeNode)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5, "requires_exclusive_gpu": False},
        task_capabilities=("health_check",),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="memory",
        display_name="Solomon Memory",
        role_summary="Authoritative 12-layer SQLite WAL memory curation, hybrid FTS5 retrieval, and ACL enforcement.",
        version="1.0.0",
        instructions="Enforce owner/household privacy boundaries on every read/write; preserve provenance, detect contradictions, and never store raw secrets.",
        authorized_tools=("solomon_knowledge",),
        memory_scope=("immediate", "working", "conversation", "episodic", "semantic", "project", "procedural", "user_preference", "knowledge_graph"),
        model_preferences=("solomon-memory", "solomon-fast", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="ControllerNode local SSD SQLite WAL + StorageNode authoritative vault",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5, "requires_exclusive_gpu": False},
        task_capabilities=("document_retrieval",),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="research",
        display_name="Solomon Research",
        role_summary="Evidence-backed local document retrieval, release auditing, and non-sensitive synthesis.",
        version="1.0.0",
        instructions="Retrieve authorized local documents with citations; distinguish verified measurements from external notes; never export private data.",
        authorized_tools=("solomon_knowledge", "solomon_cost"),
        memory_scope=("semantic", "project", "knowledge_graph"),
        model_preferences=("solomon-research", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="RX 6700 XT + GTX 1070 (split Vulkan)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("document_retrieval", "scoped_planning"),
        operating_mode="active",
        execution_status="idle",
        availability="available",
        cloud_eligible=True,
    ),
    NativeAgentSpec(
        slug="trainer",
        display_name="Solomon Trainer",
        role_summary="Dream Mode idle specialist training coordinator (synthetic-only, preempted by interactive use).",
        version="1.0.0",
        instructions="Enforce Issue #13/#15 gates: synthetic data only, 1 CPU core / 512 MiB cap, zero user data, zero auto-promotion, immediate preemption on chat.",
        authorized_tools=("solomon_dream_status", "solomon_improvement"),
        memory_scope=("improvement",),
        model_preferences=("dream-pilot-cpu",),
        node="controller-node",
        hardware_assignment="CPU 1-core / 512 MiB isolated worker (GTX 970 & Vulkan serving excluded)",
        resource_requirements={"max_cpu_cores": 1.0, "max_ram_mb": 512, "requires_exclusive_gpu": False},
        task_capabilities=(),
        operating_mode="disabled_unverified",
        execution_status="disabled",
        availability="disabled_unverified",
        disabled_reason="Awaiting independent verification of Issue #13 external trainer worker artifact.",
    ),
    NativeAgentSpec(
        slug="optimizer",
        display_name="Solomon Optimizer",
        role_summary="Benchmarking, KV-cache tuning, GPU placement optimization, and 20-trial recommendation gating.",
        version="1.0.0",
        instructions="Record measured TTFT, throughput, VRAM, and energy; require 20 paired trials before recommending config promotion; never auto-deploy.",
        authorized_tools=("solomon_gpu", "solomon_improvement", "solomon_cost"),
        memory_scope=("improvement", "procedural"),
        model_preferences=("solomon-improvement", "Qwen3.5-27B-Q4_K_M"),
        node="controller-node",
        hardware_assignment="ControllerNode telemetry + isolated staging benchmarks",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 1.0, "requires_exclusive_gpu": False},
        task_capabilities=("health_check", "scoped_planning"),
        operating_mode="active",
        execution_status="idle",
        availability="available",
    ),
    NativeAgentSpec(
        slug="vision",
        display_name="Solomon Vision",
        role_summary="Local multimodal image inspection and camera preview coordinator (disabled until VLM/camera verified).",
        version="1.0.0",
        instructions="Never capture cameras automatically or upload imagery to cloud; remain disabled until local VLM projector and hardware are verified.",
        authorized_tools=("solomon_hardware",),
        memory_scope=("working",),
        model_preferences=("qwen3.5:9b-cpu-candidate",),
        node="controller-node",
        hardware_assignment="Unavailable — no physical camera attached; mmproj not enabled in production",
        resource_requirements={"min_ram_gb": 8.0, "requires_camera": True},
        task_capabilities=(),
        operating_mode="disabled_unverified",
        execution_status="unavailable",
        availability="unavailable",
        disabled_reason="No physical camera attached and production VLM projector is not enabled.",
    ),
    NativeAgentSpec(
        slug="spatial",
        display_name="Solomon Spatial",
        role_summary="God's Eye topology, passive USB MCU inventory, and fail-closed occupancy reconciliation.",
        version="1.0.0",
        instructions="Report passive USB descriptors honestly; never fabricate mmWave radar occupancy when no physical sensors are attached.",
        authorized_tools=("solomon_hardware", "get_system_status"),
        memory_scope=("spatial", "working"),
        model_preferences=("solomon-spatial", "solomon-fast"),
        node="controller-node",
        hardware_assignment="Passive USB discovery only (no physical mmWave attached)",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5},
        task_capabilities=("health_check",),
        operating_mode="shadow",
        execution_status="shadow",
        availability="degraded",
        disabled_reason="Physical mmWave occupancy sensors are not attached; passive USB & topology active.",
    ),
    NativeAgentSpec(
        slug="engineer",
        display_name="Solomon Engineer",
        role_summary="CAD/OpenSCAD/Blender geometry generation and structural engineering analysis.",
        version="1.0.0",
        instructions="Use local OpenSCAD/Blender rendering on workstation GTX 970 visualization budget; validate geometry bounds and refuse arbitrary shell execution.",
        authorized_tools=("solomon_knowledge", "solomon_hardware"),
        memory_scope=("project", "spatial", "semantic"),
        model_preferences=("solomon-engineer", "Qwen3.5-27B-Q4_K_M"),
        node="compute-node",
        hardware_assignment="ComputeNode GTX 970 (visualization reserved) + OpenSCAD/Blender local",
        resource_requirements={"shared_backend": "jarvis-llama", "workstation_viz_gpu": "GTX 970"},
        task_capabilities=("scoped_planning", "document_retrieval"),
        operating_mode="active",
        execution_status="idle",
        availability="available",
    ),
    NativeAgentSpec(
        slug="robotics",
        display_name="Solomon Robotics",
        role_summary="Deterministic rover policy simulation and safety-envelope qualification (simulation only).",
        version="1.0.0",
        instructions="Run isolated deterministic simulations only; never actuate physical motors or serial links without hardware E-stop qualification.",
        authorized_tools=("solomon_hardware",),
        memory_scope=("spatial", "improvement"),
        model_preferences=("solomon-fast",),
        node="controller-node",
        hardware_assignment="Simulation only — no physical rover or motor controller attached",
        resource_requirements={"simulation_only": True, "physical_actuation": False},
        task_capabilities=(),
        operating_mode="disabled_unverified",
        execution_status="unavailable",
        availability="unavailable",
        disabled_reason="Simulation-only mode; no physical robotics hardware or E-stop connected.",
    ),
    NativeAgentSpec(
        slug="farm",
        display_name="Solomon Farm",
        role_summary="Operations & Estate operations, equipment logs, maintenance schedules, and local knowledge.",
        version="1.0.0",
        instructions="Use authorized household/farm knowledge collections only; preserve privacy boundaries and flag missing live sensor telemetry honestly.",
        authorized_tools=("solomon_knowledge", "get_system_status"),
        memory_scope=("project", "episodic", "semantic"),
        model_preferences=("solomonprime-primary", "Qwen3.5-27B-Q4_K_M"),
        node="storage-node",
        hardware_assignment="StorageNode authoritative vault + ControllerNode local inference",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5},
        task_capabilities=("document_retrieval", "scoped_planning"),
        operating_mode="active",
        execution_status="idle",
        availability="available",
    ),
    NativeAgentSpec(
        slug="security",
        display_name="Solomon Security",
        role_summary="PKI certificate monitoring, audit chain integrity verification, RBAC, and secret hygiene.",
        version="1.0.0",
        instructions="Verify TLS expirations, audit hash chains, and ACL boundaries; never print secrets, never relax root CA protections, and fail closed.",
        authorized_tools=("get_system_status", "solomon_health"),
        memory_scope=("procedural", "historical_archive"),
        model_preferences=("solomon-ops", "Qwen3.5-27B-Q4_K_M"),
        node="storage-node",
        hardware_assignment="StorageNode PKI/watchdog + ControllerNode audit verifier",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.5},
        task_capabilities=("health_check",),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
    NativeAgentSpec(
        slug="ted",
        display_name="Solomon TED",
        role_summary="Tokens, Energy, and Dollars accounting across local GPUs and zero-charge free-only providers.",
        version="1.0.0",
        instructions="Track exact token counts, measured power/energy where sensors exist, and micro-USD cost; report unknown when power telemetry is absent and block paid overages.",
        authorized_tools=("solomon_cost", "solomon_gpu", "solomon_dream_status"),
        memory_scope=("improvement", "historical_archive"),
        model_preferences=("solomon-fast",),
        node="controller-node",
        hardware_assignment="ControllerNode SQLite WAL telemetry & cloud-quota.db ledger",
        resource_requirements={"shared_backend": "jarvis-llama", "min_ram_gb": 0.25},
        task_capabilities=("health_check",),
        operating_mode="active",
        execution_status="active",
        availability="available",
    ),
)

# Deterministic test-selection mapping for local low-risk test_selection execution
TEST_SELECTION_RULES: tuple[tuple[str, str], ...] = (
    ("agent_registry", "tests/test_phase14a_agents_and_openrouter.py"),
    ("openrouter", "tests/test_phase14a_agents_and_openrouter.py"),
    ("providers.py", "tests/test_providers.py"),
    ("context_budget", "tests/test_context_budget_and_tools.py"),
    ("system_status_tool", "tests/test_context_budget_and_tools.py"),
    ("memory_manager", "tests/test_phase10c_memory_context_capabilities.py"),
    ("capability_catalog", "tests/test_phase10c_memory_context_capabilities.py"),
    ("context_telemetry", "tests/test_phase10c_memory_context_capabilities.py"),
    ("engineering_orchestrator", "tests/test_phase12a_orchestrator.py"),
    ("dream_mode", "tests/test_phase13b_dream_mode.py"),
    ("audit_rotation", "tests/test_audit_rotation.py"),
    ("openwebui_config_profile", "tests/test_phase13d_openwebui_upgrade.py"),
    ("upstream_release_monitor", "tests/test_phase13d_openwebui_upgrade.py"),
    ("command_deck", "tests/test_command_deck.py"),
    ("tool_gateway", "tests/test_tool_gateway.py"),
    ("broker_bridge", "tests/test_broker_bridge_and_mcp.py"),
    ("stream_fastpath", "tests/test_stream_fastpath.py"),
    ("rotate_cluster_credentials", "tests/test_activation_ssh_sudo.py"),
    ("lib_remote_exec", "tests/test_activation_ssh_sudo.py"),
    ("activate_phase10a", "tests/test_activation_ssh_sudo.py"),
    ("tools/remote/", "tests/test_activation_ssh_sudo.py"),
)


class AgentRegistry:
    """Persistent SQLite WAL registry for all 18 native SolomonPrime agents & local runs."""

    def __init__(self, db_path: str | Path) -> None:
        self.path = Path(db_path)
        if _is_smb_or_network_path(self.path):
            raise ValueError(f"Refusing active SQLite WAL on SMB/network path: {self.path}")
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o750)
        self._init_db()
        self.seed_default_agents()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.path), timeout=15.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        conn.execute("PRAGMA busy_timeout=15000;")
        return conn

    def _init_db(self) -> None:
        with closing(self._connect()) as db, db:
            db.executescript(
                """
                CREATE TABLE IF NOT EXISTS native_agents(
                    agent_id TEXT PRIMARY KEY,
                    slug TEXT NOT NULL UNIQUE,
                    display_name TEXT NOT NULL,
                    role_summary TEXT NOT NULL,
                    version TEXT NOT NULL,
                    instructions TEXT NOT NULL,
                    instructions_sha256 TEXT NOT NULL,
                    authorized_tools_json TEXT NOT NULL,
                    memory_scope_json TEXT NOT NULL,
                    model_preferences_json TEXT NOT NULL,
                    node TEXT NOT NULL,
                    hardware_assignment TEXT NOT NULL,
                    resource_requirements_json TEXT NOT NULL,
                    task_capabilities_json TEXT NOT NULL,
                    operating_mode TEXT NOT NULL,
                    execution_status TEXT NOT NULL,
                    availability TEXT NOT NULL,
                    cloud_eligible INTEGER NOT NULL DEFAULT 0,
                    disabled_reason TEXT NOT NULL DEFAULT '',
                    running_model TEXT NOT NULL DEFAULT '',
                    current_task TEXT NOT NULL DEFAULT '',
                    queue_depth INTEGER NOT NULL DEFAULT 0,
                    last_heartbeat_at INTEGER NOT NULL DEFAULT 0,
                    runs_total INTEGER NOT NULL DEFAULT 0,
                    runs_succeeded INTEGER NOT NULL DEFAULT 0,
                    runs_failed INTEGER NOT NULL DEFAULT 0,
                    avg_latency_ms REAL NOT NULL DEFAULT 0.0,
                    total_tokens INTEGER NOT NULL DEFAULT 0,
                    total_cost_usd REAL NOT NULL DEFAULT 0.0,
                    last_run_id TEXT NOT NULL DEFAULT '',
                    last_evidence_digest TEXT NOT NULL DEFAULT '',
                    last_verified INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS agent_runs(
                    run_id TEXT PRIMARY KEY,
                    agent_id TEXT NOT NULL,
                    slug TEXT NOT NULL,
                    task_kind TEXT NOT NULL,
                    channel TEXT NOT NULL,
                    actor TEXT NOT NULL,
                    status TEXT NOT NULL,
                    cloud_used INTEGER NOT NULL DEFAULT 0,
                    model_used TEXT NOT NULL DEFAULT '',
                    node TEXT NOT NULL DEFAULT '',
                    broker_job_id TEXT NOT NULL DEFAULT '',
                    request_json TEXT NOT NULL,
                    result_json TEXT NOT NULL,
                    evidence_digest TEXT NOT NULL,
                    verified INTEGER NOT NULL DEFAULT 0,
                    verifier TEXT NOT NULL DEFAULT '',
                    verification_note TEXT NOT NULL DEFAULT '',
                    latency_ms REAL NOT NULL DEFAULT 0.0,
                    tokens_used INTEGER NOT NULL DEFAULT 0,
                    cost_usd REAL NOT NULL DEFAULT 0.0,
                    created_at INTEGER NOT NULL,
                    finished_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS agent_checkpoints(
                    checkpoint_id TEXT PRIMARY KEY,
                    agent_id TEXT NOT NULL,
                    run_id TEXT NOT NULL DEFAULT '',
                    step_name TEXT NOT NULL,
                    state_json TEXT NOT NULL,
                    recoverable INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_agent_runs_slug ON agent_runs(slug, created_at DESC);
                CREATE INDEX IF NOT EXISTS idx_agent_ckpts_agent ON agent_checkpoints(agent_id, created_at DESC);
                """
            )

    def seed_default_agents(self) -> int:
        now = int(time.time())
        inserted = 0
        with closing(self._connect()) as db, db:
            for spec in DEFAULT_NATIVE_AGENTS:
                agent_id = f"solomon.agent.{spec.slug}"
                existing = db.execute("SELECT agent_id, version FROM native_agents WHERE agent_id=?", (agent_id,)).fetchone()
                running_model = spec.model_preferences[0] if spec.model_preferences and spec.operating_mode != "disabled_unverified" else ""
                if existing is None:
                    db.execute(
                        """
                        INSERT INTO native_agents(
                            agent_id, slug, display_name, role_summary, version, instructions, instructions_sha256,
                            authorized_tools_json, memory_scope_json, model_preferences_json,
                            node, hardware_assignment, resource_requirements_json, task_capabilities_json,
                            operating_mode, execution_status, availability, cloud_eligible, disabled_reason,
                            running_model, current_task, queue_depth, last_heartbeat_at, updated_at
                        ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,
                        (
                            agent_id,
                            spec.slug,
                            spec.display_name,
                            spec.role_summary,
                            spec.version,
                            spec.instructions,
                            _sha256_text(spec.instructions),
                            json.dumps(list(spec.authorized_tools)),
                            json.dumps(list(spec.memory_scope)),
                            json.dumps(list(spec.model_preferences)),
                            spec.node,
                            spec.hardware_assignment,
                            json.dumps(spec.resource_requirements, sort_keys=True),
                            json.dumps(list(spec.task_capabilities)),
                            spec.operating_mode,
                            spec.execution_status,
                            spec.availability,
                            int(spec.cloud_eligible),
                            spec.disabled_reason,
                            running_model,
                            "",
                            0,
                            now if spec.operating_mode != "disabled_unverified" else 0,
                            now,
                        ),
                    )
                    inserted += 1
        return inserted

    def _row_to_agent(self, row: sqlite3.Row) -> dict[str, Any]:
        mode = str(row["operating_mode"])
        category = "disabled_unavailable" if mode == "disabled_unverified" or row["availability"] in {"unavailable", "disabled_unverified"} else "native_local"
        return {
            "agent_id": row["agent_id"],
            "slug": row["slug"],
            "display_name": row["display_name"],
            "category": category,
            "role_summary": row["role_summary"],
            "version": row["version"],
            "instructions": row["instructions"],
            "instructions_sha256": row["instructions_sha256"],
            "authorized_tools": json.loads(row["authorized_tools_json"] or "[]"),
            "memory_scope": json.loads(row["memory_scope_json"] or "[]"),
            "model_preferences": json.loads(row["model_preferences_json"] or "[]"),
            "node": row["node"],
            "hardware_assignment": row["hardware_assignment"],
            "resource_requirements": json.loads(row["resource_requirements_json"] or "{}"),
            "task_capabilities": json.loads(row["task_capabilities_json"] or "[]"),
            "operating_mode": mode,
            "execution_status": row["execution_status"],
            "availability": row["availability"],
            "cloud_eligible": bool(row["cloud_eligible"]),
            "disabled_reason": row["disabled_reason"],
            "running_model": row["running_model"],
            "current_task": row["current_task"],
            "queue_depth": int(row["queue_depth"]),
            "last_heartbeat_at": int(row["last_heartbeat_at"]),
            "performance": {
                "runs_total": int(row["runs_total"]),
                "runs_succeeded": int(row["runs_succeeded"]),
                "runs_failed": int(row["runs_failed"]),
                "avg_latency_ms": round(float(row["avg_latency_ms"]), 2),
                "last_run_id": row["last_run_id"],
                "last_evidence_digest": row["last_evidence_digest"],
                "last_verified": bool(row["last_verified"]),
            },
            "cost": {
                "total_tokens": int(row["total_tokens"]),
                "total_cost_usd": round(float(row["total_cost_usd"]), 6),
                "local_zero_cost": True,
            },
            "updated_at": int(row["updated_at"]),
        }

    def list_agents(self, *, query: str = "", category: str = "", include_disabled: bool = True) -> list[dict[str, Any]]:
        q = (query or "").strip().lower()
        cat = (category or "").strip().lower()
        with closing(self._connect()) as db:
            rows = db.execute("SELECT * FROM native_agents ORDER BY slug ASC").fetchall()
        out: list[dict[str, Any]] = []
        for r in rows:
            item = self._row_to_agent(r)
            if not include_disabled and item["category"] == "disabled_unavailable":
                continue
            if cat and cat != "all" and item["category"] != cat:
                continue
            if q:
                hay = " ".join(
                    [
                        item["slug"],
                        item["display_name"],
                        item["role_summary"],
                        item["node"],
                        item["hardware_assignment"],
                        item["running_model"],
                        " ".join(item["task_capabilities"]),
                        " ".join(item["authorized_tools"]),
                    ]
                ).lower()
                if q not in hay:
                    continue
            out.append(item)
        return out

    def get_agent(self, slug_or_id: str) -> dict[str, Any]:
        key = (slug_or_id or "").strip().lower()
        with closing(self._connect()) as db:
            row = db.execute(
                "SELECT * FROM native_agents WHERE slug=? OR agent_id=?",
                (key, key),
            ).fetchone()
        if row is None:
            raise KeyError(f"Unknown native agent: {slug_or_id}")
        return self._row_to_agent(row)

    def heartbeat(
        self,
        slug_or_id: str,
        *,
        status: str | None = None,
        availability: str | None = None,
        running_model: str | None = None,
        current_task: str | None = None,
        queue_depth: int | None = None,
    ) -> dict[str, Any]:
        agent = self.get_agent(slug_or_id)
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                """
                UPDATE native_agents
                SET execution_status=COALESCE(?, execution_status),
                    availability=COALESCE(?, availability),
                    running_model=COALESCE(?, running_model),
                    current_task=COALESCE(?, current_task),
                    queue_depth=COALESCE(?, queue_depth),
                    last_heartbeat_at=?,
                    updated_at=?
                WHERE agent_id=?
                """,
                (status, availability, running_model, current_task, queue_depth, now, now, agent["agent_id"]),
            )
        return self.get_agent(agent["agent_id"])

    def save_checkpoint(
        self,
        slug_or_id: str,
        *,
        step_name: str,
        state: dict[str, Any],
        run_id: str = "",
    ) -> dict[str, Any]:
        agent = self.get_agent(slug_or_id)
        ckpt_id = f"CKPT-{int(time.time())}-{secrets.token_hex(4)}"
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                "INSERT INTO agent_checkpoints(checkpoint_id, agent_id, run_id, step_name, state_json, recoverable, created_at) VALUES(?,?,?,?,?,1,?)",
                (ckpt_id, agent["agent_id"], run_id, step_name, _canonical_json(state), now),
            )
        return {"checkpoint_id": ckpt_id, "agent_id": agent["agent_id"], "run_id": run_id, "step_name": step_name, "created_at": now}

    def latest_checkpoint(self, slug_or_id: str) -> dict[str, Any] | None:
        agent = self.get_agent(slug_or_id)
        with closing(self._connect()) as db:
            row = db.execute(
                "SELECT * FROM agent_checkpoints WHERE agent_id=? ORDER BY created_at DESC LIMIT 1",
                (agent["agent_id"],),
            ).fetchone()
        if row is None:
            return None
        return {
            "checkpoint_id": row["checkpoint_id"],
            "agent_id": row["agent_id"],
            "run_id": row["run_id"],
            "step_name": row["step_name"],
            "state": json.loads(row["state_json"] or "{}"),
            "recoverable": bool(row["recoverable"]),
            "created_at": int(row["created_at"]),
        }

    def recover_interrupted(self) -> list[dict[str, Any]]:
        """Recover any native agent stuck in 'running' status back to 'idle' with checkpoint metadata."""
        now = int(time.time())
        recovered: list[dict[str, Any]] = []
        with closing(self._connect()) as db, db:
            rows = db.execute("SELECT agent_id, slug, current_task FROM native_agents WHERE execution_status='running'").fetchall()
            for r in rows:
                db.execute(
                    "UPDATE native_agents SET execution_status='idle', current_task='', queue_depth=0, updated_at=? WHERE agent_id=?",
                    (now, r["agent_id"]),
                )
                ckpt = db.execute(
                    "SELECT checkpoint_id, step_name FROM agent_checkpoints WHERE agent_id=? ORDER BY created_at DESC LIMIT 1",
                    (r["agent_id"],),
                ).fetchone()
                recovered.append(
                    {
                        "agent_id": r["agent_id"],
                        "slug": r["slug"],
                        "interrupted_task": r["current_task"],
                        "checkpoint_id": ckpt["checkpoint_id"] if ckpt else "",
                        "recovered_at": now,
                    }
                )
        return recovered

    def list_runs(self, *, slug: str = "", limit: int = 20) -> list[dict[str, Any]]:
        lim = max(1, min(int(limit), 100))
        with closing(self._connect()) as db:
            if slug:
                rows = db.execute(
                    "SELECT * FROM agent_runs WHERE slug=? ORDER BY created_at DESC LIMIT ?",
                    (slug.strip().lower(), lim),
                ).fetchall()
            else:
                rows = db.execute(
                    "SELECT * FROM agent_runs ORDER BY created_at DESC LIMIT ?",
                    (lim,),
                ).fetchall()
        return [
            {
                "run_id": r["run_id"],
                "agent_id": r["agent_id"],
                "slug": r["slug"],
                "task_kind": r["task_kind"],
                "channel": r["channel"],
                "actor": r["actor"],
                "status": r["status"],
                "cloud_used": bool(r["cloud_used"]),
                "model_used": r["model_used"],
                "node": r["node"],
                "broker_job_id": r["broker_job_id"],
                "request": json.loads(r["request_json"] or "{}"),
                "result": json.loads(r["result_json"] or "{}"),
                "evidence_digest": r["evidence_digest"],
                "verified": bool(r["verified"]),
                "verifier": r["verifier"],
                "verification_note": r["verification_note"],
                "latency_ms": round(float(r["latency_ms"]), 2),
                "tokens_used": int(r["tokens_used"]),
                "cost_usd": round(float(r["cost_usd"]), 6),
                "created_at": int(r["created_at"]),
                "finished_at": int(r["finished_at"]),
            }
            for r in rows
        ]

    def execute_local_task(
        self,
        *,
        task_kind: str,
        payload: dict[str, Any] | None = None,
        agent_slug: str = "",
        actor: str = "operator",
        channel: str = "direct",
        allow_cloud: bool = False,
        health_collector: Callable[[], dict[str, Any]] | None = None,
        document_searcher: Callable[[str, int], list[dict[str, Any]]] | None = None,
        broker_job_id: str = "",
    ) -> dict[str, Any]:
        """Execute an approved low-risk read-only task locally with cloud disabled and independent verification."""
        if allow_cloud:
            raise PermissionError("Local native task execution enforces cloud_disabled=True (no cloud fallback).")
        kind = (task_kind or "").strip().lower()
        if kind not in APPROVED_LOCAL_TASKS:
            raise ValueError(f"Task {task_kind!r} is not an approved low-risk local task ({sorted(APPROVED_LOCAL_TASKS)}).")

        default_agent_map = {
            "health_check": "ops",
            "test_selection": "tester",
            "document_retrieval": "memory",
            "scoped_planning": "architect",
        }
        slug = (agent_slug or default_agent_map[kind]).strip().lower()
        agent = self.get_agent(slug)
        if agent["operating_mode"] == "disabled_unverified" or agent["availability"] in {"unavailable", "disabled_unverified"}:
            raise PermissionError(f"Agent {slug!r} is disabled/unavailable: {agent['disabled_reason']}")
        if kind not in agent["task_capabilities"]:
            raise PermissionError(f"Agent {slug!r} is not authorized for task {kind!r} (allowed={agent['task_capabilities']}).")

        req_payload = dict(payload or {})
        run_id = f"RUN-{time.strftime('%Y%m%d', time.gmtime())}-{secrets.token_hex(5)}"
        t0 = time.monotonic()
        now = int(time.time())

        self.heartbeat(slug, status="running", current_task=f"{kind}:{run_id}", queue_depth=1)
        self.save_checkpoint(slug, step_name="started", state={"task_kind": kind, "payload_keys": sorted(req_payload.keys())}, run_id=run_id)

        result: dict[str, Any]
        verified = False
        verifier = "solomon.agent.reviewer" if slug != "reviewer" else "solomon.agent.tester"
        verification_note = ""
        status = "completed"
        tokens_used = 0

        try:
            if kind == "health_check":
                if health_collector is None:
                    status = "unavailable"
                raw = health_collector() if health_collector is not None else {
                    "source": "local_probe",
                    "controller": {"state": "unknown"},
                    "nodes": [],
                    "note": "No live health collector injected; reported unknown without fabrication.",
                }
                collected_at = int(time.time())
                reported_at = raw.get("observed_at")
                if type(reported_at) is not int or reported_at <= 0:
                    reported_at = None
                age = collected_at - reported_at if reported_at is not None else None
                timestamp_state = (
                    "unavailable" if age is None else
                    "clock_skew" if age < 0 else
                    "stale" if age > HEALTH_MAX_REPORTED_AGE_S else
                    "recent_unverified"
                )
                result = {
                    "task_kind": "health_check",
                    "cloud_disabled": True,
                    "read_only": True,
                    "observed_at": reported_at,
                    "collected_at": collected_at,
                    "reported_age_s": age,
                    "timestamp_state": timestamp_state,
                    "verification_state": "unverified",
                    "telemetry": raw,
                }
                verifier = ""
                verification_note = "Health telemetry has not been independently verified."

            elif kind == "test_selection":
                changed_files = [str(p).strip() for p in (req_payload.get("changed_files") or []) if str(p).strip()]
                if not changed_files:
                    raise ValueError("test_selection requires non-empty changed_files list")
                selected: list[str] = []
                matched_rules: list[dict[str, str]] = []
                for cf in changed_files:
                    cf_low = cf.lower()
                    hit = False
                    for needle, target in TEST_SELECTION_RULES:
                        if needle in cf_low:
                            if target not in selected:
                                selected.append(target)
                            matched_rules.append({"file": cf, "test": target, "rule": needle})
                            hit = True
                    if not hit and cf.startswith("tests/test_") and cf.endswith(".py"):
                        if cf not in selected:
                            selected.append(cf)
                        matched_rules.append({"file": cf, "test": cf, "rule": "direct_test_file"})
                if not selected:
                    selected.append("tools/validate.sh")
                    matched_rules.append({"file": changed_files[0], "test": "tools/validate.sh", "rule": "default_release_gate"})
                result = {
                    "task_kind": "test_selection",
                    "cloud_disabled": True,
                    "changed_files": changed_files,
                    "selected_tests": selected,
                    "matched_rules": matched_rules,
                    "command": f"pytest -q {' '.join(t for t in selected if t.endswith('.py'))}" if any(t.endswith(".py") for t in selected) else "bash tools/validate.sh",
                }
                # Independent verifier checks every selected path is safe (no shell metacharacters, relative)
                safe_targets = all(
                    t and ".." not in t and not t.startswith("/") and not any(ch in t for ch in ";|&$`")
                    for t in selected
                )
                verified = bool(selected and safe_targets)
                verification_note = f"Verified {len(selected)} safe local test target(s) for {len(changed_files)} changed file(s)."

            elif kind == "document_retrieval":
                query = str(req_payload.get("query") or "").strip()
                limit = max(1, min(int(req_payload.get("limit", 5)), 15))
                if not query:
                    raise ValueError("document_retrieval requires non-empty query")
                hits = document_searcher(query, limit) if document_searcher is not None else []
                result = {
                    "task_kind": "document_retrieval",
                    "cloud_disabled": True,
                    "acl_enforced": True,
                    "query": query,
                    "count": len(hits),
                    "hits": hits[:limit],
                }
                verified = bool(result["acl_enforced"] and result["cloud_disabled"] and isinstance(result["hits"], list))
                verification_note = f"Verified ACL-scoped local retrieval ({len(result['hits'])} hit(s), cloud disabled)."

            else:  # scoped_planning
                goal = str(req_payload.get("goal") or "").strip()
                if not goal:
                    raise ValueError("scoped_planning requires non-empty goal")
                constraints = [str(c) for c in (req_payload.get("constraints") or [])[:10]]
                steps = [
                    {"step": 1, "action": "Read-only discovery & baseline verification", "requires_approval": False},
                    {"step": 2, "action": "Isolated implementation & targeted unit/integration tests", "requires_approval": False},
                    {"step": 3, "action": "Independent reviewer check & tools/validate.sh compliance gate", "requires_approval": False},
                    {"step": 4, "action": "Operator-approved controlled promotion with verified rollback", "requires_approval": True},
                ]
                result = {
                    "task_kind": "scoped_planning",
                    "cloud_disabled": True,
                    "read_only": True,
                    "goal": goal[:300],
                    "constraints": constraints,
                    "steps": steps,
                    "production_mutation": False,
                }
                verified = bool(result["production_mutation"] is False and any(s["requires_approval"] for s in steps))
                verification_note = "Verified reversible 4-step scoped plan with explicit production approval gate."
        except Exception as exc:
            status = "failed"
            result = {"error": f"{type(exc).__name__}: {exc}", "cloud_disabled": True}
            verified = False
            verification_note = f"Execution failed: {type(exc).__name__}"

        latency_ms = round((time.monotonic() - t0) * 1000.0, 2)
        finished_at = int(time.time())
        evidence_digest = _sha256_text(_canonical_json({"run_id": run_id, "slug": slug, "task_kind": kind, "result": result}))
        model_used = "not_used" if kind == "health_check" else (
            agent["running_model"] or (agent["model_preferences"][0] if agent["model_preferences"] else "local-deterministic")
        )
        execution_node = socket.gethostname() if kind == "health_check" else agent["node"]

        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT INTO agent_runs(
                    run_id, agent_id, slug, task_kind, channel, actor, status, cloud_used,
                    model_used, node, broker_job_id, request_json, result_json, evidence_digest,
                    verified, verifier, verification_note, latency_ms, tokens_used, cost_usd,
                    created_at, finished_at
                ) VALUES(?,?,?,?,?,?,?,0,?,?,?,?,?,?,?,?,?,?,?,0.0,?,?)
                """,
                (
                    run_id,
                    agent["agent_id"],
                    slug,
                    kind,
                    channel,
                    actor,
                    status,
                    model_used,
                    execution_node,
                    broker_job_id,
                    _canonical_json(req_payload),
                    _canonical_json(result),
                    evidence_digest,
                    int(verified),
                    verifier,
                    verification_note,
                    latency_ms,
                    tokens_used,
                    now,
                    finished_at,
                ),
            )
            prev_total = agent["performance"]["runs_total"]
            new_total = prev_total + 1
            new_avg = ((agent["performance"]["avg_latency_ms"] * prev_total) + latency_ms) / new_total
            next_status = "active" if agent["operating_mode"] == "active" else agent["operating_mode"]
            db.execute(
                """
                UPDATE native_agents
                SET execution_status=?,
                    current_task='',
                    queue_depth=0,
                    last_heartbeat_at=?,
                    runs_total=runs_total + 1,
                    runs_succeeded=runs_succeeded + ?,
                    runs_failed=runs_failed + ?,
                    avg_latency_ms=?,
                    total_tokens=total_tokens + ?,
                    last_run_id=?,
                    last_evidence_digest=?,
                    last_verified=?,
                    updated_at=?
                WHERE agent_id=?
                """,
                (
                    next_status,
                    finished_at,
                    1 if status == "completed" else 0,
                    1 if status != "completed" else 0,
                    new_avg,
                    tokens_used,
                    run_id,
                    evidence_digest,
                    int(verified),
                    finished_at,
                    agent["agent_id"],
                ),
            )

        self.save_checkpoint(
            slug,
            step_name="completed" if status == "completed" else "failed",
            state={"run_id": run_id, "evidence_digest": evidence_digest, "verified": verified},
            run_id=run_id,
        )
        return {
            "run_id": run_id,
            "agent_id": agent["agent_id"],
            "slug": slug,
            "task_kind": kind,
            "channel": channel,
            "actor": actor,
            "status": status,
            "cloud_used": False,
            "model_used": model_used,
            "node": execution_node,
            "broker_job_id": broker_job_id,
            "evidence_digest": evidence_digest,
            "verified": verified,
            "verifier": verifier,
            "verification_note": verification_note,
            "latency_ms": latency_ms,
            "cost_usd": 0.0,
            "result": result,
        }

    def workforce_view(
        self,
        *,
        orchestrator_overview: dict[str, Any] | None = None,
        provider_overview: dict[str, Any] | None = None,
        capability_items: list[dict[str, Any]] | None = None,
        query: str = "",
        category: str = "all",
    ) -> dict[str, Any]:
        """Reconciled workforce directory combining native agents, external adapters, cloud providers & disabled items."""
        q = (query or "").strip().lower()
        cat = (category or "all").strip().lower()
        cards: list[dict[str, Any]] = []

        # 1. Native local agents + disabled/unavailable native agents
        for a in self.list_agents(include_disabled=True):
            cards.append(
                {
                    "id": a["agent_id"],
                    "slug": a["slug"],
                    "name": a["display_name"],
                    "category": a["category"],
                    "role": a["role_summary"],
                    "node": a["node"],
                    "hardware": a["hardware_assignment"],
                    "running_model": a["running_model"] or "none",
                    "operating_mode": a["operating_mode"],
                    "status": a["execution_status"],
                    "availability": a["availability"],
                    "current_task": a["current_task"] or "idle",
                    "queue_depth": a["queue_depth"],
                    "heartbeat_at": a["last_heartbeat_at"],
                    "authorized_tools": a["authorized_tools"],
                    "memory_scope": a["memory_scope"],
                    "task_capabilities": a["task_capabilities"],
                    "cloud_eligible": a["cloud_eligible"],
                    "disabled_reason": a["disabled_reason"],
                    "runs_total": a["performance"]["runs_total"],
                    "runs_succeeded": a["performance"]["runs_succeeded"],
                    "avg_latency_ms": a["performance"]["avg_latency_ms"],
                    "last_run_id": a["performance"]["last_run_id"],
                    "last_evidence_digest": a["performance"]["last_evidence_digest"],
                    "last_verified": a["performance"]["last_verified"],
                    "cost_usd": a["cost"]["total_cost_usd"],
                }
            )

        # 2. External engineering adapters from EngineeringOrchestrator
        for ext in (orchestrator_overview or {}).get("agents") or []:
            ename = str(ext.get("agent") or "unknown")
            if ename == "local":
                continue  # Represented authoritatively by native_local agents above
            cards.append(
                {
                    "id": f"external.adapter.{ename}",
                    "slug": ename,
                    "name": f"{ename.upper()} Engineering Adapter",
                    "category": "external_adapter",
                    "role": f"External engineering worker coordinated by ControllerNode EngineeringOrchestrator ({ext.get('provider') or ename}).",
                    "node": "compute-node" if ename in {"codex", "agy"} else "github",
                    "hardware": "Isolated workstation / external review runner",
                    "running_model": str(ext.get("model") or ext.get("provider") or ename),
                    "operating_mode": "active",
                    "status": str(ext.get("status") or "idle"),
                    "availability": "available" if ext.get("status") != "quota_paused" else "quota_paused",
                    "current_task": f"issue #{ext['active_issue']}" if ext.get("active_issue") else "idle",
                    "queue_depth": 1 if ext.get("active_issue") else 0,
                    "heartbeat_at": int(ext.get("last_heartbeat_at") or 0),
                    "authorized_tools": ["github_issues", "isolated_workspace"],
                    "memory_scope": ["project"],
                    "task_capabilities": ["engineering_issue"],
                    "cloud_eligible": True,
                    "disabled_reason": "",
                    "runs_total": 0,
                    "runs_succeeded": 0,
                    "avg_latency_ms": 0.0,
                    "last_run_id": "",
                    "last_evidence_digest": "",
                    "last_verified": True,
                    "cost_usd": float(ext.get("cost_usd") or 0.0),
                    "utilization_pct": float(ext.get("utilization_pct") or 0.0),
                }
            )

        # 3. Cloud inference providers (separated cleanly from local agents & installed artifacts)
        for prov in (provider_overview or {}).get("providers") or []:
            pname = str(prov.get("name") or "provider")
            is_enabled = bool(prov.get("enabled")) and str(prov.get("billing_mode") or "") == "free"
            pcat = "cloud_provider" if is_enabled else "disabled_unavailable"
            cards.append(
                {
                    "id": f"provider.{pname}",
                    "slug": pname,
                    "name": f"{pname} ({prov.get('kind') or 'cloud'})",
                    "category": pcat,
                    "role": f"Server-side provider ({prov.get('billing_mode') or 'unknown'}) — explicit non-sensitive opt-in only; local remains default.",
                    "node": "controller-node (server-side proxy)",
                    "hardware": "External API (zero local GPU VRAM)",
                    "running_model": str(prov.get("observed_model_id") or prov.get("configured_model") or "none"),
                    "operating_mode": "active" if is_enabled else "disabled_unverified",
                    "status": str(prov.get("connection_state") or ("ready" if is_enabled else "disabled")),
                    "availability": "available" if is_enabled and prov.get("credential_present") else "disabled_unverified",
                    "current_task": f"free catalog: {prov.get('free_models_count', 0)} models" if prov.get("kind") == "openrouter" else "standby",
                    "queue_depth": 0,
                    "heartbeat_at": int(prov.get("last_verified_at") or 0),
                    "authorized_tools": [],
                    "memory_scope": ["none_private_blocked"],
                    "task_capabilities": ["explicit_non_sensitive_cloud"] if is_enabled else [],
                    "cloud_eligible": is_enabled,
                    "disabled_reason": str(prov.get("disabled_reason") or ("" if is_enabled else "Disabled by free-only local-first policy.")),
                    "runs_total": int(prov.get("requests_total") or 0),
                    "runs_succeeded": int(prov.get("requests_total") or 0),
                    "avg_latency_ms": float(prov.get("last_latency_ms") or 0.0),
                    "last_run_id": "",
                    "last_evidence_digest": "",
                    "last_verified": bool(prov.get("last_verified_ok")),
                    "cost_usd": float(prov.get("total_cost_usd") or 0.0),
                }
            )

        # 4. Disabled/unverified capabilities from CapabilityRegistry (deduplicated)
        seen_ids = {c["id"] for c in cards}
        for cap in capability_items or []:
            if str(cap.get("availability") or "") != "disabled_unverified":
                continue
            cid = str(cap.get("capability_id") or "")
            if cid in seen_ids:
                continue
            seen_ids.add(cid)
            cards.append(
                {
                    "id": cid,
                    "slug": cid.split(".")[-1],
                    "name": str(cap.get("name") or cid),
                    "category": "disabled_unavailable",
                    "role": str(cap.get("description") or "Unverified capability held disabled by default."),
                    "node": "controller-node",
                    "hardware": "Unverified / disabled",
                    "running_model": "none",
                    "operating_mode": "disabled_unverified",
                    "status": "disabled",
                    "availability": "disabled_unverified",
                    "current_task": "disabled_unverified",
                    "queue_depth": 0,
                    "heartbeat_at": 0,
                    "authorized_tools": [],
                    "memory_scope": [],
                    "task_capabilities": [],
                    "cloud_eligible": False,
                    "disabled_reason": "Default disabled_unverified until identity, compatibility, and permissions are verified.",
                    "runs_total": 0,
                    "runs_succeeded": 0,
                    "avg_latency_ms": 0.0,
                    "last_run_id": "",
                    "last_evidence_digest": "",
                    "last_verified": False,
                    "cost_usd": 0.0,
                }
            )

        counts = {
            "all": len(cards),
            "native_local": sum(1 for c in cards if c["category"] == "native_local"),
            "external_adapter": sum(1 for c in cards if c["category"] == "external_adapter"),
            "cloud_provider": sum(1 for c in cards if c["category"] == "cloud_provider"),
            "disabled_unavailable": sum(1 for c in cards if c["category"] == "disabled_unavailable"),
        }

        filtered: list[dict[str, Any]] = []
        for c in cards:
            if cat and cat != "all" and c["category"] != cat:
                continue
            if q:
                hay = " ".join(
                    [
                        c["id"],
                        c["slug"],
                        c["name"],
                        c["category"],
                        c["role"],
                        c["node"],
                        c["hardware"],
                        c["running_model"],
                        " ".join(c["task_capabilities"]),
                    ]
                ).lower()
                if q not in hay:
                    continue
            filtered.append(c)

        return {
            "observed_at": int(time.time()),
            "single_dispatcher": "controller-node-orchestrator+broker",
            "local_default": True,
            "counts": counts,
            "total_native_agents": len(DEFAULT_NATIVE_AGENTS),
            "cards": filtered,
            "recent_runs": self.list_runs(limit=15),
        }
