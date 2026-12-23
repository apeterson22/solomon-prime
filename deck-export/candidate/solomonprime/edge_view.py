"""Authorized deck view contracts for #31. No raw addresses, credentials or camera images."""

import time


def edge_view(feed, now=None):
    """The caller authenticates and scopes each observation before passing it here."""
    now = time.time() if now is None else now

    def current(row, ttl):
        stamp = row.get("at")
        return type(stamp) in (float, int) and 0 <= now - stamp <= ttl

    hosts, reports = [], []
    for node in feed.get("hosts", [])[:128]:
        if not current(node, 30) or not isinstance(node.get("video"), list):
            continue
        buses = set()
        limited = False
        for dev in node["video"]:
            if dev.get("role") == "capture":
                ident = dev.get("bus") or dev.get("stable") or dev.get("node")
                if ident:
                    buses.add(ident)
                else:
                    limited = True
            elif dev.get("role") not in ("metadata", "other"):
                limited = True
        hosts.append(
            {"host": str(node["host"])[:64], "cameras": len(buses), "limited": limited}
        )
    for r in feed.get("wifi", {}).get("rows", [])[:512]:
        if not current(r, 90):
            continue
        if r.get("source") not in ("Opt-in phone", "Fleet adapter", "Managed AP"):
            continue
        report = {
            k: str(r.get(k) or "")[:64]
            for k in ("source", "label", "area", "ap", "vendor")
        }
        if report["source"] == "Opt-in phone":
            report["assigned"] = str(r.get("assigned") or "")[:48]
        signal = r.get("rssi")
        report.update(
            at=r["at"],
            rssi=signal
            if type(signal) in (int, float) and -120 <= signal < 0
            else None,
        )
        reports.append(report)
    return {"hosts": hosts, "rows": reports, "at": now}
