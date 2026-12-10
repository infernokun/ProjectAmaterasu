# Connecting to a Lab

Read this when you have started a lab and need to get a shell on it, copy a file off it, or fix an SSH error.
Everything you need (address, port, username, password) is on the lab page in Amaterasu.

## What the lab page gives you

| Item | Where | What to do with it |
| --- | --- | --- |
| SSH command | "SSH access" box, with a copy button | Paste it into a terminal on your Kali laptop |
| User | Next to the password | The login name. It is case-sensitive |
| Password | Hidden until you press Show, or press Copy | Paste it at the `password:` prompt |
| Console | Button on the lab card | Opens the machine's screen in the browser |
| Lab network | Under the SSH command, for multi-host labs | The subnet you reach from the bastion |

Your team shares one copy of the lab. A stopped lab starts fresh next time, with a new password and often new
host keys. A paused lab resumes where it stopped.

## SSH from Kali

Open a terminal on the Kali laptop and paste the command from the lab page. It looks like one of these:

```bash
ssh alice@10.0.0.5
ssh -p 2222 alice@10.0.0.5
```

- `-p` is the port. If the lab page shows a port, you need it. Without `-p`, SSH uses port 22.
- At the `password:` prompt nothing appears while you type or paste. That is normal. Press Enter.
- Paste the password with ctrl+shift+v in the Kali terminal, or right-click and choose Paste.
- To leave, type `exit` or press ctrl+d.

## The first-login host key prompt

The first time you connect to an address and port, SSH asks you to confirm the server's key:

```text
The authenticity of host '[10.0.0.5]:2222 ([10.0.0.5]:2222)' can't be established.
ED25519 key fingerprint is SHA256:Jq3Wm1p0...
Are you sure you want to continue connecting (yes/no/[fingerprint])?
```

Type `yes` in full and press Enter. SSH saves the key in `~/.ssh/known_hosts`.

If the lab was stopped and started again, it may have a new key and SSH refuses to connect:

```text
@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@
@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @
@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@
```

For a lab you just restarted, remove the old key and connect again. Note the brackets when the port is not 22:

```bash
ssh-keygen -R 10.0.0.5
ssh-keygen -R '[10.0.0.5]:2222'
```

## The browser console

The Console button opens the machine's screen in your browser. Use it when SSH is not an option, for example on
Windows machines, or when SSH is down.

- Click inside the console before typing.
- Windows logins need ctrl+alt+del: use the "Send Ctrl+Alt+Del" button, not your keyboard.
- The console sends keystrokes, not your clipboard. If pasting does not work, use SSH from Kali for anything
  you need to copy in or out.
- If the screen stays black, press a key or move the mouse to wake it.

## Reach other hosts through the bastion

In labs with several machines, you SSH to a bastion and reach the others from there. The lab page shows these
patterns:

```bash
# Log in to an internal host in one step, jumping through the bastion
ssh -J alice@10.0.0.5 user@10.10.20.15

# Or log in to the bastion first, then hop
ssh alice@10.0.0.5
ssh user@10.10.20.15

# Open an internal web server on http://localhost:8080 in Kali's browser
ssh -L 8080:10.10.20.15:80 alice@10.0.0.5
```

With `-L`, keep that SSH session open while you browse. Add `-N` if you only want the tunnel and no shell.

## Copy files off the box with scp

`scp` copies over SSH. Note that scp's port flag is a capital `-P` (ssh uses lowercase `-p`).

| Goal | Command |
| --- | --- |
| One file to the current Kali folder | `scp -P 2222 alice@10.0.0.5:/srv/data/report.csv .` |
| A whole folder | `scp -r -P 2222 alice@10.0.0.5:/srv/data ./data` |
| A file from Kali to the box | `scp -P 2222 todo.txt alice@10.0.0.5:/tmp/` |
| A file from a host behind the bastion | `scp -J alice@10.0.0.5 user@10.10.20.15:/var/log/syslog .` |
| A path with spaces | `scp -P 2222 'alice@10.0.0.5:/srv/data/Q3 report.csv' .` |

## Copy files with sftp

`sftp` gives an interactive prompt, handy for browsing before you download.

```bash
sftp -P 2222 alice@10.0.0.5
```

```text
sftp> ls -la /srv/data
sftp> cd /srv/data
sftp> get report.csv
sftp> get -r logs
sftp> lcd /home/kali/loot
sftp> put todo.txt /tmp/
sftp> bye
```

## No scp? Copy a small file through the terminal

For a small file (a few KB), encode it on the box, copy the text, and decode it on Kali:

```bash
# On the lab box
base64 -w0 /srv/data/small.bin; echo
```

```bash
# On Kali: paste the text between the quotes
echo 'H4sIAAAAAAAAA...' | base64 -d > small.bin
sha256sum small.bin
```

Run `sha256sum` on both ends to make sure the copy is identical.

## Save typing with ~/.ssh/config

On Kali, put lab hosts in `~/.ssh/config` so `ssh lab` is enough:

```text
Host lab
    HostName 10.0.0.5
    Port 2222
    User alice
    ServerAliveInterval 30

Host lab-web
    HostName 10.10.20.15
    User user
    ProxyJump lab
```

Then `ssh lab`, `ssh lab-web`, `scp lab:/srv/data/report.csv .` and `sftp lab` all work. scp and sftp read
the same file, so you no longer need `-P`.

Lab hosts get new keys every time they are rebuilt. For lab entries only, you can stop SSH from saving and
checking them:

```text
Host lab
    StrictHostKeyChecking no
    UserKnownHostsFile /dev/null
```

Do not use these two settings for real servers.

## Fix common SSH errors

| Message | Likely cause | Fix |
| --- | --- | --- |
| `Connection refused` | Lab not running yet, or wrong port | Check the lab is Running; copy the command again |
| `Connection timed out` | Wrong address or port, or not on the event network | Recopy the command; check Kali's network |
| `Permission denied, please try again` | Wrong password or username | Use Copy on the lab page; the user is case-sensitive |
| `Too many authentication failures` | SSH offered all your keys first | `ssh -o PubkeyAuthentication=no -p 2222 alice@10.0.0.5` |
| `REMOTE HOST IDENTIFICATION HAS CHANGED` | Lab restarted with a new key | `ssh-keygen -R '[10.0.0.5]:2222'` |
| `client_loop: send disconnect: Broken pipe` | Idle connection dropped | Reconnect; add `ServerAliveInterval 30` |
| `bind [127.0.0.1]:8080: Address already in use` | Another tunnel uses that local port | Pick another local port, e.g. `-L 8081:...` |

Add `-v` to any ssh command to see what it is doing: `ssh -v -p 2222 alice@10.0.0.5`.

If the lab itself seems broken, ask in #help on Chat.
