import json
import os
import stat
import tempfile
import textwrap
import unittest
from unittest import mock

from aiohttp.test_utils import TestClient, TestServer

from agent import usage
from agent.config import Config
from agent.server import create_app

TOKEN = "usage-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}
MIB = 1 << 20


def container(cid, name, status, labels, memory=512 * MIB, cpus=1.0, health=None, ip=None):
    state = {"Status": status, "StartedAt": "2026-12-11T10:00:00Z"}
    if health:
        state["Health"] = {"Status": health}
    return {"Id": cid, "Name": "/" + name, "State": state, "Config": {"Image": "nginx:1", "Labels": labels},
            "HostConfig": {"Memory": memory, "MemorySwap": memory, "PidsLimit": 256, "NanoCpus": int(cpus * 1e9)},
            "NetworkSettings": {"Networks": {"p1_default": {"IPAddress": ip}} if ip else {}}}


def lab_labels(project, service):
    return {"com.docker.compose.project": project, "com.docker.compose.service": service,
            "amaterasu.managed": "true", "amaterasu.tracker": project}


CONTAINERS = [
    container("aaa", "p1-web-1", "running", lab_labels("p1", "web"), health="healthy", ip="10.200.3.2"),
    container("bbb", "p1-db-1", "exited", lab_labels("p1", "db")),
    container("ccc", "grafana", "running", {"com.docker.compose.project": "monitoring",
                                            "com.docker.compose.service": "grafana"}, memory=0, cpus=0),
]
STATS = [
    {"ID": "aaa", "CPUPerc": "12.50%", "MemUsage": "64MiB / 512MiB", "MemPerc": "12.50%", "NetIO": "1.2kB / 3MB",
     "BlockIO": "0B / 4.1kB", "PIDs": "3"},
    {"ID": "ccc", "CPUPerc": "150.00%", "MemUsage": "1.5GiB / 15.6GiB", "MemPerc": "9.6%", "NetIO": "0B / 0B",
     "BlockIO": "0B / 0B", "PIDs": "12"},
]

# ps filters by label=k=v like docker; inspect prints the ids it knows and fails on the others
FAKE_DOCKER = textwrap.dedent("""\
    #!/usr/bin/env python3
    import json, os, sys
    args = sys.argv[1:]
    BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
    with open(os.path.join(BASE, "docker.log"), "a") as log:
        log.write(json.dumps(args) + "\\n")
    containers = json.load(open(os.path.join(BASE, "containers.json")))
    if args[0] == "ps":
        wanted = [args[i + 1][len("label="):] for i, a in enumerate(args) if a == "--filter"]
        for c in containers:
            labels = c["Config"]["Labels"]
            if all(labels.get(w.partition("=")[0]) == w.partition("=")[2] for w in wanted):
                print(c["Id"])
        sys.exit(0)
    if args[0] == "inspect":
        found = [c for c in containers if c["Id"] in args[1:]]
        print(json.dumps(found))
        sys.exit(0 if len(found) == len(args) - 1 else 1)
    if args[0] == "stats":
        if os.path.exists(os.path.join(BASE, "stats.fail")):
            print("Error response from daemon", file=sys.stderr)
            sys.exit(1)
        for row in json.load(open(os.path.join(BASE, "stats.json"))):
            print(json.dumps(row))
        sys.exit(0)
    sys.exit(2)
""")


class ParseTest(unittest.TestCase):
    def test_sizes(self):
        self.assertEqual(64 * MIB, usage.size("64MiB"))
        self.assertEqual(1200, usage.size("1.2kB"))
        self.assertEqual(0, usage.size("0B"))
        self.assertEqual(int(1.5 * (1 << 30)), usage.size("1.5GiB"))
        self.assertIsNone(usage.size("--"))
        self.assertEqual((1200, 3000000), usage.pair("1.2kB / 3MB"))

    def test_stats_rows(self):
        parsed = usage.parse_stats(STATS + [{"Name": "no-id"}, {"ID": "ddd", "CPUPerc": "--", "PIDs": "x"}])
        self.assertEqual({"aaa", "ccc", "ddd"}, set(parsed))
        self.assertEqual({"cpuPercent": 12.5, "memoryBytes": 64 * MIB, "memoryLimitBytes": 512 * MIB, "memoryPercent": 12.5,
                          "netRxBytes": 1200, "netTxBytes": 3000000, "blockReadBytes": 0, "blockWriteBytes": 4100,
                          "pids": 3}, parsed["aaa"])
        self.assertIsNone(parsed["ddd"]["cpuPercent"])
        self.assertIsNone(parsed["ddd"]["pids"])


class StatsApiTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = self.directory.name
        bin_dir = os.path.join(root, "bin")
        os.makedirs(bin_dir)
        fake = os.path.join(bin_dir, "docker")
        with open(fake, "w") as file:
            file.write(FAKE_DOCKER)
        os.chmod(fake, os.stat(fake).st_mode | stat.S_IXUSR)
        self.root = root
        self.write("containers.json", CONTAINERS)
        self.write("stats.json", STATS)
        env = mock.patch.dict(os.environ, {"PATH": bin_dir + os.pathsep + os.environ["PATH"]})
        env.start()
        self.addCleanup(env.stop)
        self.config = Config(data_dir=root, config_dir=root)
        self.client = TestClient(TestServer(create_app(self.config, TOKEN)))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.directory.cleanup()

    def write(self, name, data):
        with open(os.path.join(self.root, name), "w") as file:
            json.dump(data, file)

    async def get(self, path, expect=200):
        response = await self.client.get(path, headers=AUTH)
        body = await response.json()
        self.assertEqual(expect, response.status, body)
        return body

    async def test_every_container_on_the_host(self):
        body = await self.get("/v1/stats/containers")
        by_id = {c["id"]: c for c in body["containers"]}
        self.assertEqual(["ccc", "bbb", "aaa"], [c["id"] for c in body["containers"]])
        web = by_id["aaa"]
        self.assertEqual(("p1", "web", True, "p1"), (web["project"], web["service"], web["managed"], web["tracker"]))
        self.assertEqual(("running", "healthy", ["10.200.3.2"]), (web["state"], web["health"], web["ipAddresses"]))
        self.assertEqual({"memory": 512 * MIB, "memorySwap": 512 * MIB, "pids": 256, "cpus": 1.0}, web["limits"])
        self.assertEqual(12.5, web["usage"]["cpuPercent"])
        self.assertEqual(64 * MIB, web["usage"]["memoryBytes"])
        # Stopped: state and limits, no usage
        self.assertEqual("exited", by_id["bbb"]["state"])
        self.assertIsNone(by_id["bbb"]["usage"])
        self.assertIsNone(by_id["bbb"]["startedAt"])
        # Not the agent's: no tracker, unlimited
        other = by_id["ccc"]
        self.assertEqual(("monitoring", False, None), (other["project"], other["managed"], other["tracker"]))
        self.assertEqual({"memory": None, "memorySwap": None, "pids": 256, "cpus": None}, other["limits"])
        self.assertEqual(150.0, other["usage"]["cpuPercent"])

    async def test_one_copy(self):
        os.makedirs(os.path.join(self.config.labs_dir, "p2"))
        body = await self.get("/v1/labs/p1/stats")
        self.assertEqual("p1", body["project"])
        self.assertEqual({"aaa", "bbb"}, {c["id"] for c in body["containers"]})
        await self.get("/v1/labs/nope/stats", expect=404)
        await self.get("/v1/labs/Bad..Id/stats", expect=400)

    async def test_a_container_gone_before_inspect_is_left_out(self):
        self.write("containers.json", CONTAINERS)
        real = usage._inspect

        async def racing(ids, timeout):
            return await real(ids + ["gone"], timeout)

        with mock.patch.object(usage, "_inspect", racing):
            body = await self.get("/v1/stats/containers")
        self.assertEqual(3, len(body["containers"]))

    async def test_empty_host(self):
        self.write("containers.json", [])
        self.assertEqual({"containers": []}, await self.get("/v1/stats/containers"))
        with open(os.path.join(self.root, "docker.log")) as log:
            calls = [json.loads(line)[0] for line in log]
        self.assertEqual(["ps"], calls)

    async def test_stats_failure_is_a_docker_error(self):
        open(os.path.join(self.root, "stats.fail"), "w").close()
        body = await self.get("/v1/stats/containers", expect=502)
        self.assertEqual("docker_error", body["error"]["code"])


if __name__ == "__main__":
    unittest.main()
