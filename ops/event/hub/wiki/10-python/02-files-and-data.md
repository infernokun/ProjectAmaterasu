# Files and Data

Reach for this when a question hands you a file or a blob of text: reading and writing files, CSV and JSON,
walking folders, scanning a big log line by line, and parsing timestamps into UTC.

## Read and write text files

```python
from pathlib import Path

Path("notes.txt").write_text("first line\nsecond line\n", encoding="utf-8")

with open("notes.txt", encoding="utf-8") as f:     # closes the file when the block ends
    text = f.read()                                 # whole file as one string

with open("notes.txt", encoding="utf-8") as f:
    lines = f.read().splitlines()                   # list of lines without "\n"

with open("out.txt", "w", encoding="utf-8") as f:   # "w" overwrites, "a" appends
    f.write("result\n")
    print("another line", file=f)

print(len(lines), lines[0])
```

| Mode | Meaning |
| ---- | ------- |
| `"r"` | read text (default) |
| `"w"` | write text, truncating the file |
| `"a"` | append text |
| `"rb"`, `"wb"` | read or write bytes (images, archives, unknown encodings) |

If a file is not valid UTF-8, open it with `errors="replace"` to keep going, or read bytes with `"rb"`.

## Big files: stream line by line

Iterating over the file object reads one line at a time, so memory stays flat even for gigabytes.

```python
import gzip
from collections import Counter

with open("access.log", "w") as f:   # sample data for this example
    f.write("10.0.0.5 GET /index.html 200\n10.0.0.7 GET /admin 403\n10.0.0.5 POST /login 200\n")

status = Counter()
with open("access.log", encoding="utf-8", errors="replace") as f:
    for line_no, line in enumerate(f, start=1):
        parts = line.split()
        if len(parts) < 4:
            continue                       # skip blank or short lines
        status[parts[3]] += 1
print(status.most_common())                # [('200', 2), ('403', 1)]

with open("access.log", "rb") as src, gzip.open("access.log.gz", "wb") as dst:   # write a compressed copy
    dst.write(src.read())
with gzip.open("access.log.gz", "rt", encoding="utf-8") as f:   # read .gz as text
    print(sum(1 for _ in f))                    # 3
```

## CSV

`csv.DictReader` turns each row into a dict keyed by the header. Every value is a string; convert numbers
yourself.

```python
import csv

with open("orders.csv", "w", newline="") as f:   # sample data
    f.write("id,email,total\n1,alice@example.com,120.50\n2,bob@example.com,80\n3,alice@example.com,15\n")

totals = {}
with open("orders.csv", newline="", encoding="utf-8") as f:
    for row in csv.DictReader(f):
        totals[row["email"]] = totals.get(row["email"], 0) + float(row["total"])
print(totals)        # {'alice@example.com': 135.5, 'bob@example.com': 80.0}
```

CSV that arrives as a string (from an API, for example) goes through `io.StringIO`:

```python
import csv, io

text = "id,name\n1,alice\n2,\"smith, bob\"\n"
rows = list(csv.DictReader(io.StringIO(text)))
print(rows[1]["name"])        # smith, bob  (quoted commas handled)
```

Write CSV with `csv.writer` or `csv.DictWriter`; always pass `newline=""` when opening the file:

```python
import csv, io

buf = io.StringIO()
w = csv.writer(buf)
w.writerow(["id", "name"])
w.writerows([[1, "alice"], [2, "smith, bob"]])
print(buf.getvalue())
```

```text
id,name
1,alice
2,"smith, bob"
```

`csv.writer` ends lines with `\r\n` by default; pass `lineterminator="\n"` when the output is printed or
compared line by line. Other delimiters: `csv.reader(f, delimiter="\t")` for TSV, `delimiter=";"` for
European exports.

## JSON

| Goal | Code |
| ---- | ---- |
| Parse a string | `data = json.loads(text)` |
| Parse a file | `with open("x.json") as f: data = json.load(f)` |
| To a string | `json.dumps(data)` |
| Pretty string | `json.dumps(data, indent=2, sort_keys=True)` |
| Write a file | `with open("x.json", "w") as f: json.dump(data, f, indent=2)` |
| Keep non-ASCII readable | `json.dumps(data, ensure_ascii=False)` |
| JSON Lines (one object per line) | `[json.loads(l) for l in open("x.jsonl") if l.strip()]` |

```python
import json

doc = json.loads('{"log": [{"user": "alice", "bytes": 40}, {"user": "bob", "bytes": 15}], "next": null}')
print(doc["next"] is None)                         # JSON null becomes None
print(sum(e["bytes"] for e in doc["log"]))         # 55
print(json.dumps({"ok": True, "items": [1, 2]}))   # {"ok": true, "items": [1, 2]}
```

