"""Terminal into a lab container over a websocket: docker exec -it on a pseudo-terminal."""

import asyncio
import fcntl
import json
import logging
import os
import pty
import re
import signal
import struct
import termios

from aiohttp import WSMsgType, web

from . import docker
from .auth import SUBPROTOCOL_PREFIX, presented_token

LOGGER = logging.getLogger(__name__)
USER = re.compile(r"^[A-Za-z0-9_.-]{0,64}(:[A-Za-z0-9_.-]{1,64})?$")


def set_size(fd, cols, rows):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


async def handle(request, labs):
    project = request.match_info["project"]
    service = request.query.get("service", "")
    command = (request.query.get("cmd") or "/bin/sh").split()
    user = request.query.get("user", "")
    if not USER.match(user):
        user = None
    # Echo the bearer subprotocol back, or browsers drop the connection
    offered = [p.strip() for p in request.headers.get("Sec-WebSocket-Protocol", "").split(",") if p.strip()]
    token = presented_token(request)
    protocols = [p for p in offered if p == SUBPROTOCOL_PREFIX + (token or "")]
    ws = web.WebSocketResponse(protocols=protocols, heartbeat=30)
    await ws.prepare(request)

    container = await labs.find_container(project, service) if service else None
    if not container:
        await ws.close(code=4404, message=b"No running container for that service")
        return ws

    master, slave = pty.openpty()
    set_size(master, 80, 24)
    args = ["exec", "-it", *(["-u", user] if user else []), container, *command]
    try:
        process = await asyncio.create_subprocess_exec(
            "docker", *args, stdin=slave, stdout=slave, stderr=slave, env={**docker.child_env(), "TERM": "xterm-256color"},
            start_new_session=True)
    except OSError as e:
        os.close(master)
        os.close(slave)
        await ws.close(code=4500, message=str(e).encode()[:120])
        return ws
    os.close(slave)
    loop = asyncio.get_running_loop()
    output = asyncio.Queue()

    def readable():
        try:
            data = os.read(master, 65536)
        except OSError:
            data = b""
        output.put_nowait(data)
        if not data:
            loop.remove_reader(master)

    loop.add_reader(master, readable)

    async def pump_out():
        while True:
            data = await output.get()
            if not data:
                return
            await ws.send_bytes(data)

    def winch():
        try:
            os.kill(process.pid, signal.SIGWINCH)
        except ProcessLookupError:
            pass

    async def pump_in():
        async for message in ws:
            if message.type == WSMsgType.BINARY:
                os.write(master, message.data)
            elif message.type == WSMsgType.TEXT:
                control = None
                if message.data.startswith("{"):
                    try:
                        control = json.loads(message.data)
                    except ValueError:
                        control = None
                if isinstance(control, dict) and "type" in control:
                    if control["type"] == "resize":
                        try:
                            set_size(master, int(control["cols"]), int(control["rows"]))
                            # The CLI re-reads the size on SIGWINCH and resizes the exec; again a moment later,
                            # since a resize right after connecting can land before the CLI listens for it
                            winch()
                            loop.call_later(1, winch)
                        except (KeyError, ValueError, TypeError, OverflowError, struct.error):
                            pass
                else:
                    os.write(master, message.data.encode())
            elif message.type == WSMsgType.ERROR:
                return

    reader = asyncio.create_task(pump_out())
    writer = asyncio.create_task(pump_in())
    waiter = asyncio.create_task(process.wait())
    try:
        await asyncio.wait({reader, writer, waiter}, return_when=asyncio.FIRST_COMPLETED)
        if waiter.done() or reader.done():
            code = await asyncio.wait_for(process.wait(), 5)
            try:
                await asyncio.wait_for(reader, 2)
            except asyncio.TimeoutError:
                pass
            if not ws.closed:
                await ws.send_str(json.dumps({"type": "exit", "code": code}))
                await ws.close(code=1000)
    finally:
        for task in (reader, writer, waiter):
            task.cancel()
        loop.remove_reader(master)
        os.close(master)
        if process.returncode is None:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            await process.wait()
    return ws
