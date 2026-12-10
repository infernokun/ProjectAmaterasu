# Rotated and Compressed Logs

Reach for this when a log directory holds `access.log`, `access.log.1`, `access.log.2.gz` and so on, and you need
to search all of them, read them in time order, or answer "on which day" across the whole history.

## How rotation names files

logrotate renames the live file and starts a new one:

| File | Contents |
| --- | --- |
| `access.log` | Newest: still being written |
| `access.log.1` | Previous period, often left uncompressed (`delaycompress`) |
| `access.log.2.gz` | Older, gzip-compressed |
| `access.log.10.gz` | Oldest when there are ten or more |
| `access.log-20251207.gz` | Date-named variant (`dateext`) |

The higher the number, the older the file. Do not trust the names alone: check the first and last line of each.

```bash
for f in $(ls -v access.log*); do printf '%-22s ' "$f"; zcat -f "$f" | sed -n '1{s/ .*\[/ [/;s/\].*/]/;p}'; done
```

## Read compressed files without unpacking

| Goal | Command |
| --- | --- |
| Print a `.gz` file | `zcat access.log.2.gz` |
| Page through it | `zless access.log.2.gz` |
| Search it | `zgrep 'Failed password' auth.log.2.gz` |
| Count matches per file | `zgrep -c 'Failed password' auth.log*` |
| Search without file names | `zgrep -h pattern access.log*` |
| Treat plain and `.gz` the same | `zcat -f access.log*` (`-f` passes non-gzip files through) |
| List the contents size | `gzip -l access.log.2.gz` |
| Check a file is gzip | `file access.log.2.gz` |
| `.bz2` / `.xz` / `.zst` | `bzcat`, `xzcat`, `zstdcat` (and `bzgrep`, `xzgrep`) |

`zgrep` and `zcat -f` also read uncompressed files, so one command covers the whole set.

## Read every file in time order

The shell sorts `access.log.10.gz` before `access.log.2.gz`. `ls -v` sorts numbers naturally:

```bash
$ ls
access.log  access.log.1  access.log.10.gz  access.log.2.gz  access.log.3.gz
$ ls -v
access.log  access.log.1  access.log.2.gz  access.log.3.gz  access.log.10.gz
```

Oldest first means highest number first, then the live file last:

```bash
zcat -f $(ls -1vr access.log.*) access.log > /tmp/all-access.log
wc -l /tmp/all-access.log
head -1 /tmp/all-access.log; tail -1 /tmp/all-access.log
```

With date-named files, plain `ls` order is already oldest first:

```bash
zcat -f $(ls -1 access.log-*) access.log > /tmp/all-access.log
```

Writing one combined file first makes every later command simple. Write it in your home or `/tmp`, not in the
evidence folder.

## Answer questions across the history

```bash
# Requests per day across all rotated access logs
zcat -f access.log* | awk '{print substr($4, 2, 11)}' | sort | uniq -c | sort -rn | head

# Failed SSH passwords per file
for f in $(ls -v auth.log*); do echo "$f $(zgrep -c 'Failed password' "$f")"; done

# Which file has a given line
zgrep -l '203\.0\.113\.9' auth.log*
```

`zgrep -c` prints one count per file. For a single total, use `zcat -f auth.log* | grep -c 'Failed password'`.

## "Current" versus "rotated"

Questions sometimes say "in the current log" or "the rotated log covers 9 to 15 December". The current log is
the one without a number. Read the right one and check its date range:

```bash
head -1 access.log; tail -1 access.log
zcat access.log.2.gz | head -1; zcat access.log.2.gz | tail -1
```

## Pitfalls

- `grep` on a `.gz` file finds nothing useful (it searches compressed bytes). Use `zgrep`.
- `cat access.log*` mixes compressed bytes into your output. Use `zcat -f`.
- A rotation boundary can split one session across two files. When following an IP or a process ID, search all
  files.
- Day counts per file can be wrong when a file starts or ends mid-day; count on the combined stream.
- `zcat` refuses a file without a `.gz` suffix in some versions; `zcat -f` or `gzip -dc file` works.
- Large files: pipe instead of decompressing to disk. `zcat big.gz | awk ...` uses almost no space.

## Unpack when you must

```bash
mkdir -p ~/work && cp access.log.*.gz ~/work/ && cd ~/work && gunzip -k *.gz   # -k keeps the .gz
tar -tzf logs.tar.gz            # list a tarball
tar -xzf logs.tar.gz -C ~/work  # extract it to your work folder
unzip -l logs.zip               # list a zip
```

Never decompress inside the evidence folder: it changes the files you were asked to examine.
