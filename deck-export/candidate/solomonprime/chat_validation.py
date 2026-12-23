"""Read-only T01 comparison. No queue, worker launch, approvals or release verdict."""

from __future__ import annotations

import re
import time
from dataclasses import dataclass
from typing import Any, Callable

POSITIVE = ("fresh_inline", "fresh_attachment", "affected_inline", "affected_attachment")
CASES = POSITIVE + ("specialist", "attachment_only", "denied", "unavailable")
BINDING = ("principal", "conversation", "turn")


def _token(value: Any) -> bool:
    return type(value) is str and 0 < len(value) <= 256 and value.isprintable() and value.strip() == value


def _valid_run(run_id: str, revision: str) -> bool:
    return bool(type(run_id) is str and re.fullmatch("[0-9a-f]{32}", run_id)
                and type(revision) is str and re.fullmatch("[0-9a-f]{40}", revision))


def _check(t, case, run_id, revision, seen):
    if type(t) is not dict or any(not _token(t.get(k)) for k in BINDING):
        return "binding"
    if (t.get("case"), t.get("run_id"), t.get("revision")) != (case, run_id, revision):
        return "scope"
    expected = "storage-steward" if case == "specialist" else "solomon-core"
    if t.get("profile") != expected or t.get("reconnected") is not True:
        return "profile_or_reconnect"
    if seen.setdefault("principal", t["principal"]) != t["principal"] or t["turn"] in seen["turns"]:
        return "origin"
    seen["turns"].add(t["turn"])
    events = t.get("events")
    positive = case in POSITIVE
    stages = ("receipt", "completed", "returned") if positive else ("blocked",)
    if type(events) is not list or len(events) != len(stages):
        return "count"
    for event, stage in zip(events, stages):
        if type(event) is not dict or event.get("stage") != stage or not {"result", "job"} <= event.keys():
            return "stage"
        if any(event.get(k) != t[k] for k in BINDING):
            return "correlation"
    job = events[0]["job"]
    if not positive:
        return None if job is None and events[0]["result"] == case else "denial"
    group = case.split("_")[0]
    chat = t["conversation"]
    if seen.setdefault(group, chat) != chat or seen.get("fresh") == seen.get("affected"):
        return "conversation"
    if not _token(job) or job in seen["jobs"] or any(e["job"] != job for e in events):
        return "job"
    seen["jobs"].add(job)
    result = events[1]["result"]
    if events[0]["result"] is not None or result not in ("healthy", "degraded") or events[2]["result"] != result:
        return "result"
    return None


class _Mismatch(Exception):
    """Fixed diagnostic from the local comparison only."""


def run_suite(adapter, *, run_id: str, revision: str) -> dict:
    """Observe a closed run once per case. Never echo input fields or adapter errors."""
    seen = {"turns": set(), "jobs": set()}
    rows = []
    valid = _valid_run(run_id, revision)
    for case in CASES:
        status, reason = "BLOCKED", "missing_source"
        if valid and adapter is not None:
            try:
                trace = adapter.observe(case, run_id, revision)
                if trace is not None:
                    reason = _check(trace, case, run_id, revision, seen)
                    status = "FAIL" if reason else "OBSERVED"
            except _Mismatch:
                status, reason = "FAIL", "broker_or_origin"
            except Exception:
                reason = "source_error"
        rows.append({"case": case, "status": status, "reason": reason})
    states = {row["status"] for row in rows}
    overall = "FAIL" if "FAIL" in states else "BLOCKED" if "BLOCKED" in states else "OBSERVED"
    return {"status": overall, "cases": rows, "independent_review_required": True}


@dataclass(frozen=True)
class ClosedRun:
    """Server-selected, authenticated snapshot. Never populate from request parameters."""
    run_id: str
    revision: str
    principal: str
    fresh: str
    affected: str
    closed_at: int
    traces: dict
    # Complete broker index for this run, including rejected-control turns.
    jobs_by_turn: dict


def inspect_run(source: Callable[[], ClosedRun] | None, broker) -> dict:
    """Join trusted chat observations to the broker's read-only job records."""
    try:
        run = source() if source else None
        if (not isinstance(run, ClosedRun) or not _valid_run(run.run_id, run.revision)
                or not all(_token(x) for x in (run.principal, run.fresh, run.affected))
                or run.fresh == run.affected or type(run.closed_at) is not int
                or not 0 <= time.time() - run.closed_at <= 900
                or type(run.traces) is not dict or set(run.traces) != set(CASES)
                or type(run.jobs_by_turn) is not dict or len(run.jobs_by_turn) != len(CASES)):
            return run_suite(None, run_id="", revision="")
    except Exception:
        return run_suite(None, run_id="", revision="")

    looked_up = set()

    class Reader:
        def observe(self, case, run_id, revision):
            t = run.traces[case]
            if type(t) is not dict or t.get("principal") != run.principal or not _token(t.get("turn")):
                raise _Mismatch
            jobs = run.jobs_by_turn.get(t["turn"])
            if case not in POSITIVE:
                if jobs != []:
                    raise _Mismatch
                return t
            conversation = run.fresh if case.startswith("fresh_") else run.affected
            if (t.get("conversation") != conversation or type(jobs) is not list or len(jobs) != 1
                    or type(jobs[0]) is not str or not re.fullmatch("[a-zA-Z0-9_-]{1,128}", jobs[0])):
                raise _Mismatch
            if _check(t, case, run_id, revision, {"turns": set(), "jobs": set()}):
                raise _Mismatch
            if t["events"][0]["job"] != jobs[0] or jobs[0] in looked_up:
                raise _Mismatch
            looked_up.add(jobs[0])
            job = broker.get_job(jobs[0])
            if job is None:
                return None
            expected = {k: t[k] for k in (*BINDING, "run_id", "revision", "case")}
            if (type(job) is not dict or job.get("id") != jobs[0] or job.get("status") != "completed"
                    or job.get("workload_kind") != "health_check" or type(job.get("exit_code")) is not int
                    or job["exit_code"] != 0 or type(job.get("metadata")) is not dict
                    or any(job["metadata"].get(k) != v for k, v in expected.items())
                    or type(job.get("result")) is not dict
                    or job["result"].get("health") != t["events"][1]["result"]):
                raise _Mismatch
            return t

    report = run_suite(Reader(), run_id=run.run_id, revision=run.revision)
    if not 0 <= time.time() - run.closed_at <= 900:
        return run_suite(None, run_id="", revision="")
    return report
