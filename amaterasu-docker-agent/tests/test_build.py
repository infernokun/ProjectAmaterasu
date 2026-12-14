import io
import os
import subprocess
import tarfile
import tempfile
import unittest
import uuid

from aiohttp.test_utils import TestClient, TestServer

from agent.build import build_script, check_tag, dockerfile, read_manifest, unpack
from agent.config import Config
from agent.errors import BadRequest, PolicyViolation, TooLarge
from agent.server import create_app
from tests.test_integration import AUTH, IMAGE, TOKEN, docker_ready


def context(entries, links=()):
    """A tar of {name: bytes or None (a folder)}, plus (name, target) symlinks."""
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w") as tar:
        for name, data in entries.items():
            info = tarfile.TarInfo(name)
            if data is None:
                info.type, info.mode = tarfile.DIRTYPE, 0o755
                tar.addfile(info)
            else:
                info.size, info.mode = len(data), 0o644
                tar.addfile(info, io.BytesIO(data))
        for name, target in links:
            info = tarfile.TarInfo(name)
            info.type, info.linkname = tarfile.SYMTYPE, target
            tar.addfile(info)
    return buffer.getvalue()


class UnpackTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.out = os.path.join(self.directory.name, "out")
        os.makedirs(self.out)

    def tearDown(self):
        self.directory.cleanup()

    def unpack(self, data, limit=1 << 20):
        path = os.path.join(self.directory.name, "c.tar")
        with open(path, "wb") as file:
            file.write(data)
        unpack(path, self.out, limit)

    def test_keeps_root_setup_and_manifest(self):
        self.unpack(context({"./root/srv/a.txt": b"a", "setup.sh": b"echo hi", "amaterasu-build.json": b"{}"}))
        self.assertTrue(os.path.isfile(os.path.join(self.out, "root/srv/a.txt")))
        self.assertTrue(os.path.isfile(os.path.join(self.out, "setup.sh")))

    def test_makes_an_empty_root(self):
        self.unpack(context({"setup.sh": b"true"}))
        self.assertTrue(os.path.isdir(os.path.join(self.out, "root")))

    def test_refuses_other_entries_links_and_escapes(self):
        with self.assertRaises(BadRequest):
            self.unpack(context({"Dockerfile": b"FROM x"}))
        with self.assertRaises(PolicyViolation):
            self.unpack(context({}, links=[("root/etc/shadow", "/etc/shadow")]))
        with self.assertRaises(Exception):
            self.unpack(context({"root/../../escape": b"x"}))
        self.assertFalse(os.path.exists(os.path.join(self.directory.name, "escape")))

    def test_size_limit(self):
        with self.assertRaises(TooLarge):
            self.unpack(context({"root/big": b"x" * 2048}), limit=1024)

    def test_not_a_tar(self):
        with self.assertRaises(BadRequest):
            self.unpack(b"not a tar at all" * 100)


class ManifestTest(unittest.TestCase):
    def manifest(self, text):
        with tempfile.TemporaryDirectory() as directory:
            with open(os.path.join(directory, "amaterasu-build.json"), "w") as file:
                file.write(text)
            return read_manifest(directory)

    def test_defaults_and_checks(self):
        files = self.manifest('{"files": [{"path": "/srv/a b.txt", "owner": "player", "mode": "4755"}, '
                              '{"path": "/srv/c"}]}')
        self.assertEqual({"path": "/srv/a b.txt", "owner": "player", "group": "player", "mode": "4755"}, files[0])
        self.assertEqual("root", files[1]["owner"])
        for bad in ('{"files": [{"path": "srv/rel"}]}', '{"files": [{"path": "/srv/../etc"}]}',
                    '{"files": [{"path": "/a", "owner": "x; rm -rf /"}]}', '{"files": [{"path": "/a", "mode": "999"}]}',
                    'not json'):
            with self.assertRaises(BadRequest, msg=bad):
                self.manifest(bad)

    def test_script_quotes_paths_and_runs_setup_last(self):
        script = build_script([{"path": "/srv/a b'c", "owner": "player", "group": "player", "mode": "0640"}], True)
        self.assertIn("chown player:player '/srv/a b'\"'\"'c'", script)
        self.assertIn("chmod 0640", script)
        self.assertLess(script.index("chmod 0640"), script.index("setup.sh;"))
        self.assertNotIn("setup.sh", build_script([], False))

    def test_dockerfile_and_tags(self):
        self.assertTrue(dockerfile("amaterasu-labs/base-linux:1.0").startswith("FROM amaterasu-labs/base-linux:1.0\n"))
        check_tag("amaterasu-built/kestrel-web:3")
        for bad in ("nginx:latest", "amaterasu-built/Upper:1", "amaterasu-built/x", "amaterasu-built/x:1 --rm"):
            with self.assertRaises(BadRequest, msg=bad):
                check_tag(bad)


