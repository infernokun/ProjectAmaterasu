# Recognizing Scans, Beacons and DNS Tunnels in a Capture

Reach for this when a question asks who scanned what, which host is calling home on a schedule, or how data left
through DNS. These are patterns to recognize in traffic you were given, with the tshark commands that show them.

## Port scans

A TCP SYN scan sends a SYN to many ports and never completes the handshake:

| Target reply | Means |
| --- | --- |
| SYN-ACK | Port open |
| RST (or RST-ACK) | Port closed |
| Nothing | Filtered by a firewall |

```text
10.0.0.66 → 10.0.0.20  TCP 40000 → 21  [SYN]
10.0.0.20 → 10.0.0.66  TCP 21 → 40000  [RST, ACK]
10.0.0.66 → 10.0.0.20  TCP 40000 → 22  [SYN]
...
```

### Find the scanner

```bash
# SYNs per source and destination pair: a scanner has a large count to one target
tshark -r capture.pcap -Y 'tcp.flags.syn == 1 && tcp.flags.ack == 0' -T fields -e ip.src -e ip.dst |
  sort | uniq -c | sort -rn | head

# Distinct destination ports per source (better than raw SYN counts)
tshark -r capture.pcap -Y 'tcp.flags.syn == 1 && tcp.flags.ack == 0' -T fields -e ip.src -e tcp.dstport |
  sort -u | awk '{print $1}' | uniq -c | sort -rn | head
```

```text
      9 10.0.0.66
      3 10.0.0.5
```

### Size the scan

```bash
S=10.0.0.66; T=10.0.0.20
# How many different ports were probed
tshark -r capture.pcap -Y "ip.src == $S && ip.dst == $T && tcp.flags.syn == 1 && tcp.flags.ack == 0" -T fields -e tcp.dstport | sort -un | wc -l

# Which ports answered open (SYN-ACK back to the scanner), ascending, comma-separated
tshark -r capture.pcap -Y "ip.src == $T && ip.dst == $S && tcp.flags.syn == 1 && tcp.flags.ack == 1" -T fields -e tcp.srcport | sort -un | paste -sd,

# Which ports answered closed
tshark -r capture.pcap -Y "ip.src == $T && ip.dst == $S && tcp.flags.reset == 1" -T fields -e tcp.srcport | sort -un | paste -sd,

# First and last probe time (UTC)
tshark -r capture.pcap -Y "ip.src == $S && tcp.flags.syn == 1 && tcp.flags.ack == 0" -T fields -e frame.time_utc | sed -n '1p;$p'
```

### Sweeps across many hosts

```bash
# Hosts a source probed
tshark -r capture.pcap -Y 'ip.src == 10.0.0.66 && tcp.flags.syn == 1 && tcp.flags.ack == 0' -T fields -e ip.dst | sort -u | wc -l

# Hosts that answered at all (SYN-ACK or RST back to the scanner)
tshark -r capture.pcap -Y 'ip.dst == 10.0.0.66 && (tcp.flags.reset == 1 || (tcp.flags.syn == 1 && tcp.flags.ack == 1))' -T fields -e ip.src | sort -u
```

Other scan shapes: a ping sweep (`icmp.type == 8` to many hosts), ARP sweeps (`arp.opcode == 1` from one MAC to
a whole subnet), UDP scans (`udp` to many ports, with `icmp.type == 3` "port unreachable" answers), and
"connect" scans that complete the handshake and then reset.

## Beacons (regular check-ins)

Malware that calls home connects on a timer: the same client, same server, similar size, at a near-constant
interval. Over TLS you cannot read the content, but the timing and the server name are visible.

### Find candidates

```bash
# TLS server names per client: rare names with many hits stand out
tshark -r capture.pcap -Y 'tls.handshake.type == 1' -T fields -e ip.src -e tls.handshake.extensions_server_name | sort | uniq -c | sort -rn | head -20

# New connections per client and server pair
tshark -r capture.pcap -Y 'tcp.flags.syn == 1 && tcp.flags.ack == 0' -T fields -e ip.src -e ip.dst -e tcp.dstport | sort | uniq -c | sort -rn | head
```

### Measure the interval

