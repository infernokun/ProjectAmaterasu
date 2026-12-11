"""Lab copies: one Compose project each, kept in AGENT_DATA_DIR/labs/<project>."""

import asyncio
import base64
import datetime
import errno
import ipaddress
import json
import logging
import os
import re
import shutil
import socket
import stat

from . import compose, docker, host, limits
from . import segments as shared
from .errors import (
    BadRequest,
    Conflict,
    DiskLow,
    DockerError,
    ImagesMissing,
    NotFound,
    SubnetInUse,
)
from .firewall import HostFirewall

LOGGER = logging.getLogger(__name__)
MAX_TAIL = 10000
SERVICE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
SUBNET_CLASH = "Pool overlaps with other one on this address space"
SUBNET_MESSAGE = "A subnet this lab fixes is already used on this host; a lab with a fixed subnet runs one copy per host"


def now():
    return datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def parse_inspect(containers):
    """docker inspect output in the shape of the Amaterasu API's DockerServiceInfo."""
    services = []
    for c in containers:
        networks = (c.get("NetworkSettings") or {}).get("Networks") or {}
        config = c.get("Config") or {}
        state = c.get("State") or {}
        services.append({
            "name": str(c.get("Name", "")).lstrip("/"),
            "id": c.get("Id"),
            "state": state.get("Status", "unknown"),
            "service": (config.get("Labels") or {}).get("com.docker.compose.service"),
            "image": config.get("Image"),
            "ports": sorted((config.get("ExposedPorts") or {}).keys()),
            "volumes": [{"hostVolume": m.get("Source", ""), "containerVolume": m.get("Destination", "")}
                        for m in c.get("Mounts") or []],
            "ipAddresses": [n.get("IPAddress") for n in networks.values() if n.get("IPAddress")],
            "networks": list(networks.keys()),
            "health": (state.get("Health") or {}).get("Status"),
            "limits": limits.from_inspect(c.get("HostConfig") or {}),
        })
    return sorted(services, key=lambda s: (s["service"] or "", s["name"]))


def lab_subnets(containers, service):
    """The subnets of the lab networks a service's container joins, not the access network."""
    subnets = []
    for c in containers:
        if ((c.get("Config") or {}).get("Labels") or {}).get("com.docker.compose.service") != service:
            continue
        for name, network in ((c.get("NetworkSettings") or {}).get("Networks") or {}).items():
            if name.endswith("_" + compose.ACCESS_NETWORK) or not network.get("IPAddress"):
                continue
            try:
                subnet = str(ipaddress.ip_interface(f"{network['IPAddress']}/{network.get('IPPrefixLen') or 32}").network)
            except ValueError:
                continue
            if subnet not in subnets:
                subnets.append(subnet)
        break
    return subnets


def lab_state(meta, services):
    if not services:
        if meta is None:
            return "absent"
        return "missing" if meta.get("started") else "created"
    running = sum(1 for s in services if s["state"] == "running")
    if running == len(services):
        return "running"
    return "partial" if running else "stopped"


