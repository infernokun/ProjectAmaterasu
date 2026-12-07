"""Bearer-token auth. The token is never logged."""

import hmac
import logging
import os
import secrets

from aiohttp import web

from .errors import Unauthorized

LOGGER = logging.getLogger(__name__)
PUBLIC = {"/healthz"}
SUBPROTOCOL_PREFIX = "bearer."


def load_token(config):
    """The token from AGENT_TOKEN, AGENT_TOKEN_FILE, or AGENT_CONFIG_DIR/token (made on first start)."""
    if config.token:
        return config.token.strip()
    if config.token_file:
        with open(config.token_file, encoding="utf-8") as file:
            token = file.read().strip()
        if not token:
            raise ValueError(f"{config.token_file} is empty")
        return token
    path = os.path.join(config.config_dir, "token")
    if os.path.exists(path):
        with open(path, encoding="utf-8") as file:
            token = file.read().strip()
        if token:
            return token
    os.makedirs(config.config_dir, exist_ok=True)
    token = secrets.token_urlsafe(32)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as file:
        file.write(token + "\n")
    os.chmod(path, 0o600)
    LOGGER.warning("Generated an API token in %s (mode 600); give it to the Amaterasu server settings", path)
    return token


def presented_token(request):
    header = request.headers.get("Authorization", "")
    scheme, _, value = header.partition(" ")
    if scheme.lower() == "bearer" and value.strip():
        return value.strip()
    # Browsers cannot set headers on a websocket; they offer the token as a subprotocol
    for protocol in request.headers.get("Sec-WebSocket-Protocol", "").split(","):
        protocol = protocol.strip()
        if protocol.startswith(SUBPROTOCOL_PREFIX):
            return protocol[len(SUBPROTOCOL_PREFIX):]
    return None


def matches(presented, token):
    return presented is not None and hmac.compare_digest(presented.encode(), token.encode())


def middleware(token):
    @web.middleware
    async def check(request, handler):
        if request.path in PUBLIC:
            return await handler(request)
        if not matches(presented_token(request), token):
            raise Unauthorized("A valid bearer token is required")
        return await handler(request)

    return check
