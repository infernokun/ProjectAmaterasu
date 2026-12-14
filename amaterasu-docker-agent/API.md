# Amaterasu Docker agent: API v1

The agent runs on each Docker lab host and is the only thing the Amaterasu API talks to on it. It
runs Compose projects for lab copies, reports the host's stats and images, opens a terminal into a
lab container, runs a lab's checker for code questions inside the player's copy, and makes per-player
logins in a copy. It never pulls or builds images: everything a lab uses must already be loaded (`docker
load`, or `POST /v1/images/load`).

- Base URL: `https://<management address>:8443` (`AGENT_LISTEN`, `AGENT_PORT`).
- TLS with a self-signed certificate made on first start, or one you provide. Its SHA-256 fingerprint is
  logged at start and returned by `/v1/health`. The Amaterasu API pins the certificate it sees on first
  contact and from then on sends nothing (not even the token) to a server presenting another one; after
  replacing the certificate on purpose, edit the server in Admin › Servers and enter its token again.
- Every `/v1` call needs `Authorization: Bearer <token>`. A missing or wrong token gets `401`.
- Request and response bodies are JSON (`application/json`) except image load (a tar) and the exec
  websocket.
- Field names are camelCase to match the Amaterasu API's models.

## Errors

Every error has the same body:

```json
{"error": {"code": "policy_violation", "message": "Compose file breaks the agent's policy", "details": ["service web: privileged is not allowed"]}}
```

