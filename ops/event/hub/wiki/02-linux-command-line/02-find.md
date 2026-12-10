# find

Reach for `find` when a question says "somewhere on the box": a file by name, owner, group, size, age or
permission. It also runs a command on every match and prints exactly the fields you need.

## The shape of a find command

```bash
find <where> <tests> <action>
find /srv -type f -name '*.csv' -print
```

- Start from `/` to search everything, from `.` for here, or from a folder the question names.
- Tests are joined with AND by default. Use `-o` for OR, `!` or `-not` to negate, and `\( ... \)` to group.
- Add `2>/dev/null` to hide "Permission denied" lines. Use `sudo find` if you have sudo and the answer may be
  in a protected folder.
- Quote patterns (`'*.csv'`) so the shell does not expand them first.

## Most used searches

| Goal | Command |
| --- | --- |
| By exact name | `find / -name todo.txt 2>/dev/null` |
| By name, any case | `find / -iname 'readme*' 2>/dev/null` |
| Only files / only directories | `-type f` / `-type d` |
| Symlinks | `-type l` |
| Hidden files under home dirs | `find /home -name '.*' -type f 2>/dev/null` |
| Owned by a user | `find / -user alice -type f 2>/dev/null` |
| Owned by a group | `find / -group devs 2>/dev/null` |
| Owned by a UID with no account | `find / -nouser 2>/dev/null` |
| Group with no entry in /etc/group | `find / -nogroup 2>/dev/null` |
| Exact size in bytes | `find / -size 2048c 2>/dev/null` |
| Bigger than 10 MB | `find / -size +10M 2>/dev/null` |
| Empty files | `find /srv -type f -empty` |
| Changed in the last 60 minutes | `find / -mmin -60 -type f 2>/dev/null` |
| Not modified for 30+ days | `find /srv -mtime +30 -type f` |
| Modified inside a time window | `find / -newermt '2026-11-03 14:00' ! -newermt '2026-11-03 15:00' 2>/dev/null` |
| Newer than another file | `find /etc -newer /etc/hostname` |
| SUID binaries | `find / -perm -4000 -type f 2>/dev/null` |
| SGID binaries | `find / -perm -2000 -type f 2>/dev/null` |
| World-writable files | `find / -perm -o+w -type f 2>/dev/null` |
| By inode number | `find / -inum 940289 2>/dev/null` |
| Limit depth | `find /srv -maxdepth 2 -name '*.key'` |

## Leave out /proc and other noise

Searching from `/` walks `/proc` and `/sys`, which are huge, change constantly, and are never the answer to
"which file on the box".

```bash
# Skip /proc and /sys, search everything else
find / \( -path /proc -o -path /sys \) -prune -o -type f -name '*.key' -print 2>/dev/null

# Stay on the root filesystem only (also skips /proc, /sys, /dev and other mounts)
find / -xdev -type f -name '*.key' 2>/dev/null

# Filter afterwards (simple, slower)
find / -type f -name '*.key' 2>/dev/null | grep -vE '^/(proc|sys)/'
```

With `-prune -o`, always end with an explicit `-print`, or the pruned directories are printed too.

`-xdev` stays on one filesystem. In containers some folders can be separate mounts, so `-xdev` may skip
them. Use the `-prune` form if unsure.

## Size units

| Unit | Meaning |
| --- | --- |
| `c` | bytes |
| `k` | KiB (1024 bytes) |
| `M` | MiB |
| `G` | GiB |

`+` means more than, `-` means less than, no sign means exactly. find rounds sizes **up** to the unit before
comparing, so `-size -1k` only matches empty files and `-size 2M` matches anything from 1 MiB + 1 byte to
2 MiB. For exact limits, use bytes:

```bash
find / -type f -size +5000000c -size -6000000c 2>/dev/null   # strictly between 5,000,000 and 6,000,000 bytes
```

## Time tests

| Test | Meaning |
| --- | --- |
| `-mmin -60` | Modified less than 60 minutes ago |
| `-mtime -1` | Modified less than 24 hours ago |
| `-mtime +7` | Modified 8 or more days ago (find counts whole days and rounds down) |
| `-newermt '2026-11-03 14:00'` | Modified after that time |
| `! -newermt '2026-11-04'` | Modified at or before that time |
| `-newer ref` | Modified after file `ref` was |
| `-amin`, `-atime`, `-newerat` | Same, for access time |
| `-cmin`, `-ctime`, `-newerct` | Same, for inode change time |

