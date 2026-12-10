# Shell Environment and History

Reach for this when a question points at "your environment", a shell start-up file, or what someone typed:
reading environment variables, finding where they are set, and reading `.bash_history` with timestamps.

## Environment variables

| Goal | Command |
| --- | --- |
| All exported variables | `env` or `printenv` |
| One variable | `printenv HOME` or `echo "$HOME"` |
| Search them | `env \| grep -i -E 'flag\|key\|token\|pass'` |
| Every shell variable and function (long) | `set \| less` |
| Is it exported, and its exact value | `declare -p PATH` |
| Set for this shell and its children | `export API_URL=http://10.0.0.5` |
| Remove | `unset API_URL` |
| Run one command with a clean environment | `env -i bash -c 'env'` |
| Another process's environment (same user or root) | `tr '\0' '\n' < /proc/1234/environ` |

`env` hides nothing, but values can be long or encoded. If one looks like base64, decode it:
`printenv NOTE | base64 -d`.

## Where variables and aliases come from

Bash reads different files depending on how it starts:

| Shell type | Example | Files read, in order |
| --- | --- | --- |
| Login shell | SSH login, `su -`, `bash -l` | `/etc/profile` (which runs `/etc/profile.d/*.sh`), then the first that exists of `~/.bash_profile`, `~/.bash_login`, `~/.profile` |
| Interactive non-login | A new terminal tab, `bash` | `/etc/bash.bashrc`, then `~/.bashrc` |
| Non-interactive | `bash script.sh`, cron jobs | Only the file named in `$BASH_ENV`, if set |
| Every login (PAM) | Any login, any shell | `/etc/environment`, `/etc/security/pam_env.conf` |

On Debian, `~/.profile` usually sources `~/.bashrc`, so a login shell reads both.

Find where a variable is set:

```bash
grep -rn 'API_URL' /etc/environment /etc/profile /etc/profile.d/ /etc/bash.bashrc \
  ~/.bashrc ~/.profile ~/.bash_profile ~/.bash_login 2>/dev/null
```

Find where an alias or function comes from:

```bash
type ls               # ls is aliased to `ls --color=auto'
alias                 # all aliases
declare -F            # names of all functions
declare -f sudo       # the body of a function named sudo
bash -lixc exit 2>&1 | grep -n 'API_URL'   # trace every start-up line as it runs
```

New users get a copy of `/etc/skel` (`.bashrc`, `.profile`, ...) when their account is created, so a change
there reaches every future account.

## History settings

| Variable | Meaning | Typical value |
| --- | --- | --- |
| `HISTFILE` | Where history is saved | `~/.bash_history` |
| `HISTSIZE` | Commands kept in memory | `1000` |
| `HISTFILESIZE` | Lines kept in the file | `2000` |
| `HISTCONTROL` | `ignorespace`: lines starting with a space are not saved; `ignoredups`; `ignoreboth` = both | `ignoreboth` |
| `HISTTIMEFORMAT` | If set, bash saves a `#<epoch>` line before each command and shows times | `'%F %T '` |
| `HISTIGNORE` | Patterns not saved | `ls:pwd` |

Bash writes history to the file when the shell exits, not after each command. `history -a` writes it now.

## Your own history with times

```bash
HISTTIMEFORMAT='%F %T ' history | tail -20
```

```text
  101  2026-11-03 14:05:00 ls -la
  102  2026-11-03 14:06:00 sudo cat /etc/shadow
```

Times are shown in the shell's time zone. Use `TZ=UTC HISTTIMEFORMAT='%F %T ' history` to be sure of UTC.
Commands from before timestamps were turned on all show the time the history was loaded.

## Read someone else's history

History files are often readable by others when permissions are loose:

```bash
ls -la /home/*/.bash_history /root/.bash_history 2>/dev/null
cat /home/bob/.bash_history
sudo cat /home/bob/.bash_history         # when you have sudo
```

Other history files worth checking:

| File | What it records |
| --- | --- |
| `~/.bash_history` | bash commands |
| `~/.zsh_history` | zsh commands, often `: <epoch>:<duration>;command` |
| `~/.python_history` | Python REPL lines |
| `~/.mysql_history`, `~/.psql_history`, `~/.sqlite_history` | Database client input |
| `~/.lesshst` | Searches typed in `less` |
| `~/.viminfo` | Files edited and searches in vim |
| `~/.wget-hsts` | Hosts wget connected to over HTTPS |
| `~/.ssh/known_hosts` | Hosts this user connected to with SSH (may be hashed) |

```bash
find / -xdev -name '.*history' -type f 2>/dev/null
```

## Read `#<epoch>` lines in a history file

With `HISTTIMEFORMAT` set, the file looks like this:

```text
#1793714700
ls -la
#1793714760
sudo vi /etc/hosts
```

Each `#` line is the Unix time (seconds since 1970, UTC) of the command below it. Convert one:

```bash
date -u -d @1793714760 '+%F %T'      # 2026-11-03 14:06:00
```

Print the whole file with UTC times (works with gawk and with Debian's default mawk):

```bash
awk '/^#[0-9]+$/ {ts = substr($0, 2); next} {print strftime("%F %T", ts, 1), $0}' /home/bob/.bash_history
```

```text
2026-11-03 14:05:00 ls -la
2026-11-03 14:06:00 sudo vi /etc/hosts
```

Then filter: append `| grep sudo`, or `| grep -m1 'sudo'` for the first one.

Without awk's `strftime`, let bash load the file and print it:

```bash
HISTFILE=/home/bob/.bash_history TZ=UTC HISTTIMEFORMAT='%F %T ' bash -ic 'history -c; history -r; history'
```

The time of one command, from the file directly:

```bash
grep -B1 'sudo vi /etc/hosts' /home/bob/.bash_history | head -1 | tr -d '#' | xargs -I{} date -u -d @{} '+%F %T'
```

zsh history (`: 1793714700:0;ls -la`):

```bash
awk -F';' '{split($1, a, ":"); print strftime("%F %T", a[2], 1), $2}' ~/.zsh_history
```

## Look for secrets typed on the command line

People type passwords as arguments. Search history files for the usual shapes:

```bash
grep -nE -- '-p[^ ]|--password|PASSWORD=|sshpass|curl .*-u |://[^/ ]+:[^@ ]+@' /home/*/.bash_history 2>/dev/null
```

| Shape | Example |
| --- | --- |
| mysql with attached password | `mysql -u app -pS3cret db` |
| psql connection URL | `psql postgresql://app:S3cret@10.0.0.5/db` |
| curl basic auth | `curl -u admin:S3cret http://10.0.0.5/` |
| Environment assignment | `PGPASSWORD=S3cret psql -h 10.0.0.5` |
| sshpass | `sshpass -p S3cret ssh alice@10.0.0.5` |

## Signs that history was tampered with

| Sign | How to check |
| --- | --- |
| History file is a link to `/dev/null` | `ls -la ~/.bash_history` |
| History file is empty but the account is used | `wc -l /home/*/.bash_history` |
| `unset HISTFILE`, `HISTFILE=/dev/null`, `HISTSIZE=0` in start-up files | `grep -rn HIST /home/*/.bashrc /home/*/.profile /etc/profile.d/ /etc/bash.bashrc` |
| `history -c` or `rm .bash_history` in the history itself | `grep -nE 'history -c\|bash_history' ~/.bash_history` |
| Gaps in the `#<epoch>` sequence | Convert and read the times in order |

`HISTCONTROL=ignorespace` (often the default through `ignoreboth`) also means any command typed with a leading
space was never saved.
