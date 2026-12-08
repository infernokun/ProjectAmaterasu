"""Runs the docker CLI. Children get a scrubbed environment, so compose interpolation never sees the token."""

import asyncio
import json
import logging
import os
import signal

from .errors import DockerError, DockerUnavailable, Timeout

LOGGER = logging.getLogger(__name__)
PASS_ENV = ("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONFIG", "DOCKER_CERT_PATH", "DOCKER_TLS_VERIFY", "TZ")


def child_env():
    env = {key: os.environ[key] for key in PASS_ENV if key in os.environ}
    env.setdefault("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
    # No compose .env lookups or interpolation from the agent's own variables
    env["COMPOSE_DISABLE_ENV_FILE"] = "1"
    return env


class Result:
    def __init__(self, code, out, err):
        self.code, self.out, self.err = code, out, err

    @property
    def ok(self):
        return self.code == 0

    def tail(self, lines=40):
        text = (self.err or "") + ("\n" if self.err and self.out else "") + (self.out or "")
        return [line for line in text.strip().splitlines()[-lines:] if line.strip()]


async def _spawn(args, **kwargs):
    """Starts docker; a missing CLI or any failure to start it is a structured 503, not a crash."""
    try:
        return await asyncio.create_subprocess_exec(
            "docker", *args, env=child_env(), start_new_session=True, **kwargs)
    except OSError as e:
        raise DockerUnavailable("The docker CLI could not be started", [f"{type(e).__name__}: {e.strerror or e}"])


async def _kill(process):
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    try:
        await asyncio.wait_for(process.wait(), 10)
    except asyncio.TimeoutError:
        pass


async def run(args, timeout, stdin_data=None, cwd=None):
    """docker <args>; raises Timeout after killing the process group."""
    process = await _spawn(
        args, stdin=asyncio.subprocess.PIPE if stdin_data is not None else asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, cwd=cwd)
    try:
        out, err = await asyncio.wait_for(process.communicate(stdin_data), timeout)
    except asyncio.TimeoutError:
        await _kill(process)
        raise Timeout(f"docker {args[0]} {args[1] if len(args) > 1 else ''} took more than {int(timeout)} s".strip())
    except asyncio.CancelledError:
        await _kill(process)
        raise
    return Result(process.returncode, out.decode(errors="replace"), err.decode(errors="replace"))


async def check(args, timeout, message, **kwargs):
    result = await run(args, timeout, **kwargs)
    if not result.ok:
        raise DockerError(message, result.tail())
    return result


class Capped(Result):
    """A Result whose stdout went over its cap; the process was killed."""

    def __init__(self, code, out, err, overflow):
        super().__init__(code, out, err)
        self.overflow = overflow


async def run_capped(args, timeout, stdin_data, max_out, max_err):
    """docker <args> keeping at most max_out bytes of stdout (killed beyond) and the first max_err of stderr."""
    process = await _spawn(args, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
                           stderr=asyncio.subprocess.PIPE)
    out, err = bytearray(), bytearray()
    overflow = False

    async def feed():
        try:
            if stdin_data:
                process.stdin.write(stdin_data)
                await process.stdin.drain()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            process.stdin.close()

    async def read_out():
        nonlocal overflow
        while chunk := await process.stdout.read(65536):
            out.extend(chunk)
            if len(out) > max_out:
                overflow = True
                await _kill(process)
                return

    async def read_err():
        while chunk := await process.stderr.read(65536):
            if len(err) < max_err:
                err.extend(chunk[:max_err - len(err)])

    try:
        await asyncio.wait_for(asyncio.gather(feed(), read_out(), read_err()), timeout)
        await asyncio.wait_for(process.wait(), 10)
    except asyncio.TimeoutError:
        await _kill(process)
        raise Timeout(f"docker {args[0]} took more than {int(timeout)} s")
    except asyncio.CancelledError:
        await _kill(process)
        raise
    return Capped(process.returncode, out[:max_out].decode(errors="replace"), err.decode(errors="replace"), overflow)


async def stream_into(args, chunks, timeout):
    """docker <args> with stdin fed from an async iterator of bytes (image load)."""
    process = await _spawn(args, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
                           stderr=asyncio.subprocess.PIPE)

    async def feed():
        try:
            async for chunk in chunks:
                process.stdin.write(chunk)
                await process.stdin.drain()
        finally:
            process.stdin.close()

    async def drain(stream):
        return await stream.read()

    try:
        _, out, err = await asyncio.wait_for(
            asyncio.gather(feed(), drain(process.stdout), drain(process.stderr)), timeout)
        await asyncio.wait_for(process.wait(), 30)
    except asyncio.TimeoutError:
        await _kill(process)
        raise Timeout(f"docker {args[0]} took more than {int(timeout)} s")
    except (asyncio.CancelledError, ConnectionResetError, BrokenPipeError):
        await _kill(process)
        raise
    return Result(process.returncode, out.decode(errors="replace"), err.decode(errors="replace"))


def json_lines(text):
    """docker --format '{{json .}}' output, one object per line."""
    return [json.loads(line) for line in text.splitlines() if line.strip()]
