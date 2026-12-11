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
# Input the terminal has not taken yet: past HIGH the socket is not read until it drains below; a terminal that
# takes nothing for STALL seconds, or input past MAX_PENDING, closes the session
HIGH = 64 * 1024
MAX_PENDING = 1024 * 1024
STALL = 30
# Output chunks (up to 64 KB each) queued for a slow client before the pty is no longer read
MAX_OUTPUT_CHUNKS = 16
CLOSE_STALLED = 4408
STALLED = b"The terminal stopped taking input, so the session was closed"


def set_size(fd, cols, rows):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


class PtyInput:
    """Non-blocking writes to the pty master; what it cannot take now waits in a buffer flushed by the loop."""

    def __init__(self, loop, fd):
        self.loop, self.fd = loop, fd
        self.pending = bytearray()
        self.below_high = asyncio.Event()
        self.below_high.set()
        self.gone = False

    def write(self, data):
        if self.gone or not data:
            return
        if not self.pending:
            try:
                written = os.write(self.fd, data)
            except BlockingIOError:
                written = 0
            except OSError:
                self.gone = True
                return
            data = data[written:]
            if not data:
                return
            self.loop.add_writer(self.fd, self._flush)
        self.pending += data
        if len(self.pending) > HIGH:
            self.below_high.clear()

    def _flush(self):
        try:
            written = os.write(self.fd, self.pending)
        except BlockingIOError:
            return
        except OSError:
            self.gone = True
            written = len(self.pending)
        del self.pending[:written]
        if len(self.pending) <= HIGH:
            self.below_high.set()
        if not self.pending:
            self.loop.remove_writer(self.fd)

    def close(self):
        self.loop.remove_writer(self.fd)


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
    ws = web.WebSocketResponse(protocols=protocols, heartbeat=30, max_msg_size=MAX_PENDING)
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
    # Nothing on the loop may block: a process that stops reading its input would stall every other request
    os.set_blocking(master, False)
    loop = asyncio.get_running_loop()
    output = asyncio.Queue()
    pty_input = PtyInput(loop, master)
    reading = True

    def readable():
        nonlocal reading
        try:
            data = os.read(master, 65536)
        except BlockingIOError:
            return
        except OSError:
            data = b""
        output.put_nowait(data)
        if not data or output.qsize() >= MAX_OUTPUT_CHUNKS:
            loop.remove_reader(master)
            reading = False

    loop.add_reader(master, readable)

    async def pump_out():
        nonlocal reading
        while True:
            data = await output.get()
            if not data:
                return
            await ws.send_bytes(data)
            if not reading and output.qsize() < MAX_OUTPUT_CHUNKS // 2:
                reading = True
                loop.add_reader(master, readable)

    def winch():
        try:
            os.kill(process.pid, signal.SIGWINCH)
        except ProcessLookupError:
            pass

    async def stalled():
        LOGGER.info("Closing a terminal into %s of %s: it took no input for %d s", service, project, STALL)
        await ws.close(code=CLOSE_STALLED, message=STALLED)

    async def feed(data):
        """False once the session was closed for not taking input."""
        if len(pty_input.pending) + len(data) > MAX_PENDING:
            await stalled()
            return False
        pty_input.write(data)
        if not pty_input.below_high.is_set():
            try:
                await asyncio.wait_for(pty_input.below_high.wait(), STALL)
            except asyncio.TimeoutError:
                await stalled()
                return False
        return True

    async def pump_in():
        async for message in ws:
            if message.type == WSMsgType.BINARY:
                if not await feed(message.data):
                    return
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
                elif not await feed(message.data.encode()):
                    return
            elif message.type == WSMsgType.ERROR:
                return

    reader = asyncio.create_task(pump_out())
    writer = asyncio.create_task(pump_in())
    waiter = asyncio.create_task(process.wait())
    try:
        await asyncio.wait({reader, writer, waiter}, return_when=asyncio.FIRST_COMPLETED)
        if (waiter.done() or reader.done()) and not ws.closed:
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
        pty_input.close()
        os.close(master)
        if process.returncode is None:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            await process.wait()
    return ws
