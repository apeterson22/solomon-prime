# SolomonPrime engineering queue

Pilot for one trusted Linux coordinator, Python 3.10+ and authenticated GitHub CLI. Run from this directory. No agent starts automatically. No shell commands come from GitHub. Never publish private checkpoints, environment details, quota data or logs.

## Board and manual issue tracking

Run python3 -B -m unittest -v first. Use gh auth status and ensure the owner account can manage Projects. Run python3 board.py to inspect the selection and python3 board.py --apply to link and populate it. Default scope is issues 8 through 13. Pass the full list of approved issue numbers for subsequent additions. Use one writer. Review any existing linked project before applying. The script adds items and leaves custom fields intact. A project with restricted visibility may be invisible to other accounts.

Create ~/.local/state/solomon-queue with mode 0700 and a private approved.json file containing reviewed assignments. Example

    {"8":"agy","9":"codex","10":"copilot","11":"agy","12":"codex","13":"copilot"}

Keep the file outside worker write access in production. Freeze assignments during a run. Run one worker per role. Use python3 issues.py codex claim before work, then python3 issues.py codex paused 9, blocked 9 or review 9 as appropriate. Repeat claim after saving or after sending work for review. A blocked item needs explicit retry when no other work is available. Claims resume existing work first. Progress events are public comments. A crash between posting and saving can duplicate a comment. Reconcile manually after a crash. Only reviewers close issues. Do not run two coordinators against the same list.

## Worker integration

The guard is a cooperative controller. It cannot control arbitrary interactive terminals. Connect a trusted worker to the private mailbox and validate with disposable work before using --watch. Run chmod +x mailbox_adapter.py after checkout. Example invocation

    python3 guard.py codex ./mailbox_adapter.py --watch

Each role gets a directory under ~/.local/state/solomon-queue. Poll request.json. Deduplicate on (id, action) across restarts. Write reply.json atomically with matching id and phase. For dispatch, recheck live quota, approval, issue and ownership, claim, restore the last checkpoint and reply running or idle. Return review, blocked or done only after updating issue state. For checkpoint, stop taking work, finish the current safe unit, save commit, test status and next step privately, pause the issue, stop the worker and acknowledge saved. A checkpoint supersedes dispatch even if startup was interrupted. Pause on loss of supervisor heartbeat using an independent worker timeout. Never execute unreviewed issue content or grant worker access to controller credentials.

The Codex reader requires a compatible app-server and affirmative ordinaryUsageAllowed. Other roles require trusted collectors to atomically refresh quota.json with epoch seconds, explicit permission and every applicable window. Example shape with expired sample data

    {"observed":100,"allowed":true,"windows":{"primary":{"used":98,"reset":200}}}

Missing data holds dispatch. Never fabricate telemetry or use context occupancy as account quota. The guard polls every 30 seconds. An in-flight request can exceed the threshold. Use per-request checks and a provider spending cap. A file request alone cannot stop an uncooperative worker. Monitor controller exit and pending acknowledgments externally. No paid fallback or account switching.

## Migration

Start SolomonPrime as a read-only shadow. Compare local planning and test results on reviewed tasks. Stop the old writer before migrating state and leases. Validate one isolated build, rollback and checkpoint recovery before expanding. Keep production, training data access and model promotion separately controlled.
