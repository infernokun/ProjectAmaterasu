# Errors and Tracebacks

Reach for this when a script crashes, when input is messy and your code must skip bad records instead of
stopping, or when you need to raise a clear error yourself.

## Read a traceback from the bottom up

```text
Traceback (most recent call last):
  File "/home/alice/report.py", line 10, in <module>
    print(load_totals("usage.json"))
          ^^^^^^^^^^^^^^^^^^^^^^^^^
  File "/home/alice/report.py", line 7, in load_totals
    return {row["user"]: int(row["bytes"]) for row in data}
                         ^^^^^^^^^^^^^^^^^
ValueError: invalid literal for int() with base 10: 'n/a'
```

1. **Last line**: the exception type and message. Here a value `'n/a'` could not become an `int`.
2. **Frame just above it**: the file, line number and function where it happened (line 7, in `load_totals`),
   with carets under the exact expression.
3. **Frames above that**: how the program got there, outermost call first.

The fix is usually at the bottom frame that is in your own file. Frames inside libraries (`site-packages`,
`/usr/lib/python3`) mostly tell you which of your calls passed something bad.

## try / except / else / finally

```python
def parse_level(text):
    try:
        value = int(text)            # only the risky call inside try
    except ValueError:
        return None                  # runs if int() failed
    else:
        return value if 0 <= value <= 100 else None    # runs only if try succeeded
    finally:
        pass                         # always runs: close files, release locks

print(parse_level("42"), parse_level("high"), parse_level("101"))   # 42 None None
```

- Keep the `try` block small, so you catch only the error you expect.
- Catch specific exceptions. `except Exception:` hides bugs; a bare `except:` also swallows Ctrl-C.
- Catch several kinds at once: `except (ValueError, KeyError) as e:`.
- Use `e` for details: `print(type(e).__name__, e)`.

## Skip bad records, never crash

A common task: parse messy input, keep the good records, skip the rest. Validate each step and `continue` on
anything wrong. This one reads `service port` lines from a config dump.

```python
def parse_ports(lines):
    ports = {}
    for line in lines:
        if not isinstance(line, str):
            continue
        line = line.split("#", 1)[0].strip()       # drop comments and blank lines
        if not line:
            continue
        fields = line.split()
        if len(fields) != 2:
            continue
        name, raw = fields
        try:
            port = int(raw)                        # "80/tcp", "8.5" and "http" raise ValueError
        except ValueError:
            continue
        if 1 <= port <= 65535:
            ports[name] = port
    return ports

print(parse_ports(["web 80", "# comment", "", "db 5432  # main", "dns 53/udp", "bad 70000", None, "x y z"]))
# {'web': 80, 'db': 5432}
```

Details that trip people up:

- `int(" 42 ")` works (surrounding spaces are allowed), and so do `int("-3")` and `int("+3")`: range-check
  afterwards. `int("1,000")`, `int("3.0")` and `int("")` raise `ValueError`.
- `int(3.9)` gives 3 silently. If the input may be a float, check `isinstance(x, int)` first.
- `"²".isdigit()` is `True` but `int("²")` fails. Prefer `try: int(...)` over `isdigit()`.
- `str.partition("=")` and `str.split("=", 1)` split on the first separator only; plain `split("=")` splits on
  all of them.
- Later duplicates overwrite earlier ones in a dict. Decide which one the task wants.

## Common exceptions

| Exception | Typical cause | Typical fix |
| --------- | ------------- | ----------- |
| `KeyError: 'email'` | dict has no such key | `d.get("email")`, check the real key names with `print(d.keys())` |
| `IndexError: list index out of range` | list shorter than you assumed | check `len()` first, or slice (`xs[:1]`) |
| `TypeError: 'NoneType' object is not subscriptable` | a function returned `None` (for example `re.search` found nothing) | test for `None` before indexing |
| `TypeError: can only concatenate str (not "int") to str` | mixing `"a" + 1` | f-string or `str(1)` |
| `ValueError: invalid literal for int()` | text is not a whole number | `try` / `except ValueError` |
| `AttributeError: 'list' object has no attribute 'get'` | data shape differs from what you expected | `print(type(x), x)` and adjust |
| `json.JSONDecodeError: Expecting value: line 1 column 1` | body is empty or HTML, not JSON | print `r.status_code` and `r.text[:200]` |
| `FileNotFoundError` | wrong path or working directory | `Path(p).resolve()`, `os.getcwd()` |
| `UnicodeDecodeError` | file is not UTF-8 | `open(p, errors="replace")` or `"rb"` |
| `ModuleNotFoundError: No module named 'requests'` | library not installed for this Python | `python3 -m pip list`, or use `urllib.request` |
| `IndentationError`, `SyntaxError` | mixed tabs/spaces, missing colon or bracket | the caret points at or just after the problem |
| `RecursionError` | function calls itself without end | add a base case, or use a loop |
| `requests.exceptions.ConnectionError` / `Timeout` | server down, wrong host or port, no answer | check the URL; set `timeout=`; retry (see API Patterns) |

## Raise your own errors

```python
def get_limit(params):
    limit = params.get("limit", 20)
    if not isinstance(limit, int) or not 1 <= limit <= 100:
        raise ValueError(f"limit must be 1-100, got {limit!r}")
    return limit

try:
    get_limit({"limit": 500})
except ValueError as e:
    print("bad input:", e)          # bad input: limit must be 1-100, got 500
```

Custom exception types make callers' `except` clauses precise:

```python
class ApiError(Exception):
    def __init__(self, status, message):
        super().__init__(f"{status}: {message}")
        self.status = status

try:
    raise ApiError(409, "already exists")
except ApiError as e:
    print(e.status, e)              # 409 409: already exists
```

Re-raise with context instead of hiding the original: `raise RuntimeError("could not load config") from e`.

## Exit codes

```python
import sys

def main():
    if len(sys.argv) < 2:
        print("usage: tool.py FILE", file=sys.stderr)
        return 2
    return 0

if __name__ == "__main__":
    sys.exit(main())
```

`sys.exit(0)` means success; any other number is failure. An uncaught exception exits with 1. Check from bash
with `echo $?`.

## Debugging tips

- `print(repr(x))` shows hidden spaces, newlines and quotes; `print(type(x))` shows what you really have.
- `python3 -i script.py` drops you into the REPL after the script (or after it crashes) with variables intact.
- `breakpoint()` in your code opens the debugger: `n` next line, `s` step in, `p x` print, `c` continue, `q` quit.
- `traceback.print_exc()` inside an `except` prints the full traceback without stopping the program.
- `python3 -X dev script.py` turns on extra warnings (unclosed files, deprecated calls).
