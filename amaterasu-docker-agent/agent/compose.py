"""Rewrites a lab's compose file for one copy and enforces the agent's policy (see API.md)."""

import copy
import hashlib
import ipaddress
import posixpath
import re
from dataclasses import dataclass, field

import yaml

from . import limits
from .errors import InvalidCompose, PolicyViolation
from .firewall import BRIDGE_PREFIX

MANAGED = "amaterasu.managed"
TRACKER = "amaterasu.tracker"
BASTION = "amaterasu.bastion"
RUNNER = "amaterasu.runner"
ACCOUNTS = "amaterasu.accounts"
ACCESS_NETWORK = "amaterasu_access"
MAX_COMPOSE_BYTES = 1024 * 1024

# Docker's default capabilities, plus two that only reach the container's own namespaces
DEFAULT_CAPS = {
    "CHOWN", "DAC_OVERRIDE", "FSETID", "FOWNER", "MKNOD", "NET_RAW", "SETGID", "SETUID", "SETFCAP",
    "SETPCAP", "NET_BIND_SERVICE", "SYS_CHROOT", "KILL", "AUDIT_WRITE", "NET_ADMIN", "SYS_PTRACE",
}

# Every service key the agent accepts; anything else is refused rather than guessed at
SERVICE_KEYS = {
    "annotations", "attach", "blkio_config", "build", "cap_add", "cap_drop", "cgroup", "cgroup_parent",
    "command", "configs", "container_name", "cpu_count", "cpu_percent", "cpu_period", "cpu_quota",
    "cpu_rt_period", "cpu_rt_runtime", "cpu_shares", "cpus", "cpuset", "depends_on", "deploy", "develop",
    "device_cgroup_rules", "devices", "dns", "dns_opt", "dns_search", "domainname", "entrypoint", "env_file",
    "environment", "expose", "extends", "external_links", "extra_hosts", "gpus", "group_add", "healthcheck",
    "hostname", "image", "init", "ipc", "labels", "links", "logging", "mac_address", "mem_limit",
    "mem_reservation", "mem_swappiness", "memswap_limit", "network_mode", "networks", "oom_kill_disable",
    "oom_score_adj", "pid", "pids_limit", "platform", "ports", "post_start", "pre_stop", "privileged",
    "profiles", "pull_policy", "read_only", "restart", "runtime", "scale", "secrets", "security_opt",
    "shm_size", "stdin_open", "stop_grace_period", "stop_signal", "storage_opt", "sysctls", "tmpfs", "tty",
    "ulimits", "user", "userns_mode", "uts", "volumes", "volumes_from", "working_dir",
}
REFUSED_SERVICE_KEYS = {
    "build": "build is not allowed; hosts are offline, use a loaded image",
    "devices": "devices are not allowed",
    "device_cgroup_rules": "device_cgroup_rules are not allowed",
    "gpus": "gpus are not allowed",
    "blkio_config": "blkio_config is not allowed",
    "cgroup_parent": "cgroup_parent is not allowed",
    "external_links": "external_links are not allowed",
    "storage_opt": "storage_opt is not allowed",
}
TOP_KEYS = {"services", "networks", "volumes", "secrets", "configs", "name", "version"}
NAMESPACE_KEYS = ("network_mode", "pid", "ipc", "uts", "userns_mode", "cgroup")
SOCKET = re.compile(r"^/(var/)?run/(docker|containerd)|(^|/)(docker|containerd)\.sock$")
PROJECT = re.compile(r"^[a-z0-9][a-z0-9_-]{0,62}$")


@dataclass
class Rewrite:
    data: dict
    yaml: str
    bind_sources: list = field(default_factory=list)
    warnings: list = field(default_factory=list)
    images: list = field(default_factory=list)
    bastion_service: str | None = None
    limits: dict = field(default_factory=dict)


def bridge_name(project, network):
    """The host interface of a copy's network: the firewall's prefix and a hash, within Linux's 15 characters."""
    return BRIDGE_PREFIX + hashlib.sha256(f"{project}/{network}".encode()).hexdigest()[:10]


def valid_project(project):
    return bool(project and PROJECT.match(project))


