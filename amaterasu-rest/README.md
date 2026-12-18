# amaterasu-rest

The ProjectAmaterasu API. It owns users, teams, labs (stored as rooms, with their scenario, questions and files), environments (lab definitions), their deployments (trackers), and it is the only service that talks to Docker hosts and Proxmox nodes.

> **Java** 21 · **Spring Boot** 3.5 · **Build** Gradle
> **Port** `8080`, context path `/amaterasu-rest`, API base `/api`
> **Published** `127.0.0.1:8765` in `docker-compose.yml`; nginx in `amaterasu-web` reaches it over the compose network
> **Management port** `9464` (`MANAGEMENT_PORT`): `/actuator/health` and `/actuator/prometheus`, published on `127.0.0.1:9464` (`METRICS_BIND` / `METRICS_PORT`)

## Role in the stack

```
amaterasu-web ─▶ /api ─▶ amaterasu-rest ─▶ Postgres   entities
                                        ├─▶ Redis      cache
                                        ├─▶ SSH        Docker hosts: compose files, docker compose, stats script
                                        └─▶ HTTPS      Proxmox API: clones, tasks, bridges
```

## Layout

| Package | Contents |
| ------- | -------- |
| `controllers` | REST endpoints. Lab actions are under `/api/labs` (`start`, `pause`, `stop`, `delete`), deployments under `/api/lab-tracker` |
| `services/alt` | Integrations: `DockerService` and `ProxmoxService` run the lab lifecycle, `RemoteCommandService` runs SSH commands, `LabActionService` picks one by lab type |
| `services/entity` | Entity services, including `LabService`, which owns lab and tracker state |
| `services/cron` | Scheduled jobs: server stats, lab file readiness, Proxmox VM status |
| `components` | Startup tasks and `LabActionGuard`, which keeps two actions from running on one lab at once |
| `models`, `repositories` | JPA entities, DTOs and Spring Data repositories |

## Running locally

Start Postgres and Redis from `amaterasu-dev`, then:

```bash
./gradlew bootRun
```

The `local` profile in `src/main/resources/application-local.yml` reads its settings from environment variables with local defaults (`DB_IP`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASS`, `REDIS_HOST`, `REDIS_PASSWORD`, `ENCRYPTION_KEY`, `DOCKER_COMPOSE_PATH`, `RSA_PRIVATE_KEY_PATH`, `RSA_PUBLIC_KEY_PATH`). Missing RSA keys are generated on first start.

## Tests

```bash
./gradlew test
```

Tests run against H2 with the settings in `src/test/resources/application.yml`; no Postgres, Redis, Docker host or Proxmox node is needed.

The wrapper runs Gradle 9 on any JDK 17 or later and compiles with a Java 25 toolchain (set `JAVA_TOOLCHAIN_VERSION` to use another). `test` also writes a JaCoCo report to `build/reports/jacoco/test`. `./gradlew dependencyUpdates` lists outdated dependencies.

## Metrics

Prometheus scrapes `http://<host>:9464/actuator/prometheus`. The management port serves only that and `/actuator/health`, with no sign in, and the API port never serves either; compose publishes it on loopback (`METRICS_BIND`, `METRICS_PORT`). `MANAGEMENT_PORT` moves it inside the container and must differ from 8080.

Besides the JVM, HTTP, Hikari and Tomcat metrics, the API exports its own under `amaterasu_`. Gauges are read from the database every 15 s (`amaterasu.metrics.refresh-ms`); a series whose lab, copy or server is gone disappears at the next read. Labels carry lab, environment, server and team names, never a user, an address or an answer. In the API a lab is a room and an environment is a `Lab`; the labels use the app's words.

| Metric | Labels | Meaning |
| ------ | ------ | ------- |
| `amaterasu_build_info` | `version`, `commit` | 1 for the running build; `commit` is the image's `GIT_SHA` |
| `amaterasu_server_up` | `server`, `type` (`proxmox`, `docker`, `security_onion`, `unknown`) | 1 when the server's last check found it usable, else 0 |
| `amaterasu_labs` | `published`, `run_state` (`STOPPED`, `RUNNING`, `PAUSED`) | Labs, every combination listed (0 when none) |
| `amaterasu_lab_info` | `lab`, `environment`, `published`, `run_state` | 1 per lab |
| `amaterasu_lab_copies` | `lab`, `environment`, `server`, `state`, `test` | Environment copies that are not deleted. `state`: `STARTING`, `RUNNING`, `DEGRADED`, `PAUSING`, `PAUSED`, `STOPPING`, `FAILED`, `STOPPED` |
| `amaterasu_lab_copy_info` | `copy`, `lab`, `environment`, `server`, `state`, `team`, `kind`, `test` | 1 per copy that is not `STOPPED`. `copy` is the copy's id, which is also its Compose project name on a Docker host (`container_label_com_docker_compose_project` in cAdvisor). `kind`: `shared`, `team`, `solo`, `player`, `test`. `team` is set for team copies only |
| `amaterasu_lab_copy_vm_info` | `copy`, `lab`, `server`, `vmid` | 1 per VM of such a copy; `vmid` is the Proxmox VMID (`qemu/<vmid>`) |
| `amaterasu_lab_players` | `lab` | Players in the lab's open session (0 without one) |
| `amaterasu_lab_teams` | `lab` | Teams with a player in the lab's open session |
| `amaterasu_sessions_active` | | Lab sessions open now, running or paused |
| `amaterasu_team_points` | `lab`, `team` | Each team's points, as the Teams board shows staff, in labs with an open session |
| `amaterasu_users` | `role` | Accounts by role |
| `amaterasu_teams` | | Teams, site and lab teams together |
| `amaterasu_players_active` | `role` | Accounts that sent an API request in the last 5 minutes (kept in memory, so 0 right after a restart) |
| `amaterasu_answers_total` | `lab`, `result` (`correct`, `incorrect`, `rate_limited`), `test` | Answers sent. Counted when the answer is saved; refused ones (closed lab, out of attempts) are not. `test="true"` is an author's Try it answer |
| `amaterasu_lab_start_seconds` | `environment`, `server`, `result` (`ready`, `degraded`, `failed`), `kind` (`fresh`, `resume`), `test` | Histogram of copy starts, from the start being recorded to the server's answer; `_count` is the number of starts. A Proxmox copy can still be waiting for its guest agent when this ends |

For a copy, `lab` is the lab it was started for: a shared or test copy's own lab, and for a team, solo or player copy the one lab that gives its environment per-team or per-player copies (empty when several do, or none).

## Docker image

```bash
npm run docker:build
```

Builds the jar in a Gradle stage and runs it on `eclipse-temurin:25-jre-alpine` as uid 1001 under `tini`. `/var/tmp/amaterasu` is a volume for the JWT keys. Pass `--build-arg GIT_SHA=<commit>` to label the image with its revision.
