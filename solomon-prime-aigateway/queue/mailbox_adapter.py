#!/usr/bin/env python3
"""Local cooperative worker mailbox. Run under a trusted service account."""
import json
import os
from pathlib import Path
import sys


def exchange(folder, action, token):
    request = folder/"request.json"
    if action in ("dispatch","checkpoint"):
        temp = folder/"request.tmp"
        temp.write_text(json.dumps(dict(action=action, id=token)))
        os.replace(temp, request)
    reply = folder/"reply.json"
    if reply.exists():
        record = json.loads(reply.read_text())
        if record["id"] == token:
            return record["phase"]
    return "pending"


if __name__ == "__main__":
    os.umask(0o077)
    agent, action, token = sys.argv[1:]
    folder = Path.home()/".local/state/solomon-queue"/agent
    if action == "quota":
        if agent == "codex":
            from codex_usage import read
            print(json.dumps(read()))
        else:
            print((folder/"quota.json").read_text())
    else:
        print(exchange(folder, action, token))
