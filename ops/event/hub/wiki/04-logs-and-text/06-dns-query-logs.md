# DNS Query Logs

Reach for this when you have a DNS server or proxy log (dnsmasq, BIND, Unbound, Pi-hole, Zeek `dns.log`) and need
to count lookups, find who looked up a name first, or spot data hidden in DNS names (a DNS tunnel).

## Common line formats

```text
dnsmasq:  Dec 10 10:00:20 dnsmasq[312]: query[A] files.example.com from 10.0.0.5
          Dec 10 10:00:20 dnsmasq[312]: forwarded files.example.com to 1.1.1.1
          Dec 10 10:00:20 dnsmasq[312]: reply files.example.com is 93.184.216.34
BIND:     10-Dec-2025 10:00:20.123 client @0x7f.. 10.0.0.5#53000 (files.example.com): query: files.example.com IN A +E(0)K (10.0.0.53)
Unbound:  [1765360820] unbound[22:0] info: 10.0.0.5 files.example.com. A IN
Zeek:     1765360820.123  CHhAvV...  10.0.0.5  53000  10.0.0.53  53  udp  ...  files.example.com  ...  A  ...  NXDOMAIN
```

Find the column that holds the name and the one that holds the client, then reuse the counting pattern.

| Log | Name | Client | Type |
| --- | --- | --- | --- |
| dnsmasq | `$6` on `query[...]` lines | `$8` | inside `query[A]` |
| BIND | after `query:` | before `#` | after `IN` |
| Zeek JSON | `.query` | `.["id.orig_h"]` | `.qtype_name` |
| Zeek TSV | read the `#fields` header line | | |

When columns are uncertain, pull the name with a pattern instead of a position:

```bash
grep -oE 'query\[[A-Z]+\] [^ ]+' dnsmasq.log | awk '{print $2}'           # dnsmasq
grep -oE 'query: [^ ]+' named.log | awk '{print $2}'                      # BIND
```

## Count and rank names

```bash
# Most-queried names
grep 'query\[' dnsmasq.log | awk '{print $6}' | sort | uniq -c | sort -rn | head

# Most-queried registered domains (last two labels)
grep 'query\[' dnsmasq.log | awk '{print $6}' | awk -F. 'NF >= 2 {print $(NF-1) "." $NF}' | sort | uniq -c | sort -rn | head

# Number of distinct subdomains under each domain (high counts suggest tunneling)
grep 'query\[' dnsmasq.log | awk '{print $6}' | sort -u | awk -F. 'NF >= 2 {print $(NF-1) "." $NF}' | sort | uniq -c | sort -rn | head

# Query types
grep -oE 'query\[[A-Z]+\]' dnsmasq.log | sort | uniq -c | sort -rn

# Who looked up a name, and when first
grep 'query\[.*\] bad-domain\.example ' dnsmasq.log | head -1
grep 'bad-domain\.example' dnsmasq.log | grep 'query\[' | awk '{print $8}' | sort | uniq -c
```

"Last two labels" is wrong for names like `example.co.uk`; check by eye.

## Failed lookups (NXDOMAIN)

| Log | NXDOMAIN shows as |
| --- | --- |
| dnsmasq | `reply NAME is NXDOMAIN` |
| BIND (with responses logged) | `NXDOMAIN` |
| Zeek | `rcode_name` = `NXDOMAIN` |

```bash
grep 'is NXDOMAIN' dnsmasq.log | awk '{print $6}' | sort | uniq -c | sort -rn | head
jq -r 'select(.rcode_name == "NXDOMAIN") | .query' dns.log | sort | uniq -c | sort -rn | head
```

Many NXDOMAIN answers for random-looking names can be malware trying generated domains. One name failing again
and again can be a misconfigured client or a beacon to a dead server.

## Spot a DNS tunnel

Data smuggled through DNS rides in the leftmost labels of names under one domain the sender controls:

```text
p00.mzxw6ytboi.t.example.net
p01.nbswy3dpeb.t.example.net
p02.o5xxe3de.t.example.net
```

Signs:

