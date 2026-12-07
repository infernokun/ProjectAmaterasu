"""Settings from AGENT_* environment variables."""

import ipaddress
import os
from dataclasses import dataclass, field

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
    bastion_ports: tuple = (22000, 22999)
    isolate_networks: bool = True
    cap_allowlist: list = field(default_factory=list)
    reserved_subnets: list = field(default_factory=lambda: _list(DEFAULT_RESERVED))
    up_timeout: float = 300
    down_timeout: float = 180
    cmd_timeout: float = 60
    load_timeout: float = 1800
    max_json_mb: int = 64
    revision: str = "unknown"

    @property
    def labs_dir(self):
        return os.path.join(self.data_dir, "labs")

    @classmethod
    def from_env(cls, env=None):
        env = os.environ if env is None else env
        reserved = _list(env.get("AGENT_RESERVED_SUBNETS", DEFAULT_RESERVED))
        for subnet in reserved:
            ipaddress.ip_network(subnet, strict=False)
        return cls(
            listen=env.get("AGENT_LISTEN", "0.0.0.0"),
            port=int(env.get("AGENT_PORT", "8443")),
            data_dir=os.path.abspath(env.get("AGENT_DATA_DIR", "/var/lib/amaterasu-agent")),
            config_dir=env.get("AGENT_CONFIG_DIR", "/config"),
            token=env.get("AGENT_TOKEN") or None,
            token_file=env.get("AGENT_TOKEN_FILE") or None,
            tls_cert=env.get("AGENT_TLS_CERT") or None,
            tls_key=env.get("AGENT_TLS_KEY") or None,
            tls_sans=_list(env.get("AGENT_TLS_SANS")),
            player_address=env.get("AGENT_PLAYER_ADDRESS") or None,
            bastion_ports=_ports(env.get("AGENT_BASTION_PORTS")),
            isolate_networks=_bool(env.get("AGENT_ISOLATE_NETWORKS"), True),
            cap_allowlist=[cap.upper().removeprefix("CAP_") for cap in _list(env.get("AGENT_CAP_ALLOWLIST"))],
            reserved_subnets=reserved,
            up_timeout=float(env.get("AGENT_UP_TIMEOUT", "300")),
            down_timeout=float(env.get("AGENT_DOWN_TIMEOUT", "180")),
            cmd_timeout=float(env.get("AGENT_CMD_TIMEOUT", "60")),
            load_timeout=float(env.get("AGENT_LOAD_TIMEOUT", "1800")),
            max_json_mb=int(env.get("AGENT_MAX_JSON_MB", "64")),
            revision=env.get("GIT_SHA", "unknown"),
        )
