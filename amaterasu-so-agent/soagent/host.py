"""Host stats, in the Docker agent's fields and units (GiB), for Admin, Servers."""

import os
import platform
import socket
import time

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


def os_release(path="/etc/os-release"):
    values = {}
    try:
        with open(path, encoding="utf-8") as file:
            for line in file:
                key, _, value = line.strip().partition("=")
                values[key] = value.strip('"')
    except OSError:
        pass
    return values


def stats(disk_path="/nsm"):
    before = cpu_times()
    time.sleep(1)
    after = cpu_times()
    total = after[1] - before[1]
    usage = round((1 - (after[0] - before[0]) / total) * 100, 1) if total > 0 else 0.0
    memory = meminfo()
    total_ram = memory.get("MemTotal", 0)
    available_ram = memory.get("MemAvailable", memory.get("MemFree", 0))
    disk = os.statvfs(disk_path if os.path.isdir(disk_path) else "/")
    total_disk = disk.f_blocks * disk.f_frsize
    available_disk = disk.f_bavail * disk.f_frsize
    with open("/proc/uptime", encoding="utf-8") as file:
        uptime = int(float(file.read().split()[0]))
    release = os_release()
    return {
        "hostname": socket.gethostname(),
        "osName": release.get("NAME") or platform.system(),
        "osVersion": release.get("VERSION_ID") or platform.release(),
        "cpu": os.cpu_count(),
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
