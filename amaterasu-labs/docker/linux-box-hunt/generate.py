"""Writes Linux Box Hunt's files under a root directory, the same content as the Proxmox template and
amaterasu-proxmox/mock/hunt.py (same seed, so the logs and counts match). The flags are stand-ins.

    python3 generate.py /out

Owners other than root go to /out/.owners as "user path" lines."""

import base64
import gzip
import io
import random
import sys
import tarfile
import time
from pathlib import Path

HOME = "/home/player"
FLAGS = {
    "hidden": "AMATERASU{mock_d0tf1les}",
    "compass": "AMATERASU{mock_f1nd_by_n4me}",
    "haystack": "AMATERASU{mock_gr3p_h4ystack}",
    "encoded": "AMATERASU{mock_b4se64_n0te}",
    "report": "AMATERASU{mock_f1le_and_t4r}",
    "environment": "AMATERASU{mock_env1r0nment}",
    "ghost": "AMATERASU{mock_gh0st_f1le}",
    "shards": "AMATERASU{mock_s0rt_th3n_j01n_th3_p1eces}",
    "cron": "AMATERASU{mock_cr0n_j0b}",
}


def build() -> tuple[dict[str, bytes], dict[str, str]]:
    f = FLAGS
    r = random.Random(20261108)
    files: dict[str, bytes] = {}
    owners: dict[str, str] = {}

    def put(path: str, text: str) -> None:
        files[path] = text.encode()

    put(f"{HOME}/.flag_hidden", f"Dotfiles stay out of a plain ls.\n{f['hidden']}\n")
    put(f"{HOME}/README.txt", """Linux Scavenger Hunt
====================
Ten flags of the form AMATERASU{...} are hidden on this box. Each challenge in the
"Linux Scavenger Hunt" room tells you where to start. Everything is solvable with
ordinary commands: ls, find, grep, cat, file, base64, tar, env, crontab, sort, uniq, wc.
You do not need root.
""")

    for area in ["maps", "logs", "gear", "photos"]:
        for year in range(2019, 2025):
            for side in ["north", "south", "east", "west"]:
                for name in r.sample(["notes.md", "readme.txt", "inventory.csv", "route.gpx", "weather.txt",
                                      "compass.jpg"], 2):
                    put(f"/opt/expedition/{area}/{year}/{side}/{name}", f"{area} {year} {side}: nothing here.\n")
    put("/opt/expedition/maps/2021/west/ridge/camp4/compass.txt", f"True north found.\n{f['compass']}\n")

    levels = ["INFO"] * 8 + ["DEBUG"] * 4 + ["WARN", "ERROR"]
    modules = ["auth", "db", "cache", "api", "worker", "scheduler", "vault"]
    messages = ["request served in {}ms", "cache miss for key user:{}", "job {} finished", "connection pool size {}",
                "retrying upstream call #{}", "session {} refreshed", "heartbeat ok seq={}"]
    t0 = 1772000000
    lines = []
    for i in range(60000):
        stamp = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(t0 + i * 7))
        lines.append(f"{stamp} {r.choice(levels):5} [{r.choice(modules)}] "
                     f"{r.choice(messages).format(r.randint(1, 99999))}")
    leak = r.randint(20000, 50000)
    lines[leak] = lines[leak][:21] + "WARN  [vault] debug dump left on: secret=" + f["haystack"]
    put("/var/log/hunt/server.log", "\n".join(lines) + "\n")

    note = base64.b64encode(f"Note to self: base64 hides nothing. The vault phrase is {f['encoded']}\n".encode()).decode()
    put(f"{HOME}/notes/message.b64", "\n".join(note[i:i + 76] for i in range(0, len(note), 76)) + "\n")
    put(f"{HOME}/notes/todo.txt", "- water the plants\n- decode the message\n- back up the site\n")

    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w") as archive:
        for name, body in [("site/index.html", b"<h1>Old site</h1>\n"), ("site/config/app.conf", b"port=8080\n"),
                           ("site/config/old/flag.txt", f"{f['report']}\n".encode())]:
            info = tarfile.TarInfo(name)
            info.size, info.mtime, info.mode = len(body), t0, 0o644
            archive.addfile(info, io.BytesIO(body))
    files[f"{HOME}/backups/report.txt"] = gzip.compress(buffer.getvalue(), mtime=t0)

    put(f"{HOME}/.bashrc", f"""# ~/.bashrc
case $- in *i*) ;; *) return;; esac
HISTCONTROL=ignoreboth

# Scavenger hunt environment
export EDITOR=nano
export HUNT_LEVEL=6
export TREASURE={f['environment']}
export PAGER=less
""")

    relic = f"You found the ghost's relic.\n{f['ghost']}\n"
    relic += "#" * (1337 - len(relic) - 1) + "\n"
    put("/var/lib/misc/sundial/relic.txt", relic)
    owners["/var/lib/misc/sundial/relic.txt"] = "ghost"
    for name in ["shadow.txt", "gnomon.txt", "hours.txt"]:
        put(f"/var/lib/misc/sundial/{name}", "Just a root-owned decoy.\n" * r.randint(3, 40))

    shards = f["shards"]
    step = -(-len(shards) // 12)
    for i in range(12):
        put(f"/srv/shards/piece-{i + 1}", shards[i * step:(i + 1) * step] + "\n")
    put("/srv/shards/README", "Twelve pieces. Put them back in order.\n")

    put("/var/spool/cron/crontabs/player", f"""# m h dom mon dow command
17 3 * * * echo "nightly sync {f['cron']}" > /dev/null
*/30 * * * * true
""")

    pool: set[str] = set()
    while len(pool) < 157:
        pool.add(f"{r.choice([10, 172, 192, 203])}.{r.randint(0, 255)}.{r.randint(0, 255)}.{r.randint(1, 254)}")
    ordered = sorted(pool)
    paths = ["/", "/login", "/static/app.js", "/api/items", "/favicon.ico", "/about", "/api/cart"]
    agents = ["Mozilla/5.0", "curl/8.5.0", "Wget/1.21", "python-requests/2.32"]
    hits = ordered + [r.choice(ordered) for _ in range(6000 - len(ordered))]
    r.shuffle(hits)
    access = []
    for i, ip in enumerate(hits):
        stamp = time.strftime("%d/%b/%Y:%H:%M:%S +0000", time.gmtime(t0 + i * 13))
        access.append(f'{ip} - - [{stamp}] "GET {r.choice(paths)} HTTP/1.1" {r.choice([200, 200, 200, 304, 404])} '
                      f'{r.randint(100, 9000)} "-" "{r.choice(agents)}"')
    put("/var/log/hunt/access.log", "\n".join(access) + "\n")
    return files, owners


def main() -> None:
    root = Path(sys.argv[1])
    files, owners = build()
    for path, body in files.items():
        target = root / path.lstrip("/")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(body)
    (root / ".owners").write_text("".join(f"{user} {path}\n" for path, user in owners.items()))


if __name__ == "__main__":
    main()