class Labs:
    def __init__(self, config):
        self.config = config
        self._locks = {}
        self._port_lock = asyncio.Lock()
        self.firewall = HostFirewall(config)
        self.segments = shared.Segments(config)
        os.makedirs(config.labs_dir, exist_ok=True)

    # --- paths and state -------------------------------------------------------------------------

    def lock(self, project):
        return self._locks.setdefault(project, asyncio.Lock())

    def require_project(self, project):
        if not compose.valid_project(project):
            raise BadRequest("Project ids are 1-63 lowercase letters, digits, - or _, starting with a letter or digit")

    def dir(self, project):
        return os.path.join(self.config.labs_dir, project)

    def files_dir(self, project):
        return os.path.join(self.dir(project), "files")

    def meta(self, project):
        try:
            with open(os.path.join(self.dir(project), "meta.json"), encoding="utf-8") as file:
                return json.load(file)
        except FileNotFoundError:
            return None

    def _save_meta(self, project, meta):
        path = os.path.join(self.dir(project), "meta.json")
        with open(path + ".tmp", "w", encoding="utf-8") as file:
            json.dump(meta, file, indent=2)
        os.replace(path + ".tmp", path)

    def _compose_args(self, project, *args):
        directory = self.dir(project)
        return ["compose", "-p", project, "-f", os.path.join(directory, "run.yaml"),
                "--project-directory", directory, *args]

    async def _containers(self, project, extra_filters=()):
        result = await docker.check(
            ["ps", "-aq", "--no-trunc", "--filter", f"label=com.docker.compose.project={project}",
             "--filter", f"label={compose.MANAGED}=true", "--filter", f"label={compose.TRACKER}={project}",
             *extra_filters], self.config.cmd_timeout, "Could not list the copy's containers")
        return result.out.split()

    async def _inspect_raw(self, project):
        ids = await self._containers(project)
        if not ids:
            return []
        # A container removed between ps and inspect makes inspect fail but still print the others
        result = await docker.run(["inspect", *ids], self.config.cmd_timeout)
        try:
            return json.loads(result.out or "[]")
        except ValueError:
            if result.ok:
                raise
            raise DockerError("Could not inspect containers", result.tail())

    def count(self):
        """Copies on this host by their directories, without asking Docker."""
        try:
            return sum(1 for p in os.listdir(self.config.labs_dir)
                       if compose.valid_project(p) and os.path.isdir(self.dir(p)))
        except FileNotFoundError:
            return 0

    async def inspect(self, project):
        return parse_inspect(await self._inspect_raw(project))

    async def status(self, project, require=True):
        self.require_project(project)
        meta = self.meta(project)
        containers = await self._inspect_raw(project)
        services = parse_inspect(containers)
        if meta is None and not services and require:
            raise NotFound(f"No lab copy {project} on this host")
        bastion = None
        if meta and meta.get("bastion") and meta["bastion"].get("port") and self.config.bastion_address:
            bastion = {"service": meta["bastion"]["service"], "address": self.config.bastion_address,
                       "port": meta["bastion"]["port"],
                       "labSubnets": lab_subnets(containers, meta["bastion"]["service"])}
        segments = [await self.segments.state(project, s, compose.bridge_name(project, s["network"]))
                    for s in (meta or {}).get("segments") or []]
        return {
            "project": project,
            "state": lab_state(meta, services),
            "dir": self.dir(project),
            "filesDir": self.files_dir(project),
            "services": services,
            "bastion": bastion,
            "segments": segments,
            "createdAt": meta.get("createdAt") if meta else None,
        }

    async def list(self):
        projects = set()
        if os.path.isdir(self.config.labs_dir):
            projects |= {p for p in os.listdir(self.config.labs_dir)
                         if compose.valid_project(p) and os.path.isdir(self.dir(p))}
        result = await docker.check(
            ["ps", "-a", "--filter", f"label={compose.MANAGED}=true", "--format", "{{json .Labels}}"],
            self.config.cmd_timeout, "Could not list containers")
        for line in result.out.splitlines():
            for pair in json.loads(line).split(","):
                key, _, value = pair.partition("=")
                if key == compose.TRACKER and compose.valid_project(value):
                    projects.add(value)
        labs = []
        for project in sorted(projects):
            status = await self.status(project, require=False)
            labs.append({"project": project, "state": status["state"], "services": len(status["services"]),
                         "running": sum(1 for s in status["services"] if s["state"] == "running"),
                         "createdAt": status["createdAt"], "bastion": status["bastion"]})
        return labs

    # --- files -----------------------------------------------------------------------------------

    def _write_file(self, project, path, content_b64, mode="0644"):
        files_dir = self.files_dir(project)
        if isinstance(path, str) and path.startswith("/"):
            if not (path + "/").startswith(files_dir + "/"):
                raise BadRequest(f"{path} is outside the copy's files")
            path = os.path.relpath(path, files_dir)
        relative = compose.safe_relative(path)
        if relative is None:
            raise BadRequest(f"Invalid file path {path!r}")
        try:
            content = base64.b64decode(content_b64 or "", validate=True)
            mode = int(str(mode or "0644"), 8) & 0o777
        except (ValueError, TypeError):
            raise BadRequest(f"{path}: content must be base64 and mode octal")
        # Walk without following symlinks: containers can plant them in their bind mounts
        fd = os.open(files_dir, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            parts = relative.split("/")
            for part in parts[:-1]:
                try:
                    os.mkdir(part, 0o755, dir_fd=fd)
                except FileExistsError:
                    pass
                try:
                    child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                except OSError as e:
                    if e.errno in (errno.ELOOP, errno.ENOTDIR):
                        raise BadRequest(f"{path}: {part} is not a plain directory")
                    raise
                os.close(fd)
                fd = child
            try:
                if stat.S_ISLNK(os.lstat(parts[-1], dir_fd=fd).st_mode):
                    raise BadRequest(f"{path} is a symlink")
            except FileNotFoundError:
                pass
            out = os.open(parts[-1], os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, mode, dir_fd=fd)
            with os.fdopen(out, "wb") as file:
                file.write(content)
            os.chmod(parts[-1], mode, dir_fd=fd)
        except IsADirectoryError:
            raise BadRequest(f"{path} is a directory")
        finally:
            os.close(fd)

    def _prepare_binds(self, rewrite, written):
        # Docker makes a directory for a missing bind source, which breaks file mounts
        for source in rewrite.bind_sources:
            if os.path.lexists(source) or source in written:
                continue
            if compose.looks_like_file(source):
                os.makedirs(os.path.dirname(source), exist_ok=True)
                open(source, "a").close()
            else:
                os.makedirs(source, exist_ok=True)

    # --- bastion ports ---------------------------------------------------------------------------

    def _used_ports(self, skip):
        used = set()
        for project in os.listdir(self.config.labs_dir):
            if project == skip:
                continue
            meta = self.meta(project) if compose.valid_project(project) else None
            if meta and meta.get("bastion") and meta["bastion"].get("port"):
                used.add(meta["bastion"]["port"])
        return used

    def _bindable(self, port):
        try:
            with socket.socket(socket.AF_INET6 if ":" in self.config.player_address else socket.AF_INET) as s:
                s.bind((self.config.player_address, port))
            return True
        except OSError as e:
            # The agent may not share the host's network namespace; then only the agent's own records count
            return e.errno != errno.EADDRINUSE

    def _other_metas(self, project):
        return [(p, self.meta(p)) for p in os.listdir(self.config.labs_dir)
                if p != project and compose.valid_project(p)]

    def _allocate_port(self, project):
        low, high = self.config.bastion_ports
        used = self._used_ports(project)
        for port in range(low, high + 1):
            if port not in used and self._bindable(port):
                return port
        raise Conflict(f"No free bastion port left in {low}-{high}")

    # --- operations ------------------------------------------------------------------------------

    async def _check_ownership(self, project):
        result = await docker.check(
            ["ps", "-a", "--filter", f"label=com.docker.compose.project={project}", "--format", "{{json .Labels}}"],
            self.config.cmd_timeout, "Could not list containers")
        for line in result.out.splitlines():
            labels = dict(pair.partition("=")[::2] for pair in json.loads(line).split(","))
            if labels.get(compose.MANAGED) != "true" or labels.get(compose.TRACKER) != project:
                raise Conflict(f"Compose project {project} exists on this host and was not made by the agent")

    def _require_disk(self):
        if not self.config.min_free_disk:
            return
        state = host.disk(self.config)
        if state["low"]:
            raise DiskLow(host.disk_message(state))

    async def _check_subnets(self, project, networks):
        """Refuses fixed subnets that another network on the host already has, before anything is made."""
        wanted = []
        for key, network in (networks or {}).items():
            for pool in (((network or {}).get("ipam") or {}).get("config") or []):
                subnet = pool.get("subnet") if isinstance(pool, dict) else None
                if subnet:
                    wanted.append((key, ipaddress.ip_network(str(subnet), strict=False)))
        if not wanted:
            return
        ids = (await docker.check(["network", "ls", "-q", "--no-trunc"], self.config.cmd_timeout,
                                  "Could not list networks")).out.split()
        if not ids:
            return
        # A network removed between ls and inspect makes inspect fail but still print the others
        result = await docker.run(["network", "inspect", *ids], self.config.cmd_timeout)
        try:
            existing = json.loads(result.out or "[]")
        except ValueError:
            raise DockerError("Could not inspect networks", result.tail())
        clashes = []
        for network in existing:
            if (network.get("Labels") or {}).get("com.docker.compose.project") == project:
                continue
            for pool in ((network.get("IPAM") or {}).get("Config") or []):
                try:
                    other = ipaddress.ip_network(str(pool.get("Subnet")), strict=False)
                except ValueError:
                    continue
                for key, subnet in wanted:
                    if subnet.version == other.version and subnet.overlaps(other):
                        clashes.append(f"network {key}: {subnet} overlaps {other} of {network.get('Name')}")
        if clashes:
            raise SubnetInUse(SUBNET_MESSAGE, clashes)

    async def put(self, project, body):
        self.require_project(project)
        text = body.get("compose")
        files = body.get("files") or []
        credentials = body.get("bastion")
        requested = body.get("segments")
        if not isinstance(files, list) or credentials is not None and not isinstance(credentials, dict):
            raise BadRequest("files must be a list and bastion an object")
        async with self.lock(project):
            meta = self.meta(project)
            if meta is None:
                await self._check_ownership(project)
                self._require_disk()
            directory = self.dir(project)
            probe = compose.rewrite(text, project, directory, self.config)
            segments = shared.validate(requested, probe.data.get("networks") or {}, self.config)
            shared.check_vnis(project, segments, self._other_metas(project))
            await self._check_subnets(project, probe.data.get("networks"))
            if meta and meta.get("segments") and [s for s in meta["segments"] if s not in segments]:
                await self.segments.remove(project, [s for s in meta["segments"] if s not in segments])
            async with self._port_lock:
                port = ((meta or {}).get("bastion") or {}).get("port")
                if probe.bastion_service and self.config.player_address and not port:
                    port = self._allocate_port(project)
                if not probe.bastion_service:
                    port = None
                if credentials is None and meta and meta.get("bastion"):
                    credentials = self._stored_credentials(project)
                rewrite = compose.rewrite(text, project, directory, self.config, port, credentials,
                                          {s["network"] for s in segments})
                os.makedirs(self.files_dir(project), exist_ok=True)
                os.chmod(directory, 0o700)
                created = (meta or {}).get("createdAt") or now()
                new_meta = {"project": project, "createdAt": created, "updatedAt": now(),
                            "started": bool(meta and meta.get("started")),
                            "bastion": {"service": rewrite.bastion_service, "port": port} if rewrite.bastion_service else None,
                            "segments": segments}
                self._save_meta(project, new_meta)
            with open(os.path.join(directory, "compose.yaml"), "w", encoding="utf-8") as file:
                file.write(text)
            fd = os.open(os.path.join(directory, "run.yaml"), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as file:
                file.write(rewrite.yaml)
            await asyncio.to_thread(self._write_all, project, files, rewrite)
            status = await self.status(project)
            status["warnings"] = rewrite.warnings
            status["limits"] = rewrite.limits
            return status

    def _write_all(self, project, files, rewrite):
        """Off the event loop: bodies may be tens of megabytes."""
        written = set()
        for item in files:
            if not isinstance(item, dict):
                raise BadRequest("Each file needs a path and content")
            self._write_file(project, item.get("path"), item.get("content"), item.get("mode"))
            written.add(os.path.join(self.files_dir(project), compose.safe_relative(item.get("path")) or ""))
        self._prepare_binds(rewrite, written)

    def _stored_credentials(self, project):
        # Credentials live only in run.yaml (mode 600); a replace without new ones keeps them
        try:
            with open(os.path.join(self.dir(project), "run.yaml"), encoding="utf-8") as file:
                data = compose.yaml.safe_load(file)
            meta = self.meta(project)
            env = compose.env_dict(data["services"][meta["bastion"]["service"]].get("environment")) or {}
            if "AMATERASU_USER" in env:
                return {"user": env["AMATERASU_USER"], "password": env.get("AMATERASU_PASSWORD", "")}
        except (OSError, KeyError, TypeError, compose.yaml.YAMLError):
            pass
        return None

    def compose_files(self, project):
        """The submitted and the rewritten file; the bastion password is masked."""
        self.require_project(project)
        self._require_files(project)
        with open(os.path.join(self.dir(project), "compose.yaml"), encoding="utf-8") as file:
            submitted = file.read()
        with open(os.path.join(self.dir(project), "run.yaml"), encoding="utf-8") as file:
            run = compose.yaml.safe_load(file)
        for service in run["services"].values():
            env = service.get("environment")
            if isinstance(env, dict) and "AMATERASU_PASSWORD" in env:
                env["AMATERASU_PASSWORD"] = "********"
        return {"compose": submitted, "run": compose.yaml.safe_dump(run, default_flow_style=False, sort_keys=False)}

    def _require_files(self, project):
        if self.meta(project) is None or not os.path.exists(os.path.join(self.dir(project), "run.yaml")):
            raise NotFound(f"No lab copy {project} on this host; PUT it first")

    def _images(self, project):
        with open(os.path.join(self.dir(project), "run.yaml"), encoding="utf-8") as file:
            data = compose.yaml.safe_load(file)
        return list(dict.fromkeys(str(s["image"]) for s in data["services"].values() if s.get("image")))

    async def missing_images(self, images):
        semaphore = asyncio.Semaphore(8)

        async def present(image):
            async with semaphore:
                result = await docker.run(["image", "inspect", "--format", "{{.Id}}", image], self.config.cmd_timeout)
                return image, result.out.strip() if result.ok else None

        found = await asyncio.gather(*(present(i) for i in images))
        return {i: d for i, d in found if d}, [i for i, d in found if not d]

    async def up(self, project, recreate=True):
        self.require_project(project)
        async with self.lock(project):
            self._require_files(project)
            _, missing = await self.missing_images(self._images(project))
            if missing:
                raise ImagesMissing(f"{len(missing)} image(s) are not loaded on this host", missing)
            await self.firewall.ensure()
            args = ["up", "-d", "--pull", "never"]
            args += ["--remove-orphans"] if recreate else ["--no-recreate"]
            result = await docker.run(self._compose_args(project, *args), self.config.up_timeout)
            meta = self.meta(project)
            meta["started"] = True
            self._save_meta(project, meta)
            if not result.ok:
                if SUBNET_CLASH in (result.err or "") + (result.out or ""):
                    raise SubnetInUse(SUBNET_MESSAGE, result.tail())
                raise DockerError("docker compose up failed", result.tail())
            await self._join_segments(project, meta)
            return await self.status(project)

    async def _join_segments(self, project, meta):
        problems = []
        for segment in meta.get("segments") or []:
            try:
                await self.segments.ensure(project, segment, compose.bridge_name(project, segment["network"]))
            except RuntimeError as e:
                problems.append(f"segment {segment['network']}: {e}")
        if problems:
            raise DockerError("The copy started but could not join its shared segments", problems)

    async def stop(self, project):
        self.require_project(project)
        async with self.lock(project):
            self._require_files(project)
            await docker.check(self._compose_args(project, "stop"), self.config.down_timeout, "docker compose stop failed")
            return await self.status(project)

    async def restart(self, project, services):
        self.require_project(project)
        for name in services:
            if not isinstance(name, str) or not SERVICE_NAME.match(name):
                raise BadRequest(f"Invalid service name {name!r}")
        async with self.lock(project):
            self._require_files(project)
            await docker.check(self._compose_args(project, "restart", *services), self.config.down_timeout,
                               "docker compose restart failed")
            return await self.status(project)

    async def logs(self, project, service, tail):
        self.require_project(project)
        self._require_files(project)
        args = ["logs", "--no-color", "--tail", str(max(1, min(tail, MAX_TAIL)))]
        if service and service != "all":
            if not SERVICE_NAME.match(service):
                raise BadRequest(f"Invalid service name {service!r}")
            args.append(service)
        result = await docker.run(self._compose_args(project, *args), self.config.cmd_timeout)
        if not result.ok:
            if "no such service" in (result.err or "").lower():
                raise NotFound(f"No service {service} in {project}")
            raise DockerError("docker compose logs failed", result.tail())
        return result.out + result.err

    async def write_files(self, project, files, restart):
        self.require_project(project)
        if not isinstance(files, list) or not isinstance(restart, list):
            raise BadRequest("files and restart must be lists")
        async with self.lock(project):
            self._require_files(project)
            await asyncio.to_thread(self._write_each, project, files)
        if restart:
            return await self.restart(project, restart)
        return await self.status(project)

    def _write_each(self, project, files):
        for item in files:
            if not isinstance(item, dict):
                raise BadRequest("Each file needs a path and content")
            self._write_file(project, item.get("path"), item.get("content"), item.get("mode"))

    async def down(self, project):
        self.require_project(project)
        async with self.lock(project):
            directory = self.dir(project)
            existed = os.path.isdir(directory)
            meta = self.meta(project) if existed else None
            if meta and meta.get("segments"):
                await self.segments.remove(project, meta["segments"])
            if existed and os.path.exists(os.path.join(directory, "run.yaml")):
                await docker.check(self._compose_args(project, "down", "-v", "--remove-orphans"),
                                   self.config.down_timeout, "docker compose down failed")
            removed = await self._remove_leftovers(project)
            if existed:
                # Off the loop: containers may have left many files behind
                await asyncio.to_thread(shutil.rmtree, directory, True)
            return {"project": project, "removed": existed or removed}

    async def _remove_leftovers(self, project):
        filters = ["--filter", f"label={compose.MANAGED}=true", "--filter", f"label={compose.TRACKER}={project}"]
        removed = False
        ids = (await docker.check(["ps", "-aq", *filters], self.config.cmd_timeout, "Could not list containers")).out.split()
        if ids:
            await docker.check(["rm", "-f", "-v", *ids], self.config.down_timeout, "Could not remove containers")
            removed = True
        for kind in ("network", "volume"):
            names = (await docker.check([kind, "ls", "-q", *filters], self.config.cmd_timeout,
                                        f"Could not list {kind}s")).out.split()
            if names:
                await docker.check([kind, "rm", *names], self.config.cmd_timeout, f"Could not remove {kind}s")
                removed = True
        return removed

    async def find_container(self, project, service):
        self.require_project(project)
        ids = await self._containers(project, ["--filter", f"label=com.docker.compose.service={service}",
                                               "--filter", "status=running"])
        return ids[0] if ids else None

