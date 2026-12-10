# Persistence Locations Checklist

Reach for this when a box was compromised and you must list every way the intruder can come back. Work down
the sections; each one names the files to read and the command that shows what is unusual. Most checks need
root, so use `sudo` if you have it.

## A fast way to spot what does not belong

Two questions find most planted files: "is it from a package?" and "when did it change?"

```bash
dpkg -S /etc/cron.daily/logsync        # "no path found matching pattern" = not from any package
dpkg --verify                          # package files whose content (5), mode (M) or owner (U/G) changed
find /etc /usr /var/spool /root /home -xdev -newermt '2026-11-01' -type f 2>/dev/null | sort
```

`dpkg --verify` output: `??5??????   /usr/bin/ls` means the file's checksum no longer matches the package.
A `c` before the path marks a config file, which admins edit legitimately.

For a real package file, `dpkg -S` prints the owning package, for example `passwd: /usr/bin/passwd`.

## Accounts

| Check | Command |
| --- | --- |
| Every UID 0 account (only `root` should appear) | `awk -F: '$3 == 0 {print $1}' /etc/passwd` |
| System accounts (UID 1-999) with a real shell | `awk -F: '$3 > 0 && $3 < 1000 && $7 !~ /(nologin\|false\|sync)$/ {print $1, $7}' /etc/passwd` |
| Duplicate UIDs | `cut -d: -f3 /etc/passwd \| sort -n \| uniq -d` |
| Accounts with no password | `sudo awk -F: '$2 == "" {print $1}' /etc/shadow` |
| Members of admin groups | `getent group sudo adm root wheel` |
| Recently changed account files | `ls -l --time-style=full-iso /etc/passwd /etc/shadow /etc/group /etc/sudoers` |
| Accounts added after the base image | Compare with `/etc/passwd-` (the previous copy) using `diff /etc/passwd- /etc/passwd` |

## Cron

| Location | Format | Runs as |
| --- | --- | --- |
| `/etc/crontab` | `m h dom mon dow user command` | The user field |
| `/etc/cron.d/*` | `m h dom mon dow user command` | The user field |
| `/etc/cron.hourly/`, `cron.daily/`, `cron.weekly/`, `cron.monthly/` | Executable scripts, run by `run-parts` | root |
| `/var/spool/cron/crontabs/<user>` | `m h dom mon dow command` (no user field) | That user |

```bash
cat /etc/crontab
ls -la /etc/cron.d /etc/cron.hourly /etc/cron.daily /etc/cron.weekly /etc/cron.monthly
sudo ls -la /var/spool/cron/crontabs/
sudo cat /var/spool/cron/crontabs/*            # every user's crontab
sudo crontab -l -u bob                         # one user's crontab
crontab -l                                     # your own
grep -rnE 'curl|wget|nc |bash -i|/dev/tcp|base64' /etc/crontab /etc/cron* 2>/dev/null
```

- `run-parts` runs only names made of letters, digits, `_` and `-`. A script named `backup.sh` in
  `cron.daily` never runs. `run-parts --test /etc/cron.daily` lists what will run.
- Debian's cron also skips files in `/etc/cron.d` whose names contain a dot.
- Lines are easy to hide: check for very long lines (`awk 'length > 200' file`) and use `cat -A` to see
  carriage returns.

Cron time fields:

| Field | Range | Example | Meaning |
| --- | --- | --- | --- |
| minute | 0-59 | `*/5` | Every 5 minutes |
| hour | 0-23 | `3` | At 03:xx |
| day of month | 1-31 | `1` | On the 1st |
| month | 1-12 | `*` | Every month |
| day of week | 0-7 (0 and 7 = Sunday) | `1-5` | Monday to Friday |

`30 2 * * * root /usr/local/bin/sync.sh` runs at 02:30 every day. `@reboot` runs at every boot.

## anacron

anacron runs daily, weekly and monthly jobs that a powered-off machine missed.

```bash
cat /etc/anacrontab
ls -la /var/spool/anacron/
```

```text
# period(days)  delay(min)  job-identifier  command
1               5           cron.daily      run-parts --report /etc/cron.daily
7               10          cron.weekly     run-parts --report /etc/cron.weekly
```

The third column is the job identifier. Anything beyond the stock `cron.daily`, `cron.weekly` and
`cron.monthly` lines deserves a look.

## at jobs (one-time)

```bash
sudo atq                                # job number, due time, queue, owner
sudo at -c 3 | tail -20                 # the script of job 3 (the end is the actual command)
sudo ls -la /var/spool/cron/atjobs/     # the job files themselves
```

`atq` works even when `atd` is not running. Job file names encode the due time: the last 8 hex digits are
minutes since 1970 (UTC).

