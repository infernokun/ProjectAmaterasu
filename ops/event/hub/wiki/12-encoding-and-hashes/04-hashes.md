# Hashes and IOC Lists

Reach for this when a question asks for a file's hash, when you have a list of known-bad hashes (IOCs) to
check files against, when you need to prove two files are the same, or when you meet a hash and want to know
what kind it is.

## Hash a file

| Goal | Linux | Windows PowerShell |
| --- | --- | --- |
| SHA-256 | `sha256sum file` | `Get-FileHash file` |
| SHA-1 | `sha1sum file` | `Get-FileHash file -Algorithm SHA1` |
| MD5 | `md5sum file` | `Get-FileHash file -Algorithm MD5` |
| SHA-512 | `sha512sum file` | `Get-FileHash file -Algorithm SHA512` |
| Many files | `sha256sum /srv/data/*` | `Get-ChildItem C:\Data -File \| Get-FileHash` |
| A whole tree | `find /srv/data -type f -exec sha256sum {} +` | `Get-ChildItem C:\Data -Recurse -File \| Get-FileHash` |

cmd: `certutil -hashfile file SHA256` (also `MD5`, `SHA1`).

```text
$ sha256sum report.pdf
3a7bd3e2360a3d29eea436fcfb7e44c735d117c42d1c1835420b6b9942dd4f1b  report.pdf
```

Linux prints lower case, PowerShell upper case. Hashes are the same either way; compare them
case-insensitively.

## Hash a string

```bash
echo -n 'password123' | sha256sum        # -n matters: without it you hash "password123\n"
printf '%s' 'password123' | md5sum
```

```powershell
$bytes = [Text.Encoding]::UTF8.GetBytes('password123')
-join ([Security.Cryptography.SHA256]::Create().ComputeHash($bytes) | ForEach-Object { $_.ToString('x2') })
```

The trailing newline is the most common reason two people get different hashes for the "same" text.

## Recognize a hash by its length

| Hex length | Likely | Notes |
| --- | --- | --- |
| 32 | MD5 (or NTLM) | NTLM is also 32 hex; context tells (Windows password dumps) |
| 40 | SHA-1 | |
| 56 | SHA-224 | Rare |
| 64 | SHA-256 | The default almost everywhere now |
| 96 | SHA-384 | |
| 128 | SHA-512 | |

Count the characters:

```bash
echo -n 'd41d8cd98f00b204e9800998ecf8427e' | wc -c
```

Password hashes in `/etc/shadow` and app databases carry a prefix instead:

| Prefix | Scheme |
| --- | --- |
| `$1$` | md5crypt |
| `$5$` | sha256crypt |
| `$6$` | sha512crypt |
| `$y$` | yescrypt (current Debian and Ubuntu default) |
| `$2a$`, `$2b$`, `$2y$` | bcrypt |
| `$argon2id$` | Argon2 |
| `pbkdf2_sha256$` | Django PBKDF2 |

Well-known values worth recognizing: `d41d8cd98f00b204e9800998ecf8427e` is the MD5 of empty input, and
`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` the SHA-256 of empty input. Seeing them
means a file was empty.

## Check files against an IOC list

Put one hash per line in `iocs.txt`. Then hash everything and keep the lines that match:

```bash
find /srv/data -type f -exec sha256sum {} + > hashes.txt
grep -iFf iocs.txt hashes.txt
```

- `-F`: fixed strings, not patterns (fast, no surprises with special characters).
- `-f iocs.txt`: read the patterns from the file.
- `-i`: ignore case, so upper-case IOCs match `sha256sum`'s lower case.

Clean the IOC list first. Windows line endings or stray spaces make every pattern miss, and a blank line
matches everything:

```bash
tr -d '\r ' < iocs-raw.txt | tr 'A-F' 'a-f' | grep -E '^[0-9a-f]{64}$' | sort -u > iocs.txt
wc -l iocs.txt
```

Which IOCs were found, and which were not:

```bash
cut -d' ' -f1 hashes.txt | sort -u > seen.txt
comm -12 iocs.txt seen.txt       # in both
comm -23 iocs.txt seen.txt       # IOCs not present
```

`comm` needs both files sorted the same way; `sort -u` does that.

Mixed IOC lists (MD5 and SHA-256 together): split by length and hash with both tools.

```bash
grep -E '^[0-9a-f]{32}$' iocs.txt > iocs-md5.txt
find /srv/data -type f -exec md5sum {} + | grep -iFf iocs-md5.txt
```

## The same in PowerShell

```powershell
$iocs = Get-Content C:\Temp\iocs.txt | ForEach-Object { $_.Trim().ToUpper() } | Where-Object { $_ }
Get-ChildItem C:\Data -Recurse -File -ErrorAction SilentlyContinue | Get-FileHash |
    Where-Object { $iocs -contains $_.Hash } | Select-Object Hash, Path
```

## Prove two files are the same

```bash
sha256sum a.bin b.bin
cmp a.bin b.bin && echo identical
```

Find duplicates in a tree (same content, different names):

```bash
find /srv/data -type f -exec sha256sum {} + | sort |
  awk '{ n[$1]++; l[$1] = l[$1] $0 "\n" } END { for (h in n) if (n[h] > 1) printf "%s", l[h] }'
```

```powershell
Get-ChildItem C:\Data -Recurse -File | Get-FileHash | Group-Object Hash | Where-Object Count -gt 1 |
    ForEach-Object { $_.Group | Select-Object Hash, Path }
```

A renamed program keeps its hash. Hash a suspicious file and compare it with the system's own programs of
the same size to learn what it really is.

## Verify a checksum list

```bash
sha256sum /srv/data/* > baseline.sha256     # record
sha256sum -c baseline.sha256                # later: OK or FAILED per file
sha256sum -c --quiet baseline.sha256        # only the failures
```

## Hashes are not encryption

A hash cannot be decoded back into the input. For short inputs (passwords, PINs) it can be guessed by
hashing candidates and comparing. To check a guess, hash it and compare:

```bash
[ "$(echo -n 'summer2026' | md5sum | cut -d' ' -f1)" = '<hash from the question>' ] && echo match
```
