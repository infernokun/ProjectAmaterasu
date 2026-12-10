# The official Docker CLI image (Alpine), which carries the compose plugin; Alpine's Python 3.14
FROM docker:29.9.3-cli

# iptables: the host isolation rules (agent/firewall.py), nft backend; setup-host.sh makes the host match
# iproute2: VXLAN ports for shared segments (agent/segments.py); busybox ip has no fdb
RUN apk add --no-cache python3~3.14 tini iptables iproute2

WORKDIR /app
COPY requirements.txt .

# Hash-locked, as the other Python images
RUN --mount=from=ghcr.io/astral-sh/uv:0.13.7,source=/uv,target=/usr/local/bin/uv \
    uv venv --python /usr/bin/python3 /opt/venv && \
    uv pip install --python /opt/venv/bin/python --no-cache --require-hashes -r requirements.txt

COPY main.py package.json ./
COPY agent/ agent/

# Root: the agent drives the Docker socket (root on the host anyway) and removes files containers leave
# behind as root. AGENT_DATA_DIR must be bind-mounted at the same path on the host.
ENV PATH=/opt/venv/bin:$PATH PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 \
    AGENT_CONFIG_DIR=/config AGENT_DATA_DIR=/var/lib/amaterasu-agent AGENT_PORT=8443
VOLUME ["/config"]
EXPOSE 8443

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python -c "import os, ssl, urllib.request as u; h = os.environ.get('AGENT_LISTEN', '0.0.0.0'); h = '127.0.0.1' if h in ('', '0.0.0.0') else h; u.urlopen(f'https://{h}:' + os.environ.get('AGENT_PORT', '8443') + '/healthz', context=ssl._create_unverified_context(), timeout=4)"

ARG GIT_SHA=unknown
ENV GIT_SHA=$GIT_SHA
LABEL org.opencontainers.image.revision=$GIT_SHA \
      org.opencontainers.image.source="https://github.com/infernokun/ProjectAmaterasu" \
      description="ProjectAmaterasu Docker host agent"

ENTRYPOINT ["/sbin/tini", "--"]
CMD ["python", "main.py"]
