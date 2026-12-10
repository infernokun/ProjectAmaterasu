# Time and Timestamps

Reach for this when a question asks for a time "in UTC", a duration in seconds or milliseconds, or the events
inside a time window, and the logs use different formats or time zones.

## Recognize the format

| Example | Format | Zone information |
| --- | --- | --- |
| `Dec 10 10:00:01` | Classic syslog | None: host local time, no year |
| `2025-12-10T10:00:01.123456+00:00` | ISO 8601 (rsyslog, journald `short-iso`) | Offset at the end |
| `2025-12-10T10:00:01Z` | ISO 8601 UTC | `Z` means UTC |
| `[10/Dec/2025:10:00:01 +0000]` | Apache/nginx access log | Offset after the time |
| `1765360801` | Unix epoch seconds | Always UTC |
| `1765360801.123` | Epoch with fraction (Zeek `ts`) | Always UTC |
| `1765360801123` | Epoch milliseconds (13 digits) | Always UTC |
| `Dec 10, 2025 10:00:01.123456000 UTC` | Wireshark/tshark `frame.time_utc` | Named |
| `2025-12-10 10:00:01,123` | Python logging, Java | Usually none: check the app config |
| `12/10/2025 10:00:01 AM` | Windows event exports | Usually local time |

10 digits is seconds, 13 is milliseconds, 16 is microseconds, 19 is nanoseconds.

## Convert with date

GNU `date -d` reads most formats. `-u` makes the output UTC.

| Goal | Command |
| --- | --- |
| Epoch to UTC | `date -u -d @1765360800 '+%Y-%m-%d %H:%M:%S'` |
| Epoch ms to UTC | `date -u -d @$((1765360800123 / 1000)) '+%F %T'` |
| Epoch with fraction | `date -u -d @1765360800.123 '+%F %T.%3N'` |
| UTC time to epoch | `date -u -d '2025-12-10 10:00:00' +%s` |
| ISO with offset to UTC | `date -u -d '2025-12-10T10:00:00-05:00' '+%F %T'` |
| Time with offset to UTC | `date -u -d '10 Dec 2025 10:00:00 +0200' '+%F %T'` |
| Local time in a named zone to UTC | `date -u -d 'TZ="America/New_York" 2025-12-10 10:00:00' '+%F %T'` |
| UTC to a named zone | `TZ=Asia/Tokyo date -d '2025-12-10 10:00:00 UTC' '+%F %T %Z'` |
| Now, UTC | `date -u '+%F %T'` |

`%F` is `%Y-%m-%d` and `%T` is `%H:%M:%S`. Examples:

```bash
$ date -u -d @1765360800 '+%Y-%m-%d %H:%M:%S'
2025-12-10 10:00:00
$ date -u -d '2025-12-10T10:00:00-05:00' '+%F %T'
2025-12-10 15:00:00
```

### Access-log timestamps

`date` does not read `10/Dec/2025:10:00:01 +0000` directly. Swap the slashes and the first colon:

```bash
t='10/Dec/2025:10:00:01 +0000'
date -u -d "$(echo "$t" | sed 's#/# #g; s#:# #')" '+%F %T'     # 2025-12-10 10:00:01
```

### Syslog timestamps

`Dec 10 10:00:01` has no year. `date` assumes the current year, so add it yourself:

```bash
date -u -d 'Dec 10 10:00:01 2025' '+%F %T'
```

The time is in the logging host's zone. Look for clues: `/etc/timezone`, `ls -l /etc/localtime`, `timedatectl`,
or a line from the same event in another log that has an offset.

## Durations between two times

```bash
# Seconds between two timestamps
a=$(date -u -d '2025-12-10 09:58:00' +%s)
b=$(date -u -d '2025-12-10 10:05:30' +%s)
echo $((b - a))                          # 450

# Milliseconds (keeps fractions)
a=$(date -u -d '2025-12-10T10:00:00.120Z' +%s%3N)
b=$(date -u -d '2025-12-10T10:00:02.005Z' +%s%3N)
echo $((b - a))                          # 1885

# Human-readable
s=450; printf '%dh %dm %ds\n' $((s/3600)) $((s%3600/60)) $((s%60))
```

