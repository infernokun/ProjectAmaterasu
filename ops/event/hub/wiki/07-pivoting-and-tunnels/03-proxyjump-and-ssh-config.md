# ProxyJump and SSH Config

Reach for this when you have to hop through one or more hosts to log in somewhere (bastion, then app server,
then database host) and want one command instead of nested sessions, or want to save the hops in
`~/.ssh/config`.

## Jump with -J

```bash
ssh -J player@10.0.0.5 alice@10.0.1.20                          # through one host
ssh -J player@10.0.0.5,alice@10.0.1.20 bob@10.0.2.30           # through two, in order
ssh -J player@10.0.0.5:2222 alice@10.0.1.20                     # jump host on a non-standard port
```

```text
 you ==ssh==> 10.0.0.5 (jump) ==ssh==> 10.0.1.20 (jump) ==ssh==> 10.0.2.30 (target)
```

The SSH session to the target is end to end: each jump host only relays bytes. That means:

- Each hop authenticates with credentials you supply from your side (your keys and passwords), not with keys
  stored on the jump host.
- The jump host must allow TCP forwarding (`AllowTcpForwarding` not `no`).

If a key you need sits on a jump host, log in to that host and SSH onward from there instead, or copy the key to
your side if the lab intends you to use it.

`scp` and `sftp` take the same option:

```bash
scp -J player@10.0.0.5 alice@10.0.1.20:/srv/data/report.csv .
sftp -J player@10.0.0.5 alice@10.0.1.20
```

## Save hops in ~/.ssh/config

```text
Host bastion
    HostName 10.0.0.5
    User player
    Port 22

Host app
    HostName 10.0.1.20
    User alice
    ProxyJump bastion
    IdentityFile ~/.ssh/id_ed25519
    IdentitiesOnly yes

Host db
    HostName 10.0.2.30
    User bob
    ProxyJump bastion,app
    LocalForward 15432 127.0.0.1:5432
```

Now `ssh app` and `ssh db` do the jumps, and `ssh db` also opens the forward to Postgres on db's loopback.

| Keyword | Meaning |
| --- | --- |
| `Host` | Alias (or pattern like `10.0.1.*`) the block applies to |
| `HostName` | Real address or name |
| `User`, `Port` | Login name and SSH port |
| `ProxyJump` | Hosts to go through, comma-separated, in order |
| `IdentityFile` | Private key to offer |
| `IdentitiesOnly yes` | Offer only that key (avoids "Too many authentication failures") |
| `LocalForward 15432 127.0.0.1:5432` | Same as `-L 15432:127.0.0.1:5432` |
| `RemoteForward 9000 127.0.0.1:8000` | Same as `-R 9000:127.0.0.1:8000` |
| `DynamicForward 1080` | Same as `-D 1080` |
| `StrictHostKeyChecking accept-new` | Accept new host keys automatically, still refuse changed ones |
| `UserKnownHostsFile /dev/null` | Do not save host keys (lab hosts that get rebuilt) |

The first value found wins, so put specific `Host` blocks above general ones like `Host *`.

Check what ssh will do for an alias without connecting:

```bash
ssh -G db | grep -Ei '^(hostname|user|proxyjump|localforward) '
```

```text
user bob
hostname 10.0.2.30
proxyjump bastion,app
localforward 15432 [127.0.0.1]:5432
```

Use a config file other than the default with `ssh -F ./lab_config db`.

## Using keys

```bash
chmod 600 ~/.ssh/lab_key                       # ssh refuses keys readable by others
ssh -i ~/.ssh/lab_key alice@10.0.1.20
ssh -i ~/.ssh/lab_key -J player@10.0.0.5 alice@10.0.1.20
ssh-keygen -y -f ~/.ssh/lab_key                # print the public key (also tests a passphrase)
```

If the key has a passphrase and you will use it many times, load it once into an agent:

```bash
eval "$(ssh-agent)"
ssh-add ~/.ssh/lab_key
ssh-add -l
```

## Older systems: ProxyCommand

Clients older than OpenSSH 7.3 lack `-J`. The equivalent is:

```bash
ssh -o ProxyCommand='ssh -W %h:%p player@10.0.0.5' alice@10.0.1.20
```

```text
Host app
    HostName 10.0.1.20
    ProxyCommand ssh -W %h:%p bastion
```

`-W host:port` asks the jump host to connect its standard input and output to `host:port`. If the jump host
has `nc` and forwarding is disabled, some admins use `ProxyCommand ssh bastion nc %h %p` instead.

## Host keys

The first connection to each hop asks to confirm a fingerprint. In a lab where hosts get rebuilt you may see:

```text
@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@
@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @
```

For a lab host you know was rebuilt, remove the old entry and connect again:

```bash
ssh-keygen -R 10.0.1.20
ssh-keygen -R '[127.0.0.1]:2222'      # entries for non-standard ports look like this
```

Never ignore this warning for real systems.

## Copying files along the hops

```bash
scp -J player@10.0.0.5 ./tool.sh alice@10.0.1.20:/tmp/       # push through a jump
scp db:/var/log/app.log .                                    # with the config aliases above
ssh db 'cat /etc/os-release'                                 # run one command at the far end
ssh db 'tar -czf - /srv/data' > data.tgz                     # stream a folder back
```
