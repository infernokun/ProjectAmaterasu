# Hardening Review

Reach for this when you audit a Linux server against a checklist: SSH settings, password policy, sudo,
listening services, file permissions, kernel settings and cron. The key skill is finding the value that is
**actually in effect**, which is not always the first one you see.

## SSH daemon: the effective settings

`sshd -T` prints the configuration sshd would use, after every `Include` file. It needs root.

```bash
sudo sshd -T | grep -iE '^(port|permitrootlogin|passwordauthentication|permitemptypasswords|maxauthtries|pubkeyauthentication|authorizedkeysfile|x11forwarding|allowusers|allowgroups|clientaliveinterval|logingracetime) '
```

```text
port 22
permitrootlogin yes
maxauthtries 6
authorizedkeysfile .ssh/authorized_keys
```

Find which file set a value:

```bash
grep -rniE '^\s*maxauthtries' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/
grep -niE '^\s*include' /etc/ssh/sshd_config
```

- **In sshd_config the first value wins**, unlike most config files. Debian puts
  `Include /etc/ssh/sshd_config.d/*.conf` at the top, so drop-in files (read in name order) override the
  main file, and `10-x.conf` beats `50-y.conf`.
- `Match` blocks change settings for some users or addresses. Test one case:
  `sudo sshd -T -C user=alice,host=pc1.example.com,addr=10.0.0.9 | grep permitrootlogin`.
- Check the syntax after a change: `sudo sshd -t` (silent means OK).

| Setting | Hardened value |
| --- | --- |
| `PermitRootLogin` | `no` (or `prohibit-password`) |
| `PasswordAuthentication` | `no` where keys are used |
| `PermitEmptyPasswords` | `no` |
| `MaxAuthTries` | 4 or less |
| `X11Forwarding` | `no` |
| `LoginGraceTime` | 60 or less |
| `AllowUsers` / `AllowGroups` | Set, listing who may log in |

## Password policy

Three places control passwords. Check all three.

| File | Controls | Applies to |
| --- | --- | --- |
| `/etc/login.defs` | `PASS_MAX_DAYS`, `PASS_MIN_DAYS`, `PASS_WARN_AGE`, `UMASK`, `ENCRYPT_METHOD` | Accounts created **after** the change |
| `/etc/shadow` fields 4 to 8 | Min, max, warn, inactive, expiry for each account | Existing accounts |
| `/etc/pam.d/common-password` and `/etc/security/pwquality.conf` | Length and complexity of new passwords | Every password change |

```bash
grep -E '^\s*(PASS_|UMASK|ENCRYPT_METHOD)' /etc/login.defs
grep -n 'pam_pwquality\|pam_cracklib\|pam_unix' /etc/pam.d/common-password
grep -rnE '^\s*[^#[:space:]]' /etc/security/pwquality.conf /etc/security/pwquality.conf.d/ 2>/dev/null
sudo chage -l alice
```

```text
password  requisite  pam_pwquality.so retry=3 minlen=12
```

Options on the PAM line override `pwquality.conf`. `minlen` counts characters, but credits (`dcredit`,
`ucredit` etc.) can let shorter passwords pass when they are positive.

`chage -l` turns the shadow fields into dates:

```text
Last password change                : Nov 03, 2026
Password expires                    : Feb 01, 2027
Account expires                     : never
Maximum number of days between password change : 90
```

`passwd -S alice` gives one line: `alice P 2026-11-03 0 90 7 -1`, where the second field is `P` (usable
password), `L` (locked) or `NP` (no password).

## Review an exported shadow file

When you get a copy of `/etc/shadow` instead of the live system:

```bash
awk -F: '$2 == "" {print "no password:", $1}' shadow.txt
awk -F: '$2 ~ /^[!*]/ {print "locked or no login:", $1}' shadow.txt
awk -F: -v d="$(( $(date -u -d 2026-11-15 +%s) / 86400 ))" '$8 != "" && $8 <= d {print "expired:", $1}' shadow.txt
awk -F: '$5 != "" && $5 > 90 {print "max age too long:", $1, $5}' shadow.txt
```

