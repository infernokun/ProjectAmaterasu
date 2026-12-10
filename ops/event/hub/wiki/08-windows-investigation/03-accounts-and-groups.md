# Accounts and Groups

Reach for this when you need to list the local users, see who is an administrator, spot an account that
should not exist, or find when an account last signed in.

## Common commands

| Goal | Command |
| --- | --- |
| List local users (incomplete, see below) | `net user` |
| One user's details | `net user alice` |
| Members of Administrators | `net localgroup administrators` |
| List all local groups | `net localgroup` |
| Every local user, with state | `Get-LocalUser \| Select-Object Name, Enabled, LastLogon, PasswordLastSet, Description` |
| Administrators (PowerShell) | `Get-LocalGroupMember Administrators` |
| Groups of the current login | `whoami /groups` |
| Who is logged on now | `query user` |
| Profile folders | `Get-ChildItem C:\Users -Force` |

## Users net user does not show

`net user` skips names that end in `$`, the same way it hides computer accounts. An intruder can create
`helpdesk$` and it disappears from `net user`, but `Get-LocalUser` lists it:

```powershell
Get-LocalUser | Select-Object Name, Enabled, SID
Get-LocalUser | Where-Object Name -like '*$'
```

Compare the two lists side by side:

```powershell
$net = (net user) -join ' ' -split '\s+'
Get-LocalUser | Where-Object { $net -notcontains $_.Name } | Select-Object Name, Enabled
```

`net user helpdesk$` still works when you type the full name.

## Who is in each group

`Get-LocalGroupMember` takes one group. Loop over all of them to see every membership at once:

```powershell
Get-LocalGroup | ForEach-Object {
    $g = $_.Name
    Get-LocalGroupMember -Group $g -ErrorAction SilentlyContinue |
        Select-Object @{n='Group'; e={$g}}, Name, ObjectClass, PrincipalSource
} | Format-Table -AutoSize
```

Groups that grant real power besides Administrators: `Remote Desktop Users` (RDP logon), `Remote Management
Users` (WinRM), `Backup Operators` (read any file), `Event Log Readers`, `Hyper-V Administrators`.

If `Get-LocalGroupMember` fails with "Failed to compare two elements in the array", the group holds a SID
that no longer resolves. Fall back to `net localgroup <name>`, which lists what it can.

## One user in detail

```text
C:\> net user alice
User name                    alice
Account active               Yes
Account expires              Never
Password last set            11/28/2026 9:14:02 PM
Last logon                   11/30/2026 3:15:40 AM
Local Group Memberships      *Administrators       *Users
```

PowerShell equivalent, with all fields:

```powershell
Get-LocalUser alice | Format-List *
```

Fields worth reading: `Enabled`, `Description` (intruders like "Backup service"), `PasswordLastSet`,
`LastLogon`, `PasswordExpires`, `SID`.

## Built-in accounts by SID

Names can be changed; the last part of the SID (the RID) cannot.

| RID | Account |
| --- | --- |
| 500 | Built-in Administrator (even if renamed) |
| 501 | Guest |
| 503 | DefaultAccount |
| 504 | WDAGUtilityAccount |
| 1000 and up | Accounts people created, in creation order |

```powershell
Get-LocalUser | Sort-Object { [int]($_.SID.Value -split '-')[-1] } | Select-Object Name, SID, Enabled
```

A newer RID than every legitimate account means it was made later.

## Last logon and logon history

`LastLogon` from `Get-LocalUser` is one timestamp. For the history use the Security log:

```powershell
Get-WinEvent -LogName Security -FilterXPath "*[System[EventID=4624] and EventData[Data[@Name='TargetUserName']='alice']]" |
    ForEach-Object { '{0}  type {1}  from {2}' -f $_.TimeCreated, $_.Properties[8].Value, $_.Properties[18].Value }
```

Profile folders show who has signed in interactively at least once:

```powershell
Get-CimInstance Win32_UserProfile | Where-Object { -not $_.Special } |
    Select-Object LocalPath, LastUseTime, SID
```

A user with no folder under `C:\Users` has never had a profile created (network logons, for example SMB,
do not make one).

## When and by whom an account was made

```powershell
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4720} | Format-List TimeCreated, Message
Get-WinEvent -FilterHashtable @{LogName='Security'; Id=4732} | Format-List TimeCreated, Message
```

In 4720 the Subject is the creator and New Account the account made. In 4732 the group is under Group and
the added member is usually only a SID (`Security ID: S-1-5-21-...-1004`). Match it:

```powershell
Get-LocalUser | Where-Object { $_.SID.Value -eq 'S-1-5-21-1111111111-2222222222-3333333333-1004' }
```

If the 4720 is gone (log cleared), `PasswordLastSet` on a never-changed account is close to its creation time.

## All accounts in one table

```powershell
Get-CimInstance Win32_UserAccount -Filter "LocalAccount=True" |
    Select-Object Name, Disabled, Lockout, PasswordRequired, SID, Description | Format-Table -AutoSize
```

## Checklist

- Compare the Administrators members with the approved list you were given.
- Compare `net user` with `Get-LocalUser` for `$` names.
- Check the other powerful groups, not only Administrators.
- Read Description and PasswordLastSet for each unknown account.
- Confirm with 4720 (created), 4732 (added to group), 4724 (password reset) and 4624 (used).
