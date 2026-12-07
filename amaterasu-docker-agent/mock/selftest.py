"""End-to-end check of the Docker mock: starts a throwaway mock container (Docker-in-Docker with the agent),
then drives the agent's API through one demo lab (Pivot): validate, create, up, status, exec, stop, start
and down, and checks the bastion's SSH port as players would reach it.

    amaterasu-docker-agent/mock/prepare.sh                     # once: agent and lab image archives
    python amaterasu-docker-agent/mock/selftest.py

Needs Docker (the mock runs privileged) and aiohttp (amaterasu-docker-agent/requirements.txt).
MOCK_DOCKER_URL and MOCK_DOCKER_TOKEN point it at a mock that is already running instead."""

import asyncio
import json
import os
import secrets
import ssl
import subprocess
import sys
from pathlib import Path

import aiohttp

HERE = Path(__file__).resolve().parent
LAB = HERE.parent.parent / "amaterasu-labs" / "docker" / "pivot" / "compose.yml"
IMAGE = "amaterasu-docker-mock:selftest"
API_PORT = int(os.getenv("MOCK_SELFTEST_API_PORT", "18443"))
BASTION_PORTS = os.getenv("MOCK_SELFTEST_BASTION_PORTS", "22050-22059")
# Reported, not bound: the published ports reach the bastions without it (a documentation address)
ADVERTISED = "192.0.2.10"
checks = 0


def check(condition: bool, what: str) -> None:
    global checks
    if not condition:
        raise SystemExit(f"FAIL: {what}")
    checks += 1
    print(f"ok  {what}")


def start_mock(token: str) -> str:
    images = HERE / "images"
    if not list(images.glob("*.tar")):
        raise SystemExit("No image archives in mock/images; run amaterasu-docker-agent/mock/prepare.sh first")
    subprocess.run(["docker", "build", "-q", "-t", IMAGE, str(HERE)], check=True, stdout=subprocess.DEVNULL)
    name = f"amaterasu-docker-mock-selftest-{secrets.token_hex(3)}"
    subprocess.run(["docker", "run", "-d", "--privileged", "--name", name,
                    "-p", f"127.0.0.1:{API_PORT}:8443", "-p", f"127.0.0.1:{BASTION_PORTS}:{BASTION_PORTS}",
                    "-e", f"AGENT_BASTION_PORTS={BASTION_PORTS}", "-e", f"MOCK_DOCKER_TOKEN={token}",
                    "-e", f"MOCK_DOCKER_ADDRESS={ADVERTISED}",
                    "-v", f"{images}:/images:ro", IMAGE], check=True, stdout=subprocess.DEVNULL)
    return name


async def ssh_banner(port: int) -> str:
    try:
        reader, writer = await asyncio.wait_for(asyncio.open_connection("127.0.0.1", port), 3)
        banner = await asyncio.wait_for(reader.readline(), 3)
        writer.close()
        return banner.decode(errors="replace").strip()
    except (OSError, asyncio.TimeoutError):
        return ""


