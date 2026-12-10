# Status Codes and Redirects

Reach for this when a response code puzzles you, when you need to count requests by status in a log, or
when a page bounces you through redirects and you want to see every hop.

## Get the status code

```bash
curl -s -o /dev/null -w '%{http_code}\n' http://app/admin
curl -sI http://app/admin | head -1
```

In an nginx or Apache access log the status is the number right after the quoted request:

```text
10.0.0.66 - - [30/Nov/2026:03:12:09 +0000] "GET /admin HTTP/1.1" 403 153 "-" "curl/8.14.1"
```

```bash
awk '{print $9}' access.log | sort | uniq -c | sort -rn        # count by status
awk '$9 == 404 {print $7}' access.log | sort | uniq -c | sort -rn   # which paths were 404
awk '$1 == "10.0.0.66" && $9 == 404' access.log | wc -l        # 404s for one client
```

`$9` is the status only when the log is in the usual combined format. Check one line first.

## The codes and what they tell you

| Code | Name | What it tells you |
| --- | --- | --- |
| 200 | OK | It worked; the body is the answer |
| 201 | Created | A POST or PUT made something new (often with a `Location:` header) |
| 204 | No Content | It worked and there is no body |
| 206 | Partial Content | A range of a file (downloads, video) |
| 301 | Moved Permanently | Go to `Location:` from now on |
| 302 | Found | Go to `Location:` this time (very common after a login) |
| 303 | See Other | Go to `Location:` with GET (after a form POST) |
| 304 | Not Modified | Your cached copy is current; no body |
| 307, 308 | Temporary or Permanent Redirect | Like 302 and 301 but keep the method and body |
| 400 | Bad Request | The server could not parse what you sent (bad JSON, missing field) |
| 401 | Unauthorized | You are not logged in, or the credentials are wrong; check `WWW-Authenticate:` |
| 403 | Forbidden | You are known but not allowed; or the path exists and is blocked |
| 404 | Not Found | No such path (or the server hides that it exists) |
| 405 | Method Not Allowed | The path exists but not for this method; `Allow:` lists the methods it accepts |
| 409 | Conflict | The request clashes with the current state (duplicate name) |
| 413 | Content Too Large | Upload too big |
| 415 | Unsupported Media Type | Wrong `Content-Type` for the body |
| 418 | I'm a teapot | A joke code; some apps use it on purpose |
| 422 | Unprocessable Content | Valid format, invalid values |
| 429 | Too Many Requests | Rate limited; wait (`Retry-After:`) |
| 500 | Internal Server Error | The app crashed on your input; the body may hold a stack trace |
| 502 | Bad Gateway | The proxy could not reach the app behind it |
| 503 | Service Unavailable | Down or overloaded |
| 504 | Gateway Timeout | The app behind the proxy was too slow |

Useful reading of the differences:

- **401 vs 403.** 401 means "who are you?"; 403 means "I know, and no." A path that answers 403 exists.
- **403 vs 404 on hidden paths.** Probing `/admin` and `/nothing-here`: if one is 403 and the other 404, the
  first one is real.
- **405** proves the path exists. Try the method it lists in `Allow:`.
- **500 after you change one character** means your input reached code that did not expect it. Worth
  noting in a review.

## Redirects: read one hop

```bash
curl -si http://app/account | head -5
```

```text
HTTP/1.1 302 Found
Location: /login?next=/account
Set-Cookie: session=...; Path=/; HttpOnly
```

The body of a redirect is usually ignored by browsers but can still contain content. Read it with `curl -s`
without `-L`: some apps send the real page and a redirect at the same time.

## Follow a chain

```bash
curl -sIL http://app/old
curl -sL -o /dev/null -w '%{num_redirects} redirects, ended at %{url_effective} (%{http_code})\n' http://app/old
curl -sL --max-redirs 5 http://app/old
```

Print each hop's status and Location:

```bash
curl -sIL http://app/old | grep -Ei '^(HTTP/|location:)'
```

```text
HTTP/1.1 301 Moved Permanently
Location: /new
HTTP/1.1 302 Found
Location: /login
HTTP/1.1 200 OK
```

Notes:

- With `-L`, curl changes a POST into a GET on 301, 302 and 303, like browsers do. 307 and 308 keep the POST.
- Cookies set in the middle of a chain are only sent on later hops if you use a jar: `-b jar.txt -c jar.txt -L`.
- `curl: (47) Maximum (5) redirects followed` means a loop or a long chain. Raise `--max-redirs` or look at
  the hops with `-sIL`.

## Redirects in HTML and JavaScript

Not every redirect is a 3xx. Check the body when the status is 200 but the browser moves on:

```bash
curl -s http://app/go | grep -iE 'http-equiv=.?refresh|location\.(href|replace)|window\.location'
```

```text
<meta http-equiv="refresh" content="0; url=/portal/">
<script>window.location = "/portal/";</script>
```

curl does not follow these; read the target and request it yourself.

## Status codes in a quick scan

```bash
while read -r p; do
  printf '%s %s\n' "$(curl -s -o /dev/null -w '%{http_code}' "http://app/$p")" "$p"
done <<'LIST'
admin
login
api
backup.zip
.git/HEAD
LIST
```

Anything that is not 404 is worth a look.
