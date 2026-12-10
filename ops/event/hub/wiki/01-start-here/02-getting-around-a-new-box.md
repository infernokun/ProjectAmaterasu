# Getting Around a New Box

Reach for this right after you log in to a lab machine: a few commands tell you who you are, what the box is,
and where to start looking. It also covers finding help for a command when you forget its flags.

## The first two minutes

Run these in order. Most labs leave a README in your home directory, and the login banner often says where to
start.

```bash
whoami
id
hostname
ls -la ~
cat ~/README* 2>/dev/null
sudo -l
```

| Goal | Command |
| --- | --- |
| Your username | `whoami` |
| Your UID, primary group and every group you are in | `id` |
| Machine name | `hostname` |
| Kernel and architecture | `uname -a` |
| Distribution and version | `cat /etc/os-release` |
| IP addresses, short form | `ip -br a` |
| IP addresses, full | `ip a` |
| Default gateway and routes | `ip route` |
| Everything in your home, including hidden files | `ls -la ~` |
| What sudo lets you run | `sudo -l` |
| The login banner again | `cat /etc/motd` |
| Who else is logged in | `w` or `who` |
| Disk usage per filesystem | `df -h` |
| Running processes | `ps aux` |

## Read id output

```text
uid=1001(alice) gid=1001(alice) groups=1001(alice),27(sudo),1005(devs)
```

- `uid` is your user. `gid` is your primary group, used for new files.
- `groups` lists every group you belong to. A group you did not expect is a hint: look for files owned by it
  with `find / -group devs 2>/dev/null`.
- Group changes made after you logged in only show up in a new login shell. Log out and back in, or check
  `getent group devs`.

## Read sudo -l output

```text
User alice may run the following commands on box01:
    (root) NOPASSWD: /usr/bin/systemctl restart app.service
    (ALL : ALL) ALL
```

| Line | Meaning |
| --- | --- |
| `(root) NOPASSWD: /usr/bin/systemctl restart app.service` | You may run exactly that command as root, without a password |
| `(ALL : ALL) ALL` | You may run anything as anyone; sudo asks for your own password |
| `Sorry, user alice may not run sudo` | No sudo rights at all |
| `sudo: command not found` | sudo is not installed on this box |

When you have full sudo, prefix commands that hit permission errors: `sudo find / -name '*.key'`. To get a root
shell for a long session, `sudo -i`. Type `exit` to drop back.

## Look around the filesystem

| Where | What usually lives there |
| --- | --- |
| `/home/<user>` | Users' files, dotfiles, shell history |
| `/root` | Root's home (needs root) |
| `/etc` | System configuration: accounts, services, cron, SSH |
| `/var/log` | Logs |
| `/srv`, `/opt` | Site data and add-on software |
| `/tmp`, `/var/tmp`, `/dev/shm` | Scratch space anyone can write |
| `/usr/local/bin`, `/usr/local/sbin` | Locally installed programs, not from packages |

```bash
ls -la /srv /opt
ls -lt /var/log | head
find /home -maxdepth 2 -type f -name '.*' 2>/dev/null
```

## Check which tools the box has

Lab boxes are minimal. Before you plan around a tool, check that it exists:

```bash
for t in file xxd strings less lsof ss ps unzip 7z; do command -v "$t" >/dev/null || echo "missing: $t"; done
```

| Missing | Use instead |
| --- | --- |
| `less` | `more`, or `head -n 50` / `tail -n 50` |
| `xxd` | `od -A x -t x1z file \| head` |
| `file` | Look at the first bytes: `head -c 16 file \| od -c` |
| `strings` | `grep -aoE '[[:print:]]{6,}' file` |
| `vim` | `nano` |
| `netstat` | `ss -tulpn` |
| `ifconfig` | `ip a` |

You can also copy a file to Kali (see "Connecting to a Lab") and use Kali's tools there.

## Get help on a command

| Goal | Command | Where it works |
| --- | --- | --- |
| Short usage and flags | `ls --help`, `tar --help \| less` | Almost everywhere |
| Practical examples | `tldr tar` | Kali (needs network for the first update) |
| The full manual | `man find`, then `/` to search, `q` to quit | Kali; minimal lab boxes often have no man pages |
| Search manuals by keyword | `apropos checksum` or `man -k checksum` | Kali |
| Help for a shell builtin | `help cd`, `help history` | Any bash |
| What a name really runs | `type ll`, `command -v python3` | Any bash |
| Where a program file lives | `which sshd`, `whereis sshd` | Any box |

Search inside long help text with grep:

```bash
find --help | grep -i newer
tar --help | grep -- '--list'
```

A good habit: work out a command on Kali, where `man` and `tldr` work, then run it on the lab box.

## Know which shell and paths you have

```bash
echo "$SHELL"
echo "$PATH"
pwd
cd -
```

- `pwd` prints where you are; `cd` with no argument goes home; `cd -` goes back to the previous folder.
- If a command is "not found" but you know where it is, run it by full path, for example
  `/usr/sbin/getcap`. Programs in `/usr/sbin` are often missing from a normal user's `PATH`.

## Do not get lost in output

- Add `2>/dev/null` to hide "Permission denied" noise: `find / -name todo.txt 2>/dev/null`.
- Pipe long output into `less` or `head`: `ps aux | less`.
- Save output to a file in your home to read later: `find / -perm -4000 2>/dev/null > ~/suid.txt`.

## Stay inside your lab

Your lab copy is yours to explore. The event servers and hub services are off limits. If a question seems to
need something outside the lab, re-read the question or ask in #help on Chat.
