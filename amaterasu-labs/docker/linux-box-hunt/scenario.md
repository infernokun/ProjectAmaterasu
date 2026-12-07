## Situation
An old archive server is being retired, and the previous admin left keepsakes all over it. Ten flags of the form `AMATERASU{...}` are hidden on the box: in dotfiles, deep directory trees, huge logs, encoded notes, archives, the environment, other people's files and scheduled jobs.

## Objectives
- Find all ten flags. Each question says where to start.
- Everything is solvable with ordinary commands: `ls`, `find`, `grep`, `cat`, `file`, `base64`, `tar`, `env`, `crontab`, `sort`, `uniq`, `wc`. You do not need root.

## Getting in
Use the SSH command on the lab card; it includes the port. You log in as `{{username}}` on `{{address}}`, and the password is {{password}}.

```bash
ssh -p <port> {{username}}@{{address}}
cat ~/README.txt
```

## Rules
- The box is yours to explore; stay inside it.
- Flags are case-sensitive. Paste the whole `AMATERASU{...}`.
