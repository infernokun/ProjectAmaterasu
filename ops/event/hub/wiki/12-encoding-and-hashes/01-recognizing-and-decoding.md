# Recognizing and Decoding Encodings

Reach for this when you find a string that is clearly not plain text and need to know what it is and how
to turn it back: base64, base32, hex, URL encoding, rot13, compressed data, JWTs and PowerShell encoded
commands. Encoding is not encryption: anyone can reverse it without a key.

## What is it?

| Looks like | Probably | Decode in bash |
| --- | --- | --- |
| `TWVldCBhdCB0aGUgbm9ydGggZG9vcg==` letters, digits, `+/`, ends in `=` or `==` | Base64 | `base64 -d` |
| `...-_...` instead of `+/`, no `=` | Base64url (JWTs, URLs) | `tr '_-' '/+'` then `base64 -d` |
| `JVSWK5BAMF2CA5DIMUQG433SORUCAZDPN5ZA====` only A-Z and 2-7, `=` padding | Base32 | `base32 -d` |
| `4d65657420617420746865` only 0-9 and a-f, even length | Hex | `xxd -r -p` |
| `a%20b%2Fc%3Fd` percent signs and two hex digits | URL encoding | `python3 -c ...unquote` (below) |
| `Zrrg ng gur abegu qbbe` words that look like nonsense | rot13 | `tr 'A-Za-z' 'N-ZA-Mn-za-m'` |
| `H4sI...` | Base64 of gzip | `base64 -d \| gunzip` |
| `eJ...` (often `eJz` or `eJy`) | Base64 of zlib | `base64 -d` then zlib (below) |
| `eyJ...` | Base64 of JSON (`{"`) | `base64 -d` |
| `eyJ...eyJ...xxx` three parts with dots | JWT | Decode the first two parts |
| `TVqQ...` | Base64 of a Windows program (MZ) | `base64 -d > out.bin`, then `file out.bin` |
| `UEsDB...` | Base64 of a ZIP (or docx/xlsx) | `base64 -d > out.zip` |
| `iVBORw0KGgo...` | Base64 of a PNG | `base64 -d > out.png` |
| `JVBERi...` | Base64 of a PDF | `base64 -d > out.pdf` |
| `dwByAGkAdABl...` (every other byte `A`) | Base64 of UTF-16LE text (PowerShell `-enc`) | `base64 -d \| iconv -f UTF-16LE -t UTF-8` |
| `&#72;&#105;` or `&lt;` | HTML entities | `python3 -c 'import html,sys; print(html.unescape(sys.argv[1]))' '&lt;b&gt;'` |
| `01001000 01101001` | Binary | CyberChef "From Binary" |

Base64 output length is always a multiple of 4 (with padding). Base32 is a multiple of 8. If a string decodes
to more gibberish, it may be layered: decode again, or try another format.

## Base64

```bash
echo 'TWVldCBhdCB0aGUgbm9ydGggZG9vcg==' | base64 -d
base64 -d blob.b64 > blob.bin              # a file
echo -n 'Meet at the north door' | base64  # encode (-n: no newline at the end)
```

```text
Meet at the north door
```

`base64: invalid input` usually means:

- Missing padding: add `=` until the length is a multiple of 4.
- Base64url: convert `-_` to `+/` first.
- Spaces or line breaks from copying: they are fine for `base64 -d`; other characters are not.

```bash
s='eyJ1c2VyIjoiYWxpY2UifQ'
pad=$(( (4 - ${#s} % 4) % 4 )); s="$s$(printf '%*s' $pad '' | tr ' ' '=')"
echo "$s" | tr '_-' '/+' | base64 -d; echo
```

## Base32

```bash
echo 'JVSWK5BAMF2CA5DIMUQG433SORUCAZDPN5ZA====' | base32 -d
```

Base32 decoding needs upper case. Lower-case input: `tr a-z A-Z` first.

## Hex

```bash
echo '4d65657420617420746865206e6f72746820646f6f72' | xxd -r -p      # hex to text
echo -n 'hello' | xxd -p                                            # text to hex: 68656c6c6f
echo '4d:65:65:74' | tr -d ': ' | xxd -r -p                         # strip separators first
```

