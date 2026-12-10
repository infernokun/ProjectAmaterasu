# Hunting Recipes

Reach for this when a question asks you to find something in Security Onion without an alert pointing at it:
top talkers, long or large connections, beacons, rare DNS names, odd TLS, cleartext logins and file downloads.
Paste a query into Hunt, set the time range, then click values to narrow down. If a field name does not work on
your console, click a value in Hunt to see the exact field.

## Top talkers

```text
tags:conn | groupby source.ip
tags:conn | groupby source.ip destination.ip
tags:conn | groupby destination.ip destination.port
tags:conn | groupby -sankey source.ip destination.ip
```

Counts are numbers of connections, not bytes. For volume, look at the biggest single connections:

```text
tags:conn | sortby client.bytes | table source.ip destination.ip destination.port client.bytes server.bytes event.duration
tags:conn AND client.bytes:>10000000
```

`client.bytes` is what the originator sent (uploads, exfiltration); `server.bytes` is what came back (downloads).

## Long connections

```text
tags:conn | sortby event.duration | table source.ip destination.ip destination.port event.duration client.bytes server.bytes
tags:conn AND event.duration:>3600
```

Long-lived sessions to the outside can be tunnels or remote shells. Exclude known services with Exclude on their
destination.

## Port scans and sweeps

```text
tags:conn AND connection.state:(S0 OR REJ) | groupby source.ip destination.ip
tags:conn AND source.ip:10.0.0.66 AND connection.state:(S0 OR REJ) | groupby destination.port
tags:conn AND source.ip:10.0.0.66 | groupby destination.ip
```

`S0` (no answer) and `REJ` (answered with a reset) dominate a scan. To count distinct ports or hosts, read the
number of rows in the group table (raise the fetch limit in options if it stops at the default).

Hosts that answered at all: `REJ` and established states (`SF`, `S1`, `RSTO`, `RSTR`) mean something was there;
`S0` alone means no answer.

```text
tags:conn AND source.ip:10.0.0.66 AND NOT connection.state:S0 | groupby destination.ip
```

## Beaconing

A beacon is many connections from one internal host to one outside server, spread evenly over time.

```text
tags:conn | groupby source.ip destination.ip destination.port
tags:ssl | groupby source.ip ssl.server_name
```

Then for a suspicious pair:

1. Include the source and destination, and remove the groupby to see the individual connections.
2. Sort by time (click the Timestamp column) and read the gaps between consecutive events, or use `table` to
   list only the times:
   `tags:conn AND source.ip:10.0.0.5 AND destination.ip:203.0.113.50 | table source.ip destination.ip event.duration server.bytes`
3. A count close to (time span / interval) supports a beacon: 180 connections over 3 hours means one a minute.
4. Most check-ins have small `server.bytes`; the few large ones are when work was sent.

For exact intervals, pull the PCAP and use tshark's `frame.time_delta_displayed` (see the network book).

## Rare DNS names

```text
tags:dns | groupby dns.query.name
```

Click the Count header to sort ascending: names seen once or twice float to the top.

```text
tags:dns AND dns.response.code_name:NXDOMAIN | groupby dns.query.name source.ip
tags:dns AND dns.query.type_name:TXT | groupby dns.query.name source.ip
tags:dns | sortby dns.query.length | table source.ip dns.query.name dns.query.type_name
tags:dns AND dns.query.name:*.example.net | groupby source.ip
```

Many unique long names under one domain, often `TXT`, are a DNS tunnel. Group by the parent domain by clicking
one name, then editing the query to a wildcard such as `dns.query.name:*.t.example.net`.

Who looked up a name first: Include the name, remove the groupby, sort by Timestamp ascending.

## TLS without SNI, and odd fingerprints

```text
tags:ssl AND NOT _exists_:ssl.server_name | groupby source.ip destination.ip
tags:ssl | groupby ssl.server_name
tags:ssl | groupby hash.ja3 source.ip
tags:ssl | groupby ssl.version
```

Browsers always send SNI; tools and implants sometimes do not. A JA3 hash used by only one host, to only one
server, is a strong lead.

## Cleartext credentials

```text
tags:ftp | groupby ftp.user source.ip destination.ip
tags:ftp | groupby ftp.command ftp.argument
tags:http AND _exists_:http.user | groupby http.user http.virtual_host
tags:conn AND destination.port:23 | groupby source.ip destination.ip
```

Zeek hides FTP passwords and does not parse Telnet logins. For those, open the connection's PCAP and read the
stream: the password is in the packets.

## File downloads

```text
tags:file | groupby file.mime_type
tags:file | groupby file.mime_type file.source source.ip destination.ip
tags:file AND file.mime_type:"application/x-dosexec" | table file.name source.ip destination.ip hash.md5 hash.sha1
tags:http | groupby http.virtual_host http.uri
tags:http AND http.uri:*.exe
```

| MIME type | File |
| --- | --- |
| `application/x-dosexec` | Windows executable (EXE/DLL) |
| `application/zip` | ZIP (also Office documents) |
| `application/x-executable` | Linux ELF |
| `text/x-shellscript` | Shell script (when detected) |
| `application/pdf` | PDF |

For a file's hash, the `file` record has `hash.md5` and `hash.sha1`; Strelka results (`event.module:strelka`)
add more. For SHA-256, also see the carving steps in the network book.

## Web attacks against a server

```text
tags:http AND destination.ip:10.0.0.20 | groupby source.ip http.status_code
tags:http AND destination.ip:10.0.0.20 AND http.status_code:404 | groupby source.ip
tags:http AND http.uri:*union* | groupby source.ip http.uri
tags:http | groupby http.useragent
```

A burst of 404s from one address is a content scanner. URIs with SQL keywords, `../` or shell commands are
injection attempts; their status codes and response sizes show whether they worked.

## Everything about one host

```text
source.ip:10.0.0.5 OR destination.ip:10.0.0.5 | groupby event.dataset
source.ip:10.0.0.5 | groupby destination.ip destination.port
```

Then open each dataset in turn. Work forward in time from the first suspicious event.
