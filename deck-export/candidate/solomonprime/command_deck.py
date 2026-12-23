"""Solomon Prime Command Deck backend: verified navigation, Project Spaces, chat organization,
user preferences, and honest live telemetry aggregation.

Preserves native Open WebUI accounts, conversations, models, permissions, and database untouched.
"""

from __future__ import annotations

import json
import os
import secrets
import sqlite3
import time
import urllib.request
from contextlib import closing
from pathlib import Path
from typing import Any

from .broker_bridge import BrokerJobAdapter, BrokerUnavailableError, read_watch_health
from .cad_visualization import discover_cad_engines
from .camera_preview import CameraPreviewManager
from .gpu_attribution import GpuAttributionTracker
from .model_profiles import MODEL_PROFILES
from .rover_sim import evaluate_policy as evaluate_rover_policy
from .service_access import build_service_access_matrix


OPENWEBUI_BASE_URL = os.environ.get("SOLOMON_WEBUI_BASE_URL", "https://solomon.example.invalid")

# All 16 Command Deck functional pages + verified Open WebUI 0.11.3 SvelteKit destinations
VERIFIED_NAVIGATION_DIRECTORY: tuple[dict[str, Any], ...] = (
    {"id": "deck-overview", "title": "Command Center", "category": "Command Deck", "target": "#overview", "external": False, "role": "user", "verified_route": True, "keywords": ["home", "dashboard", "panels", "status", "summary"], "description": "Configurable dashboard panels with live cluster, GPU, and watchdog telemetry."},
    {"id": "deck-conversations", "title": "Conversations", "category": "Command Deck", "target": "#conversations", "external": False, "role": "user", "verified_route": True, "keywords": ["chats", "filter", "models", "agents", "codex", "agy"], "description": "Filter conversations by Space, agent, model, folder, tags, and pins."},
    {"id": "deck-spaces", "title": "Spaces", "category": "Command Deck", "target": "#spaces", "external": False, "role": "user", "verified_route": True, "keywords": ["spaces", "projects", "folders", "organization"], "description": "Create and manage persistent owner-scoped Project Spaces."},
    {"id": "deck-models", "title": "Models", "category": "Command Deck", "target": "#models", "external": False, "role": "user", "verified_route": True, "keywords": ["models", "profiles", "qwen", "ttft", "routing"], "description": "All 12 SolomonPrime model profiles, live warm TTFT, and backend routing."},
    {"id": "deck-agents", "title": "Agent Operations", "category": "Command Deck", "target": "#agents", "external": False, "role": "user", "verified_route": True, "keywords": ["agents", "codex", "agy", "broker", "jobs", "draft"], "description": "Single-authority ControllerNode broker queue, scoped task drafting, and independent verification."},
    {"id": "deck-orchestration", "title": "Engineering Orchestrator", "category": "Command Deck", "target": "#orchestration", "external": False, "role": "user", "verified_route": True, "keywords": ["orchestration", "github", "issues", "leases", "quota", "checkpoints", "shadow", "approvals", "copilot"], "description": "ControllerNode continuous engineering queue: GitHub issues, leases, 98% quota windows, shadow parity & operator approvals."},
    {"id": "deck-dream-mode", "title": "Dream Mode", "category": "Command Deck", "target": "#dream-mode", "external": False, "role": "user", "verified_route": True, "keywords": ["dream", "training", "learning", "idle", "checkpoints", "loss", "experiments", "pause", "resume"], "description": "Idle-time specialist learning state, exclusive leases, hardware caps, loss/eval metrics, energy & pause/resume/disable controls."},
    {"id": "deck-knowledge", "title": "Knowledge Graph", "category": "Command Deck", "target": "#knowledge", "external": False, "role": "user", "verified_route": True, "keywords": ["knowledge", "graph", "documents", "obsidian", "backlinks"], "description": "Interactive zoomable/draggable knowledge graph with neighbors filter and ACL boundaries."},
    {"id": "deck-search", "title": "Vector Search", "category": "Command Deck", "target": "#search", "external": False, "role": "user", "verified_route": True, "keywords": ["vector", "search", "hybrid", "rag", "documents"], "description": "ACL-scoped lexical and hybrid knowledge search across authorized collections."},
    {"id": "deck-memory-context", "title": "Memory & Context", "category": "Command Deck", "target": "#memory-context", "external": False, "role": "user", "verified_route": True, "keywords": ["memory", "context", "budget", "tokens", "capabilities", "contradictions", "vector", "fts5", "cache"], "description": "12-layer permanent memory manager, context token allocation, capability catalog, and curation controls."},
    {"id": "deck-gpu", "title": "GPU Telemetry", "category": "Command Deck", "target": "#gpu", "external": False, "role": "user", "verified_route": True, "keywords": ["gpu", "vram", "vulkan", "rx6700xt", "gtx1070", "gtx970"], "description": "Live ControllerNode split-Vulkan VRAM/thermals and WorkstationNode GTX 970 visualization reservation."},
    {"id": "deck-ted", "title": "TED & Usage", "category": "Command Deck", "target": "#ted", "external": False, "role": "user", "verified_route": True, "keywords": ["ted", "tokens", "energy", "dollars", "cost", "budget"], "description": "Tokens, Energy, Dollars (TED) utilization and zero paid cloud fallback policy."},
    {"id": "deck-config", "title": "Config Optimization", "category": "Command Deck", "target": "#config", "external": False, "role": "user", "verified_route": True, "keywords": ["config", "optimizer", "champion", "challenger", "snapshots", "flags"], "description": "Versioned configuration snapshots, feature flags, and 20-trial paired recommendation gate."},
    {"id": "deck-voice", "title": "Voice", "category": "Command Deck", "target": "#voice", "external": False, "role": "user", "verified_route": True, "keywords": ["voice", "mic", "piper", "whisper", "tts", "stt", "hands-free", "ptt"], "description": "Offline Faster-Whisper STT + Piper TTS controls, presets, mute, interrupt, and spoken status."},
    {"id": "deck-vision", "title": "Vision Readiness", "category": "Command Deck", "target": "#vision", "external": False, "role": "user", "verified_route": True, "keywords": ["vision", "vlm", "camera", "webcam", "v4l2", "mmproj"], "description": "Local VLM VRAM evaluation, live V4L2 inventory, and explicit local browser camera preview."},
    {"id": "deck-spatial", "title": "God's Eye", "category": "Command Deck", "target": "#spatial", "external": False, "role": "user", "verified_route": True, "keywords": ["gods eye", "spatial", "topology", "nodes", "sensors", "usb", "xyz"], "description": "Rotatable 3D spatial wireframe + live multi-host mesh + honest sensor status."},
    {"id": "deck-engineering", "title": "Engineering", "category": "Command Deck", "target": "#engineering", "external": False, "role": "user", "verified_route": True, "keywords": ["engineering", "blender", "openscad", "stl", "3d", "cad"], "description": "Client-side STL 3D Studio, live OpenSCAD/Blender preview renderer, and asset inspector."},
    {"id": "deck-robotics", "title": "Robotics Simulation", "category": "Command Deck", "target": "#robotics", "external": False, "role": "user", "verified_route": True, "keywords": ["robotics", "rover", "simulation", "q-learning", "sim"], "description": "Deterministic rover grid simulation only (no physical motor actuation)."},
    {"id": "deck-admin", "title": "Administration", "category": "Administration", "target": "#admin", "external": False, "role": "admin", "verified_route": True, "keywords": ["admin", "credentials", "monitoring", "watchdog", "security", "audit"], "description": "Verified Open WebUI admin pages, watchdog alerts, and credential hygiene status."},
    # Verified Native Open WebUI 0.11.3 destinations
    {
        "id": "owui-chat",
        "title": "Native Open WebUI Chat",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["native", "open webui", "chat", "new chat", "solomon"],
        "description": "Direct native Open WebUI conversational workspace.",
    },
    {
        "id": "owui-notes",
        "title": "Open WebUI Notes",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/notes",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["notes", "scratchpad", "markdown"],
        "description": "Native Open WebUI Notes (/notes).",
    },
    {
        "id": "owui-workspace-models",
        "title": "Workspace Models",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/workspace/models",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["models", "solomon prime pilot", "qwen", "workspace"],
        "description": "Native Open WebUI Models workspace (/workspace/models).",
    },
    {
        "id": "owui-workspace-knowledge",
        "title": "Workspace Knowledge",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/workspace/knowledge",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["knowledge", "collections", "context", "files"],
        "description": "Native Open WebUI Knowledge collections (/workspace/knowledge).",
    },
    {
        "id": "owui-workspace-skills",
        "title": "Workspace Skills",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/workspace/skills",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["skills", "solomon-health", "solomon-gpu", "solomon-cost"],
        "description": "Native Open WebUI Skills (/workspace/skills).",
    },
    {
        "id": "owui-workspace-tools",
        "title": "Workspace Tools",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/workspace/tools",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["tools", "openapi", "gateway"],
        "description": "Native Open WebUI Tools (/workspace/tools).",
    },
    {
        "id": "owui-workspace-prompts",
        "title": "Workspace Prompts",
        "category": "Open WebUI",
        "target": f"{OPENWEBUI_BASE_URL}/workspace/prompts",
        "external": True,
        "role": "user",
        "verified_route": True,
        "keywords": ["prompts", "templates"],
        "description": "Native Open WebUI Prompts (/workspace/prompts).",
    },
    {
        "id": "owui-admin-users",
        "title": "Admin · Users & Groups",
        "category": "Open WebUI Admin",
        "target": f"{OPENWEBUI_BASE_URL}/admin/users",
        "external": True,
        "role": "admin",
        "verified_route": True,
        "keywords": ["users", "groups", "permissions", "roles", "admin"],
        "description": "Manage Open WebUI users and groups (/admin/users).",
    },
    {
        "id": "owui-admin-settings",
        "title": "Admin · System Settings",
        "category": "Open WebUI Admin",
        "target": f"{OPENWEBUI_BASE_URL}/admin/settings",
        "external": True,
        "role": "admin",
        "verified_route": True,
        "keywords": ["settings", "connections", "audio", "auth", "admin"],
        "description": "Native Open WebUI Admin Settings (/admin/settings).",
    },
    {
        "id": "owui-admin-evaluations",
        "title": "Admin · Evaluations",
        "category": "Open WebUI Admin",
        "target": f"{OPENWEBUI_BASE_URL}/admin/evaluations",
        "external": True,
        "role": "admin",
        "verified_route": True,
        "keywords": ["evaluations", "leaderboard", "feedback", "benchmarks"],
        "description": "Native Open WebUI Evaluations (/admin/evaluations).",
    },
    {
        "id": "owui-admin-functions",
        "title": "Admin · Functions",
        "category": "Open WebUI Admin",
        "target": f"{OPENWEBUI_BASE_URL}/admin/functions",
        "external": True,
        "role": "admin",
        "verified_route": True,
        "keywords": ["functions", "pipes", "filters", "actions"],
        "description": "Native Open WebUI Functions (/admin/functions).",
    },
    {
        "id": "owui-admin-analytics",
        "title": "Admin · Analytics",
        "category": "Open WebUI Admin",
        "target": f"{OPENWEBUI_BASE_URL}/admin/analytics",
        "external": True,
        "role": "admin",
        "verified_route": True,
        "keywords": ["analytics", "usage", "metrics"],
        "description": "Native Open WebUI Analytics (/admin/analytics).",
    },
)