def load(text):
    if not isinstance(text, str) or not text.strip():
        raise InvalidCompose("The compose file is empty")
    if len(text.encode()) > MAX_COMPOSE_BYTES:
        raise InvalidCompose("The compose file is larger than 1 MB")
    try:
        data = yaml.safe_load(text)
    except yaml.YAMLError as e:
        raise InvalidCompose("The compose file is not valid YAML", [str(e)])
    if not isinstance(data, dict):
        raise InvalidCompose("The compose file must be a mapping")
    if not isinstance(data.get("services"), dict) or not data["services"]:
        raise InvalidCompose("The compose file has no services")
    return data


def is_host_path(source):
    return isinstance(source, str) and (source == "." or source.startswith(("./", "../", "/", "~")))


def files_path(source):
    """Where a bind source or file reference lands, relative to the copy's files/ directory."""
    source = source.strip()
    if source.startswith("~"):
        prefix, rest = "_home", source[1:]
    elif source.startswith("/"):
        prefix, rest = "_root", source
    else:
        prefix, rest = "", source
    segments = [s for s in rest.split("/") if s not in ("", ".", "..", "~")]
    return "/".join(([prefix] if prefix else []) + segments)


def safe_relative(path):
    """A client-given relative path inside files/, or None."""
    if not isinstance(path, str) or not path or "\x00" in path or path.startswith("/"):
        return None
    normalized = posixpath.normpath(path)
    if normalized in (".", "") or normalized.startswith("../") or normalized == ".." or "/../" in f"/{normalized}/":
        return None
    return normalized


def labels_dict(labels):
    if labels is None:
        return {}
    if isinstance(labels, dict):
        return {str(k): "" if v is None else str(v) for k, v in labels.items()}
    if isinstance(labels, list):
        out = {}
        for item in labels:
            key, _, value = str(item).partition("=")
            out[key] = value
        return out
    return None


def env_dict(environment):
    if environment is None:
        return {}
    if isinstance(environment, dict):
        return dict(environment)
    if isinstance(environment, list):
        out = {}
        for item in environment:
            key, sep, value = str(item).partition("=")
            out[key] = value if sep else None
        return out
    return None


def _caps(values):
    return [str(v).upper().removeprefix("CAP_") for v in (values or [])]


