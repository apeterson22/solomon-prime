#!/usr/bin/env python3
"""Public-safe SolomonPrime Command Deck FastAPI server (sanitized export).

Serves the Command Deck SPA, verified navigation directory, owner-scoped Project Spaces,
conversation organization (zero seeded fake chats), user preferences, live fleet snapshot,
cross-host GPU attribution, per-capability service access matrix, local V4L2 camera
honesty/consent endpoints, OpenSCAD/Blender CAD preview renderer, and deterministic rover
simulation. Optional governance/memory/dream/orchestration routers activate automatically
when their companion modules are installed in PYTHONPATH.
"""

import argparse
import json
import os
import sys
import urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
for p in (ROOT / "candidate", ROOT):
    if p.is_dir() and str(p) not in sys.path:
        sys.path.insert(0, str(p))

from solomonprime.edge_view import edge_view
from solomonprime import command_deck as command_deck_mod
from solomonprime.broker_bridge import BrokerJobAdapter
from solomonprime.cad_visualization import DEFAULT_SOLOMON_NODE_SCAD, render_openscad_preview
from solomonprime.camera_preview import CameraPreviewManager
from solomonprime.command_deck import (
    CommandDeckStore,
    collect_command_deck_snapshot,
    search_navigation,
)
from solomonprime.gpu_attribution import GpuAttributionTracker
from solomonprime.rover_sim import evaluate_policy as evaluate_rover_policy
from solomonprime.spatial_engine import KINDS as SPATIAL_KINDS, MAX_POINTS as SPATIAL_MAX_POINTS, SOURCES as SPATIAL_SOURCES


