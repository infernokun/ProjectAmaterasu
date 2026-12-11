import asyncio
import json
import logging
import os
import stat
import tempfile
import textwrap
import unittest
from unittest import mock

from aiohttp.test_utils import TestClient, TestServer

from agent import accounts
from agent.config import Config
from agent.errors import BadRequest
from agent.server import create_app

TOKEN = "accounts-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}
PASSWORD = "s3cret-Pass:word with spaces"

# Stands in for the docker CLI: ps lists the labelled containers named in docker.log.services, exec plays the
# account script per container (fail-<id> fails, slow-<id> hangs) and logs argv plus the stdin it got
FAKE_DOCKER = textwrap.dedent("""\
    #!/usr/bin/env python3
    import json, os, sys, time
    args = sys.argv[1:]
    LOG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "docker.log")
    stdin = sys.stdin.read() if args[0] == "exec" else ""
    with open(LOG, "a") as log:
        log.write(json.dumps({"args": args, "stdin": stdin}) + "\\n")
    if args[0] == "ps":
        if os.path.exists(LOG + ".services"):
            print(open(LOG + ".services").read().strip())
        sys.exit(0)
    if args[0] != "exec":
        sys.exit(2)
    container = args[4]
    if container.startswith("slow"):
        time.sleep(30)
    if container.startswith("fail"):
        print("useradd: cannot lock /etc/passwd", file=sys.stderr)
        sys.exit(1)
    print(f"{args[6]} {args[7]} done")
""")


class ParseTest(unittest.TestCase):
    def test_request(self):
        self.assertEqual(("add", "p-ana", "team", "pw"),
                         accounts.parse_request({"action": "add", "username": "p-ana", "group": "team", "password": "pw"}))
        self.assertEqual(("lock", "_x9", None, None), accounts.parse_request({"action": "lock", "username": "_x9"}))
        self.assertEqual(("add", "p-" + "a" * 30, None, "p" * 256),
                         accounts.parse_request({"action": "add", "username": "p-" + "a" * 30, "password": "p" * 256}))

    def test_bad_requests(self):
        good = {"action": "add", "username": "p-ana", "password": "pw"}
        for change in ({"action": "nuke"}, {"action": None}, {"username": None}, {"username": "Ana"},
                       {"username": "9ana"}, {"username": "a" * 33}, {"username": "root"}, {"username": "a b"},
                       {"username": "a/b"}, {"username": 5}, {"password": None}, {"password": ""},
                       {"password": "a\nb"}, {"password": "a\rb"}, {"password": "a\0b"}, {"password": "p" * 257}, {"password": "\ud800"},
                       {"password": 5}, {"group": "Team"}, {"group": "root"}, {"group": "-x"},
                       {"action": "lock", "password": "pw"}, {"action": "unlock", "password": None, "group": "team"}):
            body = {**good, **change}
            with self.subTest(change=str(change)[:60]), self.assertRaises(BadRequest):
                accounts.parse_request(body)