```bash
# Time between consecutive connections from one client to one server
tshark -r capture.pcap -Y 'ip.src == 10.0.0.5 && ip.dst == 203.0.113.50 && tcp.flags.syn == 1 && tcp.flags.ack == 0' \
  -T fields -e frame.time_utc -e frame.time_delta_displayed
```

```text
Dec 10, 2025 10:00:20.000000000 UTC	0.000000000
Dec 10, 2025 10:00:50.000000000 UTC	30.000000000
Dec 10, 2025 10:01:20.000000000 UTC	30.000000000
```

`frame.time_delta_displayed` is the gap since the previous packet that passed the filter, so filter down to
exactly one packet per check-in (the SYN, or the ClientHello).

```bash
# Histogram of gaps, rounded to whole seconds: one dominant value is the beacon interval
tshark -r capture.pcap -Y 'ip.src == 10.0.0.5 && ip.dst == 203.0.113.50 && tcp.flags.syn == 1 && tcp.flags.ack == 0' \
  -T fields -e frame.time_epoch | awk 'NR > 1 {printf "%d\n", $1 - p + 0.5} {p = $1}' | sort -n | uniq -c | sort -rn | head
```

Implants often add jitter: gaps of 55 to 65 seconds still mean "about every 60". Report the center value unless the
question wants something else.

### Spot the check-ins that carried work

Most check-ins get a small reply. A reply much larger than the rest usually means the operator sent tasks or
the implant uploaded data. Sum the server's payload bytes per connection:

```bash
tshark -r capture.pcap -Y 'ip.src == 203.0.113.50' -T fields -e tcp.stream -e tcp.len |
  awk '{b[$1] += $2} END {for (s in b) print b[s], s}' | sort -rn | head
```

Then get the time of a large one: `tshark -r capture.pcap -Y 'tcp.stream eq 42' -T fields -e frame.time_utc | head -1`.
Swap `ip.src` for `ip.dst` to measure uploads from the client instead.

### Fingerprint the client

Browsers on a network send similar TLS ClientHellos; a hand-built implant often differs (no ALPN, no TLS 1.3
offered, a short cipher list). Compare:

```bash
tshark -r capture.pcap -Y 'tls.handshake.type == 1' -T fields -e ip.src -e tls.handshake.ja3 -e tls.handshake.extensions_alpn_str |
  sort | uniq -c | sort -rn
```

A JA3 hash that appears only for the suspicious connections is the implant's fingerprint.

## DNS tunnels and exfiltration

Data hidden in DNS shows up as many unique, long, random-looking names under one domain, often `TXT` lookups.

```bash
# Longest query names
tshark -r capture.pcap -Y 'dns.flags.response == 0' -T fields -e dns.qry.name | awk '{print length($0), $0}' | sort -rn | head

# Unique names per parent domain (last two labels)
tshark -r capture.pcap -Y 'dns.flags.response == 0' -T fields -e dns.qry.name | sort -u |
  awk -F. 'NF >= 2 {print $(NF-1) "." $NF}' | sort | uniq -c | sort -rn | head

# Query types in use (16 = TXT, 10 = NULL, 28 = AAAA, 1 = A)
tshark -r capture.pcap -Y 'dns.flags.response == 0' -T fields -e dns.qry.type | sort | uniq -c

# The tunnel's queries in time order, with time
tshark -r capture.pcap -Y 'dns.flags.response == 0 && dns.qry.name contains "t.example.net"' -T fields -e frame.time_epoch -e dns.qry.name
```

To rebuild the data: keep one copy of each name, order by sequence number or time, strip the domain, join the
labels, decode (base32, hex or base64). The "DNS Query Logs" page in the logs book has the commands.

Duration of the tunnel, first query to last, in milliseconds:

```bash
tshark -r capture.pcap -Y 'dns.flags.response == 0 && dns.qry.name contains "t.example.net"' -T fields -e frame.time_epoch |
  sed -n '1p;$p' | paste -sd' ' | awk '{printf "%d\n", ($2 - $1) * 1000 + 0.5}'
```

Also check the answers: data can come back in `TXT` records (`dns.txt`) or in A record addresses (`dns.a`).

## NXDOMAIN storms

```bash
tshark -r capture.pcap -Y 'dns.flags.rcode == 3' -T fields -e dns.qry.name | sort | uniq -c | sort -rn | head
```

One name failing again and again is often a beacon to a dead or sinkholed domain; many different random names
failing is a domain-generation pattern.
