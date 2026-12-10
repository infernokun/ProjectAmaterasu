# Live Response

Reach for this on a running, possibly compromised Linux box: which processes are odd, what they connect to,
which files they hold open, and how to recover a binary or file that was deleted while still in use. Most
commands need root to see other users' processes, so use `sudo`.

## Ground rules

- Look before you touch. Killing a process destroys what `/proc` can still tell you, including deleted files.
- Save output as you go: `sudo ss -tanp > ~/ss.txt`, `ps auxf > ~/ps.txt`.
- Copy evidence to your home directory or `/tmp` before you open it with other tools.
- Never run a suspicious binary. Read it with `strings`, `xxd` or `file`.

## Processes

| Goal | Command |
| --- | --- |
| All processes as a tree | `ps auxf` |
| PID, parent, user, start time, full command | `ps -eo pid,ppid,user,lstart,cmd --forest` |
| Sorted by start time | `ps -eo pid,ppid,user,lstart,cmd --sort=start_time` |
| One process in detail | `ps -o pid,ppid,user,lstart,etime,args -p 1234` |
| Children of a process | `ps --ppid 1234 -o pid,args` |
| Tree with PIDs and arguments | `pstree -alp` (package psmisc) |
| Find by name | `pgrep -a nginx` |
| Top CPU users | `ps aux --sort=-%cpu \| head` |

Read `ps auxf` from the left edge of the command: children are indented under their parent with `\_`.

```text
root   812  ...  /usr/sbin/cron -f
root  1720  ...   \_ /usr/sbin/CRON -f
bob   1722  ...       \_ /bin/sh -c /home/bob/.local/sync.sh
```

## Look inside /proc/PID

Every process has a folder in `/proc`. These entries do not lie the way a process name can:

| Entry | What it tells you | Read it with |
| --- | --- | --- |
| `exe` | The program file actually running | `ls -l /proc/1234/exe` or `readlink /proc/1234/exe` |
| `cwd` | Its working directory | `ls -l /proc/1234/cwd` |
| `cmdline` | Its arguments (can be faked by the process) | `tr '\0' ' ' < /proc/1234/cmdline; echo` |
| `comm` | Short name (can be changed by the process) | `cat /proc/1234/comm` |
| `environ` | Environment at start | `sudo tr '\0' '\n' < /proc/1234/environ` |
| `fd/` | Open files, sockets and pipes | `sudo ls -l /proc/1234/fd` |
| `status` | Name, state, PPid, Uid, Gid | `grep -E '^(Name\|State\|PPid\|Uid\|Gid)' /proc/1234/status` |
| `maps` | Loaded libraries and mapped files | `awk '{print $6}' /proc/1234/maps \| sort -u` |

```bash
p=1234
sudo ls -l /proc/$p/exe /proc/$p/cwd
sudo tr '\0' ' ' < /proc/$p/cmdline; echo
sudo ls -l /proc/$p/fd
```

## Spot a disguised process

Compare what the process claims (`cmdline`, `comm`) with what runs (`exe`).

| Red flag | Check |
| --- | --- |
| Name in brackets like a kernel thread, but it has a program file | Real kernel threads have PPID 2 and no `exe` link |
| Command line says one program, `exe` points to another | `readlink /proc/PID/exe` vs `cat /proc/PID/cmdline` |
| Runs from `/tmp`, `/var/tmp`, `/dev/shm` or a hidden folder | `sudo ls -l /proc/*/exe 2>/dev/null \| grep -E '/tmp/\|/dev/shm/\|/\.'` |
| `exe` ends in `(deleted)` | See below |
| A web or service account running a shell or network tool | `ps -o pid,user,args -u svc-web` |
| `sshd: user@notty` with no matching SSH connection | Match its PID against `sudo ss -tnp` |

Fake kernel threads: list bracketed processes whose parent is not PID 2.

```bash
ps -eo pid,ppid,user,args | awk 'NR == 1 || ($4 ~ /^\[/ && $2 != 2 && $1 != 2)'
sudo readlink /proc/<pid>/exe       # a real kernel thread prints nothing
```

Zombie processes (`[sh] <defunct>`) also show in brackets; they are finished processes, not threads.

## Network connections

| Goal | Command |
| --- | --- |
| Listening TCP and UDP ports, with processes | `sudo ss -tulpn` |
| All TCP connections, with processes | `sudo ss -tanp` |
| Established only | `sudo ss -tnp state established` |
| UDP sockets (listeners show as UNCONN) | `sudo ss -uanp` |
| Connections to one remote port | `sudo ss -tnp '( dport = :443 )'` |
| Everything one process has open on the network | `sudo ss -tanp \| grep 'pid=1234,'` |
| Same with lsof | `sudo lsof -nP -i`, `sudo lsof -nP -i :8080`, `sudo lsof -nP -a -p 1234 -i` |
| Routes and gateway | `ip route` |
| Recently seen neighbors | `ip neigh` |
| Name lookups configured | `cat /etc/hosts /etc/resolv.conf` |

