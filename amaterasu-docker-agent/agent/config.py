"""Settings from AGENT_* environment variables."""

import ipaddress
import os
from dataclasses import dataclass, field

from .limits import format_bytes, parse_bytes

DEFAULT_RESERVED = "192.168.10.0/24,192.168.20.0/24"


def _list(value):
    return [item.strip() for item in (value or "").split(",") if item.strip()]


def _bool(value, default):
    if value is None or value == "":
        return default
    return value.strip().lower() in ("1", "true", "yes", "on")


def _ports(value):
    low, _, high = (value or "22000-22999").partition("-")
    low, high = int(low), int(high or low)
    if not (1 <= low <= high <= 65535):
        raise ValueError(f"AGENT_BASTION_PORTS must be LOW-HIGH within 1-65535, got {value!r}")
    return low, high


def _size(env, key, default):
    value = env.get(key) or default
    size = parse_bytes(value)
    if not size or size <= 0:
        raise ValueError(f"{key} must be a size like 512m or 4g, got {value!r}")
    return size


def _size_or_off(env, key, default):
    """A size, or 0 for off ("0", "off" or empty when the default is off)."""
    value = (env.get(key) if env.get(key) is not None else default).strip().lower()
    if value in ("", "0", "off", "none"):
        return 0
    size = parse_bytes(value)
    if not size or size <= 0:
        raise ValueError(f"{key} must be a size like 512m or 4g, or 0 for none, got {value!r}")
    return size


def _positive(env, key, default, kind):
    value = env.get(key) or default
    try:
        number = kind(value)
    except ValueError:
        number = 0
    if number <= 0:
        raise ValueError(f"{key} must be a positive number, got {value!r}")
    return number


def _limits(env):
    limits = {
        "default_mem": _size(env, "AGENT_DEFAULT_MEM", "512m"),
        "default_pids": _positive(env, "AGENT_DEFAULT_PIDS", "256", int),
        "default_cpus": _positive(env, "AGENT_DEFAULT_CPUS", "1.0", float),
        "max_mem": _size(env, "AGENT_MAX_MEM", "4g"),
        "max_pids": _positive(env, "AGENT_MAX_PIDS", "4096", int),
        "max_cpus": _positive(env, "AGENT_MAX_CPUS", "4", float),
    }
    for name in ("mem", "pids", "cpus"):
        if limits[f"default_{name}"] > limits[f"max_{name}"]:
            shown = format_bytes if name == "mem" else str
            raise ValueError(f"AGENT_DEFAULT_{name.upper()} {shown(limits[f'default_{name}'])} is over "
                             f"AGENT_MAX_{name.upper()} {shown(limits[f'max_{name}'])}")
    return limits


