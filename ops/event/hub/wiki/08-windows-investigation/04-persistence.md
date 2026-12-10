# Persistence: Run Keys, Tasks, Services

Reach for this when you are hunting for what restarts an intruder's program: Run keys, scheduled tasks,
services, Image File Execution Options, startup folders and WMI subscriptions. Document what you find; do
not delete it.

## Where to look

| Place | Command |
| --- | --- |
| Run keys, machine | `Get-ItemProperty HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Run` |
| Run keys, current user | `Get-ItemProperty HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Run` |
| Scheduled tasks | `Get-ScheduledTask` (details below) |
| Services | `Get-CimInstance Win32_Service \| Select-Object Name, StartMode, StartName, PathName` |
| IFEO debuggers | `HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Image File Execution Options` |
| Startup folders | `C:\ProgramData\Microsoft\Windows\Start Menu\Programs\StartUp` and each user's |
| WMI subscriptions | `Get-CimInstance -Namespace root\subscription -ClassName __EventConsumer` |

Red flags anywhere: paths under `C:\Users\Public`, `C:\ProgramData`, `\Temp\`, `\AppData\`; `powershell`
with `-enc`, `-w hidden` or `-nop`; `wscript`, `mshta`, `rundll32` running a script; names that copy a real
product but sit in the wrong place.

## Run and RunOnce keys

Every value under these keys runs at logon. HKLM runs for every user; HKCU for one.

```text
HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Run
HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\RunOnce
HKLM\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Run
HKCU\SOFTWARE\Microsoft\Windows\CurrentVersion\Run
HKCU\SOFTWARE\Microsoft\Windows\CurrentVersion\RunOnce
```

`Get-ItemProperty` mixes in `PSPath` and friends. This lists only the real values:

```powershell
$k = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Run'
$item = Get-Item $k
$item.Property | ForEach-Object { [pscustomobject]@{ Name = $_; Value = $item.GetValue($_) } } | Format-Table -AutoSize -Wrap
```

From cmd:

```text
reg query HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Run
reg query HKCU\SOFTWARE\Microsoft\Windows\CurrentVersion\Run
```

Other users' HKCU only loads while they are logged on. Their loaded hives are under `HKU`:

```powershell
Get-ChildItem Registry::HKEY_USERS | Select-Object PSChildName
Get-ItemProperty 'Registry::HKEY_USERS\S-1-5-21-1111111111-2222222222-3333333333-1001\SOFTWARE\Microsoft\Windows\CurrentVersion\Run'
```

`SecurityHealth` (the Windows Security tray icon) is normal in HKLM. For every other value, ask whether the
name matches what the command actually runs, and whether that product would really install itself there.

## Scheduled tasks

List every task with what it runs. Intruders hide tasks in folders that look like Microsoft's:

```powershell
Get-ScheduledTask | Select-Object TaskPath, TaskName, State, Author,
    @{n='Execute';   e={ ($_.Actions | ForEach-Object Execute) -join '; ' }},
    @{n='Arguments'; e={ ($_.Actions | ForEach-Object Arguments) -join '; ' }} |
    Format-Table -AutoSize -Wrap
```

Narrow it down:

```powershell
# Not in the usual Microsoft folder
Get-ScheduledTask | Where-Object TaskPath -notlike '\Microsoft\Windows\*'

# Actions that run scripts or come from user-writable folders
Get-ScheduledTask | Where-Object { "$($_.Actions.Execute) $($_.Actions.Arguments)" -match 'powershell|wscript|cmd|ProgramData|Users\\Public|Temp|AppData' }

# One task in full
$t = Get-ScheduledTask -TaskPath '\Example\' -TaskName 'Nightly Job'
$t.Actions | Format-List Execute, Arguments, WorkingDirectory
$t.Triggers | Format-List *
$t.Principal | Format-List UserId, RunLevel, LogonType
$t | Get-ScheduledTaskInfo | Format-List LastRunTime, LastTaskResult, NextRunTime
```

Trigger types show as `CimClass` names: `MSFT_TaskLogonTrigger` (any logon), `MSFT_TaskBootTrigger`,
`MSFT_TaskDailyTrigger`, `MSFT_TaskTimeTrigger`, `MSFT_TaskEventTrigger`.

```powershell
Get-ScheduledTask | Where-Object { $_.Triggers.CimClass.CimClassName -contains 'MSFT_TaskLogonTrigger' } |
    Select-Object TaskPath, TaskName, Author