An account is closed if its hash starts with `!` or `*`, or its expiry (field 8) is in the past. Use the
date of the export, not today, as "now".

## sudo

```bash
sudo -l                                  # your rules
sudo -l -U bob                           # bob's rules (root only)
sudo visudo -c                           # syntax check of sudoers and every included file
sudo grep -rnE '^\s*[^#[:space:]]|^#include' /etc/sudoers /etc/sudoers.d/
getent group sudo
```

| Pattern | Problem |
| --- | --- |
| `bob ALL=(ALL) NOPASSWD: ALL` | Full root without a password |
| `%devs ALL=(root) /usr/bin/vim` | Editors, pagers, `less`, `find`, `awk`, interpreters and `tar` can start a root shell |
| `svc-web ALL=(ALL) ...` | Service accounts should not have sudo |
| Rule naming a script writable by the user | The user can change what runs as root |
| A wildcard in arguments (`/usr/bin/cat /var/log/*`) | `*` can match `../` and extra arguments |

GTFOBins on the home page lists which programs can escape to a shell. Files in `/etc/sudoers.d/` whose names
contain a `.` or end in `~` are ignored by sudo.

## Listening services and configured ports

What listens now:

```bash
sudo ss -tulpn
```

What is configured to listen, even if it is not running now:

```bash
grep -rniE '^\s*(port|listen|bind)\b' /etc/*.conf /etc/*/*.conf 2>/dev/null
systemctl list-sockets --all
grep -rn 'ListenStream\|ListenDatagram' /etc/systemd/system/ /usr/lib/systemd/system/ 2>/dev/null
ls -la /etc/systemd/system/sockets.target.wants/
```

A `.socket` unit makes systemd listen on a port and start the service on the first connection, so `ss` may
show `systemd` as the listener.

## File permission checks

| Check | Command |
| --- | --- |
| World-writable files | `sudo find / -xdev -type f -perm -0002 2>/dev/null` |
| World-writable dirs without sticky bit | `sudo find / -xdev -type d -perm -0002 ! -perm -1000 2>/dev/null` |
| Files with no owner / group | `sudo find / -xdev \( -nouser -o -nogroup \) -printf '%U:%G %p\n' 2>/dev/null` |
| SUID/SGID files | `sudo find / -xdev -type f -perm /6000 2>/dev/null \| sort` |
| Private SSH keys readable by others | `sudo find / -xdev -name 'id_*' ! -name '*.pub' -type f -perm /077 -printf '%m %u %p\n' 2>/dev/null` |
| authorized_keys entries with no options at all (so no `from=`) | `sudo grep -rnE '^(ssh-\|ecdsa-\|sk-)' /home/*/.ssh/authorized_keys /root/.ssh/authorized_keys` |
| Home directories open to others | `ls -ld /home/*` |

Compare SUID files to an approved baseline (one path per line):

```bash
sudo find / -xdev -type f -perm -4000 2>/dev/null | sort > /tmp/suid-now.txt
sort suid-baseline.txt > /tmp/suid-base.txt
comm -23 /tmp/suid-now.txt /tmp/suid-base.txt      # on the box but not approved
```

## umask

```bash
grep -E '^\s*UMASK' /etc/login.defs
grep -rn 'umask' /etc/profile /etc/profile.d/ /etc/bash.bashrc /etc/pam.d/ 2>/dev/null
umask
```

`pam_umask` applies the `login.defs` value at login, then `/etc/profile` and `/etc/profile.d/*.sh` run. A
`umask 022` in any of those overrides the stricter `UMASK 027`. The last one to run wins; `umask` in a new
login shell shows the result.

## Kernel settings (sysctl)