async def run(url: str, token: str) -> None:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    auth = {"Authorization": f"Bearer {token}"}
    timeout = aiohttp.ClientTimeout(total=400)
    async with aiohttp.ClientSession(connector=aiohttp.TCPConnector(ssl=ctx), timeout=timeout) as s:
        async def call(method: str, path: str, body: dict | None = None, status: int = 200) -> dict:
            async with s.request(method, url + path, json=body, headers=auth) as r:
                data = await r.json()
                assert r.status == status, (method, path, r.status, data)
                return data

        for _ in range(120):
            try:
                async with s.get(url + "/healthz") as r:
                    if r.status == 200:
                        break
            except aiohttp.ClientError:
                pass
            await asyncio.sleep(1)
        async with s.get(url + "/v1/health") as r:
            check(r.status == 401, "the API wants the token")
        health = await call("GET", "/v1/health")
        check(health["status"] == "ok" and health["bastion"] is not None,
              f"the agent runs on the mock's own daemon (Docker {health['docker']['version']})")
        if not os.getenv("MOCK_DOCKER_URL"):
            check(health["isolation"]["enforced"], "the agent's host isolation rules are in place")

        compose = LAB.read_text()
        images = sorted({line.split("image:")[1].strip() for line in compose.splitlines() if "image:" in line})
        present = await call("POST", "/v1/images/check", {"images": images})
        check(not present["missing"], f"the lab images were preloaded: {', '.join(images)}")
        valid = await call("POST", "/v1/compose/validate", {"compose": compose})
        check(valid["valid"] and not valid["missingImages"], "the Pivot compose file passes the policy")

        project = f"selftest-{secrets.token_hex(3)}"
        password = secrets.token_urlsafe(12)
        created = await call("PUT", f"/v1/labs/{project}", {"compose": compose,
                                                             "bastion": {"user": "player", "password": password}})
        check(created["state"] == "created" and created["bastion"]["service"] == "bastion", "create: files only")
        port = created["bastion"]["port"]
        up = await call("POST", f"/v1/labs/{project}/up")
        check(up["state"] == "running" and up["bastion"]["port"] == port, f"up: running, bastion on port {port}")
        if not os.getenv("MOCK_DOCKER_URL"):
            check(up["bastion"]["address"] == ADVERTISED, f"the bastion is reported at {ADVERTISED}")
        status = await call("GET", f"/v1/labs/{project}")
        check(sorted(x["service"] for x in status["services"] if x["state"] == "running") == ["bastion", "jump", "vault"],
              "status: bastion, jump and vault running")
        for _ in range(20):
            banner = await ssh_banner(port)
            if banner:
                break
            await asyncio.sleep(0.5)
        check(banner.startswith("SSH-2.0-OpenSSH"), f"the bastion answers on 127.0.0.1:{port} ({banner})")

        ws_auth = {"Authorization": f"Bearer {token}"}
        params = {"service": "jump", "cmd": "cat /home/ops/flag.txt"}
        output = b""
        async with s.ws_connect(url.replace("https", "wss") + f"/v1/labs/{project}/exec", params=params,
                                headers=ws_auth) as ws:
            async for msg in ws:
                if msg.type == aiohttp.WSMsgType.BINARY:
                    output += msg.data
                elif msg.type == aiohttp.WSMsgType.TEXT and json.loads(msg.data).get("type") == "exit":
                    break
        check(b"AMATERASU{mock_l00ted_ssh_k3y}" in output, "exec: a command in the jump host")
        async with s.ws_connect(url.replace("https", "wss") + f"/v1/labs/{project}/exec",
                                params={"service": "bastion", "cmd": "id player"}, headers=ws_auth) as ws:
            output = b"".join([m.data async for m in ws if m.type == aiohttp.WSMsgType.BINARY])
        check(b"uid=1000(player)" in output, "exec: the bastion created the copy's user")

        stopped = await call("POST", f"/v1/labs/{project}/stop")
        check(stopped["state"] == "stopped" and not await ssh_banner(port), "stop: paused, the port is closed")
        started = await call("POST", f"/v1/labs/{project}/start")
        check(started["state"] == "running" and started["bastion"]["port"] == port, "start: running on the same port")
        for _ in range(20):
            banner = await ssh_banner(port)
            if banner:
                break
            await asyncio.sleep(0.5)
        check(banner.startswith("SSH-2.0-"), "the bastion answers again")
        removed = await call("DELETE", f"/v1/labs/{project}")
        check(removed["removed"] is True, "down: the copy is removed")
        await call("GET", f"/v1/labs/{project}", status=404)
        check(True, "status: the copy is gone")


def main() -> None:
    url, token = os.getenv("MOCK_DOCKER_URL"), os.getenv("MOCK_DOCKER_TOKEN")
    name = None
    if not url:
        token = secrets.token_urlsafe(24)
        name = start_mock(token)
        url = f"https://127.0.0.1:{API_PORT}"
    elif not token:
        raise SystemExit("Set MOCK_DOCKER_TOKEN to the running mock's token")
    try:
        asyncio.run(run(url, token))
    finally:
        if name:
            subprocess.run(["docker", "rm", "-f", "-v", name], stdout=subprocess.DEVNULL)
    print(f"{checks} checks passed")


if __name__ == "__main__":
    sys.exit(main())
