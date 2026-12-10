# Network Recon on a Linux Box

Reach for this when you land on a Linux host and need to know its addresses, which networks it can reach, what is
listening, and what it is talking to. Most of these work without root; some show more with `sudo`.

## Addresses and interfaces

| Goal | Command |
| --- | --- |
| All interfaces and addresses | `ip a` (`ip addr show`) |
| Short form, one line each | `ip -br a` |
| IPv4 only | `ip -4 a` |
| One interface | `ip a show eth1` |
| Link state and MAC addresses | `ip -br link` |
| Older tool | `ifconfig -a` (if installed) |
| Host name | `hostname`, `hostname -I` (all addresses) |

```text
$ ip -br a
lo               UNKNOWN        127.0.0.1/8 ::1/128
eth0@if12        UP             10.0.0.5/24
eth1@if14        UP             10.0.1.5/24
```

Two or more non-loopback interfaces means the host sits on several networks: it can reach hosts that your own
machine cannot. `/24` is the size of each network (here `10.0.1.0` to `10.0.1.255`).

## Routes

```bash
ip route                 # routing table
ip -br route             # short
ip route get 10.0.2.30   # which interface and gateway would be used for one address
```

```text
default via 10.0.0.1 dev eth0
10.0.0.0/24 dev eth0 proto kernel scope link src 10.0.0.5
10.0.1.0/24 dev eth1 proto kernel scope link src 10.0.1.5
10.0.2.0/24 via 10.0.1.1 dev eth1
```

| Line | Meaning |
| --- | --- |
| `default via X` | Everything not listed goes to gateway X |
| `NET dev IF ... scope link` | Directly attached network |
| `NET via GW dev IF` | A network reached through another router: a hint that more hosts exist there |

Without `ip`: `cat /proc/net/route` (hex, little-endian) or `route -n` / `netstat -rn` if installed.

## Neighbors: hosts this box has talked to recently

```bash
ip neigh                 # ARP cache: IP, interface, MAC, state
cat /proc/net/arp        # same, without iproute2
```

`REACHABLE` and `STALE` entries are real hosts on the local networks. `FAILED` means nothing answered.

## Listening ports and connections

| Goal | Command |
| --- | --- |
| Listening TCP and UDP with processes | `ss -tulnp` |
| All TCP connections, numeric | `ss -tanp` |
| Established only | `ss -tnp state established` |
| Connections to one port | `ss -tnp '( dport = :22 or sport = :22 )'` |
| Everything (TCP, UDP, both states) | `ss -tunap` |
| Older tool | `netstat -tulnp`, `netstat -anp` |
| No ss or netstat | `cat /proc/net/tcp` (hex addresses and ports) |

```text
$ ss -tlnp
State   Recv-Q  Send-Q  Local Address:Port  Peer Address:Port  Process
LISTEN  0       128     0.0.0.0:22          0.0.0.0:*          users:(("sshd",pid=41,fd=3))
LISTEN  0       5       127.0.0.1:8000      0.0.0.0:*          users:(("python3",pid=88,fd=3))
```

| Flag | Meaning |
| --- | --- |
| `-t` / `-u` | TCP / UDP |
| `-l` | Listening sockets only |
| `-n` | Numbers, not names |
| `-p` | Show the process (other users' processes need root) |
| `-a` | Listening and connected |

`127.0.0.1:PORT` listens only for local connections; `0.0.0.0:PORT` or `*:PORT` accepts from any network.
A service on `127.0.0.1` is reachable from elsewhere only through a forward or relay (see "Reaching Internal Hosts").

## Names and name resolution

```bash
cat /etc/hosts                 # static names: often lists other lab hosts
cat /etc/resolv.conf           # DNS servers and search domains
getent hosts app01             # resolve a name the way programs do (hosts file, then DNS)
getent ahosts app01            # all addresses
cat /etc/nsswitch.conf | grep hosts
```

`dig` and `nslookup` may not be installed; `getent hosts` always is.

## Test reachability

| Goal | Command |
| --- | --- |
| Is a TCP port open | `nc -zv 10.0.1.20 22` |
| Several ports | `nc -zv 10.0.1.20 22 80 443` |
| A port range, quick timeout | `nc -zv -w 1 10.0.1.20 20-25` |
| No nc: bash only | `timeout 2 bash -c '</dev/tcp/10.0.1.20/22' && echo open` |
| Web server answer and headers | `curl -v http://10.0.1.20/` |
| Only the status code | `curl -s -o /dev/null -w '%{http_code}\n' http://10.0.1.20/` |
| Read a service banner | `nc -v 10.0.1.20 22` (Ctrl+C to quit) |
| Ping | `ping -c 3 10.0.1.20` |
| Path to a host | `traceroute -n 10.0.2.30` or `tracepath -n 10.0.2.30` |

A container or host may block ICMP: a failed ping does not mean the host is down. Test a TCP port.

```text
$ nc -zv 10.0.1.20 22
Connection to 10.0.1.20 22 port [tcp/ssh] succeeded!
$ nc -zv 10.0.1.20 9001
nc: connect to 10.0.1.20 port 9001 (tcp) failed: Connection refused
```

"Connection refused" means the host is up and the port is closed. A long wait and "timed out" usually means a
firewall dropped the packets or the host is not there.

## Find hosts on a local network

Only within your own lab network:

```bash
# Ping each address once, in parallel, and print the ones that answer
for i in $(seq 1 254); do (ping -c 1 -W 1 10.0.1.$i >/dev/null 2>&1 && echo "10.0.1.$i up") & done; wait

# One TCP port across the subnet
for i in $(seq 1 254); do (timeout 1 bash -c "</dev/tcp/10.0.1.$i/22" 2>/dev/null && echo "10.0.1.$i:22 open") & done; wait
```

Then check `ip neigh` again: hosts that answered ARP appear even if they ignored the ping.

## Clues left on the box

```bash
cat ~/.ssh/known_hosts ~/.ssh/config 2>/dev/null    # hosts this user has connected to
cat ~/.bash_history 2>/dev/null | grep -E 'ssh|scp|curl|nc|socat'
grep -r 'http://\|https://' /etc/*.conf ~/.config 2>/dev/null | head
env | grep -i proxy
```

`known_hosts` lines may be hashed (start with `|1|`); `ssh-keygen -F 10.0.1.20` checks whether one host is in it.

## Processes with network activity

```bash
ss -tnp state established     # who is connected where
ps -ef --forest               # parent/child processes; look for nc, socat, ssh -L/-R, python servers
ls -l /proc/*/exe 2>/dev/null | grep -E 'nc|socat|ssh'
cat /proc/PID/cmdline | tr '\0' ' '; echo   # full command line of a process
```
