"""Self-signed certificate made on first start, kept in AGENT_CONFIG_DIR."""

import datetime
import ipaddress
import logging
import os
import socket
import ssl

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

LOGGER = logging.getLogger(__name__)


def _san(name):
    try:
        return x509.IPAddress(ipaddress.ip_address(name))
    except ValueError:
        return x509.DNSName(name)


def generate(cert_path, key_path, names):
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "amaterasu-docker-agent")])
    now = datetime.datetime.now(datetime.timezone.utc)
    sans = []
    for name in dict.fromkeys(n for n in names if n and n != "0.0.0.0"):
        sans.append(_san(name))
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.SubjectAlternativeName(sans), critical=False)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    os.makedirs(os.path.dirname(cert_path) or ".", exist_ok=True)
    fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as file:
        file.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                     serialization.NoEncryption()))
    with open(cert_path, "wb") as file:
        file.write(cert.public_bytes(serialization.Encoding.PEM))


def fingerprint(cert_path):
    with open(cert_path, "rb") as file:
        cert = x509.load_pem_x509_certificate(file.read())
    return ":".join(f"{b:02X}" for b in cert.fingerprint(hashes.SHA256()))


def ensure(config):
    """Paths of the certificate and key to serve, generating them when none were given."""
    if config.tls_cert and config.tls_key:
        return config.tls_cert, config.tls_key
    cert = os.path.join(config.config_dir, "tls.crt")
    key = os.path.join(config.config_dir, "tls.key")
    if not (os.path.exists(cert) and os.path.exists(key)):
        names = ["localhost", "127.0.0.1", socket.gethostname(), config.listen, *config.tls_sans]
        generate(cert, key, names)
        LOGGER.info("Generated a self-signed certificate in %s", cert)
    return cert, key


def context(cert, key):
    ctx = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert, key)
    return ctx
