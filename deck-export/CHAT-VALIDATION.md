# SolomonPrime chat validation · #28 / #11 T01

The private dual bridge now exposes a bounded, read-only comparison through
`GET /validation/chat` with its existing local credential. The MCP credential
is denied. No request parameters select the user, revision, cases or job IDs.
No job is created, approved, resumed or retried. No route changes live state.
This check cannot establish independent review, grant authority or set P0.

## AGY integration

Bind `validation_source` when constructing `build_dual_bridge_app` in the
private service. Leave it unbound when no trusted reader is available.
The server must select the current authenticated validation run, check its
principal and project scope and match the observed running revision. Use
one closed snapshot of the complete post-reconnect event history and an
independent full broker turn index, including explicit empty lists for
negative controls. Never trust a model reply, upload, arbitrary client
JSON, GitHub comment or truncated recent-jobs list as this source. Return
None on missing, ambiguous or unauthenticated evidence. Keep the bridge
local to its one trusted controller. A multi-user UI must use its own
authenticated, project-scoped adapter and must never receive the bridge key.

The snapshot contract is ClosedRun in candidate/solomonprime/chat_validation.py.
Use a unique 32-character lowercase hex run ID, full 40-character revision,
UTC closure in epoch seconds (valid for 15 minutes), and opaque local keys.
The trace format is illustrated in tests/test_chat_validation.py. Index the
eight distinct turns by their authenticated origin. Preserve every event
of each monitored type, including repeats. Record a reconnect only after
checking the complete replay window. Do not invent events for missing data.

For each positive turn the comparison reads one job from the existing
broker. The normalized contract requires a completed health_check, integer
exit code zero, matching id and metadata (principal, conversation, turn,
case, run_id, revision), and result.health matching the observed return.
Check the private API schema before binding. Where necessary adapt trusted
records in private staging and preserve original values. Never manufacture
missing fields. A truthful degraded result can demonstrate delivery.

## Interpretation and rollback

- 200 OBSERVED means the eight traces agree with the supplied index and four
  broker reads. It does not prove who collected the evidence or that the
  health status itself is good. Independent #10 evidence remains required.
- 409 FAIL means contradictory evidence. 503 BLOCKED means missing or
  unavailable evidence. Inspect local records for details. Do not resubmit
  a chat request on an ambiguous outcome.
- The response contains only fixed case names, outcomes and reason codes.
  Preserve run identity, timestamps, digests and reviewer evidence privately.
- Remove the binding to block observation. Revert the review commit in
  staging to remove the endpoint. No state or schema migration is involved.

From deck-export with FastAPI and its test client dependencies available, run

    PYTHONPATH=candidate python3 -B -m unittest discover -s tests -p 'test_*validation*.py' -v

The suite uses synthetic turns, disposable tokens and a fake broker transport.
It cannot certify the deployed gateway or worker. Keep the local broker as
the only writer and #11 in shadow until independent acceptance.