def check_policy(data, config):
    """Every reason the submitted file is refused; empty when it is acceptable."""
    problems = []
    allowed_caps = DEFAULT_CAPS | set(config.cap_allowlist)
    reserved = [ipaddress.ip_network(s, strict=False) for s in config.reserved_subnets]

    for key in data:
        if key == "include":
            problems.append("include is not allowed")
        elif key not in TOP_KEYS and not str(key).startswith("x-"):
            problems.append(f"top-level {key} is not supported by the agent")

    bastions, runners = [], []
    for name, service in data["services"].items():
        where = f"service {name}"
        if not isinstance(service, dict):
            problems.append(f"{where}: must be a mapping")
            continue
        for key in service:
            if key in REFUSED_SERVICE_KEYS:
                problems.append(f"{where}: {REFUSED_SERVICE_KEYS[key]}")
            elif key not in SERVICE_KEYS and not str(key).startswith("x-"):
                problems.append(f"{where}: {key} is not supported by the agent")
        if not service.get("image") and "build" not in service:
            problems.append(f"{where}: image is required")
        if service.get("privileged"):
            problems.append(f"{where}: privileged is not allowed")
        for key in NAMESPACE_KEYS:
            value = str(service.get(key) or "")
            if value == "host" or value.startswith("container:"):
                problems.append(f"{where}: {key}: {value} is not allowed")
        for cap in _caps(service.get("cap_add")):
            if cap not in allowed_caps:
                problems.append(f"{where}: cap_add {cap} is not allowed")
        for opt in service.get("security_opt") or []:
            text = str(opt).lower().replace(" ", "")
            if "unconfined" in text or text in ("label:disable", "label=disable"):
                problems.append(f"{where}: security_opt {opt} is not allowed")
        runtime = service.get("runtime")
        if runtime not in (None, "runc"):
            problems.append(f"{where}: runtime {runtime} is not allowed")
        for source in service.get("volumes_from") or []:
            if str(source).startswith("container:"):
                problems.append(f"{where}: volumes_from {source} is not allowed")
        extends = service.get("extends")
        if isinstance(extends, dict) and extends.get("file"):
            problems.append(f"{where}: extends from another file is not allowed")
        deploy = service.get("deploy")
        if isinstance(deploy, dict):
            reservations = (deploy.get("resources") or {}).get("reservations") or {}
            if isinstance(reservations, dict) and reservations.get("devices"):
                problems.append(f"{where}: deploy device reservations are not allowed")
        problems += limits.problems(where, service, config)
        problems += _volume_problems(where, service.get("volumes"))
        problems += _file_ref_problems(where, "env_file", _env_file_paths(service.get("env_file")))
        labels = labels_dict(service.get("labels"))
        if labels is None:
            problems.append(f"{where}: labels must be a mapping or a list")
        else:
            problems += [f"{where}: label {k} is reserved for the agent" for k in (MANAGED, TRACKER) if k in labels]
            if str(labels.get(BASTION, "")).lower() == "true":
                bastions.append(name)
            if str(labels.get(RUNNER, "")).lower() == "true":
                runners.append(name)
        if env_dict(service.get("environment")) is None:
            problems.append(f"{where}: environment must be a mapping or a list")
        networks = service.get("networks")
        if isinstance(networks, dict) and ACCESS_NETWORK in networks or isinstance(networks, list) and ACCESS_NETWORK in networks:
            problems.append(f"{where}: network {ACCESS_NETWORK} is reserved for the agent")
    if len(bastions) > 1:
        problems.append(f"only one service may be labelled {BASTION}: {', '.join(bastions)}")
    if len(runners) > 1:
        problems.append(f"only one service may be labelled {RUNNER}: {', '.join(runners)}")

    for name, network in (data.get("networks") or {}).items():
        where = f"network {name}"
        if name == ACCESS_NETWORK:
            problems.append(f"{where}: the name is reserved for the agent")
        if network is None:
            continue
        if not isinstance(network, dict):
            problems.append(f"{where}: must be a mapping")
            continue
        if network.get("external"):
            problems.append(f"{where}: external networks are not allowed")
        if network.get("driver") not in (None, "bridge"):
            problems.append(f"{where}: driver {network.get('driver')} is not allowed")
        if network.get("driver_opts"):
            problems.append(f"{where}: driver_opts are not allowed")
        for pool in ((network.get("ipam") or {}).get("config") or []):
            subnet = pool.get("subnet") if isinstance(pool, dict) else None
            if not subnet:
                continue
            try:
                net = ipaddress.ip_network(str(subnet), strict=False)
            except ValueError:
                problems.append(f"{where}: subnet {subnet} is not valid")
                continue
            for blocked in reserved:
                if net.version == blocked.version and net.overlaps(blocked):
                    problems.append(f"{where}: subnet {subnet} overlaps the reserved {blocked}")
        problems += _reserved_label_problems(where, network)

    for name, volume in (data.get("volumes") or {}).items():
        where = f"volume {name}"
        if volume is None:
            continue
        if not isinstance(volume, dict):
            problems.append(f"{where}: must be a mapping")
            continue
        if volume.get("external"):
            problems.append(f"{where}: external volumes are not allowed")
        if volume.get("driver") not in (None, "local"):
            problems.append(f"{where}: driver {volume.get('driver')} is not allowed")
        if volume.get("driver_opts"):
            problems.append(f"{where}: driver_opts are not allowed")
        problems += _reserved_label_problems(where, volume)

    for section in ("secrets", "configs"):
        for name, item in (data.get(section) or {}).items():
            where = f"{section[:-1]} {name}"
            if not isinstance(item, dict):
                problems.append(f"{where}: must be a mapping")
                continue
            if item.get("external"):
                problems.append(f"{where}: external is not allowed")
            if "environment" in item:
                problems.append(f"{where}: environment sources are not allowed")
            if "file" in item:
                problems += _file_ref_problems(where, "file", [item["file"]])
    return problems


