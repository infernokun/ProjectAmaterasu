import http.client
import json
import os
import ssl
import tempfile
import threading
import time
import unittest

from soagent import __version__, auth, tls
from soagent.config import Config
from soagent.server import Agent, Server
from tests.support import FakeNode, dataset

TOKEN = "test-token-not-a-secret"


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.node = FakeNode()
        self.dir = tempfile.TemporaryDirectory()
        config = Config(listen="127.0.0.1", port=0, data_dir=self.dir.name, config_dir=self.dir.name,
                        helper=self.node.helper)
        cert, key = tls.ensure(config)
        self.agent = Agent(config, TOKEN, tls.fingerprint(cert))
        self.agent.datasets.start()
        self.server = Server(("127.0.0.1", 0), self.agent, tls.context(cert, key))
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.port = self.server.server_address[1]

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.dir.cleanup()
        self.node.close()

    def call(self, method, path, body=None, token=TOKEN, raw=None):
        conn = http.client.HTTPSConnection("127.0.0.1", self.port, context=ssl._create_unverified_context(), timeout=30)
        headers = {"Authorization": "Bearer " + token} if token else {}
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        conn.request(method, path, body=data, headers=headers)
        response = conn.getresponse()
        out = json.loads(response.read() or b"{}")
        conn.close()
        return response.status, out

    def wait(self, name, state):
        for _ in range(100):
            status, out = self.call("GET", f"/v1/datasets/{name}")
            if out.get("state") == state:
                return out
            time.sleep(0.1)
        self.fail(f"{name} never became {state}: {out}")

    def test_token_required(self):
        self.assertEqual((200, {"status": "ok"}), self.call("GET", "/healthz", token=None))
        status, out = self.call("GET", "/v1/datasets", token=None)
        self.assertEqual(401, status)
        self.assertEqual("unauthorized", out["error"]["code"])
        self.assertEqual(401, self.call("GET", "/v1/health", token="wrong")[0])
        self.assertEqual(401, self.call("PUT", "/v1/datasets/x", token="wrong", raw=dataset())[0])

    def test_health(self):
        status, out = self.call("GET", "/v1/health")
        self.assertEqual(200, status)
        self.assertEqual("ok", out["status"])
        self.assertEqual(__version__, out["agent"]["version"])
        self.assertEqual(self.agent.fingerprint, out["tls"]["fingerprintSha256"])
        self.assertIn("kibana", out["agent"]["features"])

    def test_stats(self):
        status, out = self.call("GET", "/v1/stats")
        self.assertEqual(200, status)
        self.assertGreater(out["totalRam"], 0)
        self.assertGreater(out["cpu"], 0)

    def test_lifecycle(self):
        status, out = self.call("PUT", "/v1/datasets/dead-air", raw=dataset())
        self.assertEqual(200, status, out)
        self.assertEqual("not_loaded", out["state"])
        self.assertEqual({"pcap": 2, "evtx": 1, "ndjson": 1, "kibana": 0}, out["staged"]["files"])
        status, out = self.call("POST", "/v1/datasets/dead-air/load")
        self.assertEqual(202, status)
        out = self.wait("dead-air", "loaded")
        self.assertEqual(11, out["records"])
        self.assertEqual(11, out["expectedRecords"])
        self.assertEqual("succeeded", out["job"]["state"])
        self.assertEqual(409, self.call("DELETE", "/v1/datasets/dead-air")[0])
        self.assertEqual(409, self.call("PUT", "/v1/datasets/dead-air", raw=dataset())[0])
        self.assertEqual(["dead-air"], [d["name"] for d in self.call("GET", "/v1/datasets")[1]["datasets"]])
        self.assertEqual(202, self.call("POST", "/v1/datasets/dead-air/unload")[0])
        out = self.wait("dead-air", "not_loaded")
        self.assertEqual("11 records deleted", out["job"]["message"])
        self.assertEqual([], self.node.records())
        self.assertEqual((200, {"name": "dead-air", "removed": True}), self.call("DELETE", "/v1/datasets/dead-air"))
        self.assertEqual(404, self.call("GET", "/v1/datasets/dead-air")[0])

    def test_kibana_objects_are_reported(self):
        self.assertEqual(200, self.call("PUT", "/v1/datasets/dead-air", raw=dataset(kibana=True))[0])
        self.call("POST", "/v1/datasets/dead-air/load")
        out = self.wait("dead-air", "loaded")
        self.assertEqual({"space": "dead-air", "objects": 2}, out["kibana"])
        self.assertRegex(out["job"]["message"], r"^11 records in \d+s; 2 Kibana objects in space dead-air$")
        self.call("POST", "/v1/datasets/dead-air/unload")
        out = self.wait("dead-air", "not_loaded")
        self.assertEqual("11 records deleted; Kibana space dead-air deleted", out["job"]["message"])
        self.assertIsNone(out["kibana"])

    def test_failed_load_is_reported(self):
        self.call("PUT", "/v1/datasets/dead-air", raw=dataset())
        os.environ["FAKE_SO_FAIL"] = "evtx"
        self.call("POST", "/v1/datasets/dead-air/load")
        out = self.wait("dead-air", "failed")
        self.assertIn("so-import-evtx exited", out["job"]["message"])
        self.assertEqual([], self.node.records())

    def test_failed_unload_is_reported_and_kept(self):
        self.call("PUT", "/v1/datasets/dead-air", raw=dataset())
        self.call("POST", "/v1/datasets/dead-air/load")
        self.wait("dead-air", "loaded")
        os.environ["FAKE_ES_FAIL"] = "delete=503"
        self.call("POST", "/v1/datasets/dead-air/unload")
        out = self.wait("dead-air", "failed")
        self.assertEqual("unload", out["job"]["action"])
        self.assertIn("Elasticsearch refused", out["job"]["message"])
        self.assertEqual(11, len(self.node.records()))
        os.environ.pop("FAKE_ES_FAIL")
        self.call("POST", "/v1/datasets/dead-air/unload")
        self.wait("dead-air", "not_loaded")
        self.assertEqual([], self.node.records())

    def test_a_short_load_is_reported(self):
        self.call("PUT", "/v1/datasets/dead-air", raw=dataset())
        self.call("POST", "/v1/datasets/dead-air/load")
        self.wait("dead-air", "loaded")
        self.call("POST", "/v1/datasets/dead-air/unload")
        self.wait("dead-air", "not_loaded")
        os.environ["FAKE_SO_PER_FILE"] = "1"
        self.call("POST", "/v1/datasets/dead-air/load")
        for _ in range(100):
            out = self.call("GET", "/v1/datasets/dead-air")[1]
            if out["state"] == "loaded":
                break
            time.sleep(0.2)
        self.assertEqual("loaded", out["state"])
        self.assertEqual(11, out["shortOf"])
        self.assertRegex(out["job"]["message"], r"^only 5 of the 11 records the last full load had, after \d+s$")

    def test_load_needs_a_staged_dataset(self):
        status, out = self.call("POST", "/v1/datasets/nope/load")
        self.assertEqual(404, status)
        self.assertIn("upload it first", out["error"]["message"])

    def test_bad_requests(self):
        self.assertEqual(400, self.call("GET", "/v1/datasets/Bad_Name")[0])
        self.assertEqual(404, self.call("GET", "/v1/nothing")[0])
        status, out = self.call("PUT", "/v1/datasets/bad", raw=dataset({"x.sh": b"echo"}))
        self.assertEqual(422, status)
        self.assertEqual("invalid_dataset", out["error"]["code"])


