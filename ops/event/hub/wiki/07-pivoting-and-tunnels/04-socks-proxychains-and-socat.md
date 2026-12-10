# SOCKS, proxychains and socat

Reach for this when one forwarded port is not enough (you need to browse or scan several internal hosts through
a tunnel), or when SSH is not available on the middle host and you need a simple TCP relay.

## Start a SOCKS proxy with SSH

```bash
ssh -N -D 1080 alice@10.0.1.20          # 127.0.0.1:1080 on your side, exits from 10.0.1.20
ss -tlnp | grep 1080                    # confirm it is listening
```

Every connection made through `127.0.0.1:1080` leaves from `10.0.1.20`, so you reach whatever that host reaches.

## curl through SOCKS

| Goal | Command |
| --- | --- |
| Name resolved by the far side (use this) | `curl --socks5-hostname 127.0.0.1:1080 http://app01.internal/` |
| Same, as a proxy URL | `curl -x socks5h://127.0.0.1:1080 http://app01.internal/` |
| Name resolved locally | `curl --socks5 127.0.0.1:1080 http://10.0.2.31/` |
| Show headers and errors | `curl -v --socks5-hostname 127.0.0.1:1080 http://10.0.2.31:8080/` |

Use the `-hostname` (or `socks5h://`) form whenever you use internal names: your own machine cannot resolve
them, the far host can.

## proxychains: SOCKS for tools that do not support it

proxychains intercepts a program's TCP connections and sends them through the proxy.

```bash
proxychains4 -q curl http://10.0.2.31/
proxychains4 -q ssh bob@10.0.2.30
proxychains4 -q psql -h 10.0.2.30 -U reporter appdb
proxychains4 -q nc -zv 10.0.2.30 22
```

`-q` hides the per-connection log lines. The config is `/etc/proxychains4.conf` (or `~/.proxychains/proxychains.conf`,
or a file you pass with `-f`). The end of the file lists the proxies:

```text
strict_chain
proxy_dns
tcp_read_time_out 15000
tcp_connect_time_out 8000

[ProxyList]
socks5 127.0.0.1 1080
```

The port in `[ProxyList]` must match your `ssh -D` port. Without root you cannot edit `/etc`, so write your own:

```bash
cat > ~/pc.conf <<'CONF'
strict_chain
proxy_dns
[ProxyList]
socks5 127.0.0.1 1080
CONF
proxychains4 -q -f ~/pc.conf curl http://10.0.2.31/
```

Limits:

- TCP only: `ping` (ICMP) and UDP tools do not go through.
- Port scanners must use full TCP connections (`nmap -sT -Pn`), and scanning through a proxy is slow; check a
  few known ports instead of ranges.
- Statically linked programs (some Go tools) ignore proxychains.

## socat: a simple TCP relay

socat listens on one port and connects each client to a target. Use it on a host in the middle when SSH
forwarding is not available, or to expose a loopback-only service on a host you control.

```bash
# On the middle host: port 9000 here leads to db01's Postgres
socat TCP-LISTEN:9000,fork,reuseaddr TCP:10.0.2.30:5432
```

```text
 bastion ---> middle:9000 [socat] ---> 10.0.2.30:5432
```

| Option | Effect |
| --- | --- |
| `TCP-LISTEN:9000` | Listen on port 9000, all addresses |
| `TCP-LISTEN:9000,bind=127.0.0.1` | Listen on loopback only |
| `fork` | Handle more than one connection (without it socat exits after the first) |
| `reuseaddr` | Restart without "Address already in use" from old connections |
| `TCP:host:port` | Where to connect each client |
| `-d -d` | Print connection details, for debugging |

Run it in the background and stop it when done:

```bash
socat TCP-LISTEN:9000,fork,reuseaddr TCP:10.0.2.30:5432 &
kill %1          # or: pkill -f 'socat TCP-LISTEN:9000'
```

Ports below 1024 need root; pick a high port.

### Recognizing a relay someone left

```bash
ps -ef | grep -E 'socat|nc ' | grep -v grep
ss -tlnp | grep -E 'socat|nc'
```

```text
alice 412  1  0 10:00 ?  00:00:00 socat TCP-LISTEN:4444,fork,reuseaddr TCP:10.0.2.30:22
```

Read it as "connections to port 4444 on this host go to 10.0.2.30 port 22". Check `/etc/systemd/system/`,
crontabs and `/etc/rc.local` for how it starts at boot.

## Without socat

| Tool | Relay |
| --- | --- |
| ncat (from nmap) | `ncat -lk -p 9000 -c 'ncat 10.0.2.30 5432'` |
| Python 3 | Small script with `socket` and threads; slower to write |
| SSH to localhost | `ssh -N -L 0.0.0.0:9000:10.0.2.30:5432 you@127.0.0.1` on the middle host |

## Which tool when

| Situation | Choice |
| --- | --- |
| One service, you can SSH to a host that reaches it | `ssh -L` |
| Many hosts or ports behind one SSH host | `ssh -D` plus `curl --socks5-hostname` or proxychains |
| Need to log in further in | `ssh -J` |
| Inner host must reach something on your side | `ssh -R` |
| No SSH on the middle host, but you have a shell there | socat relay |
