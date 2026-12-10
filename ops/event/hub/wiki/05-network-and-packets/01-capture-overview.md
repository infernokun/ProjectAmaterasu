# Capture Overview with tshark

Reach for this first when you are handed `.pcap` or `.pcapng` files: how many packets, what time span, which
protocols, who talked to whom. All of it runs in a terminal with tshark and the Wireshark command-line tools.

## Size up the files

| Goal | Command |
| --- | --- |
| Everything about a file | `capinfos capture.pcap` |
| Packet count only | `capinfos -c capture.pcap` |
| Start, end, duration | `capinfos -a -e -u capture.pcap` |
| Several files, one table | `capinfos -T -c -a -e *.pcap` |
| File hashes | `capinfos -H capture.pcap` (also `sha256sum`) |
| Total packets over several files | `capinfos -c *.pcap` then add, or `mergecap` first |

```text
Number of packets:   42
Capture duration:    200.003000 seconds
Earliest packet time: 2025-12-10 10:00:00.000000
Latest packet time:   2025-12-10 10:03:20.003000
```

capinfos prints times in the local zone of the machine you run it on. Run `date` to see that zone; for UTC run
`TZ=UTC capinfos ...`.

## Merge several captures

```bash
mergecap -w all.pcap part1.pcap part2.pcap part3.pcap   # merged in time order
capinfos -c all.pcap
```

Keep the originals; analyze `all.pcap` when a question spans files. Write it in your home or `/tmp`.

## Protocol hierarchy

```bash
tshark -r capture.pcap -qz io,phs
```

```text
eth                                      frames:42 bytes:2831
  ip                                     frames:42 bytes:2831
    tcp                                  frames:32 bytes:1981
      http                               frames:2 bytes:259
      ftp                                frames:2 bytes:134
      tls                                frames:1 bytes:130
    udp                                  frames:10 bytes:850
      dns                                frames:10 bytes:850
```

Each line counts frames that contain that protocol. Indentation shows nesting. Look for the unusual entries:
`ftp`, `telnet`, `smb`, `irc`, `tftp`, `icmp` with data, or `data` (payload tshark could not identify).

`-q` stops tshark printing every packet; `-z` asks for a statistics report.

## Conversations and endpoints

| Goal | Command |
| --- | --- |
| IP pairs, bytes and duration | `tshark -r capture.pcap -qz conv,ip` |
| TCP connections | `tshark -r capture.pcap -qz conv,tcp` |
| UDP flows | `tshark -r capture.pcap -qz conv,udp` |
| Hosts with packet and byte totals | `tshark -r capture.pcap -qz endpoints,ip` |
| TCP endpoints (host and port) | `tshark -r capture.pcap -qz endpoints,tcp` |
| MAC addresses | `tshark -r capture.pcap -qz endpoints,eth` |
| Same report for a subset | `tshark -r capture.pcap -qz conv,tcp,ip.addr==10.0.0.5` |

```text
                                                           |       <-      | |       ->      | |     Total     |    Relative    |   Duration   |
                                                           | Frames  Bytes | | Frames  Bytes | | Frames  Bytes |      Start     |              |
10.0.0.5:50000             <-> 10.0.0.20:80                     2 184 bytes       3 237 bytes       5 421 bytes     5.000000000         0.0040
```

`->` is traffic from the left address to the right one, `<-` the reverse. "Relative Start" is seconds since the
first packet in the file. Conversations are sorted by total bytes, so the biggest transfer is near the top:
a good first look for data leaving the network.

## Other quick reports

| Goal | Command |
| --- | --- |
| HTTP requests by host and URI | `tshark -r capture.pcap -qz http_req,tree` |
| HTTP status codes and methods | `tshark -r capture.pcap -qz http,tree` |
| DNS summary | `tshark -r capture.pcap -qz dns,tree` |
| Packets per 60-second bucket | `tshark -r capture.pcap -qz io,stat,60` |
| Bytes per bucket for one host | `tshark -r capture.pcap -qz io,stat,60,ip.addr==10.0.0.5` |
| Count and sum in one go | `tshark -r capture.pcap -qz io,stat,0,"COUNT(frame)frame","SUM(tcp.len)tcp.len"` |
| Expert info (errors, resets) | `tshark -r capture.pcap -qz expert` |

`io,stat,0` makes one bucket that covers the whole file.

## Cut a time slice

```bash
# Keep packets from 10:00:10 up to (not including) 10:01:00, in the local zone of this machine
editcap -A "2025-12-10 10:00:10" -B "2025-12-10 10:01:00" capture.pcap slice.pcap

# Same thing in UTC regardless of this machine's zone
TZ=UTC editcap -A "2025-12-10 10:00:10" -B "2025-12-10 10:01:00" capture.pcap slice.pcap

# Keep only packets 100 to 200
editcap -r capture.pcap part.pcap 100-200

# Split into one file per 600 seconds
editcap -i 600 capture.pcap chunk.pcap
```

`-A` is "at or after", `-B` is "before". Then run any report on `slice.pcap`.

A display filter on time does the same without a new file; see "Display Filters and Fields".

## Print packets

| Goal | Command |
| --- | --- |
| One line per packet | `tshark -r capture.pcap` |
| Absolute date and time column | `tshark -r capture.pcap -t ud` |
| UTC date and time column | `TZ=UTC tshark -r capture.pcap -t ud` |
| Seconds since previous packet | `tshark -r capture.pcap -t d` (previous shown packet: `-t dd`) |
| First 20 packets | `tshark -r capture.pcap \| head -20` |
| Full detail of packet 27 | `tshark -r capture.pcap -Y 'frame.number==27' -V` |
| Hex and ASCII of packet 27 | `tshark -r capture.pcap -Y 'frame.number==27' -x` |
| Only packets that match a filter | `tshark -r capture.pcap -Y 'dns'` |

```text
   27  10.010000     10.0.0.5 → 10.0.0.20    FTP 66 Request: USER alice
```

Columns: frame number, seconds since the first packet, source, destination, protocol, length, summary.

`-c N` stops after reading N packets, not after showing N matches. With `-Y`, use `| head -N` instead, or you
may see nothing.

## Find field names

```bash
tshark -G fields | cut -f3 | grep '^dns\.'            # every DNS field name
tshark -G fields | grep -i 'server name'              # search by description
tshark -r capture.pcap -Y 'frame.number==27' -T pdml | grep -oE 'field name="[^"]+"' | sort -u   # names in one packet
tshark -r capture.pcap -Y 'frame.number==27' -T json   # field names as JSON keys
```

In the Wireshark GUI, clicking a field shows its filter name in the status bar.

## Working without the GUI

- `tcpdump -nn -r capture.pcap | head` is a quick alternative reader.
- `tcpdump -nn -r capture.pcap 'tcp port 21'` uses BPF filters (different syntax from tshark's `-Y`).
- tshark prints `Running as user "root"...` when run as root; that warning is harmless. Add `2>/dev/null` to hide it.
- Big files: put the filter in `-Y` and the fields in `-T fields` so tshark prints only what you need.
