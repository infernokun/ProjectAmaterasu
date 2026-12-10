"""The agent's HTTP API (see API.md), on the standard library: Security Onion's Python has nothing else."""

import json
import logging
import os
import re
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from . import __version__, auth, host
from .datasets import Datasets
from .errors import AgentError, BadRequest, NotFound, TooLarge, Unauthorized

LOGGER = logging.getLogger(__name__)
DATASET = re.compile(r"^/v1/datasets/([^/]+)(?:/(load|unload))?$")


class Agent:
    """What the handler needs: config, token, TLS fingerprint and the datasets."""

    def __init__(self, config, token, fingerprint="", datasets=None):
        self.config = config
        self.token = token
        self.fingerprint = fingerprint
        self.datasets = datasets or Datasets(config)

    def health(self):
        problems = []
        try:
            node = self.datasets.helper("health")
        except AgentError as e:
            node = {}
            problems.append(e.message)
        elastic = node.get("elasticsearch") or {}
        if node and not elastic.get("ok"):
            problems.append("Elasticsearch is " + (elastic.get("status") or elastic.get("error") or "not answering"))
        return {"status": "ok" if not problems else "degraded",
                "agent": {"version": __version__, "revision": self.config.revision, "features": list(FEATURES)},
                "securityOnion": node.get("securityOnion") or {}, "elasticsearch": elastic,
                "tls": {"fingerprintSha256": self.fingerprint}, "problems": problems}


# What this agent can do beyond loading records, for tools that build datasets for it
FEATURES = ("kibana",)


class Handler(BaseHTTPRequestHandler):
    server_version = "amaterasu-so-agent/" + __version__
    sys_version = ""
    protocol_version = "HTTP/1.1"

    @property
    def agent(self):
        return self.server.agent

    def log_message(self, fmt, *args):
        LOGGER.debug("%s " + fmt, self.address_string(), *args)

    def send_json(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def json_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if not length:
            return {}
        if length > 1 << 20:
            raise TooLarge("Request body too large")
        try:
            data = json.loads(self.rfile.read(length))
        except ValueError:
            raise BadRequest("The body must be JSON")
        if not isinstance(data, dict):
            raise BadRequest("The body must be a JSON object")
        return data

    def handle_one(self, method):
        path = self.path.split("?", 1)[0]
        try:
            if path != "/healthz" and not auth.matches(auth.presented_token(self.headers), self.agent.token):
                raise Unauthorized("A valid bearer token is required")
            status, body = self.route(method, path)
        except AgentError as e:
            if e.status >= 500:
                LOGGER.warning("%s %s: %s %s", method, path, e.message, e.details[-3:])
            # An upload refused before its body was read cannot share the connection
            self.close_connection = self.close_connection or method == "PUT"
            status, body = e.status, e.body()
        except Exception:  # noqa: BLE001 - answer, never drop the connection
            LOGGER.exception("%s %s", method, path)
            status, body = 500, AgentError("Internal error").body()
        self.send_json(status, body)

    def route(self, method, path):
        datasets = self.agent.datasets
        if path == "/healthz" and method == "GET":
            return 200, {"status": "ok"}
        if path == "/v1/health" and method == "GET":
            return 200, self.agent.health()
        if path == "/v1/stats" and method == "GET":
            return 200, host.stats()
        if path == "/v1/datasets" and method == "GET":
            return 200, {"datasets": datasets.list()}
        match = DATASET.match(path)
        if not match:
            raise NotFound(f"No route {method} {path}")
        name, action = match.groups()
        if action and method == "POST":
            self.json_body()
            datasets.request(name, action)
            return 202, datasets.get(name)
        if action:
            raise NotFound(f"No route {method} {path}")
        if method == "GET":
            return 200, datasets.get(name)
        if method == "PUT":
            return 200, self.upload(name)
        if method == "DELETE":
            return 200, datasets.remove(name)
        raise NotFound(f"No route {method} {path}")

    def upload(self, name):
        length = self.headers.get("Content-Length")
        if not length or not length.isdigit():
            raise BadRequest("Send the dataset tar with a Content-Length")
        length = int(length)
        if length > self.agent.config.max_upload_mb * 1024 * 1024:
            raise TooLarge(f"A dataset may be up to {self.agent.config.max_upload_mb} MB")
        os.makedirs(self.agent.config.spool_dir, exist_ok=True)
        with tempfile.TemporaryFile(dir=self.agent.config.spool_dir) as spool:
            left = length
            while left:
                chunk = self.rfile.read(min(left, 1 << 20))
                if not chunk:
                    raise BadRequest("The upload ended early")
                spool.write(chunk)
                left -= len(chunk)
            spool.seek(0)
            return self.agent.datasets.stage(name, spool)

    def do_GET(self):
        self.handle_one("GET")

    def do_POST(self):
        self.handle_one("POST")

    def do_PUT(self):
        self.handle_one("PUT")

    def do_DELETE(self):
        self.handle_one("DELETE")


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, agent, ssl_context=None):
        self.agent = agent
        self.ssl_context = ssl_context
        super().__init__(address, Handler)

    def get_request(self):
        sock, address = super().get_request()
        if self.ssl_context:
            sock = self.ssl_context.wrap_socket(sock, server_side=True, do_handshake_on_connect=False)
        return sock, address

    def finish_request(self, request, client_address):
        if self.ssl_context:
            request.settimeout(30)
            try:
                request.do_handshake()
            except OSError:
                return
            request.settimeout(None)
        super().finish_request(request, client_address)