| HTTP | `code` | When |
| ---- | ------ | ---- |
| 400 | `bad_request` | Malformed JSON, missing field, invalid project id, path or service name |
| 401 | `unauthorized` | No or wrong bearer token |
| 404 | `not_found` | Unknown project (on calls other than `DELETE`), service or route |
| 409 | `images_missing` | `details` lists the image references not on this host |
| 409 | `conflict` | The project name belongs to Compose containers the agent did not create |
| 409 | `subnet_in_use` | Since 0.3.0. A fixed `ipam` subnet of the lab is already used by another network on this host; `details` names it. A lab with a fixed subnet runs one copy per host |
| 413 | `too_large` | A JSON body over `AGENT_MAX_JSON_MB` (default 64) |
| 422 | `policy_violation` | The compose file breaks the [policy](#compose-policy); `details` lists each problem |
| 422 | `invalid_compose` | Not YAML, or `docker compose config` rejects it; `details` has its output |
| 429 | `busy` | A copy's [check](#post-v1labsprojectcheck) slots and queue are full, or an [accounts](#post-v1labsprojectaccounts) call waited too long |
| 502 | `checker_error` | A lab's checker failed instead of giving a verdict |
| 502 | `docker_error` | A docker command failed; `details` has the last lines of its output |
| 503 | `docker_unavailable` | The docker CLI could not be started (not installed, or not executable) |
| 504 | `timeout` | A docker command ran past its timeout and was killed. Safe to retry |
| 507 | `disk_low` | Since 0.3.0. A new copy, with less free disk than `AGENT_MIN_FREE_DISK` (see [disk](#disk)) |

Calls on one project are serialized: a second call waits for the first rather than failing. Checks and
account calls are the exception: they run alongside other calls, a few at a time per copy. Every lab
call is safe to repeat: `up` on a running copy changes nothing, `down` on a copy that is gone answers
`200` with `"removed": false`.

## Health and host

### `GET /healthz`

No auth; for the container health check. `200 {"status": "ok"}`.

### `GET /v1/health`

```json
{
  "status": "ok",
  "agent": {"version": "0.1.0", "revision": "abc1234"},
  "docker": {"version": "29.9.2", "apiVersion": "1.56", "os": "Debian GNU/Linux 13 (trixie)", "kernel": "6.12.48+deb13-amd64", "hostname": "lab-1"},
  "compose": {"version": "5.7.1"},
  "tls": {"fingerprintSha256": "AB:CD:..."},
  "bastion": {"address": "192.168.20.11", "bindAddress": "192.168.20.11", "ports": "22000-22999"},
  "isolation": {"enabled": true, "enforced": true, "rules": ["INPUT -i amlab+ -m conntrack --ctstate NEW -j DROP", "…"], "problems": []},
  "managedProjects": 3,
  "disk": {"path": "/var/lib/amaterasu-agent", "totalBytes": 502400000000, "availableBytes": 430800000000,
           "minFreeBytes": 2147483648, "low": false}
}
```

`status` is `"ok"`, or `"degraded"` with `problems: [...]` when the Docker daemon does not answer.
Health is cheap: `docker info`, `docker version` and `docker compose version` at once, nothing per copy
(`managedProjects` counts copy directories), so it answers in time on a busy host. Since 0.3.0, `disk` is
the filesystem holding `AGENT_DATA_DIR` ([disk](#disk)); below the floor `low` is true and `warnings`
says so, but `status` stays `"ok"`: the copies already there keep running, only new ones are refused.
`bastion` is `null` when `AGENT_PLAYER_ADDRESS` is not set; `address` is what the app shows players
(`AGENT_ADVERTISED_ADDRESS` when set), `bindAddress` where ports are published. `isolation` is the
[host rules](#isolation): `enforced` false with `problems` when `iptables` failed (no `NET_ADMIN`, say).

### `GET /v1/stats`

The host's resources, in the units of the Amaterasu API's `RemoteServerStats` (what the SSH stats script
and the Proxmox node check report), plus exact byte counts:

```json
{
  "hostname": "lab-1", "osName": "Debian GNU/Linux", "osVersion": "13",
  "cpu": 8, "cpuUsagePercent": 12.5,
  "totalRam": 31.2, "availableRam": 27.9, "usedRam": 3.3,
  "totalDiskSpace": 467.9, "availableDiskSpace": 401.2, "usedDiskSpace": 66.7,
  "minFreeDiskSpace": 2.0, "diskLow": false,
  "uptime": 86400,
  "bytes": {"totalRam": 33500000000, "availableRam": 29900000000, "totalDisk": 502400000000, "availableDisk": 430800000000,
            "minFreeDisk": 2147483648}
}
```

- RAM and disk are GiB (bytes / 1024³) with one decimal. RAM is `MemTotal`/`MemAvailable` of the host;
  disk is the filesystem holding `AGENT_DATA_DIR` (set it to a path on the disk Docker uses).
- `cpu` is the host's CPU count; `cpuUsagePercent` is measured over one second; `uptime` is seconds.

### `GET /v1/stats/containers`

Since 0.2.0. Every container on the host, the agent's or not, with what it uses now: `docker inspect` for
all of them and `docker stats --no-stream` for the running ones. Cheap enough to call every few seconds
(about two seconds, the time `docker stats` samples).

```json
{"containers": [
  {"id": "9d2e…", "name": "3f6c…-web-1", "project": "3f6c…", "service": "web", "managed": true, "tracker": "3f6c…",
   "image": "nginx:1.27-alpine", "state": "running", "health": null, "startedAt": "2026-12-07T19:00:01Z",
   "ipAddresses": ["10.200.3.2"], "networks": ["3f6c…_default"],
   "limits": {"memory": 536870912, "memorySwap": 536870912, "pids": 256, "cpus": 1.0},
   "usage": {"cpuPercent": 12.5, "memoryBytes": 67108864, "memoryLimitBytes": 536870912, "memoryPercent": 12.5,
             "netRxBytes": 1200, "netTxBytes": 3000000, "blockReadBytes": 0, "blockWriteBytes": 4096, "pids": 3}}
]}
```

- `project` is the Compose project label, `tracker` the copy (`amaterasu.tracker`) and `managed` whether the
  agent made it; a container that is not a lab copy's has `managed: false` and usually no `tracker`.
- `usage` is `null` unless `state` is `running`. `cpuPercent` is of one CPU, as `docker stats` gives it
  (200 is two CPUs busy). Memory is what the container uses without page cache; `memoryLimitBytes` is its
  limit, or the host's memory when it has none. Network and block I/O are totals since it started. Sizes
  are bytes, read back from `docker stats`' rounded figures.
- `limits` as in [the copy's status](#get-v1labsproject).

## Images

### `GET /v1/images`

```json
{"images": [{"id": "sha256:…", "repoTags": ["nginx:1.27-alpine"], "size": 52300000, "created": "2026-10-01T12:00:00Z",
             "labels": {}}]}
```

`size` is bytes. Untagged images are listed with `repoTags: []`. `labels` holds the image's `amaterasu.*` labels
(`{}` when it has none), so builder bases (see Builds) can be told apart.

### `POST /v1/images/check`

Which of these references are on the host. References are resolved as Docker does (`nginx` is
`nginx:latest`).

```json
{"images": ["nginx:1.27-alpine", "ghcr.io/acme/target:2"]}
```

```json
{"present": {"nginx:1.27-alpine": "sha256:…"}, "missing": ["ghcr.io/acme/target:2"]}
```

### `POST /v1/images/load`

Body: the output of `docker save` (`Content-Type: application/x-tar`, optionally gzip-compressed),
streamed into `docker load`. Times out after `AGENT_LOAD_TIMEOUT` (default 1800 s).

```json
{"loaded": ["nginx:1.27-alpine"]}
```

## Builds

Lab authors make an image in the app from a **builder base** plus their own files and setup script. The host stays
offline: a build uses only images already on it, and its `RUN` steps have no network.

A builder base is any loaded image labelled `amaterasu.base` (a short id). These labels describe it to authors:

| Label | Example |
| ----- | ------- |
| `amaterasu.base` | `linux` |
| `amaterasu.base.name` | `Linux box` |
| `amaterasu.base.description` | `Players SSH in as player` |
| `amaterasu.base.role` | `bastion` (players log in here) or `service` |
| `amaterasu.base.files` | `/home/player` (where an author's files usually go) |
| `amaterasu.base.port` | `80` (the port it serves on the lab network, if any) |
| `amaterasu.base.accounts` | `true` (has `amaterasu-account`, so each player can get their own login) |

### `POST /v1/images/build?base=<ref>&tag=amaterasu-built/<name>:<version>`

Body: a tar (`Content-Type: application/x-tar`, optionally gzip-compressed) of the build context, at most
`AGENT_BUILD_MAX_MB` (default 1024) unpacked. Only these entries are accepted; links, devices and paths outside the
context are refused:

- `root/…`: files laid over the image's `/` (`root/var/www/html/index.php` becomes `/var/www/html/index.php`).
- `setup.sh` (optional): runs once as root during the build, with no network. A `#!` line picks the shell; else `sh`.
- `amaterasu-build.json` (optional): `{"files": [{"path": "/var/www/html/index.php", "owner": "www-data",
  "group": "www-data", "mode": "0640"}]}`. Owners and modes are applied before `setup.sh` (which may change them);
  `group` defaults to `owner`, `owner` to `root`, and `mode` to the file's mode in the tar (setuid bits only through
  `mode`).

The agent writes the Dockerfile itself (`FROM <base>`, `COPY root/ /`, one `RUN`), labels the result
`amaterasu.built-from`, and tags it. One build runs at a time (409 `conflict` while another is running); it times out
after `AGENT_BUILD_TIMEOUT` (default 900 s).

```json
{"image": "amaterasu-built/kestrel-web:3", "id": "sha256:…", "size": 412000000, "base": "amaterasu-labs/base-web:1.0",
 "baseLabels": {"amaterasu.base": "web"}, "log": ["#5 [3/3] RUN sh /tmp/.amaterasu/build.sh", "…"]}
```

A failing build is 422 `build_failed` with the last 200 lines of the build log in `details`. A base that isn't on the
host is 404; an image without `amaterasu.base` is 422 `policy_violation`.

### `DELETE /v1/images?ref=amaterasu-built/<name>:<version>`

Removes a built image. Only `amaterasu-built/…` tags; one that a container still uses is kept (409 `conflict`).

```json
{"removed": "amaterasu-built/kestrel-web:2"}
```

## Compose validation

### `POST /v1/compose/validate`

Checks a compose file the way `PUT /v1/labs/{project}` would, without creating anything: the policy,
`docker compose config`, and whether its images are on this host. Used for a lab's readiness check.

```json
{"compose": "services:\n  web:\n    image: nginx:1.27-alpine\n"}
```

```json
{"valid": true, "errors": [], "warnings": ["service web: ports dropped; only the agent publishes ports"],
 "images": ["nginx:1.27-alpine"], "missingImages": [],
 "limits": {"web": {"memory": 536870912, "memorySwap": 536870912, "pids": 256, "cpus": 1.0}}}
```

`limits` is each service's [resource limits](#resource-limits) after defaults (bytes, processes, CPUs).

`valid` is false when the policy or `docker compose config` rejects the file; missing images are
reported but do not make it invalid (they can be loaded later). Always `200` for a well-formed request.

## Labs

A lab copy is one Compose project. `{project}` is the copy's id (the Amaterasu lab tracker id):
`^[a-z0-9][a-z0-9_-]{0,62}$`. The agent keeps each copy in `AGENT_DATA_DIR/labs/{project}/`:

```
compose.yaml   the file as submitted
run.yaml       the rewritten file the agent runs
meta.json      created time, bastion service and port
files/         bind-mount sources and extra files
```

### `GET /v1/labs`

Every project the agent manages, from its state directory and from containers labelled
`amaterasu.managed=true` (so a copy whose directory was lost still shows and can be removed).

```json
{"labs": [{"project": "3f6c…", "state": "running", "services": 3, "running": 3, "createdAt": "2026-12-07T19:00:00Z", "bastion": null}]}
```

### `PUT /v1/labs/{project}`

Creates or replaces a copy's files. Does not start anything; call `up` next.

```json
{
  "compose": "services:\n  web:\n    image: nginx:1.27-alpine\n    volumes:\n      - ./site:/usr/share/nginx/html:ro\n",
  "files": [{"path": "site/index.html", "content": "PGgxPkhpPC9oMT4=", "mode": "0644"}],
  "bastion": {"user": "team-red", "password": "…"},
  "segments": [{"network": "corp", "vni": 20001, "peers": ["192.168.10.11"]}]
}
```

- `compose` (required): the lab's compose file as written by its author.
- `files` (optional): extra files, `content` base64, `path` relative to the compose file's directory (the
  namespace of its relative bind mounts, see [rewrite](#what-the-agent-changes)). No `..`, no absolute
  paths. `mode` defaults to `0644`.
- `bastion` (optional): per-copy credentials for the bastion service, see [bastion](#bastion-contract).
- A new copy is refused with `507 disk_low` below the [disk floor](#disk), and with `409 subnet_in_use`
  when a fixed `ipam` subnet overlaps a network another copy (or anything else) has on this host; nothing
  is made then.
- `segments` (optional): networks of this copy to stretch to Proxmox hosts over VXLAN, see
  [shared segments](#shared-segments).

`200` with the same body as `GET /v1/labs/{project}` plus `warnings` and `limits` (per service, as in
[validate](#post-v1composevalidate)). Replacing a running copy rewrites
its files only; the running containers change at the next `up`. Images are not checked here.

### `POST /v1/labs/{project}/up`

Starts the copy to match its files: `docker compose up -d --pull never --remove-orphans`. Containers whose
configuration changed are recreated, which resets their writable layer: use `start` to bring back a
paused copy as it was. Before it runs,
every image is checked; any missing gives `409 images_missing` and nothing starts. Waits until every
container has been started (not for health checks), up to `AGENT_UP_TIMEOUT` (default 300 s).
`200` with the copy's status.

### `POST /v1/labs/{project}/stop`

Pauses: `docker compose stop`. Containers, volumes and files stay. `200` with status.

### `POST /v1/labs/{project}/start`

Resumes a paused copy without recreating anything: `docker compose up -d --no-recreate --pull never`
(so a container removed by hand comes back too). `200` with status. The Amaterasu API resumes with this
and never with `PUT` + `up`, so a lab file edited since, or a newer agent's rewrite, does not wipe what
players left in a paused copy; a failed `start` leaves the copy as it is.

### `DELETE /v1/labs/{project}`

Removes the copy: containers, its networks and volumes (`down -v --remove-orphans`), then its directory.
Also removes leftover containers, networks and volumes labelled with the project when the directory is
gone. `200 {"project": "…", "removed": true}`; `"removed": false` when there was nothing to remove.

### `GET /v1/labs/{project}`

Status. `404` when the agent knows nothing of the project.

```json
{
  "project": "3f6c…",
  "state": "running",
  "dir": "/var/lib/amaterasu-agent/labs/3f6c…",
  "filesDir": "/var/lib/amaterasu-agent/labs/3f6c…/files",
  "services": [
    {"name": "3f6c…-web-1", "id": "9d2e…", "state": "running", "service": "web", "image": "nginx:1.27-alpine",
     "ports": ["80/tcp"], "volumes": [{"hostVolume": "/var/lib/amaterasu-agent/labs/3f6c…/files/site", "containerVolume": "/usr/share/nginx/html"}],
     "ipAddresses": ["10.200.3.2"], "networks": ["3f6c…_default"], "health": null,
     "limits": {"memory": 536870912, "memorySwap": 536870912, "pids": 256, "cpus": 1.0}}
  ],
  "bastion": {"service": "bastion", "address": "192.168.20.11", "port": 22004, "labSubnets": ["10.200.3.0/24"]},
  "segments": [{"network": "corp", "vni": 20001, "peers": ["192.168.10.11"], "device": "amvx3f0c1d2e4a", "bridge": "amlab9b1e0c55d2", "up": true}],
  "createdAt": "2026-12-07T19:00:00Z"
}
```

`bastion.labSubnets` are the lab networks the bastion's container joins (not the access network), once it runs.

- `services` has the shape of the Amaterasu API's `DockerServiceInfo` (`name`, `state`, `service`,
  `image`, `ports`, `volumes`, `ipAddresses`, `networks`), plus `health` (`healthy`, `unhealthy`,
  `starting` or `null`) and `id`, the full container id; a new id means the container was recreated
  (accounts made in it are gone). `limits` is what the container really runs with, from `docker inspect`
  (`memory`/`memorySwap` in bytes, `pids`, `cpus`; `null` for unlimited).
- `state`: `created` (files only, never started), `running` (all running), `partial` (some running),
  `stopped` (containers exist, none running), `missing` (files but no containers after a start).

### `GET /v1/labs/{project}/stats`

Since 0.2.0. The copy's containers as in [`GET /v1/stats/containers`](#get-v1statscontainers):
`{"project": "3f6c…", "containers": [...]}`. `404` when the agent knows nothing of the project.

### `GET /v1/labs/{project}/logs?service=web&tail=200`

`service` omitted or `all` for every service; `tail` defaults to 1000, at most 10000.
`200 {"logs": "…"}` (no colours, prefixed with the service name as `docker compose logs` does).

### `POST /v1/labs/{project}/restart`

```json
{"services": ["web"]}
```

An empty list restarts every service. `200` with status.

### `PUT /v1/labs/{project}/files`

Writes files into a copy, for example a config a team changed, and optionally restarts services.

```json
{"files": [{"path": "site/index.html", "content": "…"}], "restart": ["web"]}
```

`path` is relative to `filesDir`, or absolute inside it (as a status `hostVolume` reports it). The agent
refuses to write through symlinks. `200` with status.

### `GET /v1/labs/{project}/compose`

The copy's files: `compose` as submitted and `run` as the agent runs it, with the bastion password
replaced by `********`. `404` before the first `PUT`.

```json
{"compose": "services:\n  web: …", "run": "services:\n  web: …"}
```

### `GET /v1/labs/{project}/exec?service=web&cmd=/bin/sh&user=` (websocket)

A terminal into the first running container of `service`, via `docker exec -it` on a pseudo-terminal.
The token goes in the `Authorization` header, or, for browsers that cannot set headers, as the
websocket subprotocol `bearer.<token>` (`Sec-WebSocket-Protocol`).

- Server to client: binary frames with terminal output.
- Client to server: binary or text frames with keystrokes, except a text frame that is a JSON object
  with a `type`: `{"type": "resize", "cols": 120, "rows": 40}`. A resize is passed on again a second
  later, since one sent right after connecting can arrive before the CLI listens for it.
- `cmd` defaults to `/bin/sh`; it is split on spaces, not run through a shell.
- The socket closes with code 1000 when the process exits; before that a text frame
  `{"type": "exit", "code": 0}` is sent. A missing service or container closes with 4404, a failed exec
  with 4500.
- Input never blocks the agent (since 0.3.0). What the terminal has not taken yet waits in a buffer;
  past 64 KiB the agent stops reading the socket until it drains, and a terminal that takes no input for
  30 s, or more than 1 MiB waiting, is closed with 4408 and the reason "The terminal stopped taking
  input". Output is read from the terminal only as fast as the client takes it. Frames over 1 MiB are refused.

### `POST /v1/labs/{project}/check`

Runs the lab's checker for a code or check question in the copy's runner container (see
[runner contract](#runner-contract)), so a player's code never runs on the Amaterasu server.

```json
{"checkId": "get-hero", "code": "import requests\n…", "player": "ana", "team": "Red", "timeoutSeconds": 30}
```

- `checkId` (required): `^[a-z0-9][a-z0-9-]{0,63}$`.
- `code` (optional): the player's code, at most 64 KiB of UTF-8, sent on the checker's stdin. Left out for a
  check question; stdin is then empty.
- `player`, `team` (optional): at most 128 printable characters each; `team` empty without a team.
- `timeoutSeconds` (optional): the checker's wall-clock limit, 1-60, default 20; larger values are cut to 60.

The agent finds the copy's running container of the service labelled `amaterasu.runner: "true"` and runs,
as root, `docker exec -i -u 0 -e AMATERASU_PLAYER -e AMATERASU_TEAM -e AMATERASU_RUN_ID <container> sh -c …
/usr/local/bin/amaterasu-check <checkId>`, where `AMATERASU_RUN_ID` is 32 random hex digits per run. The `sh`
wrapper kills the checker with `timeout -s KILL` at the limit when the image has `timeout`; the agent stops
waiting 5 s later either way.

`200 {"pass": false, "message": "No GET to /heroes/1", "output": "…", "durationMs": 812}`: the checker's verdict
from the last non-empty line of its stdout, with `message` cut to 2000 characters and `output` to 8 KiB. A
failing verdict is still a `200`.

| Status | Code | When |
| ------ | ---- | ---- |
| `400` | `bad_request` | Bad `checkId`, oversized `code`, bad `player`/`team`/`timeoutSeconds` |
| `404` | `not_found` | No such copy, or no running runner container in it |
| `429` | `busy` | Every check slot of the copy is taken and the queue is full, or no slot freed up within the timeout |
| `502` | `checker_error` | The checker exited non-zero (stderr's tail in `details`), its last line is not a JSON object with a boolean `pass`, or it printed more than 256 KiB (killed) |
| `504` | `timeout` | The checker ran past `timeoutSeconds` |

Concurrency: up to 4 checks run at once in one copy and up to 8 more wait for a slot (each at most its own
timeout); checks do not take the copy's lock, so they never wait behind a start or stop. A check that runs while
its copy is being stopped fails with `502` or `404`.

### `POST /v1/labs/{project}/accounts`

Makes, locks, unlocks or removes one player's login in every running service of the copy labelled
`amaterasu.accounts: "true"` (see [accounts contract](#accounts-contract)), so players sharing a copy each get
their own account.

```json
{"action": "add", "username": "p-ana", "password": "…", "group": "team"}
```

- `action` (required): `add`, `lock`, `unlock`, `remove` or `kill`.
- `username` (required): `^[a-z_][a-z0-9_-]{0,31}$`, not `root`.
- `password`: required for `add` (1-256 characters, no control characters) and refused for the other
  actions. It reaches the script on stdin only: never in arguments, the environment, logs or the response.
- `group` (optional, `add` only, same pattern as `username`, not `root`): a group the account also joins,
  such as a team's shared folder group. Refused for the other actions.

In each labelled container, in parallel, the agent runs `docker exec -i -u 0 <container>
/usr/local/bin/amaterasu-account <action> <username> [--group <group>]`, with `<password>\n` on stdin for
`add` and empty stdin otherwise, for at most 30 s.

`200`, also when the script failed in some service:

```json
{"action": "add", "username": "p-ana", "ok": true,
 "services": [{"service": "bastion", "ok": true, "exitCode": 0, "output": "added p-ana"}]}
```

- `ok` is true when every service's script exited 0.
- `output` is the last 20 lines (at most 4 KiB) of the script's stdout and stderr. A script that ran past
  30 s is killed: `"ok": false, "exitCode": null, "output": "timed out"`.

| Status | Code | When |
| ------ | ---- | ---- |
| `400` | `bad_request` | Bad `action`, `username`, `group` or `password`, or a `password`/`group` with an action that takes none |
| `404` | `not_found` | No such copy, or no running `amaterasu.accounts` container in it |
| `429` | `busy` | No slot freed up within 90 s, or 256 calls are already waiting in the copy |

At most 4 account calls run at once in a copy; the others wait their turn in order (since 0.3.0; before,
more than 16 waiting were refused), so a burst of players joining a shared copy is served, not refused.
Like checks, account calls do not take the copy's lock.

### `GET /v1/labs/{project}/sessions`

Counts open SSH sessions in the copy's login containers: the running services labelled
`amaterasu.bastion: "true"` or `amaterasu.accounts: "true"`. Amaterasu asks before it pauses an idle copy, so
a player working over their own SSH client is not paused mid-work.

In each such container, in parallel, the agent runs `docker exec -u 0 <container> cat /proc/net/tcp
/proc/net/tcp6` for at most 10 s and counts connections to local port 22 in state `ESTABLISHED`. No extra
tools or capabilities are needed in the image beyond `cat`.

`200`:

```json
{"sessions": 1, "services": [{"service": "bastion", "ok": true, "sessions": 1}]}
```

- A container whose read failed or timed out has `"ok": false, "sessions": 0`.
- A copy without login containers gives `{"sessions": 0, "services": []}`.

| Status | Code | When |
| ------ | ---- | ---- |
| `400` | `bad_request` | Bad project id |
| `404` | `not_found` | No such copy |

Like checks, it does not take the copy's lock.

## What the agent changes

`run.yaml` is the submitted file with these changes, applied before the policy check:

- `ports` are dropped from every service; only the bastion port the agent assigns is published.
- `container_name` is dropped, and `name` on volumes and networks, so copies don't collide.
- Bind-mount sources move into `files/`: `./x` and `x` to `files/x`, `/abs/path` to `files/_root/abs/path`,
  `~/x` to `files/_home/x`; `..` segments are dropped. A missing source is created as an empty file when
  its last segment has an extension, else as a directory (as the SSH path does today).
- Every service gets `pull_policy: never` and the labels `amaterasu.managed=true` and
  `amaterasu.tracker=<project>`; so do networks and volumes. `amaterasu.runner` and `amaterasu.accounts`
  are normalised to `"true"` when set to any spelling of true.
- Every network is made `internal: true` (no route out of the host), including `default` when a service
  uses it (unless `AGENT_ISOLATE_NETWORKS=false`).
- Every network's host bridge is named `amlab` and ten hex digits of a hash of project and network
  (`com.docker.network.bridge.name`), so the [host rules](#isolation) match every copy.
- The bastion service gets its port, its credentials and the access network (below).
- Every service gets the default [resource limits](#resource-limits) it does not set itself.
- Since 0.3.0, every service's logs rotate: one without `logging` gets the `json-file` driver with
  `max-size: 10m` and `max-file: 3`; one with `json-file` or `local` and no size gets those two options.
  Other drivers are left as written. With `AGENT_CONTAINER_DISK`, every service gets `storage_opt.size`
  ([disk](#disk)).

## Disk

Since 0.3.0. A player with a shell can write until the host's disk is full, which breaks every copy on
it. What the agent enforces on any host:

- New copies are refused (`507 disk_low`) while the filesystem holding `AGENT_DATA_DIR` has less free
  than `AGENT_MIN_FREE_DISK` (default `2g`, `0` for no floor). Resuming, stopping and removing copies still
  work. Health and stats report it, so the Amaterasu API shows it on the server.
- Container logs rotate (see [what the agent changes](#what-the-agent-changes)).

What needs the host set up for it, and is therefore off by default:

- A size limit on each container's writable layer: set `AGENT_CONTAINER_DISK` (for example `4g`) and the
  agent adds `storage_opt: {size: …}` to every service. Docker supports this only with `overlay2` on
  `xfs` mounted with `pquota` (or the `btrfs`/`zfs` drivers); elsewhere every `up` fails, so set it only
  on such hosts. See the [README](README.md#disk-space).
- Named volumes and the copy's `files/` have no per-copy limit; they share the filesystem of Docker's data
  root and `AGENT_DATA_DIR`. Put those on their own filesystem (or project quotas) to keep a full disk
  away from the host itself.
- Report the disk Docker uses: keep `AGENT_DATA_DIR` on the same filesystem as Docker's data root, since
  that is the one the floor and the stats measure.

## Resource limits

Every lab container gets a memory, process and CPU limit, so one player's fork bomb or memory hog stays
inside its own container and cannot starve the host or the other copies.

| Limit | Default | Maximum | Compose keys |
| ----- | ------- | ------- | ------------ |
| Memory | `AGENT_DEFAULT_MEM` `512m` | `AGENT_MAX_MEM` `4g` | `mem_limit`, `deploy.resources.limits.memory`, `memswap_limit` |
| Processes | `AGENT_DEFAULT_PIDS` `256` | `AGENT_MAX_PIDS` `4096` | `pids_limit`, `deploy.resources.limits.pids` |
| CPUs | `AGENT_DEFAULT_CPUS` `1.0` | `AGENT_MAX_CPUS` `4` | `cpus`, `deploy.resources.limits.cpus`, `cpu_quota`/`cpu_period` |

- A service that sets none of a limit's keys gets the default. `memswap_limit` defaults to the memory
  limit: no swap on top.
- A lab may set its own, up to the maximum. A value over the maximum, or an unlimited one (`-1`, `0`), is
  a [policy violation](#compose-policy) and the file is refused; nothing is cut down quietly.
- A service with `deploy.resources.limits` gets its defaults there instead of in the short keys, since
  Compose refuses the two when they differ. One with `cpu_quota` or `cpu_period` keeps them and gets no
  `cpus` (Docker refuses both); `cpu_period` alone gets a `cpu_quota` of the default CPUs.
- Defaults over their maximum stop the agent at start.

## Compose policy

Defence in depth: the Amaterasu API only sends compose files that admins wrote, but the agent holds the
host's Docker socket, so it refuses anything that would give a container the host. Each problem is
listed in `details`; the file is refused as a whole.

| Refused | Why |
| ------- | --- |
| `privileged: true` | Full host access |
| `network_mode`, `pid`, `ipc`, `uts`, `userns_mode`, `cgroup` set to `host` or `container:…` | Shares a host or foreign namespace (`network_mode: service:x` and `none` are fine) |
| `devices`, `device_cgroup_rules` | Host devices |
| `cap_add` beyond the allowlist | Default allowlist: Docker's default capabilities plus `NET_ADMIN` and `SYS_PTRACE` (namespaced). Extend with `AGENT_CAP_ALLOWLIST` |
| `security_opt` with `unconfined` or `label:disable`/`label=disable` | Drops seccomp, AppArmor or SELinux |
| `cgroup_parent`, `runtime` other than `runc` | Escapes resource accounting or sandboxing |
| A bind mount whose rewritten source is outside the copy's `files/` | Host files |
| Any mount of `docker.sock` (or `/var/run/docker*`, `/run/docker*`, `/run/containerd*`) | Host root via the Docker API |
| `type: npipe`, `type: cluster`, `type: image` mounts | Not supported |
| `volumes_from` a `container:…` | Another project's data |
| `external_links`, `extends` with `file`, top-level `include` | Reaches outside the project |
| `build` | Offline hosts never build; use a loaded image |
| `env_file`, `secrets`/`configs` with `file` or `environment` outside `files/` | Reads files on the host (the agent's token among them) |
| Volumes with a `driver` other than `local` or with `driver_opts` | `local` with `o: bind` mounts any host path |
| Networks with a `driver` other than `bridge`, with `driver_opts`, or `external` (volumes too) | `macvlan`/`ipvlan` put containers on the host's networks |
| `ipam` subnets that overlap `AGENT_RESERVED_SUBNETS` (default `192.168.10.0/24,192.168.20.0/24`) | The event's management and player networks |
| `labels` that set `amaterasu.managed` or `amaterasu.tracker` | Reserved for the agent |
| A service without `image` | Nothing to run |
| A [resource limit](#resource-limits) over `AGENT_MAX_MEM`, `AGENT_MAX_PIDS` or `AGENT_MAX_CPUS`, or unlimited | One copy could starve the host |

Not refused, worth knowing: `cap_add` within the allowlist, `sysctls` (Docker only allows namespaced
ones), `tmpfs`, named volumes, fixed `ipam` subnets outside the reserved ranges (two copies of a lab with a
fixed subnet cannot run on one host).

## Runner contract

- A lab with code or check questions labels exactly one service `amaterasu.runner: "true"`; the policy refuses
  more than one. The rewrite keeps the label (normalised to `"true"`).
- Its image has `/bin/sh` and an executable `/usr/local/bin/amaterasu-check`, called as
  `amaterasu-check <check-id>` with the player's code (if any) on stdin and `AMATERASU_PLAYER`, `AMATERASU_TEAM`
  and `AMATERASU_RUN_ID` in the environment.
- The checker runs the player's code as an unprivileged user in a fresh temporary directory with its own
  time, CPU, memory and process limits, and judges what it did.
- The last line of stdout is `{"pass": true|false, "message": "…", "output": "…"}` with exit code 0 for both
  verdicts; an unknown check id is `{"pass": false, "message": "Unknown check"}`. A non-zero exit or no JSON is
  an error, not a verdict.

## Accounts contract

- Every service a player logs in to (the bastion, and any inner host they SSH to) is labelled
  `amaterasu.accounts: "true"`. Any number of services may carry it.
- Its image has an executable `/usr/local/bin/amaterasu-account`, run as root with one of:
  - `add <user> [--group <group>]`, the password on the first line of stdin: creates the user with a
    private home, or on an existing user resets the password and unlocks it; joins `<group>` when given.
  - `lock <user>`: the user can no longer log in, and their sessions end.
  - `unlock <user>`: undoes `lock`.
  - `remove <user>`: ends their sessions and deletes the user and their home.
  - `kill <user>`: ends their sessions and processes.
- Every subcommand is safe to repeat: `remove`, `lock` and `kill` of a user that does not exist succeed;
  `unlock` of one fails (`add` makes it). Exit code 0 is success; anything else is a failure reported in
  `output`.
- The Amaterasu API sends `add` (also to unlock, since it resets the same password), `lock` and `remove`.
- The script never prints the password.

## Bastion contract

- A lab's entry service is labelled `amaterasu.bastion: "true"` and runs sshd on container port 22.
  At most one service per lab may carry it.
- When `AGENT_PLAYER_ADDRESS` (the host's player-network address) is set, the agent publishes **only**
  that service's port 22, on that address, on a free port from `AGENT_BASTION_PORTS` (default
  `22000-22999`). The port is chosen at `PUT`, kept in `meta.json` across `stop`/`start` and replaces,
  and freed at `DELETE`. Status reports it as `bastion: {service, address, port, labSubnets}`, with
  `AGENT_ADVERTISED_ADDRESS` as the address when players reach the host by another one than it binds
  (NAT, a relay, or a mock that binds `0.0.0.0`).
- Without `AGENT_PLAYER_ADDRESS` the label is ignored for publishing (status `bastion: null`).
- Per-copy credentials from `PUT`'s `bastion` arrive in the bastion service as the environment variables
  `AMATERASU_USER` and `AMATERASU_PASSWORD`; the image's entrypoint creates that user. Status never
  returns the password. The Amaterasu API makes one password per copy (as for a Proxmox copy's
  cloud-init login), keeps it encrypted, sends the same one when a paused copy resumes and a new one
  after a teardown. The user is the service's own `AMATERASU_USER` from the lab's file, else `player`.
- Lab networks are `internal: true`. The bastion is also attached to an access network,
  `amaterasu_access`, a bridge with `com.docker.network.bridge.enable_ip_masquerade: "false"`: published
  connections reach it, but its packets to other networks leave with an unroutable source address.
- The app's browser terminal on a bastion runs `su - <user>` through the exec websocket, so players get
  the same login as over SSH; admins and facilitators get `/bin/sh` in any service.

## Isolation

A container can always open connections to the host's own addresses: the gateway of each of its
bridges, and through it every address the host has (the agent's port, sshd, other copies' bastion
ports). Masquerading off does not change that, since nothing is routed. So, with `AGENT_HOST_FIREWALL`
(on by default; the agent needs `NET_ADMIN`, see the example compose file), the agent inserts two rules
at start and before every `up`, once each:

```bash
# Lab bridges open no connections to the host itself
iptables -I INPUT 1 -i amlab+ -m conntrack --ctstate NEW -j DROP
# ...nor out of the lab bridges (only with AGENT_ISOLATE_NETWORKS, the default)
iptables -I DOCKER-USER 1 -i amlab+ ! -o amlab+ -m conntrack --ctstate NEW -j DROP
```

Replies to connections players open to a published bastion port are not `NEW`, and traffic between
containers on one lab network stays on its bridge, so labs work as before. The rules match the bridge
name prefix, so they cover copies made later without changes and need no cleanup; they are not removed
when the agent stops. `GET /v1/health` reports them under `isolation`, and the Amaterasu API shows a
warning on the server when they could not be added.

What the agent does not do, and the host firewall in `ops/docker-host` (`amaterasu-firewall.service`)
does: keep the agent's port to the management interface and the bastion ports to the player interface,
since Linux accepts a packet for any of its addresses on any interface; and drop new connections out of
`docker0` and every other Docker bridge, including networks the agent did not create. IPv6 is not
covered by either: lab networks have no IPv6.

## Shared segments

A mixed lab runs part of its machines here and part as VMs on a Proxmox host. Each network they share
is a *segment*: a VXLAN network the Amaterasu API creates on the Proxmox side (an SDN VXLAN zone and
vnet with that VNI and this host among its peers) and names in `PUT`'s `segments`. The agent then adds
a VXLAN port to the copy's bridge for that network, so containers and VMs are on one layer-2 network.

- `network` must be one of the compose file's networks and have a fixed `ipam` subnet, the one the
  VMs are addressed in. Docker gives the host the subnet's gateway address on the bridge (the first
  address unless `ipam` sets `gateway`); keep it clear of the VMs' addresses. The host rules still
  drop new connections from the segment to the host, and the network stays `internal`.
- `vni`: 1-16777215, used by one copy at a time on this host (`409` otherwise).
- `peers`: the Proxmox hosts' management addresses; each must be in `AGENT_VXLAN_PEERS`, or `400`.
  Without `AGENT_VXLAN_PEERS` the host takes no segments.
- The port is `amvx` and ten hex digits, VXLAN on UDP `AGENT_VXLAN_PORT` (4789) from
  `AGENT_VXLAN_LOCAL` (default `AGENT_LISTEN`), with learning off and one all-zero FDB entry per peer,
  as Proxmox SDN builds it. The segment's network gets MTU 1450, as Proxmox gives the vnet.
- `up` and `start` add or repair the ports after Compose has made the bridges (`502` if one cannot be
  added; the containers stay up, and the Amaterasu API leaves a copy it resumed as it is). `DELETE`, and a `PUT` that drops a segment, remove them.
- With `AGENT_HOST_FIREWALL` the agent also lets UDP 4789 in from each peer, to its own address, ahead of
  ufw's chains. firewalld filters in its own table: `setup-host.sh --vxlan-peers` opens it there (and in ufw).

## Host requirements

- Linux (Ubuntu, Debian, Fedora, RHEL-like or Alpine) with Docker Engine and the Compose plugin; images preloaded.
- `/etc/docker/daemon.json` must keep Docker's networks clear of the event's management and player
  networks (192.168.10.0/24 and 192.168.20.0/24), for example:

  ```json
  {"default-address-pools": [{"base": "10.200.0.0/16", "size": 24}]}
  ```

  then `systemctl restart docker`. Each lab network takes one /24, so this allows 256 networks.
- The agent container needs `/var/run/docker.sock` and `AGENT_DATA_DIR` mounted at the same path on the
  host and in the container (bind sources are host paths the daemon resolves). See `README.md`.

## Configuration

| Variable | Default | |
| -------- | ------- | - |
| `AGENT_LISTEN` | `0.0.0.0` | Address to listen on; set the host's management IP |
| `AGENT_PORT` | `8443` | |
| `AGENT_DATA_DIR` | `/var/lib/amaterasu-agent` | Lab copies; same path on host and container |
| `AGENT_CONFIG_DIR` | `/config` | Certificate, key and generated token |
| `AGENT_TOKEN` / `AGENT_TOKEN_FILE` | | The bearer token, or a file holding it. Neither: one is generated into `AGENT_CONFIG_DIR/token` (mode 600) on first start |
| `AGENT_TLS_CERT` / `AGENT_TLS_KEY` | | Your own certificate; otherwise one is generated into `AGENT_CONFIG_DIR` |
| `AGENT_TLS_SANS` | | Extra names/addresses for the generated certificate, comma-separated |
| `AGENT_VXLAN_PEERS` | | Proxmox hosts a copy's networks may be stretched to ([shared segments](#shared-segments)), comma-separated |
| `AGENT_VXLAN_LOCAL` | `AGENT_LISTEN` | This host's address for VXLAN; required when `AGENT_LISTEN` is `0.0.0.0` |
| `AGENT_VXLAN_PORT` | `4789` | |
| `AGENT_PLAYER_ADDRESS` | | Host address bastion ports are published on (`0.0.0.0` needs `AGENT_ADVERTISED_ADDRESS`) |
| `AGENT_ADVERTISED_ADDRESS` | `AGENT_PLAYER_ADDRESS` | Address reported for bastion ports, when players reach the host by another one |
| `AGENT_HOST_FIREWALL` | `true` | Add the [isolation](#isolation) rules; needs `NET_ADMIN` |
| `AGENT_BASTION_PORTS` | `22000-22999` | |
| `AGENT_ISOLATE_NETWORKS` | `true` | Make lab networks `internal` |
| `AGENT_CAP_ALLOWLIST` | | Extra capabilities allowed in `cap_add`, comma-separated |
| `AGENT_RESERVED_SUBNETS` | `192.168.10.0/24,192.168.20.0/24` | |
| `AGENT_UP_TIMEOUT` / `AGENT_DOWN_TIMEOUT` / `AGENT_CMD_TIMEOUT` / `AGENT_LOAD_TIMEOUT` | `300` / `180` / `60` / `1800` | Seconds |
| `AGENT_BUILD_TIMEOUT` / `AGENT_BUILD_MAX_MB` | `900` / `1024` | A lab image build: seconds, and the most its context may unpack to |
| `AGENT_MAX_JSON_MB` | `64` | |
| `AGENT_DEFAULT_MEM` / `AGENT_DEFAULT_PIDS` / `AGENT_DEFAULT_CPUS` | `512m` / `256` / `1.0` | [Resource limits](#resource-limits) for a service that sets none |
| `AGENT_MAX_MEM` / `AGENT_MAX_PIDS` / `AGENT_MAX_CPUS` | `4g` / `4096` / `4` | The most a lab may set; more is refused |
| `AGENT_MIN_FREE_DISK` | `2g` | No new copy below this much free disk in `AGENT_DATA_DIR`; `0` for none ([disk](#disk)) |
| `AGENT_CONTAINER_DISK` | `0` (off) | Writable-layer size per lab container; needs a storage driver with quotas ([disk](#disk)) |
