"""Datasets on this node: the helper does the work as root; loads and unloads run one at a time in the background."""

import collections
import json
import logging
import re
import subprocess
import threading
import time

from .errors import (
    AgentError,
    BadRequest,
    Conflict,
    HelperError,
    InvalidDataset,
    NotFound,
)

LOGGER = logging.getLogger(__name__)
NAME = re.compile(r"^[a-z0-9][a-z0-9-]{1,62}$")
ERRORS = {"not_found": NotFound, "conflict": Conflict, "invalid_dataset": InvalidDataset, "bad_request": BadRequest}


def require_name(name):
    if not NAME.match(name or ""):
        raise BadRequest("A dataset name is 2-63 lowercase letters, digits and dashes, starting with a letter or digit")
    return name


class Helper:
    # On a timeout the helper gets SIGTERM (sudo passes it on; SIGKILL it cannot) and this long to stop
    GRACE = 30

    def __init__(self, config):
        self.config = config

    def __call__(self, *args, stdin=None, timeout=None):
        try:
            proc = subprocess.Popen([*self.config.helper, *args], stdin=stdin, stdout=subprocess.PIPE,
                                    stderr=subprocess.PIPE, universal_newlines=True)
        except OSError as e:
            raise HelperError(f"Could not run the helper: {e}")
        try:
            stdout, stderr = proc.communicate(timeout=timeout or self.config.cmd_timeout)
        except subprocess.TimeoutExpired:
            proc.terminate()
            try:
                proc.communicate(timeout=self.GRACE)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.communicate()
            raise AgentError(f"The helper ran past its timeout on {args[0]}", status=504, code="timeout")
        result = subprocess.CompletedProcess(proc.args, proc.returncode, stdout, stderr)
        try:
            out = json.loads(result.stdout.strip().splitlines()[-1]) if result.stdout.strip() else {}
        except ValueError:
            out = {}
        if result.returncode != 0:
            if out.get("error"):
                raise ERRORS.get(out.get("code"), HelperError)(out["error"])
            raise HelperError(f"The helper failed on {args[0]}", (result.stderr or result.stdout).strip().splitlines()[-5:])
        return out


class Job:
    def __init__(self, action):
        self.action = action
        self.state = "queued"
        self.message = None
        self.requested_at = time.time()
        self.started_at = None
        self.finished_at = None

    def view(self):
        return {"action": self.action, "state": self.state, "message": self.message, "requestedAt": self.requested_at,
                "startedAt": self.started_at, "finishedAt": self.finished_at}


