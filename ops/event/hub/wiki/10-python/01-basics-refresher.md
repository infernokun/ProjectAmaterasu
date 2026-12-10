# Basics Refresher

Reach for this when you need to write a short Python script fast: running code, reading input, and the list,
dict and sorting idioms that most data questions come down to. Examples work on Python 3.9 and later.

## Run Python

| Goal | Command |
| ---- | ------- |
| Run a script | `python3 report.py` |
| Run a script with arguments | `python3 report.py data.json 10` (read them from `sys.argv[1:]`) |
| One-liner | `python3 -c 'print(sum(range(10)))'` |
| Pipe data in | `cat data.json \| python3 report.py` |
| Interactive prompt (REPL) | `python3` (leave with `exit()` or Ctrl-D) |
| Run a script, then stay in the REPL with its variables | `python3 -i report.py` |
| Check the version | `python3 --version` |
| Is a library installed? | `python3 -c 'import requests; print(requests.__version__)'` |
| Pretty-print JSON from a pipe | `curl -s https://api.example.com/items \| python3 -m json.tool` |
| Quick web server for a folder | `python3 -m http.server 8000` |

Write a script with a heredoc when you have no editor you like:

```bash
cat > hello.py <<'PY'
import sys
name = sys.argv[1] if len(sys.argv) > 1 else "world"
print(f"hello {name}")
PY
python3 hello.py alice
```

Indentation is syntax: use 4 spaces, never mix tabs and spaces. When pasting into the REPL, end a block with an
empty line.

## Read standard input

```python
import sys, json

text = sys.stdin.read()            # everything as one string
# lines = sys.stdin.read().splitlines()   # list of lines, no trailing newlines
# data = json.load(sys.stdin)              # parse JSON from stdin
# for line in sys.stdin: ...               # stream line by line (each ends with "\n")
print(len(text.split()))
```

When a program's output is checked automatically, print exactly the requested lines and nothing else: no
debug prints, no prompts in `input()`. Send debug output to standard error instead:
`print("debug", x, file=sys.stderr)`.

## f-strings and printing

```python
name, total, ratio = "alice", 1234.5, 0.4567
print(f"{name} spent {total}")          # alice spent 1234.5
print(f"{total:.2f}")                   # 1234.50
print(f"{total:,.0f}")                  # 1,234 (rounds half to even)
print(f"{ratio:.1%}")                   # 45.7%
print(f"{name:>10}|{name:<10}|")        # right / left aligned in 10 chars
print(f"{7:03d}")                       # 007
print(f"{name=}")                       # name='alice' (handy for debugging)
print(name, total, sep=",")             # alice,1234.5
print(" ".join(["a", "b", "c"]))        # a b c
```

`round(2.675, 2)` gives `2.67` because of binary floats. For money, use `decimal.Decimal("2.675")`.

## Lists, dicts, sets, tuples

| Goal | Code |
| ---- | ---- |
| New list, append, extend | `xs = []`, `xs.append(3)`, `xs.extend([4, 5])` |
| Length, membership | `len(xs)`, `3 in xs` |
| Slice: first 3, last 3, reversed | `xs[:3]`, `xs[-3:]`, `xs[::-1]` |
| Dict get with default | `d.get("city", "unknown")` |
| Loop over a dict | `for key, value in d.items():` |
| Set from a list (unique values) | `set(xs)` |
| Set math | `a & b` (both), `a \| b` (either), `a - b` (only in a) |
| Unpack a tuple | `name, age = ("alice", 30)` |
| Merge dicts (right wins) | `{**a, **b}` or `a \| b` |

```python
users = [
    {"name": "alice", "dept": "ops", "enabled": True, "logins": 40},
    {"name": "bob", "dept": "dev", "enabled": False, "logins": 55},
    {"name": "carol", "dept": "ops", "enabled": True, "logins": 55},
]
ops_enabled = [u["name"] for u in users if u["dept"] == "ops" and u["enabled"]]
print(ops_enabled)    # ['alice', 'carol']
```

Dicts keep insertion order. Reading a missing key with `d["x"]` raises `KeyError`; `d.get("x")` returns `None`.

## Comprehensions

