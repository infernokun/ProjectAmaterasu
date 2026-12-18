# ProjectAmaterasu

[![CI](https://github.com/infernokun/ProjectAmaterasu/actions/workflows/ci.yml/badge.svg)](https://github.com/infernokun/ProjectAmaterasu/actions/workflows/ci.yml)

ProjectAmaterasu is a training lab and CTF platform. A lab is a Markdown scenario, questions with scoring and, when it needs one, an environment: Docker Compose or Proxmox VMs deployed to remote servers, as one shared copy, one isolated copy per team, or one per player started on demand.

## Components

| Directory | What it is |
| --------- | ---------- |
| [`amaterasu-web`](amaterasu-web/README.md) | Angular 22 frontend served by nginx, which also proxies `/api` to the API |
| [`amaterasu-rest`](amaterasu-rest/README.md) | Spring Boot 3.5 REST API (Java 25). Postgres for storage, Redis for caching |
| [`amaterasu-proxmox`](amaterasu-proxmox/README.md) | Python helper CLI for Proxmox, and a Proxmox API mock under `mock/` |
| [`amaterasu-docker-agent`](amaterasu-docker-agent/README.md) | HTTPS agent on each Docker lab host: runs lab copies as Compose projects, offline ([API](amaterasu-docker-agent/API.md)) |
| [`amaterasu-so-agent`](amaterasu-so-agent/README.md) | HTTPS agent on the Security Onion node: loads a lab's dataset when staff start it and removes it when they stop it ([API](amaterasu-so-agent/API.md)) |
| [`amaterasu-populate`](amaterasu-populate/README.md) | Scripts that seed sample labs and questions through the API |
| [`amaterasu-labs`](amaterasu-labs/README.md) | Demo Docker labs (Linux Box Hunt, Web Basics, Pivot): compose files, images, scenarios and questions |
| `amaterasu-dev` | Compose files for local Postgres, pgAdmin, Redis and a Docker-in-Docker SSH host |
| `amaterasu-sample` | Example lab compose file |

## Architecture

```
Browser ──▶ amaterasu-web (nginx, :8764)
                │  /api
                ▼
            amaterasu-rest (:8765, loopback) ──▶ Postgres   users, teams, labs, trackers, CTF data
                │                             └─▶ Redis      cache
                ├── HTTPS ────▶ Docker hosts   one Compose project per lab deployment, through the Docker agent
                │   (or SSH)                  (amaterasu-docker-agent) or over SSH
                ├── HTTPS ────▶ Proxmox nodes  template clones on per-lab bridges
                └── HTTPS ────▶ Security Onion a lab's dataset, loaded while the lab runs
                                              (amaterasu-so-agent)
```

## Quick start

```bash
wget https://raw.githubusercontent.com/infernokun/ProjectAmaterasu/refs/heads/main/docker-compose.yml https://raw.githubusercontent.com/infernokun/ProjectAmaterasu/refs/heads/main/.env.example
```

```bash
cp .env.example .env
```

Set the passwords and `ENCRYPTION_KEY` in `.env`, then:

```bash
docker compose --env-file .env up -d
```

The web app is on port `8764`. The API listens on `127.0.0.1:8765` (context path `/amaterasu-rest`) and is reached through nginx at `/api`. Serve it over HTTPS outside a lab network; if TLS ends at a proxy in front of the web container, have that proxy send `X-Forwarded-Proto`.

Upgrading from a version that defaulted `ENCRYPTION_KEY` to `secret_key`: the API now refuses that key. Set a new one, then re-enter the password or API token of each remote server, since they were encrypted with the old key.

On first start the API creates the `amaterasu_admin` account with the password from `ADMIN_PASSWORD`. If that is blank, a random password is generated and printed once in the API log:

```bash
docker compose logs amaterasu-rest | grep "generated password"
```

When `ADMIN_PASSWORD` is set, the API also applies it to the existing `amaterasu_admin` on every start (and signs out its sessions when that changes the password), so setting it and restarting the API is how to get back in after losing the password. While it is set, a password change made in the UI for that account is overwritten at the next start.

It also generates the RSA key pair it signs JWTs with into the `amaterasu-rest` volume.

## Running at an event

[`ops/event`](ops/event/README.md) runs the app on one laptop with no internet: a bundle of `docker save`d images built at home from the LAN registry (or from source), carried in on USB, installed and upgraded with one script, with opt-in compose profiles for HTTPS (`tls`) and event DNS (`dns`).

## Accounts and access

Every API route except login, registration, token refresh and the health check needs a bearer token, and so does the live update socket. Access tokens last 15 minutes and the web app keeps them in memory only. The refresh token is an HttpOnly cookie scoped to `/api/auth`, so page scripts can't read it. It is rotated on every use, expires after 7 days idle or 30 days in total, and reusing an old one signs that user out everywhere.

Failed logins and the registration and refresh rate limits are counted in Redis, so they hold across restarts and API instances. If Redis is unreachable the API counts in memory until it is back.

| Role | Can |
| ---- | --- |
| `MEMBER` | Open every published lab, read its scenario, download its files, answer questions, unlock hints, open the console or SSH login of the running copy they work in, see the scoreboards |
| `FACILITATOR` | Member access, plus the environment lifecycle (start, pause, resume, stop every copy) of the labs an admin assigned them to, their live view, and awarding points there |
| `CREATOR` | Member access, plus authoring labs, their questions and environments; no users, teams or environment lifecycle |
| `ADMIN` | Everything: users, teams, labs, environments and their lifecycle, remote servers, facilitator assignments, the audit log |

Every rule is enforced by the API, not only by hidden buttons; `MemberAuthorizationIntegrationTest` calls each admin-only endpoint as a member and expects 403.

Self registration always creates a `MEMBER`. Repeated failed logins are throttled per username and per client address.

| Endpoint | Who | Does |
| -------- | --- | ---- |
| `POST /api/auth/password` | Any user | Changes their own password and signs out their other sessions |
| `PUT /api/user/{id}/password` | Admin | Sets a user's password and signs them out |
| `PUT /api/user/{id}/disabled` | Admin | Disables or re-enables an account; a disabled user is rejected on the next request |

## Labs

A lab is what players open from the Labs tab. Each one has a Markdown scenario, its questions (flags, hints, points, files to download) and an environment:

| Environment | Copies |
| ----------- | ------ |
| None | Nothing to start; the lab shows "No setup needed" |
| Shared | One copy for everyone, each player with their own login where the images support it |
| Own copy per team or player | A team's members share their team's copy and its one team login; a player without a team gets a copy of their own. Stored as `PER_TEAM` or `PER_PLAYER`, which now mean the same |

Staff start labs; players never start, pause, stop or rebuild anything. A lab is *not started*, *running* or *paused*. Admins and the lab's facilitators use **Start lab** (begins a new session; a shared copy starts with it), **Pause lab** (every copy pauses and keeps its state; with *pause the machines and the questions*, the default, answers and hints are refused too) and **Stop lab** (every copy stops, the waiting line empties and the session ends), and still act on any single copy. A stopped lab with an environment takes no answers. Before the lab is started, players see "Waiting for your instructor to start this lab". Once it runs, a player clicks **Join lab** (`POST /api/room/{id}/environment/join`); opening the page makes nothing. Joining records them in the session and brings up the copy they work in: their own, their team's (the first member to join starts it), or the shared copy with their own login. **Resume** after a pause lets players back in, but each copy resumes only when one of its players comes back (**Resume my copy**, the same endpoint) or staff resume it. After Stop everyone joins the next session again; scores are never touched by Start, Pause or Stop. Removed and banned players cannot join, and a copy whose start failed waits for staff.

Each Start to Stop is a session: Manage, Sessions lists them newest first (when, how long, paused time, who started and stopped it) with each player who joined, their team then, and their points and solves when it ended (`GET /api/room/{id}/manage/sessions`). Scores change only on purpose: per-player reset and start over, or **Reset all progress** in the same tab (`POST /api/room/{id}/manage/reset-all`, a reason, and the lab's name typed), which clears every answer, point, hint and team award in the lab but keeps players' seats and the sessions.

Pausing and stopping a whole lab acts on a few copies at a time (2 for VM and mixed labs, 6 for container labs; `amaterasu.lab-run.vm-batch` and `container-batch`). With *start at opens-at* (`autoRun`, on by default) a lab starts itself at `opensAt` and stops itself at `closesAt`; each time acts once and is stored on the lab, so restarts neither repeat nor miss it, and staff can still start or stop by hand; scheduled starts and stops begin and end sessions like manual ones. Every lab-wide action is audited (`LAB_RUN_*`, automatic ones as the system).

The lab's *max copies at once* (`maxPlayerCopies`, optional; empty is no cap) limits how many team and player copies run together (a team's copy counts once), on top of what the servers can take; paused copies do not count. A join while all are in use, or while no server has room for another copy, joins the lab's waiting line (first come, first served, one place per copy, kept across restarts) and sees its place; when a copy pauses, stops, fails or reaches its lifetime, the next copy starts by itself and the player who queued it gets a notification. The line only moves while the lab runs. Players leave the line from the lab page and staff can take any copy out. A player's own copy uses its login as is and pauses after 30 idle minutes when its environment sets no idle limit. A team's copy gets one managed team login (`t-` and the team's name) where the images support accounts; when a member leaves the team (moved, removed, banned or disabled) its password changes and its open sessions end. A player moved onto a team loses their own copy (torn down) and works in the team's; moved off it, they get a fresh one. A team with nobody left loses its copy.

Endpoints: `POST /api/room/{id}/environment/join` and `/leave-line` (players); `/start|pause|stop|rebuild` with a target (`shared`, `team:<id>`, `player:<userId>`) and `/lab/start|pause|stop` (staff). `GET /api/room/{id}/environment` adds `ownedCopies`, `copyLimit`, `linePosition`, `lineLength`, `labState`, `labStartedAt`, `joined` and, for staff, `line` and `labRun` (state, schedule, `pauseStopsAnswers`, the open session).

Creators build a lab in Build, Labs with one step-by-step flow, also used to edit it: the scenario (from an outline, with a live preview), the environment (an existing one, or a new one built in place), the questions and their files, teams and scoring, then a preview and Publish. A new lab is a draft that only authors and its facilitators see until it is published; publishing needs at least one question, a flag on every question, and a published environment. Labs created through the API are published unless `published` is false.

Nobody signs up for a lab: every signed-in user sees every published lab and can answer straight away (a lab with an environment takes answers while it runs). Teams are site-wide and optional. Admins create them and put users on them under Admin, Users and teams; a user is on one team or none, and players cannot create, join or leave one. Answers and points are per person; with *see teammates* players see which teammates solved each question, and with *shared solves* one member's solve counts for the whole team. A player works in their team's copy, or in their own without a team; until staff start the lab they see "Waiting for your instructor to start this lab".

A scenario can use `{{address}}`, `{{username}}`, `{{subnet}}` and `{{password}}`; they fill in from the running copy, and the password shows as a masked chip. Labs are stored as rooms, so the API paths are `/api/room/...`. On the first start of this version, every existing room became a lab with the environment its questions used (one copy per team) or none, and every published environment that no room used got a lab of its own. On the first start after teams became site-wide again, each team that lived inside a lab became a site team, merged into the site team with the same name if there was one, and took its copies with it; a user who was on several teams kept the one they joined most recently.

`amaterasu-labs/docker` holds three ready-made Docker labs with their images, scenarios and questions; `amaterasu-populate/docker_labs.py` creates them through the API (see [`amaterasu-labs`](amaterasu-labs/README.md)).

## Environment lifecycle

| Action | Docker Compose lab | Proxmox VM lab |
| ------ | ------------------ | -------------- |
| Start  | Sends the lab's compose file to the host for this deployment and runs `up -d` | Clones every template, puts the clones on private bridges for this lab and starts them |
| Pause  | `stop`: containers are kept, so progress survives | Graceful shutdown: VMs and disks are kept |
| Resume | `up -d` on the existing containers | Starts the existing VMs |
| Stop   | `down -v`: removes containers, volumes and uploaded files | Destroys the clones and removes the lab's bridges |
| Delete (admins) | Stop, then removes the lab from the team | Stop, then removes the lab from the team |

An environment can limit how long its copies run (Copy lifetime in the builder; every limit is optional and off by default). With a lifetime, a copy pauses that long after each start or resume; with an idle limit, it pauses after that long without answers in its lab from its players, console and terminal use, or an open SSH session (counted in the login containers of Docker copies on agent hosts through the agent's `GET /v1/labs/{project}/sessions`; a host that cannot tell counts as nobody, and VM copies do not count sessions yet). Both use Pause, so progress is kept, and the copy shows why it paused. With an extend step and a number of extends, the copy's players (and the lab's facilitators and admins; only they for a shared copy) press Extend in the last 15 minutes to push the pause back, through `POST /api/lab-tracker/{id}/extend`; extends come back when the copy starts fresh. A job checks every minute and skips copies with an action in progress or on an offline server. A lifetime set while a copy runs applies from its next start.

Each deployment is its own Compose project, so published ports and fixed container, volume and network names are dropped to let several teams run the same lab on one host. Each VM lab gets its own `abrN` bridges with no host address, so labs cannot reach each other or the Proxmox host's networks. Students reach VMs through the Proxmox console.

A compose lab's file is kept in the database and sent to whichever Docker host starts a copy. Labs saved before that kept it only on the SSH host they were uploaded to; it is copied in from the SSH Docker hosts the first time it is needed and by a minute job, so save it again in the builder if no host has it. Docker hosts never pull: a compose environment only starts on a host that has every image it uses (Admin, Servers lists each host's images and shows *Missing images* where one lacks them). A Docker host is reached either through the [Docker agent](amaterasu-docker-agent/README.md) (HTTPS with an API token; the agent also refuses privileged containers, host namespaces, devices and host mounts) or over SSH.

A lab environment can name a **Security Onion dataset** (packet captures, Windows event logs and recorded host data, in a tar). While a lab using that environment is running or paused, the [Security Onion agent](amaterasu-so-agent/README.md) on the node keeps it loaded; when the lab stops, the agent deletes every record, stored packet and carved file it made, so the next start looks the same. The API checks every Security Onion server added in Admin, Servers on each lab change and every 20 seconds, so a node that was down or a load that failed is put right on its own; staff see the dataset's state and record count with the lab's Start, Pause and Stop. Datasets are uploaded once with `lab push-dataset` from the labs repo.

A compose lab's way in is the service labelled `amaterasu.bastion: "true"` (see [`amaterasu-labs`](amaterasu-labs/README.md)). On an agent host the agent publishes its SSH port on the host's player address; the copy gets its own password like a Proxmox copy (kept encrypted, a new one for each fresh copy, the same one when resumed), and the card and lab page show the address, port and password to the same people. Admins and facilitators open a browser terminal in any running service of a copy on an agent host; players in its bastion only, as the bastion's user. SSH hosts publish no ports and set no login, so a bastion there is unreachable: use the agent for labs with one (the builder's check says so). New compose copies are placed by memory too: each service counts its `mem_limit` or `deploy.resources.limits.memory`, or `PLACEMENT_DOCKER_SERVICE_DEFAULT_MB` (256) without one.

How many copies run is decided by the servers. A new copy goes only to a server with both the memory and the CPU for it: memory as above (VM copies count their templates' configured memory) with `PLACEMENT_HEADROOM_GB` (1) kept free, and CPU as the server's cores times `PLACEMENT_CPU_OVERCOMMIT` (4; lab machines are mostly idle), less the cores of the copies running or starting there. A VM copy counts its templates' vCPUs, a compose copy its services' `cpus`, `deploy.resources.limits.cpus` or `cpu_quota`, or `PLACEMENT_DOCKER_SERVICE_DEFAULT_CPUS` (0.5) without one. A server that reports no core count is not checked for CPU. `PLACEMENT_CHECK_MEMORY=false` and `PLACEMENT_CHECK_CPU=false` turn either check off separately. An environment's author can instead say what one copy needs (*Each copy needs* in the builder, `resources` in a lab's `lab.json`): placement then reserves that, and a compose copy is held to it, since every service without its own memory or CPU limit gets an equal share of what the explicit limits leave (at least 64 MB and 0.1 CPU, at most 4 GB and 4 CPUs per container). VM copies are limited by their templates' configuration. On a mixed environment the figures cover its VMs. A lab's *max copies at once* is an optional extra cap; without one, a join waits in line only when no server has room. Staff see what one copy needs and about how many more fit, from the servers' last figures, with the lab's copies and on Manage, Resources.

A template tagged `bastion` in Proxmox is a lab's way in over SSH: its `net0` stays on the bridge the template has (the uplink, e.g. `vmbr0`) and its other NICs join the lab bridge. Every clone NIC gets a fresh MAC. Each copy gets its own password for the templates' cloud-init user (`ciuser`), set before the first boot and shown only to the owning team and admins. The bastion's LAN address is read from its guest agent and shown with the password on the lab card and page.

## Build and development

The root `package.json` wraps the common commands:

| Command | What it does |
| ------- | ------------ |
| `npm run start:rest` | API on `http://localhost:8080` (needs Postgres and Redis, see `amaterasu-dev`) |
| `npm run start:web` | Web dev server on `http://localhost:4300` |
| `npm run start:mock` | Proxmox API mock on `https://127.0.0.1:8006` |
| `npm run test:rest` | API tests |
| `npm run test:web` | Web unit tests in headless Chrome |
| `npm run lint:python` | Ruff over the Python code |
| `npm run deps:lock` | Recompile the hash-locked Python requirements |

### Python dependencies

Python requirements are managed with [uv](https://docs.astral.sh/uv/). Each `requirements.in` lists the direct dependencies, and `requirements.txt` is the hash-locked file compiled from it. Edit the `.in` file, then run `npm run deps:lock` from the repo root and commit both. `npm run deps:upgrade` moves everything to the latest versions the `.in` pins allow. CI fails if a `requirements.txt` is out of date with its `.in`.

```bash
uv venv && uv pip install --require-hashes -r requirements-dev.txt -r amaterasu-proxmox/requirements.txt -r amaterasu-proxmox/mock/requirements.txt -r amaterasu-docker-agent/requirements.txt
```

## Configuration

Every compose setting has a default; see [`.env.example`](.env.example) for the full list.

| Variable | Default | Description |
| -------- | ------- | ----------- |
| `REGISTRY` / `NAMESPACE` / `TAG` | `docker.io` / `infernokun` / `latest` | Where the web and API images are pulled from |
| `WEB_PORT` | `8764` | Published web port |
| `REST_BIND` / `REST_PORT` | `127.0.0.1` / `8765` | Published API address and port |
| `METRICS_BIND` / `METRICS_PORT` | `127.0.0.1` / `9464` | Published address and port of the API's management port: Prometheus metrics at `/actuator/prometheus` and `/actuator/health`, without sign in. See [Metrics](amaterasu-rest/README.md#metrics) |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` / `POSTGRES_DB` | `amaterasu` | Database credentials |
| `REDIS_PASSWORD` | `amaterasu` | Redis password |
| `ENCRYPTION_KEY` | required | Encrypts stored server passwords and API tokens. At least 32 characters; the API will not start with a short or default key |
| `ADMIN_PASSWORD` | generated | Password for `amaterasu_admin`; when set, also applied to the existing account on every start |
| `AMATERASU_CLASSIFICATION` | `UNCLASSIFIED` | The banner above and below every page: `NONE` (no banner), `UNCLASSIFIED`, `CUI`, `CONFIDENTIAL`, `SECRET`, `TOP_SECRET` or `TOP_SECRET_SCI`. Set it in `.env` and recreate the API; it can't be changed in the app |
| `ALLOWED_ORIGINS` | same origin only | Other origins allowed to call the API from a browser, comma-separated |
| `DOCKER_COMPOSE_PATH` | `/var/tmp/amaterasu` | Working directory for lab files on each Docker host |
| `RSA_PRIVATE_KEY_PATH` / `RSA_PUBLIC_KEY_PATH` | `/var/tmp/amaterasu/*.pem` | JWT keys, generated on first start when missing |

## CI

`.github/workflows/ci.yml` runs on every pull request and push to `main`:

- `amaterasu-rest`: `./gradlew build`, which compiles and runs the tests
- `amaterasu-web`: install, production build and unit tests
- `python`: lockfile check, Ruff, a smoke run of the Proxmox helper, and the Docker agent's tests (its integration test uses the runner's Docker daemon)
- Docker builds of the rest, web, proxmox and agent images, labelled with the commit

`.gitlab-ci.yml` runs on the self-hosted GitLab, which mirrors `main`, so every merge deploys to the LAN server. Each job runs only when its module, `docker-compose.yml` or the CI file changed (or with the `force_run` input):

- test: `test-rest`, `test-web`, `test-python` (lockfiles, Ruff, the mock's selftest, the agent's unit tests)
- build: `build-rest`, `build-web`, `build-mock`, `build-agent`, each after its own test job, push `<registry>/<namespace>/<image>:<7-char sha>`. The agent image is for the lab hosts and is never deployed to the LAN server
- deploy: `ci/deploy.sh` on the server rolls only the rebuilt services. It waits while a lab is starting (an open lab action or a VM whose guest agent hasn't answered), dumps the database to `backups/amaterasu-before-<sha>.dump` and stops if that fails, sets `TAG` in `.env`, runs `docker compose up -d --no-deps` and appends to `deploys.log`.

## Troubleshooting

```bash
docker compose logs amaterasu-rest
```

The API health endpoint is `http://localhost:8765/amaterasu-rest/health`, and the web container answers `/health`.
