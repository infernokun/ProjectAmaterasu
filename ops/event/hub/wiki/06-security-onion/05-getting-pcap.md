# Getting PCAP for an Event

Reach for this when logs are not enough: you need the actual packets of a connection to read a password, see
exact timing, or carve a file. Security Onion keeps full packet capture and can pull the packets for one
connection from Alerts, Hunt or Dashboards.

## Pivot from an event

1. Find the event (an alert, or a Zeek `conn`, `http`, `ftp` record) in Alerts, Hunt or Dashboards.
2. Click a value in that row (or open the row's menu) and choose **Actions**, then **PCAP**.
3. The PCAP page opens with the packets of that connection.

The PCAP action only appears for events that have source and destination addresses and ports. If it is missing,
open the connection's `conn` record instead (search its `log.id.uid`) and pivot from there.

Retrieval can take a few seconds to a minute: it is a job on the sensor. Old traffic may have rolled out of
storage on a busy sensor.

## Read the packets in the browser

| Control | Effect |
| --- | --- |
| Row list | One row per packet: time, addresses, ports, flags, length |
| Expand a row | Payload of that packet |
| Show all packet data | Payload for every row at once |
| HEX toggle | Hex dump instead of text |
| Both toggles off | Readable transcript of the conversation, like "follow stream" |
| LOAD MORE / Rows per page | Page through long connections |

For cleartext protocols (FTP, Telnet, HTTP, SMTP), the transcript view shows logins and commands as typed.

Select text in the payload to send it to CyberChef or another configured action (for example to decode Base64).

## Download the PCAP

The download button at the right of the PCAP header saves a `.pcap` of that connection. Open it with tshark or
Wireshark on your own machine:

```bash
capinfos session.pcap
tshark -r session.pcap -q -z follow,tcp,ascii,0
tshark -r session.pcap -q --export-objects http,./objects
```

The single-connection PCAP is small; stream number 0 is usually the connection you asked for. See the network
book for display filters, following streams and carving files.

## PCAP page directly

The PCAP page lists jobs you (and possibly other users) already pulled. To request a new one without a starting
event, click the add button (`+`) and fill in what you know: sensor, source and destination IP and port, and a
time window. A tight time window returns faster.

## Correlate first, then PCAP

Several log records can describe the same connection. Before pulling packets, make sure you have the right one:

```text
log.id.uid:CHhAvVabc123
network.community_id:"1:abc..."
```

Searching the `uid` shows the `conn` record plus every protocol record for it. Actions, then **Correlate** does
this for you from any event.

## Typical uses

| Need | What to do in the PCAP |
| --- | --- |
| FTP password | Transcript view: `PASS ...` line from the client |
| Telnet login | Transcript view: the name is echoed back, the password is not |
| Name of an uploaded file | FTP `STOR` command in the control connection |
| Size of transferred data | Download the PCAP, then sum `tcp.len` with tshark on the data connection |
| A downloaded file's hash | Download the PCAP, export objects or carve the body, then `sha256sum` |
| Exact beacon timing | Download PCAPs (or a time window) and print `frame.time_delta_displayed` |
| What a scanner sent | PCAP of one probe connection |

## When PCAP is empty or missing

- The time range is outside what the sensor still stores.
- The event came from a host log, not network traffic, so there are no packets.
- The connection was on an interface the sensor does not monitor.
- The job is still running: wait and refresh the PCAP page.

In those cases, answer from the logs (Zeek fields) or ask the event staff whether the lab ships a capture file
to analyze on the bastion instead.
