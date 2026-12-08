import asyncio
import json
import os
import stat
import tempfile
import textwrap
import unittest
from unittest import mock

from aiohttp.test_utils import TestClient, TestServer

from agent import check
from agent.config import Config
from agent.errors import BadRequest
from agent.server import create_app

TOKEN = "check-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}

# Stands in for the docker CLI (which gets a scrubbed environment): ps finds the runner, exec plays a checker
# picked by its check id
FAKE_DOCKER = textwrap.dedent("""\
    #!/usr/bin/env python3
    import json, os, sys, time
    args = sys.argv[1:]
    LOG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "docker.log")
    with open(LOG, "a") as log:
        log.write(json.dumps(args) + "\\n")
    if args[0] == "ps":
        if os.path.exists(LOG + ".runner"):
            print("c0ffee")
        sys.exit(0)
    if args[0] != "exec":
        sys.exit(2)
    check = args[-1]
    code = sys.stdin.read()
    if check == "pass":
        print("noise before the verdict")
        print(json.dumps({"pass": True, "message": "Well done", "output": code,
                          "env": [os.environ.get(k) for k in ("AMATERASU_PLAYER", "AMATERASU_TEAM")]}))
    elif check == "fail":
        print(json.dumps({"pass": False, "message": "Expected a GET to /heroes"}))
    elif check == "slow":
        time.sleep(30)
    elif check == "sleep1":
        time.sleep(1)
        print(json.dumps({"pass": True}))
    elif check == "garbage":
        print("hello")
    elif check == "crash":
        print("Traceback: boom", file=sys.stderr)
        sys.exit(1)
    elif check == "flood":
        sys.stdout.write("x" * (1 << 20))
    elif check == "big-output":
        print(json.dumps({"pass": True, "message": "m" * 5000, "output": "o" * 20000}))
""")


class ParseTest(unittest.TestCase):
    def test_request(self):
        check_id, code, player, team, timeout = check.parse_request(
            {"checkId": "get-hero", "code": "print(1)", "player": "ana", "team": None, "timeoutSeconds": 500})
        self.assertEqual(("get-hero", b"print(1)", "ana", "", 60), (check_id, code, player, team, timeout))
        self.assertEqual(check.DEFAULT_TIMEOUT, check.parse_request({"checkId": "a"})[4])
        self.assertEqual(1, check.parse_request({"checkId": "a", "timeoutSeconds": 0})[4])

    def test_bad_requests(self):
        for body in ({}, {"checkId": "Bad"}, {"checkId": "-a"}, {"checkId": "a" * 65}, {"checkId": "a/b"},
                     {"checkId": "a", "code": 5}, {"checkId": "a", "code": "x" * (64 * 1024 + 1)},
                     {"checkId": "a", "code": "\ud800"}, {"checkId": "a", "player": "a\nb"},
                     {"checkId": "a", "team": "t" * 129}, {"checkId": "a", "timeoutSeconds": "5"},
                     {"checkId": "a", "timeoutSeconds": True}):
            with self.subTest(body=str(body)[:60]), self.assertRaises(BadRequest):
                check.parse_request(body)

    def test_result(self):
        self.assertEqual({"pass": False, "message": "", "output": ""}, check.parse_result('x\n{"pass": false}\n\n'))
        for out in ("", "hello", '{"pass": "yes"}', "[true]"):
            with self.subTest(out), self.assertRaises(check.CheckerError):
                check.parse_result(out)


class CheckApiTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = self.directory.name
        bin_dir = os.path.join(root, "bin")
        os.makedirs(bin_dir)
        fake = os.path.join(bin_dir, "docker")
        with open(fake, "w") as file:
            file.write(FAKE_DOCKER)
        os.chmod(fake, os.stat(fake).st_mode | stat.S_IXUSR)
        self.log = os.path.join(root, "docker.log")
        open(self.log + ".runner", "w").close()
        env = mock.patch.dict(os.environ, {"PATH": bin_dir + os.pathsep + os.environ["PATH"]})
        env.start()
        self.addCleanup(env.stop)
        config = Config(data_dir=root, config_dir=root)
        app = create_app(config, TOKEN)
        os.makedirs(os.path.join(config.labs_dir, "p1"))
        with open(os.path.join(config.labs_dir, "p1", "meta.json"), "w") as file:
            json.dump({"project": "p1"}, file)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.directory.cleanup()

    async def post(self, body, project="p1"):
        response = await self.client.post(f"/v1/labs/{project}/check", json=body, headers=AUTH)
        return response.status, await response.json()

    def calls(self):
        with open(self.log) as file:
            return [json.loads(line) for line in file]

    async def test_pass_runs_the_checker_in_the_runner_with_code_on_stdin(self):
        status, body = await self.post({"checkId": "pass", "code": "import requests\n", "player": "ana", "team": "Red"})
        self.assertEqual(200, status, body)
        self.assertTrue(body["pass"])
        self.assertEqual("Well done", body["message"])
        self.assertEqual("import requests\n", body["output"])
        self.assertIsInstance(body["durationMs"], int)
        ps, exec_ = self.calls()
        self.assertIn("label=amaterasu.runner=true", ps)
        self.assertIn("label=amaterasu.tracker=p1", ps)
        self.assertIn("status=running", ps)
        self.assertEqual(["exec", "-i", "-u", "0"], exec_[:4])
        self.assertIn("AMATERASU_PLAYER=ana", exec_)
        self.assertIn("AMATERASU_TEAM=Red", exec_)
        run_id = next(a for a in exec_ if a.startswith("AMATERASU_RUN_ID="))
        self.assertRegex(run_id, r"=[0-9a-f]{32}$")
        self.assertEqual(["c0ffee", "sh", "-c", check.WRAPPER, "20", check.CHECKER, "pass"], exec_[-7:])

    async def test_fail_is_a_verdict(self):
        status, body = await self.post({"checkId": "fail", "player": "ana"})
        self.assertEqual(200, status)
        self.assertEqual({"pass": False, "message": "Expected a GET to /heroes", "output": ""},
                         {k: body[k] for k in ("pass", "message", "output")})

    async def test_message_and_output_are_trimmed(self):
        _, body = await self.post({"checkId": "big-output"})
        self.assertEqual(check.MAX_MESSAGE, len(body["message"]))
        self.assertEqual(check.MAX_OUTPUT, len(body["output"]))

    async def test_checker_errors(self):
        for check_id, expected in (("garbage", "not JSON"), ("crash", "exited with 1"), ("flood", "more than 256 KiB")):
            with self.subTest(check_id):
                status, body = await self.post({"checkId": check_id})
                self.assertEqual(502, status)
                self.assertEqual("checker_error", body["error"]["code"])
                self.assertIn(expected, body["error"]["message"])
        _, body = await self.post({"checkId": "crash"})
        self.assertIn("Traceback: boom", body["error"]["details"])

    async def test_timeout(self):
        with mock.patch.object(check, "GRACE", 0.5):
            status, body = await self.post({"checkId": "slow", "timeoutSeconds": 1})
        self.assertEqual(504, status)
        self.assertIn("more than 1 s", body["error"]["message"])

    async def test_no_copy_or_no_runner(self):
        status, body = await self.post({"checkId": "pass"}, project="p2")
        self.assertEqual(404, status)
        os.remove(self.log + ".runner")
        status, body = await self.post({"checkId": "pass"})
        self.assertEqual(404, status)
        self.assertIn("amaterasu.runner", body["error"]["message"])

    async def test_bad_request(self):
        status, body = await self.post({"checkId": "Nope"})
        self.assertEqual(400, status)
        status, _ = await self.post({"checkId": "pass"}, project="Bad..Id")
        self.assertEqual(400, status)

    async def test_busy_copy(self):
        with mock.patch.object(check, "PER_COPY", 1), mock.patch.object(check, "MAX_WAITING", 0):
            results = await asyncio.gather(self.post({"checkId": "sleep1"}), self.post({"checkId": "sleep1"}))
        self.assertEqual([200, 429], sorted(status for status, _ in results))

    async def test_waiting_checks_run_in_turn(self):
        with mock.patch.object(check, "PER_COPY", 1), mock.patch.object(check, "MAX_WAITING", 1):
            results = await asyncio.gather(self.post({"checkId": "sleep1"}), self.post({"checkId": "sleep1"}))
        self.assertEqual([200, 200], [status for status, _ in results])
