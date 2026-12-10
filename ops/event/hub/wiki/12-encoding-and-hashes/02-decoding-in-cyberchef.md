# Decoding in CyberChef

Reach for this when you would rather decode in a browser, when a string has several layers, or when you do
not know what it is. CyberChef is linked from the hub home page and runs entirely in your browser: nothing
you paste leaves your machine.

## How it works

- **Input** (top right): paste text, or drag a file onto it.
- **Operations** (left): search by name, drag onto the Recipe.
- **Recipe** (middle): operations run top to bottom, each on the output of the one before.
- **Output** (bottom right): the result. The magic wand icon next to it suggests a next step when it
  recognizes the output.
- Turn an operation off with its pause icon to compare before and after. Clear the recipe with the bin icon.

Auto Bake (on by default) re-runs the recipe on every change.

## Recipes for common jobs

| You have | Recipe |
| --- | --- |
| Base64 | From Base64 |
| Base64url (JWT parts, `-` and `_`) | From Base64, alphabet `URL safe (RFC 4648 sec. 5)` |
| Base32 | From Base32 |
| Hex (`4d 65 65 74`, `4d656574`, `\x4d`) | From Hex (delimiter `Auto`) |
| URL encoding (`%20`) | URL Decode |
| rot13 or another shift | ROT13 (set Amount) |
| Base64 of gzip (`H4sI`) | From Base64, Gunzip |
| Base64 of zlib (`eJ`) | From Base64, Zlib Inflate |
| Raw deflate | Raw Inflate |
| PowerShell `-enc` | From Base64, Decode text (`UTF-16LE (1200)`) |
| A JWT | JWT Decode |
| HTML entities (`&lt;`, `&#72;`) | From HTML Entity |
| Binary (`01001000`) | From Binary |
| Decimal char codes (`72 105`) | From Decimal |
| Quoted-printable email text (`=3D`) | From Quoted Printable |
| No idea | Magic |

## Magic

Magic tries common decodings and ranks the results that look most like readable text or a known file.

1. Paste the input.
2. Add "Magic" to the recipe.
3. Read the table in the output: each row shows the recipe it tried and a preview.
4. Click a row's recipe to load it.

Tick **Intensive mode** for deeper layers (slower), and raise **Depth** for more chained steps. If you know
part of the answer's format (for example `AMATERASU{`), type it in **Crib** so Magic ranks matching results
first.

Magic guesses. If its top result is still gibberish, look at the bytes (To Hex) and check the file
signatures page.

## Several layers

Stack the operations in order. Example for base64 inside hex inside URL encoding:

```text
URL Decode
From Hex
From Base64
```

When you are not sure of the next layer, add one operation at a time and watch the output.

## Files

- Drag a file onto Input to work on its bytes.
- **Detect File Type** names a file by its magic bytes.
- **Unzip** and **Gunzip** list or extract archive contents.
- **Render Image** shows image bytes as a picture.
- The save icon on Output downloads the result as a file (useful after From Base64 of a binary).

## Pull things out of text

| Goal | Operation |
| --- | --- |
| Every URL | Extract URLs |
| Every IP address | Extract IP addresses |
| Every email address | Extract email addresses |
| Every domain | Extract domains |
| Strip tags from HTML | Strip HTML tags |
| Make indicators safe to paste in a report | Defang URL, Defang IP Addresses |
| Pretty-print JSON | JSON Beautify |
| Timestamp to date | From UNIX Timestamp |

## Hashes in CyberChef

| Goal | Operation |
| --- | --- |
| MD5 of the input | MD5 |
| SHA-1 | SHA1 |
| SHA-256 | SHA2 (size 256) |
| Guess what a hash is | Analyse hash |

For files, drag them onto Input first. For text, watch for a trailing newline in Input: it changes the hash.

## XOR

Some malware and puzzles XOR bytes with a key. "XOR" takes a key in hex, decimal, base64 or UTF8. "XOR Brute
Force" tries every single-byte key and shows the readable ones; set **Crib** to known text to narrow it.

## Save and share a recipe

The URL in the address bar holds the whole recipe and input. Copy it to give a teammate exactly what you
see, or use **Save recipe** to store it in your browser.

## Common snags

- **Output looks like `MeetÿÛ`**: the input has extra characters (a trailing newline, a quote). Remove them
  or add "Remove whitespace" first.
- **Output has dots between letters** (`w.r.i.t.e`): it is UTF-16. Add Decode text with `UTF-16LE (1200)`.
- **Gunzip error**: the data is zlib (`78 9c`), not gzip (`1f 8b`). Use Zlib Inflate.
- **From Base64 output stops early**: the alphabet is wrong (URL safe vs standard) or the string was cut
  when copied.