`-newermt` uses the box's time zone. Lab servers usually run on UTC; check with `date`. To be explicit, add
the zone: `-newermt '2026-11-03 14:00 UTC'`.

A window such as "after 22:00 and up to 02:00 the next day" is:

```bash
find / -xdev -type f -newermt '2026-11-03 22:00:00' ! -newermt '2026-11-04 02:00:00' 2>/dev/null | wc -l
```

`-newermt X` is strictly after X; `! -newermt Y` is at or before Y.

## Permission tests

| Test | Matches |
| --- | --- |
| `-perm 644` | Mode exactly 644 |
| `-perm -4000` | SUID bit set (all listed bits set, others ignored) |
| `-perm -2000` | SGID bit set |
| `-perm /6000` | SUID or SGID (any listed bit set) |
| `-perm -o+w` or `-perm -0002` | Writable by everyone |
| `-perm -g+w` | Writable by the group |
| `-perm -o+r` | Readable by everyone |
| `-perm -1000` | Sticky bit set |
| `-readable`, `-writable`, `-executable` | What **you** can do, after checking groups and ACLs |

Symlinks always show `777`, so add `-type f` or `-type d` to permission searches.

```bash
# World-writable directories without the sticky bit
find / -xdev -type d -perm -0002 ! -perm -1000 2>/dev/null

# Files you can write that you don't own
find / -xdev -type f -writable ! -user "$(whoami)" 2>/dev/null

# Files only one group can read: owned by group devs, group-readable, not world-readable
find / -xdev -type f -group devs -perm -g+r ! -perm -o+r 2>/dev/null
```

## Run a command on each match

| Goal | Command |
| --- | --- |
| One command per file | `find /srv -name '*.log' -exec wc -l {} \;` |
| Batch many files into one command (faster) | `find /srv -name '*.log' -exec grep -l 'secret' {} +` |
| Long listing of matches | `find / -perm -4000 -type f -exec ls -l {} + 2>/dev/null` |
| Hash every file | `find /srv/www -type f -exec sha256sum {} + > ~/now.sha256` |
| Identify file types | `find ~/Pictures -type f -exec file {} +` |
| Names with spaces, via xargs | `find /srv -type f -print0 \| xargs -0 ls -l` |
| A small script per file | `find /srv -name '*.txt' -exec sh -c 'echo "== $1"; head -1 "$1"' _ {} \;` |

`{}` is replaced by the path. `\;` ends `-exec` and runs once per file; `+` passes many paths at once.

## Print only the fields you need

`-printf` replaces `ls` parsing. Add `\n` at the end of every format.

| Code | Prints |
| --- | --- |
| `%p` | Full path as found |
| `%f` | File name only |
| `%h` | Directory part |
| `%s` | Size in bytes |
| `%m` / `%M` | Mode in octal (`644`) / symbolic (`-rw-r--r--`) |
| `%u` / `%g` | Owner / group name |
| `%U` / `%G` | Owner UID / GID number |
| `%i` | Inode |
| `%l` | Symlink target |
| `%T+` | mtime as `2026-11-03+14:05:00.0000000000` |
| `%TY-%Tm-%Td %TH:%TM:%TS` | mtime in parts |
| `%T@` / `%A@` / `%C@` | mtime / atime / ctime as epoch seconds |

```bash
# Newest five files under /srv, oldest first
find /srv -type f -printf '%T+ %p\n' | sort | tail -5

# Owner, octal mode, size, path for every SUID file
find / -xdev -perm -4000 -type f -printf '%u %m %s %p\n' 2>/dev/null

# Who owns what: count files per owner
find /srv -type f -printf '%u\n' | sort | uniq -c | sort -rn
```

Example output of the first command:

```text
2026-11-03+14:05:00.0000000000 /srv/data/reports/q3.csv
```

## Combine tests with OR and NOT

```bash
find /srv \( -name '*.gz' -o -name '*.xz' -o -name '*.bz2' \) -type f
find /home -type f ! -name '*.txt'
find / -xdev -user alice ! -path '/home/alice/*' -type f 2>/dev/null   # alice's files outside her home
```

Without the parentheses, `-o` binds loosely: `-name a -o -name b -type f` means `a OR (b AND file)`.

## Common mistakes

- `find / -name *.csv` without quotes: the shell expands `*.csv` in your current folder first.
- `-size -1M` returns almost nothing (rounding). Use `c` units.
- Forgetting `-type f` when counting files: directories match too.
- `-mtime 1` means "between 24 and 48 hours ago", not "within a day". Use `-mtime -1`.
- Put `-maxdepth` right after the start path; GNU find may warn otherwise.
