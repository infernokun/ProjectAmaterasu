"""End-to-end check of the mock: deploys a bastion lab through the API the way the REST service does, then logs in
over SSH (a command on the bastion, a hop to the target, a forward to its web server) and on the VNC console. A
second copy, Linux Box Hunt's bastion and archive server, is solved over SSH with the room's own commands.

    python mock/selftest.py

Starts its own mock on MOCK_PORT (default 18006) with SSH on 127.0.0.1:MOCK_SSH_PORT (default 12022)."""

import asyncio
import os
import ssl
import struct
import subprocess
import sys
from pathlib import Path

import aiohttp
import asyncssh
import hunt

HERE = Path(__file__).parent
PORT = int(os.getenv("MOCK_PORT", "18006"))
SSH_PORT = int(os.getenv("MOCK_SSH_PORT", "12022"))
API = f"https://127.0.0.1:{PORT}/api2/json"
NODE = f"{API}/nodes/inferno"
TOKEN = {"Authorization": "PVEAPIToken=root@pam!selftest=secret"}
PASSWORD = "selftest-pass-1234"
HUNT_PASSWORD = "selftest-hunt-5678"
checks = 0


def check(condition: bool, what: str) -> None:
    global checks
    if not condition:
        raise SystemExit(f"FAIL: {what}")
    checks += 1
    print(f"ok  {what}")


async def deploy(s: aiohttp.ClientSession) -> None:
    async def call(method: str, path: str, body: dict | None = None):
        async with s.request(method, NODE + path, json=body) as r:
            data = await r.json()
            assert r.status == 200, (method, path, r.status, data)
            return data["data"]

    async def wait(upid: str):
        for _ in range(100):
            task = await call("GET", f"/tasks/{upid}/status")
            if task["status"] == "stopped":
                assert task["exitstatus"] == "OK", task
                return
            await asyncio.sleep(0.1)
        raise AssertionError(f"task {upid} did not finish")

    templates = {vm["vmid"]: vm["name"] for vm in await call("GET", "/qemu") if vm["template"]}
    check(templates.get(9001) == "tpl-target" and templates.get(9003) == "tpl-bastion"
          and templates.get(9004) == "tpl-linux-hunt", "the templates have proxmox2's ids")
    for bridge in ("abr0", "abr1"):
        await call("POST", "/network", {"iface": bridge, "type": "bridge", "autostart": 1})
    await wait(await call("PUT", "/network", {}))
    # Bastion lab: tpl-bastion and tpl-target
    await wait(await call("POST", "/qemu/9003/clone", {"newid": 200, "name": "Team-Lab-tpl-bastion"}))
    await wait(await call("POST", "/qemu/9001/clone", {"newid": 201, "name": "Team-Lab-target"}))
    await call("PUT", "/qemu/200/config", {"net0": "virtio,bridge=vmbr0", "net1": "virtio,bridge=abr0", "agent": "1"})
    await call("PUT", "/qemu/200/config", {"cipassword": PASSWORD})
    await call("PUT", "/qemu/201/config", {"net0": "virtio,bridge=abr0", "agent": "1"})
    # Linux Box Hunt: tpl-bastion and tpl-linux-hunt, both with the copy's password for player
    await wait(await call("POST", "/qemu/9003/clone", {"newid": 202, "name": "Shared-Linux-Box-Hunt-tpl-bastion"}))
    await wait(await call("POST", "/qemu/9004/clone", {"newid": 203, "name": "Shared-Linux-Box-Hunt-tpl-linux-hunt"}))
    await call("PUT", "/qemu/202/config", {"net0": "virtio,bridge=vmbr0", "net1": "virtio,bridge=abr1"})
    await call("PUT", "/qemu/203/config", {"net0": "virtio,bridge=abr1"})
    for vmid in (202, 203):
        await call("PUT", f"/qemu/{vmid}/config", {"cipassword": HUNT_PASSWORD})
    for vmid in (200, 201, 202, 203):
        await wait(await call("POST", f"/qemu/{vmid}/status/start", {}))
    config = await call("GET", "/qemu/9003/config")
    check(f"ssh-port-{SSH_PORT}" in config["tags"], "the bastion template carries its SSH port as a tag")
    await asyncio.sleep(0.5)  # MOCK_AGENT_MS
    agent = await call("GET", "/qemu/200/agent/network-get-interfaces")
    addresses = [a["ip-address"] for i in agent["result"] for a in i["ip-addresses"] if a["ip-address-type"] == "ipv4"]
    check("127.0.0.1" in addresses and "172.16.0.1" in addresses, "the bastion's guest agent reports its uplink and lab addresses")


