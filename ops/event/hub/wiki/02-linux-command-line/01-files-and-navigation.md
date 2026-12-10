# Files and Navigation

Reach for this when you need to list, read, compare, copy or size up files: hidden files, newest files,
biggest files, symlinks and line endings. For searching the whole disk, see the "find" sheet.

## List files

| Goal | Command |
| --- | --- |
| Everything, including hidden (dot) files | `ls -la` |
| Human-readable sizes | `ls -lah` |
| Newest first | `ls -lt` |
| Oldest first | `ls -ltr` |
| Biggest first | `ls -lS` |
| Exact modification time | `ls -l --time-style=full-iso` |
| A directory itself, not its contents | `ls -ld /srv/data` |
| Recursive listing | `ls -laR /srv/data` |
| Inode numbers | `ls -li` |
| One name per line (for scripts) | `ls -1` |
| Show unprintable characters in names | `ls -b` |

`ls -a` shows `.` and `..`; `ls -A` hides those two but keeps other hidden files.

Reading an `ls -l` line:

```text
-rw-r----- 1 alice devs 2048 Nov  3 14:05 report.csv
^type+mode  ^owner ^group ^size ^mtime     ^name
```

The first character is the type: `-` file, `d` directory, `l` symlink, `c`/`b` device, `p` pipe, `s` socket.

## Move around

| Goal | Command |
| --- | --- |
| Where am I | `pwd` |
| Go home | `cd` or `cd ~` |
| Previous directory | `cd -` |
| Up one level | `cd ..` |
| Another user's home | `cd ~bob` |

## Hidden files

A name starting with `.` is hidden from plain `ls` and from `*` globs.

```bash
ls -la ~
ls -d ~/.*                      # only the hidden entries
find ~ -name '.*' -not -name '.' 2>/dev/null
```

Names can also hide by looking like something else: a trailing space (`todo.txt `), a name that is just
`...`, or a file named like a directory. `ls -b` and `cat -A` (below) reveal those.

## Read files

| Goal | Command |
| --- | --- |
| Print a file | `cat file` |
| Page through it | `less file` |
| First / last lines | `head -n 20 file`, `tail -n 20 file` |
| Line numbers | `cat -n file` or `nl file` |
| Show tabs, carriage returns and line ends | `cat -A file` |
| Print in reverse line order | `tac file` |
| What kind of file it is | `file file` |
| Hex view of the start | `xxd file \| head` |
| Readable text inside a binary | `strings -n 6 file` |

`cat -A` marks tabs as `^I`, Windows line endings as `^M` and each line end as `$`:

```text
a^Ib ^M$
```

A file that came from Windows has `\r` at line ends, which breaks exact matches. Strip it with
`tr -d '\r' < in.txt > out.txt`.

## Copy, move, rename, delete

| Goal | Command |
| --- | --- |
| Copy a file | `cp src dst` |
| Copy keeping times, mode and owner (when allowed) | `cp -p src dst` |
| Copy a whole tree with everything | `cp -a /srv/data ~/data-copy` |
| Move or rename | `mv old new` |
| Make nested directories | `mkdir -p ~/work/a/b` |
| Create an empty file or update its mtime | `touch file` |
| Delete a file | `rm file` |
| Delete a directory tree | `rm -r dir` |

On an investigation box, work on copies in your home directory. Copying or touching evidence changes its
access and change times.

## Symlinks

```bash
ls -l /usr/bin/python3                # python3 -> python3.12
readlink /usr/bin/python3            # one level: python3.12
readlink -f /usr/bin/python3         # final target: /usr/bin/python3.12
ln -s /srv/data/report.csv ~/report  # make a link
```

`ls -l` shows a link's own details. `stat -L file` and `ls -lL` show the target's.

## Sizes

| Goal | Command |
| --- | --- |
| Size of one file in bytes | `stat -c %s file` |
| Total size of a folder | `du -sh /srv/data` |
| Biggest items under a folder | `du -ah /srv/data \| sort -h \| tail` |
| Free space per filesystem | `df -h` |
| Count files in a tree | `find /srv/data -type f \| wc -l` |

`ls -l` and `stat -c %s` give the exact byte size. `du` gives disk blocks used, which is rounded up and
differs from the byte size.

## Find the newest or oldest file in a folder

```bash
ls -lt /srv/data | head -5                               # newest in one folder
find /srv/data -type f -printf '%T+ %p\n' | sort | tail -5 # newest in a whole tree
find /srv/data -type f -printf '%T+ %p\n' | sort | head -5 # oldest in a whole tree
```

Output of the `find` form:

```text
2026-11-03+14:05:00.0000000000 /srv/data/reports/q3.csv
```

## Compare files

| Goal | Command |
| --- | --- |
| Line differences | `diff old.txt new.txt` |
| Unified diff, easier to read | `diff -u old.txt new.txt` |
| Only say whether they differ | `cmp -s a b && echo same \|\| echo different` |
| First differing byte | `cmp a b` |
| Compare two folder trees | `diff -rq /srv/data /tmp/data-backup` |
| Same content, any name | `sha256sum a b` and compare hashes |

`diff -u` output: lines starting with `-` are only in the first file, `+` only in the second.

```text
 a
-b
+c
```

## Wildcards

| Pattern | Matches |
| --- | --- |
| `*.log` | Any name ending in `.log` (not hidden ones) |
| `app.log.?` | `app.log.1` to `app.log.9` |
| `app.log.[0-9]*` | `app.log.1`, `app.log.12.gz` |
| `{a,b}.txt` | `a.txt` and `b.txt` |
| `**/*.conf` | Any depth, after `shopt -s globstar` |

The shell expands wildcards before the command runs. Quote them (`'*.log'`) when you pass them to `find` or
`grep --include`, so the command does the matching.