When both ends are epoch values with fractions, let awk do the arithmetic:

```bash
awk 'BEGIN {printf "%.3f\n", 1765361130.5 - 1765360800.25}'
```

"Whole seconds" usually means drop the fraction, not round. Check what the question asks.

## First and last event

```bash
head -1 file.log; tail -1 file.log                    # if the file is in time order
grep 'pattern' file.log | sed -n '1p;$p'              # first and last matching line
sort -k1,1 events.tsv | sed -n '1p;$p'                # ISO or epoch in column 1 sorts as text
```

Logs are not always in order (several writers, merged files). For ISO or epoch columns, sort first.

## Time windows with awk

ISO 8601 timestamps in the same zone sort as text, so a string compare works:

```bash
# Column 1 is ISO: 2025-12-10T10:00:01Z
awk '$1 >= "2025-12-10T20:00:00" && $1 < "2025-12-10T21:00:00"' app.log

# Epoch seconds in column 1: compare numbers
s=$(date -u -d '2025-12-10 20:00:00' +%s); e=$(date -u -d '2025-12-10 21:00:00' +%s)
awk -v s="$s" -v e="$e" '$1 >= s && $1 < e' conn.log
```

The string compare fails if some lines use `Z` and others `+00:00`, or the fraction length changes right at the
edge. Normalize first if the file mixes formats.

## Convert inside awk

gawk and recent mawk have `strftime` and `mktime`:

```bash
# Epoch in column 1 to a UTC date
awk '{ $1 = strftime("%Y-%m-%d %H:%M:%S", $1, 1); print }' conn.log

# "YYYY MM DD HH MM SS" to epoch, read as UTC
TZ=UTC awk 'BEGIN { print mktime("2025 12 10 10 00 00") }'     # 1765360800
```

If `strftime` is missing, use `date` in a loop or Python.

## Python one-liners

```bash
python3 -c 'import datetime as d; print(d.datetime.fromtimestamp(1765360800, d.timezone.utc))'
python3 -c 'import datetime as d; print(d.datetime.fromisoformat("2025-12-10T10:00:00-05:00").astimezone(d.timezone.utc))'
python3 -c 'import datetime as d; a=d.datetime.fromisoformat("2025-12-10T10:00:00+00:00"); b=d.datetime.fromisoformat("2025-12-10T10:07:30+00:00"); print((b-a).total_seconds())'
```

## Time zone pitfalls

- An answer "in UTC" means convert. A host in `+02:00` that logs `12:00` means `10:00 UTC`.
- Classic syslog has no zone. Do not assume UTC without checking the host.
- `date` without `-u` prints your own machine's zone. Always add `-u` when converting for an answer.
- Daylight saving changes offsets during the year. Use a named zone (`America/New_York`) rather than a fixed offset.
- `journalctl --since` and Wireshark's `frame.time` filter use the local zone of the machine reading them unless
  you say UTC (`--since "... UTC"`, or a `Z` suffix in the tshark filter).
- Two logs from different hosts can disagree by clock drift. Match a shared event (the same connection in both)
  to measure the offset before correlating.
- Answer format matters: `2025-12-10 10:00:01` and `2025-12-10T10:00:01Z` are the same time but not the same string.

## Answer formats

| Wanted | Command |
| --- | --- |
| `YYYY-MM-DD HH:MM:SS` | `date -u -d @EPOCH '+%F %T'` |
| ISO with `Z` | `date -u -d @EPOCH '+%Y-%m-%dT%H:%M:%SZ'` |
| Only the date | `date -u -d @EPOCH +%F` |
| Day of week | `date -u -d '2025-12-10' +%A` |
| Epoch | `date -u -d 'YYYY-MM-DD HH:MM:SS' +%s` |
