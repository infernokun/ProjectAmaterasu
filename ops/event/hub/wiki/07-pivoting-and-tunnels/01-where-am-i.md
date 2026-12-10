# Where Am I: Mapping the Lab from the Bastion

Reach for this right after you log in to the bastion (or any host in your lab) and need to find the internal
hosts you were asked to reach: which networks this box is on, which hosts it knows about, and how its users got
around. Everything here reads the box you are on; it does not change anything.

## The five-minute checklist

```bash
hostname; id                              # which box, which user
ip -br a                                  # interfaces and addresses
ip route                                  # networks reachable directly or via a gateway
ip neigh                                  # hosts seen recently on local networks
cat /etc/hosts                            # names for lab hosts
cat /etc/resolv.conf                      # DNS server and search domain
ls -la ~ ~/.ssh                           # your files and SSH material
cat ~/.ssh/config ~/.ssh/known_hosts 2>/dev/null
tail -50 ~/.bash_history 2>/dev/null
ss -tlnp                                  # what listens on this box
```

## Interfaces tell you the networks

```text
$ ip -br a
lo        UNKNOWN  127.0.0.1/8
eth0      UP       10.0.0.5/24
eth1      UP       10.0.1.5/24
```

Each address with its `/prefix` is a network this box sits on. Your own laptop probably reaches only the first
one; the others are the internal side. `eth1` above means `10.0.1.0/24` is reachable from here.

## Routes tell you about networks one hop further

```text
$ ip route
default via 10.0.0.1 dev eth0
10.0.0.0/24 dev eth0 scope link
10.0.1.0/24 dev eth1 scope link
10.0.2.0/24 via 10.0.1.1 dev eth1
```

`10.0.2.0/24 via 10.0.1.1` says another network exists behind the router `10.0.1.1`. The bastion can send
packets there directly if that router allows them; if not, a host on `10.0.1.0/24` may be the next jump.

## Names and neighbors

```bash
cat /etc/hosts                  # often maps lab host names to addresses
getent hosts app01              # resolve a name the way programs do
ip neigh                        # IP, interface and MAC of recently contacted hosts
```

Docker-based labs usually resolve container names through the DNS server in `/etc/resolv.conf`; try
`getent hosts NAME` with the host names the lab text gives you.

## SSH clues

| File | What it tells you |
| --- | --- |
| `~/.ssh/config` | Saved host aliases, users, ports, jump hosts and forwards |
| `~/.ssh/known_hosts` | Hosts this account has connected to (may be hashed) |
| `~/.ssh/id_*` | Private keys you can use (only use keys you were given or found in your lab) |
| `~/.ssh/authorized_keys` | Keys allowed to log in to this account |
| `/etc/ssh/ssh_config`, `/etc/ssh/ssh_config.d/` | System-wide client settings |

```bash
ssh-keygen -F 10.0.1.20                   # is this host in known_hosts (works with hashed entries)
ssh-keygen -l -f ~/.ssh/id_ed25519.pub    # fingerprint of a key
ssh -G app01 | grep -Ei '^(hostname|user|port|proxyjump|identityfile) '   # what ssh would use for an alias
```

`ssh -G NAME` prints the final settings for a host after reading every config file, without connecting.

## Shell history and notes

```bash
grep -hE 'ssh |scp |sftp |curl |wget |nc |socat |mysql |psql ' ~/.bash_history ~/.zsh_history 2>/dev/null | sort -u
ls -la ~ /opt /srv 2>/dev/null
find / -maxdepth 4 \( -iname 'readme*' -o -iname '*notes*' -o -iname '*.txt' \) -readable 2>/dev/null | grep -vE '^/(proc|sys|usr/share|usr/lib)' | head -30
```

Admins leave `README` files, scripts with host names, and cron jobs that connect elsewhere:

```bash
crontab -l 2>/dev/null; ls /etc/cron.d/ 2>/dev/null && cat /etc/cron.d/* 2>/dev/null
grep -rIl -E '10\.[0-9]+\.[0-9]+\.[0-9]+' /etc /opt /srv 2>/dev/null | head
```

## What is already connected or listening

```bash
ss -tnp state established     # live connections and their processes
ss -tlnp                      # listeners: a 127.0.0.1 port may be an existing tunnel
ps -ef | grep -E 'ssh|socat|nc|autossh' | grep -v grep
```

A process like `ssh -L ...`, `ssh -R ...` or `socat TCP-LISTEN:...` is a forward someone set up; its command line
shows where it leads.

## Test what you found

```bash
nc -zv 10.0.1.20 22                         # TCP port open?
timeout 2 bash -c '</dev/tcp/10.0.1.20/22' && echo open   # same without nc
curl -s -m 5 -o /dev/null -w '%{http_code}\n' http://10.0.1.20/
ssh -o ConnectTimeout=5 alice@10.0.1.20     # log in, if you have credentials for it
```

Busybox systems (Alpine) have a smaller `nc`: use `nc -z -v -w 2 HOST PORT`, or the `/dev/tcp` trick under `bash`
if bash exists. `ss` may be missing; `netstat -tln` or `cat /proc/net/tcp` work instead.

## Draw the map

Write it down as you go; it saves time later:

```text
laptop --ssh--> bastion 10.0.0.5 / 10.0.1.5
                   |
                   +-- 10.0.1.0/24: app01 10.0.1.20 (ssh; a web app on its localhost only)
                   |
                   +-- via 10.0.1.1 --> 10.0.2.0/24: db01 10.0.2.30 (reachable only from app01?)
```

Then pick the tool: a direct connection, a jump (`ssh -J`), a port forward (`ssh -L`), or a SOCKS proxy
(`ssh -D`). The next pages cover each.

Stay inside the networks your lab gives you. The event's other systems and the internet are out of scope.
