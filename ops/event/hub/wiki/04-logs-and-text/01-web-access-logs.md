# Web Access Logs

Reach for this when a question is about an Apache or nginx `access.log`: counting status codes, finding the
busiest address or path, adding up bytes, or spotting a scanner or injection attempt.

## Read one line of the combined format

Most web servers write the "combined" format. With awk's default whitespace split, the fields are:

```text
10.0.0.66 - alice [10/Dec/2025:10:00:03 +0000] "GET /item?id=1 HTTP/1.1" 500 0 "-" "sqlmap/1.8"
$1        $2 $3   $4                    $5     $6   $7         $8        $9  $10 $11 $12...
client    ident user  [date:time         zone] method path     protocol  status bytes referer user-agent
```

| Field | awk | Notes |
| --- | --- | --- |
| Client IP | `$1` | Behind a proxy this is the proxy; look for an `X-Forwarded-For` field if the format adds one |
| Authenticated user | `$3` | `-` when there is none |
| Timestamp | `$4` | Starts with `[`, for example `[10/Dec/2025:10:00:03` |
| Time zone | `$5` | Ends with `]`, for example `+0000]` |
| Method | `$6` | Starts with `"`, for example `"GET` |
| Path and query | `$7` | |
| Status code | `$9` | |
| Response bytes | `$10` | `-` when no body was sent |
| User-Agent | split on `"` instead | see below |

The User-Agent and referer contain spaces, so split on the double quote for them:

```bash
awk -F'"' '{print $2}' access.log     # request line: GET /path HTTP/1.1
awk -F'"' '{print $4}' access.log     # referer
awk -F'"' '{print $6}' access.log     # user agent
awk -F'"' '{split($3,a," "); print a[1], a[2]}' access.log   # status and bytes
```

If a request line itself contains a quote or a space (common in attacks), whitespace fields after `$6` shift.
Find such lines with `awk -F'"' 'NF != 7' access.log | head` (a normal line has 7 quote-separated fields).

## Count things: the core pattern

`sort | uniq -c | sort -rn | head` answers almost every "which is the most" question.

| Goal | Command |
| --- | --- |
| Requests per status code | `awk '{print $9}' access.log \| sort \| uniq -c \| sort -rn` |
| Top client IPs | `awk '{print $1}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Top paths | `awk '{print $7}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Top user agents | `awk -F'"' '{print $6}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Methods | `awk -F'"' '{split($2,r," "); print r[1]}' access.log \| sort \| uniq -c` |
| Number of distinct IPs | `awk '{print $1}' access.log \| sort -u \| wc -l` |
| Lines with one status | `awk '$9 == 404' access.log \| wc -l` |
| All 5xx responses | `awk '$9 ~ /^5/' access.log` |
| Who caused the most 404s | `awk '$9 == 404 {print $1}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Paths without the query string | `awk '{split($7,p,"?"); print p[1]}' access.log \| sort \| uniq -c \| sort -rn` |

Example output:

```text
      3 10.0.0.66
      1 10.0.0.7
      1 10.0.0.5
```

The number on the left is the count. To get only the top value: `... | sort -rn | head -1 | awk '{print $2}'`.
For user agents, keep the whole string: `... | head -1 | sed 's/^ *[0-9]* //'`.

## Sum response bytes

```bash
# All bytes sent ($10 is "-" when there was no body, so skip non-numbers)
awk '$10 ~ /^[0-9]+$/ {s += $10} END {print s+0}' access.log

# Bytes sent to one client
awk '$1 == "10.0.0.66" && $10 ~ /^[0-9]+$/ {s += $10} END {print s+0}' access.log

# Bytes per client, biggest first
awk '$10 ~ /^[0-9]+$/ {b[$1] += $10} END {for (ip in b) print b[ip], ip}' access.log | sort -rn | head

