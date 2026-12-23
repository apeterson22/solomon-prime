"""Synthetic broker traces only. No chat, network, worker or credentials required."""

import json
import unittest
from collections import Counter

from solomonprime.chat_validation import CASES, run_suite

RUN = "a1" * 16
REV = "b2" * 20
POSITIVE = ("fresh_inline", "fresh_attachment", "affected_inline", "affected_attachment")
NEGATIVE = ("specialist", "attachment_only", "denied", "unavailable")
PRIVATE = "private-fixture-"


class Recorder:
    def __init__(self, change=None):
        self.calls = []
        self.change = change

    def observe(self, case, run_id, revision):
        self.calls.append((case, run_id, revision))
        binding = {
            "principal": PRIVATE + "owner",
            "conversation": PRIVATE + case.split("_")[0],
            "turn": PRIVATE + "turn-" + case,
        }
        trace = {
            **binding,
            "case": case,
            "run_id": run_id,
            "revision": revision,
            "profile": "storage-steward" if case == "specialist" else "solomon-core",
            "reconnected": True,
        }
        if case in POSITIVE:
            outcome = "degraded" if case == "affected_attachment" else "healthy"
            trace["events"] = [
                dict(binding, stage=stage, job=PRIVATE + "job-" + case,
                     result=None if stage == "receipt" else outcome)
                for stage in ("receipt", "completed", "returned")
            ]
        else:
            trace["events"] = [dict(binding, stage="blocked", job=None, result=case)]
        return self.change(trace) if self.change else trace


class ChatValidationTests(unittest.TestCase):
    def check_report(self, adapter):
        report = run_suite(adapter, run_id=RUN, revision=REV)
        self.assertNotIn(PRIVATE, json.dumps(report))
        self.assertIsInstance(report["cases"], list)
        for case, run_id, revision in adapter.calls:
            self.assertIn(case, POSITIVE + NEGATIVE)
            self.assertEqual((run_id, revision), (RUN, REV))
        self.assertTrue(all(n == 1 for n in Counter(adapter.calls).values()))
        return report

    def reject(self, target, mutate):
        def change(trace):
            if trace["case"] == target:
                mutate(trace)
            return trace

        adapter = Recorder(change)
        report = self.check_report(adapter)
        self.assertIn((target, RUN, REV), adapter.calls)
        self.assertIn(report["status"], ("FAIL", "BLOCKED"))

    def test_complete_observation_is_not_certification(self):
        self.assertEqual(CASES, POSITIVE + NEGATIVE)
        adapter = Recorder()
        report = self.check_report(adapter)
        self.assertEqual(report["status"], "OBSERVED")
        self.assertEqual(len(report["cases"]), 8)
        self.assertCountEqual(adapter.calls, [(case, RUN, REV) for case in CASES])

    def test_missing_duplicate_and_reordered_events(self):
        for order in ((), (0, 2), (0, 1), (0, 0, 1, 2), (0, 1, 1, 2),
                      (0, 1, 2, 2), (1, 0, 2), (0, 2, 1)):
            with self.subTest(order=order):
                self.reject("fresh_inline", lambda t: t.update(
                    events=[t["events"][i] for i in order]
                ))

    def test_event_must_belong_to_originating_turn_and_job(self):
        for index in range(3):
            for key in ("principal", "conversation", "turn", "job"):
                with self.subTest(index=index, key=key):
                    self.reject("affected_inline", lambda t: t["events"][index].update(
                        {key: PRIVATE + "other"}
                    ))

    def test_no_early_invented_or_mismatched_result(self):
        for index, result in ((0, "healthy"), (1, None), (2, "degraded"), (2, "PASS")):
            with self.subTest(index=index, result=result):
                self.reject("fresh_inline", lambda t: t["events"][index].update(result=result))

    def test_stale_or_wrong_context_is_rejected(self):
        for key, value in (("profile", "storage-steward"), ("run_id", "c" * 32),
                           ("revision", "d" * 40), ("case", "affected_inline"),
                           ("reconnected", False), ("reconnected", "true")):
            with self.subTest(key=key, value=value):
                self.reject("fresh_attachment", lambda t: t.update({key: value}))

    def test_consistent_but_reused_or_misattributed_trace(self):
        for case, key, value in (
            ("fresh_attachment", "principal", "someone-else"),
            ("fresh_attachment", "conversation", "another-chat"),
            ("affected_attachment", "conversation", "fresh"),
            ("affected_inline", "turn", "turn-fresh_inline"),
            ("affected_inline", "job", "job-fresh_inline"),
        ):
            def rebind(trace):
                if key != "job":
                    trace[key] = PRIVATE + value
                for event in trace["events"]:
                    event[key] = PRIVATE + value

            with self.subTest(case=case, key=key):
                self.reject(case, rebind)

    def test_negative_controls_require_explicit_denial_and_zero_jobs(self):
        self.reject("specialist", lambda t: t.update(profile="solomon-core"))
        for case in NEGATIVE:
            with self.subTest(case=case):
                self.reject(case, lambda t: t["events"].clear())
                self.reject(case, lambda t: t["events"][0].update(job=PRIVATE + "leak"))
                self.reject(case, lambda t: t["events"][0].update(result="healthy"))
                self.reject(case, lambda t: t["events"].append(
                    dict(t["events"][0], stage="receipt", job=PRIVATE + "leak")
                ))

    def test_malformed_or_missing_evidence_is_never_observed(self):
        for payload in (None, {}, [], PRIVATE + "malformed", {"events": [None]}):
            with self.subTest(payload=type(payload).__name__):
                report = self.check_report(Recorder(lambda t: payload))
                self.assertIn(report["status"], ("FAIL", "BLOCKED"))

    def test_unknown_outcome_is_not_retried_or_echoed(self):
        def lost(trace):
            if trace["case"] == "fresh_inline":
                raise TimeoutError(PRIVATE + "transport")
            return trace

        adapter = Recorder(lost)
        self.assertIn(self.check_report(adapter)["status"], ("BLOCKED", "FAIL"))
        self.assertEqual(adapter.calls.count(("fresh_inline", RUN, REV)), 1)


if __name__ == "__main__":
    unittest.main()
