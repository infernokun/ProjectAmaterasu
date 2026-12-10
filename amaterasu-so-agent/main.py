"""Starts the agent: token, certificate, then HTTPS on AGENT_LISTEN:AGENT_PORT."""

import logging

from soagent import __version__, auth, tls
from soagent.config import Config
from soagent.server import Agent, Server


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    config = Config.from_env()
    token = auth.load_token(config)
    cert, key = tls.ensure(config)
    fingerprint = tls.fingerprint(cert)
    log = logging.getLogger("agent")
    log.info("Amaterasu Security Onion agent %s (%s) on https://%s:%d", __version__, config.revision, config.listen,
             config.port)
    log.info("TLS certificate SHA-256 fingerprint %s", fingerprint)
    agent = Agent(config, token, fingerprint)
    agent.datasets.start()
    server = Server((config.listen, config.port), agent, tls.context(cert, key))
    server.serve_forever()


if __name__ == "__main__":
    main()
