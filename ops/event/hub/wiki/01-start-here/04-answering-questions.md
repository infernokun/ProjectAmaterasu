# Answering Questions

Read this before you submit: most "wrong" answers are right values in the wrong format. It covers flags,
paths, counts, UTC timestamps and how hints work.

## How scoring works

- Each lab has questions. You submit answers in the lab's room in Amaterasu, and points go to your team.
- Hints cost points. Try the cheat sheets in this wiki first.
- Your team shares one copy of each lab and one score. Don't share answers outside your team.
- Stuck, or think the lab is broken? Ask in #help on Chat.

## Answer formats at a glance

| The question asks for | Submit like this | Not like this |
| --- | --- | --- |
| A flag | `AMATERASU{example_flag_123}` | `example_flag_123`, `amaterasu{...}` |
| A full path | `/srv/data/reports/q3.csv` | `q3.csv`, `~/q3.csv`, `/srv/data/reports/` |
| A file name only ("give its name") | `q3.csv` | `/srv/data/reports/q3.csv` |
| A count | `42` | `42 lines`, `forty-two` |
| A username | `alice` | `Alice Smith`, `uid 1001` |
| A UTC time | `2026-11-03 14:05:00` | `Nov 3 2:05 PM`, a local time |
| An IP and port | `10.0.0.5:9000` | `10.0.0.5 port 9000` |
| Octal permissions | `640` (or as the example in the question shows) | `rw-r-----` |
| A time of day | `03:30` | `3:30am` |

The question's own example (`e.g. ...`, `Answer like ...`) beats this table. Copy its shape exactly.

## Flags

- Flags look like `AMATERASU{...}`. Paste the whole thing, braces included.
- Flags are case-sensitive. Copy them; don't retype them.
- Watch for a trailing space or newline when you copy from a terminal.
- If a question says "Answer as `AMATERASU{<number>}`", wrap your value exactly that way.
- Something that looks like a flag can still be encoded. If it is base64 or hex, decode it first (`base64 -d`, `xxd -r -p`, or
  CyberChef on the home page).

## Plain values

Unless the question shows a wrapper, give just the value.

- **Case.** Usernames, paths and hostnames on Linux are case-sensitive. Give them exactly as the system shows
  them.
- **Usernames.** Give the login name from `/etc/passwd` (first field), not the full name from the comment
  field.
- **Counts.** Give just the number. Check whether the question wants lines, files, unique values or matches:
  `grep -c` counts matching lines, not matches; `wc -l` counts lines, including blank ones.
- **Hashes.** Lowercase hex as `sha256sum` prints it. SSH key fingerprints as `ssh-keygen -lf` prints them,
  e.g. `SHA256:onBNPIMdKTq111c9Xj9uvKIsF/6AKFOhY+KAmBYVHNg`.

## Full absolute paths

A full path starts at `/`. Turn what you found into one:

```bash
realpath notes/todo.txt          # /home/alice/notes/todo.txt
readlink -f /proc/1234/exe       # the program a process runs
find "$PWD" -name todo.txt       # find prints full paths if you start from a full path
```

- `~` is not a full path. Expand it: `/home/alice/...`.
- No trailing slash on directories unless the question shows one.
- If a path is a symlink, the question usually wants the path it names. Read it carefully: "where does the file
  live" means `readlink -f`; "which file in /etc/..." means the name in that folder.

## UTC timestamps

Unless a question says otherwise, times are in UTC and look like `2026-11-03 14:05:00`
(`YYYY-MM-DD HH:MM:SS`, 24-hour clock). Lab servers usually run on UTC; check with `date` (it prints `UTC`
or an offset).

Convert with GNU `date`. `-u` prints UTC; `-d` reads the input; `'+%F %T'` prints the answer format.

| Input you found | Command |
| --- | --- |
| Epoch seconds `1793714700` | `date -u -d @1793714700 '+%F %T'` |
| Epoch milliseconds `1793714700123` | `date -u -d @$((1793714700123 / 1000)) '+%F %T'` |
| ISO with offset `2026-11-03T16:05:00+02:00` | `date -u -d '2026-11-03T16:05:00+02:00' '+%F %T'` |
| ISO with Z `2026-11-03T14:05:00.123Z` | `date -u -d '2026-11-03T14:05:00.123Z' '+%F %T'` |
| Syslog style `Nov 3 14:05:00` (no year) | `date -u -d 'Nov 3 14:05:00 2026' '+%F %T'` |
| A local time in a named zone | `date -u -d 'TZ="America/New_York" 2026-11-03 09:05' '+%F %T'` |
| Web log `03/Nov/2026:14:07:09 +0000` | `date -u -d '03 Nov 2026 14:07:09 +0000' '+%F %T'` |
| UTC time to epoch | `date -u -d '2026-11-03 14:05:00' +%s` |

The conversions above all print `2026-11-03 14:05:00`, except the web log row (`2026-11-03 14:07:09`) and the last row, which prints `1793714700`.

Web server logs use `03/Nov/2026:14:07:09 +0000`, which `date` cannot read directly. Replace the slashes and
the first colon with spaces, as in the table. If the question asks for the timestamp "as the log writes it",
don't convert: copy it from the log.

Shell history files can carry `#1793714700` lines above each command. That is epoch seconds; see the
"Shell Environment and History" sheet.

## Check the answer before submitting

- Re-read the question. "Which file" vs "full path", "how many lines" vs "how many unique IPs".
- If you counted, run the count a second way (`grep -c` vs `grep | wc -l`, `sort -u | wc -l` vs
  `sort | uniq | wc -l`).
- Strip stray whitespace: `echo -n "$answer" | od -c` shows hidden spaces, tabs and `\r`.
- Times: did you convert to UTC? Did you include seconds when the example has them?

## Hints and asking for help

- Hints cost points; every sheet here is free.
- The question text usually names where to start (a file, folder or command). Start there.
- #help on Chat is for broken labs and confusing wording. Staff won't give answers, but they can tell you if
  the lab is misbehaving.
