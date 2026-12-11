import unittest

import yaml

from agent import compose
from agent.config import Config
from agent.errors import InvalidCompose, PolicyViolation

DIR = "/var/lib/amaterasu-agent/labs/p1"
FILES = DIR + "/files"


def problems(text, **config):
    return compose.check_policy(compose.load(text), Config(**config))


def service(body):
    return "services:\n  web:\n    image: nginx:1\n" + "".join(f"    {line}\n" for line in body.splitlines())


class PolicyTest(unittest.TestCase):
    def test_plain_file_passes(self):
        self.assertEqual([], problems(service("volumes:\n  - ./site:/srv\n  - data:/data\ncap_add: [NET_ADMIN]")))

    def test_refuses_host_access(self):
        cases = {
            "privileged: true": "privileged",
            "network_mode: host": "network_mode: host",
            "network_mode: container:abc": "network_mode: container:abc",
            "pid: host": "pid: host",
            "ipc: host": "ipc: host",
            "userns_mode: host": "userns_mode",
            "devices: ['/dev/sda:/dev/sda']": "devices",
            "cap_add: [SYS_ADMIN]": "SYS_ADMIN",
            "cap_add: [ALL]": "ALL",
            "security_opt: ['seccomp:unconfined']": "unconfined",
            "security_opt: ['label=disable']": "label=disable",
            "runtime: sysbox-runc": "runtime",
            "cgroup_parent: x": "cgroup_parent",
            "volumes: ['/var/run/docker.sock:/var/run/docker.sock']": "docker.sock",
            "volumes: ['/run/containerd/containerd.sock:/c.sock']": "containerd",
            "volumes: [{type: bind, source: /var/run/docker.sock, target: /s}]": "docker.sock",
            "volumes: [{type: npipe, source: x, target: /s}]": "npipe",
            "volumes_from: ['container:other']": "volumes_from",
            "external_links: [db]": "external_links",
            "extends: {file: other.yml, service: x}": "extends",
            "build: .": "build",
            "env_file: /etc/shadow": "env_file",
            "labels: {amaterasu.managed: 'false'}": "reserved",
            "use_api_socket: true": "use_api_socket",
            "provider: {type: model}": "provider",
            "gpus: all": "gpus",
            "deploy: {resources: {reservations: {devices: [{capabilities: [gpu]}]}}}": "device reservations",
        }
        for body, expected in cases.items():
            with self.subTest(body):
                found = problems(service(body))
                self.assertTrue(any(expected in p for p in found), found)

    def test_cap_allowlist_extends(self):
        self.assertEqual([], problems(service("cap_add: [CAP_SYS_TIME]"), cap_allowlist=["SYS_TIME"]))

    def test_refuses_dangerous_definitions(self):
        cases = {
            "networks:\n  n:\n    driver: macvlan\n": "driver macvlan",
            "networks:\n  n:\n    external: true\n": "external",
            "networks:\n  n:\n    driver_opts: {a: b}\n": "driver_opts",
            "networks:\n  n:\n    ipam:\n      config:\n        - subnet: 192.168.20.0/25\n": "overlaps",
            "volumes:\n  v:\n    driver_opts: {type: none, o: bind, device: /etc}\n": "driver_opts",
            "volumes:\n  v:\n    driver: nfs\n": "driver nfs",
            "secrets:\n  s:\n    file: /etc/shadow\n": "file",
            "secrets:\n  s:\n    environment: AGENT_TOKEN\n": "environment",
            "include:\n  - other.yml\n": "include",
            "networks:\n  amaterasu_access: {}\n": "reserved",
        }
        for extra, expected in cases.items():
            with self.subTest(extra):
                found = problems(service("") + extra)
                self.assertTrue(any(expected in p for p in found), found)

    def test_allows_subnet_outside_reserved(self):
        text = service("") + "networks:\n  n:\n    ipam:\n      config:\n        - subnet: 172.30.5.0/24\n"
        self.assertEqual([], problems(text))

    def test_one_bastion(self):
        text = ("services:\n  a:\n    image: x\n    labels: {amaterasu.bastion: 'true'}\n"
                "  b:\n    image: x\n    labels: ['amaterasu.bastion=true']\n")
        self.assertTrue(any("only one service" in p for p in problems(text)))

    def test_one_runner(self):
        text = ("services:\n  a:\n    image: x\n    labels: {amaterasu.runner: 'true'}\n"
                "  b:\n    image: x\n    labels: ['amaterasu.runner=True']\n")
        self.assertTrue(any("only one service may be labelled amaterasu.runner" in p for p in problems(text)))

    def test_unknown_key_refused(self):
        self.assertTrue(any("not supported" in p for p in problems(service("frobnicate: 1"))))

    def test_load_errors(self):
        for text in ("", "[1, 2]", "services: {}", "a: [", "x" * (compose.MAX_COMPOSE_BYTES + 1)):
            with self.subTest(text[:20]), self.assertRaises(InvalidCompose):
                compose.load(text)


