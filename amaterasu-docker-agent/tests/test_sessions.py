import json
import os
import stat
import tempfile
import textwrap
import unittest
from unittest import mock

from aiohttp.test_utils import TestClient, TestServer

from agent import sessions
from agent.config import Config
from agent.server import create_app

TOKEN = "sessions-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}

# 127.0.0.1:22 <- 10.0.0.9 established, 0.0.0.0:22 listening, :22 time-wait, :8080 established
TCP = textwrap.dedent("""\
      sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode
       0: 00000000:0016 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1 1
       1: 0100007F:0016 0900000A:D431 01 00000000:00000000 02:000A7B2E 00000000     0        0 2 1
       2: 0100007F:0016 0900000A:D432 06 00000000:00000000 03:00000000 00000000     0        0 0 3
       3: 0100007F:1F90 0900000A:D433 01 00000000:00000000 02:000A7B2E 00000000     0        0 4 1
""")
TCP6 = textwrap.dedent("""\
      sl  local_address                         remote_address                        st tx_queue rx_queue
       0: 0000000000000000FFFF00000100007F:0016 0000000000000000FFFF00000900000A:D434 01 00000000:00000000
""")

# ps prints the containers named in docker.log.services; exec cats the tcp tables, per container: two-<id> has two
# sessions, none-<id> none, fail-<id> fails
FAKE_DOCKER = textwrap.dedent("""\
    #!/usr/bin/env python3
    import json, os, sys
    args = sys.argv[1:]
    LOG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "docker.log")
    with open(LOG, "a") as log:
        log.write(json.dumps({"args": args}) + "\\n")
    if args[0] == "ps":
        if os.path.exists(LOG + ".services"):
            print(open(LOG + ".services").read().strip())
        sys.exit(0)
    container = args[3]
    if container.startswith("fail"):
        print("cat: not found", file=sys.stderr)
        sys.exit(127)
    if container.startswith("two"):
        print(open(LOG + ".tcp").read())
    sys.exit(0)
""")


class CountTest(unittest.TestCase):
    def test_counts_established_connections_to_ssh_only(self):
        self.assertEqual(1, sessions.count_ssh(TCP))
        self.assertEqual(1, sessions.count_ssh(TCP6))
        self.assertEqual(0, sessions.count_ssh(""))
        self.assertEqual(0, sessions.count_ssh("garbage\n 1: zz:zz 00:00 01"))


class SessionsApiTest(unittest.IsolatedAsyncioTestCase):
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
        with open(self.log + ".tcp", "w") as file:
            file.write(TCP + TCP6)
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

    async def get(self, project="p1"):
        response = await self.client.get(f"/v1/labs/{project}/sessions", headers=AUTH)
        return response.status, await response.text()

    def calls(self):
        with open(self.log) as file:
            return [json.loads(line) for line in file]

    async def test_counts_sessions_in_bastion_and_accounts_containers(self):
        self.services("two111 bastion true ", "none22 inner  true", "two333 web")
        status, text = await self.get()
        self.assertEqual(200, status, text)
        self.assertEqual({"sessions": 2, "services": [
            {"service": "bastion", "ok": True, "sessions": 2},
            {"service": "inner", "ok": True, "sessions": 0}]}, json.loads(text))
        ps = self.calls()[0]["args"]
        for wanted in ("label=amaterasu.tracker=p1", "label=amaterasu.managed=true", "status=running"):
            self.assertIn(wanted, ps)
        execs = [c["args"] for c in self.calls() if c["args"][0] == "exec"]
        self.assertEqual({"two111", "none22"}, {args[3] for args in execs})
        for args in execs:
            self.assertEqual(["exec", "-u", "0"], args[:3])
            self.assertEqual(["cat", "/proc/net/tcp", "/proc/net/tcp6"], args[4:])

    async def test_a_failing_container_counts_none(self):
        self.services("fail01 bastion true")
        status, text = await self.get()
        self.assertEqual(200, status)
        self.assertEqual({"sessions": 0, "services": [{"service": "bastion", "ok": False, "sessions": 0}]},
                         json.loads(text))

    async def test_no_login_containers_is_zero(self):
        self.services("")
        status, text = await self.get()
        self.assertEqual(200, status)
        self.assertEqual({"sessions": 0, "services": []}, json.loads(text))

    async def test_unknown_or_bad_copy(self):
        self.assertEqual(404, (await self.get("p2"))[0])
        self.assertEqual(400, (await self.get("Bad..Id"))[0])
