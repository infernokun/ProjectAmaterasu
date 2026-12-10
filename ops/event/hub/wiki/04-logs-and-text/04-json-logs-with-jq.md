# JSON Logs with jq

Reach for this when a log is JSON: one object per line (`.jsonl`, Zeek JSON, application event logs,
`journalctl -o json`) or one big array. jq filters, counts and reshapes it from the shell.

## Look before you query

```bash
head -1 app.jsonl | jq .                  # pretty-print one event
head -1 app.jsonl | jq 'keys'             # top-level field names
jq -r 'paths | map(tostring) | join(".")' app.jsonl | sort -u   # every field path in the file
jq -r '.event' app.jsonl | sort | uniq -c | sort -rn           # which event types exist
```

If the file starts with `[`, it is one array: put `.[]` in front of every filter below
(`jq '.[] | select(...)'`), or use `jq -c '.[]' file > file.jsonl` once.

## Options you will use

| Option | Effect |
| --- | --- |
| `-r` | Raw strings: no quotes around text output |
| `-c` | Compact: one object per line |
| `-s` | Slurp: read every line into one array, needed for counting and grouping |
| `-n` | No input: run a filter on its own (`jq -n '1765360800 \| todate'`) |
| `-R` | Read lines as raw strings (for mixed or broken files) |
| `--arg name value` | Pass a shell value in as `$name` |

## Filter events

| Goal | Command |
| --- | --- |
| Events with a field value | `jq -c 'select(.status == 401)' app.jsonl` |
| Text match | `jq -c 'select(.user == "bob")' app.jsonl` |
| Several conditions | `jq -c 'select(.event == "login" and .ok == false)' app.jsonl` |
| Numeric compare | `jq -c 'select(.status >= 400)' app.jsonl` |
| Regex, case-insensitive | `jq -c 'select(.path \| test("login"; "i"))' app.jsonl` |
| Substring | `jq -c 'select(.path \| contains("/api/report"))' app.jsonl` |
| Field exists | `jq -c 'select(has("user"))' app.jsonl` |
| Nested field | `jq -r 'select(.event == "order.created") \| .shipping.method' app.jsonl` |
| Field name with a dot or dash | `jq -r '.["user-agent"]' app.jsonl` |
| Keep a few fields | `jq -c 'select(.user == "bob") \| {ts, path, status}' app.jsonl` |
| Value from the shell | `jq -c --arg ip "10.0.0.66" 'select(.src_ip == $ip)' app.jsonl` |
| Default when missing | `jq -r '.user // "none"' app.jsonl` |

## Print as columns

```bash
jq -r '[.ts, .src_ip, .status] | @tsv' app.jsonl
jq -r '[.ts, .src_ip, .status] | @csv' app.jsonl
jq -r '"\(.ts) \(.user) \(.path)"' app.jsonl
```

```text
2025-12-10T10:00:01Z	10.0.0.5	200
2025-12-10T10:00:05Z	10.0.0.66	401
```

TSV output plugs straight into `sort`, `uniq -c`, `awk -F'\t'` and `cut`.

## Count and rank

Two ways. The shell way is easiest to remember:

```bash
jq -r 'select(.status >= 400) | .src_ip' app.jsonl | sort | uniq -c | sort -rn | head
```

The jq way, with `-s` so jq sees every event at once:

```bash
jq -s 'length' app.jsonl                                       # number of events
jq -s 'map(select(.status == 401)) | length' app.jsonl         # number matching
jq -s '[.[].status] | unique' app.jsonl                         # distinct values
jq -s '[.[].src_ip] | unique | length' app.jsonl                # count of distinct values
jq -s 'map(.bytes) | add' app.jsonl                             # sum a field
jq -s 'map(.ms // 0) | add' app.jsonl                           # sum, treating missing as 0
jq -s '(min_by(.ts) | .ts), (max_by(.ts) | .ts)' app.jsonl      # earliest and latest (ISO sorts as text)
```

## group_by

`group_by(.f)` sorts by `.f` and splits the array into groups; `length` counts each group.

