## Situation
You are in the DMZ of a small company. From the bastion you can see one other machine, `jump`, which runs the ops team's wiki. Behind `jump` is the core network, which nothing in the DMZ can reach. Your job: get from the bastion to the machine on the core network, one hop at a time.

## Objectives
- Read the ops wiki on `jump` and take what it leaks.
- Log in to `jump`, find out what is on the core network, and get in there too.
- Five answers along the way.

## Getting in
Log in to the bastion with the SSH command on the lab card (it includes the port), as `{{username}}` on `{{address}}`; the password is {{password}}.

```bash
ssh -p <port> {{username}}@{{address}}
curl http://jump/
```

Useful from your laptop once you have a key or a password for the next machine:

```bash
# Hop through the bastion to jump
ssh -i key -J {{username}}@{{address}}:<port> ops@jump
# Forward a web server from the network behind jump
ssh -i key -J {{username}}@{{address}}:<port> -L 8080:<host>:<port> ops@jump
```

## Rules
- Stay inside the lab's machines.
- SSH keys must not be readable by others: `chmod 600 key` before you use one.