Python to JSON: `dict` to object, `list`/`tuple` to array, `True` to `true`, `None` to `null`. JSON object
keys are always strings: `json.loads('{"1": "a"}')` has key `"1"`, not `1`.

Walk unknown nested JSON to find where a key lives:

```python
def walk(node, path="$"):
    if isinstance(node, dict):
        for k, v in node.items():
            yield from walk(v, f"{path}.{k}")
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from walk(v, f"{path}[{i}]")
    else:
        yield path, node

for path, value in walk({"a": {"b": [1, {"c": "x"}]}}):
    print(path, value)        # $.a.b[0] 1   then   $.a.b[1].c x
```

## Folders and paths with pathlib

| Goal | Code |
| ---- | ---- |
| Join paths | `Path("/srv/data") / "2025" / "log.txt"` |
| Name, stem, suffix, parent | `p.name`, `p.stem`, `p.suffix`, `p.parent` |
| Exists, is file, is dir | `p.exists()`, `p.is_file()`, `p.is_dir()` |
| Files in one folder | `p.iterdir()`, `p.glob("*.csv")` |
| Files in all subfolders | `p.rglob("*.log")` |
| Size, modified time | `p.stat().st_size`, `p.stat().st_mtime` |
| Read / write whole file | `p.read_text()`, `p.write_text(s)`, `p.read_bytes()` |
| Make folders | `p.mkdir(parents=True, exist_ok=True)` |
| Home folder | `Path.home()` |

```python
from pathlib import Path

base = Path("demo")
(base / "a").mkdir(parents=True, exist_ok=True)
(base / "a" / "one.log").write_text("x\n")
(base / "two.log").write_text("yy\n")
for p in sorted(base.rglob("*.log")):
    print(p, p.stat().st_size)          # demo/a/one.log 2   demo/two.log 3
```

## Dates and times

Use timezone-aware datetimes in UTC. A naive datetime (no `tzinfo`) has no zone and compares wrongly with
aware ones.

```python
from datetime import datetime, timezone, timedelta

now = datetime.now(timezone.utc)                           # aware, UTC
t = datetime.fromisoformat("2025-06-07T08:00:00+02:00")    # ISO 8601 with offset
print(t.astimezone(timezone.utc))                          # 2025-06-07 06:00:00+00:00
z = datetime.fromisoformat("2025-06-07T08:00:00Z")         # "Z" accepted on Python 3.11+
print(z.tzinfo)                                            # UTC
p = datetime.strptime("07/Jun/2025:08:00:00 +0000", "%d/%b/%Y:%H:%M:%S %z")   # web-log style
print(p.isoformat())                                       # 2025-06-07T08:00:00+00:00
e = datetime.fromtimestamp(1749283200, tz=timezone.utc)    # Unix epoch seconds
print(e, int(e.timestamp()))                               # 2025-06-07 08:00:00+00:00 1749283200
print((e - p).total_seconds(), e + timedelta(days=7, hours=2))
print(e.strftime("%Y-%m-%d %H:%M:%S"), e.date().isoformat(), e.weekday())   # weekday: Monday = 0
```

| Directive | Meaning | Example |
| --------- | ------- | ------- |
| `%Y-%m-%d` | year, month, day | `2025-06-07` |
| `%H:%M:%S` | 24-hour time | `08:00:00` |
| `%b`, `%a` | month, weekday abbreviation | `Jun`, `Sat` |
| `%z` | UTC offset | `+0000` |
| `%j` | day of year | `158` |

- On Python before 3.11, `fromisoformat` rejects a trailing `Z`; use `s.replace("Z", "+00:00")`.
- A naive value that you know is UTC: `dt.replace(tzinfo=timezone.utc)`. One in another zone:
  `dt.replace(tzinfo=ZoneInfo("Europe/Berlin"))` with `from zoneinfo import ZoneInfo`.
- Sort ISO 8601 strings with the same offset as plain strings; mixed offsets need parsing first.
- `datetime.utcnow()` is deprecated and returns a naive value. Use `datetime.now(timezone.utc)`.

## Clean up temp files

`tempfile.TemporaryDirectory()` gives a folder that disappears after the `with` block:

```python
import tempfile
from pathlib import Path

with tempfile.TemporaryDirectory() as d:
    f = Path(d) / "scratch.txt"
    f.write_text("temporary\n")
    print(f.read_text().strip())
```
