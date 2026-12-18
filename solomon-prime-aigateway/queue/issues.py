"""Single coordinator, private local assignments, fixed public progress events."""
import argparse
import fcntl
import json
import os
from pathlib import Path
from board import gh, BASE, OWNER, REPO

AGENTS = ("agy", "codex", "copilot", "local")
TRANSITIONS = {
    "ready": ("working",),
    "working": ("paused","blocked","review"),
    "paused": ("working","blocked"),
    "blocked": ("working",),
    "review": (),
}


def choose(assignments, progress, agent, is_open):
    owned = [n for n, owner in assignments.items() if owner == agent]
    for phase in ("working","paused","ready"):
        for number in owned:
            if progress.get(number,"ready") == phase and is_open(number):
                return number
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("agent", choices=AGENTS)
    parser.add_argument("action", choices=["claim","paused","blocked","review","retry"])
    parser.add_argument("number", nargs="?", type=int)
    args = parser.parse_args()
    os.umask(0o077)
    root = Path.home()/".local/state/solomon-queue"
    assignments = json.loads((root/"approved.json").read_text())
    if not isinstance(assignments,dict) or any(
        not n.isdecimal() or str(int(n))!=n or int(n)<1 or a not in AGENTS
        for n,a in assignments.items()):
        raise ValueError("Invalid assignments")
    lock = (root/"queue.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX)
    path = root/"progress.json"
    progress = json.loads(path.read_text()) if path.exists() else {}
    def is_open(n):
        data = json.loads(gh("issue","view",n,"-R",OWNER+"/"+REPO,"--json","url,state"))
        return data["url"] == BASE+"/issues/"+n and data["state"] == "OPEN"

    if args.action == "claim":
        n = choose(assignments,progress,args.agent,is_open)
        if n is None:
            print("idle")
            return
        if progress.get(n) == "working":
            print(n)
            return
        action = "working"
    else:
        n = str(args.number)
        if assignments.get(n) != args.agent or not is_open(n):
            raise SystemExit("No approved open assignment")
        action = args.action
        if action == "retry":
            if progress.get(n) != "blocked" or choose(assignments,progress,args.agent,is_open):
                raise SystemExit("Retry requires a blocked issue and no other available work")
            action = "working"
    if action not in TRANSITIONS[progress.get(n,"ready")]:
        raise SystemExit("Invalid transition")
    gh("issue","comment",n,"-R",OWNER+"/"+REPO,"--body",
       f"Engineering queue update — {args.agent} — {action}.")
    progress[n] = action
    temp = root/"progress.new"
    temp.write_text(json.dumps(progress))
    os.replace(temp,path)
    print(n)


if __name__ == "__main__":
    main()
