# Archives and Compression

Reach for this when you meet a `.tar.gz`, `.zip`, `.gz` log, or a file whose name lies about what it is.
It covers listing without unpacking, extracting one file, reading compressed logs in place, and peeling
nested layers.

## Identify the file first

Names lie. Check what a file really is before choosing a tool:

```bash
file mystery.dat
xxd mystery.dat | head -2
```

```text
mystery.dat: gzip compressed data, from Unix, original size modulo 2^32 10240
```

If `file` is missing, compare the first bytes to this table (`head -c 8 f | od -A n -t x1` works everywhere):

| First bytes (hex) | As text | Type | Tool |
| --- | --- | --- | --- |
| `1f 8b` | | gzip | `gzip -dc`, `zcat`, `tar -xzf` |
| `42 5a 68` | `BZh` | bzip2 | `bzip2 -dc`, `bzcat`, `tar -xjf` |
| `fd 37 7a 58 5a 00` | `.7zXZ.` | xz | `xz -dc`, `xzcat`, `tar -xJf` |
| `28 b5 2f fd` | | zstd | `zstd -dc`, `tar --zstd -xf` |
| `50 4b 03 04` | `PK..` | zip (also docx, xlsx, jar, apk) | `unzip` |
| `37 7a bc af 27 1c` | `7z..'.` | 7-Zip | `7z` |
| `52 61 72 21` | `Rar!` | RAR | `unrar`, `7z` |
| `75 73 74 61 72` at offset 257 | `ustar` | tar (uncompressed) | `tar -xf` |
| `7f 45 4c 46` | `.ELF` | Linux program | Do not unpack; `strings`, `file` |
| `89 50 4e 47` | `.PNG` | PNG image | |
| `ff d8 ff` | | JPEG image | |
| `25 50 44 46` | `%PDF` | PDF | |

Check the tar marker with `xxd -s 257 -l 8 file`. Text that is all `A-Za-z0-9+/` and ends in `=` is probably
base64: `base64 -d file > decoded`.

## tar

| Goal | Command |
| --- | --- |
| List contents | `tar -tf backup.tar.gz` |
| List with sizes, owners, dates | `tar -tvf backup.tar.gz` |
| Count files (not directories) | `tar -tvf backup.tar.gz \| grep -c '^-'` |
| Extract here | `tar -xf backup.tar.gz` |
| Extract into a folder | `mkdir out && tar -xf backup.tar.gz -C out` |
| Extract one file | `tar -xf backup.tar.gz home/alice/todo.txt` |
| Extract matching files | `tar -xf backup.tar.gz --wildcards '*.csv'` |
| Print one file without extracting | `tar -xOf backup.tar.gz home/alice/todo.txt` |
| Create a .tar.gz | `tar -czf out.tar.gz folder/` |
| Create a .tar.bz2 / .tar.xz | `tar -cjf out.tar.bz2 folder/`, `tar -cJf out.tar.xz folder/` |

When reading from a file, GNU tar detects gzip, bzip2 and xz by itself, so `-tf` and `-xf` work for all of
them. When reading from a pipe you must name it: `-z` gzip, `-j` bzip2, `-J` xz.

```bash
gzip -dc mystery.dat | tar -tf -          # tar from a pipe: - means stdin
```

Paths in `tar -t` output are exactly what you pass to extract one file, without a leading `/`.

`tar -tvf` lines start with the type: `-` file, `d` directory, `l` symlink:

```text
drwxr-xr-x alice/alice       0 2026-11-03 14:05 photos/
-rw-r--r-- alice/alice  204800 2026-11-03 14:05 photos/img001.jpg
```

## gzip, bzip2, xz on single files

| Goal | gzip | bzip2 | xz |
| --- | --- | --- | --- |
| Print contents | `zcat f.gz` | `bzcat f.bz2` | `xzcat f.xz` |
| Decompress to a new file, keep original | `gzip -dk f.gz` | `bzip2 -dk f.bz2` | `xz -dk f.xz` |
| Decompress any name to stdout | `gzip -dc < f` | `bzip2 -dc < f` | `xz -dc < f` |
| Search inside | `zgrep 'x' f.gz` | `bzgrep 'x' f.bz2` | `xzgrep 'x' f.xz` |
| Page through | `zless f.gz` | `bzless f.bz2` | `xzless f.xz` |
| Show original name and size | `gzip -l f.gz` | | `xz -l f.xz` |

