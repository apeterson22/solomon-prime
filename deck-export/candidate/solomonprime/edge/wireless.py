"""Local Wi-Fi observations. No monitor mode, probes, external lookups or durable tracking."""

import hashlib
import hmac
import json
import os
import re
import secrets
import stat
import subprocess
import time
from pathlib import Path

HOME = Path.home() / ".config/solomon-edge"
_SESSION = secrets.token_bytes(32)


def read_private(path, default):
    if not path.exists():
        return default
    s = path.lstat()
    if (
        not stat.S_ISREG(s.st_mode)
        or s.st_uid != os.geteuid()
        or s.st_mode & 0o077
        or s.st_size > 512000
    ):
        raise ValueError("Use private, owner-only input files")
    return json.loads(path.read_bytes())


def mac(raw):
    s = str(raw).lower().replace("-", ":")
    if (
        not re.fullmatch(r"(?:[0-9a-f]{2}:){5}[0-9a-f]{2}", s)
        or int(s[:2], 16) & 1
        or s == "00:00:00:00:00:00"
    ):
        return ""
    return s


def dbm(v):
    return v if type(v) in (int, float) and -120 <= v < 0 else None


def wifi_cmd(*args):
    try:
        return subprocess.check_output(
            args,
            timeout=3,
            text=True,
            stderr=subprocess.DEVNULL,
            env={"LC_ALL": "C", "PATH": "/usr/sbin:/usr/bin:/sbin:/bin"},
        )
    except (OSError, subprocess.SubprocessError, UnicodeError):
        return None


def link_report():
    # On a client use only our own associated AP. Drop names of other networks.
    links = []
    info = wifi_cmd("iw", "dev")
    for dev in re.findall(r"^\s*Interface ([\w.-]+)", info or "", re.MULTILINE)[:4]:
        out = wifi_cmd("iw", "dev", dev, "link") or ""
        ap = re.search(r"Connected to ([0-9a-f:]+)", out, re.IGNORECASE)
        signal = re.search(r"signal:\s*(-?\d+)", out)
        if ap and signal:
            links.append({"ap": mac(ap[1]), "rssi": int(signal[1])})
    cache = wifi_cmd(
        "nmcli", "-t", "-f", "SIGNAL", "dev", "wifi", "list", "--rescan", "no"
    )
    values = [
        int(x)
        for x in (cache or "").splitlines()
        if x.isdigit() and len(x) <= 3 and int(x) <= 100
    ]
    return {
        "links": links,
        "cache_count": len(values) if cache is not None else None,
        "strong": sum(v >= 70 for v in values),
        "state": "iw unavailable"
        if info is None
        else "associated"
        if links
        else "no Wi-Fi link",
    }


def stations(interface, ap, now):
    if not re.fullmatch(r"[\w.-]{1,15}", interface):
        raise ValueError()
    config = wifi_cmd("iw", "dev", interface, "info") or ""
    if not re.search(r"^\s*type AP\s*$", config, re.MULTILINE) or not re.search(
        r"^\s*addr " + re.escape(ap) + r"\s*$", config, re.IGNORECASE | re.MULTILINE
    ):
        raise ValueError("AP identity mismatch")
    dump = wifi_cmd("iw", "dev", interface, "station", "dump")
    if dump is None:
        raise ValueError("AP unreadable")
    rows = []
    for part in re.split(r"^Station ", dump, flags=re.MULTILINE)[1:]:
        strength = re.search(r"signal:\s*(-?\d+)", part)
        if not re.search(r"^\s*associated:\s*yes\s*$", part, re.MULTILINE):
            continue
        rows.append(
            {
                "ap": ap,
                "client": part.split()[0],
                "at": now,
                "rssi": int(strength[1]) if strength else None,
            }
        )
    return rows


def summarize(config, feed, now):
    aps = {mac(k): v for k, v in config.get("aps", {}).items() if mac(k)}
    clients = {mac(k): v for k, v in config.get("clients", {}).items() if mac(k)}
    registry = config.get("phones", {})
    seen = {}
    for r in feed[:1024]:
        a = mac(r.get("ap"))
        ts = r.get("at")
        if a not in aps or type(ts) not in (int, float) or not 0 <= now - ts <= 90:
            continue
        phone = r.get("phone")
        signal = dbm(r.get("rssi"))
        if phone is not None:
            p = registry.get(phone, {})
            if p.get("consent") is not True or signal is None:
                continue
            key = ("phone", phone)
            label = str(p.get("label") or phone)[:45]
            owner = str(p.get("assigned_to") or "")[:45]
            origin = "Opt-in phone"
            maker = ""
        else:
            address = mac(r.get("client"))
            if not address:
                continue
            p = clients.get(address, {})
            key = ("association", address)
            label = str(
                p.get("label")
                or "Unregistered · "
                + hmac.new(_SESSION, address.encode(), hashlib.sha256).hexdigest()[:8]
            )[:64]
            # A MAC match alone never supplies a person's identity.
            owner = ""
            origin = "Managed AP"
            maker = (
                "Private address"
                if int(address[:2], 16) & 2
                else str(config.get("vendors", {}).get(address[:8], "Vendor unknown"))[
                    :45
                ]
            )
        if key in seen and seen[key]["at"] >= ts:
            continue
        seen[key] = {
            "label": label,
            "source": origin,
            "assigned": owner,
            "ap": str(aps[a]["label"])[:48],
            "area": str(aps[a].get("area") or "")[:64],
            "rssi": signal,
            "at": ts,
            "vendor": maker,
            "registered": bool(p),
        }
    return list(seen.values())


def collect(samples, root=HOME):
    now = time.time()
    cfg = read_private(root / "wifi.json", {})
    feed = read_private(root / "associations.json", [])
    if not isinstance(feed, list):
        raise TypeError()
    feed = [{k: r.get(k) for k in ("ap", "client", "at", "rssi")} for r in feed]
    for k, v in cfg.get("aps", {}).items():
        if v.get("interface") and mac(k):
            feed += stations(v["interface"], mac(k), now)
    phones = read_private(root / "phones.json", [])
    feed += [
        {"phone": r["phone"], "at": r["at"], "ap": r["ap"], "rssi": r["rssi"]}
        for r in phones
    ]
    result = summarize(cfg, feed, now)
    radios = []
    aps = {mac(k): v for k, v in cfg.get("aps", {}).items() if mac(k)}
    for host, h in samples.items():
        if not 0 <= now - h.get("at", 0) < 30:
            continue
        w = h.get("wifi", {})
        radios.append(
            {
                "host": host,
                "cache": w.get("cache_count"),
                "strong": w.get("strong"),
                "status": w.get("state"),
            }
        )
        for link in w.get("links", []):
            ap = aps.get(mac(link.get("ap")), {})
            result.append(
                {
                    "label": host,
                    "source": "Fleet adapter",
                    "assigned": "",
                    "vendor": "",
                    "registered": True,
                    "ap": ap.get("label", "Associated AP"),
                    "area": ap.get("area", ""),
                    "rssi": dbm(link.get("rssi")),
                    "at": h["at"],
                }
            )
    return {"rows": result, "radios": radios, "configured": bool(aps)}


if __name__ == "__main__":
    print(json.dumps(collect({})))