```bash
date -u -d @$(( 16#01c82a4d * 60 )) '+%F %H:%M'     # file a0000101c82a4d -> 2026-11-03 14:05
```

## systemd services and timers

Unit files live in (highest priority first): `/etc/systemd/system/`, `/run/systemd/system/`,
`/usr/local/lib/systemd/system/`, `/usr/lib/systemd/system/` (also `/lib/systemd/system/`). User units live in
`~/.config/systemd/user/` and `/etc/systemd/user/`.

| Goal | Command |
| --- | --- |
| Enabled units | `systemctl list-unit-files --state=enabled` |
| Timers and next run | `systemctl list-timers --all` |
| A unit with all its drop-ins, as systemd sees it | `systemctl cat ssh.service` |
| What starts at boot (links) | `ls -la /etc/systemd/system/*.wants/` |
| Drop-in overrides | `ls -la /etc/systemd/system/*.d/ /usr/lib/systemd/system/*.d/ 2>/dev/null` |
| Every command any unit runs | `grep -rn '^Exec' /etc/systemd/system/ /usr/lib/systemd/system/ 2>/dev/null` |
| Units not from a package | `for f in /etc/systemd/system/*.service; do dpkg -S "$f" >/dev/null 2>&1 \|\| echo "$f"; done` |

If `systemctl` does not work (a container or an offline image), read the files directly:

```bash
ls -la /etc/systemd/system/multi-user.target.wants/
readlink -f /etc/systemd/system/multi-user.target.wants/*.service
cat /etc/systemd/system/metrics.timer /etc/systemd/system/metrics.service
find / -xdev -path '*systemd*' -name '*.conf' -path '*.d/*' 2>/dev/null     # every drop-in
```

What to look for in a unit:

| Directive | Why it matters |
| --- | --- |
| `ExecStart=`, `ExecStartPre=`, `ExecStartPost=`, `ExecStop=` | The commands it runs. A drop-in can add extra ones to a stock service |
| `User=` | Who it runs as (root if missing) |
| `OnCalendar=`, `OnBootSec=`, `OnUnitActiveSec=` (timers) | When it fires. `OnUnitActiveSec=10min` = every 10 minutes |
| `Unit=` (timers) | Which service the timer starts (default: same name, `.service`) |
| `WantedBy=` | Which target enables it at boot |
| `Restart=always` | Comes back if killed |

## Older boot hooks

| Location | Check |
| --- | --- |
| `/etc/rc.local` | `cat /etc/rc.local` (runs at boot as root if executable) |
| SysV init scripts | `ls -la /etc/init.d/ /etc/rc*.d/` and `dpkg -S` each unknown one |
| udev rules | `grep -rn 'RUN' /etc/udev/rules.d/ /usr/lib/udev/rules.d/ 2>/dev/null` |
| Kernel modules loaded at boot | `cat /etc/modules; ls /etc/modules-load.d/` |
| Login messages (run as root at every SSH login) | `ls -la /etc/update-motd.d/` |

A udev rule with `RUN+="/path"` and `ACTION=="add"` on `SUBSYSTEM=="net"` runs at every boot when the network
interface appears.

## Library preloading

| Location | Check |
| --- | --- |
| `/etc/ld.so.preload` | Should not exist on a normal Debian box. Every program loads the libraries it lists |
| `LD_PRELOAD` in environment files | `grep -rn LD_PRELOAD /etc/environment /etc/profile /etc/profile.d/ /etc/bash.bashrc /home/*/.bashrc /root/.bashrc 2>/dev/null` |
| Extra library paths | `cat /etc/ld.so.conf /etc/ld.so.conf.d/*` |
| Libraries loaded into a running process | `awk '{print $6}' /proc/1234/maps \| grep '\.so' \| sort -u` |

```bash
cat /etc/ld.so.preload 2>/dev/null
ls -la /usr/local/lib/
```

## PAM

PAM modules run on every login, `su`, `sudo` and `passwd`.

```bash
grep -rn 'pam_exec' /etc/pam.d/
grep -rhv '^\s*#' /etc/pam.d/common-* | grep -v '^\s*$'
ls -la /usr/lib/x86_64-linux-gnu/security/ /lib/x86_64-linux-gnu/security/ 2>/dev/null
```

- `pam_exec.so expose_authtok /path/script` hands the typed password to a script. On a `password` line in
  `common-password`, it sees every new password set with `passwd`.
- A `pam_*.so` module that `dpkg -S` does not know is suspect.

## Shell start-up hooks

