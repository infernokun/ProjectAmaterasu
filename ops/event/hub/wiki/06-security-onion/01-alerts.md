# Alerts Page

Reach for this when you open the Security Onion console (SOC) and need to make sense of the Alerts page: what
the grouped rows mean, how to drill in, and the difference between acknowledging and escalating. Written for
Security Onion 2.4 and later; menu names can differ slightly between versions.

## What the Alerts page shows

Alerts are events that a detection fired on: Suricata network rules (NIDS), and on some setups Sigma rules on
logs or YARA rules on extracted files. Every alert carries the rule that fired plus the event's source and
destination.

By default the page groups alerts so that one row is one rule:

| Column | Meaning |
| --- | --- |
| Count | How many alerts in the time range |
| `rule.name` | The rule (signature) that fired |
| `event.module` | Which engine produced it (for example `suricata`) |
| `event.severity_label` | `low`, `medium`, `high`, `critical` |

Change the grouping with the query drop-down above the table (for example "Group By Source IP, Name" or
"Group By Destination IP, Name"). The query behind each choice is plain text in the query bar, so you can edit it:

```text
* | groupby rule.name event.module* event.severity_label
* | groupby source.ip rule.name event.severity_label
* | groupby destination.port rule.name
```

## Time range

The time picker is at the top right; the default is the last 24 hours. Lab data is often older than that, so
an empty page usually means the range is wrong. Widen it (for example the last 30 days) or switch to an
absolute range with the clock icon, then press the search button.

Check which time zone the console displays before you copy a time into a "UTC" answer: it may follow your
browser or a per-user setting. Compare a displayed time with the raw event (expand it) if unsure.

## Drill in

| Action | Result |
| --- | --- |
| Click the count or a value in a grouped row | Menu: Include, Exclude, Only, Group By, Actions |
| Include / Exclude | Adds `AND field:value` / `AND NOT field:value` to the query |
| Click the arrow at the left of a row | Expands it to the individual alerts |
| Expand one alert | Shows every field of that event, including the rule text and the payload when present |
| Actions menu on a value | Hunt, Add to Case, Correlate, PCAP, and lookups such as VirusTotal |

From a single alert, the most useful fields are `source.ip`, `source.port`, `destination.ip`,
`destination.port`, `network.community_id`, and the rule details (`rule.name`, `rule.uuid` (usually the signature ID),
`rule.category`).

## Rule details

An expanded Suricata alert shows the rule that fired. Reading it tells you why the alert fired:

```text
alert http $HOME_NET any -> $EXTERNAL_NET any (msg:"LOCAL curl User-Agent outbound"; flow:established,to_server;
  http.user_agent; content:"curl/"; startswith; classtype:policy-violation; sid:1000001; rev:1;)
```

| Part | Meaning |
| --- | --- |
| `alert http` | Action and protocol |
| `$HOME_NET any -> $EXTERNAL_NET any` | Direction: inside to outside |
| `msg:` | The name you see in `rule.name` |
| `content:` | Bytes or text the rule matched |
| `sid:` | Signature ID: the number to quote or search for |

The Detections page (where present) lists every rule and lets an administrator tune or disable them. Players
usually only need to read rules, not change them.

## Acknowledge versus escalate

| Icon | Action | Use it when |
| --- | --- | --- |
| Bell | Acknowledge | You have looked and it is understood or harmless; it leaves the default view |
| Blue exclamation | Escalate | It needs investigation: it goes to Cases (new or existing case) |

Acknowledged alerts are not deleted. Turn on the `Acknowledged` toggle (or `Escalated`) in the options to see
them again; clicking the bell there removes the acknowledgement.

On a shared training console, other players may be looking at the same alerts. Do not acknowledge alerts unless
the lab asks you to; it hides them from everyone's default view.

## From alert to evidence

1. Expand the alert and note `source.ip`, `destination.ip`, ports and the time.
2. Actions, then **Correlate** finds the Zeek logs for the same connection (it matches on IDs such as
   `network.community_id` and the Zeek `uid`).
3. Actions, then **Hunt** searches all logs for one value (an IP, a domain).
4. Actions, then **PCAP** opens the packets for that connection (see "Getting PCAP for an Event").

## Typical questions and where to look

| Question | Where |
| --- | --- |
| Which rule fired most | Default grouping, sort by count |
| Which host triggered a rule | Click the rule name, Include, then Group By `source.ip` |
| When did it first fire | Expand the rule's alerts, sort by time ascending |
| Which signature ID | Expand an alert: `rule.uuid` or `sid:` in the rule text |
| Severity of a rule | `event.severity_label` column |
| Everything about one host | Hunt with `source.ip:10.0.0.5 OR destination.ip:10.0.0.5` |
