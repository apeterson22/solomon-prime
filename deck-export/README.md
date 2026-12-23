# SolomonPrime Command Deck & Spatial Public Source Export (`deck-export/`)

Clean, sanitized, public-safe source export of the deployed SolomonPrime Command Deck,
camera & fleet telemetry collectors, per-capability service access matrix, spatial/CAD/rover
adapters, tests, and config templates.

- **Export Branch:** `integration/deck-spatial-20261223` (clean clone of `origin/main`)
- **Deployed Production Revision (private mirror `phase2/audit-shadow`):** `7f3e740`
- **Source Candidate Revision (private mirror `phase2/audit-shadow`):** `f8fb4cf`
- **Excluded Intentionally:** Private git history, runtime SQLite databases, logs, `.env` files,
  credentials/keys, private LAN IPs/hostnames/domains, hardware serials/GPU UUIDs, camera frames,
  and private spatial maps.

---

## Included Components & Entry Points

| Path | Responsibility |
|---|---|
| `tools/run_command_deck.py` | FastAPI Command Deck HTTP server & SPA mount (`/api/deck/*`) |
| `candidate/solomonprime/command_deck.py` | Verified navigation directory, SQLite WAL `CommandDeckStore` (Project Spaces, conversations, preferences), and honest live snapshot aggregator |
| `candidate/solomonprime/web/command_deck/` | Command Deck SPA frontend (`index.html`, `styles.css`, `app.js`) |
| `candidate/solomonprime/camera_preview.py` | Honest local V4L2 camera inventory & explicit-consent capture manager |
| `candidate/solomonprime/gpu_attribution.py` | Host-scoped cross-node GPU attribution, replay/conflict detection, and hardware reservation binding |
| `candidate/solomonprime/service_access.py` | Per-capability service-identity audit & degraded-state matrix |
| `candidate/solomonprime/broker_bridge.py` | Single-authority broker HTTP adapter & watchdog state reader |
| `candidate/solomonprime/system_status_tool.py` | Bounded read-only fleet status collector |
| `candidate/solomonprime/spatial_engine.py` | Deterministic 3D spatial topology & God's Eye engine |
| `candidate/solomonprime/usb_spatial.py` | Passive USB & spatial sensor discovery (zero serial mutation) |
| `candidate/solomonprime/cad_visualization.py` | OpenSCAD/Blender discovery (detecting snap confinement failures) & headless preview |
| `candidate/solomonprime/rover_sim.py` | Deterministic robotics grid simulation (zero physical actuation) |
| `candidate/solomonprime/engineering_assets.py` | Deterministic STL/mesh engineering asset inspector |
| `candidate/solomonprime/model_profiles.py` | Public-safe model profile metadata for UI display |
| `config/` | Sanitized `systemd`, `Caddyfile`, and `.env.example` templates |
| `tests/` | Unit & API tests covering Command Deck, GPU attribution, service access, cameras, CAD, rover sim, and spatial adapters |

---

## Build & Test Commands

No frontend bundler step is required — the Command Deck frontend (`candidate/solomonprime/web/command_deck/`)
is vanilla HTML/CSS/JS served directly by FastAPI `StaticFiles`.

### Run Unit & API Tests

```bash
cd deck-export
PYTHONPATH=candidate python3 -B -m pytest -p no:cacheprovider -q tests
```

(Install `fastapi`, `httpx`, `uvicorn`, and `pytest` in an isolated virtualenv to run the FastAPI `TestClient` routes and launch the server.)

### Run Local Development Server

```bash
cd deck-export
PYTHONPATH=candidate python3 -B tools/run_command_deck.py --host 127.0.0.1 --port 8772
```

---

## Local Deltas vs Deployed Production (`7f3e740`) & Candidate (`f8fb4cf`)

1. **Public Sanitization:** Replaced all private hostnames, RFC 1918 LAN IPs, internal domains,
   operator usernames, node IDs, and physical GPU UUIDs with RFC 2606 / RFC 5737 synthetic placeholders
   (`solomon.example.invalid`, `192.0.2.x`, `controller-node-01`, `workstation-node-01`, `storage-node-01`,
   `GPU-00000000-0000-0000-0000-000000000001`).
2. **Standalone Model Profiles:** Replaced the private `openwebui_native_config.py` import in
   `command_deck.py` with the sanitized `model_profiles.py` metadata stub and made
   `OPENWEBUI_BASE_URL` configurable via `SOLOMON_WEBUI_BASE_URL`.
3. **Standalone Server Entrypoint:** Exported `tools/run_command_deck.py` exposes all Command Deck,
   camera, CAD, spatial, robotics, GPU attribution, and service-access APIs standalone without
   requiring private internal orchestration/memory/dream modules. On private `phase2/audit-shadow`,
   candidate `f8fb4cf` differs from deployed `7f3e740` only by passing `validation_agent=val_agent`
   into `ApprovalAgent` and requiring `worker_id` on `/api/deck/orchestration/claim` (Issue `#16`).
4. **Zero Seeded Sample Chats:** Preserves Copilot's `b675921` mitigation (no seeded fake
   conversations on fresh stores; dynamic filter chips derived strictly from indexed rows).
