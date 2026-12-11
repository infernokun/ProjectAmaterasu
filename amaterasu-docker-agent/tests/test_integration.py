"""End to end against the local Docker daemon; skipped without one. Projects are amaterasu-it-* and removed."""

import asyncio
import base64
import hashlib
import io
import json
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
import uuid

import yaml
from aiohttp.test_utils import TestClient, TestServer

from agent.config import Config
from agent.server import create_app

IMAGE = os.environ.get("AGENT_IT_IMAGE", "alpine:3.22")
TOKEN = "integration-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}


def docker_ready():
    if not shutil.which("docker"):
        return False
    try:
        subprocess.run(["docker", "image", "inspect", IMAGE], check=True, capture_output=True, timeout=20)
        return True
    except (subprocess.SubprocessError, OSError):
        return False


def b64(text):
    return base64.b64encode(text.encode()).decode()


def lab(image=IMAGE):
    return f"""
services:
  web:
    image: {image}
    init: true
    command: ["sh", "-c", "echo web-up; cat /srv/index.html; echo; sleep 3600"]
    container_name: fixed-name
    ports: ["8080:80"]
    volumes:
      - ./site:/srv
      - ./conf/empty.ini:/etc/empty.ini
    networks: [back]
  entry:
    image: {image}
    init: true
    labels:
      amaterasu.bastion: "true"
    command: ["sh", "-c", "while true; do echo hello-from-bastion | nc -l -p 22; done"]
    networks: [back]
networks:
  back: {{}}
"""


