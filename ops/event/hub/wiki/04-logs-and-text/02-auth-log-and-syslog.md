# auth.log, syslog and journalctl

Reach for this for SSH logins, password guessing, sudo use and other system events on Linux: `/var/log/auth.log`
(Debian/Ubuntu), `/var/log/secure` (RHEL family), `/var/log/syslog`, `/var/log/messages`, or the systemd journal.

## Where the logs are

| Log | Contents |
| --- | --- |
| `/var/log/auth.log` | sshd, sudo, su, login, PAM (Debian, Ubuntu, Kali) |
| `/var/log/secure` | Same on RHEL, CentOS, Rocky, Fedora |
| `/var/log/syslog` or `/var/log/messages` | General system messages, cron, services |
| `/var/log/wtmp`, `/var/log/btmp` | Binary login records: read with `last -f` and `lastb -f` |
| `/var/log/lastlog` | Last login per user: `lastlog` |
| journal | `journalctl` (systems with systemd-journald) |

Rotated copies sit next to them (`auth.log.1`, `auth.log.2.gz`); see "Rotated and Compressed Logs".

## The sshd lines that matter

```text
Dec 10 10:00:01 web01 sshd[1201]: Failed password for invalid user admin from 203.0.113.9 port 40122 ssh2
Dec 10 10:00:03 web01 sshd[1201]: Failed password for root from 203.0.113.9 port 40124 ssh2
Dec 10 10:00:04 web01 sshd[1203]: Invalid user test from 198.51.100.4 port 5555
Dec 10 10:00:09 web01 sshd[1205]: Accepted password for alice from 203.0.113.9 port 40130 ssh2
Dec 10 10:07:00 web01 sshd[1301]: Accepted publickey for bob from 10.0.0.5 port 50000 ssh2: ED25519 SHA256:...
Dec 10 10:09:12 web01 sshd[1205]: pam_unix(sshd:session): session closed for user alice
```

| Message | Meaning |
| --- | --- |
| `Failed password for USER` | Wrong password for an account that exists |
| `Failed password for invalid user USER` | Wrong password, and the account does not exist |
| `Invalid user USER from IP` | Connection named an account that does not exist (logged once per attempt) |
| `Accepted password for USER` | Successful password login |
| `Accepted publickey for USER` | Successful key login; the key fingerprint follows |
| `session opened for user USER` | PAM session start (also printed by sudo, su, cron) |
| `Disconnected from` / `Connection closed by` | End of a connection, often before authentication |
| `maximum authentication attempts exceeded` | Too many tries in one connection |

The number in `sshd[1205]` is the process ID. All lines with the same PID belong to one connection, which is
how you tie a login to its session close: `grep 'sshd\[1205\]' auth.log`.

## Rank guessing sources

```bash
# Failed passwords per source IP
grep 'Failed password' auth.log | grep -oE 'from [0-9.]+' | awk '{print $2}' | sort | uniq -c | sort -rn | head

# Same, without depending on field positions (works for every sshd message)
grep 'Failed password' auth.log | awk '{for (i = 1; i <= NF; i++) if ($i == "from") print $(i+1)}' | sort | uniq -c | sort -rn

# Which user names were tried
grep -oE 'Failed password for (invalid user )?[^ ]+' auth.log | awk '{print $NF}' | sort | uniq -c | sort -rn

# Invalid (non-existent) user names
grep -oP 'Invalid user \K\S+' auth.log | sort | uniq -c | sort -rn
```

## Find successful logins

```bash
# Every successful login: date, time, user, source
grep -E 'Accepted (password|publickey|keyboard-interactive)' auth.log |
  awk '{for (i = 1; i <= NF; i++) {if ($i == "for") u = $(i+1); if ($i == "from") ip = $(i+1)}; print $1, $2, $3, u, ip}'

# First successful login from one address
grep 'Accepted' auth.log | grep -m1 'from 203\.0\.113\.9 '

# Addresses that failed AND later succeeded
grep 'Accepted' auth.log | grep -oE 'from [0-9.]+' | sort -u > /tmp/ok.txt
grep 'Failed password' auth.log | grep -oE 'from [0-9.]+' | sort -u | comm -12 - /tmp/ok.txt
```

## Count attempts before the first success

```bash
# Failures from one IP before its first Accepted line
awk '/from 203\.0\.113\.9 / && /Failed password/ {n++}
     /from 203\.0\.113\.9 / && /Accepted/ {print n+0; exit}' auth.log
```

