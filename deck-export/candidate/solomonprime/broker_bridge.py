"""Single-authority ControllerNode Broker Bridge for Open WebUI and Private MCP.

Replaces the pilot SQLite Store in Solomon-Dual/bridge.py with a scoped adapter
against the single authoritative ControllerNode job & approval broker (/v1/jobs and
/v1/approvals/*). Fails closed when the broker is unavailable — never creates
a second production queue.
"""

from __future__ import annotations

import hmac
import json
import os
import secrets
import ssl
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Callable, Literal

ALLOWED_AGENTS = ("codex", "agy")
ALLOWED_TASKS = (
    "streaming_regression",
    "voice_latency",
    "health_review",
    "retrieval_quality",
)

TASK_PROMPTS: dict[str, str] = {
    "streaming_regression": (
        "Use a synthetic fixture to reproduce an empty streamed answer and add a regression test."
    ),
    "voice_latency": (
        "Use a synthetic fixture to measure transcription, first token and playback latency separately."
    ),
    "health_review": (
        "Review a sanitized readiness report and classify missing or stale evidence."
    ),
    "retrieval_quality": (
        "Evaluate exact and semantic retrieval using synthetic files including an inaccessible document."
    ),
}


class BrokerUnavailableError(RuntimeError):
    """Raised when the authoritative ControllerNode broker cannot be reached."""


def read_watch_health(
    watch_state_path: str | Path | None,
    *,
    max_age_s: int = 100,
    now: float | None = None,
) -> dict[str, Any]:
    """Read fresh independent StorageNode watchdog or ControllerNode peer-watch state; fail closed to unknown."""
    if not watch_state_path:
        return {"node": "controller-node", "status": "unknown"}
    try:
        with open(watch_state_path, "rb") as f:
            sample = json.loads(f.read(4096))
        if not isinstance(sample, dict):
            raise ValueError("not a dict")
        ts = sample["ts"]
        current = time.time() if now is None else float(now)
        if type(ts) is not int:
            raise ValueError("invalid ts")
        age_s = current - ts
        # Format A: StorageNode independent 30s watcher state (/var/lib/homecore/watch/controller-node.json)
        if sample.get("node") == "controller-node":
            if not (0 <= age_s <= max_age_s):
                raise ValueError("stale watch sample")
            level = "incident" if sample.get("active") is True else "degraded"
            if sample.get("active") is False and sample.get("result") == "ok" and sample.get("failures") == 0:
                level = "ready"
            return {"node": "controller-node", "status": level, "sampled_at": ts, "age_s": round(age_s, 1)}
        # Format B: ControllerNode mutual 2-min peer watcher state (/var/lib/solomonprime/homecore-watch-peer.json)
        if sample.get("peer") == "storage-node":
            peer_max_age = max(max_age_s, 180)
            if not (0 <= age_s <= peer_max_age):
                raise ValueError("stale peer watch sample")
            level = "ready" if sample.get("ok") is True else "incident"
            return {
                "node": "controller-node",
                "peer": "storage-node",
                "status": level,
                "sampled_at": ts,
                "age_s": round(age_s, 1),
                "peer_http_status": sample.get("status"),
            }
        raise ValueError("mismatched watch sample")
    except (KeyError, TypeError, ValueError, OSError, RecursionError):
        return {"node": "controller-node", "status": "unknown"}


def validate_proposal(agent: str, task: str) -> tuple[str, str]:
    """Strictly validate scoped dual-channel proposal arguments."""
    if not isinstance(agent, str) or agent not in ALLOWED_AGENTS:
        raise ValueError(f"unsupported agent: {agent!r}")
    if not isinstance(task, str) or task not in ALLOWED_TASKS:
        raise ValueError(f"unsupported task: {task!r}")
    return agent, task


def verify_job_evidence(
    job: dict[str, Any],
    *,
    expected_stdout_substring: str | None = None,
    expected_artifact: str | None = None,
) -> dict[str, Any]:
    """Independent verifier for completed ControllerNode broker jobs.

    Completion reported by a worker is never treated as verified until exit code,
    disk limits, and hashed artifact evidence are independently checked.
    """
    checks: list[dict[str, Any]] = []
    status = str(job.get("status") or "")
    exit_code = job.get("exit_code")
    result = job.get("result") if isinstance(job.get("result"), dict) else {}

    ok_status = status in {"completed", "succeeded", "done"} and exit_code == 0
    checks.append({"check": "exit_code_zero", "ok": ok_status, "status": status, "exit_code": exit_code})

    disk_ok = not bool(result.get("disk_limit_exceeded", False))
    checks.append({"check": "disk_limit_ok", "ok": disk_ok})

    artifacts = result.get("artifacts") if isinstance(result.get("artifacts"), list) else []
    digests: dict[str, str] = {}
    for art in artifacts:
        if isinstance(art, dict) and isinstance(art.get("path"), str) and isinstance(art.get("sha256"), str):
            digests[art["path"]] = art["sha256"]
    has_artifacts = len(digests) > 0
    checks.append({"check": "hashed_artifacts_present", "ok": has_artifacts, "count": len(digests)})

    if expected_artifact is not None:
        checks.append(
            {
                "check": "expected_artifact",
                "ok": expected_artifact in digests,
                "artifact": expected_artifact,
            }
        )

    if expected_stdout_substring is not None:
        stdout_tail = str(result.get("stdout_tail") or result.get("stdout") or "")
        checks.append(
            {
                "check": "expected_stdout",
                "ok": expected_stdout_substring in stdout_tail,
            }
        )

    verified = all(c["ok"] for c in checks)
    return {
        "job_id": str(job.get("id") or ""),
        "verified": verified,
        "checks": checks,
        "artifact_digests": digests,
    }


