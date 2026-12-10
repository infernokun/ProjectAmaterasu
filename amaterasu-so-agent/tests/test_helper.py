import json
import os
import subprocess
import unittest

from tests.support import FakeNode, dataset


class HelperTest(unittest.TestCase):
    def setUp(self):
        self.node = FakeNode()

    def tearDown(self):
        self.node.close()

    def helper(self, *args, stdin=None, ok=True):
        result = subprocess.run([*self.node.helper, *args], input=stdin, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        out = json.loads(result.stdout.decode().strip().splitlines()[-1])
        self.assertEqual(ok, result.returncode == 0, out)
        return out

    def test_load_and_unload_leave_nothing(self):
        meta = self.helper("stage", "dead-air", stdin=dataset())
        self.assertEqual({"pcap": 2, "evtx": 1, "ndjson": 1}, meta["files"])
        self.helper("load", "dead-air")
        # 3 per pcap and evtx, 2 replayed: every one tagged with the dataset's import ids
        self.assertEqual(11, len(self.node.records()))
        self.assertEqual(11, self.helper("count", "dead-air")["records"])
        replayed = [r for r in self.node.records() if "message" in r]
        self.assertTrue(all(r["import"]["id"] == "amaterasu-dead-air" and r["event"]["imported"] for r in replayed))
        self.assertEqual(3, len(self.node.imports()))
        self.assertTrue(self.helper("load", "dead-air")["already"])
        self.assertEqual(11, len(self.node.records()))
        self.assertEqual(11, self.helper("unload", "dead-air")["deleted"])
        self.assertEqual([], self.node.records())
        self.assertEqual([], self.node.imports())
        self.assertEqual(0, self.helper("count", "dead-air")["records"])

    def test_reload_gives_the_same_records(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        first = sorted(json.dumps(r, sort_keys=True) for r in self.node.records())
        self.helper("unload", "dead-air")
        self.helper("load", "dead-air")
        self.assertEqual(first, sorted(json.dumps(r, sort_keys=True) for r in self.node.records()))

    def late(self, import_id, n):
        with open(self.node.env["FAKE_SO_STORE"] + ".late", "w") as f:
            json.dump([{"import": {"id": import_id}, "late": i} for i in range(n)], f)

    def test_records_that_arrive_late_are_waited_for_and_deleted(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.late("amaterasu-dead-air", 4)
        self.assertEqual(15, self.helper("load", "dead-air")["records"])
        self.assertEqual(15, len(self.node.records()))
        self.late("amaterasu-dead-air", 5)
        self.assertEqual(20, self.helper("unload", "dead-air")["deleted"])
        self.assertEqual([], self.node.records())

    def test_a_later_load_waits_for_the_count_a_full_load_reached(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        self.late("amaterasu-dead-air", 4)
        self.assertEqual({"records": 15, "expected": 11}, self.helper("count", "dead-air"))
        self.helper("unload", "dead-air")
        os.environ["AMATERASU_SO_SETTLE"] = "0.05"
        # The four late records come in at the first count; the load must not stop at 11 even though it is still
        self.late("amaterasu-dead-air", 4)
        self.assertEqual(15, self.helper("load", "dead-air")["records"])
        self.assertEqual(15, self.helper("status")["datasets"][0]["records"])

    def test_unload_without_state_finds_the_imports(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        os.unlink(os.path.join(self.node.env["AMATERASU_SO_BASE"], "state", "dead-air.json"))
        self.assertEqual(11, self.helper("unload", "dead-air")["deleted"])

    def test_failed_load_cleans_up(self):
        self.helper("stage", "dead-air", stdin=dataset())
        os.environ["FAKE_SO_FAIL"] = "pcap"
        out = self.helper("load", "dead-air", ok=False)
        self.assertIn("so-import-pcap exited", out["error"])
        self.assertEqual([], self.node.records())
        self.assertEqual([], self.node.imports())
        entry = self.helper("status")["datasets"][0]
        self.assertFalse(entry["loaded"])
        self.assertFalse(entry["partial"])

    def test_partial_load_is_cleaned_before_the_next(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        state = os.path.join(self.node.env["AMATERASU_SO_BASE"], "state", "dead-air.json")
        with open(state) as f:
            ids = json.load(f)["ids"]
        with open(state, "w") as f:
            json.dump({"ids": ids, "partial": True}, f)
        self.assertTrue(self.helper("status")["datasets"][0]["partial"])
        self.helper("load", "dead-air")
        self.assertEqual(11, len(self.node.records()))

    def test_stage_refuses_anything_else(self):
        for members, word in [({"pcap/a.pcap": b"x", "etc/passwd": b"x"}, "Unexpected member"),
                              ({"../pcap/a.pcap": b"x"}, "Unexpected member"),
                              ({}, "empty")]:
            out = self.helper("stage", "bad", stdin=dataset(members), ok=False)
            self.assertIn(word, out["error"])
            self.assertEqual("invalid_dataset", out["code"])
        self.assertIn("Not a tar", self.helper("stage", "bad", stdin=b"not a tar", ok=False)["error"])
        self.assertEqual([], self.helper("status")["datasets"])

    def test_loaded_dataset_is_not_replaced_or_removed(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        self.assertEqual("conflict", self.helper("stage", "dead-air", stdin=dataset(), ok=False)["code"])
        self.assertEqual("conflict", self.helper("remove", "dead-air", ok=False)["code"])
        self.helper("unload", "dead-air")
        self.assertTrue(self.helper("remove", "dead-air")["removed"])
        self.assertEqual([], self.helper("status")["datasets"])

    def test_names_are_checked(self):
        for bad in ("../x", "A", "-x", "x" * 64):
            self.assertEqual("bad_request", self.helper("load", bad, ok=False)["code"])

    def test_health(self):
        out = self.helper("health")
        self.assertEqual({"ok": True, "status": "yellow"}, out["elasticsearch"])

    def test_unknown_dataset(self):
        self.assertEqual("not_found", self.helper("load", "nope", ok=False)["code"])
        self.assertFalse(self.helper("unload", "nope")["unloaded"])


if __name__ == "__main__":
    unittest.main()
