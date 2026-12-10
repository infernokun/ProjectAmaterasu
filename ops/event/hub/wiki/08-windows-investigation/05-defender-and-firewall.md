# Defender and Firewall

Reach for this when you suspect someone weakened the machine's defenses: Defender exclusions or disabled
protection, detections that were ignored, firewall rules that let traffic in, or ports listening that should
not be.

## Common commands

| Goal | Command |
| --- | --- |
| Is Defender on | `Get-MpComputerStatus \| Select-Object AMRunningMode, AntivirusEnabled, RealTimeProtectionEnabled, IsTamperProtected` |
| Excluded folders | `(Get-MpPreference).ExclusionPath` |
| Excluded extensions | `(Get-MpPreference).ExclusionExtension` |
| Excluded processes | `(Get-MpPreference).ExclusionProcess` |
| What Defender found | `Get-MpThreatDetection` |
| Threat names | `Get-MpThreat` |
| Enabled inbound allow rules | `Get-NetFirewallRule -Direction Inbound -Enabled True -Action Allow` |
| Listening ports | `Get-NetTCPConnection -State Listen` |

All of these need an administrator prompt. Without it, exclusions read as
`{N/A: Must be an administrator to view exclusions}`.

## Defender status

```powershell
Get-MpComputerStatus | Format-List AMRunningMode, AntivirusEnabled, RealTimeProtectionEnabled,
    BehaviorMonitorEnabled, IoavProtectionEnabled, IsTamperProtected, AntivirusSignatureLastUpdated
```

`AMRunningMode` is `Normal`, `Passive` (another antivirus is primary) or `EDR Block Mode`. A `False` in any
`...Enabled` line means that protection is off.

## Defender settings and exclusions

```powershell
Get-MpPreference | Format-List ExclusionPath, ExclusionExtension, ExclusionProcess, ExclusionIpAddress,
    DisableRealtimeMonitoring, DisableBehaviorMonitoring, DisableIOAVProtection, DisableScriptScanning
```

```text
ExclusionPath             : {C:\Example\Tools}
ExclusionExtension        : {.dat}
ExclusionProcess          :
DisableRealtimeMonitoring : False
```

Values set by Group Policy live under `HKLM:\SOFTWARE\Policies\Microsoft\Windows Defender\Exclusions` and also
show in `Get-MpPreference`. The local list is under `HKLM:\SOFTWARE\Microsoft\Windows Defender\Exclusions`,
which even administrators may be denied from reading directly; use `Get-MpPreference`.

When was an exclusion added? Event 5007 records each settings change:

```powershell
Get-WinEvent -FilterHashtable @{LogName='Microsoft-Windows-Windows Defender/Operational'; Id=5007} |
    Where-Object Message -match 'Exclusions' | Format-List TimeCreated, Message
```

## Detections

```powershell
Get-MpThreatDetection | Select-Object InitialDetectionTime, ThreatID, ProcessName, Resources, ActionSuccess
Get-MpThreat | Select-Object ThreatID, ThreatName, SeverityID, IsActive
```

Join them on `ThreatID` to get the name for a detection. The same facts are in the event log:

```powershell
Get-WinEvent -FilterHashtable @{LogName='Microsoft-Windows-Windows Defender/Operational'; Id=1116,1117,5001} |
    Format-List TimeCreated, Id, Message
```

1116 is the detection, 1117 the action taken, 5001 real-time protection switched off.

## Firewall profiles

```powershell
Get-NetFirewallProfile | Select-Object Name, Enabled, DefaultInboundAction, DefaultOutboundAction, LogFileName
```

A profile with `Enabled False` lets everything through.

## Inbound rules with their ports

Rules and their ports are separate objects. Join them:

```powershell
Get-NetFirewallRule -Direction Inbound -Enabled True -Action Allow | ForEach-Object {
    $port = $_ | Get-NetFirewallPortFilter
    $addr = $_ | Get-NetFirewallAddressFilter
    $app  = $_ | Get-NetFirewallApplicationFilter
    [pscustomobject]@{
        Name     = $_.DisplayName
        Group    = $_.DisplayGroup
        Protocol = $port.Protocol
        Port     = $port.LocalPort -join ','
        Remote   = $addr.RemoteAddress -join ','
        Program  = $app.Program
    }
} | Format-Table -AutoSize -Wrap
```

This is slow (a minute on a busy server). Narrow first if you can:

```powershell
Get-NetFirewallRule -DisplayName '*Remote*' | Get-NetFirewallPortFilter
Get-NetFirewallRule -Direction Inbound -Enabled True | Where-Object { -not $_.DisplayGroup } |
    Select-Object DisplayName, Name, Profile, Action
```

Built-in Windows rules belong to a group (`DisplayGroup` like "Remote Desktop" or "File and Printer
Sharing"). A rule with a Windows-sounding name but no group, an unusual port, or `Any` remote address was
probably added by hand. Compare its `Name` (an internal id) too: built-in rules have names like
`RemoteDesktop-UserMode-In-TCP`, hand-made ones usually a GUID.

From cmd:

```text
netsh advfirewall show allprofiles
netsh advfirewall firewall show rule name=all dir=in
netsh advfirewall firewall show rule name="Example Rule" verbose
```

## Firewall changes in the event log

```powershell
Get-WinEvent -LogName 'Microsoft-Windows-Windows Firewall With Advanced Security/Firewall' |
    Where-Object Message -match 'rule has been' | Format-List TimeCreated, Id, Message
```

The messages read "A rule has been added", "modified" or "deleted", followed by the rule's name, ports and
application. The event IDs differ between Windows versions (2004 to 2006 on older builds, 2097 and up on
newer ones), so match on the text.

## What is listening

```powershell
Get-NetTCPConnection -State Listen | Sort-Object LocalPort |
    Select-Object LocalAddress, LocalPort, OwningProcess,
        @{n='Process'; e={ (Get-Process -Id $_.OwningProcess -ErrorAction SilentlyContinue).Path }}
Get-NetTCPConnection -State Established | Select-Object LocalPort, RemoteAddress, RemotePort, OwningProcess
```

From cmd: `netstat -ano` (the last column is the process id; `tasklist /fi "PID eq 1234"` names it).

A rule that opens a port with nothing listening on it may be waiting for a tool that runs later.

## Checklist

- Defender on, tamper protection on, signatures recent.
- Every exclusion (path, extension, process, address) explained.
- Detections reviewed, and 5001 or 5007 events dated.
- Enabled inbound allow rules: each one has a group or a reason.
- Listening ports match the rules and the services you expect.
