# Event IDs That Matter

Reach for this when a question names an event ID, or when you need to know which ID records a logon, a new
account, a service, a task or a cleared log. The next page shows how to query them.

## Quick reference

| ID | Log | What happened |
| --- | --- | --- |
| 4624 | Security | Successful logon |
| 4625 | Security | Failed logon |
| 4634 | Security | Logoff (session ended) |
| 4647 | Security | User started the logoff |
| 4648 | Security | Logon with explicit credentials (runas, `net use /user:`) |
| 4672 | Security | Special (admin) privileges given to a new logon |
| 4688 | Security | New process created |
| 4697 | Security | Service installed |
| 7045 | System | Service installed (Service Control Manager) |
| 7000, 7009 | System | A service failed to start, or timed out |
| 4698 | Security | Scheduled task created (4699 deleted, 4702 updated) |
| 4720 | Security | User account created |
| 4722 | Security | User account enabled |
| 4724 | Security | Password reset by someone else |
| 4725 | Security | User account disabled |
| 4726 | Security | User account deleted |
| 4738 | Security | User account changed |
| 4728 | Security | Member added to a global security group |
| 4732 | Security | Member added to a local security group (Administrators is one) |
| 4756 | Security | Member added to a universal security group |
| 4733 | Security | Member removed from a local security group |
| 1102 | Security | The Security log was cleared |
| 104 | System | Some other log was cleared (the message names it) |
| 1116, 1117 | Defender Operational | Malware detected; action taken on it |
| 5001 | Defender Operational | Real-time protection disabled |
| 5007 | Defender Operational | Defender settings changed (exclusions show up here) |
| 4104 | PowerShell Operational | Script block logged (the code that ran) |

Log names for queries:

| Short name | Full log name |
| --- | --- |
| Security | `Security` |
| System | `System` |
| Defender | `Microsoft-Windows-Windows Defender/Operational` |
| PowerShell | `Microsoft-Windows-PowerShell/Operational` |
| OpenSSH server | `OpenSSH/Operational` |
| Task Scheduler | `Microsoft-Windows-TaskScheduler/Operational` (often disabled) |

## Read an event: Subject vs Target

Most Security events have two people in them:

- **Subject**: the account that did the action (who created the user, who cleared the log).
- **Target** or **New Account** or **Member**: the account the action was done to.

```text
A user account was created.
Subject:
    Account Name:   alice            <- who did it
New Account:
    Account Name:   bob              <- the account that was made
```

In the XML the same fields are `SubjectUserName` and `TargetUserName`. When a question asks "who created",
read the Subject.

## 4624: successful logon and logon types

Key fields: `TargetUserName`, `LogonType`, `IpAddress`, `WorkstationName`, `AuthenticationPackageName`
(NTLM or Kerberos or Negotiate), `ProcessName` (the program that asked for the logon).

| Type | Name | Typical cause |
| --- | --- | --- |
| 2 | Interactive | Typed at the console or the VM console |
| 3 | Network | File share (SMB), `net use`, most remote tools that send a hash or ticket |
| 4 | Batch | Scheduled task running as that user |
| 5 | Service | A service starting under that account |
| 7 | Unlock | Screen unlocked |
| 8 | NetworkCleartext | Network logon where the password reached the server in its unhashed form (for example IIS Basic auth) |
| 9 | NewCredentials | `runas /netonly`: same local user, other credentials for the network |
| 10 | RemoteInteractive | Remote Desktop |
| 11 | CachedInteractive | Logon with cached domain credentials, no domain controller reached |

Many 4624 events come from `SYSTEM`, `DWM-1`, `UMFD-0` and other machine accounts. Filter on the user you
care about. A 4672 at the same second as a 4624 means that logon had admin rights.

## 4625: failed logon and the status codes

Fields that matter: `TargetUserName`, `LogonType`, `IpAddress`, `Status`, `SubStatus`. `SubStatus` is the
precise reason; when it is `0x0`, read `Status`.

