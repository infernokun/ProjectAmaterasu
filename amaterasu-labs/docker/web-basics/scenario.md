## Situation
Hoshizora Tea runs a staff portal on an internal server called `shop`. It was written in a hurry before launch. You have a staff account, and you have been asked to find out what an attacker could do with it before the portal goes live.

## Objectives
- Read the portal's source, find what was left behind, and get into accounts that are not yours.
- Four flags of the form `AMATERASU{...}`.

## Getting in
`shop` is not reachable from your laptop, only from the lab's bastion. Log in to the bastion with the SSH command on the lab card (it includes the port), as `{{username}}` on `{{address}}`; the password is {{password}}.

Then either work from the bastion with `curl`, or forward the portal to your own browser:

```bash
ssh -p <port> -L 8080:shop:80 {{username}}@{{address}}
# then open http://localhost:8080
```

Your staff login for the portal is `guest` / `guest`.

## Rules
- Attack only `shop`. Do not try to break the bastion.
- No automated scanners are needed; a browser or `curl` is enough.
