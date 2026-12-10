# Terminal Survival

Reach for this when the terminal itself gets in the way: you need two shells at once, a command you typed
earlier, a way to read huge output, or a path with spaces that keeps breaking.

## Keys that save the most time

| Goal | Keys |
| --- | --- |
| Complete a file or command name | Tab (press twice to list choices) |
| Search earlier commands | ctrl+r, type part of it; ctrl+r again for older matches; Enter runs, Right arrow edits |
| Previous / next command | Up / Down |
| Stop the running command | ctrl+c |
| Clear the screen | ctrl+l or `clear` |
| Jump to start / end of line | ctrl+a / ctrl+e |
| Delete from cursor to start / end of line | ctrl+u / ctrl+k |
| Delete the word before the cursor | ctrl+w |
| Insert the last word of the previous command | alt+. |
| Log out of the shell | ctrl+d or `exit` |
| Suspend a command, then resume it | ctrl+z, then `fg` |
| Fix a garbled terminal (after printing a binary file) | type `reset` and press Enter |

## Reuse earlier commands

```bash
history | tail -20
history | grep ssh
!42        # run line 42 of history again
!!         # run the last command again
sudo !!    # run the last command again with sudo
```

`!!` and `!42` run immediately. If you want to check first, use ctrl+r or the Up arrow instead.

## Copy and paste on Kali

| Where | Copy | Paste |
| --- | --- | --- |
| Kali terminal | Select text, ctrl+shift+c | ctrl+shift+v |
| Kali terminal, quick | Select text (copies automatically) | Middle mouse button |
| Browser (lab page, wiki) | ctrl+c | ctrl+v |
| Browser console of a lab machine | Clipboard may not pass through | Use SSH from Kali instead |

ctrl+c in a terminal stops the running command; it does not copy.

## Read long output

| Goal | Command |
| --- | --- |
| Page through a file | `less /var/log/syslog` |
| Page through command output | `ps aux \| less` |
| First / last 20 lines | `head -n 20 file`, `tail -n 20 file` |
| Everything after line 100 | `tail -n +100 file` |
| Lines 100 to 120 | `sed -n '100,120p' file` |
| Watch a log as it grows | `tail -f /var/log/app.log` (ctrl+c to stop) |
| Long lines without wrapping | `less -S file` |
| Show line numbers | `less -N file` or `cat -n file` |

Inside `less`:

| Key | Action |
| --- | --- |
| Space / b | Page down / up |
| `/word` then Enter | Search forward; `n` next, `N` previous |
| `?word` | Search backward |
| `g` / `G` | Top / bottom |
| `F` | Follow the file like `tail -f`; ctrl+c to stop following |
| `q` | Quit |

## Save output to a file

| Goal | Command |
| --- | --- |
| Write output to a file (replaces it) | `find / -name '*.conf' > ~/confs.txt` |
| Append to a file | `date >> ~/todo.txt` |
| Hide error messages | `find / -name x 2>/dev/null` |
| Errors into the same file as output | `cmd > out.txt 2>&1` |
| See output and save it | `cmd \| tee ~/out.txt` |
| Keep a full record of your session | `script -q ~/session.log`, then `exit` to stop |

Write into your home directory or `/tmp`. You usually cannot write elsewhere.

## Quote paths with spaces and odd characters

The shell splits on spaces, and treats `*`, `?`, `$`, `!`, `;`, `&`, `(` and `)` specially.

```bash
cat "/srv/data/Q3 report.txt"     # double quotes: spaces are safe, $VAR still expands
cat '/srv/data/price $5.txt'      # single quotes: nothing expands
cat /srv/data/Q3\ report.txt      # backslash escapes one character
cat -- -todo.txt                 # a name starting with a dash
cat ./-todo.txt                  # same, by giving a path
```

Tab completion adds the backslashes for you: type `cat /srv/data/Q3` and press Tab.

When a name has strange characters, let `ls` show you how to type it:

```bash
ls -b /srv/data          # escapes like Q3\ report.txt
ls --quoting-style=shell-escape /srv/data
```

## Loop over files with spaces safely

```bash
find /srv/data -type f -print0 | xargs -0 sha256sum
find /srv/data -type f -exec grep -l secret {} +
while IFS= read -r f; do wc -l "$f"; done < <(find /srv/data -name '*.log')
```

Always quote `"$f"` inside loops.

## tmux: several shells in one window

tmux keeps sessions alive if your SSH connection drops and lets you split the screen. It is on Kali; lab boxes
may not have it. Every tmux key starts with the prefix ctrl+b, released, then the key.

| Goal | Keys or command |
| --- | --- |
| Start a named session | `tmux new -s lab` |
| Detach (leave it running) | ctrl+b d |
| List sessions | `tmux ls` |
| Re-attach | `tmux attach -t lab` |
| New window | ctrl+b c |
| Next / previous window | ctrl+b n / ctrl+b p |
| Go to window 0..9 | ctrl+b 0..9 |
| Split left/right | ctrl+b % |
| Split top/bottom | ctrl+b " |
| Move between panes | ctrl+b arrow key |
| Close a pane or window | `exit` |
| Scroll back through output | ctrl+b [ then arrows or PgUp; `q` to leave |
| Zoom a pane to full size and back | ctrl+b z |

A good layout: one pane SSH'd into the lab, one pane on Kali for notes and decoding.

## Run tmux on Kali, not on the box

Start tmux on Kali first, then SSH from inside it. If your laptop sleeps or Wi-Fi drops, re-attach with
`tmux attach` and reconnect SSH in the same pane. Running tmux inside the lab box is fine too, but the lab is
reset when it is stopped.

## Edit a file quickly

`nano` is the safest choice on lab boxes:

| Key | Action |
| --- | --- |
| ctrl+o, Enter | Save |
| ctrl+x | Exit |
| ctrl+w | Search |
| ctrl+k / ctrl+u | Cut line / paste |

If you end up in `vim` by accident: press Esc, type `:q!` and Enter to quit without saving.
