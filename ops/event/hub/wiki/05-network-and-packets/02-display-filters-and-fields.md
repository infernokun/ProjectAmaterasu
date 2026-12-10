# Display Filters and Field Extraction

Reach for this when you know what you are looking for in a capture and need the exact Wireshark/tshark filter,
or want selected fields printed as columns for `sort | uniq -c`.

## Filter syntax basics

Display filters go in Wireshark's filter bar or after `tshark -Y`. Quote the whole filter in single quotes.

| Operator | Example |
| --- | --- |
| Equal / not equal | `ip.src == 10.0.0.5`, `ip.src != 10.0.0.5` |
| Greater / less | `frame.len > 1000`, `tcp.dstport < 1024` |
| And / or / not | `&&` or `and`, `\|\|` or `or`, `!` or `not` |
| Field present | `http.user_agent` |
| Field absent | `!tls.handshake.extensions_server_name` |
| Contains text | `http.request.uri contains "admin"` |
| Regex (case-sensitive) | `dns.qry.name matches "^[a-z0-9]{30,}\\."` |
| Regex, ignore case | `http.user_agent matches "(?i)curl"` |
| Set of values | `tcp.port in {21, 23, 80}` (commas required in tshark 4.x) |
| Range | `tcp.dstport in {1..1024}` |
| Subnet | `ip.addr == 10.0.0.0/24` |

`ip.addr`, `tcp.port` and `udp.port` match either direction (source or destination).
`ip.addr != 10.0.0.5` is true for almost every packet; use `!(ip.addr == 10.0.0.5)` to exclude a host.

## Filters by task

| Goal | Filter |
| --- | --- |
| Traffic to or from a host | `ip.addr == 10.0.0.5` |
| Between two hosts | `ip.addr == 10.0.0.5 && ip.addr == 10.0.0.20` |
| A port, either direction | `tcp.port == 443` |
| Connection attempts (first SYN) | `tcp.flags.syn == 1 && tcp.flags.ack == 0` |
| SYN-ACK (port answered open) | `tcp.flags.syn == 1 && tcp.flags.ack == 1` |
| Resets (port closed, or connection killed) | `tcp.flags.reset == 1` |
| Packets carrying data | `tcp.len > 0` |
| One TCP connection | `tcp.stream eq 9` |
| DNS queries only | `dns.flags.response == 0` |
| DNS answers only | `dns.flags.response == 1` |
| NXDOMAIN answers | `dns.flags.rcode == 3` |
| DNS query for a name | `dns.qry.name == "files.example.com"` |
| Names under a domain | `dns.qry.name contains "example.net"` |
| Long DNS names | `dns.qry.name.len > 50` |
| TXT lookups | `dns.qry.type == 16` |
| HTTP requests | `http.request` |
| HTTP POSTs | `http.request.method == "POST"` |
| HTTP responses with an error | `http.response.code >= 400` |
| URI contains a word | `http.request.uri contains "login"` |
| User-Agent | `http.user_agent contains "python"` |
| TLS ClientHello | `tls.handshake.type == 1` |
| ClientHello to a name (SNI) | `tls.handshake.extensions_server_name == "www.example.org"` |
| ClientHello with no SNI | `tls.handshake.type == 1 && !tls.handshake.extensions_server_name` |
| FTP commands | `ftp.request.command` |
| FTP logins | `ftp.request.command == "USER" \|\| ftp.request.command == "PASS"` |
| FTP file transfers (data channel) | `ftp-data` |
| Telnet | `telnet` or `tcp.port == 23` |
| ICMP echo (ping) | `icmp.type == 8` |
| ARP | `arp` |
| One MAC address | `eth.addr == 00:11:22:33:44:55` |
| Large packets | `frame.len > 1000` |

## Time ranges

```text
frame.time >= "2025-12-10 10:00:20Z" && frame.time <= "2025-12-10 10:01:00Z"
frame.time_epoch >= 1765360820 && frame.time_epoch < 1765360880
frame.time_relative >= 60 && frame.time_relative < 120
```

A trailing `Z` makes the time UTC. Without it, tshark reads the time in the local zone of the machine you run it
on, which may not be UTC. `frame.time_epoch` avoids zones completely.

## Print fields as columns

`-T fields` with one `-e` per field prints tab-separated values, ready for `sort`, `uniq`, `awk`:

```bash
tshark -r capture.pcap -Y 'http.request' -T fields -e frame.time_utc -e ip.src -e http.host -e http.request.uri
tshark -r capture.pcap -Y 'dns.flags.response == 0' -T fields -e dns.qry.name | sort | uniq -c | sort -rn | head
```

