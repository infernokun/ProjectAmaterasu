# A Docker lab server for tests and demos: its own Docker daemon (Docker-in-Docker) with the agent
# running on it. Needs privileged; never part of an event install.
FROM docker:29.9.3-dind

RUN apk add --no-cache socat
COPY daemon.json /etc/docker/daemon.json
COPY entrypoint.sh /usr/local/bin/docker-mock-entrypoint

ENV DOCKER_TLS_CERTDIR="" AGENT_PORT=8443 AGENT_BASTION_PORTS=22000-22019 \
    MOCK_AGENT_IMAGE=amaterasu-docker-agent:mock
EXPOSE 8443 22000-22019
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=6 \
    CMD wget -q --spider --no-check-certificate "https://127.0.0.1:${AGENT_PORT}/healthz" || exit 1
ENTRYPOINT ["/usr/local/bin/docker-mock-entrypoint"]
