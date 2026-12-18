import unittest
class TestIssues(unittest.TestCase):
    def test_priority_and_ownership(self):
        from issues import choose
        approved = {"8":"agy","9":"codex","12":"codex"}
        self.assertEqual(choose(approved,{"12":"paused"},"codex",lambda n: True),"12")
        self.assertEqual(choose(approved,{"12":"review"},"codex",lambda n: True),"9")
        self.assertIsNone(choose(approved,{},"codex",lambda n: n=="8"))