```python
nums = [3, 1, 4, 1, 5, 9, 2, 6]
squares = [n * n for n in nums]                   # list
evens = [n for n in nums if n % 2 == 0]           # filtered list
unique = {n for n in nums}                        # set
by_name = {u["name"]: u["id"] for u in [{"name": "a", "id": 1}, {"name": "b", "id": 2}]}
total = sum(n for n in nums if n > 2)             # generator, no list built
print(squares, evens, unique, by_name, total)
```

## Sort with a key

```python
people = [("alice", 30), ("bob", 25), ("carol", 30)]
print(sorted(people, key=lambda p: p[1]))                  # by age ascending
print(sorted(people, key=lambda p: (-p[1], p[0])))         # age descending, then name A to Z
print(sorted(["b", "A", "c"], key=str.lower))              # case-insensitive: ['A', 'b', 'c']
print(max(people, key=lambda p: p[1]))                     # first item with the largest age
```

- `sorted()` returns a new list; `xs.sort()` sorts in place and returns `None`.
- Sort is stable, so sort by the tie-breaker first and the main key last if you prefer two passes.
- For "biggest first, ties A to Z" negate the number in the key: `key=lambda x: (-x[1], x[0])`.
- Uppercase sorts before lowercase (`"Z" < "a"`). Use `key=str.lower` if the question says A to Z.

## enumerate and zip

```python
names = ["alice", "bob", "carol"]
scores = [40, 55, 55]
for i, name in enumerate(names, start=1):
    print(i, name)                     # 1 alice, 2 bob, 3 carol
for name, score in zip(names, scores):
    print(name, score)
pairs = dict(zip(names, scores))       # {'alice': 40, 'bob': 55, 'carol': 55}
```

`zip` stops at the shorter list. Pass `strict=True` (Python 3.10+) to get an error when lengths differ.

## Count and group: Counter and defaultdict

```python
from collections import Counter, defaultdict

words = "the cat and the hat and the bat".split()
c = Counter(words)
print(c.most_common(2))         # [('the', 3), ('and', 2)]
print(c["cat"], c["dog"])       # 1 0 (missing keys count as 0)

transfers = [("10.0.0.5", 400), ("10.0.0.7", 150), ("10.0.0.5", 200)]
bytes_by_host = defaultdict(int)
for host, size in transfers:
    bytes_by_host[host] += size
print(dict(bytes_by_host))      # {'10.0.0.5': 600, '10.0.0.7': 150}

by_team = defaultdict(list)
for name, team in [("alice", "ops"), ("bob", "dev"), ("carol", "ops")]:
    by_team[team].append(name)
print(dict(by_team))            # {'ops': ['alice', 'carol'], 'dev': ['bob']}
```

`most_common()` breaks ties by first appearance, not alphabetically. When ties matter, sort yourself:
`sorted(c.items(), key=lambda kv: (-kv[1], kv[0]))`.

## Functions

```python
def big_spenders(orders, min_total=100):
    """Return the emails whose order totals reach min_total, sorted A to Z."""
    totals = {}
    for o in orders:
        totals[o["email"]] = totals.get(o["email"], 0) + o.get("amount", 0)
    return sorted(email for email, total in totals.items() if total >= min_total)

print(big_spenders([{"email": "b@example.com", "amount": 80}, {"email": "b@example.com", "amount": 30}]))
print(big_spenders([]))          # []
```

- Return what is asked (a list, a dict); do not print inside a function that should return.
- Do not use a mutable default (`def f(xs=[])`); use `None` and create the list inside.
- Use `.get()` when records may lack a key.

## Strings

| Goal | Code |
| ---- | ---- |
| Split on whitespace | `"a  b c".split()` gives `['a', 'b', 'c']` |
| Split on the first `=` only | `"user=alice=admin".split("=", 1)` gives `['user', 'alice=admin']` |
| Strip spaces | `s.strip()`, `s.lstrip()`, `s.rstrip("\n")` |
| Case | `s.lower()`, `s.upper()`, `s.casefold()` (best for comparisons) |
| Starts, ends, contains | `s.startswith("ab")`, `s.endswith(".log")`, `"x" in s` |
| Is it a whole number? | `s.isdigit()` (no sign); or try `int(s)` and catch `ValueError` |
| Replace | `s.replace("old", "new")` |
| Reverse | `s[::-1]` |
| Pad | `s.zfill(5)`, `s.ljust(10)` |
| Regex | `import re`; `re.findall(r"\d+", s)`, `re.search(r"id=(\d+)", s).group(1)` |
