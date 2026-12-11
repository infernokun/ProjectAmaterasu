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
            "AMATERASU_SO_LIMIT": "5",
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
        for key in ("FAKE_SO_FAIL", "FAKE_KIBANA_FAIL", "FAKE_ES_FAIL", "FAKE_ES_WITHOUT_STATUS", "FAKE_SO_PER_FILE",
                    "FAKE_SO_SLOW"):
            os.environ.pop(key, None)
        self.dir.cleanup()

    def records(self):
        try:
            with open(self.env["FAKE_SO_STORE"]) as f:
                return json.load(f)
        except OSError:
            return []

    def kibana(self):
        """The fake Kibana: {"spaces": {id: space}, "objects": {space: {"type:id": object}}}."""
        try:
            with open(self.env["FAKE_SO_STORE"] + ".kibana") as f:
                return json.load(f)
        except OSError:
            return {"spaces": {}, "objects": {}}

    def calls(self):
        """Every Elasticsearch call so far, as "METHOD path"."""
        try:
            with open(self.env["FAKE_SO_STORE"] + ".calls") as f:
                return f.read().splitlines()
        except OSError:
            return []

    def imports(self):
        path = self.env["AMATERASU_SO_IMPORTS"]
        return sorted(os.listdir(path)) if os.path.isdir(path) else []


BULK = "\n".join(json.dumps(x) for x in [
    {"create": {"_index": "logs-test-import"}}, {"message": "one"},
    {"create": {"_index": "logs-test-import"}}, {"message": "two"}]) + "\n"
# a Kibana export: two saved objects and the summary line Kibana appends
KIBANA_OBJECTS = "\n".join(json.dumps(x) for x in [
    {"type": "index-pattern", "id": "dv", "attributes": {"title": "logs-*-test"}},
    {"type": "dashboard", "id": "board", "attributes": {"title": "Board"}},
    {"exportedCount": 2, "missingRefCount": 0, "missingReferences": []}]) + "\n"


def dataset(members=None, kibana=False):
    """A dataset tar: two pcaps, one evtx and an ndjson with two records, unless members are given; with kibana, also
    kibana/lab.ndjson."""
    if members is None:
        members = {"pcap/a.pcap": b"pcap a", "pcap/b.pcap": b"pcap b", "evtx/sysmon.evtx": b"evtx",
                   "ndjson/host.ndjson": BULK.encode()}
    if kibana:
        members = {**members, "kibana/lab.ndjson": KIBANA_OBJECTS.encode()}
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as tar:
        for name, content in members.items():
            info = tarfile.TarInfo(name)
            info.size = len(content)
            tar.addfile(info, io.BytesIO(content))
    return data.getvalue()
