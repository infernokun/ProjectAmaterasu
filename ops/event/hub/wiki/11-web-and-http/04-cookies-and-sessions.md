# Cookies and Sessions

Reach for this when you need to log in with curl and stay logged in, read what a cookie contains, send a
cookie by hand, or judge whether an app trusts a cookie it should not.

## Common tasks

| Goal | Command |
| --- | --- |
| See cookies the server sets | `curl -si http://app/ \| grep -i '^set-cookie'` |
| Log in and save the cookies | `curl -s -c jar.txt -d 'user=alice&pass=secret' http://app/login` |
| Use the saved cookies | `curl -s -b jar.txt http://app/account` |
| Send and keep updating | `curl -s -b jar.txt -c jar.txt http://app/account` |
| Send one cookie by hand | `curl -s -b 'session=abc123' http://app/account` |
| Send several by hand | `curl -s -b 'session=abc123; theme=dark' http://app/` |
| Look at the jar | `cat jar.txt` |
| Browser | DevTools (F12), Storage or Application tab, Cookies |

## Read a Set-Cookie header

```text
Set-Cookie: session=eyJ1c2VyIjoiYWxpY2UiLCJyb2xlIjoidXNlciJ9; Path=/; HttpOnly; SameSite=Lax
Set-Cookie: remember=1; Expires=Wed, 30 Dec 2026 00:00:00 GMT; Path=/; Secure
```

| Part | Meaning |
| --- | --- |
| `name=value` | The cookie itself. The only part the browser sends back |
| `Path=/` | Sent for every path under `/` |
| `Domain=` | Which host names get it (absent: only this exact host) |
| `Expires=` or `Max-Age=` | When it is deleted. Absent: deleted when the browser closes |
| `HttpOnly` | JavaScript in the page cannot read it (protects against script theft) |
| `Secure` | Only sent over HTTPS |
| `SameSite=Lax/Strict/None` | Whether other sites can make the browser send it |

A session cookie without `HttpOnly`, or a login cookie without `Secure` on an HTTPS site, is a finding.

## Log in with curl

Find the form's field names in the page source first:

```bash
curl -s http://app/login | grep -oE '<(form|input)[^>]*>'
```

```text
<form method="post" action="/login">
<input type="text" name="username">
<input type="password" name="password">
<input type="hidden" name="csrf" value="9f2c1a">
```

Then fetch the form with a jar (for the CSRF cookie), post it, and reuse the jar:

```bash
curl -s -c jar.txt http://app/login > /dev/null
curl -s -b jar.txt -c jar.txt -d 'username=alice&password=secret&csrf=9f2c1a' http://app/login -i | head -5
curl -s -b jar.txt http://app/account
```

A 302 to the home page with a new `Set-Cookie` usually means success; a 200 that shows the form again
usually means failure.

## The cookie jar file

```text
# Netscape HTTP Cookie File
#HttpOnly_app  FALSE  /  FALSE  0  session  eyJ1c2VyIjoiYWxpY2UifQ==
```

Columns: domain, include subdomains, path, secure only, expiry (0 = session cookie), name, value.
You can edit the value with a text editor and reuse the jar.

## What is inside a cookie

Session cookies are usually one of three kinds:

| Looks like | Kind | What to do |
| --- | --- | --- |
| `a3f9c2e17b...` (random hex or letters) | Opaque session id; data lives on the server | Nothing to read |
| `eyJ...` | Base64 of JSON, or a JWT (`xxx.yyy.zzz`) | Decode it |
| `user=alice; role=user` style values | Plain data in the cookie | Read it directly |

Decode base64 or JWT parts (see the Encoding and Hashes book for more):

```bash
echo 'eyJ1c2VyIjoiYWxpY2UiLCJyb2xlIjoidXNlciJ9' | base64 -d; echo
```

```text
{"user":"alice","role":"user"}
```

URL-encoded cookie values (`%7B%22user%22...`) decode with
`python3 -c 'import sys,urllib.parse; print(urllib.parse.unquote(sys.argv[1]))' '%7B%22user%22%7D'`.

## Why trusting client-side cookie values is a bug

The client controls every cookie it sends. If the server reads `role=user` or `{"user":"alice"}` from a
cookie and believes it, anyone can change it. To test your own lab app:

1. Log in and save the jar.
2. Decode the cookie and see if it holds identity or permission data.
3. Change one value, encode it the same way, send it with `-b`, and see whether the app's behavior changes.

```bash
new=$(printf '{"user":"alice","role":"admin"}' | base64 -w0)
curl -s -b "session=$new" http://app/account
```

What makes a cookie safe:

- An opaque random id, with the data kept on the server.
- Or a signed value (a JWT with a verified signature, a framework's signed cookie) where any change makes the
  server reject it.

If the edited cookie is rejected, the app checks it. If the page now treats you differently, that is the bug
to report.

## Sessions in the server's logs

A session id in a URL (`?sid=...`) ends up in logs and Referer headers. When reviewing logs, search for it:

```bash
grep -oE '[?&](sid|session|token)=[^ &"]*' access.log | sort | uniq -c
```

## Logging out and expired sessions

```bash
curl -s -b jar.txt -c jar.txt http://app/logout -i | grep -i set-cookie
curl -s -b jar.txt -o /dev/null -w '%{http_code}\n' http://app/account
```

A good logout sets the cookie to empty with a past expiry and the server forgets the session. If the old
cookie value still works after logout (send it by hand with `-b`), the server never ended the session.
