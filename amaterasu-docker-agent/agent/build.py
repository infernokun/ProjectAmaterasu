"""Builds a lab's image from a builder base, the author's files and setup script (API.md, Builds)."""

import asyncio
import json
import os
import re
import shlex
import shutil
import tarfile
import tempfile

from . import docker
from .errors import (
    AgentError,
    BadRequest,
    Conflict,
    NotFound,
    PolicyViolation,
    TooLarge,
)

BASE = "amaterasu.base"
BUILT_FROM = "amaterasu.built-from"
BUILT_REPO = "amaterasu-built/"
TAG = re.compile(r"^amaterasu-built/[a-z0-9][a-z0-9._-]{0,63}:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$")
REF = re.compile(r"^[a-z0-9][a-z0-9._/-]{0,199}(:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?$")
OWNER = re.compile(r"^[a-z_][a-z0-9_-]{0,31}$")
MODE = re.compile(r"^[0-7]{3,4}$")
MANIFEST = "amaterasu-build.json"
SETUP = "setup.sh"
MAX_FILES = 2000

_lock = asyncio.Lock()


class BuildFailed(AgentError):
    status, code = 422, "build_failed"


def check_tag(tag):
    if not isinstance(tag, str) or not TAG.match(tag):
        raise BadRequest("tag must look like amaterasu-built/<name>:<version>")
    return tag


def check_ref(ref, what="base"):
    if not isinstance(ref, str) or not REF.match(ref):
        raise BadRequest(f"{what} must be an image reference")
    return ref


async def base_labels(config, ref):
    """The base's amaterasu.* labels; refuses an image that isn't a builder base."""
    result = await docker.run(["image", "inspect", "--format", "{{json .Config.Labels}}", ref], config.cmd_timeout)
    if not result.ok:
        raise NotFound(f"Base image {ref} is not on this host")
    labels = json.loads(result.out or "null") or {}
    if not labels.get(BASE):
        raise PolicyViolation(f"{ref} is not a builder base (no {BASE} label)")
    return {k: v for k, v in labels.items() if k.startswith("amaterasu.")}


def read_manifest(directory):
    path = os.path.join(directory, MANIFEST)
    if not os.path.exists(path):
        return []
    try:
        with open(path, encoding="utf-8") as file:
            data = json.load(file)
    except (OSError, ValueError):
        raise BadRequest(f"{MANIFEST} must be JSON")
    files = data.get("files") if isinstance(data, dict) else None
    if files is None:
        return []
    if not isinstance(files, list) or len(files) > MAX_FILES:
        raise BadRequest(f"{MANIFEST}: files must be a list of at most {MAX_FILES}")
    checked = []
    for entry in files:
        if not isinstance(entry, dict):
            raise BadRequest(f"{MANIFEST}: each file is an object")
        path_ = entry.get("path")
        if not isinstance(path_, str) or not path_.startswith("/") or "\0" in path_ \
                or any(part in ("..",) for part in path_.split("/")):
            raise BadRequest(f"{MANIFEST}: bad path {path_!r}")
        owner = entry.get("owner") or "root"
        group = entry.get("group") or owner
        mode = entry.get("mode")
        if not OWNER.match(owner) or not OWNER.match(group):
            raise BadRequest(f"{MANIFEST}: bad owner for {path_}")
        if mode is not None and (not isinstance(mode, str) or not MODE.match(mode)):
            raise BadRequest(f"{MANIFEST}: mode for {path_} must be octal like 0644")
        checked.append({"path": path_, "owner": owner, "group": group, "mode": mode})
    return checked


def build_script(files, has_setup):
    """Owners and modes first (the base's users exist), then the author's setup, which may change anything."""
    lines = ["#!/bin/sh", "set -eu"]
    for f in files:
        quoted = shlex.quote(f["path"])
        lines.append(f"chown {shlex.quote(f['owner'] + ':' + f['group'])} {quoted}")
        if f["mode"]:
            lines.append(f"chmod {f['mode']} {quoted}")
    if has_setup:
        lines += [f"chmod 0700 /tmp/.amaterasu/{SETUP}",
                  f"if head -c2 /tmp/.amaterasu/{SETUP} | grep -q '^#!'; then /tmp/.amaterasu/{SETUP}; "
                  f"else sh /tmp/.amaterasu/{SETUP}; fi"]
    return "\n".join(lines) + "\n"


