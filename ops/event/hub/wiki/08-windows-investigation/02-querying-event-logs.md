# Querying Event Logs

Reach for this when you know which event ID you want and need to pull it out: on the Windows machine with
`Get-WinEvent` or `wevtutil`, or on Linux from forwarded or exported copies with grep, awk and jq.

## Common queries

| Goal | Command |
| --- | --- |
| All events with one ID | `Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4720}` |
| Several IDs | `Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4720,4722,4732}` |
| Read the whole message | `... \| Format-List TimeCreated, Id, Message` |
| Newest 20 only | `Get-WinEvent -LogName System -MaxEvents 20` |
| Since a time | `Get-WinEvent -FilterHashtable @{LogName='System'; StartTime=(Get-Date).AddDays(-2)}` |
| Text search in messages | `... \| Where-Object Message -match 'certutil'` |
| Which logs have events | `Get-WinEvent -ListLog * \| Where-Object RecordCount -gt 0` |
| Read a saved .evtx file | `Get-WinEvent -Path C:\Temp\saved.evtx` |
| Count by ID | `Get-WinEvent -LogName Security \| Group-Object Id \| Sort-Object Count -Descending` |

Reading Security needs an administrator prompt. "No events were found that match the specified selection
criteria" is an error message, not a crash: it means the filter matched nothing.

## Get-WinEvent -FilterHashtable

The filter runs inside the event log service, so it is fast. Keys you can use:

```powershell
Get-WinEvent -FilterHashtable @{
    LogName      = 'Security'
    Id           = 4625
    StartTime    = [datetime]'2026-11-30 00:00'
    EndTime      = [datetime]'2026-12-01 00:00'
}
```

Other keys: `ProviderName`, `Level` (2 error, 3 warning, 4 information), and `Data` (matches any event data
value exactly, for example `Data='alice'`).

## Read the full event

`Format-Table` cuts messages. Use a list:

```powershell
Get-WinEvent -FilterHashtable @{LogName='System'; Id=7045} | Format-List TimeCreated, Id, Message
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4720} -MaxEvents 1 | Format-List *
```

`Format-List *` shows every property, including `Properties` (the event data values in order),
`ProviderName`, `MachineName` and `RecordId`.

## Pull named fields out of the event data

The message text is for humans. For counting and filtering, turn each event's XML into an object with
named fields. This works for any event ID:

```powershell
function Get-EventData {
    process {
        $x = [xml]$_.ToXml()
        $o = [ordered]@{ Time = $_.TimeCreated.ToUniversalTime().ToString('yyyy-MM-dd HH:mm:ss'); Id = $_.Id }
        foreach ($d in $x.Event.EventData.Data) { $o[$d.Name] = $d.'#text' }
        [pscustomobject]$o
    }
}

Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4625} | Get-EventData |
    Select-Object Time, TargetUserName, LogonType, IpAddress, SubStatus
```

Example output:

```text
Time                TargetUserName LogonType IpAddress SubStatus
----                -------------- --------- --------- ---------
2026-11-30 03:12:09 admin          3         10.0.0.66 0xc0000064
2026-11-30 03:12:11 alice          3         10.0.0.66 0xc000006a
```

Then count, sort and filter like any objects:

```powershell
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4625} | Get-EventData |
    Where-Object LogonType -eq '3' | Group-Object TargetUserName | Sort-Object Count -Descending
```

## Properties by position

Without the helper, `$_.Properties[n].Value` gives the nth data field. The positions differ per event ID:

| Event | Useful positions |
| --- | --- |
| 4624 | 1 SubjectUserName, 5 TargetUserName, 8 LogonType, 10 AuthenticationPackageName, 11 WorkstationName, 18 IpAddress |
| 4625 | 5 TargetUserName, 7 Status, 9 SubStatus, 10 LogonType, 13 WorkstationName, 19 IpAddress |
| 4720 | 0 TargetUserName (new account), 4 SubjectUserName (creator) |

```powershell
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4624} |
    ForEach-Object { '{0}  {1}  type {2}  from {3}' -f $_.TimeCreated, $_.Properties[5].Value, $_.Properties[8].Value, $_.Properties[18].Value }
```

If in doubt, print them all once: `($e.Properties | ForEach-Object Value)` for one event `$e`.

## -FilterXPath: filter on a data field