async def over_ssh() -> None:
    options = {"port": SSH_PORT, "known_hosts": None}
    try:
        await asyncssh.connect("127.0.0.1", username="player", password="wrong", **options)
        check(False, "a wrong password is refused")
    except asyncssh.PermissionDenied:
        check(True, "a wrong password is refused")

    async with asyncssh.connect("127.0.0.1", username="player", password=PASSWORD, **options) as bastion:
        result = await bastion.run("hostname; whoami; sysctl net.ipv4.ip_forward; nmap -sn 172.16.0.0/24")
        check("Team-Lab-tpl-bastion\nplayer\n" in result.stdout, "a command runs on the bastion as its cloud-init user")
        check("net.ipv4.ip_forward = 0" in result.stdout, "the bastion does not forward")
        check("172.16.0.20" in result.stdout, "nmap on the bastion finds the target")

        async with asyncssh.connect("172.16.0.20", username="root", password="alpine", tunnel=bastion,
                                    known_hosts=None) as target:
            result = await target.run("hostname; cat /root/flag.txt")
            check(result.stdout.startswith("Team-Lab-target\nFLAG{"), "ssh -J reaches the target and its root flag")

        reader, writer = await bastion.open_connection("172.16.0.20", 80)
        writer.write(b"GET / HTTP/1.1\r\nHost: target\r\n\r\n")
        page = (await reader.read()).decode()
        check(page.startswith("HTTP/1.1 200 OK") and "Team-Lab-target" in page, "ssh -L reaches the target's web server")

        try:
            await bastion.open_connection("172.16.9.9", 22)
            check(False, "an address outside the lab network is unreachable")
        except asyncssh.ChannelOpenError:
            check(True, "an address outside the lab network is unreachable")

        process = await bastion.create_process(term_type="xterm")
        process.stdin.write("ssh root@172.16.0.20\n")
        await asyncio.sleep(0.3)
        process.stdin.write("alpine\n")
        await asyncio.sleep(0.3)
        process.stdin.write("whoami\nexit\nexit\n")
        output = (await asyncio.wait_for(process.wait(), 10)).stdout
        check("root@172.16.0.20's password:" in output and "\r\nroot\r\n" in output
              and "Connection to 172.16.0.20 closed." in output, "an interactive ssh hop from the bastion's shell")


# The room's solution for each keepsake, as a player types it on the archive server
HUNT = {
    "hidden": "cat ~/.flag_hidden",
    "compass": "cat $(find /opt -name compass.txt)",
    "haystack": 'grep -o "AMATERASU{[^}]*}" /var/log/hunt/server.log',
    "encoded": "base64 -d ~/notes/message.b64",
    "report": "file ~/backups/report.txt; tar -xzOf ~/backups/report.txt site/config/old/flag.txt",
    "environment": "env | grep AMATERASU",
    "ghost": "cat $(find / -user ghost -type f 2>/dev/null)",
    "shards": "cat $(ls -v /srv/shards/piece-*) | tr -d '\\n'",
    "cron": 'crontab -l | grep -o "AMATERASU{[^}]*}"',
    "visitors": "echo AMATERASU{$(awk '{print $1}' /var/log/hunt/access.log | sort | uniq | wc -l)}",
}


async def over_hunt() -> None:
    options = {"port": SSH_PORT, "known_hosts": None}
    async with asyncssh.connect("127.0.0.1", username="player", password=HUNT_PASSWORD, **options) as bastion:
        result = await bastion.run("hostname")
        check(result.stdout == "Shared-Linux-Box-Hunt-tpl-bastion\n", "the copy's password picks the hunt's bastion")
        async with asyncssh.connect("172.16.0.20", username="player", password=HUNT_PASSWORD, tunnel=bastion,
                                    known_hosts=None) as box:
            result = await box.run("hostname; ls /srv/shards | head -3")
            check(result.stdout == "Shared-Linux-Box-Hunt-tpl-linux-hunt\nREADME\npiece-1\npiece-10\n",
                  "ssh -J reaches the archive server as player")
            expected = {**hunt.FLAGS, "visitors": "AMATERASU{157}"}
            for key, command in HUNT.items():
                result = await box.run(command)
                check(expected[key] in result.stdout, f"the {key} keepsake: {command}")
            result = await box.run("cat /var/spool/cron/crontabs/player; ls /root; echo done")
            check("Permission denied" in result.stdout and "AMATERASU" not in result.stdout
                  and result.stdout.endswith("done\n"), "no root: other people's files stay closed")


