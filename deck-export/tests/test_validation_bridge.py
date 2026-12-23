"""Exercise the real private bridge with a synthetic read-only broker transport."""

import os
import tempfile
import time
import unittest
from dataclasses import replace
from pathlib import Path

from fastapi.testclient import TestClient
from solomonprime.broker_bridge import BrokerJobAdapter, build_dual_bridge_app
from solomonprime.chat_validation import ClosedRun, inspect_run
from test_chat_validation import CASES, POSITIVE, PRIVATE, REV, RUN, Recorder


class BridgeTests(unittest.TestCase):
    def setUp(self):
        traces = {c: Recorder().observe(c, RUN, REV) for c in CASES}
        jobs = {t["turn"]: [t["events"][0]["job"]] if c in POSITIVE else []
                for c, t in traces.items()}
        self.run_data = ClosedRun(RUN, REV, PRIVATE + "owner", PRIVATE + "fresh",
                                  PRIVATE + "affected", int(time.time()), traces, jobs)
        self.requests = []
        self.mutate = lambda job: job
        self.broker = BrokerJobAdapter(broker_url="https://example.invalid",
                                       api_key_loader=lambda: "", http_call=self.read)

    def read(self, method, path, payload):
        self.requests.append((method, path, payload))
        job = path.removeprefix("/v1/jobs/")
        t = self.run_data.traces[job.removeprefix(PRIVATE + "job-")]
        return self.mutate({
            "id": job, "status": "completed", "exit_code": 0, "workload_kind": "health_check",
            "metadata": {k: t[k] for k in ("principal", "conversation", "turn", "run_id", "case", "revision")},
            "result": {"health": t["events"][1]["result"]},
        })

    def inspect(self):
        return inspect_run(lambda: self.run_data, self.broker)["status"]

    def test_closed_run_and_current_revision(self):
        self.assertEqual(self.inspect(), "OBSERVED")
        self.assertEqual(self.requests, [("GET", "/v1/jobs/" + PRIVATE + "job-" + c, None)
                                         for c in POSITIVE])

    def test_stale_incomplete_or_missing(self):
        for timestamp in (time.time() - 1200, time.time() + 100):
            self.run_data = replace(self.run_data, closed_at=int(timestamp))
            self.assertEqual(self.inspect(), "BLOCKED")
        self.run_data = replace(self.run_data, closed_at=int(time.time()), traces={})
        self.assertEqual(self.inspect(), "BLOCKED")
        self.assertEqual(inspect_run(None, self.broker)["status"], "BLOCKED")
        self.assertFalse(self.requests)

    def test_bad_broker_records(self):
        for field, value in (("id", "other"), ("status", "queued"), ("exit_code", False),
                             ("workload_kind", "other"), ("result", {"health": "unknown"}),
                             ("metadata", {})):
            self.mutate = lambda j: dict(j, **{field: value})
            self.assertEqual(self.inspect(), "FAIL", field)
        for key in ("revision", "run_id", "principal", "turn", "case", "conversation"):
            self.mutate = lambda j: dict(j, metadata=dict(j["metadata"], **{key: "other"}))
            self.assertEqual(self.inspect(), "FAIL", key)

    def test_denied_turn_must_have_zero_jobs_in_broker(self):
        self.run_data.jobs_by_turn[PRIVATE + "turn-specialist"] = ["unexpected"]
        self.assertEqual(self.inspect(), "FAIL")

    def test_no_path_input_or_retry(self):
        self.run_data.jobs_by_turn[PRIVATE + "turn-fresh_inline"] = ["../unexpected"]
        self.assertEqual(self.inspect(), "FAIL")
        self.assertEqual(len(self.requests), 3)
        self.assertFalse(any("unexpected" in p for _, p, _ in self.requests))

    def test_unavailable_broker(self):
        def lost(job):
            raise TimeoutError(PRIVATE)
        self.mutate = lost
        self.assertEqual(self.inspect(), "BLOCKED")
        self.assertEqual(len(self.requests), 4)

    def test_local_only_no_response_leak_or_cache(self):
        with tempfile.TemporaryDirectory() as root:
            local, remote = Path(root, "local"), Path(root, "remote")
            local.write_text("a" * 40)
            remote.write_text("b" * 40)
            old_mask = os.umask(0o077)
            try:
                app = build_dual_bridge_app(broker=self.broker, watch_state_path=root,
                                            local_token_file=local, mcp_token_file=remote,
                                            validation_source=lambda: self.run_data)
            finally:
                os.umask(old_mask)
            with TestClient(app) as client:
                def fetch(token):
                    response = client.get("/validation/chat", headers={"Authorization": "Bearer " + token})
                    self.assertNotIn(PRIVATE, response.text)
                    return response
                self.assertEqual(fetch("bad").status_code, 401)
                self.assertEqual(fetch(remote.read_text()).status_code, 403)
                self.assertFalse(self.requests)
                response = fetch(local.read_text())
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.headers["cache-control"], "no-store")
                self.assertTrue(response.json()["independent_review_required"])
                self.mutate = lambda j: dict(j, exit_code=1)
                self.assertEqual(fetch(local.read_text()).status_code, 409)
                self.run_data = None
                self.assertEqual(fetch(local.read_text()).status_code, 503)
                self.assertEqual(client.post("/validation/chat").status_code, 405)
