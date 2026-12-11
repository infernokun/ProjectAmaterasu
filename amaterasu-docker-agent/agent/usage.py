"""Live per-container usage: docker inspect for every container and docker stats --no-stream for the running ones."""

import asyncio
import json
import re

from . import compose, docker, limits
from .errors import DockerError

SIZE = re.compile(r"^\s*([\d.]+)\s*([a-zA-Z]*)\s*$")
UNITS = {"": 1, "b": 1, "kb": 1000, "mb": 1000 ** 2, "gb": 1000 ** 3, "tb": 1000 ** 4,
         "kib": 1 << 10, "mib": 1 << 20, "gib": 1 << 30, "tib": 1 << 40}
COMPOSE_PROJECT = "com.docker.compose.project"


def size(text):
    """'12.3MiB', '1.2kB', '0B' to bytes; None when unreadable."""
    match = SIZE.match(text or "")
    unit = UNITS.get(match.group(2).lower()) if match else None
    if unit is None:
        return None
    try:
        return int(float(match.group(1)) * unit)
    except ValueError:
        return None


def pair(text):
    """'1.2kB / 3MB' to (1200, 3000000)."""
    left, _, right = (text or "").partition("/")
    return size(left), size(right)


def percent(text):
    try:
        return round(float((text or "").strip().rstrip("%")), 2)
    except ValueError:
        return None


def parse_stats(lines):
    """docker stats --format '{{json .}}' output, by full container id."""
    usage = {}
    for row in lines:
        container = row.get("ID") or row.get("Container")
        if not container:
            continue
        memory, memory_limit = pair(row.get("MemUsage"))
        rx, tx = pair(row.get("NetIO"))
        read, write = pair(row.get("BlockIO"))
        try:
            pids = int(row.get("PIDs"))
        except (TypeError, ValueError):
            pids = None
        usage[container] = {"cpuPercent": percent(row.get("CPUPerc")), "memoryBytes": memory,
                            "memoryLimitBytes": memory_limit, "memoryPercent": percent(row.get("MemPerc")),
                            "netRxBytes": rx, "netTxBytes": tx, "blockReadBytes": read, "blockWriteBytes": write,
                            "pids": pids}
    return usage


def parse_container(c, usage):
    config = c.get("Config") or {}
    labels = config.get("Labels") or {}
    state = c.get("State") or {}
    networks = (c.get("NetworkSettings") or {}).get("Networks") or {}
    running = state.get("Status") == "running"
    return {
        "id": c.get("Id"),
        "name": str(c.get("Name", "")).lstrip("/"),
        "project": labels.get(COMPOSE_PROJECT),
        "service": labels.get("com.docker.compose.service"),
        "managed": labels.get(compose.MANAGED) == "true",
        "tracker": labels.get(compose.TRACKER),
        "image": config.get("Image"),
        "state": state.get("Status", "unknown"),
        "health": (state.get("Health") or {}).get("Status"),
        "startedAt": state.get("StartedAt") if running else None,
        "ipAddresses": [n.get("IPAddress") for n in networks.values() if n.get("IPAddress")],
        "networks": list(networks.keys()),
        "limits": limits.from_inspect(c.get("HostConfig") or {}),
        "usage": usage.get(c.get("Id")) if running else None,
    }


async def _inspect(ids, timeout):
    if not ids:
        return []
    # A container removed between ps and inspect makes inspect fail but still print the others
    result = await docker.run(["inspect", *ids], timeout)
    try:
        return json.loads(result.out or "[]")
    except ValueError:
        if result.ok:
            raise
        raise DockerError("Could not inspect containers", result.tail())


async def _stats(timeout):
    # No ids: every running container, so one that stopped meanwhile cannot fail the call
    result = await docker.check(["stats", "--no-stream", "--no-trunc", "--format", "{{json .}}"], timeout,
                                "Could not read container stats")
    return parse_stats(docker.json_lines(result.out))


async def containers(config, filters=()):
    """Every container (or those matching docker ps filters) with its state, limits and, when running, usage."""
    listed = await docker.check(["ps", "-aq", "--no-trunc", *filters], config.cmd_timeout, "Could not list containers")
    ids = listed.out.split()
    if not ids:
        return []
    inspected, usage = await asyncio.gather(_inspect(ids, config.cmd_timeout), _stats(config.cmd_timeout))
    return sorted((parse_container(c, usage) for c in inspected),
                  key=lambda c: (c["project"] or "", c["service"] or "", c["name"]))


def project_filters(project):
    return ["--filter", f"label={COMPOSE_PROJECT}={project}", "--filter", f"label={compose.MANAGED}=true",
            "--filter", f"label={compose.TRACKER}={project}"]
