import asyncio
import json
import os
import stat
import tempfile
import textwrap
import time
import unittest
from unittest import mock

from aiohttp import WSMsgType
from aiohttp.test_utils import TestClient, TestServer

from agent import exec as terminal
from agent.config import Config
from agent.server import create_app

TOKEN = "exec-token"
AUTH = {"Authorization": f"Bearer {TOKEN}"}

# exec puts its terminal in raw mode, as the docker CLI does, says so, and never reads it: a process stuck behind a
# full pipe. Until raw mode the line discipline is canonical and discards what overflows instead of blocking
FAKE_DOCKER = textwrap.dedent("""\
    #!/usr/bin/env python3
    import sys, time, tty
    args = sys.argv[1:]
    if args[0] == "ps":
        print("c1")
    elif args[0] == "info":
        print('{"Name": "lab-1", "ServerVersion": "29.0.0"}')
    elif args[0] == "version":
        print('{"Version": "29.0.0", "ApiVersion": "1.52"}')
    elif args[:2] == ["compose", "version"]:
        print("2.40.0")
    elif args[0] == "exec":
        if "echo" in args:
            sys.stdout.write("hello\\n")
            sys.stdout.flush()
            sys.exit(3)
        tty.setraw(0)
        sys.stdout.write("ready\\n")
        sys.stdout.flush()
        time.sleep(60)
""")


class StalledTerminalTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = self.directory.name
        bin_dir = os.path.join(root, "bin")
        os.makedirs(bin_dir)
        fake = os.path.join(bin_dir, "docker")
        with open(fake, "w") as file:
            file.write(FAKE_DOCKER)
        os.chmod(fake, os.stat(fake).st_mode | stat.S_IXUSR)
        env = mock.patch.dict(os.environ, {"PATH": bin_dir + os.pathsep + os.environ["PATH"]})
        env.start()
        self.addCleanup(env.stop)
        # Small limits, so the test does not depend on how much the kernel buffers
        for name, value in (("HIGH", 1024), ("MAX_PENDING", 64 * 1024), ("STALL", 1)):
            patcher = mock.patch.object(terminal, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        config = Config(data_dir=root, config_dir=root)
        app = create_app(config, TOKEN)
        os.makedirs(os.path.join(config.labs_dir, "p1"))
        with open(os.path.join(config.labs_dir, "p1", "meta.json"), "w") as file:
            json.dump({"project": "p1"}, file)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.directory.cleanup()

    async def test_a_terminal_that_takes_no_input_cannot_stall_health_and_is_closed(self):
        ws = await self.client.ws_connect("/v1/labs/p1/exec?service=web", headers=AUTH)
        output = b""
        while b"ready" not in output:
            message = await asyncio.wait_for(ws.receive(), 10)
            self.assertEqual(WSMsgType.BINARY, message.type, message)
            output += message.data

        async def type_forever():
            # Until the agent closes: however much the kernel takes, the rest must stall
            chunk = b"x" * 4096
            for _ in range(16384):
                if ws.closed:
                    return
                await ws.send_bytes(chunk)

        typing = asyncio.create_task(type_forever())
        closing = asyncio.create_task(ws.receive())
        try:
            deadline = time.monotonic() + 30
            while not closing.done():
                self.assertLess(time.monotonic(), deadline, "the stalled terminal was never closed")
                started = time.monotonic()
                response = await asyncio.wait_for(self.client.get("/v1/health", headers=AUTH), 2)
                self.assertEqual(200, response.status)
                self.assertEqual("ok", (await response.json())["status"])
                self.assertLess(time.monotonic() - started, 2)
                await asyncio.wait({closing}, timeout=0.2)
            message = closing.result()
            while message.type == WSMsgType.BINARY:
                message = await asyncio.wait_for(ws.receive(), 10)
            self.assertEqual(WSMsgType.CLOSE, message.type)
            self.assertEqual(terminal.CLOSE_STALLED, message.data)
            self.assertIn("stopped taking input", message.extra)
        finally:
            typing.cancel()
            closing.cancel()
            await ws.close()

    async def test_a_process_that_exits_reports_its_code(self):
        ws = await self.client.ws_connect("/v1/labs/p1/exec?service=web&cmd=echo", headers=AUTH)
        output, exit_code = b"", None
        while True:
            message = await asyncio.wait_for(ws.receive(), 10)
            if message.type == WSMsgType.BINARY:
                output += message.data
            elif message.type == WSMsgType.TEXT:
                exit_code = json.loads(message.data)["code"]
            else:
                break
        self.assertIn(b"hello", output)
        self.assertEqual(3, exit_code)


class PtyInputTest(unittest.IsolatedAsyncioTestCase):
    async def test_what_the_pty_cannot_take_waits_and_is_flushed_in_order(self):
        read_fd, write_fd = os.pipe()
        os.set_blocking(write_fd, False)
        os.set_blocking(read_fd, False)
        try:
            writer = terminal.PtyInput(asyncio.get_running_loop(), write_fd)
            data = bytes(range(256)) * 1024
            writer.write(data)
            self.assertTrue(writer.pending)
            self.assertFalse(writer.below_high.is_set())
            received = bytearray()
            while len(received) < len(data):
                try:
                    received += os.read(read_fd, 65536)
                except BlockingIOError:
                    pass
                await asyncio.sleep(0)
            self.assertEqual(data, bytes(received))
            self.assertFalse(writer.pending)
            self.assertTrue(writer.below_high.is_set())
            writer.close()
        finally:
            os.close(read_fd)
            os.close(write_fd)
