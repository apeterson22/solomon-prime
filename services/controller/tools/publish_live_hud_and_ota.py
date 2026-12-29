#!/usr/bin/env python3
"""Publish SHA-256-verified Android OTA APKs and refresh Command Deck live-hud.json.

Bridges SolomonPrime's primary controller (:8765) Coordinator Handoff, Free-Model Router,
4D Spatial Compute Mesh, Device Knowledge Brain, and Mobile OTA Store into an atomic
sanitized JSON feed (`live-hud.json`) + `ota/` download directory for the Command Deck UI.
Zero secrets, tokens, or raw prompts are ever written to disk.
"""

from __future__ import annotations

import argparse
import json
import os
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from solomonprime.mobile_ota_distribution import MobileOtaStore


def _fetch_json(base_url: str, path: str, token: str, timeout: float = 6.0) -> dict[str, Any]:
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}{path}",
        headers={"Authorization": f"Bearer {token}", "Accept": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            data = json.loads(r.read().decode("utf-8", errors="replace"))
            return data if isinstance(data, dict) else {"data": data}
    except urllib.error.HTTPError as exc:
        return {"ok": False, "http_status": exc.code}
    except Exception as exc:
        return {"ok": False, "error": type(exc).__name__}


def build_live_hud_payload(
    *,
    controller_url: str,
    token: str,
    ota_store: MobileOtaStore,
) -> dict[str, Any]:
    coord_raw = _fetch_json(controller_url, "/api/v1/coordinator/status", token)
    route_raw = _fetch_json(controller_url, "/api/v1/coordinator/route?task_kind=coordination", token)
    scene_raw = _fetch_json(controller_url, "/api/v1/spatial/scene4d", token)
    health_raw = _fetch_json(controller_url, "/health", token="")
    ota_manifest = ota_store.read_manifest()

    coord = coord_raw.get("coordinator") if isinstance(coord_raw.get("coordinator"), dict) else {}
    route = route_raw.get("route") if isinstance(route_raw.get("route"), dict) else {}
    router_pool = route_raw.get("router") if isinstance(route_raw.get("router"), dict) else {}
    scene = scene_raw.get("scene") if isinstance(scene_raw.get("scene"), dict) else {}

    # Sanitize gates (strip long hashes if any, keep status + verified_by + concise evidence)
    clean_gates = [
        {
            "gate_id": g.get("gate_id"),
            "status": g.get("status"),
            "verified_by": g.get("verified_by"),
            "evidence_ref": str(g.get("evidence_ref") or "")[:180],
            "updated_at": g.get("updated_at"),
        }
        for g in (coord.get("gates") or [])
        if isinstance(g, dict)
    ]

    return {
        "ok": True,
        "generated_at_s": time.time(),
        "controller_health": {
            "status": health_raw.get("status", "unknown"),
            "role": health_raw.get("role", "controller"),
            "release": health_raw.get("release", ""),
        },
        "coordinator": {
            "mode": coord.get("mode", "UNKNOWN"),
            "authority_owner": coord.get("authority_owner", "unknown"),
            "ready_for_transfer": bool(coord.get("ready_for_transfer")),
            "gates_passed": int(coord.get("gates_passed", 0)),
            "gates_total": int(coord.get("gates_total", 7)),
            "missing_gates": list(coord.get("missing_gates") or []),
            "gates": clean_gates,
            "active_leases": list(coord.get("active_leases") or []),
            "quarantined_replies_total": int(coord.get("quarantined_replies_total", 0)),
            "providers": coord.get("providers") or router_pool,
            "selected_route": route,
        },
        "spatial_4d": {
            "zone": scene.get("zone", "House"),
            "stats": scene.get("stats") or {},
            "walls": list(scene.get("walls") or []),
            "objects": list(scene.get("objects") or []),
            "motion_tracks": list(scene.get("motion_tracks") or []),
            "compute_cluster": scene.get("compute_cluster") or {},
        },
        "mobile_ota": ota_manifest,
    }


def write_atomic_json(target: Path, doc: dict[str, Any]) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp = target.parent / f".{target.name}.tmp"
    tmp.write_text(json.dumps(doc, separators=(",", ":"), sort_keys=True), encoding="utf-8")
    os.chmod(tmp, 0o600)
    os.replace(tmp, target)


def sync_static_ota_links(ota_store: MobileOtaStore, deck_static_dir: Path) -> None:
    import shutil

    web_ota = deck_static_dir / "ota"
    web_ota.mkdir(parents=True, exist_ok=True)
    manifest = ota_store.read_manifest()
    # Starlette StaticFiles sets follow_symlink=False by default; copy verified APKs inside static_dir
    browser_manifest = json.loads(json.dumps(manifest))
    for flavor, entry in (browser_manifest.get("flavors") or {}).items():
        src_apk = ota_store.ota_dir / f"solomonprime-{flavor}.apk"
        dst_apk = web_ota / f"solomonprime-{flavor}.apk"
        if src_apk.is_file():
            if dst_apk.is_symlink():
                dst_apk.unlink(missing_ok=True)
            need_copy = (not dst_apk.is_file()) or (dst_apk.stat().st_size != src_apk.stat().st_size)
            if need_copy:
                tmp_apk = web_ota / f".solomonprime-{flavor}.apk.tmp"
                shutil.copyfile(src_apk, tmp_apk)
                os.chmod(tmp_apk, 0o600)
                os.replace(tmp_apk, dst_apk)
            entry["deck_download_href"] = f"ota/solomonprime-{flavor}.apk"
    write_atomic_json(web_ota / "manifest.json", browser_manifest)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--controller-url", default="http://127.0.0.1:8765")
    ap.add_argument("--key-file", default="/etc/solomonprime/api.key")
    ap.add_argument("--state-dir", default="/var/lib/solomonprime")
    ap.add_argument("--deck-static-dir", default="/apps/solomonprime/app/solomonprime/web/command_deck")
    ap.add_argument("--publish-standard-apk", default="")
    ap.add_argument("--publish-rooted-apk", default="")
    ap.add_argument("--version-name", default="2026.12.29")
    ap.add_argument("--version-code", type=int, default=202612291)
    ap.add_argument("--git-sha", default="")
    ap.add_argument("--release-notes", default="Dark Knight 4D Sonar Matrix + Wireless OTA Updater")
    ap.add_argument("--watch-seconds", type=float, default=0.0, help="If >0, continuously refresh live-hud.json")
    args = ap.parse_args()

    ota_store = MobileOtaStore(Path(args.state_dir) / "ota")
    deck_dir = Path(args.deck_static_dir)

    if args.publish_standard_apk:
        e = ota_store.publish_apk(
            flavor="standardRemote",
            source_apk=args.publish_standard_apk,
            version_name=args.version_name,
            version_code=args.version_code,
            git_sha=args.git_sha,
            release_notes=args.release_notes,
        )
        print(f"PUBLISHED standardRemote: v{e['version_name']} (#{e['version_code']}) sha256={e['sha256'][:12]} size={e['size_bytes']}")

    if args.publish_rooted_apk:
        e = ota_store.publish_apk(
            flavor="rootedEdge",
            source_apk=args.publish_rooted_apk,
            version_name=args.version_name,
            version_code=args.version_code,
            git_sha=args.git_sha,
            release_notes=args.release_notes,
        )
        print(f"PUBLISHED rootedEdge: v{e['version_name']} (#{e['version_code']}) sha256={e['sha256'][:12]} size={e['size_bytes']}")

    if deck_dir.is_dir():
        sync_static_ota_links(ota_store, deck_dir)

    token = Path(args.key_file).read_text(encoding="utf-8").strip() if Path(args.key_file).is_file() else ""

    while True:
        payload = build_live_hud_payload(
            controller_url=args.controller_url,
            token=token,
            ota_store=ota_store,
        )
        if deck_dir.is_dir():
            write_atomic_json(deck_dir / "live-hud.json", payload)
        if args.watch_seconds <= 0:
            coord = payload["coordinator"]
            sp = payload["spatial_4d"]["stats"]
            print(
                f"LIVE_HUD_OK mode={coord['mode']} owner={coord['authority_owner']} "
                f"gates={coord['gates_passed']}/{coord['gates_total']} "
                f"objects={sp.get('objects_total', 0)} walls={sp.get('walls_total', 0)} "
                f"ota={payload['mobile_ota'].get('published_count', 0)}"
            )
            break
        time.sleep(max(2.0, args.watch_seconds))

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