@unittest.skipUnless(docker_ready(), f"needs a Docker daemon and {IMAGE}")
class BuildIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.data = tempfile.mkdtemp(prefix="amaterasu-it-")
        self.client = TestClient(TestServer(create_app(Config(data_dir=self.data, config_dir=self.data), TOKEN)))
        await self.client.start_server()
        suffix = uuid.uuid4().hex[:8]
        self.base = f"amaterasu-it-base:{suffix}"
        self.tag = f"amaterasu-built/it-{suffix}:1"
        subprocess.run(["docker", "build", "-q", "-t", self.base, "-"], check=True, capture_output=True,
                       input=f"FROM {IMAGE}\nRUN adduser -D player\nLABEL amaterasu.base=it\n".encode())

    async def asyncTearDown(self):
        await self.client.close()
        subprocess.run(["docker", "image", "rm", "-f", self.tag, self.base], capture_output=True)
        subprocess.run(["rm", "-rf", self.data])

    async def post(self, data, base=None, tag=None):
        response = await self.client.post(
            f"/v1/images/build?base={base or self.base}&tag={tag or self.tag}", data=data,
            headers={**AUTH, "Content-Type": "application/x-tar"})
        return response.status, await response.json()

    def run_in(self, command):
        return subprocess.run(["docker", "run", "--rm", "--network", "none", self.tag, "sh", "-c", command],
                              capture_output=True, text=True, check=True).stdout

    async def test_builds_with_files_owners_and_setup(self):
        status, body = await self.post(context({
            "root/home/player/notes.txt": b"secret notes",
            "root/usr/local/bin/helper": b"#!/bin/sh\necho helped",
            "setup.sh": b"#!/bin/sh\necho planted > /root/flag\nwget -q -T 3 http://example.com -O /dev/null "
                        b"&& echo online > /net || echo offline > /net\n",
            "amaterasu-build.json": b'{"files": [{"path": "/home/player/notes.txt", "owner": "player", "mode": "0600"},'
                                    b' {"path": "/usr/local/bin/helper", "mode": "4755"}]}',
        }))
        self.assertEqual(200, status, body)
        self.assertEqual(self.tag, body["image"])
        self.assertEqual("it", body["baseLabels"]["amaterasu.base"])
        out = self.run_in("stat -c '%U %a' /home/player/notes.txt /usr/local/bin/helper; cat /root/flag /net")
        self.assertEqual(["player 600", "root 4755", "planted", "offline"], out.split("\n")[:4])
        listed = (await (await self.client.get("/v1/images", headers=AUTH)).json())["images"]
        built = next(i for i in listed if self.tag in i["repoTags"])
        self.assertEqual(self.base, built["labels"]["amaterasu.built-from"])

        response = await self.client.delete(f"/v1/images?ref={self.tag}", headers=AUTH)
        self.assertEqual(200, response.status, await response.json())

    async def test_failures(self):
        status, body = await self.post(context({"setup.sh": b"echo about-to-fail; exit 3"}))
        self.assertEqual(422, status, body)
        self.assertEqual("build_failed", body["error"]["code"])
        self.assertTrue(any("about-to-fail" in line for line in body["error"]["details"]), body)
        status, body = await self.post(context({"setup.sh": b"true"}), base=IMAGE)
        self.assertEqual(422, status, body)
        self.assertEqual("policy_violation", body["error"]["code"])
        status, body = await self.post(context({"setup.sh": b"true"}), base="amaterasu-it-missing:none")
        self.assertEqual(404, status, body)
        response = await self.client.delete(f"/v1/images?ref={IMAGE}", headers=AUTH)
        self.assertEqual(400, response.status)


if __name__ == "__main__":
    unittest.main()
