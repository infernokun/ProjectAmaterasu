"""Starts the agent: token, certificate, then HTTPS on AGENT_LISTEN:AGENT_PORT."""

import logging

from aiohttp import web

from agent import __version__, auth, tls
from agent.config import Config
from agent.server import LABS, create_app


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    config = Config.from_env()
    token = auth.load_token(config)
    cert, key = tls.ensure(config)
    fingerprint = tls.fingerprint(cert)
    log = logging.getLogger("agent")
    log.info("Amaterasu Docker agent %s (%s) on https://%s:%d", __version__, config.revision, config.listen, config.port)
    log.info("TLS certificate SHA-256 fingerprint %s", fingerprint)
    log.info("Lab copies in %s; bastion ports %s", config.labs_dir,
             f"on {config.player_address} {config.bastion_ports[0]}-{config.bastion_ports[1]}"
             + (f", reported as {config.advertised_address}" if config.advertised_address else "")
             if config.player_address else "off (no AGENT_PLAYER_ADDRESS)")
    app = create_app(config, token, fingerprint)

    async def isolate(app):
        state = await app[LABS].firewall.ensure()
        if state["enforced"]:
            log.info("Host isolation rules in place: %s", "; ".join(state["rules"]))

    app.on_startup.append(isolate)
    web.run_app(app, host=config.listen, port=config.port, ssl_context=tls.context(cert, key), access_log=None,
                print=None)


if __name__ == "__main__":
    main()