Reading `ss -tanp`:

```text
State  Recv-Q Send-Q Local Address:Port  Peer Address:Port Process
ESTAB  0      0      10.0.0.5:51234      203.0.113.9:8443  users:(("pkgcheck",pid=1234,fd=3))
LISTEN 0      128    0.0.0.0:9000        0.0.0.0:*         users:(("python3",pid=987,fd=4))
```

- `Peer Address:Port` is the remote end. For an outbound connection, the port after the peer address is the
  remote port.
- `0.0.0.0` or `*` in Local Address means listening on every interface; `127.0.0.1` only locally.
- The process column shows the name the process gave itself. Confirm with `readlink /proc/PID/exe`.
- `-n` keeps numbers; without it, `ss` shows service names such as `:https`.

Without `ss` or `lsof`, read `/proc/net/tcp` (addresses and ports in hex, IPv4 bytes reversed):

```bash
cat /proc/net/tcp
printf '%d\n' 0x1F90        # port 8080
```

State `0A` is LISTEN, `01` is ESTABLISHED.

## Find hostnames and settings a process uses

```bash
sudo tr '\0' '\n' < /proc/1234/environ
sudo strings -n 6 /proc/1234/exe | grep -iE 'http|\.com|\.net|[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+|token|key'
sudo ls -l /proc/1234/fd            # config or log files it has open
```

## Deleted programs that are still running

When a program file is deleted while it runs, the process keeps it, and `/proc/PID/exe` still reads it.

```bash
sudo ls -l /proc/*/exe 2>/dev/null | grep '(deleted)'
```

```text
lrwxrwxrwx 1 root root 0 Nov  3 14:05 /proc/1234/exe -> /usr/local/bin/pkgcheck (deleted)
```

Recover it:

```bash
sudo cp /proc/1234/exe ~/pkgcheck.recovered
sudo chown "$(id -un)" ~/pkgcheck.recovered
sha256sum ~/pkgcheck.recovered
strings -n 6 ~/pkgcheck.recovered | less
```

Package upgrades also leave `(deleted)` on long-running daemons (the old version was replaced). Check whether
the same path exists again and belongs to a package: `ls -l /usr/sbin/cron; dpkg -S /usr/sbin/cron`.

## Deleted files that are still open

A deleted log, script or data file lives on as long as any process holds it open.

```bash
sudo lsof +L1                                                    # open files with no name left
sudo find /proc/[0-9]*/fd -lname '*(deleted)' -printf '%p -> %l\n' 2>/dev/null
```

```text
/proc/2210/fd/3 -> /var/tmp/cache-17.log (deleted)
```

Copy it out through the fd link:

```bash
sudo cp /proc/2210/fd/3 ~/cache-17.log.recovered
```

A running bash script is held open too: bash keeps the script on file descriptor 255. If the script was
deleted, `sudo cat /proc/<bash pid>/fd/255` prints it.

## lsof quick reference

| Goal | Command |
| --- | --- |
| Everything a process has open | `sudo lsof -p 1234` |
| Who has a file open | `sudo lsof /var/log/app.log` |
| Who has anything open under a folder | `sudo lsof +D /srv/data` |
| Network sockets only | `sudo lsof -nP -i` |
| Deleted but open | `sudo lsof +L1` |

In the `FD` column, `cwd` is the working directory, `txt` the program file, `mem` mapped libraries, and
`3u`, `4w` are numbered descriptors (`r` read, `w` write, `u` both).

## Cross-check with scheduled jobs

A process that keeps coming back after you kill it is restarted by something: a parent shell loop, cron,
a systemd unit with `Restart=always`, or a timer. Look at its parent (`ps -o ppid= -p PID`), then go through
the "Persistence Locations Checklist" sheet.

## A quick triage snapshot

Paste this to save a snapshot of the box to your home directory:

```bash
out=~/triage-$(date -u +%Y%m%dT%H%M%SZ); mkdir -p "$out"
sudo ps auxf > "$out/ps.txt"
sudo ss -tanp > "$out/ss-tcp.txt"; sudo ss -uanp > "$out/ss-udp.txt"
sudo ls -l /proc/*/exe 2>/dev/null > "$out/exe.txt"
sudo find /proc/[0-9]*/fd -lname '*(deleted)' -printf '%p -> %l\n' 2>/dev/null > "$out/deleted-open.txt"
ip a > "$out/ip.txt"; ip route >> "$out/ip.txt"
ls "$out"
```
