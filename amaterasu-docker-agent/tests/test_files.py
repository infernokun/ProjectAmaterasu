import base64
import os
import tempfile
import unittest

from agent.config import Config
from agent.errors import BadRequest
from agent.host import meminfo, os_name, parse_loaded
from agent.labs import Labs, lab_state, parse_inspect


def b64(text):
    return base64.b64encode(text.encode()).decode()


class WriteFileTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.labs = Labs(Config(data_dir=self.directory.name))
        os.makedirs(self.labs.files_dir("p1"))
        self.files = self.labs.files_dir("p1")

    def tearDown(self):
        self.directory.cleanup()

    def test_writes_relative_and_absolute_paths(self):
        self.labs._write_file("p1", "site/index.html", b64("hi"), "0640")
        self.labs._write_file("p1", self.files + "/conf/app.ini", b64("x=1"))
        with open(os.path.join(self.files, "site/index.html")) as file:
            self.assertEqual("hi", file.read())
        self.assertEqual(0o640, os.stat(os.path.join(self.files, "site/index.html")).st_mode & 0o777)
        self.assertTrue(os.path.exists(os.path.join(self.files, "conf/app.ini")))

    def test_refuses_escapes(self):
        for path in ("../x", "/etc/passwd", self.files + "/../x", "", "a/../../x"):
            with self.subTest(path), self.assertRaises(BadRequest):
                self.labs._write_file("p1", path, b64("x"))

    def test_refuses_symlinks(self):
        outside = tempfile.mkdtemp()
        os.symlink(outside, os.path.join(self.files, "link"))
        os.symlink(os.path.join(outside, "f"), os.path.join(self.files, "file"))
        for path in ("link/x", "file"):
            with self.subTest(path), self.assertRaises(BadRequest):
                self.labs._write_file("p1", path, b64("x"))
        self.assertEqual([], os.listdir(outside))
        os.rmdir(outside)

    def test_bad_content(self):
        with self.assertRaises(BadRequest):
            self.labs._write_file("p1", "a", "not base64!")


class StatusShapeTest(unittest.TestCase):
    def test_parse_inspect(self):
        container = {
            "Name": "/p1-web-1", "Id": "c0ffee", "State": {"Status": "running", "Health": {"Status": "healthy"}},
            "Config": {"Image": "nginx:1", "Labels": {"com.docker.compose.service": "web"},
                       "ExposedPorts": {"80/tcp": {}}},
            "NetworkSettings": {"Networks": {"p1_default": {"IPAddress": "10.200.0.2"}}},
            "Mounts": [{"Source": "/d/files/site", "Destination": "/srv"}],
            "HostConfig": {"Memory": 536870912, "MemorySwap": 536870912, "PidsLimit": 256, "NanoCpus": 1000000000},
        }
        self.assertEqual([{"name": "p1-web-1", "id": "c0ffee", "state": "running", "service": "web", "image": "nginx:1",
                           "ports": ["80/tcp"], "volumes": [{"hostVolume": "/d/files/site", "containerVolume": "/srv"}],
                           "ipAddresses": ["10.200.0.2"], "networks": ["p1_default"], "health": "healthy",
                           "limits": {"memory": 536870912, "memorySwap": 536870912, "pids": 256, "cpus": 1.0}}],
                         parse_inspect([container]))

    def test_states(self):
        running, exited = {"state": "running"}, {"state": "exited"}
        self.assertEqual("absent", lab_state(None, []))
        self.assertEqual("created", lab_state({}, []))
        self.assertEqual("missing", lab_state({"started": True}, []))
        self.assertEqual("running", lab_state({}, [running]))
        self.assertEqual("partial", lab_state({}, [running, exited]))
        self.assertEqual("stopped", lab_state({}, [exited]))


class HostTest(unittest.TestCase):
    def test_os_name(self):
        self.assertEqual("Debian GNU/Linux", os_name({"OperatingSystem": "Debian GNU/Linux 13 (trixie)"}))
        self.assertEqual("Ubuntu", os_name({"OperatingSystem": "Ubuntu 24.04.5 LTS"}))
        self.assertEqual("Alpine Linux", os_name({"OperatingSystem": "Alpine Linux"}))

    def test_meminfo_bytes(self):
        with tempfile.NamedTemporaryFile("w", delete=False) as file:
            file.write("MemTotal:       16000000 kB\nMemAvailable:    8000000 kB\nHugePages_Total:       0\n")
        try:
            values = meminfo(file.name)
        finally:
            os.unlink(file.name)
        self.assertEqual(16000000 * 1024, values["MemTotal"])
        self.assertEqual(0, values["HugePages_Total"])

    def test_parse_loaded(self):
        self.assertEqual(["nginx:1", "sha256:abc"], parse_loaded("Loaded image: nginx:1\nLoaded image ID: sha256:abc\n"))


if __name__ == "__main__":
    unittest.main()
