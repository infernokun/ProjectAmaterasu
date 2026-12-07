# amaterasu-populate

Seeds a running API with a sample Docker CTF room and its challenges, owned by the admin account.

```bash
uv venv && uv pip install --require-hashes -r requirements.txt
```

```bash
AMATERASU_PASSWORD=<admin password> uv run --no-project python populate.py
```

| Variable | Default | Description |
| -------- | ------- | ----------- |
| `AMATERASU_URL` | `http://127.0.0.1:8080/amaterasu-rest/api` | API base URL |
| `AMATERASU_USERNAME` | `amaterasu_admin` | Admin account to log in as |
| `AMATERASU_PASSWORD` | | Its password |

The challenges are defined in `docker_challenge.py` and the room in `room.py`.

## Demo Docker labs

`docker_labs.py` creates the labs in [`amaterasu-labs/docker`](../amaterasu-labs/README.md) (Linux Box Hunt, Web Basics, Pivot): each environment from its compose file, then the lab with its scenario, files, questions and hints, all published. A lab whose name exists is skipped.

```bash
AMATERASU_PASSWORD=<admin password> uv run --no-project python docker_labs.py --server <docker server name> [lab ...]
uv run --no-project python docker_labs.py --dry-run
```

Without `--server` it uses the only Docker server registered. Build and load the images on that server first (`amaterasu-labs/make-images.sh`).
