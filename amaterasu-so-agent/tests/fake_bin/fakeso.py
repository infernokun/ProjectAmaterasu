"""Stand-ins for so-import-pcap, so-import-evtx, so-elasticsearch-query and Kibana (curl) over JSON files.

FAKE_SO_STORE is the records file; FAKE_SO_FAIL=pcap makes so-import-pcap add its records and then fail. Each
imported file makes FAKE_SO_PER_FILE records (3); FAKE_SO_SLOW=N makes so-import-pcap take N seconds first. Records in
FAKE_SO_STORE.late arrive at the next count, as Zeek's logs reach Elasticsearch after so-import-pcap returns.
FAKE_SO_STORE.calls logs each Elasticsearch call ("METHOD path"); FAKE_SO_STORE.kibana holds Kibana's spaces and
saved objects. FAKE_KIBANA_FAIL=import makes every import fail, =down makes curl unable to connect.

FAKE_ES_FAIL=OP=STATUS makes Elasticsearch refuse every OP call (bulk, count, delete, search, mapping) with that HTTP
status and an error body (413: no body, as for a request over http.max_content_length), and exit 0 as the real
so-elasticsearch-query does; FAKE_ES_FAIL=bulkitems makes the bulk refuse every record. FAKE_ES_WITHOUT_STATUS=1
ignores -w, as a query tool that does not pass it on would."""
import hashlib
import json
import os
import sys
import time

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
    if kind == "pcap" and os.environ.get("FAKE_SO_SLOW"):
        time.sleep(float(os.environ["FAKE_SO_SLOW"]))
    per_file = int(os.environ.get("FAKE_SO_PER_FILE", "3"))
    docs = read()
    for path in files:
        i = md5(path)
        os.makedirs(os.path.join(os.environ["AMATERASU_SO_IMPORTS"], i), exist_ok=True)
        docs += [{"import": {"id": i}, "kind": kind, "n": n} for n in range(per_file)]
    write(docs)
    if os.environ.get("FAKE_SO_FAIL") == kind:
        sys.exit("import failed")


def ids_of(body):
    q = body["query"]
    return set(q["terms"]["import.id"] if "terms" in q else q["bool"]["filter"][0]["terms"]["import.id"])


def log_call(method, path):
    with open(STORE + ".calls", "a") as f:
        f.write(f"{method} {path}\n")


def failing(op):
    fail = os.environ.get("FAKE_ES_FAIL", "")
    if fail.startswith(op + "="):
        return int(fail.split("=", 1)[1])
    return None


def operation(path, method):
    if path.startswith("_bulk"):
        return "bulk"
    if "_delete_by_query" in path:
        return "delete"
    if path.endswith("_count"):
        return "count"
    if path.endswith("_search"):
        return "search"
    if method == "PUT":
        return "mapping"
    return "other"


def answer(args, out, status=200):
    if "-w" in args and not os.environ.get("FAKE_ES_WITHOUT_STATUS"):
        print(("" if out is None else json.dumps(out)) + "\n" + str(status), end="")
    elif out is not None:
        print(json.dumps(out))


def query(args):
    path, body, data = args[0], None, None
    method = args[args.index("-X") + 1] if "-X" in args else ("POST" if "-d" in args or "--data-binary" in args else "GET")
    log_call(method, path)
    if "-d" in args:
        body = json.loads(args[args.index("-d") + 1])
    if "--data-binary" in args:
        with open(args[args.index("--data-binary") + 1][1:]) as f:
            data = [json.loads(line) for line in f if line.strip()]
    status = failing(operation(path, method))
    if status:
        reason = {"type": "es_rejected_execution_exception", "reason": "rejected execution of coordinating operation"}
        answer(args, None if status == 413 else {"error": {"root_cause": [reason], **reason}, "status": status}, status)
        return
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
        if os.environ.get("FAKE_ES_FAIL") == "bulkitems":
            error = {"type": "mapper_parsing_exception", "reason": "failed to parse"}
            out = {"errors": True, "items": [{"create": {"status": 400, "error": error}} for _ in new]}
        else:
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
    elif method == "PUT" and path.startswith("_data_stream/"):
        name = path.split("/", 1)[1]
        streams = STORE + ".streams"
        known = open(streams).read().split() if os.path.exists(streams) else []
        if name in known:
            reason = {"type": "resource_already_exists_exception", "reason": f"data_stream [{name}] already exists"}
            answer(args, {"error": {"root_cause": [reason], **reason}, "status": 400}, 400)
            return
        with open(streams, "a") as f:
            f.write(name + "\n")
        out = {"acknowledged": True}
    elif method == "PUT" and path.endswith("/_mapping"):
        out = {"acknowledged": True}
    else:
        out = {}
    answer(args, out)


def kibana(args):
    """curl against Kibana: prints the body, a newline and the status (the helper passes -w '\\n%{http_code}')."""
    if os.environ.get("FAKE_KIBANA_FAIL") == "down":
        sys.exit(7)
    method = args[args.index("-X") + 1] if "-X" in args else "GET"
    url = next(a for a in args if a.startswith("http"))
    path = "/" + url.split("://", 1)[1].split("/", 1)[1]
    path, _, query_string = path.partition("?")
    state_file = STORE + ".kibana"
    try:
        with open(state_file) as f:
            state = json.load(f)
    except (OSError, ValueError):
        state = {"spaces": {}, "objects": {}}
    status, out = 404, {"statusCode": 404, "message": "Not Found"}
    if path.startswith("/api/spaces/space/"):
        space = path.rsplit("/", 1)[1]
        if method == "GET" and space in state["spaces"]:
            status, out = 200, state["spaces"][space]
        elif method == "DELETE" and space in state["spaces"]:
            del state["spaces"][space]
            state["objects"].pop(space, None)
            status, out = 204, {}
    elif path == "/api/spaces/space" and method == "POST":
        body = json.loads(args[args.index("-d") + 1])
        state["spaces"][body["id"]] = body
        status, out = 200, body
    elif path.endswith("/api/saved_objects/_import") and method == "POST":
        space = path.split("/")[2]
        upload = next(a for a in args if a.startswith("file=@"))[len("file=@"):]
        with open(upload) as f:
            objects = [json.loads(line) for line in f if line.strip()]
        objects = [o for o in objects if "type" in o and "id" in o]
        if space not in state["spaces"]:
            status, out = 404, {"message": f"Saved objects space {space} not found"}
        elif os.environ.get("FAKE_KIBANA_FAIL") == "import":
            status, out = 200, {"success": False, "successCount": 0, "errors": [{"id": "x", "error": {"type": "unknown"}}]}
        else:
            stored = state["objects"].setdefault(space, {})
            for o in objects:
                if "overwrite=true" in query_string or f"{o['type']}:{o['id']}" not in stored:
                    stored[f"{o['type']}:{o['id']}"] = o
            status, out = 200, {"success": True, "successCount": len(objects)}
    with open(state_file, "w") as f:
        json.dump(state, f)
    print(json.dumps(out) + "\n" + str(status), end="")


if __name__ == "__main__":
    tool, args = sys.argv[1], sys.argv[2:]
    if tool == "so-import-pcap":
        import_files("pcap", args)
    elif tool == "so-import-evtx":
        import_files("evtx", args)
    elif tool == "curl":
        kibana(args)
    else:
        query(args)
