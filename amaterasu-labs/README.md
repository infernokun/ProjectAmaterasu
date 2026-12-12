# amaterasu-labs

Demo labs that run on a Docker lab server (a Linux laptop with Docker and the Amaterasu Docker host agent). Each lab is a folder under `docker/`:

| File | What it is |
| ---- | ---------- |
| `compose.yml` | The environment. Saved as the lab's compose file |
| `*/Dockerfile` | The images it uses, built by `make-images.sh` |
| `scenario.md` | The scenario players read; `{{address}}`, `{{port}}`, `{{username}}`, `{{subnet}}` and `{{password}}` fill in from the running copy |
| `lab.json` | Name, environment mode, questions with flags, hints and points, the files to upload, and optionally what one copy needs (`resources`) |
| `files/` | Files players download from the lab |

| Lab | Machines | Questions |
| --- | -------- | --------- |
| `linux-box-hunt` | One box, which is also the bastion: the Linux Scavenger Hunt archive server, same content as the Proxmox template | 10 (1,050 points) |
| `web-basics` | Bastion and `shop`, an internal staff portal with a flag in the page source, a backup file in `robots.txt`, a SQL injection login and an IDOR | 4 (425 points) |
| `pivot` | Bastion and `jump` on the DMZ; `jump` and `vault` on the core network, which the bastion cannot reach. The wiki on `jump` leaks its SSH key, `jump` leaks `vault`'s password | 5 (525 points) |

The flags in this repository are stand-ins (`AMATERASU{mock_...}`).

## How a lab is built

- One service carries the label `amaterasu.bastion: "true"` and runs sshd on port 22. The agent publishes only that port, on the server's player address; the lab file has no `ports`.
- The bastion's login comes from `AMATERASU_USER` (default `player`) and `AMATERASU_PASSWORD`, which the agent sets per copy. The entrypoint creates the user, or renames an image's built-in `player` with its home and crontab, and sets the password; without a password the account stays locked. Names may use letters, digits, `.`, `_` and `-`; system accounts such as `root` are refused. sshd answers about a second after the container starts.
- Players who share a copy can each get their own login instead: label every service they log in to (the bastion and any inner host) `amaterasu.accounts: "true"` and ship `/usr/local/bin/amaterasu-account` in its image (the private labs repo keeps the script in `tools/accounts/`; contract in the [agent API](../amaterasu-docker-agent/API.md#accounts-contract)). A player's login is made when they first open the lab's access, locked when they leave the team or are removed or banned, and removed when staff make them start over. Facilitators and admins keep the shared login above.
- VM labs (and the VM half of a mixed lab) do the same per template: Amaterasu gives players their own logins on clones of templates tagged `accounts` in Proxmox, running `/usr/local/bin/amaterasu-account` (Linux) or `C:\ProgramData\Amaterasu\amaterasu-account.ps1` (Windows, the same actions with `-Group`) through the VM's guest agent, the password on stdin. The template needs the guest agent, and the API token the right to run guest-agent commands (`VM.Monitor` on Proxmox 8, `VM.GuestAgent.Unrestricted` on Proxmox 9). A mixed copy makes the same login, with the same password, in its labelled containers and its tagged VMs. Windows names are at most 20 characters.
- The agent ([API](../amaterasu-docker-agent/API.md)) adds the access network, publishes the bastion on the server's player address from `AGENT_BASTION_PORTS` (22000-22999), and makes every network internal even if a lab forgets.
- Every lab network is `internal: true`, so nothing in a lab reaches the internet, the event networks or another copy. The bastion also joins the access network the agent adds.
- No `privileged`, host networking, devices, extra capabilities or host bind mounts.
- Images are never pulled at the event: every image is built here, from base images pinned by exact tag (`debian:trixie-20261123-slim`, `alpine:3.23.8`).

`docker/bastion` is the shared bastion image (`amaterasu-labs/bastion:1.0`: sshd, `ssh`, `curl`, `ip`, `ping`, `nc`); `linux-box-hunt` builds on it.

## What one copy needs

`lab.json` may say what one copy of the lab needs, in GB of memory and CPU cores:

```json
"resources": {"memory_gb": 1.5, "cpu_cores": 2}
```

Either may be left out. Placement then reserves this much per copy instead of adding up the services' limits, and each
service without a `mem_limit`/`cpus` (or `deploy.resources.limits`) of its own gets an equal share of what the explicit
limits leave, so the copy stays within it (at least 64 MB and 0.1 CPU, at most 4 GB and 4 CPUs per container). The
same two fields are in the environment builder under *Each copy needs*.

## Images

```bash
./make-images.sh                          # build all images with their fixed tags
./make-images.sh --save amaterasu-labs.tar.gz   # and save them to one archive, with a .sha256
./make-images.sh --list                   # the image names
./make-images.sh --remove                 # delete them again
```

The script fails if a lab's compose file names an image it does not build. On a lab server, `docker load -i amaterasu-labs.tar.gz` loads them all.

## Creating the labs in the app

Add the Docker server in Admin, Servers first, then from `amaterasu-populate`:

```bash
AMATERASU_PASSWORD=<admin password> uv run --no-project python docker_labs.py --server <server name>
```

It creates each lab's environment from `compose.yml`, publishes it, and creates the lab with its scenario, files, questions and hints, then publishes the lab. Name some folders (`docker_labs.py pivot`) to create only those; a lab whose name already exists is skipped. `--dry-run` prints what it would create without logging in.

## Trying a lab without the app

Publish the bastion yourself with a throwaway override (the agent does this at the event):

```yaml
# try.override.yml (git ignores *.override.yml)
services:
  bastion:            # the service with the amaterasu.bastion label
    environment:
      AMATERASU_PASSWORD: ${TRY_PASSWORD}
    networks: [access]
    ports: ["127.0.0.1:2201:22"]
networks:
  access: {}
```

```bash
TRY_PASSWORD=<something> docker compose -p try-pivot -f docker/pivot/compose.yml -f try.override.yml up -d
ssh -p 2201 player@127.0.0.1
docker compose -p try-pivot -f docker/pivot/compose.yml -f try.override.yml down -v
```

The Docker host itself can open the lab containers' addresses (it has an address on every bridge), but other machines cannot: an internal network is not routed.
