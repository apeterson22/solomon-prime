# Deck edge integration • review only

Related issues #31, #25, #26, #8 and #11. Preserve the #28 hold, #10 independent validation and #29 owner decisions. The Python adapters are a reference implementation against the exported Python service. Benchmark new production workers under #32 before selecting or promoting a runtime.

## Boundaries

The standalone demo's principal is a stub. Do not expose that server to the LAN. The two new callbacks default to HTTP 503. In the private app use its authenticated sessions, authorization, CSRF checks, revocation, error handling and existing broker. Do not give SSH credentials to the web process.

- `edge_reader(request)` is an async callback returning the caller's allowed observations. Bind hosts by authenticated node ID. Return `hosts` entries with display name in `host`, Unix seconds in `at`, and `video` records with `role` and local-only `bus` or `stable`. Identify capture vs metadata by device-specific V4L2 flags. Preserve busy, denied and hidden states. The public view strips bus identifiers. Supply `wifi.rows` from a trusted collector. Apply area permissions and decide whether assigned labels may be shown before passing these rows to the view. Never populate the feed from browser-supplied identity or raw device names.
- `render_request(request)` is an async callback returning an authorized PNG from the existing broker. The request body must be the literal empty JSON object. Check session, origin, CSRF, role, owner policy, capacity, host binding, lease and duplicate job ID before dispatch. Validate the returned artifact and its source. The branch has no automatic dispatch. The demo's separate pre-existing local CAD API is outside this flow. Do not enable it for remote users.
- Use `edge.render.preview()` on the enrolled visualization worker with a trusted exact Blender CUDA device name in SOLOMON_CUDA_DEVICE. Bind the worker to the reserved GPU using existing node and hardware attribution. The sample uses a fixed OpenSCAD part and a factory-startup Blender scene. Package the worker in the existing service sandbox. Verify actual GPU work with per-process measurements. CPU fallback is available only by explicitly passing require_gpu=False for diagnostics.
- `edge.wireless.link_report()` reads the host's own association and cached AP counts. Keep BSSID inside the trusted collector. `edge.wireless.collect(samples)` reads private AP configuration, current authorized associations and approved phone reports. Each sample is keyed by enrolled host with `at` and `wifi` from link_report. Inputs under the service account's .config/solomon-edge must be owner-only regular files. Use an authenticated managed AP feed or a local Linux AP interface. No packet capture or tracking of unassociated client stations.
- `edge.phone_feed.poll()` optionally collects paired BSSID and dBm observations from explicitly enrolled Home Assistant entities through a trusted local HTTPS origin. Keep credentials outside the repository. Only run under the existing scheduler. Do not derive people from addresses, DNS, vendors or proximity. Device assignments are labels. AP coverage only approximates location. Missing, conflicting or stale inputs must not establish occupancy.
- No owner data, network inventory, sensor maps, credentials, screenshots or worker checkpoints belong in issue comments. Share only revision, role, checkpoint time, state, blockers, test counts and sanitized evidence references.

## Local checks

Run from deck-export with FastAPI, httpx and pytest available.

```bash
PYTHONPATH=candidate python3 -B -m pytest -p no:cacheprovider -q tests
node --check candidate/solomonprime/web/command_deck/app.js
```

Private verification still needs a signed-in browser, a live disconnect and reconnect, phone consent removal, an isolated render with observed GPU counters, and a denied request that creates no job. Verify no duplicate effects on broker retry. Restore the prior private integration revision and disable the new callbacks to roll back.