def build_command_deck_app(
    *,
    store: CommandDeckStore,
    broker: BrokerJobAdapter | None = None,
    watch_state_path: str | Path | None = None,
    nodes_fetcher: Any | None = None,
    knowledge_graph_fetcher: Any | None = None,
    cad_preview_dir: Path | None = None,
    default_owner: str = "operator",
    default_role: str = "admin",
    edge_reader: Any | None = None,
    render_request: Any | None = None,
) -> Any:
    from fastapi import FastAPI, HTTPException, Request
    from fastapi.responses import FileResponse
    from fastapi.staticfiles import StaticFiles

    static_candidates = (
        Path(command_deck_mod.__file__).resolve().parent / "web/command_deck",
        ROOT / "candidate/solomonprime/web/command_deck",
    )
    static_dir = next((p for p in static_candidates if p.is_dir()), static_candidates[0])
    preview_dir = cad_preview_dir or (Path.home() / ".local/state/solomon-command-deck/cad")
    preview_dir.mkdir(parents=True, exist_ok=True)
    latest_png = preview_dir / "latest.png"
    cam_mgr = CameraPreviewManager()
    gpu_tracker = GpuAttributionTracker()

    # Seed initial Project Spaces only if owner has none; NEVER seed fake sample conversations.
    if not store.list_projects(default_owner):
        store.create_project(
            default_owner,
            "SolomonPrime Infrastructure",
            description="Multi-host fleet, GPU telemetry, and independent monitoring",
            accent="#38bdf8",
            default_model="solomonprime-local",
            default_agent="solomon",
            pinned=True,
        )
        store.create_project(
            default_owner,
            "Spatial & Visualization",
            description="God's Eye spatial topology, CAD previews, and rover simulation",
            accent="#34d399",
            default_model="solomon-spatial",
            default_agent="solomon",
            pinned=True,
        )

    app = FastAPI(title="SolomonPrime Command Deck", version="1.0.0", docs_url=None, redoc_url=None)

    def _principal(request: Request) -> tuple[str, str]:
        return default_owner, default_role

    @app.get("/api/deck/snapshot")
    def get_snapshot() -> dict[str, Any]:
        return collect_command_deck_snapshot(
            broker=broker,
            watch_state_path=watch_state_path,
            camera_manager=cam_mgr,
            nodes_fetcher=nodes_fetcher,
            knowledge_graph_fetcher=knowledge_graph_fetcher,
            gpu_tracker=gpu_tracker,
        )

    # Private adapters must use real session/ACL checks. The export's static
    # principal is deliberately never used for either operation.
    @app.get("/api/deck/edge")
    async def get_edge(request: Request):
        from fastapi.responses import JSONResponse
        if edge_reader is None:
            raise HTTPException(503, "No scoped edge reader")
        return JSONResponse(edge_view(await edge_reader(request)),
                            headers={"Cache-Control": "private, no-store"})

    @app.post("/api/deck/cad/render")
    async def request_preview(request: Request):
        from fastapi.responses import Response
        if render_request is None:
            raise HTTPException(503, "No authorized workstation renderer")
        if request.headers.get("content-type", "").split(";")[0] != "application/json" or await request.body() != b"{}":
            raise HTTPException(400, "Only the fixed preview is supported")
        png = await render_request(request)
        if not isinstance(png, bytes) or len(png) > 4000000 or not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise HTTPException(502, "Invalid preview")
        return Response(png, media_type="image/png", headers={"Cache-Control": "private, no-store"})

    @app.get("/api/deck/navigation")
    def get_navigation(request: Request, q: str = "") -> dict[str, Any]:
        _, role = _principal(request)
        return {"items": search_navigation(q, role=role)}

    @app.get("/api/deck/projects")
    def get_projects(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        return {"projects": store.list_projects(owner)}

    @app.post("/api/deck/projects")
    async def post_project(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        body = await request.json()
        try:
            return store.create_project(
                owner,
                str(body.get("name") or ""),
                description=str(body.get("description") or ""),
                accent=str(body.get("accent") or "#38bdf8"),
                default_model=str(body.get("default_model") or "solomonprime-local"),
                default_agent=str(body.get("default_agent") or "solomon"),
                pinned=bool(body.get("pinned", False)),
            )
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from None

    @app.get("/api/deck/conversations")
    def get_conversations(
        request: Request,
        project_id: str = "",
        agent: str = "",
        model: str = "",
        folder: str = "",
        q: str = "",
    ) -> dict[str, Any]:
        owner, _ = _principal(request)
        return {
            "conversations": store.list_conversations(
                owner, project_id=project_id, agent=agent, model=model, folder=folder, query=q
            )
        }

    @app.post("/api/deck/conversations")
    async def post_conversation(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        body = await request.json()
        try:
            return store.upsert_conversation(
                owner,
                str(body.get("chat_id") or ""),
                title=str(body.get("title") or ""),
                project_id=str(body.get("project_id") or ""),
                model=str(body.get("model") or ""),
                agent=str(body.get("agent") or ""),
                folder=str(body.get("folder") or "General"),
                tags=list(body.get("tags") or []),
                pinned=bool(body.get("pinned", False)),
            )
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from None

    @app.get("/api/deck/preferences")
    def get_preferences(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        return store.get_preferences(owner)

    @app.put("/api/deck/preferences")
    async def put_preferences(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        body = await request.json()
        try:
            return store.save_preferences(owner, body)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from None

    @app.get("/api/deck/cameras")
    def get_cameras() -> dict[str, Any]:
        return cam_mgr.status()

    @app.post("/api/deck/cameras/authorize")
    async def authorize_camera(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        body = await request.json()
        try:
            return cam_mgr.authorize_capture(
                str(body.get("device_path") or ""),
                operator=owner,
                explicit_consent=bool(body.get("explicit_consent", False)),
            )
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from None
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from None

    @app.post("/api/deck/cameras/stop")
    async def stop_camera(request: Request) -> dict[str, Any]:
        body = await request.json()
        return cam_mgr.stop_capture(str(body.get("device_path") or ""))

    @app.post("/api/deck/cad/preview")
    async def post_cad_preview(request: Request) -> dict[str, Any]:
        body = await request.json() if (await request.body()) else {}
        scad = str(body.get("scad_source") or DEFAULT_SOLOMON_NODE_SCAD)
        return render_openscad_preview(scad, output_png=latest_png)

    @app.get("/api/deck/cad/preview.png")
    def get_cad_preview_png() -> Any:
        if not latest_png.is_file():
            raise HTTPException(status_code=404, detail="No CAD preview rendered yet.")
        return FileResponse(str(latest_png), media_type="image/png")

    @app.get("/api/deck/spatial/summary")
    def get_spatial_summary() -> dict[str, Any]:
        return {"kinds": sorted(SPATIAL_KINDS), "sources": sorted(SPATIAL_SOURCES), "max_points": SPATIAL_MAX_POINTS, "simulated": False, "active_sensors": []}

    @app.get("/api/deck/robotics/sim")
    def get_robotics_sim() -> dict[str, Any]:
        return evaluate_rover_policy()

    @app.get("/api/deck/sessions")
    def get_worker_sessions(request: Request, project_id: str = "solomon-prime") -> dict[str, Any]:
        owner, _ = _principal(request)
        return {
            "owner": owner,
            "project_id": project_id,
            "simulated": False,
            "seeded_demo_data": False,
            "sessions": [],
            "count": 0,
            "note": "Attach WorkerSessionManager in full deployment to list live sessions.",
        }

    @app.get("/api/deck/governance")
    def get_governance(request: Request) -> dict[str, Any]:
        owner, _ = _principal(request)
        return {
            "owner": owner,
            "simulated": False,
            "validations": [],
            "approval_evaluations": [],
            "owner_approvals": [],
            "pending_owner_approvals": [],
            "p0_verified": False,
        }

    app.mount("/", StaticFiles(directory=str(static_dir), html=True), name="command_deck_static")
    return app


def main() -> int:
    ap = argparse.ArgumentParser(description="Run SolomonPrime Command Deck server (public-safe export)")
    ap.add_argument("--host", default=os.environ.get("SOLOMON_DECK_HOST", "127.0.0.1"))
    ap.add_argument("--port", type=int, default=int(os.environ.get("SOLOMON_DECK_PORT", "8772")))
    ap.add_argument("--db", default=os.environ.get("SOLOMON_DECK_DB", str(Path.home() / ".local/state/solomon-command-deck/deck.db")))
    ap.add_argument("--broker-url", default=os.environ.get("SOLOMON_BROKER_URL", ""))
    ap.add_argument("--broker-key-file", default=os.environ.get("SOLOMON_BROKER_KEY_FILE", ""))
    ap.add_argument("--watch-state", default=os.environ.get("WATCH_STATE", ""))
    args = ap.parse_args()

    broker = None
    nodes_fetcher = None
    if args.broker_url and args.broker_key_file and Path(args.broker_key_file).is_file():
        kp = Path(args.broker_key_file)
        broker = BrokerJobAdapter(
            broker_url=args.broker_url,
            api_key_loader=lambda: kp.read_text(encoding="utf-8").strip(),
        )

        def _fetch_nodes() -> list[dict[str, Any]]:
            req = urllib.request.Request(
                f"{args.broker_url.rstrip('/')}/v1/nodes",
                headers={"Authorization": f"Bearer {kp.read_text(encoding='utf-8').strip()}"},
            )
            with urllib.request.urlopen(req, timeout=4.0) as r:
                return json.loads(r.read().decode("utf-8")).get("nodes") or []

        nodes_fetcher = _fetch_nodes

    db_parent = Path(args.db).resolve().parent
    app = build_command_deck_app(
        store=CommandDeckStore(args.db),
        broker=broker,
        watch_state_path=args.watch_state or None,
        nodes_fetcher=nodes_fetcher,
        cad_preview_dir=db_parent / "command-deck-cad",
    )
    import uvicorn

    uvicorn.run(app, host=args.host, port=args.port, access_log=False)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
