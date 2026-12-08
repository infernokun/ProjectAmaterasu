"""Checks: runs a lab's checker in a copy's runner container with a player's code (API.md, Checks)."""

import asyncio
import json
import re
import secrets
import time

from . import compose, docker
from .errors import AgentError, BadRequest, NotFound, Timeout

CHECK_ID = re.compile(r"^[a-z0-9][a-z0-9-]{0,63}$")
CHECKER = "/usr/local/bin/amaterasu-check"
MAX_CODE = 64 * 1024
MAX_NAME = 128
MAX_STDOUT = 256 * 1024
MAX_STDERR = 16 * 1024
MAX_MESSAGE = 2000
MAX_OUTPUT = 8 * 1024
DEFAULT_TIMEOUT = 20
MAX_TIMEOUT = 60
# The checker's own timeout fires first; the CLI gets a little longer to report it
GRACE = 5
PER_COPY = 4
MAX_WAITING = 8
# In the container: kill the checker at the deadline when the image has timeout(1)
WRAPPER = ('if command -v timeout >/dev/null 2>&1; then exec timeout -s KILL "$0" "$1" "$2"; fi; '
           'exec "$1" "$2"')
# After a timeout: whatever still carries the run's id (busybox timeout only kills the checker itself)
REAPER = ('for d in /proc/[0-9]*; do tr "\\0" "\\n" < "$d/environ" 2>/dev/null | grep -qx "AMATERASU_RUN_ID=$0" '
          '&& kill -KILL "${d#/proc/}" 2>/dev/null; done; true')


class CheckerError(AgentError):
    status, code = 502, "checker_error"


class Busy(AgentError):
    status, code = 429, "busy"


def _text(body, key, required=False):
    value = body.get(key)
    if value is None:
        if required:
            raise BadRequest(f"{key} is required")
        return ""
    if not isinstance(value, str):
        raise BadRequest(f"{key} must be a string")
    return value


def _name(body, key):
    value = _text(body, key)
    if len(value) > MAX_NAME or any(ord(c) < 32 or ord(c) == 127 for c in value):
        raise BadRequest(f"{key} must be at most {MAX_NAME} printable characters")
    return value


def parse_request(body):
    check_id = _text(body, "checkId", required=True)
    if not CHECK_ID.match(check_id):
        raise BadRequest("checkId is 1-64 lowercase letters, digits or -, starting with a letter or digit")
    code = body.get("code")
    if code is not None and not isinstance(code, str):
        raise BadRequest("code must be a string")
    try:
        data = code.encode("utf-8") if code else b""
    except UnicodeEncodeError:
        raise BadRequest("code must be valid UTF-8")
    if len(data) > MAX_CODE:
        raise BadRequest(f"code is larger than {MAX_CODE // 1024} KiB")
    timeout = body.get("timeoutSeconds", DEFAULT_TIMEOUT)
    if isinstance(timeout, bool) or not isinstance(timeout, (int, float)):
        raise BadRequest("timeoutSeconds must be a number")
    timeout = max(1, min(int(timeout), MAX_TIMEOUT))
    return check_id, data, _name(body, "player"), _name(body, "team"), timeout


def parse_result(out):
    """The checker's verdict: the last non-empty line of stdout, a JSON object with a boolean pass."""
    lines = [line for line in out.splitlines() if line.strip()]
    if not lines:
        raise CheckerError("The checker printed no result")
    try:
        verdict = json.loads(lines[-1])
    except ValueError:
        raise CheckerError("The checker's last line is not JSON", [lines[-1][:200]])
    if not isinstance(verdict, dict) or not isinstance(verdict.get("pass"), bool):
        raise CheckerError("The checker's result has no boolean pass", [lines[-1][:200]])
    message, output = verdict.get("message"), verdict.get("output")
    return {
        "pass": verdict["pass"],
        "message": str(message)[:MAX_MESSAGE] if message is not None else "",
        "output": str(output)[:MAX_OUTPUT] if output is not None else "",
    }


class Checks:
    """At most PER_COPY checks run at once in a copy, MAX_WAITING more wait for a slot; checks never take the copy's lock."""

    def __init__(self, labs):
        self.labs = labs
        self._slots = {}
        self._waiting = {}

    def _slot(self, project):
        return self._slots.setdefault(project, asyncio.Semaphore(PER_COPY))

    async def runner(self, project):
        ids = await self.labs._containers(project, ["--filter", f"label={compose.RUNNER}=true",
                                                    "--filter", "status=running"])
        return ids[0] if ids else None

    async def run(self, project, body):
        self.labs.require_project(project)
        check_id, code, player, team, timeout = parse_request(body)
        if self.labs.meta(project) is None:
            raise NotFound(f"No lab copy {project} on this host")
        container = await self.runner(project)
        if not container:
            raise NotFound(f"No running {compose.RUNNER} service in {project}")
        slot = self._slot(project)
        if slot.locked():
            if self._waiting.get(project, 0) >= MAX_WAITING:
                raise Busy(f"{PER_COPY} checks are running in {project} and {MAX_WAITING} are waiting; try again shortly")
            self._waiting[project] = self._waiting.get(project, 0) + 1
            try:
                await asyncio.wait_for(slot.acquire(), timeout)
            except asyncio.TimeoutError:
                raise Busy(f"No free check slot in {project} within {timeout} s; try again shortly")
            finally:
                self._waiting[project] -= 1
        else:
            await slot.acquire()
        try:
            return await self._exec(container, check_id, code, player, team, timeout)
        finally:
            slot.release()

    async def _exec(self, container, check_id, code, player, team, timeout):
        run_id = secrets.token_hex(16)
        args = ["exec", "-i", "-u", "0",
                "-e", f"AMATERASU_PLAYER={player}", "-e", f"AMATERASU_TEAM={team}", "-e", f"AMATERASU_RUN_ID={run_id}",
                container, "sh", "-c", WRAPPER, str(timeout), CHECKER, check_id]
        started = time.monotonic()
        try:
            result = await docker.run_capped(args, timeout + GRACE, code, MAX_STDOUT, MAX_STDERR)
        except Timeout:
            await self._reap(container, run_id)
            raise Timeout(f"The checker ran for more than {timeout} s")
        elapsed = time.monotonic() - started
        if result.overflow:
            await self._reap(container, run_id)
            raise CheckerError(f"The checker printed more than {MAX_STDOUT // 1024} KiB")
        if result.code in (124, 137) and elapsed >= timeout - 0.5:
            await self._reap(container, run_id)
            raise Timeout(f"The checker ran for more than {timeout} s")
        if not result.ok:
            raise CheckerError(f"The checker exited with {result.code}", result.tail(10))
        verdict = parse_result(result.out)
        verdict["durationMs"] = int(elapsed * 1000)
        return verdict

    async def _reap(self, container, run_id):
        try:
            await docker.run(["exec", "-u", "0", container, "sh", "-c", REAPER, run_id], 15)
        except AgentError:
            pass
