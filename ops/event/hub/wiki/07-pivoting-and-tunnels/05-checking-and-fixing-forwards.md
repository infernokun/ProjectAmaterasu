# Checking and Fixing Forwards

Reach for this when a tunnel does not work: the forward will not start, the port is open but nothing comes back,
or a jump fails. Most problems show up as one of the messages below.

## Check that a forward works

Test in this order, from the side where the forward listens:

```bash
ss -tlnp | grep 15432                 # 1. is the local end listening, and which process owns it
nc -zv 127.0.0.1 15432                # 2. does it accept a connection
curl -v http://127.0.0.1:8080/        # 3. for web services: does the real service answer
```

```text
LISTEN 0  128  127.0.0.1:15432  0.0.0.0:*  users:(("ssh",pid=32,fd=5))
```

A listening port only proves the tunnel started. Step 3 proves the far end is reachable. `nc -zv` succeeding
while the application fails usually means the SSH server could not reach the target (see "connect failed" below).

For a SOCKS forward:

```bash
curl -v --socks5-hostname 127.0.0.1:1080 http://10.0.2.31/
```

For a remote forward, check on the SSH server: `ss -tlnp | grep 9000` there.

Run the tunnel in the foreground (no `-f`) while debugging, so its messages appear in your terminal. Add `-v` for
detail.

## Error messages and fixes

| Message | Cause | Fix |
| --- | --- | --- |
| `bind [127.0.0.1]:15432: Address already in use` | Something (often your earlier tunnel) already listens there | `ss -tlnp \| grep 15432`, kill the old one, or pick another port |
| `channel_setup_fwd_listener_tcpip: cannot listen to port: 15432` | Same as above | Same |
| `Could not request local forwarding.` | Same: the local port could not be opened | Same |
| `channel 2: open failed: administratively prohibited: open failed` | The SSH server has `AllowTcpForwarding no` (or `local`/`remote` only) | Use a different SSH server, or a relay (socat) on that host |
| `channel 2: open failed: connect failed: Connection refused` | Forward is fine; the target port is closed as seen from the SSH server | Check the target address and port; `localhost` means the SSH server itself |
| `channel 2: open failed: connect failed: No route to host` / `Connection timed out` | The SSH server cannot reach the target network | Choose an SSH server that sits on that network |
| `channel 2: open failed: connect failed: Name or service not known` (or `Temporary failure in name resolution`) | The SSH server cannot resolve the name | Use the IP address, or a name from the server's `/etc/hosts` |
| `Warning: remote port forwarding failed for listen port 9000` | `-R` refused: port in use on the server, or forwarding disabled | Pick another port; check `AllowTcpForwarding` |
| `Error: remote port forwarding failed for listen port 9000` | Same, with `ExitOnForwardFailure=yes` | Same |
| `stdio forwarding failed` | A `-J` jump host does not allow forwarding | Log in to the jump host and SSH onward from its shell |
| `Bad local forwarding specification` | Typo in `-L` | Format is `[bind:]port:host:hostport` |
| `bind [127.0.0.1]:80: Permission denied` | Ports below 1024 need root on most systems | Use a port above 1024 |
| `Permission denied (publickey,password)` | Wrong user, key or password for that hop | Check `-i`, the user name, and `IdentitiesOnly yes` |
| `Too many authentication failures` | The agent offered many keys before the right one | `-o IdentitiesOnly=yes -i key` |
| `WARNING: UNPROTECTED PRIVATE KEY FILE!` | Key file readable by others | `chmod 600 key` |
| `jumphost loop via ...` | The jump host and the target are the same host | Connect directly |
| `Host key verification failed.` | Changed or unknown host key with strict checking | For a rebuilt lab host: `ssh-keygen -R host` |

In curl, a failed forward often shows as exit code 56 ("Recv failure") or 97 (SOCKS proxy error): the local
port accepted the connection, then SSH closed it. Look at the SSH terminal for the matching `channel ... open
failed` line.

## Bind addresses and GatewayPorts

| Forward | Listens on by default | To listen on all addresses |
| --- | --- | --- |
| `-L 8080:...` | Your `127.0.0.1` | `-L 0.0.0.0:8080:...` or `-g` |
| `-D 1080` | Your `127.0.0.1` | `-D 0.0.0.0:1080` or `-g` |
| `-R 9000:...` | The server's `127.0.0.1` | Only if the server's `sshd_config` has `GatewayPorts yes` or `clientspecified` (then `-R 0.0.0.0:9000:...`) |

With `GatewayPorts no` on the server, `-R 0.0.0.0:9000:...` still listens on the server's `127.0.0.1` only, with no
error. Check with `ss -tln` on the server.

## Reading the server's settings

You can read, but not change, the SSH server's configuration on most lab hosts:

```bash
grep -riE 'AllowTcpForwarding|GatewayPorts|PermitOpen|PermitListen|AllowAgentForwarding|DisableForwarding' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/ 2>/dev/null
sshd -T 2>/dev/null | grep -E 'allowtcpforwarding|gatewayports|permitopen'   # effective values (needs root)
```

| Setting | Effect |
| --- | --- |
| `AllowTcpForwarding no` | No `-L`, `-R`, `-D` or `-J` through this server |
| `AllowTcpForwarding local` | Only `-L`, `-D` and `-J` |
| `AllowTcpForwarding remote` | Only `-R` |
| `PermitOpen host:port` | `-L`/`-D` only to the listed targets |
| `PermitListen port` | `-R` only on the listed ports |
| `GatewayPorts yes` | `-R` ports listen on all addresses |
| `DisableForwarding yes` | Turns off all forwarding |

In `sshd_config.d/`, files are read in name order and the first value for a setting wins.

## Clean up

```bash
ps -ef | grep -E 'ssh .*-[LRD] |socat' | grep -v grep   # what you left running
pkill -f 'ssh -f -N -L 15432'                           # stop one tunnel by its command line
kill %1                                                  # stop a job started with & in this shell
```

Stop tunnels you no longer need: a forgotten listener holds its port, and the next attempt fails with
"Address already in use".

## Quick checklist

1. Is the SSH login itself working? Try `ssh user@host true` first.
2. Is the local port free? `ss -tln | grep PORT`.
3. Is the target address right from the SSH server's point of view? Log in there and try
   `nc -zv TARGET PORT`.
4. Does the server allow forwarding? Read `sshd_config` and the `sshd_config.d/` files.
5. Are you testing on the right machine? `-L` and `-D` listen where you ran `ssh`; `-R` listens on the server.
