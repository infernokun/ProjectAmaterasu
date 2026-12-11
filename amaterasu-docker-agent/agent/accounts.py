"""Accounts: per-player logins in a copy's labelled services (API.md, Accounts)."""

import asyncio
import re

from . import compose, docker
from .check import Busy
from .errors import BadRequest, NotFound, Timeout

ACCOUNTS = compose.ACCOUNTS
SCRIPT = "/usr/local/bin/amaterasu-account"
ACTIONS = ("add", "lock", "unlock", "remove", "kill")
NAME = re.compile(r"^[a-z_][a-z0-9_-]{0,31}$")
MAX_PASSWORD = 256
TIMEOUT = 30
MAX_OUTPUT = 4096
MAX_LINES = 20
PER_COPY = 4
# A Join burst on a shared copy queues here rather than failing; only past this many waiting, or WAIT s, is it busy
MAX_WAITING = 256
WAIT = 90


def _name(body, key, required):
    value = body.get(key)
    if value is None:
        if required:
            raise BadRequest(f"{key} is required")
        return None
    if not isinstance(value, str) or not NAME.match(value):
        raise BadRequest(f"{key} is 1-32 lowercase letters, digits, _ or -, starting with a letter or _")
    return value


def parse_request(body):
    """(action, username, group, password); the password only for add."""
    action = body.get("action")
    if action not in ACTIONS:
        raise BadRequest(f"action is one of {', '.join(ACTIONS)}")
    username = _name(body, "username", True)
    if username == "root":
        raise BadRequest("username may not be root")
    group = _name(body, "group", False)
    if group is not None and action != "add":
        raise BadRequest("group is only taken by add")
    if group == "root":
        raise BadRequest("group may not be root")
    password = None
    if action == "add":
        password = body.get("password")
        if not isinstance(password, str) or not 1 <= len(password) <= MAX_PASSWORD:
            raise BadRequest(f"add needs a password of 1-{MAX_PASSWORD} characters")
        if any(ord(c) < 32 or ord(c) == 127 for c in password):
            raise BadRequest("password may not hold control characters")
        try:
            password.encode("utf-8")
        except UnicodeEncodeError:
            raise BadRequest("password must be valid UTF-8")
    elif body.get("password") is not None:
        raise BadRequest("password is only taken by add")
    return action, username, group, password


def _tail(text):
    lines = [line for line in text.strip().splitlines() if line.strip()][-MAX_LINES:]
    return "\n".join(lines)[-MAX_OUTPUT:]


class Accounts:
    """At most PER_COPY account calls run at once in a copy, the rest wait their turn in order; like checks, they
    never take the copy's lock."""

    def __init__(self, labs):
        self.labs = labs
        self._slots = {}
        self._waiting = {}

    async def services(self, project):
        """(container id, service) of the copy's running labelled containers."""
        result = await docker.check(
            ["ps", "--no-trunc", "--format", '{{.ID}} {{.Label "com.docker.compose.service"}}',
             "--filter", f"label=com.docker.compose.project={project}",
             "--filter", f"label={compose.MANAGED}=true", "--filter", f"label={compose.TRACKER}={project}",
             "--filter", f"label={ACCOUNTS}=true", "--filter", "status=running"],
            self.labs.config.cmd_timeout, "Could not list the copy's containers")
        found = []
        for line in result.out.splitlines():
            parts = line.split(None, 1)
            if parts:
                found.append((parts[0], parts[1].strip() if len(parts) > 1 else ""))
        return sorted(found, key=lambda item: (item[1], item[0]))

    async def run(self, project, body):
        self.labs.require_project(project)
        action, username, group, password = parse_request(body)
        if self.labs.meta(project) is None:
            raise NotFound(f"No lab copy {project} on this host")
        containers = await self.services(project)
        if not containers:
            raise NotFound(f"No running {ACCOUNTS} service in {project}")
        slot = self._slots.setdefault(project, asyncio.Semaphore(PER_COPY))
        if slot.locked():
            if self._waiting.get(project, 0) >= MAX_WAITING:
                raise Busy(f"{PER_COPY} account calls are running in {project} and {MAX_WAITING} are waiting")
            self._waiting[project] = self._waiting.get(project, 0) + 1
            try:
                await asyncio.wait_for(slot.acquire(), WAIT)
            except asyncio.TimeoutError:
                raise Busy(f"No free account slot in {project} within {WAIT} s; try again shortly")
            finally:
                self._waiting[project] -= 1
        else:
            await slot.acquire()
        try:
            stdin = (password + "\n").encode() if password is not None else b""
            args = [action, username] + (["--group", group] if group else [])
            results = await asyncio.gather(*(self._exec(c, s, args, stdin) for c, s in containers))
        finally:
            slot.release()
        return {"action": action, "username": username, "ok": all(r["ok"] for r in results), "services": results}

    async def _exec(self, container, service, args, stdin):
        try:
            result = await docker.run(["exec", "-i", "-u", "0", container, SCRIPT, *args], TIMEOUT, stdin)
        except Timeout:
            return {"service": service, "ok": False, "exitCode": None, "output": "timed out"}
        output = _tail((result.out or "") + ("\n" if result.out and result.err else "") + (result.err or ""))
        return {"service": service, "ok": result.ok, "exitCode": result.code, "output": output}
