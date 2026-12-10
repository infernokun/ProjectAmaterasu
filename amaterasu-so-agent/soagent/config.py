"""Settings from AGENT_* environment variables, named as the Docker agent's."""

import os
import shlex
from dataclasses import dataclass, field
from typing import List, Optional


def _list(value):
    return [item.strip() for item in (value or "").split(",") if item.strip()]


@dataclass
class Config:
    listen: str = "0.0.0.0"
    port: int = 9443
    data_dir: str = "/var/lib/amaterasu-so-agent"
    config_dir: str = "/etc/amaterasu-so-agent"
    token: Optional[str] = None
    token_file: Optional[str] = None
    tls_cert: Optional[str] = None
    tls_key: Optional[str] = None
    tls_sans: List[str] = field(default_factory=list)
    # The root half; the installer allows exactly this in sudoers
    helper: List[str] = field(default_factory=lambda: ["sudo", "-n", "/usr/local/sbin/amaterasu-so-helper"])
    max_upload_mb: int = 4096
    job_timeout: float = 3600
    cmd_timeout: float = 120
    revision: str = "unknown"

    @property
    def spool_dir(self):
        return os.path.join(self.data_dir, "spool")

    @classmethod
    def from_env(cls, env=None):
        env = os.environ if env is None else env
        return cls(
            listen=env.get("AGENT_LISTEN", "0.0.0.0"),
            port=int(env.get("AGENT_PORT", "9443")),
            data_dir=os.path.abspath(env.get("AGENT_DATA_DIR", "/var/lib/amaterasu-so-agent")),
            config_dir=env.get("AGENT_CONFIG_DIR", "/etc/amaterasu-so-agent"),
            token=env.get("AGENT_TOKEN") or None,
            token_file=env.get("AGENT_TOKEN_FILE") or None,
            tls_cert=env.get("AGENT_TLS_CERT") or None,
            tls_key=env.get("AGENT_TLS_KEY") or None,
            tls_sans=_list(env.get("AGENT_TLS_SANS")),
            helper=shlex.split(env["AGENT_HELPER"]) if env.get("AGENT_HELPER") else cls().helper,
            max_upload_mb=int(env.get("AGENT_MAX_UPLOAD_MB", "4096")),
            job_timeout=float(env.get("AGENT_JOB_TIMEOUT", "3600")),
            cmd_timeout=float(env.get("AGENT_CMD_TIMEOUT", "120")),
            revision=env.get("GIT_SHA", "unknown"),
        )
