# amaterasu-docker-agent

A small HTTPS service on each Docker lab host. The Amaterasu API drives lab copies through it instead of
SSH: it runs one Compose project per copy, reports the host's stats and loaded images, and opens a
terminal into a container. It never pulls or builds: images are loaded ahead of time, so it works with no
internet at all. The API, the compose policy and the bastion contract are in [API.md](API.md).

## Host setup (Ubuntu, Debian, Fedora, RHEL or Alpine)

1. Install Docker Engine and the Compose plugin from the offline packages ([ops/docker-host](../ops/docker-host/README.md)
   has the steps for each system, and `setup-host.sh` that does them all).
2. Keep Docker's networks out of the event's management and player networks, in
   `/etc/docker/daemon.json`, then `systemctl restart docker`:

   ```json
   {"default-address-pools": [{"base": "10.200.0.0/16", "size": 24}]}
   ```

3. Load the agent and lab images: `docker load -i amaterasu-docker-agent.tar`, and each lab image
   (or later through `POST /v1/images/load`).
4. Start the agent with [docker-compose.example.yml](docker-compose.example.yml) and a `.env` next to it:

   ```bash
   AGENT_LISTEN=192.168.10.11          # the host's management IP
   AGENT_PLAYER_ADDRESS=192.168.20.11  # the host's player-network IP, for bastion ports
   ```

   The example gives the agent `NET_ADMIN` for its [isolation rules](API.md#isolation), which keep lab
   containers off the host's own services; set `AGENT_HOST_FIREWALL=false` to leave them to the host
   firewall alone. When players reach the host by another address than the one it binds (NAT, a relay),
   put that one in `AGENT_ADVERTISED_ADDRESS`.

5. Read the generated token once and enter it, with the address and port 8443, in Admin › Servers:
   `docker compose -f docker-compose.example.yml exec agent cat /config/token`.
   To set your own, put it in `AGENT_TOKEN` or a file named by `AGENT_TOKEN_FILE`.

Every lab container runs with a memory, process and CPU limit: 512 MB (no extra swap), 256 processes and
one CPU unless the lab sets its own, up to 4 GB, 4096 and 4 CPUs. Change them with `AGENT_DEFAULT_MEM`,
`AGENT_DEFAULT_PIDS`, `AGENT_DEFAULT_CPUS` and `AGENT_MAX_*` ([resource limits](API.md#resource-limits)).

The certificate is self-signed and kept in the `agent-config` volume with the token; its fingerprint is
in the agent's log and in `GET /v1/health`.

## Development

```bash
uv venv && uv pip install --require-hashes -r requirements.txt
uv run --no-project python -m unittest discover -s tests -t .
```

The integration test (`tests/test_integration.py`) runs against the local Docker daemon when there is
one, with throwaway `amaterasu-it-*` projects it removes afterwards; it is skipped otherwise. Set
`AGENT_IT_IMAGE` to use another small local image than `alpine:3.22`.

Run it locally without TLS setup:

```bash
AGENT_LISTEN=127.0.0.1 AGENT_CONFIG_DIR=/tmp/agent-config AGENT_DATA_DIR=/tmp/agent-data uv run --no-project python main.py
```

Dependencies are pinned in `requirements.in` and hash-locked in `requirements.txt`; run
`npm run deps:lock` from the repo root after changing the `.in` file.

## Mock lab server

[`mock/`](mock/README.md) runs the agent on its own Docker-in-Docker daemon with the demo labs preloaded, under the root compose file's `mock` profile. It is for tests and demos only.