| Location | Runs for |
| --- | --- |
| `/etc/profile`, `/etc/profile.d/*.sh` | Every login shell |
| `/etc/bash.bashrc` | Every interactive bash |
| `~/.bashrc`, `~/.profile`, `~/.bash_profile`, `~/.bash_login`, `~/.bash_logout` | That user |
| `/etc/skel/` | Copied into every **new** account's home |
| `/etc/environment` | Every PAM login |

What to grep for:

```bash
grep -rnE 'PROMPT_COMMAND|trap .*DEBUG|alias (sudo|su|ssh)=|^ *(sudo|su|ssh) *\(\)|function (sudo|su|ssh)|base64|curl|wget|/dev/tcp|nohup|LD_PRELOAD' \
  /etc/profile /etc/profile.d/ /etc/bash.bashrc /etc/skel/ /root/.bashrc /root/.profile /home/*/.bashrc /home/*/.profile 2>/dev/null
```

- `PROMPT_COMMAND` runs before every prompt. `trap '...' DEBUG` runs before every command.
- A function or alias named `sudo` can capture the password the user types.
- Encoded payloads (`echo ... | base64 -d | bash`) are common. Decode them, don't run them:
  `echo 'Y3VybCAt...' | base64 -d`.

## SSH

| Check | Command |
| --- | --- |
| Every authorized_keys file | `sudo find / -xdev -name 'authorized_keys*' 2>/dev/null` |
| Keys with forced commands or options | `sudo grep -rnE '^[^#]*(command=\|environment=\|from=)' /root/.ssh /home/*/.ssh` |
| Fingerprints of every key in a file | `sudo ssh-keygen -lf /root/.ssh/authorized_keys` |
| Where sshd reads keys from | `sudo sshd -T \| grep -i authorizedkeys` |
| Every non-comment line, incl. included files | `grep -rnE '^\s*[^#[:space:]]' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/` |
| Per-login scripts | `ls -la /etc/ssh/sshrc /root/.ssh/rc /home/*/.ssh/rc 2>/dev/null` |

`ssh-keygen -lf` prints one line per key, matching the `SHA256:` form most key registers use:

```text
256 SHA256:onBNPIMdKTq111c9Xj9uvKIsF/6AKFOhY+KAmBYVHNg alice@example.com (ED25519)
```

Key options to recognize:

```text
command="/usr/local/bin/backup",no-pty,from="10.0.0.0/24" ssh-ed25519 AAAA... bob
```

`command=` forces that program whatever the client asks for. `from=` limits source addresses.
`AuthorizedKeysFile` in `sshd_config` can list extra files (for example `.ssh/authorized_keys /etc/ssh/keys/%u`),
which is an easy place to hide a key.

## SUID, SGID and capabilities

```bash
find / -xdev -perm -4000 -type f -exec ls -l {} + 2>/dev/null     # SUID
find / -xdev -perm -2000 -type f -exec ls -l {} + 2>/dev/null     # SGID
/usr/sbin/getcap -r / 2>/dev/null                                 # file capabilities
```

- A shell (`bash`, `dash`, `sh`) or interpreter copied somewhere with SUID root is a root backdoor. Compare
  hashes with the real one: `sha256sum /tmp/.fonts-cache/sh /bin/bash`.
- For each SUID file, `dpkg -S` tells you whether a package installed it.
- Capabilities to worry about on an interpreter or shell: `cap_setuid`, `cap_setgid`, `cap_dac_override`,
  `cap_sys_admin`, `cap_sys_ptrace`. Normal example: `/usr/bin/ping cap_net_raw=ep`.

## sudo rules

```bash
sudo cat /etc/sudoers
sudo ls -la /etc/sudoers.d/
sudo grep -rnE '^\s*[^#[:space:]]|^#include' /etc/sudoers /etc/sudoers.d/
sudo -l -U bob              # what bob may run
```

Watch for `NOPASSWD`, `ALL` on the command side, rules for service accounts, and programs that can start a
shell (editors, pagers, `find`, interpreters, `tar`, `env`). Remember: `#include` and `@includedir` lines are
directives, not comments.

## Other places

| Location | Why |
| --- | --- |
| Web roots (`/var/www`, `/srv/www`) | Recently added `.php`/`.jsp` files: `find /var/www -newermt '2026-11-01' -type f` |
| `/tmp`, `/var/tmp`, `/dev/shm` | Dropped tools, often under hidden names like `.cache` or `...` |
| `/usr/local/bin`, `/usr/local/sbin`, `/opt` | Tools not from packages |
| Git hooks in deployed repos | `find / -xdev -path '*/.git/hooks/*' ! -name '*.sample' 2>/dev/null` |
| Running processes | See the "Live Response" sheet; started processes outlive deleted files |