If the log is rotated, join the files in time order first (oldest first) and pipe them into the same awk.

## sudo and su lines

```text
Dec 10 10:05:00 web01 sudo:    alice : TTY=pts/0 ; PWD=/home/alice ; USER=root ; COMMAND=/usr/bin/cat /etc/shadow
Dec 10 10:06:00 web01 sudo:      bob : user NOT in sudoers ; TTY=pts/1 ; PWD=/home/bob ; USER=root ; COMMAND=/bin/bash
Dec 10 10:06:30 web01 sudo:    alice : 3 incorrect password attempts ; TTY=pts/0 ; PWD=/home/alice ; USER=root ; COMMAND=/bin/su
Dec 10 10:07:00 web01 su: (to root) alice on pts/0
```

| Goal | Command |
| --- | --- |
| Every sudo command | `grep 'COMMAND=' auth.log` |
| Who ran what | `grep 'COMMAND=' auth.log \| sed -E 's/.*sudo: +([^ ]+) :.*COMMAND=(.*)/\1 \2/'` |
| Refused sudo (not in sudoers) | `grep 'NOT in sudoers' auth.log` |
| Wrong sudo password | `grep -E 'incorrect password attempt' auth.log` |
| su to another user | `grep -E ' su(\[[0-9]+\])?: ' auth.log` |

sudo logs the attempt even when it refuses it, so a refused command still shows its `COMMAND=`.

## Account changes

```bash
grep -E 'useradd|userdel|usermod|groupadd|passwd\[|chpasswd|new user|new group' auth.log
```

## Time order and the timestamp

Classic syslog lines start `Dec 10 10:00:01` with no year and no time zone; the zone is the host's local time.
Newer rsyslog setups write ISO 8601: `2025-12-10T10:00:01.123456+00:00`. See "Time and Timestamps" for
converting either to UTC.

```bash
head -1 auth.log; tail -1 auth.log            # time span of the file
awk '{print $1, $2}' auth.log | uniq -c        # lines per day (classic format)
awk '$3 >= "10:00:00" && $3 < "11:00:00"' auth.log   # time window inside one day (classic format)
```

## journalctl

On systemd hosts the same events are in the journal.

| Goal | Command |
| --- | --- |
| sshd messages | `journalctl -u ssh` (Debian/Ubuntu) or `journalctl -u sshd` (RHEL) |
| By program name instead of unit | `journalctl -t sshd` or `journalctl -t sudo` |
| Time window | `journalctl -u ssh --since "2025-12-10 10:00" --until "2025-12-10 11:00"` |
| Relative time | `journalctl --since "1 hour ago"` or `--since today` |
| ISO timestamps with zone | `journalctl -u ssh -o short-iso` |
| UTC timestamps | `journalctl -u ssh -o short-iso --utc` |
| Full precision | `journalctl -o short-iso-precise` |
| No pager, for piping | `journalctl -u ssh --no-pager` |
| Newest first | `journalctl -r` |
| Follow live | `journalctl -f -u ssh` |
| Only errors and worse | `journalctl -p err` |
| One boot | `journalctl -b` (current), `journalctl --list-boots` |
| Read a copied journal directory | `journalctl -D /srv/evidence/journal` |
| Read one journal file | `journalctl --file system.journal` |
| JSON for jq | `journalctl -u ssh -o json --no-pager \| jq -r '.MESSAGE'` |

`--since` and `--until` are read in the local time zone unless you add `UTC`, for example
`--since "2025-12-10 10:00:00 UTC"`.

```bash
journalctl -u ssh --no-pager -o short-iso --utc | grep 'Failed password' | grep -oE 'from [0-9.]+' | sort | uniq -c | sort -rn
```

## last and lastb

```bash
last -F                       # logins with full dates, from /var/log/wtmp
last -F -f /srv/evidence/wtmp # a copied wtmp file
lastb -F                      # failed logins from /var/log/btmp (needs root)
last -F alice                 # one user
last reboot                   # reboot times
```

## syslog for everything else

```bash
grep -i cron /var/log/syslog | tail                    # scheduled jobs that ran
grep -E 'CRON\[[0-9]+\]: \([^)]+\) CMD' /var/log/syslog # cron commands with the user in parentheses
awk '{print $5}' /var/log/syslog | sed 's/\[.*//; s/:$//' | sort | uniq -c | sort -rn | head   # noisiest programs
```

In classic syslog, `$4` is the host name and `$5` is the program with its PID, for example `sshd[1201]:`.
