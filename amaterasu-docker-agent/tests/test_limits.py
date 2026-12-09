import unittest

import yaml

from agent import compose, limits
from agent.config import Config
from agent.errors import PolicyViolation

DIR = "/var/lib/amaterasu-agent/labs/p1"
MIB, GIB = 1 << 20, 1 << 30


def text(body):
    return "services:\n  web:\n    image: nginx:1\n" + "".join(f"    {line}\n" for line in body.splitlines())


def rewrite(body, **config):
    return compose.rewrite(text(body), "p1", DIR, Config(**config))


class DefaultsTest(unittest.TestCase):
    def test_defaults_fill_every_service(self):
        result = rewrite("")
        web = result.data["services"]["web"]
        self.assertEqual(("512m", "512m", 256, 1.0), (web["mem_limit"], web["memswap_limit"], web["pids_limit"], web["cpus"]))
        self.assertNotIn("deploy", web)
        self.assertEqual({"web": {"memory": 512 * MIB, "memorySwap": 512 * MIB, "pids": 256, "cpus": 1.0}}, result.limits)
        self.assertEqual(result.data, yaml.safe_load(result.yaml))

    def test_configured_defaults(self):
        web = rewrite("", default_mem=256 * MIB, default_pids=64, default_cpus=0.5).data["services"]["web"]
        self.assertEqual(("256m", "256m", 64, 0.5), (web["mem_limit"], web["memswap_limit"], web["pids_limit"], web["cpus"]))

    def test_lab_values_kept(self):
        result = rewrite("mem_limit: 1g\npids_limit: 1000\ncpus: '2'")
        web = result.data["services"]["web"]
        self.assertEqual(("1g", "1g", 1000, "2"), (web["mem_limit"], web["memswap_limit"], web["pids_limit"], web["cpus"]))
        self.assertEqual({"memory": GIB, "memorySwap": GIB, "pids": 1000, "cpus": 2.0}, result.limits["web"])

    def test_lab_swap_kept(self):
        result = rewrite("mem_limit: 512m\nmemswap_limit: 1g")
        self.assertEqual("1g", result.data["services"]["web"]["memswap_limit"])
        self.assertEqual(GIB, result.limits["web"]["memorySwap"])

    def test_deploy_limits_filled_not_doubled(self):
        result = rewrite("deploy:\n  resources:\n    limits: {memory: 2g}")
        web = result.data["services"]["web"]
        self.assertEqual({"memory": "2g", "pids": 256, "cpus": 1.0}, web["deploy"]["resources"]["limits"])
        for key in ("mem_limit", "pids_limit", "cpus"):
            self.assertNotIn(key, web)
        self.assertEqual("2g", web["memswap_limit"])
        self.assertEqual({"memory": 2 * GIB, "memorySwap": 2 * GIB, "pids": 256, "cpus": 1.0}, result.limits["web"])

    def test_deploy_limits_take_short_keys_alongside(self):
        web = rewrite("pids_limit: 100\ndeploy:\n  resources:\n    limits: {cpus: '0.5'}").data["services"]["web"]
        self.assertEqual({"memory": "512m", "pids": 100, "cpus": 0.5}, web["deploy"]["resources"]["limits"])

    def test_cpu_quota_instead_of_cpus(self):
        result = rewrite("cpu_quota: 50000")
        self.assertNotIn("cpus", result.data["services"]["web"])
        self.assertEqual(0.5, result.limits["web"]["cpus"])
        period = rewrite("cpu_period: 50000").data["services"]["web"]
        self.assertEqual(50000, period["cpu_quota"])
        self.assertNotIn("cpus", period)