async def over_vnc(s: aiohttp.ClientSession) -> None:
    async with s.post(f"{NODE}/qemu/201/vncproxy", json={"websocket": 1}) as r:
        ticket = (await r.json())["data"]
    ws = await s.ws_connect(f"{NODE}/qemu/201/vncwebsocket", protocols=("binary",),
                            params={"port": ticket["port"], "vncticket": ticket["ticket"]})
    buffer = bytearray()

    async def read(n: int) -> bytes:
        while len(buffer) < n:
            buffer.extend((await asyncio.wait_for(ws.receive(), 5)).data)
        data = bytes(buffer[:n])
        del buffer[:n]
        return data

    async def frame() -> bytes:
        await ws.send_bytes(b"\x03\x01" + struct.pack(">HHHH", 0, 0, 720, 400))
        header = await read(16)
        width, height = struct.unpack_from(">HH", header, 8)
        return await read(width * height * 4)

    check(await read(12) == b"RFB 003.008\n", "the console speaks RFB 3.8")
    await ws.send_bytes(b"RFB 003.008\n")
    await read(2)
    await ws.send_bytes(b"\x02")
    await read(16)
    await ws.send_bytes(bytes(16))
    check(await read(4) == b"\x00\x00\x00\x00", "the console accepts the ticket")
    await ws.send_bytes(b"\x01")
    init = await read(24)
    await read(struct.unpack_from(">I", init, 20)[0])
    before = await frame()
    for ch in "root\nalpine\n":
        key = 0xFF0D if ch == "\n" else ord(ch)
        await ws.send_bytes(b"\x04\x01\x00\x00" + struct.pack(">I", key))
    after = await frame()
    check(before != after, "typing a login on the console changes the screen")
    await ws.close()


async def faults(s: aiohttp.ClientSession) -> None:
    async def call(method: str, path: str, body: dict | None = None):
        async with s.request(method, NODE + path, json=body) as r:
            data = await r.json()
            assert r.status == 200, (method, path, r.status, data)
            return data["data"]

    async def finished(upid: str) -> dict:
        for _ in range(100):
            task = await call("GET", f"/tasks/{upid}/status")
            if task["status"] == "stopped":
                return task
            await asyncio.sleep(0.1)
        raise AssertionError(f"task {upid} did not finish")

    async def set_faults(**values) -> None:
        async with s.post(f"https://127.0.0.1:{PORT}/mock/faults", json=values) as r:
            assert r.status == 200, await r.text()

    async with s.get(f"{API}/cluster/nextid") as r:
        free = int((await r.json())["data"])
    await set_faults(clone_failures=1)
    task = await finished(await call("POST", "/qemu/9001/clone", {"newid": free, "name": "Doomed-target",
                                                                    "description": "amaterasu-copy: lost"}))
    check(task["exitstatus"].startswith("clone failed"), "a failed clone task reports its error")
    async with s.get(f"{NODE}/qemu/{free}/status/current") as r:
        check(r.status == 500 and "does not exist" in (await r.json())["message"], "a failed clone leaves no VM behind")
    async with s.get(f"{API}/cluster/nextid") as r:
        check(int((await r.json())["data"]) == free, "the failed clone's id is handed out again")
    task = await finished(await call("POST", "/qemu/9001/clone", {"newid": free, "name": "Other-target",
                                                                    "description": "amaterasu-copy: other"}))
    config = await call("GET", f"/qemu/{free}/config")
    check(task["exitstatus"] == "OK" and config["description"] == "amaterasu-copy: other",
          "the reused id now holds another copy's VM")

    await set_faults(start_warnings=1)
    await call("PUT", f"/qemu/{free}/config", {"net0": "virtio,bridge=abr0"})
    task = await finished(await call("POST", f"/qemu/{free}/status/start", {}))
    vm = await call("GET", f"/qemu/{free}/status/current")
    check(task["exitstatus"] == "WARNINGS: 1" and vm["status"] == "running", "a start that logged warnings still runs")
    await set_faults(start_warnings=0)


async def main() -> None:
    env = {k: v for k, v in os.environ.items() if k != "MOCK_HUNT_FLAGS"}
    env = {**env, "MOCK_PORT": str(PORT), "MOCK_TASK_MS": "100", "MOCK_AGENT_MS": "200",
           "MOCK_SSH_ADDRESS": "127.0.0.1", "MOCK_SSH_PORT": str(SSH_PORT)}
    mock = subprocess.Popen([sys.executable, str(HERE / "server.py")], env=env)
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    try:
        async with aiohttp.ClientSession(connector=aiohttp.TCPConnector(ssl=ctx), headers=TOKEN) as s:
            for _ in range(50):
                try:
                    async with s.get(f"{API}/version") as r:
                        if r.status == 200:
                            break
                except aiohttp.ClientError:
                    pass
                await asyncio.sleep(0.2)
            await deploy(s)
            await over_ssh()
            await over_hunt()
            await over_vnc(s)
            await faults(s)
    finally:
        mock.terminate()
        mock.wait()
    print(f"{checks} checks passed")


if __name__ == "__main__":
    asyncio.run(main())
