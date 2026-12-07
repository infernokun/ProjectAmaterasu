#!/bin/sh
# Starts the inner Docker daemon, loads the image archives in /images (the agent and the lab images,
# from prepare.sh), then runs the agent on the inner daemon the way setup-host.sh does on a laptop.
set -eu

dockerd-entrypoint.sh dockerd --host=unix:///var/run/docker.sock &
dockerd=$!
trap 'docker stop -t 10 amaterasu-agent >/dev/null 2>&1 || true; kill "$dockerd"; wait "$dockerd"' TERM INT
for _ in $(seq 60); do docker info >/dev/null 2>&1 && break; sleep 1; done
docker info >/dev/null 2>&1 || { echo "docker-mock: the inner Docker daemon did not start" >&2; exit 1; }

# Each archive is loaded once; its checksum is kept in the inner daemon's volume
mkdir -p /var/lib/docker/amaterasu-mock
for archive in /images/*.tar /images/*.tar.gz; do
  [ -f "$archive" ] || continue
  sum=$(sha256sum "$archive" | cut -d' ' -f1)
  [ -f "/var/lib/docker/amaterasu-mock/$sum" ] && continue
  echo "docker-mock: loading $archive"
  docker load -q -i "$archive" && touch "/var/lib/docker/amaterasu-mock/$sum"
done
docker image inspect "$MOCK_AGENT_IMAGE" >/dev/null 2>&1 \
  || { echo "docker-mock: no $MOCK_AGENT_IMAGE; run amaterasu-docker-agent/mock/prepare.sh first" >&2; exit 1; }

# Bastions are published on every address of this container and reported as the one players use:
# MOCK_DOCKER_ADDRESS (e.g. the host's LAN address, whose published ports lead here), else this
# container's own address
own=$(ip -4 -o addr show eth0 | awk '{split($4, a, "/"); print a[1]}')
player=${MOCK_DOCKER_ADDRESS:-$own}

# Lab copies and the agent's config live in the inner daemon's volume too; the data path is the
# same inside the agent container, as on a laptop
data=/var/lib/docker/amaterasu-agent
mkdir -p "$data/labs" "$data/config"
docker rm -f amaterasu-agent >/dev/null 2>&1 || true
set -- -e AGENT_LISTEN=0.0.0.0 -e AGENT_PORT="$AGENT_PORT" -e AGENT_DATA_DIR="$data/labs" -e AGENT_PLAYER_ADDRESS=0.0.0.0 -e AGENT_ADVERTISED_ADDRESS="$player" \
  -e AGENT_BASTION_PORTS="$AGENT_BASTION_PORTS" -e AGENT_TLS_SANS="amaterasu-docker-mock,$player"
[ -n "${MOCK_DOCKER_TOKEN:-}" ] && set -- "$@" -e AGENT_TOKEN="$MOCK_DOCKER_TOKEN"
docker run -d --name amaterasu-agent --restart unless-stopped --network host --pull never --cap-add NET_ADMIN \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -v "$data/labs:$data/labs" -v "$data/config:/config" \
  "$@" "$MOCK_AGENT_IMAGE" >/dev/null
echo "docker-mock: agent on https://0.0.0.0:$AGENT_PORT, bastions on $player:$AGENT_BASTION_PORTS"
wait "$dockerd"