class HelperTimeoutTest(unittest.TestCase):
    def test_a_helper_past_its_timeout_is_stopped(self):
        import sys

        from soagent.datasets import Helper
        from soagent.errors import AgentError
        with tempfile.TemporaryDirectory() as d:
            config = Config(listen="127.0.0.1", port=0, data_dir=d, config_dir=d,
                            helper=[sys.executable, "-c", "import time, sys; time.sleep(60)"], cmd_timeout=0.5)
            started = time.time()
            with self.assertRaises(AgentError) as caught:
                Helper(config)("status")
            self.assertEqual("timeout", caught.exception.code)
            self.assertLess(time.time() - started, 10)


class TokenTest(unittest.TestCase):
    def test_generated_once_with_mode_600(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Config(config_dir=directory)
            first = auth.load_token(config)
            self.assertEqual(0o600, os.stat(os.path.join(directory, "token")).st_mode & 0o777)
            self.assertEqual(first, auth.load_token(config))

    def test_certificate_is_kept(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Config(config_dir=directory, listen="192.168.10.15", tls_sans=["so.local"])
            cert, key = tls.ensure(config)
            self.assertEqual(0o600, os.stat(key).st_mode & 0o777)
            fingerprint = tls.fingerprint(cert)
            self.assertEqual(32, len(fingerprint.split(":")))
            self.assertEqual((cert, key), tls.ensure(config))
            self.assertEqual(fingerprint, tls.fingerprint(cert))

    def test_config_from_env(self):
        config = Config.from_env({"AGENT_PORT": "9555", "AGENT_HELPER": "python3 /x/helper", "GIT_SHA": "abc1234"})
        self.assertEqual(9555, config.port)
        self.assertEqual(["python3", "/x/helper"], config.helper)
        self.assertEqual("abc1234", config.revision)
        self.assertEqual(["sudo", "-n", "/usr/local/sbin/amaterasu-so-helper"], Config.from_env({}).helper)


if __name__ == "__main__":
    unittest.main()
