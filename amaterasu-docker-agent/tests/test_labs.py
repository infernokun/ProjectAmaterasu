import json
import os
import tempfile
import unittest
from unittest import mock

from agent import docker, host
from agent.config import Config
from agent.errors import DiskLow, SubnetInUse
from agent.labs import Labs

SUBNET_LAB = """\
services:
  web:
    image: nginx:1
    networks: [lab]
networks:
  lab:
    ipam:
      config: [{subnet: 10.50.0.0/24}]
"""


class FakeDocker:
    """Answers docker argv by its first words; records every call."""

    def __init__(self, answers):
        self.answers = answers
        self.calls = []

    async def __call__(self, args, timeout, stdin_data=None, cwd=None):
        self.calls.append(args)
        for prefix, answer in self.answers.items():
            if tuple(args[:len(prefix)]) == prefix:
                return docker.Result(*answer)
        return docker.Result(0, "", "")


class LabsTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)

    def labs(self, answers, **config):
        fake = FakeDocker(answers)
        patcher = mock.patch.object(docker, "run", fake)
        patcher.start()
        self.addCleanup(patcher.stop)
        return Labs(Config(data_dir=self.directory.name, config_dir=self.directory.name, **config)), fake

    def copy(self, labs, project):
        os.makedirs(labs.files_dir(project))
        with open(os.path.join(labs.dir(project), "meta.json"), "w") as file:
            json.dump({"project": project, "started": True}, file)
        with open(os.path.join(labs.dir(project), "run.yaml"), "w") as file:
            file.write("services: {}\n")

    async def test_health_asks_docker_three_things_and_never_walks_the_copies(self):
        labs, fake = self.labs({("info",): (0, '{"Name": "lab-1"}', ""), ("version",): (0, '{"Version": "29"}', ""),
                                ("compose", "version"): (0, "2.40.0\n", "")})
        for project in ("a1", "b2", "c3"):
            self.copy(labs, project)
        body = await host.health(labs.config, "AB:CD", labs)
        self.assertEqual("ok", body["status"])
        self.assertEqual(3, body["managedProjects"])
        self.assertEqual({"info", "version", "compose"}, {args[0] for args in fake.calls})
        self.assertFalse(body["disk"]["low"])
        self.assertGreater(body["disk"]["availableBytes"], 0)
        self.assertNotIn("warnings", body)

    async def test_low_disk_warns_in_health_but_keeps_the_host_usable(self):
        labs, _ = self.labs({("info",): (0, "{}", ""), ("version",): (0, "{}", ""),
                             ("compose", "version"): (0, "2.40.0", "")}, min_free_disk=1 << 60)
        body = await host.health(labs.config, "", labs)
        self.assertEqual("ok", body["status"])
        self.assertTrue(body["disk"]["low"])
        self.assertIn("AGENT_MIN_FREE_DISK", body["warnings"][0])

    async def test_a_container_removed_between_ps_and_inspect_is_left_out(self):
        gone = '[{"Id": "aaa", "Name": "/p1-web-1", "State": {"Status": "running"}, ' \
               '"Config": {"Labels": {"com.docker.compose.service": "web"}}}]'
        labs, _ = self.labs({("ps",): (0, "aaa\nbbb\n", ""),
                             ("inspect",): (1, gone, "Error: No such object: bbb")})
        self.copy(labs, "p1")
        status = await labs.status("p1")
        self.assertEqual(["aaa"], [s["id"] for s in status["services"]])

    async def test_no_new_copy_below_the_disk_floor(self):
        labs, _ = self.labs({}, min_free_disk=1 << 60)
        with self.assertRaises(DiskLow) as caught:
            await labs.put("p1", {"compose": "services:\n  web:\n    image: nginx:1\n"})
        self.assertEqual(507, caught.exception.status)
        self.assertFalse(os.path.exists(labs.dir("p1")))

    async def test_an_existing_copy_is_replaced_below_the_disk_floor(self):
        labs, _ = self.labs({}, min_free_disk=1 << 60)
        self.copy(labs, "p1")
        await labs.put("p1", {"compose": "services:\n  web:\n    image: nginx:1\n"})

    async def test_a_fixed_subnet_another_network_holds_is_refused_before_anything_is_made(self):
        networks = [{"Name": "other_lab", "Labels": {"com.docker.compose.project": "other"},
                     "IPAM": {"Config": [{"Subnet": "10.50.0.0/16"}]}}]
        labs, _ = self.labs({("network", "ls"): (0, "n1\n", ""),
                             ("network", "inspect"): (0, json.dumps(networks), "")})
        with self.assertRaises(SubnetInUse) as caught:
            await labs.put("p1", {"compose": SUBNET_LAB})
        self.assertEqual("subnet_in_use", caught.exception.code)
        self.assertIn("10.50.0.0/24 overlaps 10.50.0.0/16", caught.exception.details[0])
        self.assertFalse(os.path.exists(labs.dir("p1")))

    async def test_a_copys_own_networks_do_not_clash(self):
        networks = [{"Name": "p1_lab", "Labels": {"com.docker.compose.project": "p1"},
                     "IPAM": {"Config": [{"Subnet": "10.50.0.0/24"}]}}]
        labs, _ = self.labs({("network", "ls"): (0, "n1\n", ""),
                             ("network", "inspect"): (0, json.dumps(networks), "")})
        await labs.put("p1", {"compose": SUBNET_LAB})
        self.assertTrue(os.path.exists(os.path.join(labs.dir("p1"), "run.yaml")))

    async def test_a_subnet_clash_at_up_says_so(self):
        labs, _ = self.labs({("compose",): (1, "", "failed to create network p1_lab: Error response from daemon: "
                                                  "Pool overlaps with other one on this address space")})
        self.copy(labs, "p1")
        with self.assertRaises(SubnetInUse):
            await labs.up("p1")

    async def test_down_keeps_the_lock_others_may_wait_on(self):
        labs, _ = self.labs({})
        self.copy(labs, "p1")
        lock = labs.lock("p1")
        await labs.down("p1")
        self.assertFalse(os.path.exists(labs.dir("p1")))
        self.assertIs(lock, labs.lock("p1"))
