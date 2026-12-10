"""Stand-ins for so-import-pcap, so-import-evtx and so-elasticsearch-query over a JSON file of records.

FAKE_SO_STORE is the file; FAKE_SO_FAIL=pcap makes so-import-pcap add its records and then fail. Records in
FAKE_SO_STORE.late arrive at the next count, as Zeek's logs reach Elasticsearch after so-import-pcap returns."""
import hashlib
import json
import os
import sys

STORE = os.environ["FAKE_SO_STORE"]


def read():
    try:
        with open(STORE) as f:
            return json.load(f)
    except (OSError, ValueError):
        return []


def write(docs):
    with open(STORE, "w") as f:
        json.dump(docs, f)


def md5(path):
    with open(path, "rb") as f:
        return hashlib.md5(f.read()).hexdigest()


def import_files(kind, files):
    docs = read()
    for path in files:
        i = md5(path)
        os.makedirs(os.path.join(os.environ["AMATERASU_SO_IMPORTS"], i), exist_ok=True)
        docs += [{"import": {"id": i}, "kind": kind, "n": n} for n in range(3)]
    write(docs)
    if os.environ.get("FAKE_SO_FAIL") == kind:
        sys.exit("import failed")


def ids_of(body):
    q = body["query"]
    return set(q["terms"]["import.id"] if "terms" in q else q["bool"]["filter"][0]["terms"]["import.id"])


def query(args):
    path, body, data = args[0], None, None
    if "-d" in args:
        body = json.loads(args[args.index("-d") + 1])
    if "--data-binary" in args:
        with open(args[args.index("--data-binary") + 1][1:]) as f:
            data = [json.loads(line) for line in f if line.strip()]
    docs = read()
    late = STORE + ".late"
    if path.endswith("_count") and os.path.exists(late):
        with open(late) as f:
            docs += json.load(f)
        os.unlink(late)
        write(docs)
    if path == "_cluster/health":
        out = {"status": "yellow"}
    elif path.startswith("_bulk"):
        new = [d for d in data if "create" not in d]
        write(docs + new)
        out = {"errors": False, "items": [{"create": {"status": 201}} for _ in new]}
    elif "_delete_by_query" in path:
        ids = ids_of(body)
        keep = [d for d in docs if d.get("import", {}).get("id") not in ids]
        write(keep)
        out = {"deleted": len(docs) - len(keep)}
    elif path.endswith("_count"):
        out = {"count": sum(1 for d in docs if d.get("import", {}).get("id") in ids_of(body))}
    elif path.endswith("_search"):
        out = {"hits": {"hits": []}}
    else:
        out = {}
    print(json.dumps(out))


if __name__ == "__main__":
    tool, args = sys.argv[1], sys.argv[2:]
    if tool == "so-import-pcap":
        import_files("pcap", args)
    elif tool == "so-import-evtx":
        import_files("evtx", args)
    else:
        query(args)
