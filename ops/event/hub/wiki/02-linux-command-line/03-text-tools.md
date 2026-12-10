# Text Tools

Reach for this when the answer is inside a big file: a log line, a count, the most common value, a field.
grep finds lines, awk and cut pull out fields, sort and uniq count them.

## The counting pipeline

Most "how many" and "which is most common" questions are this pipeline:

```bash
<pull out one value per line> | sort | uniq -c | sort -rn | head
```

```bash
awk '{print $1}' access.log | sort | uniq -c | sort -rn | head -5   # top client IPs
awk '{print $1}' access.log | sort -u | wc -l                       # number of distinct IPs
```

```text
      3 10.0.0.7
      2 10.0.0.5
```

`uniq` only merges adjacent lines, so always `sort` first.

## grep: find lines

| Goal | Command |
| --- | --- |
| Lines containing a word | `grep 'password' file` |
| Ignore case | `grep -i 'password' file` |
| Show line numbers | `grep -n 'password' file` |
| Search a folder tree | `grep -rn 'password' /srv/data` |
| All of the above, with extended regex | `grep -rniE 'pass(word)?\|secret' /srv /opt 2>/dev/null` |
| Only names of matching files | `grep -rl 'secret' /srv` |
| Names of files that do not match | `grep -rL 'secret' /srv` |
| Count matching lines | `grep -c 'ERROR' app.log` |
| Lines that do not match | `grep -v 'DEBUG' app.log` |
| Print only the matched part | `grep -oE '[0-9]{1,3}(\.[0-9]{1,3}){3}' file` |
| Whole word only | `grep -w 'db' app.log` |
| Fixed string, no regex (brackets, dots) | `grep -F '[db]' app.log` |
| 3 lines after / before / around | `grep -A3`, `grep -B3`, `grep -C3` |
| Stop after the first match | `grep -m1 'ERROR' app.log` |
| Only some file types | `grep -rn --include='*.conf' 'Listen' /etc` |
| Search binary files as text | `grep -a 'AMATERASU{' file.bin` |
| Search compressed logs | `zgrep -i 'error' /var/log/app.log.*.gz` |

`grep -c` counts matching **lines**. To count every match when a line can hold several, use
`grep -o 'x' file | wc -l`.

Useful regex pieces with `-E`:

| Pattern | Matches |
| --- | --- |
| `^ERROR` / `ERROR$` | At line start / end |
| `ERROR\|WARN` | Either one |
| `[0-9]+` | One or more digits |
| `.` | Any one character; `\.` is a literal dot |
| `AMATERASU\{[^}]+\}` | A flag |
| `[A-Za-z0-9+/=]{20,}` | A long base64-looking string |

## awk: fields, filters and sums

awk splits each line on whitespace into `$1`, `$2`, ... `$NF` is the last field, `NR` the line number.

| Goal | Command |
| --- | --- |
| Print field 1 | `awk '{print $1}' file` |
| Print fields 1 and 9 | `awk '{print $1, $9}' access.log` |
| Last field | `awk '{print $NF}' file` |
| Different separator | `awk -F: '{print $1, $7}' /etc/passwd` |
| Filter on a field | `awk '$9 == 404' access.log` |
| Filter and print | `awk '$9 == 404 {print $1}' access.log` |
| Field matches a regex | `awk -F: '$7 ~ /bash$/' /etc/passwd` |
| Numeric compare | `awk -F: '$3 >= 1000 {print $1}' /etc/passwd` |
| Sum a column | `awk '{s += $10} END {print s}' access.log` |
| Average | `awk '{s += $1} END {print s/NR}' nums.txt` |
| Count per value | `awk '{c[$1]++} END {for (k in c) print c[k], k}' file \| sort -rn` |
| Sum per value | `awk '{s[$1] += $10} END {for (k in s) print s[k], k}' access.log \| sort -rn` |
| Lines 100 to 120 | `awk 'NR >= 100 && NR <= 120' file` |
| Lines longer than 200 characters | `awk 'length($0) > 200' file` |

## Read web access logs with awk

In the common Apache and nginx format, the fields are:

```text
10.0.0.7 - - [03/Nov/2026:14:05:02 +0000] "GET /admin HTTP/1.1" 404 128 "-" "curl/8.5.0"
$1           $4                    $5     $6   $7     $8        $9  $10
```