class Datasets:
    def __init__(self, config, helper=None):
        self.config = config
        self.helper = helper or Helper(config)
        self._cv = threading.Condition()
        self._queue = collections.deque()
        self._pending, self._running, self._last = {}, {}, {}
        self._worker = None

    def start(self):
        self._worker = threading.Thread(target=self._work, name="datasets", daemon=True)
        self._worker.start()

    # --- reads ---------------------------------------------------------------------------------------------------

    def _job(self, name):
        with self._cv:
            return self._pending.get(name) or self._running.get(name) or self._last.get(name)

    @staticmethod
    def state(entry, job):
        if job and job.state in ("queued", "running"):
            return "loading" if job.action == "load" else "unloading"
        if job and job.state == "failed":
            return "failed"
        if entry and entry.get("partial"):
            return "partial"
        if entry and entry.get("loaded"):
            return "loaded"
        return "not_loaded" if entry and entry.get("staged") else "missing"

    def _view(self, entry, name):
        job = self._job(name)
        entry = entry or {}
        return {"name": name, "state": self.state(entry, job), "staged": entry.get("staged"),
                "loaded": bool(entry.get("loaded")), "loadedAt": entry.get("loadedAt"),
                "expectedRecords": entry.get("records"), "shortOf": entry.get("shortOf"), "kibana": entry.get("kibana"),
                "job": job.view() if job else None}

    def list(self):
        entries = {e["name"]: e for e in self.helper("status").get("datasets", [])}
        with self._cv:
            names = set(entries) | set(self._pending) | set(self._running) | set(self._last)
        return [self._view(entries.get(n), n) for n in sorted(names)]

    def get(self, name):
        require_name(name)
        entry = next((e for e in self.helper("status").get("datasets", []) if e["name"] == name), None)
        if entry is None and self._job(name) is None:
            raise NotFound(f"No dataset {name} on this node")
        view = self._view(entry, name)
        view["records"] = self.helper("count", name).get("records", 0) if view["loaded"] else 0
        return view

    # --- changes -------------------------------------------------------------------------------------------------

    def _busy(self, name):
        with self._cv:
            return name in self._pending or name in self._running

    def stage(self, name, stream):
        require_name(name)
        if self._busy(name):
            raise Conflict(f"{name} is being loaded or unloaded; try again when that finishes")
        meta = self.helper("stage", name, stdin=stream, timeout=self.config.job_timeout)
        with self._cv:
            self._last.pop(name, None)
        LOGGER.info("Staged %s: %s bytes, %s", name, meta.get("size"), meta.get("files"))
        return self.get(name)

    def remove(self, name):
        require_name(name)
        if self._busy(name):
            raise Conflict(f"{name} is being loaded or unloaded; try again when that finishes")
        result = self.helper("remove", name)
        with self._cv:
            self._last.pop(name, None)
        return {"name": name, "removed": bool(result.get("removed"))}

    def request(self, name, action):
        """Queues a load or unload. Asking again while one waits changes what it will do; the same as the running one
        is that job."""
        require_name(name)
        if action == "load" and not any(e["name"] == name and e.get("staged")
                                        for e in self.helper("status").get("datasets", [])):
            raise NotFound(f"No dataset {name} is staged on this node; upload it first")
        with self._cv:
            pending, running = self._pending.get(name), self._running.get(name)
            if pending:
                pending.action = action
                return pending
            if running and running.action == action:
                return running
            job = self._pending[name] = Job(action)
            self._queue.append(name)
            self._cv.notify()
            return job

    def _work(self):
        while True:
            with self._cv:
                while not self._queue:
                    self._cv.wait()
                name = self._queue.popleft()
                job = self._pending.pop(name, None)
                if job is None:
                    continue
                job.state, job.started_at = "running", time.time()
                self._running[name] = job
            self._run(name, job)
            with self._cv:
                self._running.pop(name, None)
                self._last[name] = job

    def _run(self, name, job):
        LOGGER.info("%s %s", "Loading" if job.action == "load" else "Unloading", name)
        try:
            result = self.helper(job.action, name, timeout=self.config.job_timeout)
            job.state = "succeeded"
            if job.action == "load" and result.get("shortOf"):
                job.message = f"only {result.get('records', 0)} of the {result['shortOf']} records the last full load " \
                              f"had, after {result.get('seconds', 0)}s"
            elif job.action == "load":
                job.message = "already loaded" if result.get("already") else \
                    f"{result.get('records', 0)} records in {result.get('seconds', 0)}s"
            else:
                job.message = f"{result.get('deleted', 0)} records deleted" if result.get("unloaded") else "nothing loaded"
            space = result.get("kibana")
            if space and space.get("error"):
                job.message += f"; Kibana space {space['space']}: {space['error']}"
            elif space and job.action == "load":
                job.message += f"; {space.get('objects', 0)} Kibana objects in space {space['space']}"
            elif space and space.get("deleted"):
                job.message += f"; Kibana space {space['space']} deleted"
            LOGGER.info("%s: %s", name, job.message)
        except AgentError as e:
            job.state = "failed"
            job.message = e.message + (": " + "; ".join(e.details) if e.details else "")
            LOGGER.warning("%s %s failed: %s", job.action, name, job.message)
        except Exception as e:  # noqa: BLE001 - the worker must survive anything
            job.state = "failed"
            job.message = f"{type(e).__name__}: {e}"
            LOGGER.exception("%s %s failed", job.action, name)
        finally:
            job.finished_at = time.time()