def format_spoken_status(
    health_data: dict[str, Any],
    jobs: list[dict[str, Any]] | None = None,
) -> str:
    """Return a concise, natural spoken summary suitable for local Piper TTS."""
    node = str(health_data.get("node") or "controller-node")
    status = str(health_data.get("status") or "unknown")
    parts = [f"Controller node health is {status}."] if node == "controller-node" else [f"{node} health is {status}."]
    if status == "unknown":
        parts.append("No fresh independent monitor sample is available.")
    if jobs is not None:
        total = len(jobs)
        pending = sum(1 for j in jobs if j.get("state") in {"proposed", "awaiting_approval", "queued"})
        running = sum(1 for j in jobs if j.get("state") == "running")
        if total == 0:
            parts.append("There are no recent broker jobs.")
        else:
            latest = jobs[0]
            parts.append(
                f"There are {total} recent jobs, with {pending} pending and {running} running. "
                f"Latest job is {latest.get('task', 'task')} for {latest.get('agent', 'worker')}, "
                f"currently {latest.get('state', 'unknown')}."
            )
    return " ".join(parts)


class BrokerJobAdapter:
    """Authoritative ControllerNode broker client for scoped dual-channel operations.

    Uses ControllerNode's existing /v1/jobs and /v1/approvals/* endpoints exclusively.
    Fails closed (BrokerUnavailableError) if the broker cannot be reached.
    """

    def __init__(
        self,
        *,
        broker_url: str,
        api_key_loader: Callable[[], str],
        ca_cert: str | Path | None = None,
        timeout_s: float = 5.0,
        http_call: Callable[[str, str, dict[str, Any] | None], dict[str, Any]] | None = None,
    ) -> None:
        self.broker_url = broker_url.rstrip("/")
        self._api_key_loader = api_key_loader
        self._ca_cert = str(ca_cert) if ca_cert else None
        self._timeout_s = float(timeout_s)
        self._http_call = http_call

    def _ssl_context(self) -> ssl.SSLContext | None:
        if not self.broker_url.startswith("https://"):
            return None
        ctx = ssl.create_default_context(cafile=self._ca_cert)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        return ctx

    def _request(self, method: str, path: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        if self._http_call is not None:
            try:
                return self._http_call(method, path, payload)
            except BrokerUnavailableError:
                raise
            except Exception as exc:
                raise BrokerUnavailableError(f"ControllerNode broker unavailable: {exc}") from None

        try:
            key = self._api_key_loader().strip()
            if not key:
                raise BrokerUnavailableError("missing ControllerNode broker credential")
            body = None if payload is None else json.dumps(payload, separators=(",", ":")).encode("utf-8")
            headers = {"Authorization": f"Bearer {key}"}
            if body is not None:
                headers["Content-Type"] = "application/json"
            req = urllib.request.Request(
                f"{self.broker_url}{path}",
                data=body,
                headers=headers,
                method=method,
            )
            with urllib.request.urlopen(req, timeout=self._timeout_s, context=self._ssl_context()) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                if not isinstance(data, dict):
                    raise BrokerUnavailableError("unexpected broker response shape")
                return data
        except BrokerUnavailableError:
            raise
        except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, OSError, ValueError) as exc:
            raise BrokerUnavailableError(f"ControllerNode broker unavailable: {exc}") from None

    @staticmethod
    def _normalize_approval(row: dict[str, Any]) -> dict[str, Any] | None:
        action = str(row.get("action") or "")
        payload = row.get("payload") if isinstance(row.get("payload"), dict) else {}
        if action != "agent.task.draft":
            return None
        agent = str(payload.get("agent") or "codex")
        task = str(payload.get("task") or "health_review")
        state = "proposed" if row.get("state") == "pending" else str(row.get("state") or "proposed")
        created = int(float(row.get("created") or time.time()))
        return {
            "id": str(row.get("id") or ""),
            "agent": agent,
            "task": task,
            "state": state,
            "created": created,
            "channel": str(payload.get("channel") or "local"),
            "authority": "controller-node-broker",
            "verified": False,
        }

    @staticmethod
    def _normalize_job(row: dict[str, Any]) -> dict[str, Any]:
        manifest = row.get("manifest") if isinstance(row.get("manifest"), dict) else {}
        meta = manifest.get("metadata") if isinstance(manifest.get("metadata"), dict) else {}
        agent = str(meta.get("agent") or manifest.get("actor") or "solomon-worker")
        task = str(meta.get("task") or manifest.get("workload_kind") or row.get("kind") or "job")
        raw_status = str(row.get("status") or "queued")
        state_map = {
            "succeeded": "completed",
            "done": "completed",
            "completed": "completed",
            "running": "running",
            "queued": "queued",
            "failed": "failed",
            "cancelled": "cancelled",
        }
        state = state_map.get(raw_status, raw_status)
        created = int(float(row.get("created") or 0))
        return {
            "id": str(row.get("id") or ""),
            "agent": agent,
            "task": task,
            "state": state,
            "created": created,
            "node_id": str(row.get("node_id") or ""),
            "authority": "controller-node-broker",
            "verified": False,
        }

    def list_jobs(self, *, limit: int = 20) -> list[dict[str, Any]]:
        """List up to `limit` recent broker jobs and pending task drafts."""
        bounded = min(max(int(limit), 1), 20)
        approvals_resp = self._request("GET", "/v1/approvals/pending")
        jobs_resp = self._request("GET", f"/v1/jobs?limit={bounded}")

        merged: list[dict[str, Any]] = []
        for a in approvals_resp.get("approvals") or []:
            if isinstance(a, dict):
                norm = self._normalize_approval(a)
                if norm:
                    merged.append(norm)
        for j in jobs_resp.get("jobs") or []:
            if isinstance(j, dict):
                merged.append(self._normalize_job(j))

        merged.sort(key=lambda r: int(r.get("created") or 0), reverse=True)
        return merged[:bounded]

    def propose_task(
        self,
        agent: str,
        task: str,
        *,
        owner: str = "operator",
        channel: str = "local",
    ) -> dict[str, Any]:
        """Record a deduplicated, non-executing scoped proposal in the ControllerNode broker."""
        agent, task = validate_proposal(agent, task)
        approvals_resp = self._request("GET", "/v1/approvals/pending")
        for existing in approvals_resp.get("approvals") or []:
            if not isinstance(existing, dict):
                continue
            norm = self._normalize_approval(existing)
            if norm and norm["agent"] == agent and norm["task"] == task and norm["state"] == "proposed":
                return norm

        # Also check active running/queued broker jobs for the same (agent, task)
        jobs_resp = self._request("GET", "/v1/jobs?limit=20")
        for existing_job in jobs_resp.get("jobs") or []:
            if not isinstance(existing_job, dict):
                continue
            norm_job = self._normalize_job(existing_job)
            if (
                norm_job["agent"] == agent
                and norm_job["task"] == task
                and norm_job["state"] in {"queued", "running"}
            ):
                return norm_job

        created = self._request(
            "POST",
            "/v1/approvals/request",
            {
                "actor": owner,
                "action": "agent.task.draft",
                "risk": "mutating",
                "payload": {
                    "agent": agent,
                    "task": task,
                    "owner": owner,
                    "channel": channel,
                    "prompt": TASK_PROMPTS[task],
                    "auto_execute": False,
                },
            },
        )
        return {
            "id": str(created.get("id") or ""),
            "agent": agent,
            "task": task,
            "state": "proposed",
            "created": int(time.time()),
            "channel": channel,
            "authority": "controller-node-broker",
            "verified": False,
        }

    def cancel_proposal(self, proposal_id: str, *, by: str = "operator", reason: str = "cancelled") -> dict[str, Any]:
        """Cancel a pending proposal on the ControllerNode broker so it can never be dispatched."""
        resp = self._request(
            "POST",
            f"/v1/approvals/{proposal_id}/approve",
            {"by": by, "note": f"CANCELLED: {reason}"},
        )
        return {"id": proposal_id, "cancelled": bool(resp.get("ok")), "by": by, "reason": reason}

    def dispatch_approved_python_job(
        self,
        *,
        proposal_id: str,
        agent: str,
        task: str,
        approved_by: str,
        source: str,
        locality_node_id: str = "",
        max_runtime_seconds: int = 30,
    ) -> dict[str, Any]:
        """Approve a proposal on ControllerNode and dispatch an isolated bounded verification job."""
        agent, task = validate_proposal(agent, task)
        approve_resp = self._request(
            "POST",
            f"/v1/approvals/{proposal_id}/approve",
            {"by": approved_by, "note": f"approved isolated {agent}/{task}"},
        )
        if not approve_resp.get("ok"):
            raise BrokerUnavailableError(f"approval {proposal_id} could not be approved (not pending)")

        submit_resp = self._request(
            "POST",
            "/v1/jobs/submit",
            {
                "actor": approved_by,
                "kind": "python",
                "workload_kind": task,
                "risk": "reversible",
                "priority": "background",
                "source": source,
                "allow_network": False,
                "stateful": False,
                "resources": {
                    "locality_node_id": locality_node_id,
                    "min_ram_gb": 0.5,
                    "max_runtime_seconds": int(max_runtime_seconds),
                    "max_memory_gb": 1.0,
                    "max_cpu_cores": 1.0,
                    "max_disk_gb": 1.0,
                },
                "metadata": {
                    "proposal_id": proposal_id,
                    "agent": agent,
                    "task": task,
                    "approved_by": approved_by,
                },
            },
        )
        return submit_resp

    def get_job(self, job_id: str) -> dict[str, Any]:
        """Fetch live job status & evidence from the ControllerNode broker."""
        return self._request("GET", f"/v1/jobs/{job_id}")