```

The raw XML, as Windows stores it (also in `C:\Windows\System32\Tasks\<folder>\<name>`):

```powershell
Export-ScheduledTask -TaskPath '\Example\' -TaskName 'Nightly Job'
```

From cmd:

```text
schtasks /query /fo LIST /v                    every task, every field (long)
schtasks /query /tn "\Example\Nightly Job" /fo LIST /v
schtasks /query /tn "\Example\Nightly Job" /xml
```

## Decode an -EncodedCommand

`powershell -enc <text>` takes base64 of UTF-16LE text. Decode it without running it:

```powershell
$b64 = 'dwByAGkAdABlAC0AbwB1AHQAcAB1AHQAIAAnAGgAaQAnAA=='
[Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($b64))
```

```text
write-output 'hi'
```

On Linux: `echo "$b64" | base64 -d | iconv -f UTF-16LE -t UTF-8`.

## Services

```powershell
Get-CimInstance Win32_Service |
    Select-Object Name, DisplayName, State, StartMode, StartName, PathName |
    Where-Object PathName -notmatch '^"?C:\\Windows\\' | Format-Table -AutoSize -Wrap
```

`PathName` is the binary plus its arguments. Most real services run from `C:\Windows\` or
`C:\Program Files\`. `StartName` is the account (`LocalSystem` is full control).

From cmd or PowerShell (in PowerShell type `sc.exe`, because `sc` is an alias for `Set-Content`):

```text
sc.exe query state= all
sc.exe qc ExampleSvc
sc.exe qdescription ExampleSvc
```

```text
SERVICE_NAME: ExampleSvc
        START_TYPE         : 2   AUTO_START
        BINARY_PATH_NAME   : C:\Windows\Temp\svchelper.exe -k run
        SERVICE_START_NAME : LocalSystem
```

The registry copy is `HKLM:\SYSTEM\CurrentControlSet\Services\<name>` (value `ImagePath`). The install
event is 7045 in the System log; a service whose file is missing also logs 7000 at each boot.

## Image File Execution Options (IFEO)

A `Debugger` value under `IFEO\<program>.exe` makes Windows start the debugger instead of the program. Some
programs (the accessibility tools) can be started from the logon screen, which makes this a backdoor.

```powershell
Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Image File Execution Options' |
    Where-Object { $_.GetValue('Debugger') } |
    ForEach-Object { [pscustomobject]@{ Program = $_.PSChildName; Debugger = $_.GetValue('Debugger') } }
```

Accessibility programs reachable from the logon screen: `sethc.exe`, `utilman.exe`, `osk.exe`,
`magnify.exe`, `narrator.exe`, `displayswitch.exe`. Also check `GlobalFlag` there and
`HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\SilentProcessExit` (`MonitorProcess`).

## Startup folders

```powershell
Get-ChildItem 'C:\ProgramData\Microsoft\Windows\Start Menu\Programs\StartUp' -Force
Get-ChildItem 'C:\Users\*\AppData\Roaming\Microsoft\Windows\Start Menu\Programs\Startup' -Force
```

Read a shortcut's target:

```powershell
(New-Object -ComObject WScript.Shell).CreateShortcut('C:\Users\alice\AppData\Roaming\Microsoft\Windows\Start Menu\Programs\Startup\x.lnk').TargetPath
```

## Winlogon

`Userinit` should be `C:\Windows\system32\userinit.exe,` and `Shell` should be `explorer.exe`:

```powershell
Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' | Select-Object Userinit, Shell
```

## WMI event subscriptions

Three parts: a filter (when), a consumer (what runs), a binding joining them. A clean machine usually has
none or only `SCM Event Log Consumer`.

```powershell
Get-CimInstance -Namespace root\subscription -ClassName __EventFilter | Select-Object Name, Query
Get-CimInstance -Namespace root\subscription -ClassName __EventConsumer | Select-Object Name, CommandLineTemplate, ScriptText
Get-CimInstance -Namespace root\subscription -ClassName __FilterToConsumerBinding | Select-Object Filter, Consumer
```

## Autoruns-style sweep

When you are not sure where to start, check these in order: Run keys (HKLM and every loaded HKU), tasks
outside `\Microsoft\Windows\` plus tasks inside it with odd actions, services not under `C:\Windows`, IFEO,
startup folders, Winlogon, WMI.
