"""A fake Security Onion node in a temporary directory: the real helper, fake SO tools, records in a JSON file."""

import io
import json
import os
import sys
import tarfile
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
HELPER = os.path.join(HERE, os.pardir, "helper", "amaterasu-so-helper")


class FakeNode:
    def __init__(self):
        self.dir = tempfile.TemporaryDirectory()
        root = self.dir.name
        self.env = {
            "AMATERASU_SO_BASE": os.path.join(root, "base"),
            "AMATERASU_SO_WORK": os.path.join(root, "work"),
            "AMATERASU_SO_CARVED": os.path.join(root, "carved"),
            "AMATERASU_SO_IMPORTS": os.path.join(root, "import"),
            "FAKE_SO_STORE": os.path.join(root, "records.json"),
            "AMATERASU_SO_SETTLE": "0",
            "PATH": os.path.join(HERE, "fake_bin") + os.pathsep + os.environ.get("PATH", ""),
        }
        self.saved = {k: os.environ.get(k) for k in self.env}
        os.environ.update(self.env)
        self.helper = [sys.executable, HELPER]

    def close(self):
        for key, value in self.saved.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        os.environ.pop("FAKE_SO_FAIL", None)
        self.dir.cleanup()

    def records(self):
        try:
            with open(self.env["FAKE_SO_STORE"]) as f:
                return json.load(f)
        except OSError:
            return []

    def imports(self):
        path = self.env["AMATERASU_SO_IMPORTS"]
        return sorted(os.listdir(path)) if os.path.isdir(path) else []


def dataset(members=None):
    """A dataset tar: two pcaps, one evtx and an ndjson with two records, unless members are given."""
    if members is None:
        bulk = "\n".join(json.dumps(x) for x in [
            {"create": {"_index": "logs-test-import"}}, {"message": "one"},
            {"create": {"_index": "logs-test-import"}}, {"message": "two"}]) + "\n"
        members = {"pcap/a.pcap": b"pcap a", "pcap/b.pcap": b"pcap b", "evtx/sysmon.evtx": b"evtx",
                   "ndjson/host.ndjson": bulk.encode()}
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as tar:
        for name, content in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(content)
            tar.addfile(info, io.BytesIO(content))
    return data.getvalue()