class RewriteTest(unittest.TestCase):
    def rewrite(self, text, **kwargs):
        config = Config(**kwargs.pop("config", {}))
        return compose.rewrite(text, "p1", DIR, config, **kwargs)

    def test_drops_ports_and_names_and_labels_everything(self):
        text = service("container_name: fixed\nports: ['80:80']") + \
            "networks:\n  back:\n    name: fixed-net\nvolumes:\n  data:\n    name: fixed-vol\n"
        result = self.rewrite(text)
        web = result.data["services"]["web"]
        self.assertNotIn("ports", web)
        self.assertNotIn("container_name", web)
        self.assertEqual("never", web["pull_policy"])
        self.assertEqual({"amaterasu.managed": "true", "amaterasu.tracker": "p1"}, web["labels"])
        self.assertNotIn("name", result.data["networks"]["back"])
        self.assertNotIn("name", result.data["volumes"]["data"])
        self.assertEqual("p1", result.data["volumes"]["data"]["labels"]["amaterasu.tracker"])
        self.assertEqual(2, len(result.warnings))
        self.assertEqual(["nginx:1"], result.images)

    def test_logs_rotate_unless_the_lab_sizes_them(self):
        web = self.rewrite(service("")).data["services"]["web"]
        self.assertEqual({"driver": "json-file", "options": {"max-size": "10m", "max-file": "3"}}, web["logging"])
        web = self.rewrite(service("logging: {driver: local, options: {max-size: 50m}}")).data["services"]["web"]
        self.assertEqual({"driver": "local", "options": {"max-size": "50m", "max-file": "3"}}, web["logging"])
        web = self.rewrite(service("logging: {driver: none}")).data["services"]["web"]
        self.assertEqual({"driver": "none"}, web["logging"])

    def test_container_disk_only_when_configured(self):
        self.assertNotIn("storage_opt", self.rewrite(service("")).data["services"]["web"])
        web = self.rewrite(service(""), config={"container_disk": 2 << 30}).data["services"]["web"]
        self.assertEqual({"size": "2g"}, web["storage_opt"])
        self.assertTrue(problems(service("storage_opt: {size: 1g}")))

    def test_runner_label_kept(self):
        result = self.rewrite(service("labels: {amaterasu.runner: 'True'}"))
        self.assertEqual("true", result.data["services"]["web"]["labels"]["amaterasu.runner"])

    def test_binds_move_into_files(self):
        text = service("volumes:\n  - ./site:/srv:ro\n  - /etc/app/conf.ini:/c.ini\n  - ~/x:/x\n"
                       "  - ../../up:/up\n  - data:/data\n  - {type: bind, source: rel, target: /r}")
        result = self.rewrite(text)
        volumes = result.data["services"]["web"]["volumes"]
        self.assertEqual(f"{FILES}/site:/srv:ro", volumes[0])
        self.assertEqual(f"{FILES}/_root/etc/app/conf.ini:/c.ini", volumes[1])
        self.assertEqual(f"{FILES}/_home/x:/x", volumes[2])
        self.assertEqual(f"{FILES}/up:/up", volumes[3])
        self.assertEqual("data:/data", volumes[4])
        self.assertEqual(f"{FILES}/rel", volumes[5]["source"])
        self.assertTrue(all(b.startswith(FILES + "/") for b in result.bind_sources))
        self.assertEqual(5, len(result.bind_sources))

    def test_env_file_and_secret_files_move_into_files(self):
        text = service("env_file: [app.env, {path: ./other.env, required: false}]") + \
            "secrets:\n  s:\n    file: ./secret.txt\n"
        result = self.rewrite(text)
        self.assertEqual([f"{FILES}/app.env", {"path": f"{FILES}/other.env", "required": False}],
                         result.data["services"]["web"]["env_file"])
        self.assertEqual(f"{FILES}/secret.txt", result.data["secrets"]["s"]["file"])

    def test_networks_internal(self):
        text = "services:\n  a:\n    image: x\n  b:\n    image: x\n    networks: [back]\nnetworks:\n  back: {}\n"
        result = self.rewrite(text)
        self.assertTrue(result.data["networks"]["back"]["internal"])
        self.assertTrue(result.data["networks"]["default"]["internal"])
        off = self.rewrite(text, config={"isolate_networks": False})
        self.assertNotIn("internal", off.data["networks"]["back"])
        self.assertNotIn("internal", off.data["networks"]["default"])

    def test_every_network_gets_a_named_bridge_for_the_host_rules(self):
        text = ("services:\n  entry:\n    image: sshd\n    labels: {amaterasu.bastion: 'true'}\n    networks: [back]\n"
                "  a:\n    image: x\nnetworks:\n  back: {}\n")
        result = self.rewrite(text, bastion_port=22007, config={"player_address": "192.168.20.11"})
        names = {key: net["driver_opts"]["com.docker.network.bridge.name"] for key, net in result.data["networks"].items()}
        self.assertEqual({"back", "default", compose.ACCESS_NETWORK}, set(names))
        self.assertTrue(all(name.startswith("amlab") and len(name) <= 15 for name in names.values()), names)
        self.assertEqual(3, len(set(names.values())))
        self.assertNotEqual(names["back"], compose.bridge_name("p2", "back"))
        access = result.data["networks"][compose.ACCESS_NETWORK]["driver_opts"]
        self.assertEqual("false", access["com.docker.network.bridge.enable_ip_masquerade"])

    def test_bastion_published_with_credentials(self):
        text = ("services:\n  entry:\n    image: sshd\n    labels: {amaterasu.bastion: 'true'}\n"
                "    environment: [FOO=1]\n    ports: ['2222:22']\n    networks: [back]\n"
                "  target:\n    image: x\n    networks: [back]\nnetworks:\n  back: {}\n")
        result = self.rewrite(text, bastion_port=22007, credentials={"user": "red", "password": "pw"},
                              config={"player_address": "192.168.20.11"})
        entry = result.data["services"]["entry"]
        self.assertEqual("entry", result.bastion_service)
        self.assertEqual([{"target": 22, "published": "22007", "host_ip": "192.168.20.11", "protocol": "tcp"}],
                         entry["ports"])
        self.assertEqual({"FOO": "1", "AMATERASU_USER": "red", "AMATERASU_PASSWORD": "pw"}, entry["environment"])
        self.assertEqual(["back", compose.ACCESS_NETWORK], entry["networks"])
        access = result.data["networks"][compose.ACCESS_NETWORK]
        self.assertEqual("false", access["driver_opts"]["com.docker.network.bridge.enable_ip_masquerade"])
        self.assertNotIn("internal", access)
        self.assertNotIn("ports", result.data["services"]["target"])
        self.assertTrue(result.data["networks"]["back"]["internal"])

    def test_bastion_not_published_without_player_address(self):
        text = "services:\n  entry:\n    image: sshd\n    labels: ['amaterasu.bastion=true']\n"
        result = self.rewrite(text, bastion_port=22007)
        self.assertNotIn("ports", result.data["services"]["entry"])
        self.assertNotIn(compose.ACCESS_NETWORK, result.data.get("networks", {}))

    def test_policy_runs_before_rewrite(self):
        with self.assertRaises(PolicyViolation) as caught:
            self.rewrite(service("privileged: true\nvolumes: ['/var/run/docker.sock:/s']"))
        self.assertEqual(2, len(caught.exception.details))

    def test_output_is_yaml(self):
        result = self.rewrite(service("volumes: ['./a.conf:/a.conf']"))
        self.assertEqual(result.data, yaml.safe_load(result.yaml))

    def test_safe_relative(self):
        self.assertEqual("a/b", compose.safe_relative("a/./b"))
        for bad in ("/etc/x", "../x", "a/../../x", "", ".", "a\x00b", None):
            self.assertIsNone(compose.safe_relative(bad), bad)


if __name__ == "__main__":
    unittest.main()