`gzip -d` refuses a file without a `.gz` suffix ("unknown suffix -- ignored"). Use `gzip -dc < file > out`.

## Read rotated logs without unpacking

Log rotation leaves `app.log`, `app.log.1`, `app.log.2.gz`, ... `zgrep` and `zcat -f` read plain and
gzipped files alike:

```bash
zgrep -H 'AMATERASU{' /var/log/app/*                 # -H prints which file matched
zgrep -c 'ERROR' /var/log/app/app.log*                # count per file
zcat -f /var/log/app/app.log* | grep -c 'ERROR'       # one total across all files
zgrep -l 'session opened' /var/log/auth.log*          # which files mention it
```

For a mix of `.gz`, `.bz2` and `.xz`, loop over them:

```bash
for f in /var/log/app/*; do
  case "$(file -b "$f")" in
    gzip*)  zcat "$f" ;;
    bzip2*) bzcat "$f" ;;
    XZ*)    xzcat "$f" ;;
    *)      cat "$f" ;;
  esac | grep -H --label="$f" 'secret'
done
```

## zip

| Goal | Command |
| --- | --- |
| List contents with sizes and dates | `unzip -l files.zip` |
| Names only | `unzip -Z1 files.zip` |
| Count entries | `unzip -Z1 files.zip \| grep -vc '/$'` |
| Extract into a folder | `unzip files.zip -d out` |
| Print one file | `unzip -p files.zip docs/readme.txt` |
| Test the archive | `unzip -t files.zip` |
| Password-protected (you know the password) | `unzip -P 'pass' files.zip -d out` |
| Create | `zip -r out.zip folder/` |

The last line of `unzip -l` gives the total:

```text
---------                     -------
     2048                     3 files
```

## 7z (if installed)

```bash
7z l archive.7z          # list
7z x archive.7z -oout    # extract into ./out (no space after -o)
7z x -so archive.7z path/in/archive.txt   # print one file
```

7z also opens zip, rar, tar, gzip, iso and many more, so it is a good fallback when you don't know the type.

## Peel nested archives

A file can be wrapped many times (tar inside gzip inside base64 inside zip...). Work in a scratch folder and
repeat: identify, unwrap one layer, identify again.

```bash
mkdir -p ~/peel && cp /srv/data/packed.dat ~/peel/ && cd ~/peel
file packed.dat
```

| `file` says | Next step |
| --- | --- |
| `gzip compressed data` | `gzip -dc < f > f.1` |
| `bzip2 compressed data` | `bzip2 -dc < f > f.1` |
| `XZ compressed data` | `xz -dc < f > f.1` |
| `Zip archive data` | `unzip f -d layer1` |
| `POSIX tar archive` | `mkdir layer1 && tar -xf f -C layer1` |
| `ASCII text` that looks like base64 | `base64 -d f > f.1` |
| `ASCII text` that is hex digits | `xxd -r -p f > f.1` |
| `data` | Look at the bytes: `xxd f \| head`. It may be encrypted or have a missing header |

A loop that unwraps single-stream layers until it hits something else:

```bash
f=packed.dat; n=0
while :; do
  t=$(file -b "$f"); echo "$n: $t"; n=$((n+1))
  case "$t" in
    gzip*)  gzip -dc  < "$f" > "layer$n" ;;
    bzip2*) bzip2 -dc < "$f" > "layer$n" ;;
    XZ*)    xz -dc    < "$f" > "layer$n" ;;
    *) break ;;
  esac
  f="layer$n"
done
```

When it stops, check the last type: a tar or zip has to be listed and extracted, and may contain the next
layer.

## Look inside an archive hidden in another file

Files that "are" an image or CSV but contain an archive show up with `file`:

```bash
file /srv/data/images/*
find /srv -name '*.csv' -exec file {} + | grep -v text
```

List it without unpacking, using the real type: `unzip -l photo.jpg`, `tar -tf report.csv`.
