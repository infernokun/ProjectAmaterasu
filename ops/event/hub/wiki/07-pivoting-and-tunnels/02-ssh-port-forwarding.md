# SSH Port Forwarding: -L, -R and -D

Reach for this when a service in your lab is reachable only from an inner host (or only on that host's
`127.0.0.1`) and you need to use it from the bastion or your laptop. SSH can carry the connection for you.

## Which forward do I need

| You want | Use | Shape |
| --- | --- | --- |
| Reach one inner service from where you are | `-L` local forward | your port -> SSH server -> target |
| Let an inner host reach a port on your side | `-R` remote forward | server's port -> back through SSH -> target on your side |
| Reach many inner hosts and ports with one tunnel | `-D` dynamic (SOCKS) | your SOCKS port -> SSH server -> anywhere it can reach |

Add `-N` to run only the tunnel (no remote shell) and `-f` to put it in the background after login.

## Local forward (-L)

```text
ssh -L [bind_address:]LOCAL_PORT:TARGET_HOST:TARGET_PORT user@SSH_SERVER
```

`TARGET_HOST` is resolved and contacted by the SSH server, not by you.

```text
 you (bastion)                    app01 (SSH server)                 db01
 127.0.0.1:15432  ==== ssh ====>  connects to 10.0.2.30:5432  ---->  postgres :5432
```

```bash
# Postgres on db01, reachable only from app01
ssh -N -L 15432:10.0.2.30:5432 alice@10.0.1.20
# in another terminal on the same machine:
psql -h 127.0.0.1 -p 15432 -U reporter appdb
```

A service bound to the SSH server's own loopback is reached with `localhost` as the target:

```text
 you                             app01
 127.0.0.1:3000  ==== ssh ====>  127.0.0.1:3000 (dashboard, local only)
```

```bash
ssh -N -L 3000:127.0.0.1:3000 alice@10.0.1.20
curl http://127.0.0.1:3000/
```

Several forwards in one connection:

```bash
ssh -N -L 3000:127.0.0.1:3000 -L 15432:10.0.2.30:5432 alice@10.0.1.20
```

By default the local port listens on `127.0.0.1` only. To let other hosts use it, give an explicit bind
address, `-L 0.0.0.0:3000:127.0.0.1:3000`, or add `-g`.

## Remote forward (-R)

```text
ssh -R [bind_address:]REMOTE_PORT:TARGET_HOST:TARGET_PORT user@SSH_SERVER
```

The SSH server listens on `REMOTE_PORT`; connections to it travel back through the tunnel, and your side
connects them to `TARGET_HOST:TARGET_PORT`.

```text
 you (bastion)                         app01 (SSH server)
 127.0.0.1:8000 (your web server) <====== ssh ====== 127.0.0.1:9000 on app01
                                                     app01 users connect here
```

```bash
# Serve a file from the bastion to app01, which cannot reach the bastion directly
python3 -m http.server 8000 --bind 127.0.0.1 &
ssh -N -R 9000:127.0.0.1:8000 alice@10.0.1.20
# on app01:
curl -O http://127.0.0.1:9000/tool.sh
```

The remote port binds to the server's `127.0.0.1` unless the server's `sshd_config` has `GatewayPorts yes` (or
`clientspecified`).

### Recognizing a remote forward someone else left

On the SSH server, a remote forward looks like a listener owned by `sshd`:

```text
$ ss -tlnp
LISTEN 0 128 127.0.0.1:2222 0.0.0.0:* users:(("sshd",pid=812,fd=9))
```

On the client side, the process list shows the command: `ssh -N -R 2222:10.0.2.30:22 alice@gw01`. Read it as
"port 2222 on gw01 leads to 10.0.2.30:22, through this client". `autossh` in front of it means it reconnects
automatically.

## Dynamic forward (-D): a SOCKS proxy

```text
ssh -D [bind_address:]LOCAL_PORT user@SSH_SERVER
```

```text
 you                                app01 (SSH server)
 127.0.0.1:1080 (SOCKS) == ssh ==>  connects wherever each client asks:
                                    10.0.2.30:5432, 10.0.2.31:80, ...
```

```bash
ssh -N -D 1080 alice@10.0.1.20
curl --socks5-hostname 127.0.0.1:1080 http://10.0.2.31/
```

Tools that do not speak SOCKS can be wrapped with proxychains (see "SOCKS, proxychains and socat").

## Chaining through two hosts

Forward through a jump host in one command with `-J` (see "ProxyJump and SSH Config"):

```bash
# From the bastion, through app01, to a web page that only db01 can see on its own loopback
ssh -N -J alice@10.0.1.20 -L 8443:127.0.0.1:443 bob@10.0.2.30
```

Or nest forwards: first forward a local port to the second host's SSH port, then SSH through it.

```bash
ssh -N -L 2222:10.0.2.30:22 alice@10.0.1.20 &        # 127.0.0.1:2222 now reaches db01:22
ssh -p 2222 bob@127.0.0.1                            # log in to db01 through the tunnel
```

## From your laptop through the bastion

The same commands work from Kali, with the bastion as the SSH server:

```bash
# Kali: http://127.0.0.1:8080 shows an internal web app
ssh -N -L 8080:10.0.1.20:80 player@BASTION -p PORT
```

Use the bastion address and port from your lab's connection details.

## Control the tunnel

| Goal | How |
| --- | --- |
| Run in background | `ssh -f -N -L ...` |
| Stop a background tunnel | `pkill -f 'ssh -f -N -L 8080'` or `kill PID` from `ps -ef \| grep 'ssh -'` |
| Add a forward to an open session | Press Enter, then `~C`, then type `-L 8080:127.0.0.1:80` (OpenSSH 9.2+ needs `-o EnableEscapeCommandline=yes` when you connect) |
| List forwards in an open session | Enter, then `~#` |
| Fail instead of continuing if a forward cannot bind | `-o ExitOnForwardFailure=yes` |
| Keep an idle tunnel alive | `-o ServerAliveInterval=30` |

The `~` escapes work only at the start of a line in an interactive session (press Enter first).