| Option | Effect |
| --- | --- |
| `-E separator=,` | Comma instead of tab (`-E separator=/s` for a space) |
| `-E header=y` | First line lists the field names |
| `-E quote=d` | Put double quotes around each value |
| `-E occurrence=f` | Only the first value when a field repeats (also `l` last, `a` all) |
| `-E aggregator=;` | Join repeated values with `;` |

```bash
tshark -r capture.pcap -Y 'http.request' -T fields -E separator=, -E header=y -E quote=d \
  -e ip.src -e http.request.method -e http.host -e http.request.uri -e http.user_agent
```

```text
ip.src,http.request.method,http.host,http.request.uri,http.user_agent
"10.0.0.5","GET","example.com","/files/report.txt","curl/8.5"
```

## Useful field names

| Field | Meaning |
| --- | --- |
| `frame.number` | Packet number |
| `frame.time_utc` | Absolute time in UTC |
| `frame.time_epoch` | Seconds since 1970 |
| `frame.time_relative` | Seconds since the first packet |
| `frame.time_delta_displayed` | Seconds since the previous packet that passed the filter |
| `frame.len` | Packet length on the wire |
| `eth.src`, `eth.dst` | MAC addresses |
| `ip.src`, `ip.dst`, `ip.ttl` | IP header |
| `tcp.srcport`, `tcp.dstport`, `tcp.stream`, `tcp.len`, `tcp.flags.str` | TCP |
| `udp.srcport`, `udp.dstport` | UDP |
| `dns.qry.name`, `dns.qry.type`, `dns.flags.rcode`, `dns.a`, `dns.txt` | DNS |
| `http.host`, `http.request.method`, `http.request.uri`, `http.request.full_uri` | HTTP request |
| `http.user_agent`, `http.response.code`, `http.content_type`, `http.content_length` | HTTP |
| `tls.handshake.extensions_server_name` | SNI (the name the client asked for) |
| `tls.handshake.extensions_alpn_str` | ALPN (`h2`, `http/1.1`) |
| `tls.handshake.extensions.supported_version` | Offered TLS versions (TLS 1.3 shows here) |
| `tls.handshake.ciphersuite` | Offered cipher suites |
| `tls.handshake.ja3`, `tls.handshake.ja4` | Client fingerprints (ClientHello only) |
| `ftp.request.command`, `ftp.request.arg`, `ftp.response.code` | FTP control channel |
| `tcp.payload`, `data.data` | Raw bytes as hex |

To check a field exists in your tshark version: `tshark -G fields | cut -f3 | grep -x 'tls.handshake.ja3'`.

## Recipes

```bash
# TLS server names and how often each was asked for
tshark -r capture.pcap -Y 'tls.handshake.type == 1' -T fields -e tls.handshake.extensions_server_name | sort | uniq -c | sort -rn

# Number of distinct SNI names
tshark -r capture.pcap -Y 'tls.handshake.type == 1' -T fields -e tls.handshake.extensions_server_name | sort -u | grep -c .

# ClientHello fingerprints per client
tshark -r capture.pcap -Y 'tls.handshake.type == 1' -T fields -e ip.src -e tls.handshake.ja3 -e tls.handshake.extensions_alpn_str | sort | uniq -c

# MAC address behind an IP
tshark -r capture.pcap -Y 'ip.src == 10.0.0.5' -T fields -e eth.src | sort -u

# FTP user names and passwords (cleartext)
tshark -r capture.pcap -Y 'ftp.request.command == "USER" || ftp.request.command == "PASS"' -T fields -e ip.src -e ip.dst -e ftp.request.command -e ftp.request.arg

# Files named in FTP transfers
tshark -r capture.pcap -Y 'ftp.request.command in {"STOR", "RETR"}' -T fields -e ip.src -e ftp.request.command -e ftp.request.arg

# Bytes of payload in one TCP connection
tshark -r capture.pcap -Y 'tcp.stream eq 12' -T fields -e tcp.len | awk '{s += $1} END {print s}'

# Bytes of FTP file data (all data connections)
tshark -r capture.pcap -Y 'ftp-data' -T fields -e tcp.len | awk '{s += $1} END {print s}'

# Biggest destinations by bytes from inside hosts
tshark -r capture.pcap -qz conv,ip | head -20
```

## When a filter shows nothing

- Wrong field name: tshark says `"xyz.abc" is not a valid protocol or protocol field.` Look it up with
  `tshark -G fields`.
- Protocol on a non-standard port is not decoded: use `-d tcp.port==9000,http` to decode it as HTTP.
- `-c 5 -Y filter` reads only the first five packets, which may not match. Use `| head -5`.
- Strings need double quotes inside the single-quoted filter: `-Y 'http.host == "example.com"'`.
- Time filters without `Z` are read in this machine's local zone.
- TLS contents are encrypted: filter on handshake fields, not on `http`.