| Code | Meaning |
| --- | --- |
| `0xC0000064` | No such user (the name does not exist) |
| `0xC000006A` | Real user, wrong password |
| `0xC000006D` | Generic: bad user name or authentication info (look at SubStatus) |
| `0xC000006E` | Account restriction (look at SubStatus) |
| `0xC000006F` | Logon outside allowed hours |
| `0xC0000070` | Not allowed from this workstation |
| `0xC0000071` | Password expired |
| `0xC0000072` | Account disabled |
| `0xC0000193` | Account expired |
| `0xC0000224` | User must change password at next logon |
| `0xC0000234` | Account locked out |
| `0xC000015B` | That logon type is not granted to the user |

A burst of 4625 with `0xC0000064` across many names is someone guessing user names. A run of `0xC000006A`
for one name is password guessing against a real account.

## 4634, 4647 and session length

4634 (logoff) and 4647 (user pressed sign out) carry the same `TargetLogonId` as the 4624 that opened the
session. Match the logon ID to measure how long a session lasted.

## 4648: explicit credentials

Logged on the machine where someone typed other credentials: `runas /user:`, `net use \\host /user:`,
a script passing a credential. `SubjectUserName` is who ran it, `TargetUserName` the account they used, and
`TargetServerName` where it went.

## 4688: process creation

Fields: `NewProcessName` (full path), `CommandLine`, `ParentProcessName`, `SubjectUserName`. The command
line is only filled in when "Include command line in process creation events" is turned on; if it is
empty, the path is all you get. Search the messages for program names (`whoami`, `certutil`, `net`,
`powershell`) or flags (`-enc`, `delete`).

## 4697 and 7045: service installed

7045 lives in the System log and is always written. 4697 is in Security only when that audit is on.
Both carry the service name, the image path, the start type and the account it runs as:

```text
Service Name:   Example Updater
Service File Name:  C:\Users\Public\upd.exe -k run
Service Type:   user mode service
Service Start Type: auto start
Service Account:    LocalSystem
```

## Accounts and groups: 4720 to 4756

- 4720 created, 4722 enabled, 4724 password reset, 4725 disabled, 4726 deleted, 4738 changed.
- 4732 member added to a local group. The group is in `TargetUserName`; the member is `MemberSid`
  (often only a SID: match it with `Get-LocalUser | Select-Object Name, SID`).
- 4728 and 4756 are the domain versions (global and universal groups).

## 1102 and 104: a log was cleared

- **1102** is written in the Security log itself, as its first event after the clear. `SubjectUserName`
  says who cleared it.
- **104** is written in the System log for any other log that was cleared. The message names the log:

```text
The Application log file was cleared.
```

Events from before the clear are gone from that machine. Forwarded copies (a log collector) may still have
them.

## 4698: scheduled task created

The event carries `TaskName` (with its folder path) and `TaskContent`, the full task XML: triggers, the
account, and the `<Exec><Command>` and `<Arguments>` it runs. Read `TaskContent` even if the task was later
deleted.

## Defender: 1116, 1117, 5001, 5007

- 1116: a detection (threat name, path, process).
- 1117: what Defender did about it.
- 5001: real-time protection turned off.
- 5007: a setting changed. Exclusions appear as a new registry value, for example
  `New value: HKLM\SOFTWARE\Microsoft\Windows Defender\Exclusions\Paths\C:\Example = 0x0`.

## OpenSSH/Operational

The Windows OpenSSH server logs the same lines as sshd on Linux, one event per line:

```text
sshd: Accepted password for alice from 10.0.0.5 port 50412 ssh2
sshd: Failed password for bob from 10.0.0.5 port 50398 ssh2
sshd: Accepted publickey for alice from 10.0.0.5 port 50420 ssh2: ED25519 SHA256:...
sshd: subsystem request for <name> by user alice
sshd: Disconnected from user alice 10.0.0.5 port 50412
```

Each SSH logon also makes a 4624 in Security. Pair them by time and user.

## PowerShell 4104: script blocks

With script block logging on, each block of code PowerShell runs is saved, including the decoded text of an
`-EncodedCommand`. Long scripts are split across several 4104 events with the same `ScriptBlockId`. 4103
(module logging) records individual commands and their parameters.