def _reserved_label_problems(where, definition):
    labels = labels_dict(definition.get("labels"))
    if labels is None:
        return [f"{where}: labels must be a mapping or a list"]
    return [f"{where}: label {k} is reserved for the agent" for k in (MANAGED, TRACKER) if k in labels]


def _env_file_paths(env_file):
    if env_file is None:
        return []
    items = env_file if isinstance(env_file, list) else [env_file]
    return [item.get("path") if isinstance(item, dict) else item for item in items]


def _file_ref_problems(where, key, paths):
    problems = []
    for path in paths:
        if not isinstance(path, str) or not path:
            problems.append(f"{where}: {key} must be a path")
        elif path.startswith(("/", "~")):
            problems.append(f"{where}: {key} {path} must be relative to the compose file")
        elif SOCKET.search(path):
            problems.append(f"{where}: {key} {path} is not allowed")
    return problems


def _volume_problems(where, volumes):
    problems = []
    if volumes is None:
        return problems
    if not isinstance(volumes, list):
        return [f"{where}: volumes must be a list"]
    for volume in volumes:
        if isinstance(volume, str):
            source = volume.split(":", 1)[0] if ":" in volume else None
            if source and is_host_path(source) and SOCKET.search(posixpath.normpath(source)):
                problems.append(f"{where}: mounting {source} is not allowed")
        elif isinstance(volume, dict):
            kind = volume.get("type")
            if kind in ("npipe", "cluster", "image"):
                problems.append(f"{where}: {kind} mounts are not allowed")
            source = volume.get("source")
            if isinstance(source, str) and (kind == "bind" or is_host_path(source)) \
                    and SOCKET.search(posixpath.normpath(source)):
                problems.append(f"{where}: mounting {source} is not allowed")
            bind = volume.get("bind") or {}
            if isinstance(bind, dict) and bind.get("propagation") not in (None, "rprivate", "private"):
                problems.append(f"{where}: bind propagation {bind.get('propagation')} is not allowed")
        else:
            problems.append(f"{where}: unreadable volume entry")
    return problems


LOG_OPTIONS = {"max-size": "10m", "max-file": "3"}


def _bound_logs(service):
    """Rotated container logs on any host: json-file at 10 MB x 3, unless the lab sizes them itself."""
    settings = service.get("logging")
    if not isinstance(settings, dict):
        service["logging"] = {"driver": "json-file", "options": dict(LOG_OPTIONS)}
        return
    if settings.get("driver") in (None, "json-file", "local"):
        settings.setdefault("driver", "json-file")
        options = settings.get("options")
        if not isinstance(options, dict):
            options = settings["options"] = {}
        for key, value in LOG_OPTIONS.items():
            options.setdefault(key, value)


def _add_labels(definition, project):
    labels = labels_dict(definition.get("labels")) or {}
    # Checks find the runner by the exact value
    for key in (RUNNER, ACCOUNTS):
        if str(labels.get(key, "")).lower() == "true":
            labels[key] = "true"
    labels[MANAGED] = "true"
    labels[TRACKER] = project
    definition["labels"] = labels


