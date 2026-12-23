import time

import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient
from solomonprime.command_deck import CommandDeckStore
from solomonprime.edge import render, wireless
from solomonprime.edge_view import edge_view

from tools.run_command_deck import build_command_deck_app


def test_privacy_and_time():
    camera = {"role": "capture", "bus": "local-id"}
    host = {
        "host": "display",
        "video": [camera, camera, {"role": "metadata"}],
        "at": 99,
    }
    row = {
        "source": "Managed AP",
        "at": 90,
        "assigned": "private",
        "client": "private",
        "rssi": -61,
    }
    feed = {
        "hosts": [host, dict(host, at=63)],
        "wifi": {
            "rows": [
                row,
                dict(row, at=1),
                dict(row, at=110),
                dict(row, source="invalid"),
            ]
        },
    }
    result = edge_view(feed, 100)
    assert result["hosts"] == [{"host": "display", "cameras": 1, "limited": False}]
    assert len(result["rows"]) == 1
    assert "private" not in str(result)
    assert "local-id" not in str(result)


@pytest.fixture
def factory(tmp_path):
    def build(**kw):
        return TestClient(
            build_command_deck_app(
                store=CommandDeckStore(tmp_path / "db.sqlite"),
                cad_preview_dir=tmp_path / "cad",
                **kw,
            )
        )

    return build


def test_disconnected(factory):
    with factory() as c:
        assert c.get("/api/deck/edge").status_code == 503
        assert c.post("/api/deck/cad/render", json={}).status_code == 503
        assert (
            c.get("/api/deck/snapshot").json()["spatial"]["controller-node_usb_devices"]
            == []
        )


def test_scoped(factory):
    async def read(request):
        if not request.headers.get("x-test"):
            raise HTTPException(403)
        return {
            "hosts": [],
            "wifi": {
                "rows": [
                    {"source": "Fleet adapter", "label": "Test", "at": time.time() - 1}
                ]
            },
        }

    async def preview(request):
        await read(request)
        return b"\x89PNG\r\n\x1a\nmock"

    with factory(edge_reader=read, render_request=preview) as c:
        assert c.get("/api/deck/edge").status_code == 403
        assert c.post("/api/deck/cad/render", json={}).status_code == 403
        c.headers.update({"x-test": "test-only"})
        r = c.get("/api/deck/edge")
        assert r.json()["rows"][0]["label"] == "Test"
        assert "no-store" in r.headers["cache-control"]
        assert (
            c.post("/api/deck/cad/render", json={"command": "anything"}).status_code
            == 400
        )
        assert (
            c.post("/api/deck/cad/render", json={}).headers["content-type"]
            == "image/png"
        )


def test_phone_scope_and_freshness():
    # Locally administered synthetic addresses, no real identifiers.
    ap = "02:00:00:00:00:01"
    cfg = {
        "aps": {ap: {"label": "test"}},
        "phones": {"one": {"consent": True, "label": "test"}},
    }
    sensor = {"ap": ap, "phone": "one", "rssi": -70, "at": 100}
    assert wireless.summarize(cfg, [sensor], 105)[0]["rssi"] == -70
    assert not wireless.summarize(cfg, [sensor], 200)
    cfg["phones"]["one"]["consent"] = False
    assert not wireless.summarize(cfg, [sensor], 105)
    assoc = {"ap": ap, "client": "02:00:00:00:00:02", "at": 100}
    result = wireless.summarize(cfg, [assoc], 105)
    assert assoc["client"] not in str(result)
    assert not result[0]["assigned"]


def test_no_silent_cpu_fallback(monkeypatch):
    def fake(backend):
        if backend == "CUDA":
            raise RuntimeError("no device")
        return b"cpu"

    monkeypatch.setattr(render, "render", fake)
    with pytest.raises(RuntimeError):
        render.preview()
    assert "CPU fallback" in render.preview(require_gpu=False)[1]
