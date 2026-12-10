"""Self-signed certificate made on first start with openssl, kept in AGENT_CONFIG_DIR."""

import hashlib
import ipaddress
import logging
import os
import socket
import ssl
import subprocess

LOGGER = logging.getLogger(__name__)


def _san(name):
    try:
        ipaddress.ip_address(name)
        return "IP:" + name
    except ValueError:
        return "DNS:" + name


def generate(cert_path, key_path, names):
    os.makedirs(os.path.dirname(cert_path) or ".", exist_ok=True)
    sans = ",".join(_san(n) for n in dict.fromkeys(n for n in names if n and n not in ("0.0.0.0", "::")))
    old = os.umask(0o077)
    try:
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-nodes", "-days", "3650", "-subj", "/CN=amaterasu-so-agent", "-addext",
                        "subjectAltName=" + sans, "-addext", "basicConstraints=critical,CA:FALSE",
                        "-keyout", key_path, "-out", cert_path],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    finally:
        os.umask(old)
    os.chmod(key_path, 0o600)
    os.chmod(cert_path, 0o644)


def fingerprint(cert_path):
    with open(cert_path, encoding="ascii") as file:
        der = ssl.PEM_cert_to_DER_cert(file.read())
    return ":".join(f"{b:02X}" for b in hashlib.sha256(der).digest())


def ensure(config):
    """Paths of the certificate and key to serve, generating them when none were given."""
    if config.tls_cert and config.tls_key:
        return config.tls_cert, config.tls_key
    cert = os.path.join(config.config_dir, "tls.crt")
    key = os.path.join(config.config_dir, "tls.key")
    if not (os.path.exists(cert) and os.path.exists(key)):
        generate(cert, key, ["localhost", "127.0.0.1", socket.gethostname(), config.listen, *config.tls_sans])
        LOGGER.info("Generated a self-signed certificate in %s", cert)
    return cert, key


def context(cert, key):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert, key)
    return ctx