def rewrite(text, project, copy_dir, config, bastion_port=None, credentials=None, segments=()):
    """The submitted file made safe to run as one copy; raises PolicyViolation or InvalidCompose."""
    data = load(text)
    problems = check_policy(data, config)
    if problems:
        raise PolicyViolation("The compose file breaks the agent's policy", problems)
    data = copy.deepcopy(data)
    files_dir = posixpath.join(copy_dir, "files")
    warnings, binds, images, effective = [], [], [], {}
    data.pop("name", None)
    data.pop("version", None)
    uses_default = False
    bastion = None

    for name, service in data["services"].items():
        if service.pop("ports", None):
            warnings.append(f"service {name}: ports dropped; only the agent publishes ports")
        if service.pop("container_name", None):
            warnings.append(f"service {name}: container_name dropped")
        service["pull_policy"] = "never"
        effective[name] = limits.apply(service, config)
        _bound_logs(service)
        if config.container_disk:
            service["storage_opt"] = {"size": limits.format_bytes(config.container_disk)}
        images.append(str(service["image"]))
        labels = labels_dict(service.get("labels"))
        if str(labels.get(BASTION, "")).lower() == "true":
            bastion = name
        _add_labels(service, project)
        if isinstance(service.get("volumes"), list):
            service["volumes"] = [_rewrite_volume(v, files_dir, binds) for v in service["volumes"]]
        if "env_file" in service:
            service["env_file"] = _rewrite_env_file(service["env_file"], files_dir)
        if service.get("network_mode") is None and (
                not service.get("networks") or "default" in service["networks"]):
            uses_default = True

    for section in ("networks", "volumes"):
        definitions = data.get(section) or {}
        for key in list(definitions):
            definition = definitions[key] or {}
            definition.pop("name", None)
            _add_labels(definition, project)
            if section == "networks" and config.isolate_networks:
                definition["internal"] = True
            definitions[key] = definition
        if definitions:
            data[section] = definitions

    for section in ("secrets", "configs"):
        for item in (data.get(section) or {}).values():
            if "file" in item:
                item["file"] = posixpath.join(files_dir, files_path(item["file"]))
            item.pop("name", None)

    if uses_default:
        networks = data.setdefault("networks", {})
        default = networks.get("default") or {}
        if config.isolate_networks:
            default["internal"] = True
        _add_labels(default, project)
        networks["default"] = default

    if bastion:
        service = data["services"][bastion]
        if credentials:
            env = env_dict(service.get("environment")) or {}
            env["AMATERASU_USER"] = str(credentials.get("user", ""))
            env["AMATERASU_PASSWORD"] = str(credentials.get("password", ""))
            service["environment"] = env
        if config.player_address and bastion_port:
            service["ports"] = [{"target": 22, "published": str(bastion_port), "host_ip": config.player_address,
                                 "protocol": "tcp"}]
            access = {"driver": "bridge",
                      "driver_opts": {"com.docker.network.bridge.enable_ip_masquerade": "false"}}
            _add_labels(access, project)
            data.setdefault("networks", {})[ACCESS_NETWORK] = access
            networks = service.get("networks")
            if not networks:
                service["networks"] = ["default", ACCESS_NETWORK]
            elif isinstance(networks, list):
                networks.append(ACCESS_NETWORK)
            else:
                networks[ACCESS_NETWORK] = None

    for name, definition in (data.get("networks") or {}).items():
        definition.setdefault("driver_opts", {})["com.docker.network.bridge.name"] = bridge_name(project, name)
        if name in segments:
            # VXLAN's 50-byte header inside the management network's 1500
            definition["driver_opts"]["com.docker.network.driver.mtu"] = "1450"

    outside = [b for b in binds if not (b + "/").startswith(files_dir + "/")]
    if outside:
        raise PolicyViolation("The compose file breaks the agent's policy",
                              [f"bind mount {b} is outside the copy's files" for b in outside])
    dumped = yaml.safe_dump(data, default_flow_style=False, sort_keys=False)
    return Rewrite(data, dumped, binds, warnings, list(dict.fromkeys(images)), bastion, effective)


def _rewrite_volume(volume, files_dir, binds):
    if isinstance(volume, str):
        parts = volume.split(":", 2)
        if len(parts) < 2 or not is_host_path(parts[0]):
            return volume
        source = posixpath.join(files_dir, files_path(parts[0])).rstrip("/")
        binds.append(source)
        parts[0] = source
        return ":".join(parts)
    if isinstance(volume, dict):
        volume = dict(volume)
        source = volume.get("source")
        if isinstance(source, str) and (volume.get("type") == "bind" or is_host_path(source)):
            rewritten = posixpath.join(files_dir, files_path(source)).rstrip("/")
            binds.append(rewritten)
            volume["source"] = rewritten
        return volume
    return volume


def _rewrite_env_file(env_file, files_dir):
    items = env_file if isinstance(env_file, list) else [env_file]
    out = []
    for item in items:
        if isinstance(item, dict):
            item = dict(item)
            item["path"] = posixpath.join(files_dir, files_path(item["path"]))
            out.append(item)
        else:
            out.append(posixpath.join(files_dir, files_path(item)))
    return out


def looks_like_file(path):
    last = path.rsplit("/", 1)[-1]
    return last.rfind(".") > 0