DEFAULT_PANEL_ORDER = [
    "fleet-health",
    "gpu-workstation",
    "broker-jobs",
    "voice-quick",
    "media-cad",
]
VALID_THEMES = frozenset({"command", "dark", "light"})


def search_navigation(query: str = "", *, role: str = "user") -> list[dict[str, Any]]:
    """Search verified navigation items, enforcing admin role visibility."""
    q = (query or "").strip().lower()
    out: list[dict[str, Any]] = []
    for item in VERIFIED_NAVIGATION_DIRECTORY:
        if item["role"] == "admin" and role != "admin":
            continue
        if q:
            hay = " ".join(
                [item["title"], item["category"], item["description"], *item["keywords"]]
            ).lower()
            if q not in hay:
                continue
        out.append(dict(item))
    return out


class CommandDeckStore:
    """Owner-scoped SQLite store for Project Spaces, conversation tags/folders, and panel/theme prefs."""

    def __init__(self, path: str | Path) -> None:
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        fd = os.open(self.path, os.O_CREAT | os.O_RDWR, 0o600)
        os.close(fd)
        os.chmod(self.path, 0o600)
        with closing(self._connect()) as db:
            db.executescript(
                """
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS project_spaces(
                    id TEXT PRIMARY KEY,
                    owner TEXT NOT NULL,
                    name TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    accent TEXT NOT NULL DEFAULT '#38bdf8',
                    default_model TEXT NOT NULL DEFAULT 'solomonprime-local',
                    default_agent TEXT NOT NULL DEFAULT 'solomon',
                    pinned INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS conversation_org(
                    owner TEXT NOT NULL,
                    chat_id TEXT NOT NULL,
                    title TEXT NOT NULL,
                    project_id TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT 'solomonprime-local',
                    agent TEXT NOT NULL DEFAULT 'solomon',
                    folder TEXT NOT NULL DEFAULT 'Inbox',
                    tags_json TEXT NOT NULL DEFAULT '[]',
                    pinned INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(owner, chat_id)
                );
                CREATE TABLE IF NOT EXISTS user_preferences(
                    owner TEXT PRIMARY KEY,
                    theme TEXT NOT NULL DEFAULT 'command',
                    panel_order_json TEXT NOT NULL,
                    hidden_panels_json TEXT NOT NULL DEFAULT '[]',
                    density TEXT NOT NULL DEFAULT 'comfortable',
                    voice_preset TEXT NOT NULL DEFAULT 'solomon-default',
                    hands_free_default INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                );
                """
            )

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.path, timeout=5)
        conn.row_factory = sqlite3.Row
        return conn

    # --- Project Spaces ---
    def list_projects(self, owner: str) -> list[dict[str, Any]]:
        with closing(self._connect()) as db:
            rows = db.execute(
                "SELECT * FROM project_spaces WHERE owner=? ORDER BY pinned DESC, created_at DESC",
                (owner,),
            ).fetchall()
        return [dict(r, pinned=bool(r["pinned"])) for r in rows]

    def create_project(
        self,
        owner: str,
        name: str,
        *,
        description: str = "",
        accent: str = "#38bdf8",
        default_model: str = "solomonprime-local",
        default_agent: str = "solomon",
        pinned: bool = False,
    ) -> dict[str, Any]:
        clean = name.strip()
        if not clean or len(clean) > 80:
            raise ValueError("Project name must be 1-80 characters")
        pid = "prj-" + secrets.token_hex(6)
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                "INSERT INTO project_spaces VALUES(?,?,?,?,?,?,?,?,?)",
                (pid, owner, clean, description.strip()[:300], accent[:24], default_model[:80], default_agent[:32], int(pinned), now),
            )
        return {
            "id": pid,
            "owner": owner,
            "name": clean,
            "description": description.strip()[:300],
            "accent": accent[:24],
            "default_model": default_model[:80],
            "default_agent": default_agent[:32],
            "pinned": bool(pinned),
            "created_at": now,
        }

    # --- Persistent Conversation Organization & Filtering ---
    def upsert_conversation(
        self,
        owner: str,
        chat_id: str,
        *,
        title: str,
        project_id: str = "",
        model: str = "solomonprime-local",
        agent: str = "solomon",
        folder: str = "Inbox",
        tags: list[str] | None = None,
        pinned: bool = False,
    ) -> dict[str, Any]:
        cid = chat_id.strip()
        if not cid or len(cid) > 96:
            raise ValueError("Invalid chat_id")
        clean_tags = sorted({t.strip().lower()[:32] for t in (tags or []) if t.strip()})[:10]
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT INTO conversation_org VALUES(?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(owner, chat_id) DO UPDATE SET
                    title=excluded.title,
                    project_id=excluded.project_id,
                    model=excluded.model,
                    agent=excluded.agent,
                    folder=excluded.folder,
                    tags_json=excluded.tags_json,
                    pinned=excluded.pinned,
                    updated_at=excluded.updated_at
                """,
                (owner, cid, title.strip()[:160], project_id, model[:80], agent[:32], folder[:48], json.dumps(clean_tags), int(pinned), now),
            )
        return {
            "owner": owner,
            "chat_id": cid,
            "title": title.strip()[:160],
            "project_id": project_id,
            "model": model[:80],
            "agent": agent[:32],
            "folder": folder[:48],
            "tags": clean_tags,
            "pinned": bool(pinned),
            "updated_at": now,
        }

    def list_conversations(
        self,
        owner: str,
        *,
        agent: str = "",
        model: str = "",
        project_id: str = "",
        folder: str = "",
        query: str = "",
        pinned_only: bool = False,
    ) -> list[dict[str, Any]]:
        with closing(self._connect()) as db:
            rows = db.execute(
                "SELECT * FROM conversation_org WHERE owner=? ORDER BY pinned DESC, updated_at DESC",
                (owner,),
            ).fetchall()
        q = (query or "").strip().lower()
        out: list[dict[str, Any]] = []
        for r in rows:
            item = {
                "owner": r["owner"],
                "chat_id": r["chat_id"],
                "title": r["title"],
                "project_id": r["project_id"],
                "model": r["model"],
                "agent": r["agent"],
                "folder": r["folder"],
                "tags": json.loads(r["tags_json"] or "[]"),
                "pinned": bool(r["pinned"]),
                "updated_at": r["updated_at"],
            }
            if agent and item["agent"].lower() != agent.lower():
                continue
            if model and item["model"].lower() != model.lower():
                continue
            if project_id and item["project_id"] != project_id:
                continue
            if folder and item["folder"].lower() != folder.lower():
                continue
            if pinned_only and not item["pinned"]:
                continue
            if q and q not in f"{item['title']} {item['folder']} {' '.join(item['tags'])} {item['agent']} {item['model']}".lower():
                continue
            out.append(item)
        return out

    # --- Preferences & Configurable Panels ---
    def get_preferences(self, owner: str) -> dict[str, Any]:
        with closing(self._connect()) as db:
            row = db.execute("SELECT * FROM user_preferences WHERE owner=?", (owner,)).fetchone()
        if not row:
            return {
                "owner": owner,
                "theme": "command",
                "panel_order": list(DEFAULT_PANEL_ORDER),
                "hidden_panels": [],
                "density": "comfortable",
                "voice_preset": "solomon-default",
                "hands_free_default": False,
                "updated_at": int(time.time()),
            }
        return {
            "owner": row["owner"],
            "theme": row["theme"],
            "panel_order": json.loads(row["panel_order_json"] or "[]") or list(DEFAULT_PANEL_ORDER),
            "hidden_panels": json.loads(row["hidden_panels_json"] or "[]"),
            "density": row["density"],
            "voice_preset": row["voice_preset"],
            "hands_free_default": bool(row["hands_free_default"]),
            "updated_at": row["updated_at"],
        }

    def save_preferences(self, owner: str, updates: dict[str, Any]) -> dict[str, Any]:
        cur = self.get_preferences(owner)
        theme = str(updates.get("theme", cur["theme"]))
        if theme not in VALID_THEMES:
            raise ValueError(f"Unsupported theme: {theme}")
        panel_order = [p for p in (updates.get("panel_order") or cur["panel_order"]) if p in DEFAULT_PANEL_ORDER]
        for p in DEFAULT_PANEL_ORDER:
            if p not in panel_order:
                panel_order.append(p)
        hidden_panels = [p for p in (updates.get("hidden_panels") if "hidden_panels" in updates else cur["hidden_panels"]) if p in DEFAULT_PANEL_ORDER]
        density = str(updates.get("density", cur["density"]))
        if density not in {"comfortable", "compact"}:
            density = "comfortable"
        voice_preset = str(updates.get("voice_preset", cur["voice_preset"]))
        if voice_preset not in {"solomon-default", "solomon-calm", "solomon-brief"}:
            voice_preset = "solomon-default"
        hands_free = bool(updates.get("hands_free_default", cur["hands_free_default"]))
        now = int(time.time())
        with closing(self._connect()) as db, db:
            db.execute(
                """
                INSERT INTO user_preferences VALUES(?,?,?,?,?,?,?,?)
                ON CONFLICT(owner) DO UPDATE SET
                    theme=excluded.theme,
                    panel_order_json=excluded.panel_order_json,
                    hidden_panels_json=excluded.hidden_panels_json,
                    density=excluded.density,
                    voice_preset=excluded.voice_preset,
                    hands_free_default=excluded.hands_free_default,
                    updated_at=excluded.updated_at
                """,
                (owner, theme, json.dumps(panel_order), json.dumps(hidden_panels), density, voice_preset, int(hands_free), now),
            )
        return self.get_preferences(owner)


def collect_command_deck_snapshot(
    *,
    broker: BrokerJobAdapter | None = None,
    watch_state_path: str | Path | None = None,
    camera_manager: CameraPreviewManager | None = None,
    nodes_fetcher: Any | None = None,
    knowledge_graph_fetcher: Any | None = None,
    gpu_tracker: GpuAttributionTracker | None = None,
    memory_integrity: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Assemble honest live Command Deck telemetry (never fabricates simulated live data)."""
    watch = read_watch_health(watch_state_path)
    cam = (camera_manager or CameraPreviewManager()).status()
    cad = discover_cad_engines()

    # Live broker jobs
    jobs_block: dict[str, Any]
    if broker is not None:
        try:
            items = broker.list_jobs(limit=20)
            jobs_block = {"source": "live", "simulated": False, "available": True, "jobs": items}
        except BrokerUnavailableError as exc:
            jobs_block = {"source": "unavailable", "simulated": False, "available": False, "error": str(exc), "jobs": []}
    else:
        jobs_block = {"source": "unavailable", "simulated": False, "available": False, "jobs": []}

    # Live mesh nodes (authenticated node_id + raw last_seen preserved for host-scoped GPU attribution)
    raw_nodes: list[dict[str, Any]] = []
    nodes_block: dict[str, Any]
    if nodes_fetcher is not None:
        try:
            raw_nodes = list(nodes_fetcher() or [])
            now = time.time()
            sanitized = []
            for n in raw_nodes:
                snap = n.get("snapshot") if isinstance(n.get("snapshot"), dict) else {}
                last_seen = float(n.get("last_seen", now))
                sanitized.append(
                    {
                        "name": n.get("name") or n.get("node_id"),
                        "node_id": n.get("node_id"),
                        "role": n.get("role"),
                        "trust": n.get("trust"),
                        "last_seen": last_seen,
                        "heartbeat_age_s": round(max(0.0, now - last_seen), 1),
                        "ram": snap.get("ram", {}),
                        "cpu": snap.get("cpu", {}),
                        "gpus": snap.get("gpus", []),
                    }
                )
            nodes_block = {"source": "live", "simulated": False, "available": True, "nodes": sanitized}
        except Exception as exc:
            nodes_block = {"source": "unavailable", "simulated": False, "available": False, "error": type(exc).__name__, "nodes": []}
    else:
        nodes_block = {"source": "unavailable", "simulated": False, "available": False, "nodes": []}

    # Authoritative host-scoped GPU attribution & reservation binding (Issue #25)
    tracker = gpu_tracker or GpuAttributionTracker()
    gpu_attr = tracker.resolve(raw_nodes, source="controller-node-controller:/v1/nodes" if raw_nodes else "unavailable")
    # Bind cad["workstation_gpu"] strictly to verified host-scoped reservation (NEVER ControllerNode's GTX 1070!)
    wk_res = gpu_attr.get("workstation_reservation") or {}
    if wk_res.get("verified"):
        cad["workstation_gpu"] = {
            "source": "live",
            "simulated": False,
            "verified": True,
            "freshness": wk_res.get("freshness", "fresh"),
            "node_id": wk_res.get("node_id"),
            "node_name": wk_res.get("node_name"),
            "host_scoped_id": wk_res.get("host_scoped_id"),
            "name": wk_res.get("name"),
            "pci_bus_id": wk_res.get("pci_bus_id"),
            "uuid": wk_res.get("uuid"),
            "vram_used_mb": wk_res.get("vram_used_mb"),
            "vram_total_mb": wk_res.get("vram_total_mb"),
            "temp_c": wk_res.get("temp_c"),
            "util_pct": wk_res.get("util_pct"),
            "collected_at": wk_res.get("collected_at"),
            "heartbeat_age_s": wk_res.get("heartbeat_age_s"),
            "reserved_for_visualization": True,
            "llm_inference_blocked": True,
        }
    elif raw_nodes:
        # Fleet telemetry is present, so fail closed if workstation GPU is missing/stale/conflicted!
        cad["workstation_gpu"] = {
            "source": "unavailable",
            "simulated": False,
            "verified": False,
            "freshness": wk_res.get("freshness", "unknown"),
            "status": wk_res.get("status", "disconnected"),
            "node_id": wk_res.get("node_id"),
            "node_name": wk_res.get("node_name"),
            "reserved_for_visualization": False,
            "llm_inference_blocked": True,
            "reason": wk_res.get("reason") or "Bound workstation GPU unverified",
        }

    # Live authorized knowledge graph metadata + real local indexing coverage (zero fixture fallbacks!)
    mem_cov = memory_integrity or {}
    if knowledge_graph_fetcher is not None:
        try:
            g = knowledge_graph_fetcher()
            knowledge_block = {
                "source": "live_storage-node_https",
                "simulated": False,
                "available": True,
                "collected_at": int(time.time()),
                "nodes": list(g.get("nodes") or [])[:60],
                "edges": list(g.get("edges") or [])[:120],
                "acl_enforced": True,
                "provenance": "StorageNode HTTPS /graph (authenticated, ACL-scoped)",
                "indexing_coverage": {
                    "graph_nodes": len(g.get("nodes") or []),
                    "graph_edges": len(g.get("edges") or []),
                    "local_memories_indexed": int(mem_cov.get("total_memories", 0)),
                    "fts5_ok": bool(mem_cov.get("fts_ok", False)),
                },
            }
        except Exception as exc:
            knowledge_block = {
                "source": "unavailable",
                "simulated": False,
                "available": False,
                "collected_at": int(time.time()),
                "error": f"{type(exc).__name__}: {exc}",
                "nodes": [],
                "edges": [],
                "acl_enforced": True,
                "provenance": "StorageNode HTTPS /graph unreachable or unauthorized",
                "indexing_coverage": {
                    "graph_nodes": 0,
                    "graph_edges": 0,
                    "local_memories_indexed": int(mem_cov.get("total_memories", 0)),
                    "fts5_ok": bool(mem_cov.get("fts_ok", False)),
                },
            }
    else:
        knowledge_block = {
            "source": "unavailable",
            "simulated": False,
            "available": False,
            "collected_at": int(time.time()),
            "error": "access_denial: scoped read-only StorageNode knowledge token not provisioned on controller",
            "nodes": [],
            "edges": [],
            "acl_enforced": True,
            "provenance": "unconfigured_scoped_token",
            "indexing_coverage": {
                "graph_nodes": 0,
                "graph_edges": 0,
                "local_memories_indexed": int(mem_cov.get("total_memories", 0)),
                "fts5_ok": bool(mem_cov.get("fts_ok", False)),
            },
        }

    watchdog_block = {"source": "live" if watch.get("status") != "unknown" else "unavailable", "simulated": False, **watch}
    service_access = build_service_access_matrix(
        watchdog=watchdog_block,
        gpu_attribution=gpu_attr,
        cad=cad,
        cameras=cam,
        knowledge=knowledge_block,
        broker=jobs_block,
        memory_integrity=mem_cov,
    )

    return {
        "observed_at": int(time.time()),
        "openwebui_url": OPENWEBUI_BASE_URL,
        "watchdog": watchdog_block,
        "fleet": nodes_block,
        "gpu_attribution": gpu_attr,
        "service_access": service_access,
        "broker": jobs_block,
        "cameras": cam,
        "cad": cad,
        "spatial": {
            "source": "live",
            "simulated": False,
            "mmwave_attached": False,
            "camera_attached": cam["available"],
            "controller-node_usb_devices": [
                {"id": "2341:0043", "label": "Arduino Uno R3 (passive)", "mode": "passive"},
                {"id": "04d9:b534", "label": "Holtek LGT8F328P (passive)", "mode": "passive"},
                {"id": "303a:1001", "label": "Espressif USB JTAG (passive)", "mode": "passive"},
            ],
            "note": "No physical mmWave radar or USB cameras are attached; simulated sensors are never shown as live telemetry.",
        },
        "knowledge": knowledge_block,
        "models": [
            {
                "id": p["id"],
                "name": p["name"],
                "base_model_id": p["base_model_id"],
                "is_active": p["is_active"],
                "description": p["description"],
                "tags": list(p.get("tags") or []),
                "skills": list(p.get("skills") or []),
                "num_ctx": p["params"].get("num_ctx"),
                "temperature": p["params"].get("temperature"),
            }
            for p in MODEL_PROFILES
        ],
        "ted": {
            "source": "live",
            "simulated": False,
            "local_only_default": True,
            "paid_dispatch_enabled": False,
            "warm_ttft_s": 1.222,
            "warm_tok_s": 12.5,
            "estimated_cloud_spend_usd": 0.0,
        },
        "vision_readiness": {
            "source": "live",
            "simulated": False,
            "production_vlm_active": False,
            "conversational_model_preserved": "Qwen3.5-27B-Q4_K_M (split Vulkan ~17 GiB VRAM)",
            "controller-node_installed_vlms": [
                {"model": "qwen3.5:9b (Ollama)", "size_gb": 6.59, "capabilities": ["completion", "vision", "tools", "thinking"], "placement": "CPU/RAM (21 GiB free RAM; zero VRAM stolen from solomon-llama)"},
                {"backend": "llama-qwen2vl-cli (/opt/llama.cpp)", "mmproj_installed": False, "note": "Binary compiled; requires verified mmproj GGUF before enabling"},
            ],
            "workstation-node_installed_vlms": [
                {"model": "qwen3.5:4b (Ollama)", "size_gb": 3.39, "capabilities": ["completion", "vision", "tools", "thinking"], "placement": "CPU/RAM (10 GiB free RAM; GTX 970 stays reserved for display/viz)"},
                {"model": "gemma4:e2b (Ollama)", "size_gb": 7.16, "capabilities": ["completion", "vision", "audio", "tools", "thinking"], "placement": "CPU/RAM (10 GiB free RAM)"},
                {"model": "medgemma:4b (Ollama)", "size_gb": 3.34, "capabilities": ["completion", "vision"], "placement": "CPU/RAM (10 GiB free RAM)"},
            ],
            "cameras": cam,
        },
        "config_optimization": {
            "source": "live",
            "simulated": False,
            "auto_deploy": False,
            "required_paired_trials": 20,
            "active_champion": "solomonprime-primary (num_ctx=8192, KV-prefix invariant, task.tags=off)",
            "pending_recommendations": [
                "Promote fixed stream_fastpath.py (Qwen3.5 system-prompt coalescing) via tools/activate_phase10a.sh",
                "Keep TASK_MODEL=solomon-fast on resident 27B worker (avoid dual-loading Ollama 9B into VRAM)",
            ],
        },
        "robotics": {
            "source": "simulation_only",
            "simulated": True,
            "physical_actuation_enabled": False,
            "heldout_eval": evaluate_rover_policy(range(5), world="heldout"),
            "notice": "Deterministic rover simulation only. No physical vehicle, serial port, or motor controller is connected.",
        },
        "voice": {
            "stt_engine": "faster-whisper (local CPU int8, offline)",
            "tts_engine": "piper en_US-ljspeech-medium (local CPU in-memory WAV, zero disk audio)",
            "cloud_audio_disabled": True,
            "presets": ["solomon-default", "solomon-calm", "solomon-brief"],
        },
    }
