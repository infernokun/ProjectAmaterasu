# Permissions, Users and Groups

Reach for this when a file says "Permission denied", a question asks for permissions in octal, or you need to
know who an account is, which groups it is in, or what the account files say.

## Read an ls -l mode

```text
-rwxr-x--- 1 alice devs 2048 Nov  3 14:05 deploy.sh
 |  |  |
 |  |  +-- others: ---  (nothing)
 |  +----- group devs: r-x (read, execute)
 +-------- owner alice: rwx (read, write, execute)
```

| Letter | On a file | On a directory |
| --- | --- | --- |
| `r` | Read the contents | List the names inside |
| `w` | Change the contents | Create, delete and rename entries inside |
| `x` | Run it as a program | Enter it (`cd`) and reach files inside by name |
| `s` in owner `x` slot | SUID: runs as the file's owner | (ignored) |
| `s` in group `x` slot | SGID: runs as the file's group | New files inherit the directory's group |
| `t` in others `x` slot | (ignored) | Sticky: only a file's owner can delete or rename it |
| Capital `S` or `T` | The special bit is set but `x` is not | Same |
| `+` after the mode | An ACL adds more rules; run `getfacl` | Same |

Deleting a file depends on the **directory's** `w`, not the file's own permissions.

## Get permissions in octal

```bash
stat -c '%a %A %U:%G %n' /srv/data/server.key
```

```text
640 -rw-r----- alice:devs /srv/data/server.key
```

You can `stat` a file you cannot read, as long as you can enter its directory.

| Digit | Bits | Letters |
| --- | --- | --- |
| 7 | 4+2+1 | `rwx` |
| 6 | 4+2 | `rw-` |
| 5 | 4+1 | `r-x` |
| 4 | 4 | `r--` |
| 0 | 0 | `---` |

A fourth leading digit holds the special bits: 4 = SUID, 2 = SGID, 1 = sticky. `4755` is `-rwsr-xr-x`,
`1777` is `drwxrwxrwt` (like `/tmp`).

## Change permissions and owners

| Goal | Command |
| --- | --- |
| Let yourself read a file you own | `chmod u+r file` |
| Make a script executable for you | `chmod u+x script.sh` |
| Exact mode in octal | `chmod 640 file` |
| Exact mode, symbolic | `chmod u=rw,g=r,o= file` |
| Remove world write | `chmod o-w file` |
| Recursive | `chmod -R g+rX /srv/share` (capital `X`: execute only on dirs and already-executable files) |
| Remove SUID | `chmod u-s /usr/local/bin/tool` |
| Change owner (root only) | `sudo chown alice file` |
| Change owner and group | `sudo chown alice:devs file` |
| Change group (you must be in it) | `chgrp devs file` |

Only the owner (or root) can `chmod` a file. If you own a file but have no `r`, you can still give yourself
read: `chmod u+r file`. The same is true for a directory you own but cannot enter: `chmod u+rx dir`.

## Running a script without execute permission

```bash
bash ./script.sh          # needs only read permission
python3 ./script.py
```

## umask: default permissions for new files

The umask removes bits from new files (start at 666) and directories (start at 777).

| umask | New file | New directory |
| --- | --- | --- |
| `022` | `644` | `755` |
| `027` | `640` | `750` |
| `077` | `600` | `700` |
| `002` | `664` | `775` |

```bash
umask                # current value, e.g. 0022
umask 027            # change it for this shell
grep -rn umask /etc/login.defs /etc/profile /etc/profile.d/ /etc/bash.bashrc ~/.bashrc ~/.profile 2>/dev/null
```

The value in `/etc/login.defs` (`UMASK`) can be overridden later by `umask` lines in shell start-up files.
The last one to run wins.

## /etc/passwd: one line per account

```text
alice:x:1001:1001:Alice Smith,,,:/home/alice:/bin/bash
  1   2   3    4        5             6          7
```

| Field | Meaning |
| --- | --- |
| 1 | Login name |
| 2 | `x` means the password hash is in `/etc/shadow` |
| 3 | UID. `0` is root, 1 to 999 are system accounts, 1000+ are people |
| 4 | Primary GID |
| 5 | Comment (GECOS), often the full name |
| 6 | Home directory |
| 7 | Login shell. `/usr/sbin/nologin` or `/bin/false` means no interactive login |

```bash
awk -F: '$3 == 0 {print $1}' /etc/passwd                     # every UID 0 account
awk -F: '$3 >= 1000 && $3 < 65534 {print $1, $6, $7}' /etc/passwd  # human accounts
awk -F: '$6 == "/srv/www" {print $1}' /etc/passwd              # who has this home
awk -F: '$7 !~ /(nologin|false)$/ {print $1, $7}' /etc/passwd  # accounts with a real shell
```

Debian's `sync` account has the shell `/bin/sync`. That is normal.

## /etc/group

```text
devs:x:1005:alice,bob
 1   2  3    4
```

Field 4 lists **supplementary** members only. A user whose primary GID (passwd field 4) is 1005 is also in
the group but is not listed here.

| Goal | Command |
| --- | --- |
| Members of a group | `getent group devs` |
| Your groups | `id` or `groups` |
| Another user's groups | `id bob`, `groups bob` |
| Every group a user is listed in | `grep -E '(:\|,)bob(,\|$)' /etc/group` |
| Users whose primary group is GID 1005 | `awk -F: '$4 == 1005 {print $1}' /etc/passwd` |
| Files owned by a group | `find / -group devs 2>/dev/null` |
| Run a command with a group you were just added to | `sg devs -c 'cat /srv/share/file'` |

## /etc/shadow (root only)

```text
alice:$y$j9T$Qm...:20380:0:90:7:14:20800:
  1        2         3   4  5  6  7   8
```

| Field | Meaning |
| --- | --- |
| 1 | Login name |
| 2 | Password hash. Empty = no password needed. `!` or `*` = no password login. `!` before a hash = locked |
| 3 | Last password change, in days since 1970-01-01 |
| 4 | Minimum days between changes |
| 5 | Maximum days before a change is required |
| 6 | Days of warning before expiry |
| 7 | Days after expiry before the account is disabled |
| 8 | Account expiry date, in days since 1970-01-01. Empty = never |

Turn a day number into a date, and today into a day number:

```bash
date -u -d '1970-01-01 +20380 days' +%F
echo $(( $(date -u +%s) / 86400 ))
```

The hash prefix names the algorithm: `$y$` yescrypt, `$6$` SHA-512, `$5$` SHA-256, `$1$` MD5.

## getent: look up accounts the way the system does

`getent` also covers accounts from LDAP or other directories, which never appear in the local files.

```bash
getent passwd alice
getent passwd 1001
getent group devs
getent shadow alice      # root only
```

## Access control lists (ACLs)

A `+` at the end of the mode (`-rw-r-----+`) means extra per-user or per-group rules. Read them with
`getfacl` (package `acl`):

```bash
getfacl /srv/share/plan.txt
```

```text
# file: srv/share/plan.txt
# owner: alice
# group: devs
user::rw-
user:bob:r--
group::r--
mask::r--
other::---
```

`user:bob:r--` lets bob read the file even though he is not the owner or in the group.

## Why "Permission denied"?

Check, in this order:

1. Every directory on the path needs `x` for you: `namei -l /srv/share/plan.txt` shows each one.
2. The file needs `r` for whichever class you fall into (owner, then group, then others; only the first match
   counts).
3. Your group list is current: run `id` again after logging out and in.
4. An ACL may change the answer: `getfacl`.
