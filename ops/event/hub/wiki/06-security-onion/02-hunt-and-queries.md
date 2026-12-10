# Hunt, Dashboards and Queries

Reach for this when you need to search Security Onion's logs: the query language in Hunt and Dashboards,
grouping and counting, the time picker, and building a query by clicking values.

## Hunt or Dashboards

Both pages search the same data with the same query language (OQL).

| Page | Best for |
| --- | --- |
| Hunt | Following a lead: one combined table per query, quick pivots |
| Dashboards | Overviews: several tables and charts at once (one per `groupby`) |
| Kibana | Raw Elasticsearch view, Discover with KQL; also linked from the console menu |

Start in Hunt. The drop-down next to the query bar lists ready-made queries (connections, DNS, HTTP, files and
more); pick one and edit it.

## Query structure

A query is a Lucene-style search, then optional pipe segments:

```text
<search> | groupby <fields> | groupby <fields> | sortby <field> | table <fields>
```

```text
tags:conn | groupby source.ip destination.ip destination.port
tags:dns | groupby dns.query.name
tags:http AND http.method:POST | groupby http.virtual_host http.uri
event.module:suricata | groupby rule.name source.ip
* | groupby -sankey source.ip destination.ip
```

## Search syntax

| Goal | Query |
| --- | --- |
| Everything | `*` |
| One field value | `source.ip:10.0.0.5` |
| Either direction for a host | `source.ip:10.0.0.5 OR destination.ip:10.0.0.5` |
| Text with spaces or special characters | `http.useragent:"curl/8.5.0"` |
| Wildcard | `dns.query.name:*.example.net` |
| Numeric range | `destination.port:[1 TO 1024]` |
| Greater than | `client.bytes:>1000000` |
| Field exists | `_exists_:ssl.server_name` |
| Field missing | `NOT _exists_:ssl.server_name` |
| Combine | `tags:ssl AND destination.port:443 AND NOT _exists_:ssl.server_name` |
| Several values | `destination.port:(21 OR 23)` |
| A subnet | `source.ip:"10.0.1.0/24"` |

`AND`, `OR`, `NOT` must be uppercase. Text matching is exact on most fields: `example.com` does not match
`www.example.com` unless you use a wildcard.

## Picking the log type

| Data | Query start |
| --- | --- |
| Zeek connections | `tags:conn` |
| DNS | `tags:dns` |
| HTTP | `tags:http` |
| TLS handshakes | `tags:ssl` |
| Files seen on the wire | `tags:file` |
| FTP | `tags:ftp` |
| Zeek notices | `event.dataset:zeek.notice` |
| Certificates | `tags:x509` |
| All alerts | `tags:alert` |
| Suricata only | `event.module:suricata` |
| Zeek only | `event.module:zeek` |

The same logs also carry `event.dataset` (for example `conn` or `zeek.conn`, depending on version). To see the
exact value on your console, open one event and read its `event.dataset`, or run `* | groupby event.dataset`.

## groupby, sortby, table

| Segment | Effect |
| --- | --- |
| `\| groupby a b c` | One table with a count for each combination of a, b, c |
| `\| groupby a \| groupby b` | Two separate tables (Dashboards shows both) |
| `\| groupby -pie a` | Pie chart |
| `\| groupby -bar a` | Bar chart |
| `\| groupby -sankey a b` | Flow diagram between two fields |
| `\| groupby -maximize a` | Fill the pane (Esc to return) |
| `\| groupby a*` | Include events where `a` is missing |
| `\| sortby a` | Sort descending; `\| sortby a^` for ascending |
| `\| table a b c` | Show only these columns in the event list (one `table` per query) |

Grouped tables are sorted by count. Click the Count column header to sort the other way, which brings rare
values to the top: the basis of most hunting.

The number of rows a group table shows is limited by the fetch limit setting in the page options; raise it when
you need every value, not just the top ones.

## Time range

- Default: the last 24 hours. Lab data may be older: widen it first if results are empty.
- Click the time picker (top right) to choose a relative range, or the clock icon for an absolute start and end.
- Re-run the search after changing it.

Check which time zone the console displays before answering in UTC: expand an event and compare its displayed
time with the raw timestamp.

## Build a query by clicking

Click any value in a table or event to get a menu:

| Menu item | Effect |
| --- | --- |
| Include | Adds `AND field:value` |
| Exclude | Adds `AND NOT field:value` |
| Only | Starts a new search for just this value (keeps the groupby) |
| Group By | Adds the field to the current group table |
| New Group By | Adds a separate table for this field |
| Numeric Ops | For numbers: less than, greater than, between |
| Clipboard | Copy the value, or the `field:value` pair |
| Actions | Hunt, Add to Case, Correlate, PCAP, VirusTotal and other lookups |

Clicking is also the surest way to learn a field's exact name: the query bar shows `field:value` after you
click Include. Field names may differ between versions; when a name on these pages does not work, click a
value in Hunt to see the exact field.

## Read one event

Expand a row (arrow on the left) to see all of its fields. Useful ones on most network events:

| Field | Meaning |
| --- | --- |
| `@timestamp` / Timestamp | When the event happened |
| `source.ip`, `source.port` | Who started the connection |
| `destination.ip`, `destination.port` | Who was contacted |
| `network.transport` | `tcp`, `udp`, `icmp` |
| `network.protocol` | Detected application protocol (`http`, `dns`, `ssl`, `ftp`) |
| `log.id.uid` | Zeek connection ID: the same value in conn, http, dns, files logs for one connection |
| `network.community_id` | Flow hash shared by Zeek and Suricata records of the same flow |
| `observer.name` | Sensor that saw it |

To see every log for one connection, click its `log.id.uid` value and choose Only, or use Actions, then
Correlate.

## Kibana basics

Kibana is linked from the console menu (it may ask you to log in with the same account).

- **Discover**: pick the index pattern, set the time range, type a KQL query such as
  `source.ip : "10.0.0.5" and destination.port : 443`. Add fields as columns from the left sidebar.
- Field names are the same as in Hunt.
- Visualize a field: click it in the sidebar to see its top values.

Hunt is usually faster for lab questions; use Kibana when you need its charts or a field Hunt does not show.
