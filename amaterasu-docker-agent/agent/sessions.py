"""Sessions: open SSH connections in a copy's login containers (API.md, Sessions)."""

import asyncio

from . import compose, docker
from .errors import NotFound, Timeout

SSH_PORT = 22
ESTABLISHED = "01"
TIMEOUT = 10
LOGIN_LABELS = (compose.BASTION, compose.ACCOUNTS)


def count_ssh(text, port=SSH_PORT):
    """Established connections to the local port in /proc/net/tcp{,6} text."""
    count = 0
    for line in text.splitlines():
        fields = line.split()
        if len(fields) < 4 or ":" not in fields[1]:
            continue
        local_port = fields[1].rsplit(":", 1)[1]
        try:
            if int(local_port, 16) == port and fields[3] == ESTABLISHED:
                count += 1
        except ValueError:
            continue
    return count


class Sessions:
    """Reads only: no lock and no slots, as a status read."""

    def __init__(self, labs):
        self.labs = labs

    async def login_services(self, project):
        """(container id, service) of the copy's running containers labelled bastion or accounts."""
        result = await docker.check(
            ["ps", "--no-trunc", "--format",
             '{{.ID}} {{.Label "com.docker.compose.service"}} {{.Label "' + compose.BASTION + '"}} {{.Label "'
             + compose.ACCOUNTS + '"}}',
             "--filter", f"label=com.docker.compose.project={project}",
             "--filter", f"label={compose.MANAGED}=true", "--filter", f"label={compose.TRACKER}={project}",
             "--filter", "status=running"],
            self.labs.config.cmd_timeout, "Could not list the copy's containers")
        found = []
        for line in result.out.splitlines():
            parts = line.split()
            if len(parts) < 2:
                continue
            if any(flag.lower() == "true" for flag in parts[2:]):
                found.append((parts[0], parts[1]))
        return sorted(found, key=lambda item: (item[1], item[0]))

    async def count(self, project):
        self.labs.require_project(project)
        if self.labs.meta(project) is None:
            raise NotFound(f"No lab copy {project} on this host")
        containers = await self.login_services(project)
        results = await asyncio.gather(*(self._read(c, s) for c, s in containers))
        return {"sessions": sum(r["sessions"] for r in results), "services": results}

    async def _read(self, container, service):
        try:
            result = await docker.run(["exec", "-u", "0", container, "cat", "/proc/net/tcp", "/proc/net/tcp6"], TIMEOUT)
        except Timeout:
            return {"service": service, "ok": False, "sessions": 0}
        # tcp6 is missing without IPv6; whatever was read still counts
        return {"service": service, "ok": result.ok, "sessions": count_ssh(result.out or "")}
