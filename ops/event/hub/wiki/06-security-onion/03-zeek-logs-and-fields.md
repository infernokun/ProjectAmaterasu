# Zeek Logs and Their Fields

Reach for this when you need the right field name for a Zeek log in Security Onion: connections, DNS, HTTP,
TLS, files, FTP and notices. Zeek writes one log per protocol; Security Onion renames the fields to the names
below. Field names may differ between versions; click a value in Hunt to see the exact field.

## How the logs fit together

Every connection Zeek sees gets a `conn` record with a unique ID (`log.id.uid`). Protocol logs for that
connection (`dns`, `http`, `ssl`, `ftp`) carry the same `log.id.uid`. Files carried over it get a file ID
(`log.id.fuid`) in the `file` log.

```text
conn   uid=CHhAvV..  10.0.0.5:50000 -> 10.0.0.20:80  tcp http  duration 0.4  bytes 75/180
http   uid=CHhAvV..  GET example.com /dl/stage.zip  200  resp_fuids=FzX1..
file   fuid=FzX1..   mime application/zip  md5 ..  sha1 ..
```

Search one `log.id.uid` to get every record of a connection.

## conn (tags:conn)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `source.ip`, `source.port` | `id.orig_h`, `id.orig_p` | Originator (who opened it) |
| `destination.ip`, `destination.port` | `id.resp_h`, `id.resp_p` | Responder |
| `network.transport` | `proto` | `tcp`, `udp`, `icmp` |
| `network.protocol` | `service` | Detected protocol (`http`, `ssl`, `dns`) |
| `event.duration` | `duration` | Seconds the connection lasted |
| `client.bytes`, `server.bytes` | `orig_bytes`, `resp_bytes` | Payload bytes each side sent |
| `client.ip_bytes`, `server.ip_bytes` | `orig_ip_bytes`, `resp_ip_bytes` | Bytes including IP headers |
| `client.packets`, `server.packets` | `orig_pkts`, `resp_pkts` | Packets each side sent |
| `connection.state` | `conn_state` | How it ended (below) |
| `connection.history` | `history` | Letters for each event: `S` SYN, `h` SYN-ACK, `A` ACK, `D` data, `F` FIN, `R` RST (uppercase = originator) |

`connection.state` values that matter most:

| State | Meaning |
| --- | --- |
| `SF` | Normal: established and closed |
| `S0` | SYN sent, no reply: port filtered or host down (typical of scans) |
| `REJ` | SYN answered with RST: port closed (typical of scans) |
| `RSTO` / `RSTR` | Established, then reset by originator / responder |
| `S1` | Established, not closed (still open at capture end) |
| `SH` | Originator sent SYN then FIN, no SYN-ACK seen |
| `OTH` | No SYN seen (capture started mid-connection) |

## dns (tags:dns)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `dns.query.name` | `query` | Name looked up |
| `dns.query.type_name` | `qtype_name` | `A`, `AAAA`, `TXT`, `MX`, `NULL` |
| `dns.response.code_name` | `rcode_name` | `NOERROR`, `NXDOMAIN`, `SERVFAIL` |
| `dns.answers.name` | `answers` | Answers (addresses, names, TXT text) |
| `dns.resolved_ip` | from answers | IP addresses in the answers |
| `dns.query.length` | computed | Length of the name: useful for tunnels |
| `source.ip` | `id.orig_h` | Client that asked |
| `destination.ip` | `id.resp_h` | DNS server asked |

## http (tags:http)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `http.method` | `method` | `GET`, `POST` |
| `http.virtual_host` | `host` | Host header |
| `http.uri` | `uri` | Path and query string |
| `http.useragent` | `user_agent` | User-Agent header |
| `http.status_code` | `status_code` | Response code |
| `http.referrer` | `referrer` | Referer header |
| `http.request.body.length` | `request_body_len` | Bytes uploaded |
| `http.response.body.length` | `response_body_len` | Bytes downloaded |
| `file.resp_mime_types` | `resp_mime_types` | Type of what came back |
| `http.user`, `http.password` | `username`, `password` | HTTP Basic credentials when Zeek logs them |

## ssl (tags:ssl)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `ssl.server_name` | `server_name` | SNI: the name the client asked for |
| `ssl.version` | `version` | `TLSv12`, `TLSv13` |
| `ssl.cipher` | `cipher` | Chosen cipher suite |
| `ssl.established` | `established` | Handshake completed |
| `ssl.certificate.subject`, `ssl.certificate.issuer` | `subject`, `issuer` | Server certificate (when visible) |
| `ssl.validation_status` | `validation_status` | Certificate check result |
| `hash.ja3`, `hash.ja3s` | `ja3`, `ja3s` | Client and server fingerprints (if the JA3 script is enabled) |
| `hash.ja4`, `hash.ja4s` | `ja4`, `ja4s` | Newer fingerprints (if enabled) |

## file (tags:file)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `file.name` | `filename` | Name, when the protocol gave one |
| `file.mime_type` | `mime_type` | Type detected from the content |
| `file.source` | `source` | Protocol that carried it (`HTTP`, `FTP_DATA`, `SMB`) |
| `file.bytes.total`, `file.bytes.seen` | `total_bytes`, `seen_bytes` | Size |
| `hash.md5`, `hash.sha1` | `md5`, `sha1` | Hashes computed on the wire |
| `log.id.fuid` | `fuid` | File ID |
| `log.id.uid` | `conn_uids` | Connection that carried it |
| `source.ip` / `destination.ip` | `tx_hosts` / `rx_hosts` | Sender / receiver of the file |

Files extracted by Zeek are often scanned by Strelka; its results are under `event.module:strelka` with more
hashes (including SHA-256) and file details.

## ftp (tags:ftp)

| Field | Zeek name | Meaning |
| --- | --- | --- |
| `ftp.user` | `user` | Login name |
| `ftp.password` | `password` | Usually hidden by Zeek except anonymous logins |
| `ftp.command` | `command` | `USER`, `PASS`, `RETR`, `STOR`, `LIST` |
| `ftp.argument` | `arg` | Command argument (often a file name) |
| `server.reply_code` | `reply_code` | Server answer (`226` transfer complete, `230` logged in, `530` failed) |
| `file.size` | `file_size` | Size of a transferred file |

Zeek does not log FTP passwords by default. The password is in the packets: pull PCAP for the connection (see
"Getting PCAP for an Event").

## notice (event.dataset:zeek.notice)

| Field | Meaning |
| --- | --- |
| `notice.note` | Notice type, such as `Scan::Port_Scan` or `SSL::Invalid_Server_Cert` |
| `notice.message` | Human-readable detail |

Notices depend on which Zeek scripts are enabled; an empty notice log is normal on small captures.

## Suricata alert fields

| Field | Meaning |
| --- | --- |
| `rule.name` | Signature message |
| `rule.uuid` | Signature ID (sid) |
| `rule.category` | Classification |
| `event.severity_label` | Severity |
| `network.community_id` | Same flow hash as Zeek's records of that flow |

## Field discovery

```text
tags:ssl | groupby ssl.server_name          # does the field exist and have values?
* | groupby event.dataset                   # which log types exist in this time range
_exists_:hash.ja3 | groupby hash.ja3        # is JA3 recorded on this sensor?
```

If a groupby table is empty, the field name is wrong or the field is not recorded in this range. Expand one
event of that type and read the names directly.