@dataclass
class Config:
    listen: str = "0.0.0.0"
    port: int = 8443
    data_dir: str = "/var/lib/amaterasu-agent"
    config_dir: str = "/config"
    token: str | None = None
    token_file: str | None = None
    tls_cert: str | None = None
    tls_key: str | None = None
    tls_sans: list = field(default_factory=list)
    player_address: str | None = None
    # Reported to the app instead of player_address, when players reach the host by another address
    advertised_address: str | None = None
    # from_env turns it on; off here so tests never touch the host's rules
    host_firewall: bool = False
    bastion_ports: tuple = (22000, 22999)
    isolate_networks: bool = True
    cap_allowlist: list = field(default_factory=list)
    reserved_subnets: list = field(default_factory=lambda: _list(DEFAULT_RESERVED))
    up_timeout: float = 300
    down_timeout: float = 180
    cmd_timeout: float = 60
    load_timeout: float = 1800
    max_json_mb: int = 64
    # Lab image builds (API.md, Builds)
    build_timeout: float = 900
    build_max_mb: int = 1024
    # Shared segments (VXLAN to Proxmox SDN): the peers a copy may join, and this host's underlay address
    vxlan_peers: list = field(default_factory=list)
    vxlan_local: str | None = None
    vxlan_port: int = 4789
    # Every lab container's limits: defaults for what a lab leaves out, maxima for what it sets
    default_mem: int = 512 << 20
    default_pids: int = 256
    default_cpus: float = 1.0
    max_mem: int = 4 << 30
    max_pids: int = 4096
    max_cpus: float = 4.0
    # Below this much free disk in data_dir no new copy is made (0: no floor)
    min_free_disk: int = 0
    # Writable layer size per lab container (storage_opt size); 0 leaves it to the host (API.md, Disk)
    container_disk: int = 0
    revision: str = "unknown"

    @property
    def bastion_address(self):
        """The address players SSH to; None when bastions are not published."""
        return (self.advertised_address or self.player_address) if self.player_address else None

    @property
    def labs_dir(self):
        return os.path.join(self.data_dir, "labs")

    @classmethod
    def from_env(cls, env=None):
        env = os.environ if env is None else env
        reserved = _list(env.get("AGENT_RESERVED_SUBNETS", DEFAULT_RESERVED))
        for subnet in reserved:
            ipaddress.ip_network(subnet, strict=False)
        player = env.get("AGENT_PLAYER_ADDRESS") or None
        advertised = env.get("AGENT_ADVERTISED_ADDRESS") or None
        if player in ("0.0.0.0", "::") and not advertised:
            raise ValueError("AGENT_PLAYER_ADDRESS binds every address; set AGENT_ADVERTISED_ADDRESS to the one players use")
        listen = env.get("AGENT_LISTEN", "0.0.0.0")
        peers = [str(ipaddress.ip_address(p)) for p in _list(env.get("AGENT_VXLAN_PEERS"))]
        local = env.get("AGENT_VXLAN_LOCAL") or (listen if listen not in ("", "0.0.0.0", "::") else None)
        if local:
            local = str(ipaddress.ip_address(local))
        return cls(
            listen=listen,
            port=int(env.get("AGENT_PORT", "8443")),
            data_dir=os.path.abspath(env.get("AGENT_DATA_DIR", "/var/lib/amaterasu-agent")),
            config_dir=env.get("AGENT_CONFIG_DIR", "/config"),
            token=env.get("AGENT_TOKEN") or None,
            token_file=env.get("AGENT_TOKEN_FILE") or None,
            tls_cert=env.get("AGENT_TLS_CERT") or None,
            tls_key=env.get("AGENT_TLS_KEY") or None,
            tls_sans=_list(env.get("AGENT_TLS_SANS")),
            player_address=player,
            advertised_address=advertised,
            host_firewall=_bool(env.get("AGENT_HOST_FIREWALL"), True),
            bastion_ports=_ports(env.get("AGENT_BASTION_PORTS")),
            isolate_networks=_bool(env.get("AGENT_ISOLATE_NETWORKS"), True),
            cap_allowlist=[cap.upper().removeprefix("CAP_") for cap in _list(env.get("AGENT_CAP_ALLOWLIST"))],
            reserved_subnets=reserved,
            up_timeout=float(env.get("AGENT_UP_TIMEOUT", "300")),
            down_timeout=float(env.get("AGENT_DOWN_TIMEOUT", "180")),
            cmd_timeout=float(env.get("AGENT_CMD_TIMEOUT", "60")),
            load_timeout=float(env.get("AGENT_LOAD_TIMEOUT", "1800")),
            max_json_mb=int(env.get("AGENT_MAX_JSON_MB", "64")),
            build_timeout=float(env.get("AGENT_BUILD_TIMEOUT", "900")),
            build_max_mb=int(env.get("AGENT_BUILD_MAX_MB", "1024")),
            vxlan_peers=peers,
            vxlan_local=local,
            vxlan_port=int(env.get("AGENT_VXLAN_PORT", "4789")),
            **_limits(env),
            min_free_disk=_size_or_off(env, "AGENT_MIN_FREE_DISK", "2g"),
            container_disk=_size_or_off(env, "AGENT_CONTAINER_DISK", "0"),
            revision=env.get("GIT_SHA", "unknown"),
        )
