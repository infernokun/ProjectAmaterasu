# File Forensics

Reach for this when the questions are about files themselves: what a file really is, whether it changed, when
it changed, what was deleted, and how to compare against a baseline or backup. It also covers reading a
filesystem timeline (bodyfile).

## What is this file really?

```bash
file /srv/data/photo.jpg
xxd /srv/data/photo.jpg | head -4
```

A file's first bytes (its "magic") decide what it is, not its name. Common ones:

| Hex | Type |
| --- | --- |
| `ff d8 ff` | JPEG |
| `89 50 4e 47` | PNG |
| `25 50 44 46` (`%PDF`) | PDF |
| `50 4b 03 04` (`PK`) | ZIP, also docx/xlsx/jar |
| `1f 8b` | gzip |
| `7f 45 4c 46` (`.ELF`) | Linux executable |

The "Archives and Compression" sheet has the full table. Find files whose type does not match their name:

```bash
find /srv/data -type f -name '*.jpg' -exec file {} + | grep -v 'JPEG image'
find /srv/data -type f -name '*.csv' -exec file {} + | grep -vE 'text|empty'
```

## Hex views

| Goal | Command |
| --- | --- |
| First 64 bytes | `xxd -l 64 file` |
| 32 bytes at offset 0x200 | `xxd -s 0x200 -l 32 file` |
| The end of a file | `tail -c 64 file \| xxd` |
| Plain hex, no offsets | `xxd -p file` |
| Turn an `xxd` dump back into the file | `xxd -r dump.txt > file.bin` |
| Turn plain hex back into bytes | `xxd -r -p hex.txt > file.bin` |
| Without xxd | `od -A x -t x1z file \| head` |

A text file that holds a hex dump (offsets on the left, hex in the middle, text on the right) is `xxd`
output; `xxd -r` restores it. A file of only hex digits is plain hex; use `xxd -r -p`.

## Readable text in binaries

```bash
strings -n 6 tool.bin | less                  # runs of 6+ printable characters
strings -n 6 -t x tool.bin | grep -i http     # with hex offsets
strings -e l tool.exe | less                  # UTF-16 text, common in Windows files
grep -aoE 'AMATERASU\{[^}]+\}' tool.bin       # without strings
```

Look for URLs, IP addresses, hostnames, usage text, version strings and tool names. Usage text often names the
real tool even when the file was renamed.

## Hashes

| Goal | Command |
| --- | --- |
| SHA-256 of a file | `sha256sum file` |
| MD5 / SHA-1 | `md5sum file`, `sha1sum file` |
| Hash every file in a tree | `find /srv/www -type f -exec sha256sum {} + > ~/now.sha256` |
| Do two files match? | `sha256sum a b` (same hash = same content, whatever the name) |
| Find duplicates | `find /srv -type f -exec sha256sum {} + \| sort \| uniq -w64 -D` |

Find files that match a list of known-bad hashes (one hash per line, or hash first on each line):

```bash
awk '{print tolower($1)}' iocs.txt | grep -E '^[0-9a-f]{64}$' > /tmp/ioc-hashes.txt
sudo find / -xdev -type f -size -50M -exec sha256sum {} + 2>/dev/null | grep -Ff /tmp/ioc-hashes.txt
```

Searching only likely places first (`/home`, `/tmp`, `/var/tmp`, `/usr/local`, `/opt`) is much faster.

## Check files against a manifest

A manifest is `sha256sum` output: `<hash>  <path>`. Run the check from the directory the paths are relative
to:

```bash
cd /srv/www
sha256sum -c /var/backups/baseline.sha256
```

```text
./index.html: FAILED
./about.html: FAILED open or read
./css/site.css: OK
sha256sum: WARNING: 1 listed file could not be read
sha256sum: WARNING: 1 computed checksum did NOT match
```

| Goal | Command |
| --- | --- |
| Only problems | `sha256sum -c --quiet baseline.sha256` |
| Count unchanged files | `sha256sum -c baseline.sha256 2>/dev/null \| grep -c ': OK$'` |
| Changed files (still there) | `sha256sum -c baseline.sha256 2>/dev/null \| grep ': FAILED$'` |
| Missing files | `sha256sum -c baseline.sha256 2>/dev/null \| grep 'FAILED open or read'` |
| Ignore missing files | `sha256sum -c --ignore-missing baseline.sha256` |

`sha256sum -c` never reports files that are **new** since the baseline. Compare the file lists for that:

```bash
cd /srv/www
find . -type f | sort > /tmp/now.txt
awk '{print $2}' /var/backups/baseline.sha256 | sort > /tmp/was.txt
comm -13 /tmp/was.txt /tmp/now.txt      # new files
comm -23 /tmp/was.txt /tmp/now.txt      # missing files
```

The paths must be written the same way in both lists (`./index.html` vs `index.html` vs `/srv/www/index.html`).
Fix with `sed 's#^\./##'` or by running `find` from the right place.

## The four timestamps

```bash
stat /srv/data/report.csv
stat -c '%n  mtime=%y  ctime=%z  atime=%x  birth=%w' /srv/data/report.csv
```

| Time | `stat` label | Changes when | Can a user set it? |
| --- | --- | --- | --- |
| mtime | Modify | Content is written | Yes, with `touch -d` or `touch -r` |
| ctime | Change | Content, owner, mode, links or name change (any inode change) | No, it always becomes "now" |
| atime | Access | The file is read (often only once a day with the default `relatime`) | Yes |
| birth | Birth | The file is created | No (may show `-` if unknown) |

For a directory, mtime and ctime change when an entry is **added, deleted or renamed** inside it. A deleted
file leaves no timestamps, but its folder's mtime shows when the last entry change happened.

