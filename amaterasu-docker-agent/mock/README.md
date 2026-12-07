# Docker lab server mock

A Docker lab server in one container, for tests and demos: the official `docker:29.9.3-dind` image runs its own Docker daemon, and the agent runs on that daemon the way it runs on a lab laptop (host networking, the daemon's socket, the same data path). The demo lab images from `amaterasu-labs` are loaded into it at start, so it works offline.

**Test and demo only.** It runs `privileged`, which a lab server never needs, and it is never part of an event install: `make-bundle.sh` leaves out the `mock` profile.

## Start it

```bash
amaterasu-docker-agent/mock/prepare.sh            # once: builds the agent and lab images into mock/images/
docker compose --profile mock up -d amaterasu-docker-mock
docker compose exec amaterasu-docker-mock cat /var/lib/docker/amaterasu-agent/config/token
```

`prepare.sh` builds `amaterasu-docker-agent:mock` and the lab images (`amaterasu-labs/make-images.sh`) and saves them to `mock/images/` (not committed). The mock loads each archive once, keeping its checksum in its volume, so run `prepare.sh` again and restart the mock after changing the agent or a lab. Lab copies, loaded images and the agent's token and certificate live in the `amaterasu-docker-mock` volume.

| Variable | Default | Description |
| -------- | ------- | ----------- |
| `MOCK_DOCKER_API_PORT` | `8443` | Where the agent's API is published |
| `MOCK_DOCKER_BASTION_PORTS` | `22000-22019` | Bastion ports, published as they are |
| `MOCK_DOCKER_ADDRESS` | the mock's own address | The address bastions report. Set it to this host's LAN address so the `ssh -p` command the app shows works from other machines |
| `MOCK_DOCKER_TOKEN` | generated | A fixed token instead of the generated one |

With `MOCK_DOCKER_ADDRESS` set, the inner daemon binds that address without owning it, and `socat` relays the bastion ports the mock receives to it. The agent publishes bastions on the address it reports, so this is needed. The relay works from other machines and from this host itself.

## Register it

In Admin, Servers, add a Docker agent server: address `amaterasu-docker-mock` (REST reaches it over the compose network), port `8443`, and the token from above. The certificate is self-signed; its fingerprint is in `docker compose exec amaterasu-docker-mock docker logs amaterasu-agent`. Then create the demo labs on it with `amaterasu-populate/docker_labs.py --server <its name>`.

## Self-test

```bash
uv pip install --require-hashes -r amaterasu-docker-agent/requirements.txt
python amaterasu-docker-agent/mock/selftest.py
```

It starts its own throwaway mock (API on `127.0.0.1:18443`, bastions on `22050-22059`), drives one Pivot copy through the agent: validate, create, up, status, exec in two containers, stop, start and down. It checks the bastion's SSH port at each step, then removes the mock with its volume. `MOCK_DOCKER_URL` and `MOCK_DOCKER_TOKEN` point it at a mock that is already running instead.