# Bytes for requests to one path
awk '$7 ~ "^/api/report" && $10 ~ /^[0-9]+$/ {s += $10} END {print s+0}' access.log
```

`s+0` prints `0` instead of an empty line when nothing matched.

## Filter by time window

The timestamp is `$4`, like `[10/Dec/2025:20:15:00`. Within a single day, compare the `HH:MM:SS` part as a
string:

```bash
# Requests between 20:00:00 and 20:59:59 (any day in the file)
awk '{split($4, t, ":"); h = t[2] ":" t[3] ":" t[4]} h >= "20:00:00" && h < "21:00:00"' access.log | wc -l

# Same, for one day only
awk 'index($4, "[10/Dec/2025:") == 1 {split($4, t, ":"); h = t[2] ":" t[3] ":" t[4]; if (h >= "20:00:00" && h < "21:00:00") print}' access.log
```

Check whether the question's window is inclusive at the end ("between 20:00:00 and 20:30:00" usually means
`<= "20:30:00"`), and check the time zone in `$5`.

Across days, `dd/Mon/yyyy` does not sort as text. Convert to epoch seconds instead (works in gawk and mawk):

```bash
S=$(date -u -d '2025-12-09 22:00:00' +%s); E=$(date -u -d '2025-12-10 02:00:00' +%s)
TZ=UTC awk -v s="$S" -v e="$E" '
  BEGIN {split("Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec", m, " "); for (i = 1; i <= 12; i++) mon[m[i]] = i}
  {split(substr($4, 2), t, "[/:]"); x = mktime(t[3] " " mon[t[2]] " " t[1] " " t[4] " " t[5] " " t[6])}
  x >= s && x < e' access.log
```

This ignores the `$5` offset; if the log is not `+0000`, adjust `S` and `E` to the same zone.

## Requests per day or per hour

```bash
awk '{print substr($4, 2, 11)}' access.log | sort | uniq -c            # per day: 10/Dec/2025
awk '{print substr($4, 2, 14)}' access.log | sort | uniq -c            # per hour: 10/Dec/2025:20
awk '{print substr($4, 2, 11)}' access.log | sort | uniq -c | sort -rn | head -1   # busiest day
```

`sort` on `10/Dec/2025` is alphabetical, so read the per-day list by eye or sort by count.

## Spot scanners

Scanners make many requests in a short time, mostly 404s, for paths nobody links to.

| Sign | How to check |
| --- | --- |
| Tool name in the User-Agent | `grep -iE 'nikto\|sqlmap\|gobuster\|dirbuster\|ffuf\|wfuzz\|nmap\|masscan\|nuclei\|zgrab' access.log` |
| Many 404s from one IP | `awk '$9 == 404 {print $1}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Probing for well-known files | `grep -E '/\.git/\|/\.env\|wp-login\|/phpmyadmin\|/server-status\|/admin' access.log` |
| Burst of requests | `awk '$1 == "10.0.0.66" {print substr($4, 2, 17)}' access.log \| uniq -c \| sort -rn \| head` (per minute) |
| First and last request of an IP | `grep '^10\.0\.0\.66 ' access.log \| sed -n '1p;$p'` |

Once you have the IP, read its requests in order: `grep '^10\.0\.0\.66 ' access.log | less -S`.

## Spot injection attempts

Attack strings are often URL-encoded. Search both forms, then decode what you find.

| Attempt | Patterns to grep (case-insensitive) |
| --- | --- |
| SQL injection | `'`, `%27`, `union`, `select`, `or 1=1`, `--`, `sleep(`, `information_schema` |
| Path traversal | `../`, `..%2f`, `%2e%2e`, `/etc/passwd`, `win.ini` |
| Command injection | `;`, `%3b`, `\|`, `%7c`, `$(`, `` ` ``, `whoami`, `wget`, `curl`, `/bin/sh` |
| Cross-site scripting | `<script`, `%3cscript`, `onerror=`, `javascript:` |
| Template / code injection | `{{`, `%7b%7b`, `${` |

```bash
grep -iE "union|select|%27|'|/etc/passwd|\.\./|%2e%2e|<script|%3cscript" access.log | awk '{print $1, $9, $7}'

# Decode a URL-encoded path for reading
echo "/item?id=1'%20OR%201=1--%20" | python3 -c 'import sys, urllib.parse as u; [print(u.unquote_plus(l.rstrip())) for l in sys.stdin]'
```

Output:

```text
/item?id=1' OR 1=1--
```

The status code tells you how the server reacted: `500` often means the input broke a query; a `200` with
a much larger byte count than usual can mean data came back. POST bodies are not in access logs; look for an
application log for those.

## Separate a legitimate job from an attacker

When a scheduled job and an attacker hit the same path, split them by another field:

```bash
# Who uses this path, with which user agent
awk -F'"' '$2 ~ " /api/report" {split($1, a, " "); print a[1], $6}' access.log | sort | uniq -c | sort -rn
```

Then filter on the user agent string or the source addresses that differ.

## Practical tips

- `less -S access.log` stops long lines wrapping; arrow keys scroll sideways.
- `grep -c pattern file` counts matching lines faster than `grep | wc -l`.
- Escape dots in IPs for grep: `grep '^10\.0\.0\.5 '`. The trailing space stops `10.0.0.5` matching `10.0.0.50`.
- `awk '$1 == "10.0.0.5"'` is an exact match and needs no escaping.
- For several files at once, `cat access.log.1 access.log | awk ...`; for `.gz` files see "Rotated and Compressed Logs".