```bash
# Count per IP, biggest first
jq -s 'group_by(.src_ip) | map({ip: .[0].src_ip, n: length}) | sort_by(-.n)' app.jsonl

# Same, one line per group
jq -sr 'group_by(.src_ip)[] | "\(length) \(.[0].src_ip)"' app.jsonl | sort -rn

# Sum a field per group
jq -sr 'group_by(.endpoint)[] | "\(map(.ms // 0) | add) \(.[0].endpoint)"' app.jsonl

# Events per day from an ISO timestamp
jq -sr 'group_by(.ts[0:10])[] | "\(.[0].ts[0:10]) \(length)"' app.jsonl
```

`sort_by(.n) | reverse` and `sort_by(-.n)` both put the largest first.

## Time fields

```bash
jq -r '.ts | fromdateiso8601' app.jsonl                       # ISO "...Z" to epoch
jq -r '.ts | sub("\\.[0-9]+"; "") | fromdateiso8601' app.jsonl  # strip fractions first
jq -r '.ts | sub("\\+00:00$"; "Z") | fromdateiso8601' app.jsonl # "+00:00" to "Z" first
jq -r '.epoch | todate' app.jsonl                             # epoch to ISO UTC
jq -r '.ms / 1000 | floor | todate' app.jsonl                 # epoch milliseconds
jq -r '(.end | fromdateiso8601) - (.start | fromdateiso8601)' app.jsonl   # duration in seconds
```

`fromdateiso8601` only accepts `YYYY-MM-DDTHH:MM:SSZ`. With fractions it fails:

```text
jq: error (at <stdin>:1): date "2025-12-10T10:00:01.123Z" does not match format "%Y-%m-%dT%H:%M:%SZ"
```

Time window on ISO strings in the same zone (string compare works):

```bash
jq -c 'select(.ts >= "2025-12-10T20:00:00Z" and .ts < "2025-12-10T21:00:00Z")' app.jsonl
```

## One object per line versus arrays

| File looks like | Read it with |
| --- | --- |
| `{"a":1}` newline `{"a":2}` | `jq 'filter' file` (jq runs the filter once per object) |
| `[{"a":1},{"a":2}]` | `jq '.[] \| filter' file` |
| `{"events":[...]}` | `jq '.events[] \| filter' file` |
| Lines with a text prefix, then JSON | `sed 's/^[^{]*//' file \| jq ...` |
| Some lines are not JSON | `jq -cR 'fromjson? // empty' file \| jq ...` |

## Search everywhere in a document

```bash
jq -c '.. | objects | select(has("password"))' big.json      # any object with that key, at any depth
jq -r '.. | strings | select(test("^10\\."))' big.json        # every string value that looks like 10.x
jq -r 'to_entries[] | "\(.key)=\(.value)"' one-object.json     # flatten one level to key=value
```

## Zeek JSON logs

Zeek in JSON mode writes one object per line with dotted keys such as `id.orig_h`. Quote them:

```bash
jq -r '[.ts, .["id.orig_h"], .["id.resp_h"], .["id.resp_p"]] | @tsv' conn.log
jq -r '.query' dns.log | sort | uniq -c | sort -rn | head
jq -c 'select(.["id.resp_p"] == 21)' conn.log
```

`ts` there is epoch seconds with a fraction; convert with `todate` after `floor`, or `date -u -d @TS`.

## journalctl as JSON

```bash
journalctl -u ssh -o json --no-pager | jq -r '[.__REALTIME_TIMESTAMP, .MESSAGE] | @tsv'
```

`__REALTIME_TIMESTAMP` is a string of microseconds since the epoch. Convert it with
`.__REALTIME_TIMESTAMP | tonumber / 1000000 | floor | todate`.

## Common errors

| Error | Fix |
| --- | --- |
| `Cannot index array with string "x"` | The input is an array: use `.[] \| .x` |
| `Cannot index string with string "x"` | That field is text, not an object; check with `jq type` |
| `null (null) has no keys` | Field missing in this event; use `select(.x != null)` or `//` |
| `parse error: Invalid numeric literal` | Not JSON (text prefix, or a plain-text log); see the table above |
| Output has quotes | Add `-r` |
| Output spans many lines | Add `-c` |