Filter on a named field inside the log service, which is faster than `Where-Object` on a big log:

```powershell
Get-WinEvent -LogName Security -FilterXPath "*[System[EventID=4624] and EventData[Data[@Name='TargetUserName']='alice']]"
Get-WinEvent -LogName Security -FilterXPath "*[System[(EventID=4624 or EventID=4625)]]"
Get-WinEvent -LogName Security -FilterXPath "*[System[EventID=4624] and EventData[Data[@Name='LogonType']='10']]"
```

The field name and value are case-sensitive in XPath. `alice` does not match `Alice`.

## Times: local vs UTC

`TimeCreated` is in the machine's local time zone. Questions often want UTC:

```powershell
Get-TimeZone
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=1102} |
    ForEach-Object { $_.TimeCreated.ToUniversalTime().ToString('yyyy-MM-dd HH:mm:ss') }
```

## wevtutil from cmd

```text
wevtutil el                                             list log names
wevtutil gli Security                                   size, record count, last write time
wevtutil qe Security /q:"*[System[(EventID=4720)]]" /f:text /c:5 /rd:true
wevtutil qe System /q:"*[System[(EventID=7045)]]" /f:text
wevtutil epl Security C:\Users\alice\security-copy.evtx  export a copy
```

`/c:5` limits to 5 events, `/rd:true` reads newest first, `/f:text` prints readable text (the default is
XML). Exporting a copy does not change the log.

## Export to CSV or JSON

```powershell
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4624,4625} | Get-EventData |
    Export-Csv C:\Users\alice\logons.csv -NoTypeInformation

Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4624,4625} | Get-EventData |
    ConvertTo-Json -Depth 3 | Out-File C:\Users\alice\logons.json -Encoding utf8
```

Converting the time to a string first (as `Get-EventData` does) avoids the `/Date(...)/` format that
Windows PowerShell 5.1 writes for dates in JSON.

Copy it to Linux (Windows OpenSSH accepts forward slashes):

```bash
scp alice@10.0.0.20:C:/Users/alice/logons.json .
jq -r '.[] | select(.Id == 4625) | .TargetUserName' logons.json | sort | uniq -c | sort -rn
jq -r '.[] | [.Time, .TargetUserName, .LogonType, .IpAddress] | @tsv' logons.json
```

## Forwarded logs on a Linux collector

Windows events are often shipped to a syslog collector as one line per event with `Key=Value` pairs.
The event ID usually sits in brackets after the program tag:

```text
2026-11-30T03:12:09.512Z host01 Microsoft-Windows-Security-Auditing[4625]: EventID=4625 TargetUserName=admin LogonType=3 IpAddress=10.0.0.66 SubStatus=0xC0000064 ...
```

Look at one line first (`head -1 file`) to see the real key names. Then:

| Goal | Command |
| --- | --- |
| All events of one ID | `grep '\[4625\]' security.log` |
| Events for one user | `grep '\[4624\]' security.log \| grep -w 'TargetUserName=alice'` |
| Count by one field | `grep '\[4625\]' security.log \| grep -o 'TargetUserName=[^ ]*' \| sort \| uniq -c \| sort -rn` |
| Count by event ID | `grep -o '\[[0-9]*\]:' security.log \| sort \| uniq -c \| sort -rn` |
| Events in a time window | `awk '$1 >= "2026-11-30T03:00" && $1 < "2026-11-30T04:00"' security.log` |
| Read slowly | `less -S security.log` (left and right arrows scroll) |

To print chosen fields side by side, paste this function into your shell. It handles quoted values too:

```bash
kv() {
  awk -v keys="$*" 'BEGIN { n = split(keys, k, " ") }
  { out = $1
    for (i = 1; i <= n; i++) {
      v = "-"
      if (match($0, "[ \t]" k[i] "=(\"[^\"]*\"|[^ \t]*)")) {
        v = substr($0, RSTART + length(k[i]) + 2, RLENGTH - length(k[i]) - 2); gsub(/"/, "", v)
      }
      out = out "  " v
    }
    print out }'
}

grep '\[4624\]' security.log | kv TargetUserName LogonType IpAddress
```

```text
2026-11-30T03:15:40.117Z  alice  3  10.0.0.66
```

The first column is the line's timestamp. Collectors usually store UTC; check the collector's README.
