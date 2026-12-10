"""Bearer-token auth, as the Docker agent's. The token is never logged."""

import hmac
import logging
import os
import secrets

LOGGER = logging.getLogger(__name__)
PUBLIC = {"/healthz"}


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


def presented_token(headers):
    scheme, _, value = (headers.get("Authorization") or "").partition(" ")
    if scheme.lower() == "bearer" and value.strip():
        return value.strip()
    return None


def matches(presented, token):
    return presented is not None and hmac.compare_digest(presented.encode(), token.encode())
