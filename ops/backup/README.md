# Database backups

Without this, the database is only dumped before a deploy. The `backup` compose profile adds `amaterasu-backup`, which runs `pg_dump -Fc` on a schedule. It uses the same image as `amaterasu-db`, so `pg_dump` always matches the server.

```bash
mkdir -p backups      # so the dumps belong to you, not root
docker compose --profile backup up -d     # or add backup to COMPOSE_PROFILES in .env
```

| Variable | Default | |
| -------- | ------- | - |
| `BACKUP_DIR` | `./backups` | Host folder for the dumps |
| `BACKUP_INTERVAL` | `1h` | Time between dumps (`90s`, `30m`, `1h`, `1d`); the first runs 30 s after start |
| `BACKUP_KEEP` | `48` | Dumps kept, newest first (48 hourly = 2 days) |
| `BACKUP_COPY_DIR` | none | A second copy, e.g. `/media/<user>/USBSTICK/amaterasu` |
| `BACKUP_COPY_ROOT` | `/media` | Mounted into the container at the same path, so `BACKUP_COPY_DIR` must be under it |

Dumps are named `amaterasu-auto-<UTC time>.dump`, mode 600. Each one is written to a hidden `.part` file, checked with `pg_restore -l` and only then renamed, so a failed run leaves nothing behind. Rotation only touches `amaterasu-auto-*`, never the `amaterasu-before-*` dumps that deploys and restores leave in the same folder. A copy folder that is missing (stick not plugged in) or read-only is skipped with a warning. The container sees drives mounted after it started, so plugging the stick in later is enough.

Each run is logged:

```bash
docker compose logs amaterasu-backup     # "backup ok: ..." or "backup FAILED: <pg_dump error>"
```

The container turns unhealthy when the newest dump is older than two intervals plus a minute, so `docker compose ps` shows when backups have stopped working.

## Restore

```bash
ops/backup/restore.sh backups/amaterasu-auto-20261207T120000Z.dump
```

It checks the file is a dump, asks you to type `restore` (`--yes` skips the prompt), and saves the current database to `backups/amaterasu-before-restore-<time>.dump` first. Then it stops the API (and the backup service), runs `pg_restore --clean --if-exists --no-owner --single-transaction` into `amaterasu-db`, and starts them again. A restore that fails part way rolls back and leaves the database as it was. `--dir` points it at another compose project folder.

## Test a restore before the event

Restore a recent dump into a throwaway Postgres with the same image. This leaves the running database alone:

```bash
ops/backup/restore.sh --test backups/amaterasu-auto-20261207T120000Z.dump
```

It prints every table with its row count; check that users, labs and their questions are there, then the container is removed. For a full rehearsal, also do a real restore on a spare install, sign in, and open a lab.
