"""Memory, process and CPU limits for every lab container: defaults filled in, maxima enforced (see API.md)."""

import re

SIZE = re.compile(r"^(\d+(?:\.\d+)?) ?([kmgtp])?i?b?$", re.IGNORECASE)
UNITS = {"": 1, "k": 1 << 10, "m": 1 << 20, "g": 1 << 30, "t": 1 << 40, "p": 1 << 50}
DEFAULT_CPU_PERIOD = 100000


def parse_bytes(value):
    """A compose size (512m, 1g, 1GiB, plain bytes) in bytes, or None."""
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        return int(value)
    match = SIZE.match(str(value).strip())
    if not match:
        return None
    return int(float(match.group(1)) * UNITS[(match.group(2) or "").lower()])


def format_bytes(size):
    for unit in ("g", "m", "k"):
        if size % UNITS[unit] == 0:
            return f"{size // UNITS[unit]}{unit}"
    return str(size)


def _number(value):
    if isinstance(value, bool):
        return None
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def deploy_limits(service):
    """deploy.resources.limits: a dict, None when absent, False when it is not a mapping."""
    deploy = service.get("deploy")
    if deploy is None:
        return None
    if not isinstance(deploy, dict):
        return False
    resources = deploy.get("resources")
    if resources is None:
        return None
    if not isinstance(resources, dict):
        return False
    limits = resources.get("limits")
    if limits is None:
        return None
    return limits if isinstance(limits, dict) else False


def problems(where, service, config):
    """Limits a service sets that are unlimited, unreadable or over the agent's maxima."""
    out = []
    limits = deploy_limits(service)
    if limits is False:
        out.append(f"{where}: deploy.resources.limits must be a mapping")
        limits = {}
    limits = limits or {}

    def check(key, value, parse, maximum, shown, env):
        if value is None:
            return
        parsed = parse(value)
        if parsed is None or parsed <= 0:
            out.append(f"{where}: {key} {value} is not a positive limit; unlimited is not allowed")
        elif parsed > maximum:
            out.append(f"{where}: {key} {value} is over the agent's maximum {shown} ({env})")

    mem = (parse_bytes, config.max_mem, format_bytes(config.max_mem), "AGENT_MAX_MEM")
    pids = (_number, config.max_pids, config.max_pids, "AGENT_MAX_PIDS")
    cpus = (_number, config.max_cpus, f"{config.max_cpus:g}", "AGENT_MAX_CPUS")
    check("mem_limit", service.get("mem_limit"), *mem)
    check("memswap_limit", service.get("memswap_limit"), *mem)
    check("deploy.resources.limits.memory", limits.get("memory"), *mem)
    check("pids_limit", service.get("pids_limit"), *pids)
    check("deploy.resources.limits.pids", limits.get("pids"), *pids)
    check("cpus", service.get("cpus"), *cpus)
    check("deploy.resources.limits.cpus", limits.get("cpus"), *cpus)
    period = service.get("cpu_period")
    check("cpu_period", period, _number, float("inf"), "", "")
    quota = service.get("cpu_quota")
    if quota is not None:
        per = _number(period) if period is not None else DEFAULT_CPU_PERIOD
        value = _number(quota)
        if value is None or value <= 0 or not per or per <= 0:
            out.append(f"{where}: cpu_quota {quota} is not a positive limit; unlimited is not allowed")
        elif value / per > config.max_cpus:
            out.append(f"{where}: cpu_quota {quota} is over the agent's maximum {cpus[2]} cpus (AGENT_MAX_CPUS)")
    return out


def apply(service, config):
    """Fills in the limits a service leaves out, in place; returns its effective limits. Needs problems() empty."""
    limits = deploy_limits(service)
    mem_value = limits.get("memory") if limits else None
    if mem_value is None:
        mem_value = service.get("mem_limit")
    memory = parse_bytes(mem_value) if mem_value is not None else config.default_mem
    pids_value = limits.get("pids") if limits else None
    if pids_value is None:
        pids_value = service.get("pids_limit")
    pids = int(_number(pids_value)) if pids_value is not None else config.default_pids
    quota, period = service.get("cpu_quota"), service.get("cpu_period")
    cpus_value = limits.get("cpus") if limits else None
    if cpus_value is None:
        cpus_value = service.get("cpus")

    if quota is not None or period is not None:
        # cpus and cpu_quota/cpu_period cannot both be set
        period = int(_number(period)) if period is not None else DEFAULT_CPU_PERIOD
        if quota is None:
            service["cpu_quota"] = int(config.default_cpus * period)
        cpus = int(_number(service["cpu_quota"])) / period
    else:
        cpus = _number(cpus_value) if cpus_value is not None else config.default_cpus

    if limits is not None:
        # Compose refuses a short key that differs from deploy.resources.limits, so fill in the latter
        limits["memory"] = format_bytes(memory)
        limits["pids"] = pids
        if quota is None and period is None:
            limits["cpus"] = cpus
    else:
        service.setdefault("mem_limit", format_bytes(memory))
        service.setdefault("pids_limit", pids)
        if quota is None and period is None:
            service.setdefault("cpus", cpus)
    swap_value = service.setdefault("memswap_limit", format_bytes(memory))
    return {"memory": memory, "memorySwap": parse_bytes(swap_value), "pids": pids, "cpus": cpus}


def from_inspect(host_config):
    """A container's limits from docker inspect's HostConfig; None for unlimited."""
    nano = host_config.get("NanoCpus") or 0
    quota, period = host_config.get("CpuQuota") or 0, host_config.get("CpuPeriod") or DEFAULT_CPU_PERIOD
    cpus = nano / 1e9 if nano else (quota / period if quota > 0 else None)
    return {
        "memory": host_config.get("Memory") or None,
        "memorySwap": host_config.get("MemorySwap") if (host_config.get("MemorySwap") or 0) > 0 else None,
        "pids": host_config.get("PidsLimit") if (host_config.get("PidsLimit") or 0) > 0 else None,
        "cpus": cpus,
    }
