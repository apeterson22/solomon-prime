"""One Home Assistant poll. Reads ONLY approved companion entities and writes owner-only phone data."""

import json
import os
import re
import ssl
import tempfile
import time
import urllib.request
from datetime import datetime
from urllib.parse import urlsplit

from .wireless import HOME, dbm, mac, read_private


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kw):
        raise ValueError("No redirects")


def poll():
    cfg = read_private(HOME / "wifi.json", {})
    endpoint = read_private(HOME / "home-assistant.json", {})
    url = endpoint["url"].rstrip("/")
    u = urlsplit(url)
    if (
        u.scheme != "https"
        or not u.hostname
        or u.path
        or u.query
        or u.fragment
        or u.username
        or u.password
    ):
        raise ValueError("Configure an approved local HTTPS origin")
    client = urllib.request.build_opener(
        urllib.request.ProxyHandler({}),
        NoRedirect(),
        urllib.request.HTTPSHandler(context=ssl.create_default_context()),
    )

    def entity(e):
        if not re.fullmatch(r"sensor\.[a-z0-9_]{1,128}", e):
            raise ValueError()
        req = urllib.request.Request(
            url + "/api/states/" + e,
            headers={"Authorization": "Bearer " + endpoint["token"]},
        )
        with client.open(req, timeout=4) as res:
            data = json.loads(res.read(65536))
        if data["entity_id"] != e:
            raise ValueError()
        t = datetime.fromisoformat(
            (data.get("last_reported") or data["last_updated"]).replace("Z", "+00:00")
        )
        if not t.tzinfo:
            raise ValueError()
        return data["state"], t.timestamp()

    rows = []
    for key, p in cfg.get("phones", {}).items():
        if p.get("consent") is not True:
            continue
        try:
            a, t = entity(p["bssid_entity"])
            s, t2 = entity(p["rssi_entity"])
            if (
                mac(a) in {mac(k) for k in cfg["aps"] if mac(k)}
                and dbm(float(s)) is not None
                and abs(t2 - t) <= 30
                and 0 <= time.time() - min(t, t2) <= 90
                and max(t, t2) <= time.time()
            ):
                rows.append(
                    {"phone": key, "ap": mac(a), "rssi": float(s), "at": min(t, t2)}
                )
        except (OSError, ValueError, KeyError, TypeError):
            continue
    with tempfile.NamedTemporaryFile(mode="w", dir=HOME, delete=False) as tmp:
        json.dump(rows, tmp)
    os.replace(tmp.name, HOME / "phones.json")
    return len(rows)


if __name__ == "__main__":
    try:
        print("Fresh approved reports", poll())
    except (KeyError, ValueError, OSError, TypeError):
        raise SystemExit("Check HTTPS origin, private files and read access")
