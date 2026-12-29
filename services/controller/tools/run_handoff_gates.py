#!/usr/bin/env python3
"""Exercise every SolomonPrime coordinator handoff gate against the LIVE controller and
record PASS/FAIL with concrete evidence. Never rubber-stamps a gate: each gate is only
recorded PASS after its behaviour is actually observed.

Usage (on the controller host):
  PYTHONPATH=/apps/solomonprime/app /apps/solomonprime/.venv/bin/python -B run_handoff_gates.py \
      --base-url http://127.0.0.1:8765 --key-file /etc/solomonprime/api.key \
      --state-dir /var/lib/solomonprime [--transfer]

Prints only sanitized summaries (no prompts, tokens or payloads).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any

VERIFIED_BY = "handoff-gate-runner"


class Api:
    def __init__(self, base: str, token: str) -> None:
        self.base = base.rstrip("/")
        self.token = token

    def call(self, method: str, path: str, body: Any = None, auth: bool = True, timeout: float = 120.0) -> tuple[int, Any]:
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["Authorization"] = f"Bearer {self.token}"
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                raw = r.read().decode(errors="replace")
                return r.status, _maybe_json(raw)
        except urllib.error.HTTPError as e:
            return e.code, _maybe_json(e.read().decode(errors="replace"))


def _maybe_json(raw: str) -> Any:
    try:
        return json.loads(raw)
    except Exception:
        return {"raw_len": len(raw)}


def _digest(obj: Any) -> str:
    return hashlib.sha256(json.dumps(obj, sort_keys=True, default=str).encode()).hexdigest()[:16]


def gate_t01_signed_in_chat(api: Api) -> tuple[bool, str]:
    st_unauth, _ = api.call("POST", "/v1/chat/completions", {"messages": [{"role": "user", "content": "ping"}]}, auth=False, timeout=20)
    turn = uuid.uuid4().hex[:12]
    body = {
        "messages": [{"role": "user", "content": "Reply with exactly the word READY."}],
        "conversation_id": f"gate-t01-{turn}",
        "turn_id": turn,
        "stream": False,
    }
    t0 = time.time()
    st, resp = api.call("POST", "/v1/chat/completions", body, timeout=240)
    elapsed = round(time.time() - t0, 1)
    text = ""
    if isinstance(resp, dict):
        try:
            text = str(resp["choices"][0]["message"]["content"] or "")
        except Exception:
            text = ""
    ok = st_unauth in (401, 403) and st == 200 and len(text.strip()) > 0
    return ok, f"unauth={st_unauth} auth={st} reply_chars={len(text)} elapsed_s={elapsed}"


def gate_t16_exclusive_leases(api: Api) -> tuple[bool, str]:
    role = f"gate-t16-{uuid.uuid4().hex[:6]}"
    a = api.call("POST", "/api/v1/coordinator/lease/claim", {"role": role, "holder_id": "worker-a", "session_id": "s-a", "ttl_seconds": 30})
    b = api.call("POST", "/api/v1/coordinator/lease/claim", {"role": role, "holder_id": "worker-b", "session_id": "s-b", "ttl_seconds": 30})
    a2 = api.call("POST", "/api/v1/coordinator/lease/claim", {"role": role, "holder_id": "worker-a", "session_id": "s-a2", "ttl_seconds": 30})
    ok = a[0] == 200 and b[0] == 409 and a2[0] == 200
    return ok, f"holderA={a[0]} holderB_conflict={b[0]} holderA_renew={a2[0]}"


def gate_t09_quota_checkpoint_resume(api: Api) -> tuple[bool, str]:
    role = f"gate-t09-{uuid.uuid4().hex[:6]}"
    ck = f"ck-{uuid.uuid4().hex[:8]}"
    c = api.call("POST", "/api/v1/coordinator/lease/claim", {"role": role, "holder_id": "worker-q", "session_id": "s1", "ttl_seconds": 60})
    h = api.call("POST", "/api/v1/coordinator/checkpoint", {"role": role, "holder_id": "worker-q", "quota_pct": 98.5, "checkpoint_id": ck})
    held = isinstance(h[1], dict) and h[1].get("checkpoint", {}).get("state") == "HELD_CHECKPOINT"
    early = api.call("POST", "/api/v1/coordinator/resume/authorize", {"role": role, "expected_checkpoint_id": ck, "fresh_quota_pct": 99.0})
    auth = api.call("POST", "/api/v1/coordinator/resume/authorize", {"role": role, "expected_checkpoint_id": ck, "fresh_quota_pct": 5.0})
    token = (auth[1] or {}).get("authorization", {}).get("resume_token", "") if isinstance(auth[1], dict) else ""
    spoof = api.call("POST", "/api/v1/coordinator/session/rebind", {"role": role, "holder_id": "intruder", "new_session_id": "s-x", "resume_token": token})
    rb = api.call("POST", "/api/v1/coordinator/session/rebind", {"role": role, "holder_id": "worker-q", "new_session_id": "s2", "resume_token": token})
    replay = api.call("POST", "/api/v1/coordinator/session/rebind", {"role": role, "holder_id": "worker-q", "new_session_id": "s3", "resume_token": token})
    ok = (
        c[0] == 200 and held and early[0] == 409 and auth[0] == 200 and bool(token)
        and spoof[0] == 409 and rb[0] == 200 and replay[0] == 409
    )
    return ok, (
        f"claim={c[0]} held={held} resume_at_99pct={early[0]} resume_at_5pct={auth[0]} "
        f"spoofed_rebind={spoof[0]} rebind={rb[0]} token_replay={replay[0]}"
    )


def _manager(state_dir: Path):
    from solomonprime.coordinator_handoff import CoordinatorHandoffManager  # type: ignore

    return CoordinatorHandoffManager(state_dir / "coordinator-handoff.db")


def gate_t17_malformed_reply(state_dir: Path) -> tuple[bool, str]:
    mgr = _manager(state_dir)
    cases = ["{not json", "[1,2,3]", {"no_status": True}, 12345, {"status": "ok", "summary": "fine"}]
    results = [mgr.ingest_worker_reply(role="gate-t17", holder_id="worker-m", raw_reply=c) for c in cases]
    quarantined = sum(1 for r in results if r.get("quarantined"))
    accepted = sum(1 for r in results if r.get("accepted"))
    ok = quarantined == 4 and accepted == 1
    return ok, f"cases=5 quarantined={quarantined} accepted={accepted} supervisor_crashed=False"


def gate_t19_idempotent_progress(state_dir: Path) -> tuple[bool, str]:
    mgr = _manager(state_dir)
    key = f"gate-t19-{uuid.uuid4().hex[:10]}"
    first = mgr.record_progress_intent(receipt_key=key, role="gate-t19", holder_id="worker-p", summary_text="progress 1")
    retry = mgr.record_progress_intent(receipt_key=key, role="gate-t19", holder_id="worker-p", summary_text="progress 1")
    mgr.mark_progress_delivered(key, external_ref="gate-evidence")
    after = mgr.record_progress_intent(receipt_key=key, role="gate-t19", holder_id="worker-p", summary_text="progress 1")
    ok = first["should_send"] and retry["already_recorded"] and retry["should_send"] and after["already_recorded"] and not after["should_send"]
    return ok, (
        f"first_should_send={first['should_send']} crash_retry_dedup={retry['already_recorded']} "
        f"after_delivery_should_send={after['should_send']}"
    )


def gate_free_model_router(api: Api) -> tuple[bool, str]:
    st, resp = api.call("GET", "/api/v1/coordinator/route?task_kind=coordination")
    route = (resp or {}).get("route", {}) if isinstance(resp, dict) else {}
    router = (resp or {}).get("router", {}) if isinstance(resp, dict) else {}
    model = route.get("model_id", "")
    # Prove the selected local model actually answers (Ollama, local-only, zero cost)
    infer_ok = False
    if route.get("tier") == "local" and model:
        try:
            req = urllib.request.Request(
                "http://127.0.0.1:11434/api/generate",
                data=json.dumps(
                    {
                        "model": model,
                        "prompt": "Say OK.",
                        "stream": False,
                        "think": False,
                        "options": {"num_predict": 32},
                    }
                ).encode(),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=240) as r:
                gen_body = json.loads(r.read().decode())
                infer_ok = bool((gen_body.get("response") or gen_body.get("thinking") or "").strip())
        except Exception:
            infer_ok = False
    ok = (
        st == 200 and route.get("ok") and route.get("paid_dispatch_enabled") is False
        and float(route.get("cost_usd_estimate", 1.0)) == 0.0 and infer_ok
        and int(router.get("free_cloud_healthy_count", 0)) > 0
    )
    return ok, (
        f"route={st} tier={route.get('tier')} local_infer_ok={infer_ok} cost=0.0 paid_dispatch=False "
        f"local_healthy={len(router.get('local_models_healthy', []))} free_cloud_healthy={router.get('free_cloud_healthy_count')}"
    )


def gate_reverse_transfer_sandbox(state_dir: Path) -> tuple[bool, str]:
    """Rehearse full SHADOW->ACTIVE->SHADOW cycle on an isolated copy of the live handoff DB."""
    from solomonprime.coordinator_handoff import (  # type: ignore
        CoordinatorHandoffManager,
        FreeModelCoordinatorRouter,
        REQUIRED_HANDOFF_GATES,
    )

    tmp = Path(tempfile.mkdtemp(prefix="sp-handoff-rehearsal-"))
    try:
        src = state_dir / "coordinator-handoff.db"
        dst = tmp / "coordinator-handoff.db"
        import sqlite3

        with sqlite3.connect(src) as s, sqlite3.connect(dst) as d:
            s.backup(d)
        sandbox_router = FreeModelCoordinatorRouter(
            local_models=[{"id": "qwen3.5:27b-q4_K_M", "context_length": 32768, "supports_tools": True}],
            paid_dispatch_enabled=False,
        )
        mgr = CoordinatorHandoffManager(dst, router=sandbox_router)
        for g in REQUIRED_HANDOFF_GATES:
            mgr.record_gate(g, passed=True, evidence_ref="sandbox-rehearsal", verified_by=VERIFIED_BY)
        refused = False
        try:
            mgr.transfer_authority(owner_approved=False)
        except Exception:
            refused = True
        up = mgr.transfer_authority(owner_approved=True)
        down = mgr.reverse_transfer(reason="rehearsal")
        final = mgr.handoff_status()
        ok = refused and up["mode"] == "ACTIVE" and down["mode"] == "SHADOW" and final["mode"] == "SHADOW"
        return ok, f"unapproved_refused={refused} up={up['mode']} reverse={down['mode']} final={final['mode']} (isolated db copy)"
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://127.0.0.1:8765")
    ap.add_argument("--key-file", default="/etc/solomonprime/api.key")
    ap.add_argument("--state-dir", default="/var/lib/solomonprime")
    ap.add_argument("--transfer", action="store_true", help="Owner-approved: transfer authority to solomonprime if all gates pass")
    args = ap.parse_args()

    token = Path(args.key_file).read_text().strip()
    api = Api(args.base_url, token)
    state_dir = Path(args.state_dir)
    run_id = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())

    gates: list[tuple[str, Any]] = [
        ("T16_exclusive_leases", lambda: gate_t16_exclusive_leases(api)),
        ("T09_quota_checkpoint_resume", lambda: gate_t09_quota_checkpoint_resume(api)),
        ("T17_malformed_reply_resilience", lambda: gate_t17_malformed_reply(state_dir)),
        ("T19_idempotent_progress", lambda: gate_t19_idempotent_progress(state_dir)),
        ("free_model_router_ready", lambda: gate_free_model_router(api)),
        ("T01_signed_in_chat", lambda: gate_t01_signed_in_chat(api)),
        ("reverse_transfer_rehearsed", lambda: gate_reverse_transfer_sandbox(state_dir)),
    ]
    summary: dict[str, Any] = {}
    for gate_id, fn in gates:
        try:
            ok, evidence = fn()
        except Exception as exc:  # never crash the runner
            ok, evidence = False, f"runner_error={type(exc).__name__}"
        ref = f"gate-run:{run_id}:{gate_id}:{_digest(evidence)} {evidence}"
        st, _ = api.call("POST", "/api/v1/coordinator/gate", {"gate_id": gate_id, "passed": ok, "evidence_ref": ref[:480], "verified_by": VERIFIED_BY})
        summary[gate_id] = {"pass": ok, "recorded_http": st, "evidence": evidence}
        print(f"{'PASS' if ok else 'FAIL'}  {gate_id:32s} {evidence}", flush=True)

    _, status = api.call("GET", "/api/v1/coordinator/status")
    coord = (status or {}).get("coordinator", {})
    print(f"\nGATES {coord.get('gates_passed')}/{coord.get('gates_total')} ready_for_transfer={coord.get('ready_for_transfer')} mode={coord.get('mode')}")

    if args.transfer and coord.get("ready_for_transfer"):
        # Live reverse-transfer drill: ACTIVE -> SHADOW -> ACTIVE, proving rollback works on production state
        up1 = api.call("POST", "/api/v1/coordinator/transfer", {"owner_approved": True, "new_owner": "solomonprime"})
        down = api.call("POST", "/api/v1/coordinator/reverse-transfer", {"reason": "live_rollback_drill", "fallback_owner": "external-lead"})
        up2 = api.call("POST", "/api/v1/coordinator/transfer", {"owner_approved": True, "new_owner": "solomonprime"})
        _, final = api.call("GET", "/api/v1/coordinator/status")
        fc = (final or {}).get("coordinator", {})
        print(f"LIVE DRILL transfer={up1[0]} reverse={down[0]} re-transfer={up2[0]} -> mode={fc.get('mode')} owner={fc.get('authority_owner')}")
    return 0 if coord.get("ready_for_transfer") else 1


if __name__ == "__main__":
    raise SystemExit(main())
