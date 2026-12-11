import json
import os
import signal
import subprocess
import time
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
        self.assertEqual({"pcap": 2, "evtx": 1, "ndjson": 1, "kibana": 0}, meta["files"])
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
        # Kept partial, so what Zeek still writes after the clean-up is cleared by the next load or unload
        entry = self.helper("status")["datasets"][0]
        self.assertFalse(entry["loaded"])
        self.assertTrue(entry["partial"])
        os.environ.pop("FAKE_SO_FAIL")
        self.late("amaterasu-dead-air", 2)
        with open(self.node.env["FAKE_SO_STORE"], "w") as f:
            json.dump([{"import": {"id": "amaterasu-dead-air"}, "late": "first"}], f)
        self.assertEqual(11, self.helper("load", "dead-air")["records"])
        self.assertEqual(11, len(self.node.records()))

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

    def entry(self):
        return self.helper("status")["datasets"][0]

    def test_an_elasticsearch_error_fails_the_load_and_clears_it(self):
        self.helper("stage", "dead-air", stdin=dataset())
        for fail, words in (("bulk=413", "HTTP 413"), ("bulk=429", "rejected execution"),
                            ("bulkitems", "refused 2 records")):
            os.environ["FAKE_ES_FAIL"] = fail
            out = self.helper("load", "dead-air", ok=False)
            self.assertIn(words, out["error"])
            os.environ.pop("FAKE_ES_FAIL")
            self.assertEqual([], self.node.records())
            self.assertTrue(self.entry()["partial"])
        self.assertEqual(11, self.helper("load", "dead-air")["records"])
        self.assertEqual(11, len(self.node.records()))

    def test_an_elasticsearch_error_fails_the_unload_and_keeps_its_state(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        for fail in ("delete=503", "search=503", "count=429"):
            os.environ["FAKE_ES_FAIL"] = fail
            self.assertIn("Elasticsearch refused", self.helper("unload", "dead-air", ok=False)["error"])
            # A count that fails after the delete: done or not, it is not said to be
            self.assertEqual(0 if fail.startswith("count") else 11, len(self.node.records()), fail)
            entry = self.entry()
            self.assertFalse(entry["loaded"])
            self.assertTrue(entry["partial"])
        os.environ.pop("FAKE_ES_FAIL")
        self.late("amaterasu-dead-air", 3)
        self.assertEqual(3, self.helper("unload", "dead-air")["deleted"])
        self.assertEqual([], self.node.records())
        self.assertFalse(self.entry()["partial"])

    def test_an_error_body_is_found_without_the_http_status(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        os.environ["FAKE_ES_WITHOUT_STATUS"] = "1"
        os.environ["FAKE_ES_FAIL"] = "count=429"
        self.assertIn("rejected execution", self.helper("count", "dead-air", ok=False)["error"])
        os.environ["FAKE_ES_FAIL"] = "count=413"
        self.assertIn("without count", self.helper("count", "dead-air", ok=False)["error"])
        os.environ.pop("FAKE_ES_FAIL")
        self.assertEqual(11, self.helper("count", "dead-air")["records"])

    def test_a_load_with_no_records_fails(self):
        self.helper("stage", "dead-air", stdin=dataset({"pcap/a.pcap": b"pcap a"}))
        os.environ["FAKE_SO_PER_FILE"] = "0"
        self.assertIn("No records reached", self.helper("load", "dead-air", ok=False)["error"])
        self.assertFalse(self.entry()["loaded"])

    def test_a_short_load_says_so_and_lowers_what_the_next_waits_for(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        self.helper("unload", "dead-air")
        os.environ["FAKE_SO_PER_FILE"] = "1"
        out = self.helper("load", "dead-air")
        self.assertEqual((5, 11), (out["records"], out["shortOf"]))
        self.assertEqual(11, self.entry()["shortOf"])
        self.helper("unload", "dead-air")
        started = time.time()
        out = self.helper("load", "dead-air")
        self.assertLess(time.time() - started, 4)
        self.assertEqual((5, None), (out["records"], out["shortOf"]))

    def test_a_count_long_after_the_load_does_not_raise_its_target(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        state = os.path.join(self.node.env["AMATERASU_SO_BASE"], "state", "dead-air.json")
        with open(state) as f:
            data = json.load(f)
        data["loadedAt"] -= 7200
        with open(state, "w") as f:
            json.dump(data, f)
        self.late("amaterasu-dead-air", 4)
        self.assertEqual({"records": 15, "expected": 11}, self.helper("count", "dead-air"))
        self.assertEqual(11, self.entry()["records"])

    def test_records_go_only_to_logs_data_streams(self):
        for action in ({"_index": "so-case"}, {"_index": "logs-x/../so-case"}, {"_index": "logs-ok", "pipeline": "p"},
                       {}):
            bulk = json.dumps({"create": action}) + "\n" + json.dumps({"message": "x"}) + "\n"
            out = self.helper("stage", "bad", stdin=dataset({"ndjson/a.ndjson": bulk.encode()}), ok=False)
            self.assertEqual("invalid_dataset", out["code"], action)
        self.assertEqual([], self.helper("status")["datasets"])

    def test_work_left_by_a_killed_helper_is_removed(self):
        work = self.node.env["AMATERASU_SO_WORK"]
        os.makedirs(os.path.join(work, "amaterasu-abcd1234", "pcap"))
        os.makedirs(os.path.join(work, "other"))
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        self.assertEqual(["other"], os.listdir(work))

    def test_a_stopped_load_keeps_its_state_and_leaves_no_work(self):
        self.helper("stage", "dead-air", stdin=dataset())
        os.environ["FAKE_SO_SLOW"] = "30"
        proc = subprocess.Popen([*self.node.helper, "load", "dead-air"], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        work = self.node.env["AMATERASU_SO_WORK"]
        end = time.time() + 10
        while time.time() < end and not (os.path.isdir(work) and os.listdir(work)):
            time.sleep(0.1)
        time.sleep(0.5)
        proc.send_signal(signal.SIGTERM)
        out, _ = proc.communicate(timeout=20)
        self.assertEqual(1, proc.returncode)
        self.assertIn("Stopped", json.loads(out.decode().strip().splitlines()[-1])["error"])
        self.assertEqual([], os.listdir(work))
        self.assertTrue(self.entry()["partial"])

    def test_stage_refuses_anything_else(self):
        for members, word in [({"pcap/a.pcap": b"x", "etc/passwd": b"x"}, "Unexpected member"),
                              ({"../pcap/a.pcap": b"x"}, "Unexpected member"),
                              ({"pcap/a.pcap": b"x", "kibana/objects.json": b"{}"}, "Unexpected member"),
                              ({"kibana/lab.ndjson": b"{}"}, "empty"),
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

    def test_replay_maps_the_tag_before_writing(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.helper("load", "dead-air")
        calls = self.node.calls()
        bulk = next(i for i, c in enumerate(calls) if c.startswith("POST _bulk"))
        self.assertLess(calls.index("PUT _data_stream/logs-test-import"), bulk)
        self.assertLess(calls.index("PUT logs-test-import/_mapping"), bulk)

    def test_kibana_objects_get_their_own_space(self):
        meta = self.helper("stage", "dead-air", stdin=dataset(kibana=True))
        self.assertEqual(1, meta["files"]["kibana"])
        out = self.helper("load", "dead-air")
        self.assertEqual({"space": "dead-air", "objects": 2}, out["kibana"])
        self.assertEqual(11, out["records"])
        kibana = self.node.kibana()
        self.assertEqual("Dead Air", kibana["spaces"]["dead-air"]["name"])
        self.assertEqual({"index-pattern:dv", "dashboard:board"}, set(kibana["objects"]["dead-air"]))
        self.assertEqual({"space": "dead-air", "objects": 2}, self.helper("status")["datasets"][0]["kibana"])
        out = self.helper("unload", "dead-air")
        self.assertEqual({"space": "dead-air", "deleted": True}, out["kibana"])
        self.assertEqual({}, self.node.kibana()["spaces"])
        self.assertEqual([], self.node.records())

    def test_a_space_that_exists_is_reused_and_its_objects_replaced(self):
        self.helper("stage", "dead-air", stdin=dataset(kibana=True))
        self.helper("load", "dead-air")
        self.helper("unload", "dead-air")
        self.helper("load", "dead-air")
        kibana = self.node.kibana()
        self.assertEqual(["dead-air"], list(kibana["spaces"]))
        self.assertEqual(2, len(kibana["objects"]["dead-air"]))

    def test_kibana_trouble_does_not_stop_the_records(self):
        self.helper("stage", "dead-air", stdin=dataset(kibana=True))
        for fail, words in (("import", "Kibana answered 200"), ("down", "curl exited 7")):
            os.environ["FAKE_KIBANA_FAIL"] = fail
            out = self.helper("load", "dead-air")
            self.assertEqual(11, out["records"])
            self.assertIn(words, out["kibana"]["error"])
            self.assertEqual(11, self.helper("unload", "dead-air")["deleted"])
        os.environ.pop("FAKE_KIBANA_FAIL")

    def test_unload_without_state_removes_the_space(self):
        self.helper("stage", "dead-air", stdin=dataset(kibana=True))
        self.helper("load", "dead-air")
        os.unlink(os.path.join(self.node.env["AMATERASU_SO_BASE"], "state", "dead-air.json"))
        self.assertTrue(self.helper("unload", "dead-air")["kibana"]["deleted"])
        self.assertEqual({}, self.node.kibana()["spaces"])

    def test_a_dataset_without_kibana_objects_leaves_kibana_alone(self):
        self.helper("stage", "dead-air", stdin=dataset())
        self.assertIsNone(self.helper("load", "dead-air")["kibana"])
        self.assertIsNone(self.helper("unload", "dead-air")["kibana"])
        self.assertEqual({"spaces": {}, "objects": {}}, self.node.kibana())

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
