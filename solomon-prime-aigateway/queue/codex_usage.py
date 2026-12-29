"""Read account quota through Codex app-server. Parent must enforce a timeout."""
import json
import subprocess
import time


def normalize(data):
    windows = {}
    buckets = data.get("rateLimitsByLimitId") or {"default": data["rateLimits"]}
    allowed = data.get("ordinaryUsageAllowed") is True
    for key, bucket in buckets.items():
        if bucket.get("spendControlReached") or bucket.get("rateLimitReachedType"):
            allowed = False
        if not bucket.get("primary") and not bucket.get("secondary"):
            allowed = False
        for field in ("primary", "secondary"):
            window = bucket.get(field)
            if window:
                windows[key+"/"+field] = dict(used=window["usedPercent"], reset=window["resetsAt"])
    return dict(observed=int(time.time()), allowed=allowed, windows=windows)


def read():
    with subprocess.Popen(["codex","app-server"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) as p:
        def send(**message):
            print(json.dumps(message), file=p.stdin, flush=True)

        def receive(number):
            for line in p.stdout:
                msg = json.loads(line)
                if msg.get("id") == number and "method" not in msg:
                    return msg["result"]
            raise RuntimeError("Missing response")

        try:
            send(id=1, method="initialize", params={"clientInfo":{
                "name":"solomon_queue","title":"Solomon Queue","version":"1.0.0"}})
            receive(1)
            send(method="initialized")
            send(id=2, method="account/rateLimits/read", params={})
            return normalize(receive(2))
        finally:
            p.terminate()
            try:
                p.wait(timeout=2)
            except subprocess.TimeoutExpired:
                p.kill()


if __name__ == "__main__":
    print(json.dumps(read()))