| Goal | Command |
| --- | --- |
| Requests per IP | `awk '{print $1}' access.log \| sort \| uniq -c \| sort -rn` |
| Status code counts | `awk '{print $9}' access.log \| sort \| uniq -c` |
| IPs with the most 404s | `awk '$9 == 404 {print $1}' access.log \| sort \| uniq -c \| sort -rn \| head` |
| Methods | `awk '{print $6}' access.log \| tr -d '"' \| sort \| uniq -c` |
| User agents (split on quotes) | `awk -F'"' '{print $6}' access.log \| sort \| uniq -c \| sort -rn` |
| Everything one IP did | `grep '^10.0.0.7 ' access.log` |
| First request from an IP | `grep -m1 '^10.0.0.7 ' access.log` |

Anchor IPs with `^` and a trailing space so `10.0.0.7` does not also match `10.0.0.70`.

## cut, tr and sed: small edits

| Goal | Command |
| --- | --- |
| Field 2 of a CSV | `cut -d, -f2 file.csv` |
| Fields 1 and 3 of a colon file | `cut -d: -f1,3 /etc/passwd` |
| Characters 1 to 10 | `cut -c1-10 file` |
| Squeeze repeated spaces (then cut works) | `tr -s ' ' < file \| cut -d' ' -f3` |
| Upper to lower case | `tr '[:upper:]' '[:lower:]'` |
| Delete characters | `tr -d '\r'` |
| Swap characters | `tr ',;' '\t\t'` |
| ROT13 | `tr 'A-Za-z' 'N-ZA-Mn-za-m'` |
| Replace text | `sed 's/old/new/g' file` |
| Print lines 10 to 20 | `sed -n '10,20p' file` |
| Print from one match to another | `sed -n '/14:05:00/,/14:10:00/p' app.log` |
| Delete matching lines | `sed '/DEBUG/d' file` |
| Capture part of a line | `sed -E 's/.*user=([a-z]+).*/\1/' file` |
| Edit a file in place, keep a backup | `sed -i.bak 's/old/new/' file` |
| Reverse each line | `rev file` |

`cut` treats every single space as a separator; on aligned output, use `awk` or `tr -s ' '` first.

## sort, uniq, wc, head, tail

| Goal | Command |
| --- | --- |
| Sort alphabetically / numerically | `sort`, `sort -n` |
| Reverse | `sort -r`, `sort -rn` |
| Unique lines | `sort -u` |
| By the 3rd field, numerically | `sort -k3,3n` |
| By field with a separator | `sort -t, -k2,2n file.csv` |
| Human sizes (10K, 5M, 1G) | `sort -h` |
| Version-like names (`f2` before `f10`) | `sort -V` |
| Count duplicates | `sort \| uniq -c` |
| Only lines that repeat / appear once | `sort \| uniq -d`, `sort \| uniq -u` |
| Lines, words, bytes | `wc -l`, `wc -w`, `wc -c` |
| First / last N lines | `head -n 5`, `tail -n 5` |
| Skip the header line | `tail -n +2 file.csv` |

`-k3,3` means "field 3 only". Plain `-k3` sorts on field 3 through the end of the line.

## comm and join: compare two lists

Both need sorted input.

```bash
sort users-a.txt > a; sort users-b.txt > b
comm -12 a b     # in both
comm -23 a b     # only in a
comm -13 a b     # only in b
```

`join` merges lines that share a key (first field by default):

```bash
sort ids-names.txt > n; sort ids-roles.txt > r
join n r
```

```text
1 alice admin
2 bob staff
```

Use `-t,` for CSV and `-1 2 -2 1` to join on field 2 of the first file and field 1 of the second.

## Put it together

```bash
# How many ERROR lines, and which component logged the most
grep -c ' ERROR ' app.log
grep ' ERROR ' app.log | grep -oE '\[[a-z]+\]' | sort | uniq -c | sort -rn | head -3

# Accounts that appear in one list but not the other
comm -13 <(cut -d: -f1 /etc/passwd | sort) <(sort approved-users.txt)

# The five URLs that most often returned a server error
awk '$9 ~ /^5/ {print $7}' access.log | sort | uniq -c | sort -rn | head -5
```

Before you trust a count, look at a few of the lines you counted (`| head`), and at a few you left out
(`grep -v`).
