"""Health, host stats and images."""

import asyncio
import json
import os
import re

from . import __version__, docker
from .errors import BadRequest, DockerError, DockerUnavailable

GIB = 1024 ** 3


def gib(value):
    return round(value / GIB, 1)


def meminfo(path="/proc/meminfo"):
    values = {}
    with open(path, encoding="utf-8") as file:
        for line in file:
            key, _, rest = line.partition(":")
            parts = rest.split()
            if parts:
                values[key] = int(parts[0]) * (1024 if len(parts) > 1 and parts[1] == "kB" else 1)
    return values


def cpu_times(path="/proc/stat"):
    with open(path, encoding="utf-8") as file:
        fields = [int(v) for v in file.readline().split()[1:]]
    idle = fields[3] + (fields[4] if len(fields) > 4 else 0)
    return idle, sum(fields[:8])


def os_name(info):
    """'Debian GNU/Linux 13 (trixie)' to 'Debian GNU/Linux', 'Ubuntu 24.04.5 LTS' to 'Ubuntu'."""
    name = info.get("OperatingSystem") or ""
    return re.sub(r"\s+\d[\d.]*\b.*$", "", name) or name


async def docker_info(timeout):
    result = await docker.run(["info", "--format", "{{json .}}"], timeout)
    if not result.ok:
        raise DockerError("The Docker daemon did not answer", result.tail())
    return json.loads(result.out)


async def stats(config):
    info = await docker_info(config.cmd_timeout)
    before = cpu_times()
    await asyncio.sleep(1)
    after = cpu_times()
    total = after[1] - before[1]
    usage = round((1 - (after[0] - before[0]) / total) * 100, 1) if total > 0 else 0.0
    memory = meminfo()
    total_ram = memory.get("MemTotal", 0)
    available_ram = memory.get("MemAvailable", memory.get("MemFree", 0))
    disk = os.statvfs(config.data_dir)
    total_disk = disk.f_blocks * disk.f_frsize
    available_disk = disk.f_bavail * disk.f_frsize
    with open("/proc/uptime", encoding="utf-8") as file:
        uptime = int(float(file.read().split()[0]))
    return {
        "hostname": info.get("Name"),
        "osName": os_name(info),
        "osVersion": info.get("OSVersion"),
        "cpu": info.get("NCPU") or os.cpu_count(),
        "cpuUsagePercent": usage,
        "totalRam": gib(total_ram),
        "availableRam": gib(available_ram),
        "usedRam": round(gib(total_ram) - gib(available_ram), 1),
        "totalDiskSpace": gib(total_disk),
        "availableDiskSpace": gib(available_disk),
        "usedDiskSpace": round(gib(total_disk) - gib(available_disk), 1),
        "uptime": uptime,
        "bytes": {"totalRam": total_ram, "availableRam": available_ram, "totalDisk": total_disk,
                  "availableDisk": available_disk},
    }


async def health(config, fingerprint, labs):
    body = {"status": "ok", "agent": {"version": __version__, "revision": config.revision},
            "docker": None, "compose": None, "tls": {"fingerprintSha256": fingerprint},
            "bastion": {"address": config.bastion_address, "bindAddress": config.player_address,
                        "ports": f"{config.bastion_ports[0]}-{config.bastion_ports[1]}"}
            if config.player_address else None,
            "isolation": labs.firewall.state,
            "managedProjects": None}
    problems = []
    try:
        info = await docker_info(config.cmd_timeout)
        version = await docker.run(["version", "--format", "{{json .Server}}"], config.cmd_timeout)
        server = json.loads(version.out) if version.ok else {}
        body["docker"] = {"version": server.get("Version") or info.get("ServerVersion"),
                          "apiVersion": server.get("ApiVersion"), "os": info.get("OperatingSystem"),
                          "kernel": info.get("KernelVersion"), "hostname": info.get("Name")}
        compose_version = await docker.run(["compose", "version", "--short"], config.cmd_timeout)
        body["compose"] = {"version": compose_version.out.strip().lstrip("v")} if compose_version.ok else None
        if not compose_version.ok:
            problems.append("docker compose is not available")
        body["managedProjects"] = len(await labs.list())
    except (DockerError, DockerUnavailable) as e:
        problems.append(f"{e.message}: {' '.join(e.details[-3:])}")
    if problems:
        body["status"] = "degraded"
        body["problems"] = problems
    return body


async def images(config):
    ids = await docker.check(["image", "ls", "-aq", "--no-trunc"], config.cmd_timeout, "Could not list images")
    unique = list(dict.fromkeys(ids.out.split()))
    if not unique:
        return []
    result = await docker.check(["image", "inspect", *unique], config.cmd_timeout, "Could not inspect images")
    listed = [{"id": i.get("Id"), "repoTags": i.get("RepoTags") or [], "size": i.get("Size"),
               "created": i.get("Created")} for i in json.loads(result.out or "[]")]
    return sorted(listed, key=lambda i: (not i["repoTags"], (i["repoTags"] or [""])[0]))


def parse_loaded(output):
    loaded = []
    for line in output.splitlines():
        for prefix in ("Loaded image: ", "Loaded image ID: "):
            if line.startswith(prefix):
                loaded.append(line[len(prefix):].strip())
    return loaded


def require_images(body):
    refs = body.get("images") if isinstance(body, dict) else None
    if not isinstance(refs, list) or not all(isinstance(r, str) and r.strip() for r in refs):
        raise BadRequest("images must be a list of image references")
    if len(refs) > 500:
        raise BadRequest("At most 500 images per check")
    return [r.strip() for r in refs]
