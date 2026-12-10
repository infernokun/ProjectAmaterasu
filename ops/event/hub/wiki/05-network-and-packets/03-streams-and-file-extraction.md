# Following Streams and Extracting Files

Reach for this when you need to read a whole conversation (an HTTP exchange, an FTP or Telnet session) or carve
a downloaded file out of a capture to hash it or look inside.

## Find the stream number

tshark numbers every TCP connection: the `tcp.stream` field. Find the one you want first:

```bash
# Streams that carried an HTTP request, with what was asked
tshark -r capture.pcap -Y 'http.request' -T fields -e tcp.stream -e ip.src -e http.host -e http.request.uri

# Streams to a port
tshark -r capture.pcap -Y 'tcp.port == 23 && tcp.flags.syn == 1 && tcp.flags.ack == 0' -T fields -e tcp.stream -e ip.src -e ip.dst

# All streams with their endpoints
tshark -r capture.pcap -T fields -e tcp.stream -e ip.src -e tcp.srcport -e ip.dst -e tcp.dstport | sort -un | head
```

## Follow a stream

```bash
tshark -r capture.pcap -q -z follow,tcp,ascii,9
```

```text
===================================================================
Follow: tcp,ascii
Filter: tcp.stream eq 9
Node 0: 10.0.0.5:50000
Node 1: 10.0.0.20:80
75
GET /files/report.txt HTTP/1.1
Host: example.com
User-Agent: curl/8.5

	76
HTTP/1.1 200 OK
Content-Type: text/plain
Content-Length: 11

hello file
===================================================================
```

The number before each block is its length in bytes. Blocks indented with a tab came from Node 1 (the server
side here); the others from Node 0.

| Mode | Use |
| --- | --- |
| `follow,tcp,ascii,N` | Readable text; non-printable bytes become dots |
| `follow,tcp,raw,N` | Hex of each block, for saving binary data |
| `follow,tcp,hex,N` | Hex dump with offsets and ASCII |
| `follow,udp,ascii,N` | UDP "stream" (`udp.stream`) |
| `follow,http,ascii,N` | HTTP with chunked or gzip bodies decoded |
| `follow,tls,ascii,N` | TLS, only if you have the session keys |
| `follow,tcp,ascii,10.0.0.5:50000,10.0.0.20:80` | Pick the connection by its addresses instead of number |

Telnet sessions echo each typed character back, so a password typed at a prompt appears once (not echoed) and
user names appear twice. Read the client side (Node 0 for a client-initiated session) to see what was typed.

## Export files from HTTP

```bash
mkdir -p ~/objects
tshark -r capture.pcap -q --export-objects http,$HOME/objects
ls -la ~/objects
```

Other protocols work the same way: `smb`, `tftp`, `imf` (email), `ftp-data`, `dicom`. To list the types your
version supports, give it a type that does not exist: `tshark -r capture.pcap --export-objects list,/tmp/x`.

File names come from the URL. Several downloads of the same name get suffixes like `(1)`. Match a file to its
request by size and time:

```bash
tshark -r capture.pcap -Y 'http.response' -T fields -e frame.time_utc -e tcp.stream -e http.content_type -e http.content_length
```

## Hash and inspect what you carved

```bash
cd ~/objects
file *                         # real type, whatever the name says
sha256sum stage.zip            # hash for an indicator
md5sum stage.zip; sha1sum stage.zip
unzip -l stage.zip             # list a zip without extracting
unzip -p stage.zip run.ps1     # print one member to the screen
strings -n 8 payload.bin | head
xxd payload.bin | head         # magic bytes: PK = zip, MZ = Windows exe, 1f8b = gzip, %PDF
```

Extract into a separate folder and do not run what you carved. Read it.

## Carve a file by hand

When export-objects misses it (odd port, FTP data, raw TCP), save the server-to-client bytes yourself:

```bash
# Raw hex of stream 15, data blocks only, server side only (tab-indented lines), back to binary
tshark -r capture.pcap -q -z follow,tcp,raw,15 | sed -n '/^Node 1/,/^====/p' | grep -P '^\t' | tr -d '\t\n' | xxd -r -p > stream15.bin
file stream15.bin
```

For an HTTP response, the file starts after the blank line that ends the headers. Strip them:

```bash
python3 -c 'import sys; d = open(sys.argv[1], "rb").read(); open(sys.argv[2], "wb").write(d.split(b"\r\n\r\n", 1)[1])' stream15.bin body.bin
```

For an FTP download or upload, the file is the whole data connection (one stream per file). Find it with
`ftp-data`, check `tcp.stream`, follow it in raw mode as above, and take whichever side sent the data.

## Count bytes in a transfer

```bash
# Payload bytes in stream 15, both directions
tshark -r capture.pcap -Y 'tcp.stream eq 15' -T fields -e tcp.len | awk '{s += $1} END {print s}'

# One direction only
tshark -r capture.pcap -Y 'tcp.stream eq 15 && ip.src == 10.0.0.20' -T fields -e tcp.len | awk '{s += $1} END {print s}'
```

`conv,tcp` byte totals include headers; `tcp.len` counts only payload. Questions about "file data" usually mean
payload bytes.

## Cleartext protocols to check

| Protocol | Filter | What leaks |
| --- | --- | --- |
| FTP | `ftp` | `USER`, `PASS`, file names in `STOR`/`RETR` |
| Telnet | `telnet` | Everything typed, including passwords |
| HTTP Basic auth | `http.authorization` | Base64 of `user:password` |
| HTTP forms | `http.request.method == "POST"` | Form fields in the body (`urlencoded-form.key`, `urlencoded-form.value`) |
| POP3 / IMAP / SMTP | `pop \|\| imap \|\| smtp` | `USER`/`PASS`, `LOGIN`, `AUTH` |
| SNMP v1/v2c | `snmp` | Community string |

```bash
tshark -r capture.pcap -Y 'http.authorization' -T fields -e http.authorization
echo 'YWxpY2U6c2VjcmV0MQ==' | base64 -d          # alice:secret1
tshark -r capture.pcap -Y 'http.request.method == "POST"' -T fields -e http.request.uri -e urlencoded-form.key -e urlencoded-form.value

# Whole request body: http.file_data prints hex in tshark 4.x, so convert it
tshark -r capture.pcap -Y 'http.request.method == "POST"' -T fields -e http.file_data | xxd -r -p; echo
```