| Sign | Check |
| --- | --- |
| Long first label | `awk -F. '{print length($1), $0}' names.txt \| sort -rn \| head` |
| Long whole name | `awk '{print length($0), $0}' names.txt \| sort -rn \| head` |
| Many unique names under one domain | distinct-subdomain count above |
| Only `a-z2-7` (base32) | `grep -E '^[a-z2-7]{16,}\.' names.txt` |
| Only `0-9a-f` (hex) | `grep -E '^[0-9a-f]{16,}\.' names.txt` |
| Mixed case with `-` or `_` (base64url) | `grep -E '^[A-Za-z0-9_-]{20,}\.' names.txt` |
| `TXT` or `NULL` query types | `grep -E 'query\[(TXT\|NULL)\]' dnsmasq.log` |
| Regular timing | see "Time and Timestamps" and the beaconing notes in the network book |
| Sequence numbers in a label | `p00`, `p01`, `0-`, `1-` prefixes |

Build `names.txt` once from whichever log you have: `grep 'query\[' dnsmasq.log | awk '{print $6}' > names.txt`.

## Put the pieces back together

1. Keep only the tunnel domain's queries, in time order.
2. Drop duplicates (clients retry), but keep order or sort by sequence number.
3. Strip the domain suffix and any sequence label, join the data labels.
4. Decode.

```bash
# Names like p00.<data>.t.example.net: sort by sequence, dedupe, keep the data label
grep -oE '[^ ]+\.t\.example\.net' dnsmasq.log | sort -u | sort -t. -k1,1V |
  awk -F. '{printf "%s", $2} END {print ""}' > joined.txt
cat joined.txt
```

No sequence label, and the data may span several labels per name? Keep the log order, drop repeats, then
remove the suffix and the dots:

```bash
grep -oE '[^ ]+\.t\.example\.net' dnsmasq.log | awk '!seen[$0]++' |
  sed 's/\.t\.example\.net$//' | tr -d '.\n' > joined.txt
```

`awk '!seen[$0]++'` removes repeats while keeping the original order. If there are sequence numbers, sort by
them instead: queries can arrive out of order.

## Decode the joined string

| Looks like | Decode |
| --- | --- |
| `a-z` and `2-7` only, maybe uppercase (base32) | `tr a-z A-Z < joined.txt \| base32 -d` |
| `0-9a-f` only (hex) | `xxd -r -p joined.txt` |
| Base64 alphabet | `base64 -d joined.txt` |
| Base64url (`-` and `_`) | `tr '_-' '/+' < joined.txt \| base64 -d` |

DNS names are case-insensitive, so base32 often arrives lowercase, and the `=` padding is usually stripped.
Re-add padding so the length is a multiple of 8 (base32) or 4 (base64):

```bash
# base32: uppercase and pad to a multiple of 8
tr a-z A-Z < joined.txt | tr -d '\n' | awk '{p = (8 - length($0) % 8) % 8; s = $0; for (i = 0; i < p; i++) s = s "="; print s}' | base32 -d > out.bin

# base64: pad to a multiple of 4
tr -d '\n' < joined.txt | awk '{p = (4 - length($0) % 4) % 4; s = $0; for (i = 0; i < p; i++) s = s "="; print s}' | base64 -d > out.bin

file out.bin                        # what came out: text, gzip, zip, PDF ...
```

If the result is compressed (`file` says gzip or zip), unpack it: `zcat out.bin` or `unzip out.bin -d out/`.
CyberChef on the home page can also try "From Base32", "From Hex" and "Gunzip" interactively.

## Zeek dns.log quick reference

```bash
jq -r '.query' dns.log | sort | uniq -c | sort -rn | head                     # top names
jq -r 'select(.qtype_name == "TXT") | .query' dns.log | sort -u               # TXT lookups
jq -r '[.ts, .["id.orig_h"], .query] | @tsv' dns.log | grep 'example\.net'     # who and when
jq -r 'select(.query | test("\\.example\\.net$")) | .ts' dns.log | sed -n '1p;$p'   # first and last
```

With first and last epoch times, the tunnel's duration in milliseconds is
`awk 'BEGIN {printf "%d\n", (LAST - FIRST) * 1000 + 0.5}'` with the two values filled in.