`ls -l` shows mtime; `ls -lc` shows ctime; `ls -lu` shows atime. Add `--time-style=full-iso` for seconds.

## Spot backdated files

`touch -d '2019-01-01' file` sets mtime into the past, but ctime records when that happened. A file whose mtime
is far older than its ctime was either backdated or had its owner or mode changed later.

```bash
find /etc /usr/local /srv -xdev -type f -printf '%T@ %C@ %p\n' 2>/dev/null \
  | awk '$2 - $1 > 86400 * 30 {print $3}'
```

Narrow the list by ctime inside the incident window:

```bash
find /etc -xdev -type f -newerct '2026-11-01' ! -newerct '2026-11-04' -printf '%TY-%Tm-%Td %CY-%Cm-%Cd %p\n'
```

A file with mtime older than its birth time was certainly backdated (or copied with `cp -p`, which keeps the
original mtime on the new copy).

Copies made on restore or imaging have new ctime, atime and birth. If the lab says only mtime is original,
rely on mtime here and use the provided timeline for the rest.

## Find files changed in a window

```bash
find / -xdev -type f -newermt '2026-11-03 14:00:00' ! -newermt '2026-11-03 15:00:00' 2>/dev/null
find /srv/www -type f -printf '%T+ %p\n' | sort | tail -5          # most recently written
find /srv -newer /srv/www/index.html -type f                       # written after a reference file
```

## Read a bodyfile timeline

Imaging tools (The Sleuth Kit `fls -m`, `ils -m`) export a **bodyfile**: one line per file, fields separated
by `|`, times as epoch seconds (UTC).

```text
MD5|name|inode|mode|UID|GID|size|atime|mtime|ctime|crtime
0|/srv/data/report.csv|1234|r/rrw-r-----|1001|1001|2048|1793722000|1793714700|1793714700|1793700000
```

| Field | Content |
| --- | --- |
| `$2` | Path (deleted entries often end in `(deleted)`; unallocated inodes show as `<...-dead-NNNN>`) |
| `$3` | Inode |
| `$4` | Type and mode (`r/` file, `d/` directory) |
| `$5`, `$6` | UID, GID (numbers; look up with `getent passwd 1001`) |
| `$7` | Size |
| `$8` `$9` `$10` `$11` | atime, mtime, ctime, birth (crtime) |

```bash
# One file, all four times in UTC
awk -F'|' '$2 == "/srv/data/report.csv" {
  print "a", strftime("%F %T", $8, 1); print "m", strftime("%F %T", $9, 1)
  print "c", strftime("%F %T", $10, 1); print "b", strftime("%F %T", $11, 1)}' fs.body

# Deleted entries
grep -i 'deleted' fs.body

# A sorted timeline: every time of every file, oldest first
awk -F'|' '$8 ~ /^[0-9]+$/ {
  print $8 "|a|" $2; print $9 "|m|" $2; print $10 "|c|" $2; print $11 "|b|" $2}' fs.body \
  | sort -t'|' -k1,1n | awk -F'|' '$1 > 0 {print strftime("%F %T", $1, 1), $2, $3}' > ~/timeline.txt

# What happened in a window
awk '$1 " " $2 >= "2026-11-03 14:00:00" && $1 " " $2 < "2026-11-03 15:00:00"' ~/timeline.txt
```

A time of `0` means "unknown". If `mactime` (The Sleuth Kit) is installed, it builds the same timeline:

```bash
mactime -b fs.body -z UTC -d > ~/timeline.csv
```

Its MACB column marks which times match each line: `m.c.` means mtime and ctime at that moment.

## Compare with a baseline copy or backup

| Goal | Command |
| --- | --- |
| Which files differ or exist on one side only | `diff -rq /srv/www /tmp/www-restored` |
| Line changes in one file | `diff -u /tmp/www-restored/index.html /srv/www/index.html` |
| Size change in bytes | `echo $(( $(stat -c %s new) - $(stat -c %s old) ))` |
| List a backup archive | `tar -tvf /var/backups/www-2026-11-01.tar.gz` |
| Restore one file to a scratch folder | `mkdir -p /tmp/r && tar -xf backup.tar.gz -C /tmp/r srv/www/index.html` |
| Print one file from a backup | `tar -xOf backup.tar.gz srv/www/index.html` |

Restore into a scratch folder first, never over the evidence. To put a file back for real, keep its metadata:
`sudo cp -a /tmp/r/srv/www/index.html /srv/www/index.html`.

## Where deleted files can still be

| Place | How |
| --- | --- |
| A process still has it open | `sudo lsof +L1`, then copy `/proc/PID/fd/N` (see "Live Response") |
| Backups | `ls -la /var/backups`, then list archives with `tar -tvf` |
| Archives the user made | `find / -xdev \( -name '*.tar*' -o -name '*.zip' -o -name '*.tgz' \) -newermt '2026-11-01' 2>/dev/null` |
| Editor leftovers | `find / -xdev \( -name '.*.swp' -o -name '*~' -o -name '*.bak' \) 2>/dev/null` |
| Trash | `ls -la /home/*/.local/share/Trash/files/ 2>/dev/null` |
| Copies elsewhere | Search by name, size or hash: `find / -xdev -size 2048c -name '*.csv' 2>/dev/null` |

## Hidden files and directories

```bash
find / -xdev -name '.*' ! -path '/proc/*' -type d 2>/dev/null | grep -vE '/\.(cache|config|local|ssh|git|gnupg)$'
find / -xdev \( -name '...' -o -name '.. ' -o -name ' ' -o -name '* ' \) 2>/dev/null
find /dev -type f 2>/dev/null                     # regular files do not belong in /dev
ls -lab /srv/data                                 # shows trailing spaces and odd characters
```
