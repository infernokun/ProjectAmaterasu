import json
import os
import tempfile
import unittest

from agent import compose, segments
from agent.config import Config
from agent.errors import BadRequest, Conflict
from agent.firewall import HostFirewall

NETWORKS = {"corp": {"ipam": {"config": [{"subnet": "10.30.0.0/24"}]}}, "plain": {}}


def config(**kw):
    base = dict(vxlan_peers=["192.168.10.11", "192.168.10.12"], vxlan_local="192.168.10.13")
    base.update(kw)
    return Config(**base)


class FakeIp:
    """ip/bridge as a dict of links: name -> {master, id, up}."""

    def __init__(self, links=None):
        self.links = links or {}
        self.calls = []

    async def __call__(self, *args):
        self.calls.append(args)
        if args[:4] == ("ip", "-j", "-d", "link"):
            name = args[-1]
            if name not in self.links:
                return 1, "", f'Device "{name}" does not exist.'
            link = self.links[name]
            out = {"ifname": name, "flags": ["UP"] if link.get("up") else [], "master": link.get("master"),
                   "linkinfo": {"info_data": {"id": link.get("id")}}}
            return 0, json.dumps([out]), ""
        if args[:3] == ("ip", "link", "add"):
            self.links[args[3]] = {"id": int(args[args.index("id") + 1]), "fdb": []}
        elif args[:3] == ("ip", "link", "del"):
            self.links.pop(args[3], None)
        elif args[:3] == ("bridge", "fdb", "append"):
            self.links[args[5]]["fdb"].append(args[7])
        elif args[:3] == ("ip", "link", "set"):
            link = self.links[args[3]]
            link["master"] = args[args.index("master") + 1]
            link["up"] = "up" in args
        return 0, "", ""


class ValidateTest(unittest.TestCase):
    def test_normalizes_a_good_segment(self):
        got = segments.validate([{"network": "corp", "vni": 20001, "peers": ["192.168.10.11", "192.168.10.11"]}],
                                NETWORKS, config())
        self.assertEqual([{"network": "corp", "vni": 20001, "peers": ["192.168.10.11"]}], got)

    def test_refuses_what_it_should(self):
        cases = {
            "peer outside the allowlist": [{"network": "corp", "vni": 1, "peers": ["10.0.0.5"]}],
            "unknown network": [{"network": "nope", "vni": 1, "peers": ["192.168.10.11"]}],
            "no fixed subnet": [{"network": "plain", "vni": 1, "peers": ["192.168.10.11"]}],
            "vni out of range": [{"network": "corp", "vni": 0, "peers": ["192.168.10.11"]}],
            "vni not an int": [{"network": "corp", "vni": "5", "peers": ["192.168.10.11"]}],
            "no peers": [{"network": "corp", "vni": 5, "peers": []}],
            "twice": [{"network": "corp", "vni": 5, "peers": ["192.168.10.11"]},
                      {"network": "corp", "vni": 6, "peers": ["192.168.10.11"]}],
        }
        for why, value in cases.items():
            with self.subTest(why), self.assertRaises(BadRequest):
                segments.validate(value, NETWORKS, config())

    def test_a_host_without_peers_refuses_segments(self):
        with self.assertRaises(BadRequest):
            segments.validate([{"network": "corp", "vni": 1, "peers": ["192.168.10.11"]}], NETWORKS, Config())
        self.assertEqual([], segments.validate(None, NETWORKS, Config()))

    def test_a_vni_is_one_copy_per_host(self):
        other = ("copy-b", {"segments": [{"network": "corp", "vni": 7, "peers": []}]})
        with self.assertRaises(Conflict):
            segments.check_vnis("copy-a", [{"network": "x", "vni": 7, "peers": []}], [other])
        segments.check_vnis("copy-b", [{"network": "x", "vni": 7, "peers": []}], [other])