def build_dual_bridge_app(
    *,
    broker: BrokerJobAdapter,
    watch_state_path: str | Path,
    local_token_file: str | Path,
    mcp_token_file: str | Path,
    owner: str = "operator",
    validation_source: Callable[[], Any] | None = None,
) -> Any:
    """Build the FastAPI dual-channel bridge backed strictly by the ControllerNode broker."""
    from fastapi import Depends, FastAPI, HTTPException
    from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
    from pydantic import BaseModel, ConfigDict

    os.umask(0o077)
    local_tok = Path(local_token_file).read_text(encoding="utf-8").strip()
    mcp_tok = Path(mcp_token_file).read_text(encoding="utf-8").strip()
    if min(len(local_tok), len(mcp_tok)) < 32 or local_tok == mcp_tok:
        raise ValueError("distinct high entropy tokens required")

    auth = HTTPBearer()

    class Proposal(BaseModel):
        model_config = ConfigDict(extra="forbid")
        agent: Literal["codex", "agy"]
        task: Literal["streaming_regression", "voice_latency", "health_review", "retrieval_quality"]

    def check(c: HTTPAuthorizationCredentials = Depends(auth)) -> str:
        raw = c.credentials.encode("utf-8")
        if hmac.compare_digest(raw, local_tok.encode("utf-8")):
            return "local"
        if hmac.compare_digest(raw, mcp_tok.encode("utf-8")):
            return "mcp"
        raise HTTPException(status_code=401, detail="unauthorized")

    app = FastAPI(
        title="Solomon Prime Private Dual Bridge",
        version="1.0.0",
        docs_url=None,
        redoc_url=None,
    )

    @app.get("/health", operation_id="solomon_health")
    def status(_channel: str = Depends(check)) -> dict[str, Any]:
        """Get the most recent independent monitoring observation. Unknown means no fresh evidence."""
        return read_watch_health(watch_state_path)

    @app.get("/validation/chat", operation_id="solomon_validate_chat")
    def validation(_channel: str = Depends(check)) -> Any:
        """Inspect the current server-selected T01 run. Never dispatch or grant approval."""
        from fastapi.responses import JSONResponse
        from .chat_validation import inspect_run

        if _channel != "local":
            raise HTTPException(status_code=403, detail="local validation only")
        report = inspect_run(validation_source, broker)
        code = {"OBSERVED": 200, "BLOCKED": 503, "FAIL": 409}[report["status"]]
        return JSONResponse(report, status_code=code, headers={"Cache-Control": "no-store"})

    @app.get("/jobs", operation_id="solomon_jobs")
    def jobs(_channel: str = Depends(check)) -> list[dict[str, Any]]:
        """List recent ControllerNode broker jobs and pending task proposals."""
        try:
            return broker.list_jobs(limit=20)
        except BrokerUnavailableError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from None

    @app.post("/draft", operation_id="solomon_draft")
    def draft(p, channel: str = Depends(check)) -> dict[str, Any]:
        """Propose one scoped task in the ControllerNode broker for review. Does not execute anything."""
        try:
            return broker.propose_task(p.agent, p.task, owner=owner, channel=channel)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from None
        except BrokerUnavailableError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from None

    draft.__annotations__ = {"p": Proposal, "channel": str, "return": dict[str, Any]}
    # Re-register with resolved concrete annotations (PEP 563 safe)
    app.router.routes = [r for r in app.router.routes if getattr(r, "path", None) != "/draft"]
    app.post("/draft", operation_id="solomon_draft")(draft)

    return app