def dockerfile(base):
    return "\n".join([
        f"FROM {base}",
        "COPY root/ /",
        "COPY .amaterasu/ /tmp/.amaterasu/",
        "RUN sh /tmp/.amaterasu/build.sh && rm -rf /tmp/.amaterasu",
        f"LABEL {BUILT_FROM}={json.dumps(base)}",
        "",
    ])


def unpack(archive, directory, limit):
    """Extracts only root/**, setup.sh and the manifest; links, devices and escapes are refused."""
    total, count = 0, 0
    try:
        with tarfile.open(archive, "r:*") as tar:
            for member in tar:
                name = member.name.removeprefix("./").rstrip("/") if member.name not in (".", "./") else ""
                if not name:
                    continue
                if not (name in (SETUP, MANIFEST) or name == "root" or name.startswith("root/")):
                    raise BadRequest(f"Unexpected entry {member.name!r}: only root/, {SETUP} and {MANIFEST}")
                if not (member.isfile() or member.isdir()):
                    raise PolicyViolation(f"{member.name}: only files and folders (no links or devices)")
                count += 1
                total += member.size
                if count > 20000:
                    raise TooLarge("Too many entries in the build context")
                if total > limit:
                    raise TooLarge(f"The build context is over {limit >> 20} MB")
                tar.extract(member, directory, filter="data")
    except tarfile.TarError as e:
        raise BadRequest(f"The body must be a tar archive: {e}")
    os.makedirs(os.path.join(directory, "root"), exist_ok=True)


async def receive(request, path, limit):
    size = 0
    with open(path, "wb") as file:
        async for chunk in request.content.iter_chunked(1 << 20):
            size += len(chunk)
            if size > limit:
                raise TooLarge(f"The build context is over {limit >> 20} MB")
            file.write(chunk)
    if size == 0:
        raise BadRequest("The body is empty: send a tar of root/, setup.sh and amaterasu-build.json")


async def build(request, config):
    base = check_ref(request.query.get("base"))
    tag = check_tag(request.query.get("tag"))
    labels = await base_labels(config, base)
    limit = config.build_max_mb << 20
    if _lock.locked():
        raise Conflict("Another build is running on this host; try again in a moment")
    async with _lock:
        os.makedirs(config.data_dir, exist_ok=True)
        work = tempfile.mkdtemp(prefix="build-", dir=config.data_dir)
        try:
            archive = os.path.join(work, "context.tar")
            await receive(request, archive, limit)
            context = os.path.join(work, "context")
            os.makedirs(context)
            unpack(archive, context, limit)
            os.remove(archive)
            files = read_manifest(context)
            has_setup = os.path.isfile(os.path.join(context, SETUP))
            helper = os.path.join(context, ".amaterasu")
            os.makedirs(helper)
            if has_setup:
                shutil.move(os.path.join(context, SETUP), os.path.join(helper, SETUP))
            if os.path.exists(os.path.join(context, MANIFEST)):
                os.remove(os.path.join(context, MANIFEST))
            with open(os.path.join(helper, "build.sh"), "w", encoding="utf-8") as file:
                file.write(build_script(files, has_setup))
            spec = os.path.join(work, "Dockerfile")
            with open(spec, "w", encoding="utf-8") as file:
                file.write(dockerfile(base))
            result = await docker.run(["build", "--network", "none", "--pull=false", "--progress", "plain",
                                       "-t", tag, "-f", spec, context], config.build_timeout)
            log = result.tail(200)
            if not result.ok:
                raise BuildFailed("The build failed", log)
            inspect = await docker.check(["image", "inspect", "--format", "{{.Id}} {{.Size}}", tag],
                                         config.cmd_timeout, "Could not inspect the built image")
            image_id, _, size = inspect.out.strip().partition(" ")
            return {"image": tag, "id": image_id, "size": int(size or 0), "base": base,
                    "baseLabels": labels, "log": log}
        finally:
            shutil.rmtree(work, ignore_errors=True)


async def remove(config, ref):
    """Removes a built image; one a container still uses is kept (409)."""
    check_tag(ref)
    result = await docker.run(["image", "rm", ref], config.cmd_timeout)
    if result.ok:
        return {"removed": ref}
    text = " ".join(result.tail(5))
    if "No such image" in text:
        raise NotFound(f"No image {ref}")
    if "conflict" in text.lower() or "being used" in text:
        raise Conflict(f"{ref} is still used by a container", result.tail(5))
    raise AgentError("docker image rm failed", result.tail(), status=502, code="docker_error")