class DeviceTest(unittest.IsolatedAsyncioTestCase):
    SEG = {"network": "corp", "vni": 20001, "peers": ["192.168.10.11", "192.168.10.12"]}

    async def test_creates_the_port_with_one_fdb_entry_per_peer(self):
        ip = FakeIp({"amlabbridge": {"up": True}})
        name = await segments.Segments(config(), ip).ensure("copy", self.SEG, "amlabbridge")
        self.assertTrue(name.startswith("amvx") and len(name) <= 15)
        link = ip.links[name]
        self.assertEqual((20001, "amlabbridge", True), (link["id"], link["master"], link["up"]))
        self.assertEqual(["192.168.10.11", "192.168.10.12"], link["fdb"])
        add = next(c for c in ip.calls if c[:3] == ("ip", "link", "add"))
        self.assertIn("nolearning", add)
        self.assertEqual("192.168.10.13", add[add.index("local") + 1])
        self.assertIn("1450", next(c for c in ip.calls if c[:3] == ("ip", "link", "set")))

    async def test_a_healthy_port_is_left_alone_and_a_wrong_one_rebuilt(self):
        name = segments.device_name("copy", "corp")
        ip = FakeIp({"amlabbridge": {"up": True}, name: {"id": 20001, "master": "amlabbridge", "up": True}})
        await segments.Segments(config(), ip).ensure("copy", self.SEG, "amlabbridge")
        self.assertFalse([c for c in ip.calls if c[1] == "link" and c[2] in ("add", "del")])
        ip.links[name]["id"] = 99
        await segments.Segments(config(), ip).ensure("copy", self.SEG, "amlabbridge")
        self.assertEqual(20001, ip.links[name]["id"])

    async def test_no_bridge_no_port(self):
        with self.assertRaises(RuntimeError):
            await segments.Segments(config(), FakeIp()).ensure("copy", self.SEG, "amlabbridge")

    async def test_remove(self):
        name = segments.device_name("copy", "corp")
        ip = FakeIp({name: {"id": 1}})
        await segments.Segments(config(), ip).remove("copy", [self.SEG])
        self.assertNotIn(name, ip.links)


class RewriteTest(unittest.TestCase):
    def test_segment_networks_get_the_vxlan_mtu(self):
        text = ("services:\n  a:\n    image: alpine\n    networks: [corp, plain]\n"
                "networks:\n  corp:\n    ipam:\n      config:\n        - subnet: 10.30.0.0/24\n  plain: {}\n")
        with tempfile.TemporaryDirectory() as d:
            data = compose.rewrite(text, "copy", os.path.join(d, "copy"), config(), segments={"corp"}).data
        self.assertEqual("1450", data["networks"]["corp"]["driver_opts"]["com.docker.network.driver.mtu"])
        self.assertNotIn("com.docker.network.driver.mtu", data["networks"]["plain"]["driver_opts"])


class FirewallTest(unittest.IsolatedAsyncioTestCase):
    async def test_vxlan_is_let_in_from_the_peers_only(self):
        calls = []

        async def iptables(*args):
            calls.append(args)
            return (1 if args[0] == "-C" else 0), ""

        state = await HostFirewall(config(host_firewall=True), iptables).ensure()
        vxlan = [r for r in state["rules"] if "4789" in r]
        self.assertEqual(["INPUT -p udp -s 192.168.10.11 -d 192.168.10.13 --dport 4789 -j ACCEPT",
                          "INPUT -p udp -s 192.168.10.12 -d 192.168.10.13 --dport 4789 -j ACCEPT"], vxlan)
        self.assertEqual([], [r for r in state["rules"] if "4789" in r and "-s" not in r])


class ConfigTest(unittest.TestCase):
    def test_local_defaults_to_the_listen_address(self):
        c = Config.from_env({"AGENT_LISTEN": "192.168.10.13", "AGENT_VXLAN_PEERS": "192.168.10.11, 192.168.10.12"})
        self.assertEqual(("192.168.10.13", ["192.168.10.11", "192.168.10.12"]), (c.vxlan_local, c.vxlan_peers))
        self.assertIsNone(Config.from_env({}).vxlan_local)
        with self.assertRaises(ValueError):
            Config.from_env({"AGENT_VXLAN_PEERS": "not-an-ip"})
