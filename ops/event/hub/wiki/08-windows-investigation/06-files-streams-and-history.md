# Files, Streams and PowerShell History

Reach for this when you need to read what someone typed, find hidden data in a file, date a file in UTC,
look inside an archive, or prove what a renamed program really is.

## Common commands

| Goal | Command |
| --- | --- |
| Your own PowerShell history file | `(Get-PSReadLineOption).HistorySavePath` |
| Everyone's history files | `Get-ChildItem C:\Users\*\AppData\Roaming\Microsoft\Windows\PowerShell\PSReadLine\*_history.txt -Force` |
| List a file's streams | `Get-Item C:\Data\report.xlsx -Stream *` |
| Read one stream | `Get-Content C:\Data\report.xlsx -Stream notes` |
| Streams in cmd | `dir /r C:\Data` |
| File times in UTC | `Get-Item C:\Data\x.txt \| Select-Object CreationTimeUtc, LastWriteTimeUtc, LastAccessTimeUtc` |
| Show hidden files | `Get-ChildItem -Force` |
| Hash a file | `Get-FileHash C:\Data\x.exe` (SHA256 by default) |
| List a zip without extracting | see "Look inside an archive" below |

## PowerShell history (PSReadLine)

PSReadLine saves every command typed at a PowerShell prompt, per user, in a plain text file:

```text
C:\Users\<user>\AppData\Roaming\Microsoft\Windows\PowerShell\PSReadLine\ConsoleHost_history.txt
```

Other hosts write their own file in the same folder (for example `Visual Studio Code Host_history.txt`), so
list the folder rather than guessing the name.

```powershell
Get-ChildItem 'C:\Users\*\AppData\Roaming\Microsoft\Windows\PowerShell\PSReadLine' -Force -ErrorAction SilentlyContinue
Get-Content 'C:\Users\alice\AppData\Roaming\Microsoft\Windows\PowerShell\PSReadLine\ConsoleHost_history.txt'
Select-String -Path 'C:\Users\*\AppData\Roaming\Microsoft\Windows\PowerShell\PSReadLine\*.txt' -Pattern 'Compress-Archive|Invoke-WebRequest|-enc'
```

Things to know:

- `Clear-History` only clears the current session's list, not the file.
- `Set-PSReadLineOption -HistorySaveStyle SaveNothing` stops saving from that point on. If you see it in a
  history, the last line is where the record ends, not where the activity ended.
- The file has no timestamps. Its `LastWriteTime` is when the last command was saved. Pair it with 4624
  logons and 4104 script block events for times.
- `cmd.exe` keeps no history file.

## Alternate data streams

NTFS files can carry extra named streams beside their normal content (`:$DATA`). Explorer and `dir` show
only the normal size. Typical uses: the `Zone.Identifier` stream that marks downloads, and data hidden on
purpose.

```powershell
Get-Item C:\Data\report.xlsx -Stream *
```

```text
Stream           Length
------           ------
:$DATA            18233
notes               212
```

All streams under a folder, skipping the normal ones:

```powershell
Get-ChildItem C:\Data -Recurse -File -Force -ErrorAction SilentlyContinue |
    Get-Item -Stream * | Where-Object Stream -ne ':$DATA' |
    Select-Object FileName, Stream, Length
```

Read one:

```powershell
Get-Content C:\Data\report.xlsx -Stream notes
```

In cmd:

```text
dir /r C:\Data
more < C:\Data\report.xlsx:notes
```

Folders can have streams too: `Get-Item C:\Data -Stream *`. A command line that names `file.ext:name`
(for example `cscript C:\Data\readme.txt:job.js`) is running code from a stream.

## Mark of the Web (Zone.Identifier)

Browsers and some tools tag downloaded files with a `Zone.Identifier` stream:

```powershell
Get-Content C:\Users\alice\Downloads\setup.zip -Stream Zone.Identifier
```

```text
[ZoneTransfer]
ZoneId=3
ReferrerUrl=https://example.com/downloads/
HostUrl=https://example.com/files/setup.zip
```

`ZoneId=3` is the internet. `HostUrl` is where the file came from.

## File times

```powershell
Get-Item C:\Data\x.txt | Select-Object Name, CreationTime, LastWriteTime, LastAccessTime
Get-Item C:\Data\x.txt | Select-Object Name, CreationTimeUtc, LastWriteTimeUtc
(Get-Item C:\Data\x.txt).LastWriteTimeUtc.ToString('yyyy-MM-dd HH:mm:ss')
Get-TimeZone
```

`dir`, Explorer and plain `LastWriteTime` show the machine's local time. Use the `...Utc` properties for UTC
answers.

Recently changed files, newest last:

```powershell
Get-ChildItem C:\Users, C:\ProgramData, C:\Windows\Temp -Recurse -File -Force -ErrorAction SilentlyContinue |
    Where-Object LastWriteTime -gt (Get-Date).AddDays(-7) |
    Sort-Object LastWriteTime | Select-Object LastWriteTime, Length, FullName
```

Times can be faked (timestomping). A creation time after the last write time, or a file much older than the
folder it sits in, is worth a second look.

## Hidden files and folders

```powershell
Get-ChildItem C:\Data -Force | Select-Object Mode, Name     # 'h' in Mode means hidden
Get-ChildItem C:\ -Recurse -Force -ErrorAction SilentlyContinue | Where-Object { $_.Attributes -match 'Hidden' -and $_.FullName -notmatch '\\Windows\\' }
attrib C:\Data\*
```

`C:\ProgramData` itself is hidden; type the path rather than browsing for it.

## Look inside an archive

List a zip without extracting it:

```powershell
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead('C:\Data\backup.zip')
$zip.Entries | Select-Object FullName, Length, LastWriteTime
$zip.Dispose()
```

Extract into your own folder, never next to the evidence:

```powershell
Expand-Archive -Path C:\Data\backup.zip -DestinationPath $HOME\extracted
Get-ChildItem $HOME\extracted -Recurse
```

A `.b64` file is base64 text. Decode it to your folder:

```powershell
[IO.File]::WriteAllBytes("$HOME\decoded.bin", [Convert]::FromBase64String((Get-Content C:\Data\x.b64 -Raw)))
```

Or in cmd: `certutil -decode C:\Data\x.b64 %USERPROFILE%\decoded.bin`.

## Hashes and renamed programs

```powershell
Get-FileHash C:\Data\tool.exe                    # SHA256
Get-FileHash C:\Data\tool.exe -Algorithm MD5
Get-ChildItem C:\Data -File | Get-FileHash | Select-Object Hash, Path
```

A renamed copy of a Windows program keeps its version info and its hash:

```powershell
(Get-Item C:\Data\tool.exe).VersionInfo | Format-List OriginalFilename, FileDescription, ProductName, FileVersion

$f = Get-Item C:\Data\tool.exe
$h = (Get-FileHash $f).Hash
Get-ChildItem C:\Windows\System32 -File | Where-Object Length -eq $f.Length |
    Get-FileHash | Where-Object Hash -eq $h
```

`certutil -hashfile C:\Data\tool.exe SHA256` does the same in cmd. More on hashes in the Encoding and Hashes
book.

## Copy evidence off for a closer look

From your Linux jump box or Kali, with SSH to the Windows host:

```bash
scp alice@10.0.0.20:C:/Data/backup.zip .
```

Copying reads the file without changing it. Do not open evidence in place with programs that might save it.
