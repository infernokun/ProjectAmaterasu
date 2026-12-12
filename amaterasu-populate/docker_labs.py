"""Creates the demo Docker labs in amaterasu-labs/docker: each lab's environment (its compose file), the lab
with its scenario, files, questions and hints, published. A lab whose name already exists is skipped.

    AMATERASU_PASSWORD=<admin password> uv run --no-project python docker_labs.py [--server NAME] [lab ...]
    uv run --no-project python docker_labs.py --dry-run

The environment is saved to the Docker server named by --server, or to the only Docker server there is."""

import argparse
import json
import sys
from pathlib import Path

import populate

LABS = Path(__file__).resolve().parent.parent / "amaterasu-labs" / "docker"
HINT_COST = {"BEGINNER": 5, "EASY": 10, "MEDIUM": 15, "HARD": 20, "EXPERT": 25}


def lab_dirs(names: list[str]) -> list[Path]:
    found = sorted(p.parent for p in LABS.glob("*/lab.json"))
    if not names:
        return found
    by_name = {p.name: p for p in found}
    missing = [n for n in names if n not in by_name]
    if missing:
        sys.exit(f"No such lab: {', '.join(missing)} (have {', '.join(by_name)})")
    return [by_name[n] for n in names]


def load(lab: Path) -> dict:
    spec = json.loads((lab / "lab.json").read_text())
    spec["scenario"] = (lab / "scenario.md").read_text()
    spec["compose"] = (lab / "compose.yml").read_text()
    return spec


def copy_spec(spec: dict) -> dict:
    """lab.json's optional "resources": {"memory_gb": 1.5, "cpu_cores": 2}, what one copy needs."""
    resources = spec.get("resources") or {}
    if not resources:
        return {}
    return {"copySpec": {"memoryGb": resources.get("memory_gb"), "cpuCores": resources.get("cpu_cores")}}


def question(q: dict, room_id: str, author: str) -> dict:
    cost = HINT_COST.get(q["difficulty"], 10)
    return {
        "question": q["question"],
        "roomId": room_id,
        "maxAttempts": None,
        "hints": [{"hint": h, "orderIndex": i + 1, "cost": cost, "unlockAfterAttempts": 0}
                  for i, h in enumerate(q.get("hints", []))],
        "flags": [{"flag": q["flag"], "surroundWithTag": False, "caseSensitive": q.get("caseSensitive", True),
                   "weight": 1.0}],
        "category": q.get("category"),
        "difficultyLevel": q["difficulty"],
        "ctfType": "TEXT",
        "points": q["points"],
        "author": author,
        "tags": ["docker-lab"],
        "visible": True,
        "attachments": q.get("attachments", []),
        "solutionExplanation": q.get("solution"),
    }


def call(method: str, path: str, ok: tuple[int, ...] = (200, 201), **kwargs) -> dict:
    res = populate.session.request(method, populate.url + path, **kwargs)
    if res.status_code not in ok:
        sys.exit(f"{method} {path} failed ({res.status_code}): {res.text[:500]}")
    return res.json().get("data") if res.content else {}


def docker_server(name: str | None) -> dict:
    servers = call("GET", "/remote-server") or []
    if name:
        match = [s for s in servers if s.get("name") == name]
        if not match:
            sys.exit(f"No server named {name}; have {', '.join(s.get('name', '?') for s in servers)}")
        return match[0]
    docker = [s for s in servers if "DOCKER" in str(s.get("serverType", ""))]
    if len(docker) != 1:
        sys.exit(f"Found {len(docker)} Docker servers; pick one with --server "
                 f"({', '.join(s.get('name', '?') for s in docker) or 'add one in Admin, Servers first'})")
    return docker[0]


def create(lab: Path, spec: dict, server: dict, author: str) -> None:
    exists = populate.session.get(populate.url + "/room/by", params={"name": spec["name"]})
    if exists.status_code == 200 and (exists.json() or {}).get("data"):
        print(f"{spec['name']}: already there, skipped")
        return
    environment = call("POST", "/labs", params={"remoteServerId": server["id"]}, json={
        "name": spec["name"], "description": spec["description"], "version": "1.0", "labType": "DOCKER_COMPOSE",
        "capacity": spec["capacity"], "dockerFile": spec["compose"], "createdBy": author,
        **copy_spec(spec)})
    call("PUT", f"/labs/{environment['id']}/publish")
    room = call("POST", "/room", json={
        "name": spec["name"], "surroundTag": spec["surroundTag"], "scenario": spec["scenario"],
        "environmentMode": spec["environmentMode"], "environmentId": environment["id"],
        "teamCredit": "SEE_TEAMMATES", "published": False,
        "pauseStopsAnswers": spec.get("pauseStopsAnswers", True)})
    for name in spec.get("files", []):
        with open(lab / "files" / name, "rb") as f:
            call("POST", f"/room/{room['id']}/files", files={"file": (name, f)}, data={"name": name})
    for q in spec["questions"]:
        call("POST", "/ctf-entity", json=question(q, room["id"], author))
    call("PUT", f"/room/{room['id']}", json={"published": True})
    print(f"{spec['name']}: created on {server.get('name')} with {len(spec['questions'])} questions")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("labs", nargs="*", help="folder names under amaterasu-labs/docker (default: all)")
    parser.add_argument("--server", help="the Docker server to save the environments to")
    parser.add_argument("--dry-run", action="store_true", help="print what would be sent, without logging in")
    args = parser.parse_args()

    labs = [(lab, load(lab)) for lab in lab_dirs(args.labs)]
    if args.dry_run:
        for lab, spec in labs:
            resources = spec.get("resources") or {}
            per_copy = (f", each copy {resources.get('memory_gb', '-')} GB / {resources.get('cpu_cores', '-')} cores"
                        if resources else "")
            print(f"== {lab.name}: {spec['name']} ({spec['environmentMode']}, capacity {spec['capacity']}{per_copy})")
            for name in spec.get("files", []):
                print(f"   file {name} ({(lab / 'files' / name).stat().st_size} bytes)")
            for q in spec["questions"]:
                body = question(q, "<room>", "<admin>")
                print(f"   {body['points']:>4}  {body['difficultyLevel']:<8}  {len(body['hints'])} hints  "
                      f"{body['question'][:70]}")
        return

    populate.login()
    author = populate.get_admin_user()["username"]
    server = docker_server(args.server)
    for lab, spec in labs:
        create(lab, spec, server, author)


if __name__ == "__main__":
    main()
