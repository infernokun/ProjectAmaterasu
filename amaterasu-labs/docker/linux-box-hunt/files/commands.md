# Commands for the hunt

| Command | What it does |
| ------- | ------------ |
| `ls -la` | List everything, hidden files too, with owners and sizes |
| `find / -name x 2>/dev/null` | Search by name; also `-user`, `-size 1337c`, `-type f` |
| `grep -r pattern dir` | Search inside files; `-o` prints only the match |
| `file x` | What a file really is, whatever its name says |
| `base64 -d x` | Decode base64 |
| `tar -tzf x` / `tar -xzf x` | List / unpack a `.tar.gz` |
| `env` | Your shell's environment |
| `crontab -l` | Your scheduled jobs |
| `sort`, `uniq`, `wc -l` | Sort lines, drop repeats, count lines |