class MaximaTest(unittest.TestCase):
    def refused(self, body, **config):
        with self.assertRaises(PolicyViolation) as caught:
            rewrite(body, **config)
        return caught.exception.details

    def test_over_max_refused(self):
        cases = {
            "mem_limit: 8g": "mem_limit 8g is over the agent's maximum 4g (AGENT_MAX_MEM)",
            "memswap_limit: 5g": "memswap_limit 5g is over",
            "pids_limit: 5000": "pids_limit 5000 is over the agent's maximum 4096",
            "cpus: 8": "cpus 8 is over the agent's maximum 4",
            "cpu_quota: 500000": "cpu_quota 500000 is over",
            "deploy: {resources: {limits: {memory: 6g}}}": "deploy.resources.limits.memory 6g is over",
            "deploy: {resources: {limits: {pids: 9999}}}": "deploy.resources.limits.pids 9999 is over",
            "deploy: {resources: {limits: {cpus: '4.5'}}}": "deploy.resources.limits.cpus 4.5 is over",
        }
        for body, expected in cases.items():
            with self.subTest(body):
                self.assertTrue(any(expected in p for p in self.refused(body)), self.refused(body))

    def test_unlimited_refused(self):
        for body in ("pids_limit: -1", "pids_limit: 0", "mem_limit: 0", "memswap_limit: -1", "mem_limit: lots",
                     "cpus: 0", "cpu_quota: -1", "deploy: {resources: {limits: {pids: -1}}}",
                     "deploy: {resources: {limits: []}}"):
            with self.subTest(body):
                self.assertTrue(self.refused(body))

    def test_configured_maxima(self):
        self.assertTrue(self.refused("mem_limit: 2g", max_mem=GIB))
        self.assertEqual(8 * GIB, rewrite("mem_limit: 8g", max_mem=8 * GIB).limits["web"]["memory"])

    def test_at_max_allowed(self):
        self.assertEqual({"memory": 4 * GIB, "memorySwap": 4 * GIB, "pids": 4096, "cpus": 4.0},
                         rewrite("mem_limit: 4g\npids_limit: 4096\ncpus: 4").limits["web"])


class ParseTest(unittest.TestCase):
    def test_sizes(self):
        cases = {"512m": 512 * MIB, "512M": 512 * MIB, "1g": GIB, "1GiB": GIB, "1gb": GIB, "1.5g": GIB * 3 // 2,
                 "1024": 1024, 2048: 2048, "64k": 65536, "x": None, "": None, "-1": None, True: None}
        for value, expected in cases.items():
            with self.subTest(value):
                self.assertEqual(expected, limits.parse_bytes(value))

    def test_format(self):
        self.assertEqual(["4g", "512m", "64k", "1000"], [limits.format_bytes(n) for n in (4 * GIB, 512 * MIB, 65536, 1000)])

    def test_from_inspect(self):
        self.assertEqual({"memory": None, "memorySwap": None, "pids": None, "cpus": None},
                         limits.from_inspect({"Memory": 0, "MemorySwap": 0, "PidsLimit": None, "NanoCpus": 0}))
        self.assertEqual(0.5, limits.from_inspect({"CpuQuota": 50000, "CpuPeriod": 100000})["cpus"])


class ConfigTest(unittest.TestCase):
    def test_env(self):
        config = Config.from_env({"AGENT_DEFAULT_MEM": "256m", "AGENT_DEFAULT_PIDS": "128", "AGENT_DEFAULT_CPUS": "0.5",
                                  "AGENT_MAX_MEM": "8g", "AGENT_MAX_PIDS": "1024", "AGENT_MAX_CPUS": "2"})
        self.assertEqual((256 * MIB, 128, 0.5, 8 * GIB, 1024, 2.0),
                         (config.default_mem, config.default_pids, config.default_cpus,
                          config.max_mem, config.max_pids, config.max_cpus))
        defaults = Config.from_env({})
        self.assertEqual((512 * MIB, 256, 1.0, 4 * GIB, 4096, 4.0),
                         (defaults.default_mem, defaults.default_pids, defaults.default_cpus,
                          defaults.max_mem, defaults.max_pids, defaults.max_cpus))

    def test_bad_env(self):
        for env in ({"AGENT_DEFAULT_MEM": "lots"}, {"AGENT_DEFAULT_PIDS": "0"}, {"AGENT_MAX_CPUS": "-1"},
                    {"AGENT_DEFAULT_MEM": "8g"}, {"AGENT_DEFAULT_PIDS": "5000"}, {"AGENT_DEFAULT_CPUS": "4", "AGENT_MAX_CPUS": "2"}):
            with self.subTest(env), self.assertRaises(ValueError):
                Config.from_env(env)


if __name__ == "__main__":
    unittest.main()
