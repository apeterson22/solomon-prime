"""Single-host cooperative usage supervisor. One trusted adapter per worker."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import subprocess
import time
import uuid


def policy(sample, now, prior):
    try:
        observed = sample["observed"]
        windows = sample["windows"]
        if type(observed) not in (int, float) or not 0 <= now-observed <= 90:
            raise ValueError
        if sample["allowed"] is not True or not isinstance(windows, dict) or not windows:
            raise ValueError
        if set(prior.get("required", [])) - set(windows):
            raise ValueError
        until = prior.get("until", 0)
        blocked = False
        for window in windows.values():
            used, reset = window["used"], window["reset"]
            if type(used) not in (float, int) or not 0 <= used <= 100:
                raise ValueError
            if type(reset) != int or reset <= now:
                raise ValueError
            if used >= 98:
                until = max(until, reset)
                blocked = True
        if blocked:
            return "quota", until
        if observed < until or observed < prior.get("paused_at", 0):
            return "waiting", until
        return "ready", 0
    except (KeyError, TypeError, ValueError):
        return "unknown", prior.get("until", 0)


def advance(state, sample, now, invoke, save):
    reason, until = policy(sample, now, state)
    phase = state["phase"]
    if reason in ("ready", "quota"):
        state["required"] = sorted(sample["windows"])
    if reason != "ready":
        state["until"] = until
        if phase in ("running", "starting"):
            state.update(phase="saving", paused_at=now)
        save(state)
    if state["phase"] == "saving":
        # Retry the same operation ID until the worker has durably saved and stopped.
        if invoke("checkpoint", state["id"]) == "saved":
            state.update(phase="paused")
            save(state)
        return "checkpoint"
    if reason != "ready":
        return reason
    if phase in ("idle", "paused"):
        state.update(phase="starting", id=uuid.uuid4().hex)
        save(state)
    if state["phase"] == "starting":
        answer = invoke("dispatch", state["id"])
        if answer in ("running", "idle"):
            state.update(phase=answer)
            save(state)
        return "dispatch"
    answer = invoke("status", state["id"])
    if answer in ("review", "blocked", "done"):
        state.update(phase="idle")
        save(state)
    return answer if answer in ("review", "blocked", "done", "running") else "inspect"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("agent", choices=["codex", "agy", "copilot", "local"])
    parser.add_argument("adapter", type=Path)
    parser.add_argument("--watch", action="store_true")
    args = parser.parse_args()
    os.umask(0o077)
    folder = Path.home()/".local/state/solomon-queue"/args.agent
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = (folder/"lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    path = folder/"state.json"
    state = json.loads(path.read_text()) if path.exists() else {"phase":"idle"}
    adapter = str(args.adapter.resolve(strict=True))

    def save(value):
        temp = folder/"state.new"
        with temp.open("w") as out:
            json.dump(value, out)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temp, path)
        fd = os.open(folder, os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def invoke(action, token):
        return subprocess.check_output([adapter, args.agent, action, token],
            timeout=20, text=True, stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL).strip()

    while True:
        try:
            sample = json.loads(invoke("quota", "-"))
        except (OSError, subprocess.SubprocessError, ValueError):
            sample = None
        try:
            print(args.agent, advance(state, sample, int(time.time()), invoke, save),
                  state["phase"], flush=True)
        except (subprocess.SubprocessError, OSError):
            print("Adapter or state error. Inspect before continuing.", flush=True)
            raise SystemExit(1)
        if not args.watch:
            break
        time.sleep(30)


if __name__ == "__main__":
    main()