@unittest.skipUnless(docker_ready(), f"needs a Docker daemon and {IMAGE}")
class AgentIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.data = tempfile.mkdtemp(prefix="amaterasu-it-")
        # Bound on loopback, reported as another address: the mock and NAT case
        self.config = Config(data_dir=self.data, config_dir=self.data, player_address="127.0.0.1",
                             advertised_address="192.0.2.10", bastion_ports=(22950, 22999), up_timeout=120)
        self.client = TestClient(TestServer(create_app(self.config, TOKEN)))
        await self.client.start_server()
        self.project = "amaterasu-it-" + uuid.uuid4().hex[:8]
        self.cleanup = [self.project]

    async def asyncTearDown(self):
        for project in self.cleanup:
            await self.client.delete(f"/v1/labs/{project}", headers=AUTH)
        await self.client.close()
        subprocess.run(["docker", "compose", "-p", self.project + "-foreign", "down", "-v"], capture_output=True)
        shutil.rmtree(self.data, ignore_errors=True)

    async def call(self, method, path, expect=200, **kwargs):
        headers = {**AUTH, **kwargs.pop("headers", {})}
        response = await self.client.request(method, path, headers=headers, **kwargs)
        body = await response.json()
        self.assertEqual(expect, response.status, body)
        return body

    async def test_lifecycle(self):
        base = f"/v1/labs/{self.project}"

        health = await self.call("GET", "/v1/health")
        self.assertEqual("ok", health["status"], health)
        self.assertTrue(health["docker"]["version"])
        self.assertTrue(health["compose"]["version"])
        stats = await self.call("GET", "/v1/stats")
        self.assertGreater(stats["totalRam"], 0)
        self.assertGreater(stats["cpu"], 0)
        self.assertGreater(stats["bytes"]["totalDisk"], 0)

        checked = await self.call("POST", "/v1/compose/validate", json={"compose": lab()})
        self.assertTrue(checked["valid"], checked)
        self.assertEqual([], checked["missingImages"])
        self.assertTrue(any("ports dropped" in w for w in checked["warnings"]))
        missing = await self.call("POST", "/v1/compose/validate", json={"compose": lab("amaterasu-it-missing:none")})
        self.assertEqual(["amaterasu-it-missing:none"], missing["missingImages"])
        refused = await self.call("POST", "/v1/compose/validate",
                                  json={"compose": "services:\n  a:\n    image: x\n    privileged: true\n"})
        self.assertFalse(refused["valid"])

        await self.call("GET", base, expect=404)
        created = await self.call("PUT", base, json={
            "compose": lab(), "files": [{"path": "site/index.html", "content": b64("first-page")}],
            "bastion": {"user": "red", "password": "pw-not-real"}})
        self.assertEqual("created", created["state"])
        port = created["bastion"]["port"]
        self.assertTrue(22950 <= port <= 22999)

        running = await self.call("POST", base + "/up")
        self.assertEqual("running", running["state"], running)
        self.assertEqual({"web", "entry"}, {s["service"] for s in running["services"]})
        web = next(s for s in running["services"] if s["service"] == "web")
        self.assertTrue(all(v["hostVolume"].startswith(running["filesDir"]) for v in web["volumes"]))
        self.assertTrue(os.path.isfile(os.path.join(running["filesDir"], "conf/empty.ini")))
        again = await self.call("POST", base + "/up")
        self.assertEqual("running", again["state"])

        usage = await self.call("GET", base + "/stats")
        self.assertEqual({"web", "entry"}, {c["service"] for c in usage["containers"]})
        for found in usage["containers"]:
            self.assertEqual((self.project, True), (found["tracker"], found["managed"]))
            self.assertEqual(512 * 1024 * 1024, found["limits"]["memory"])
            self.assertGreater(found["usage"]["memoryBytes"], 0)
            self.assertIsNotNone(found["usage"]["cpuPercent"])
        host = await self.call("GET", "/v1/stats/containers")
        self.assertTrue({c["id"] for c in usage["containers"]} <= {c["id"] for c in host["containers"]})

        inspected = json.loads(subprocess.run(["docker", "network", "inspect", f"{self.project}_back",
                                               f"{self.project}_amaterasu_access"],
                                              capture_output=True, check=True).stdout)
        self.assertTrue(inspected[0]["Internal"])
        self.assertFalse(inspected[1]["Internal"])
        self.assertEqual("false", inspected[1]["Options"]["com.docker.network.bridge.enable_ip_masquerade"])
        self.assertTrue(all(n["Options"]["com.docker.network.bridge.name"].startswith("amlab") for n in inspected))
        self.assertEqual("192.0.2.10", running["bastion"]["address"])
        back = next(n for n in inspected if n["Name"].endswith("_back"))
        self.assertEqual([back["IPAM"]["Config"][0]["Subnet"]], running["bastion"]["labSubnets"])

        reader, writer = await asyncio.wait_for(asyncio.open_connection("127.0.0.1", port), 10)
        self.assertIn(b"hello-from-bastion", await asyncio.wait_for(reader.readline(), 10))
        writer.close()

        files = await self.call("GET", base + "/compose")
        self.assertIn("fixed-name", files["compose"])
        self.assertNotIn("pw-not-real", files["run"])
        self.assertIn("********", files["run"])

        output = await self.exec("entry", "printenv AMATERASU_USER")
        self.assertIn("red", output)

        logs = await self.wait_for_logs(base, "first-page")
        self.assertIn("web-up", logs)

        await self.call("PUT", base + "/files", json={"files": [{"path": "site/index.html", "content": b64("second-page")}],
                                                      "restart": ["web"]})
        await self.wait_for_logs(base, "second-page")
        await self.call("PUT", base + "/files", expect=400, json={"files": [{"path": "../escape", "content": ""}]})

        stopped = await self.call("POST", base + "/stop")
        self.assertEqual("stopped", stopped["state"])
        paused = await self.call("GET", base + "/stats")
        self.assertTrue(all(c["state"] != "running" and c["usage"] is None for c in paused["containers"]))
        resumed = await self.call("POST", base + "/start")
        self.assertEqual("running", resumed["state"])
        self.assertEqual(port, resumed["bastion"]["port"])

        listed = await self.call("GET", "/v1/labs")
        self.assertIn(self.project, [entry["project"] for entry in listed["labs"]])

        removed = await self.call("DELETE", base)
        self.assertTrue(removed["removed"])
        self.assertFalse((await self.call("DELETE", base))["removed"])
        await self.call("GET", base, expect=404)
        leftovers = subprocess.run(["docker", "ps", "-aq", "--filter", f"label=amaterasu.tracker={self.project}"],
                                   capture_output=True, text=True).stdout.strip()
        self.assertEqual("", leftovers)
        networks = subprocess.run(["docker", "network", "ls", "-q", "--filter", f"label=amaterasu.tracker={self.project}"],
                                  capture_output=True, text=True).stdout.strip()
        self.assertEqual("", networks)

    async def test_check_runs_in_the_runner(self):
        base = f"/v1/labs/{self.project}"
        checker = textwrap.dedent("""\
            #!/bin/sh
            case "$1" in
              echo) code=$(cat); echo noise
                    printf '{"pass": true, "message": "%s", "output": "%s"}\\n' "$(id -u):$AMATERASU_PLAYER:$AMATERASU_TEAM" "$code";;
              slow) sleep 30;;
              *) echo '{"pass": false, "message": "Unknown check"}';;
            esac
            """)
        compose = textwrap.dedent(f"""\
            services:
              runner:
                image: {IMAGE}
                init: true
                labels:
                  amaterasu.runner: "true"
                command: ["sleep", "3600"]
                volumes:
                  - ./runner/amaterasu-check:/usr/local/bin/amaterasu-check:ro
            """)
        await self.call("PUT", base, json={"compose": compose, "files": [
            {"path": "runner/amaterasu-check", "content": b64(checker), "mode": "0755"}]})
        await self.call("POST", base + "/check", expect=404, json={"checkId": "echo"})
        await self.call("POST", base + "/up")

        result = await self.call("POST", base + "/check", json={"checkId": "echo", "code": "hello", "player": "ana",
                                                               "team": "Red Team"})
        self.assertEqual({"pass": True, "message": "0:ana:Red Team", "output": "hello"},
                         {k: result[k] for k in ("pass", "message", "output")})
        unknown = await self.call("POST", base + "/check", json={"checkId": "nope"})
        self.assertFalse(unknown["pass"])

        await self.call("POST", base + "/check", expect=504, json={"checkId": "slow", "timeoutSeconds": 2})
        runner = subprocess.run(["docker", "ps", "-q", "--filter", f"label=amaterasu.tracker={self.project}"],
                                capture_output=True, text=True).stdout.split()[0]
        left = subprocess.run(["docker", "exec", runner, "ps"], capture_output=True, text=True).stdout
        self.assertNotIn("sleep 30", left)

    async def test_accounts_run_in_labelled_services(self):
        base = f"/v1/labs/{self.project}"
        script = textwrap.dedent("""\
            #!/bin/sh
            echo "$(id -u) $* stdin=$(sha256sum | cut -c1-16)" >> /tmp/accounts.log
            echo "$1 $2 ok"
            """)
        mount = ["./accounts/amaterasu-account:/usr/local/bin/amaterasu-account:ro"]
        compose = yaml.safe_dump({"services": {
            "box": {"image": IMAGE, "init": True, "labels": {"amaterasu.accounts": "True"},
                    "command": ["sleep", "3600"], "volumes": mount},
            "other": {"image": IMAGE, "init": True, "command": ["sleep", "3600"], "volumes": mount}}})
        await self.call("PUT", base, json={"compose": compose, "files": [
            {"path": "accounts/amaterasu-account", "content": b64(script), "mode": "0755"}]})
        await self.call("POST", base + "/accounts", expect=404, json={"action": "lock", "username": "p-ana"})
        running = await self.call("POST", base + "/up")
        self.assertTrue(all(len(s["id"]) == 64 for s in running["services"]), running["services"])

        password = "pw-not-real:with space"
        result = await self.call("POST", base + "/accounts",
                                 json={"action": "add", "username": "p-ana", "password": password, "group": "team"})
        self.assertEqual({"action": "add", "username": "p-ana", "ok": True,
                          "services": [{"service": "box", "ok": True, "exitCode": 0, "output": "add p-ana ok"}]}, result)
        await self.call("POST", base + "/accounts", json={"action": "lock", "username": "p-ana"})

        def log(service):
            container = subprocess.run(["docker", "ps", "-q", "--filter", f"label=amaterasu.tracker={self.project}",
                                        "--filter", f"label=com.docker.compose.service={service}"],
                                       capture_output=True, text=True).stdout.split()[0]
            return subprocess.run(["docker", "exec", container, "cat", "/tmp/accounts.log"],
                                  capture_output=True, text=True).stdout

        digest = hashlib.sha256((password + "\n").encode()).hexdigest()[:16]
        empty = hashlib.sha256(b"").hexdigest()[:16]
        self.assertEqual(f"0 add p-ana --group team stdin={digest}\n0 lock p-ana stdin={empty}\n", log("box"))
        self.assertEqual("", log("other"))

    async def test_limits_reach_the_containers(self):
        base = f"/v1/labs/{self.project}"
        compose = yaml.safe_dump({"services": {
            "plain": {"image": IMAGE, "init": True, "command": ["sleep", "3600"]},
            "big": {"image": IMAGE, "init": True, "command": ["sleep", "3600"],
                    "deploy": {"resources": {"limits": {"memory": "1g", "pids": 100}}}}}})
        over = await self.call("POST", "/v1/compose/validate",
                               json={"compose": f"services:\n  a:\n    image: {IMAGE}\n    mem_limit: 64g\n"})
        self.assertFalse(over["valid"])
        self.assertTrue(any("AGENT_MAX_MEM" in e for e in over["errors"]), over)
        checked = await self.call("POST", "/v1/compose/validate", json={"compose": compose})
        self.assertTrue(checked["valid"], checked)
        await self.call("PUT", base, json={"compose": compose})
        running = await self.call("POST", base + "/up")
        reported = {s["service"]: s["limits"] for s in running["services"]}
        self.assertEqual({"memory": 512 << 20, "memorySwap": 512 << 20, "pids": 256, "cpus": 1.0}, reported["plain"])
        self.assertEqual({"memory": 1 << 30, "memorySwap": 1 << 30, "pids": 100, "cpus": 1.0}, reported["big"])

        def container(service):
            return subprocess.run(["docker", "ps", "-q", "--filter", f"label=amaterasu.tracker={self.project}",
                                   "--filter", f"label=com.docker.compose.service={service}"],
                                  capture_output=True, text=True).stdout.split()[0]

        plain = container("plain")
        host = json.loads(subprocess.run(["docker", "inspect", plain], capture_output=True, check=True).stdout)[0]["HostConfig"]
        self.assertEqual((512 << 20, 512 << 20, 256, 1_000_000_000),
                         (host["Memory"], host["MemorySwap"], host["PidsLimit"], host["NanoCpus"]))

        bomb = subprocess.run(["docker", "exec", plain, "sh", "-c", "for i in $(seq 1000); do sleep 60 & done"],
                              capture_output=True, text=True, timeout=60)
        self.assertIn("fork", bomb.stderr.lower())
        processes = len(subprocess.run(["docker", "top", plain], capture_output=True, text=True, check=True)
                        .stdout.splitlines()) - 1
        self.assertGreater(processes, 200)
        self.assertLessEqual(processes, 256)
        self.assertEqual("ok", (await self.call("GET", "/v1/health"))["status"])

    async def test_missing_images_and_foreign_projects(self):
        base = f"/v1/labs/{self.project}"
        await self.call("PUT", base, json={"compose": lab("amaterasu-it-missing:none")})
        body = await self.call("POST", base + "/up", expect=409)
        self.assertEqual("images_missing", body["error"]["code"])
        self.assertEqual(["amaterasu-it-missing:none"], body["error"]["details"])

        foreign = self.project + "-foreign"
        subprocess.run(["docker", "compose", "-p", foreign, "-f", "-", "up", "-d"], check=True, capture_output=True,
                       input=f"services:\n  x:\n    image: {IMAGE}\n    command: ['true']\n".encode())
        body = await self.call("PUT", f"/v1/labs/{foreign}", expect=409, json={"compose": lab()})
        self.assertEqual("conflict", body["error"]["code"])
        await self.call("DELETE", f"/v1/labs/{foreign}")
        still = subprocess.run(["docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={foreign}"],
                               capture_output=True, text=True).stdout.strip()
        self.assertNotEqual("", still, "the agent removed a project it did not create")

    async def test_images(self):
        listed = await self.call("GET", "/v1/images")
        self.assertTrue(any(IMAGE in image["repoTags"] for image in listed["images"]))
        checked = await self.call("POST", "/v1/images/check", json={"images": [IMAGE, "amaterasu-it-missing:none"]})
        self.assertIn(IMAGE, checked["present"])
        self.assertEqual(["amaterasu-it-missing:none"], checked["missing"])
        saved = subprocess.run(["docker", "save", IMAGE], capture_output=True, check=True).stdout
        loaded = await self.call("POST", "/v1/images/load", data=io.BytesIO(saved),
                                 headers={"Content-Type": "application/x-tar"})
        self.assertTrue(any(IMAGE in ref or ref.startswith("sha256:") for ref in loaded["loaded"]), loaded)

    async def exec(self, service, command):
        path = f"/v1/labs/{self.project}/exec?service={service}&cmd={command.replace(' ', '%20')}"
        output = b""
        async with self.client.ws_connect(path, headers=AUTH) as ws:
            await ws.send_str(json.dumps({"type": "resize", "cols": 100, "rows": 30}))
            async for message in ws:
                if message.type.name == "BINARY":
                    output += message.data
                elif message.type.name == "TEXT":
                    self.assertEqual("exit", json.loads(message.data)["type"])
        return output.decode(errors="replace")

    async def wait_for_logs(self, base, needle):
        logs = ""
        for _ in range(30):
            logs = (await self.call("GET", base + "/logs?service=web&tail=50"))["logs"]
            if needle in logs:
                return logs
            await asyncio.sleep(0.5)
        self.fail(f"{needle} not in logs: {logs}")


if __name__ == "__main__":
    unittest.main()