```bash
sysctl net.ipv4.ip_forward
sysctl -a 2>/dev/null | grep -E 'ip_forward|accept_redirects|send_redirects|accept_source_route|rp_filter|log_martians|tcp_syncookies|icmp_echo_ignore_broadcasts|randomize_va_space|suid_dumpable|dmesg_restrict|kptr_restrict|protected_(hard|sym)links'
```

| Key | Hardened value |
| --- | --- |
| `net.ipv4.ip_forward` | `0` (unless the box is a router) |
| `net.ipv4.conf.all.accept_redirects`, `net.ipv6.conf.all.accept_redirects` | `0` |
| `net.ipv4.conf.all.send_redirects` | `0` |
| `net.ipv4.conf.all.accept_source_route` | `0` |
| `net.ipv4.conf.all.rp_filter` | `1` |
| `net.ipv4.conf.all.log_martians` | `1` |
| `net.ipv4.tcp_syncookies` | `1` |
| `net.ipv4.icmp_echo_ignore_broadcasts` | `1` |
| `kernel.randomize_va_space` | `2` |
| `fs.suid_dumpable` | `0` |
| `kernel.dmesg_restrict` | `1` |
| `fs.protected_hardlinks`, `fs.protected_symlinks` | `1` |

The live value can differ from the files (in containers, many keys are read-only and come from the host).
To work out what the files set at boot:

- `sysctl --system` reads `/etc/sysctl.d/`, `/run/sysctl.d/`, `/usr/local/lib/sysctl.d/` and
  `/usr/lib/sysctl.d/` as one list sorted by file name. A file in `/etc/sysctl.d/` replaces a same-named file in
  the other folders.
- Files apply in name order, so for the same key the **last** file wins: `99-x.conf` beats `10-y.conf`.
- `/etc/sysctl.conf`, if present, is applied after all of them.

```bash
grep -HE '^\s*net\.ipv4\.ip_forward' /usr/lib/sysctl.d/*.conf /etc/sysctl.d/*.conf /etc/sysctl.conf 2>/dev/null
```

```bash
# Every key's final value from the files, in apply order (later lines win)
for f in $(ls /usr/lib/sysctl.d/*.conf /usr/local/lib/sysctl.d/*.conf /run/sysctl.d/*.conf /etc/sysctl.d/*.conf 2>/dev/null \
           | xargs -n1 basename | sort -u); do
  for d in /etc/sysctl.d /run/sysctl.d /usr/local/lib/sysctl.d /usr/lib/sysctl.d; do
    [ -f "$d/$f" ] && { grep -E '^\s*[a-z]' "$d/$f"; break; }
  done
done | tr -d ' ' | awk -F= '{v[$1]=$2} END {for (k in v) print k "=" v[k]}' | sort
```

Add `/etc/sysctl.conf` at the end if it exists. Keys may be written with `/` instead of `.`
(`net/ipv4/ip_forward`); normalize with `tr / .` before comparing.

## Cron permissions

| Check | Command |
| --- | --- |
| Cron files owned by root, not group/world writable | `ls -la /etc/crontab /etc/cron.d/ /etc/cron.*/` |
| Any cron file writable by group or others | `sudo find /etc/cron* /var/spool/cron -perm /022 -type f -printf '%m %u:%g %p\n'` |
| Who may use `crontab` | `cat /etc/cron.allow /etc/cron.deny 2>/dev/null` |
| Scripts that root's cron jobs run | See below |

A root job is only as safe as the script it runs. List every absolute path in the system crontabs and check
owner and mode:

```bash
sudo cat /etc/crontab /etc/cron.d/* /var/spool/cron/crontabs/root 2>/dev/null \
  | grep -v '^\s*#' | grep -oE '(^|[[:space:]])/[^[:space:];&|]+' | tr -d ' \t' | sort -u \
  | xargs -r sudo stat -c '%a %U:%G %n' 2>/dev/null
```

Red flags: a script owned by a non-root user, or a group or others digit of 2, 3, 6 or 7 in its mode (writable
by the group or by everyone).
Also check the directory holding it: a writable directory lets anyone replace the file.