Without `xxd` (some bastions):

```bash
printf "$(echo 68656c6c6f | sed 's/../\\x&/g')"; echo        # hex to text
echo -n 'hello' | od -An -tx1 | tr -d ' \n'; echo           # text to hex
```

`\x41`, `0x41` and `41h` are the same byte written three ways. Remove the prefixes and decode.

## URL encoding

```bash
python3 -c 'import sys,urllib.parse; print(urllib.parse.unquote(sys.argv[1]))' 'a%20b%2Fc%3Fd'
python3 -c 'import sys,urllib.parse; print(urllib.parse.unquote_plus(sys.argv[1]))' 'q=red+shoes%26socks'
python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1]))' 'a b/c?d'
```

`unquote_plus` also turns `+` into a space, as HTML forms send it. Logs often hold double-encoded values
(`%2527` is `%27` is `'`): run it twice.

Decode a whole log file:

```bash
python3 -c 'import sys,urllib.parse; [print(urllib.parse.unquote(l), end="") for l in sys.stdin]' < access.log
```

## rot13

```bash
echo 'Zrrg ng gur abegu qbbe' | tr 'A-Za-z' 'N-ZA-Mn-za-m'
```

Running it twice gives the original back. Other Caesar shifts: CyberChef "ROT13" has an amount box.

## Compressed data: gzip and zlib

| Starts with (bytes) | Base64 starts with | What |
| --- | --- | --- |
| `1f 8b` | `H4sI` | gzip |
| `78 9c`, `78 01`, `78 da` | `eJ` | zlib |
| `42 5a 68` (`BZh`) | `Qlpo` | bzip2 |
| `fd 37 7a 58 5a 00` | `/Td6WFo` | xz |

```bash
echo 'H4sIAAAAAAAAA8vLL0m1UkhKTM4uLVBILFEwMLIyMOACAByM4jMWAAAA' | base64 -d | gunzip
echo 'eJzLyy9JtVJISkzOLi1QSCxRMDCyMjDgAgBXgQai' | base64 -d |
  python3 -c 'import sys,zlib; sys.stdout.buffer.write(zlib.decompress(sys.stdin.buffer.read()))'
```

Both print `note: backup at 02:00`. `bzip2 -d` and `xz -d` read from a pipe the same way as `gunzip`.

## JWT (JSON Web Token)

Three base64url parts joined by dots: header, payload, signature.

```bash
jwt='eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJhbGljZSIsInJvbGUiOiJ1c2VyIiwiZXhwIjoxNzk2MDgzMjAwfQ.c2lnbmF0dXJlLW5vdC1jaGVja2Vk'
for part in 1 2; do
  p=$(echo "$jwt" | cut -d. -f$part | tr '_-' '/+')
  while [ $(( ${#p} % 4 )) -ne 0 ]; do p="$p="; done
  echo "$p" | base64 -d; echo
done
```

```text
{"alg":"HS256","typ":"JWT"}
{"sub":"alice","role":"user","exp":1796083200}
```

`exp` and `iat` are Unix times: `date -u -d @1796083200`. The signature is not readable; it only proves the
server made the token. An `alg` of `none` is a red flag.

## PowerShell -EncodedCommand

Base64 of UTF-16LE text, so plain `base64 -d` shows letters with gaps between them:

```bash
echo 'dwByAGkAdABlAC0AbwB1AHQAcAB1AHQAIAAnAGgAaQAnAA==' | base64 -d | iconv -f UTF-16LE -t UTF-8; echo
```

```text
write-output 'hi'
```

In PowerShell: `[Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($b64))`.

## Layers

Decoded output that still looks encoded is common. Keep going until it is readable, and note each layer for
the write-up:

```bash
echo "$s" | base64 -d | base64 -d
echo "$s" | base64 -d | xxd | head          # look at the bytes: is it a known file type?
```

When you cannot tell what it is, paste it into CyberChef and use "Magic" (next page).
