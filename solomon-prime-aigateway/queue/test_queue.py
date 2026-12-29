import json
import unittest
from unittest.mock import patch
import board
from guard import advance
from codex_usage import normalize


def reading(t, pct=20, second=10):
    return {"observed": t, "allowed": True, "windows": {
        "short": {"used": pct, "reset": 200 if t < 200 else 400},
        "long": {"used": second, "reset": 300 if t < 300 else 600}}}


class TestControl(unittest.TestCase):
    def setUp(self):
        self.state = {"phase":"idle"}
        self.calls = []

    def tick(self, now, sample, ack="saved"):
        def invoke(action, token):
            self.calls.append((action, token))
            return ack if action == "checkpoint" else "running"
        return advance(self.state, sample, now, invoke,
                       lambda s: setattr(self,"disk",json.dumps(s)))

    def test_multiple_windows(self):
        self.tick(100, reading(100,97.9))
        self.tick(102, reading(102,98,99))
        self.state = json.loads(self.disk)
        self.tick(201, reading(201))
        self.tick(300, reading(299))
        self.tick(301, reading(301))
        self.tick(302, reading(302))
        self.assertEqual([a for a,_ in self.calls],["dispatch","checkpoint","dispatch","status"])

    def test_missing_ack(self):
        self.tick(100, reading(100))
        self.tick(110, reading(110,98), "pending")
        self.state = json.loads(self.disk)
        self.tick(210, reading(210), "pending")
        self.assertEqual(self.calls[-1], self.calls[-2])
        self.assertEqual(self.state["phase"],"saving")

    def test_unavailable(self):
        for value in (None,{},reading(1),reading(110),reading(100,float("nan")),
                      dict(reading(100),allowed=False),dict(reading(100),windows={})):
            self.tick(100,value)
        self.assertFalse(self.calls)

    def test_stale_running(self):
        self.tick(100,reading(100))
        self.tick(192,reading(100))
        self.assertEqual(self.state["phase"],"paused")

    def test_codex(self):
        data = {"rateLimits":{"primary":{"usedPercent":98,"resetsAt":200}}}
        self.assertFalse(normalize(data)["allowed"])
        self.assertEqual(normalize(data)["windows"]["default/primary"]["used"],98)

    def test_board(self):
        linked = []
        writes = []
        def fake(*args):
            if args[0]=="api":
                return json.dumps({"data":{"repository":{"projectsV2":{
                    "nodes":linked,"pageInfo":{"hasNextPage":False}}}}})
            if args[1]=="list":
                return '{"projects":[]}'
            if args[1]=="view":
                return json.dumps({"url":board.BASE+"/issues/8"})
            writes.append(args[1])
            if args[1]=="link":
                linked.append(dict(number=1,title=board.TITLE,owner={"login":board.OWNER},closed=False))
            return '{"number":1,"id":"example"}'
        with patch.object(board,"gh",fake):
            board.sync([8])
            self.assertFalse(writes)
            board.sync([8,8],True)
            board.sync([8],True)
            self.assertEqual(writes,["create","edit","link","item-add","item-add"])

    def test_missing_window(self):
        self.tick(100,reading(100,10,98))
        reduced = reading(301)
        del reduced["windows"]["long"]
        self.tick(301,reduced)
        self.assertFalse(self.calls)

    def test_mailbox(self):
        from mailbox_adapter import exchange
        from tempfile import TemporaryDirectory
        from pathlib import Path
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.assertEqual(exchange(folder,"dispatch","a"),"pending")
            (folder/"reply.json").write_text('{"id":"a","phase":"saved"}')
            self.assertEqual(exchange(folder,"checkpoint","a"),"saved")
            self.assertEqual(exchange(folder,"dispatch","b"),"pending")
