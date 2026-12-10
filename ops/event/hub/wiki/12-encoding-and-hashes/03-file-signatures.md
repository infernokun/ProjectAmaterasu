# File Signatures and Magic Bytes

Reach for this when a file's name or extension does not match what it really is, when you decoded some
bytes and need to know what came out, or when you need to prove a file's type. The first few bytes (the
"magic bytes") name the format, whatever the extension says.

## Identify a file

| Goal | Command |
| --- | --- |
| Name the type | `file mystery.dat` |
| Every file in a folder | `file /srv/data/*` |
| First bytes as hex and text | `xxd mystery.dat \| head` |
| First 16 bytes only | `xxd -l 16 mystery.dat` |
| Bytes at an offset | `xxd -s 257 -l 8 mystery.dat` |
| Without xxd | `od -A x -t x1z -N 32 mystery.dat` |
| In PowerShell | `Format-Hex C:\Data\mystery.dat \| Select-Object -First 2` |
| In CyberChef | Drag the file in, operation Detect File Type |

`file` and `xxd` are on Kali; some lab bastions lack them but have `od`.

```text
$ xxd mystery.dat | head -2
00000000: 504b 0304 1400 0000 0800 a774 8a5d 8316  PK.........t.]..
00000010: dc4e 0f00 0000 1300 0000 1300 0000 5b43  .N............[C
```

`PK` at the start: a ZIP. The left column is the offset, the middle the bytes in hex, the right the
printable characters (dots for the rest).

## Signature table

| Type | First bytes (hex) | As text | Notes |
| --- | --- | --- | --- |
| PNG | `89 50 4E 47 0D 0A 1A 0A` | `.PNG....` | |
| JPEG | `FF D8 FF` | `...` | Often followed by `E0` (JFIF) or `E1` (Exif) |
| GIF | `47 49 46 38 39 61` or `...37 61` | `GIF89a`, `GIF87a` | |
| BMP | `42 4D` | `BM` | |
| PDF | `25 50 44 46 2D` | `%PDF-` | Version follows, e.g. `%PDF-1.7` |
| ZIP | `50 4B 03 04` | `PK..` | Also docx, xlsx, pptx, jar, apk, odt |
| Empty ZIP | `50 4B 05 06` | `PK..` | |
| GZIP | `1F 8B` | `..` | Usually `1F 8B 08` |
| zlib | `78 9C`, `78 01`, `78 DA` | `x.` | Inside PDFs, PNGs, many protocols |
| bzip2 | `42 5A 68` | `BZh` | |
| xz | `FD 37 7A 58 5A 00` | `.7zXZ.` | |
| 7-Zip | `37 7A BC AF 27 1C` | `7z....` | |
| RAR | `52 61 72 21 1A 07` | `Rar!..` | `...07 00` is RAR4, `...07 01 00` RAR5 |
| tar | `75 73 74 61 72` at offset 257 | `ustar` | No signature at offset 0 |
| ELF (Linux program) | `7F 45 4C 46` | `.ELF` | |
| PE (Windows .exe, .dll) | `4D 5A` | `MZ` | Base64 starts `TVq` |
| Old Office (.doc, .xls, .msi) | `D0 CF 11 E0 A1 B1 1A E1` | | OLE compound file |
| SQLite database | `53 51 4C 69 74 65 20 66 6F 72 6D 61 74 20 33 00` | `SQLite format 3.` | |
| Windows event log (.evtx) | `45 6C 66 46 69 6C 65 00` | `ElfFile.` | |
| Registry hive | `72 65 67 66` | `regf` | NTUSER.DAT, SAM, SYSTEM |
| pcap | `D4 C3 B2 A1` (or `A1 B2 C3 D4`) | | Packet capture |
| pcapng | `0A 0D 0D 0A` | | Packet capture, newer format |
| Java class | `CA FE BA BE` | | |
| Shell script | `23 21` | `#!` | Interpreter path follows |
| UTF-8 text with BOM | `EF BB BF` | | |
| UTF-16LE text with BOM | `FF FE` | | Every other byte `00` for English text |

## Office files are ZIPs

A `.docx`, `.xlsx` or `.pptx` starts with `PK`. List what is inside:

```bash
unzip -l report.docx
python3 -m zipfile -l report.docx           # if unzip is missing
```

```text
  Length      Date    Time    Name
---------  ---------- -----   ----
     1312  2026-11-30 03:12   [Content_Types].xml
    18044  2026-11-30 03:12   word/document.xml
```

`[Content_Types].xml` and a `word/`, `xl/` or `ppt/` folder confirm Office. Text lives in
`word/document.xml`; macros (in `.docm`) in `word/vbaProject.bin`.

```bash
unzip -p report.docx word/document.xml | sed 's/<[^>]*>/ /g' | tr -s ' ' | head
```

## Check a PE (Windows program)

`MZ` at offset 0, then the 4-byte value at offset `0x3C` points to `PE\0\0`:

```bash
xxd -l 2 tool.bin                     # 4d5a = MZ
xxd -s 0x3c -l 4 -e tool.bin          # little-endian offset of the PE header
```

`file` says `PE32+ executable (console) x86-64, for MS Windows` for a 64-bit program.

## Mismatched extension

A file named `.jpg` that starts with `MZ` is a program in disguise. Sweep a folder:

```bash
for f in /srv/data/*; do printf '%-40s %s\n' "$f" "$(head -c 8 "$f" | od -An -tx1 | tr -d '\n')"; done
file /srv/data/* | grep -v -i 'image'          # with file: everything that is not an image
```

PowerShell sweep:

```powershell
Get-ChildItem C:\Data -File | ForEach-Object {
    $fs = [IO.File]::OpenRead($_.FullName); $b = New-Object byte[] 8; [void]$fs.Read($b, 0, 8); $fs.Close()
    '{0,-40} {1}' -f $_.Name, (($b | ForEach-Object { $_.ToString('X2') }) -join ' ')
}
```

## Decoded data: what came out?

After `base64 -d` or `xxd -r -p`, save to a file and check it:

```bash
echo "$blob" | base64 -d > out.bin
file out.bin
xxd out.bin | head -3
```

Then open it with the right tool: `gunzip < out.bin`, `unzip -l out.bin`, `sqlite3 out.bin .tables`,
`tar -tvf out.bin`.

## Embedded files

A file can contain another after its own end (a ZIP glued after a JPEG). Search for a second signature:

```bash
grep -obUaP '\x50\x4b\x03\x04' picture.jpg | head      # byte offsets of every PK header
tail -c +$((12345 + 1)) picture.jpg > embedded.zip      # cut from offset 12345
```

`grep -b` prints the byte offset before each match; `tail -c +N` starts at byte N (counting from 1).

## Text encodings

```bash
file notes.txt
```

```text
notes.txt: Unicode text, UTF-16, little-endian text, with CRLF line terminators
```

Convert to read it with grep: `iconv -f UTF-16LE -t UTF-8 notes.txt | grep -i password`. Windows text files
often have CRLF endings; `tr -d '\r'` removes the `\r` that otherwise breaks comparisons.
