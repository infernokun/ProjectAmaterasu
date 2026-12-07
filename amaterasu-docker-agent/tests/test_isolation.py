import unittest

from agent import firewall
from agent.config import Config
from agent.labs import lab_subnets


class FakeIptables:
    def __init__(self, present=(), fail_insert=False):
        self.present = {tuple(rule) for rule in present}
        self.fail_insert = fail_insert
        self.calls = []

    async def __call__(self, *args):
        self.calls.append(args)
        action, chain, rest = args[0], args[1], args[2:]
        if action == "-C":
            return (0 if (chain, *rest) in self.present else 1), ""
        if self.fail_insert:
            return 4, "iptables v1.8.11 (nf_tables): Could not fetch rule set generation id: Permission denied"
        self.present.add((chain, *rest[1:]))
        return 0, ""


class HostFirewallTest(unittest.IsolatedAsyncioTestCase):
    async def test_inserts_missing_rules_once(self):
        iptables = FakeIptables()
        wall = firewall.HostFirewall(Config(host_firewall=True), iptables)
        state = await wall.ensure()
        self.assertTrue(state["enforced"])
        self.assertEqual(["INPUT", "DOCKER-USER"], [rule.split()[0] for rule in state["rules"]])
        inserts = [c for c in iptables.calls if c[0] == "-I"]
        self.assertEqual(2, len(inserts))
        self.assertEqual(("-I", "INPUT", "1", "-i", "amlab+", "-m", "conntrack", "--ctstate", "NEW", "-j", "DROP"),
                         inserts[0])
        await wall.ensure()
        self.assertEqual(2, len([c for c in iptables.calls if c[0] == "-I"]))

    async def test_without_permission_it_says_why(self):
        wall = firewall.HostFirewall(Config(host_firewall=True), FakeIptables(fail_insert=True))
        state = await wall.ensure()
        self.assertFalse(state["enforced"])
        self.assertEqual(2, len(state["problems"]))
        self.assertIn("Permission denied", state["problems"][0])

    async def test_off_touches_nothing(self):
        iptables = FakeIptables()
        state = await firewall.HostFirewall(Config(host_firewall=False), iptables).ensure()
        self.assertFalse(state["enforced"])
        self.assertEqual([], iptables.calls)

    async def test_routed_labs_keep_only_the_host_rule(self):
        state = await firewall.HostFirewall(Config(host_firewall=True, isolate_networks=False), FakeIptables()).ensure()
        self.assertEqual(["INPUT"], [rule.split()[0] for rule in state["rules"]])


class AddressTest(unittest.TestCase):
    def test_advertised_address_is_reported(self):
        config = Config.from_env({"AGENT_PLAYER_ADDRESS": "0.0.0.0", "AGENT_ADVERTISED_ADDRESS": "192.168.20.11"})
        self.assertEqual("0.0.0.0", config.player_address)
        self.assertEqual("192.168.20.11", config.bastion_address)
        self.assertTrue(config.host_firewall)

    def test_player_address_alone_is_reported(self):
        self.assertEqual("192.168.20.11", Config.from_env({"AGENT_PLAYER_ADDRESS": "192.168.20.11"}).bastion_address)
        self.assertIsNone(Config.from_env({"AGENT_ADVERTISED_ADDRESS": "192.168.20.11"}).bastion_address)

    def test_a_wildcard_bind_needs_an_advertised_address(self):
        with self.assertRaises(ValueError):
            Config.from_env({"AGENT_PLAYER_ADDRESS": "0.0.0.0"})


class LabSubnetsTest(unittest.TestCase):
    def test_bastion_subnets_leave_out_the_access_network(self):
        containers = [
            {"Config": {"Labels": {"com.docker.compose.service": "jump"}},
             "NetworkSettings": {"Networks": {"p1_core": {"IPAddress": "10.200.9.2", "IPPrefixLen": 24}}}},
            {"Config": {"Labels": {"com.docker.compose.service": "bastion"}},
             "NetworkSettings": {"Networks": {
                 "p1_dmz": {"IPAddress": "10.200.3.4", "IPPrefixLen": 24},
                 "p1_amaterasu_access": {"IPAddress": "10.200.4.2", "IPPrefixLen": 24}}}},
        ]
        self.assertEqual(["10.200.3.0/24"], lab_subnets(containers, "bastion"))
        self.assertEqual([], lab_subnets(containers, "missing"))


if __name__ == "__main__":
    unittest.main()