class AccountsApiTest(unittest.IsolatedAsyncioTestCase):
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
        self.services("aaa111 bastion", "bbb222 inner")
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

    def services(self, *lines):
        with open(self.log + ".services", "w") as file:
            file.write("\n".join(lines))

    async def post(self, body, project="p1"):
        response = await self.client.post(f"/v1/labs/{project}/accounts", json=body, headers=AUTH)
        return response.status, await response.text()

    def calls(self):
        with open(self.log) as file:
            return [json.loads(line) for line in file]

    async def test_add_runs_the_script_in_every_labelled_running_container(self):
        status, text = await self.post({"action": "add", "username": "p-ana", "password": PASSWORD, "group": "team"})
        self.assertEqual(200, status, text)
        body = json.loads(text)
        self.assertEqual({"action": "add", "username": "p-ana", "ok": True, "services": [
            {"service": "bastion", "ok": True, "exitCode": 0, "output": "add p-ana done"},
            {"service": "inner", "ok": True, "exitCode": 0, "output": "add p-ana done"}]}, body)
        ps = self.calls()[0]["args"]
        self.assertEqual("ps", ps[0])
        for wanted in ("label=amaterasu.accounts=true", "label=amaterasu.tracker=p1", "status=running"):
            self.assertIn(wanted, ps)
        execs = [c for c in self.calls() if c["args"][0] == "exec"]
        self.assertEqual({"aaa111", "bbb222"}, {c["args"][4] for c in execs})
        for call in execs:
            self.assertEqual(["exec", "-i", "-u", "0"], call["args"][:4])
            self.assertEqual([accounts.SCRIPT, "add", "p-ana", "--group", "team"], call["args"][5:])
            self.assertEqual(PASSWORD + "\n", call["stdin"])

    async def test_password_is_never_in_argv_the_response_or_the_logs(self):
        with self.assertLogs(level=logging.DEBUG) as logs:
            logging.getLogger("agent").debug("marker")
            for _ in range(2):
                _, text = await self.post({"action": "add", "username": "p-ana", "password": PASSWORD})
                self.assertNotIn(PASSWORD, text)
            # A failing service logs nothing secret either
            self.services("fail01 bastion")
            _, text = await self.post({"action": "add", "username": "p-ana", "password": PASSWORD})
            self.assertNotIn(PASSWORD, text)
        self.assertFalse(any(PASSWORD in line for line in logs.output))
        for call in self.calls():
            self.assertFalse(any(PASSWORD in arg for arg in call["args"]))

    async def test_repeat_calls_give_the_same_result(self):
        first = await self.post({"action": "add", "username": "p-ana", "password": PASSWORD})
        second = await self.post({"action": "add", "username": "p-ana", "password": PASSWORD})
        self.assertEqual(first, second)
        self.assertEqual(200, first[0])

    async def test_other_actions_get_empty_stdin_and_no_group(self):
        for action in ("lock", "unlock", "remove", "kill"):
            with self.subTest(action):
                status, text = await self.post({"action": action, "username": "p-ana"})
                self.assertEqual(200, status, text)
                self.assertTrue(json.loads(text)["ok"])
                call = [c for c in self.calls() if c["args"][0] == "exec"][-1]
                self.assertEqual([accounts.SCRIPT, action, "p-ana"], call["args"][5:])
                self.assertEqual("", call["stdin"])

    async def test_one_failing_service_is_reported_not_raised(self):
        self.services("aaa111 bastion", "fail01 inner")
        status, text = await self.post({"action": "lock", "username": "p-ana"})
        self.assertEqual(200, status)
        body = json.loads(text)
        self.assertFalse(body["ok"])
        inner = next(s for s in body["services"] if s["service"] == "inner")
        self.assertEqual({"service": "inner", "ok": False, "exitCode": 1,
                          "output": "useradd: cannot lock /etc/passwd"}, inner)

    async def test_timeout_is_a_failed_service(self):
        self.services("slow01 bastion")
        with mock.patch.object(accounts, "TIMEOUT", 0.5):
            status, text = await self.post({"action": "kill", "username": "p-ana"})
        self.assertEqual(200, status)
        self.assertEqual([{"service": "bastion", "ok": False, "exitCode": None, "output": "timed out"}],
                         json.loads(text)["services"])

    async def test_no_copy_or_no_labelled_service(self):
        status, _ = await self.post({"action": "lock", "username": "p-ana"}, project="p2")
        self.assertEqual(404, status)
        self.services("")
        status, text = await self.post({"action": "lock", "username": "p-ana"})
        self.assertEqual(404, status)
        self.assertIn("amaterasu.accounts", text)

    async def test_bad_requests(self):
        for body in ({"action": "add", "username": "p-ana"}, {"action": "add", "username": "root", "password": "x"},
                     {"action": "add", "username": "p-ana", "password": "a\nb"}, {"action": "drop", "username": "p-ana"},
                     {"action": "add", "username": "p-ana", "password": "x", "group": "Bad Group"}):
            with self.subTest(body=str(body)):
                status, text = await self.post(body)
                self.assertEqual(400, status)
                self.assertEqual("bad_request", json.loads(text)["error"]["code"])
        status, _ = await self.post({"action": "lock", "username": "p-ana"}, project="Bad..Id")
        self.assertEqual(400, status)

    async def test_busy_copy(self):
        self.services("slow01 bastion")
        with mock.patch.object(accounts, "PER_COPY", 1), mock.patch.object(accounts, "MAX_WAITING", 0), \
                mock.patch.object(accounts, "TIMEOUT", 1):
            results = await asyncio.gather(self.post({"action": "kill", "username": "p-ana"}),
                                           self.post({"action": "kill", "username": "p-bob"}))
        self.assertEqual([200, 429], sorted(status for status, _ in results))

    async def test_a_burst_waits_its_turn_instead_of_failing(self):
        self.services("ok01 bastion")
        names = [f"p-{i:02d}" for i in range(24)]
        with mock.patch.object(accounts, "PER_COPY", 2):
            results = await asyncio.gather(*(self.post({"action": "unlock", "username": n}) for n in names))
        self.assertEqual([200] * len(names), [status for status, _ in results])
        self.assertTrue(all(json.loads(text)["ok"] for _, text in results))
