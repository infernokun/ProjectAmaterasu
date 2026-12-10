# curl Recipes

Reach for this when you need to make a web request from a terminal: see headers, send a form or JSON, keep
a login cookie, follow redirects, or save a download. Every option here works on the lab bastions and Kali.

## The options you will use most

| Goal | Command |
| --- | --- |
| Page body only | `curl -s http://app/` |
| Headers and body | `curl -si http://app/` |
| Headers only (HEAD request) | `curl -sI http://app/` |
| Everything, including what curl sent | `curl -v http://app/` |
| Follow redirects | `curl -sL http://app/old` |
| Just the status code | `curl -s -o /dev/null -w '%{http_code}\n' http://app/admin` |
| Other method | `curl -s -X DELETE http://app/api/items/7` |
| Add a header | `curl -s -H 'X-Api-Key: abc123' http://app/api/` |
| Post a form | `curl -s -d 'user=alice&pass=secret' http://app/login` |
| Post JSON | `curl -s -H 'Content-Type: application/json' -d '{"name":"x"}' http://app/api/items` |
| Basic auth | `curl -s -u alice:secret http://app/private/` |
| Save to a file | `curl -s -o page.html http://app/` |
| Save under the server's file name | `curl -s -OJ http://app/download?id=3` |

`-s` hides the progress bar. Add it almost always; drop it when a download seems stuck.

## Look at headers

```bash
curl -si http://app/          # status line, headers, blank line, body
curl -sI http://app/          # HEAD: headers only, no body
curl -s -D - -o /dev/null http://app/   # headers of a normal GET, body thrown away
```

```text
HTTP/1.1 200 OK
Server: nginx/1.26.3
Content-Type: text/html; charset=utf-8
Set-Cookie: session=eyJ1c2VyIjoiYWxpY2UifQ==; Path=/; HttpOnly
```

Some servers answer `HEAD` differently from `GET` (or refuse it with 405). If `-I` looks wrong, use
`-s -D - -o /dev/null` instead.

## See the whole conversation

```bash
curl -v http://app/login 2>&1 | less
```

Lines starting with `>` are what curl sent, `<` what the server answered, `*` curl's own notes (DNS,
TLS, connection reuse). This is how you check which headers and cookies actually went out.

## Redirects

```bash
curl -sL http://app/old                      # follow redirects
curl -sL --max-redirs 3 http://app/old       # give up after 3
curl -sIL http://app/old                     # headers of every hop
curl -sL -o /dev/null -w '%{url_effective}\n' http://app/old   # where it ended up
```

Without `-L`, curl shows the 301 or 302 and stops. The next page has more on redirect chains.

## Methods and request bodies

```bash
curl -s -X OPTIONS -i http://app/api/items     # which methods are allowed (Allow: header)
curl -s -X PUT -H 'Content-Type: application/json' -d '{"qty":2}' http://app/api/items/7
curl -s -X DELETE http://app/api/items/7
```

- `-d` sends a POST body, `application/x-www-form-urlencoded` by default. It also switches the method to
  POST unless you give `-X`.
- `-d @file.json` reads the body from a file.
- `--data-urlencode` encodes one field for you, so spaces and `&` are safe:

```bash
curl -s --data-urlencode 'q=red shoes & socks' --data-urlencode 'page=1' http://app/search
curl -s -G --data-urlencode 'q=red shoes & socks' http://app/search      # -G: put it in the URL, GET
```

## Headers and user agent

```bash
curl -s -H 'Authorization: Bearer eyJhbGciOi...' http://app/api/me
curl -s -H 'Accept: application/json' http://app/api/items
curl -s -A 'Mozilla/5.0' http://app/         # set the User-Agent
curl -s -e 'http://app/home' http://app/x   # set the Referer
```

Default user agent is `curl/<version>`, which stands out in a web log.

## Cookies

```bash
curl -s -c jar.txt -d 'user=alice&pass=secret' http://app/login   # save cookies the server sets
curl -s -b jar.txt http://app/account                               # send them back
curl -s -b jar.txt -c jar.txt http://app/account                    # send and update
curl -s -b 'session=abc123' http://app/account                     # send one cookie by hand
```

`jar.txt` is a plain text file (Netscape format); `cat` it to read the cookies. More on the Cookies and
Sessions page.

## Basic auth

```bash
curl -s -u alice:secret http://app/private/
curl -s -u alice http://app/private/          # curl asks for the password
```

This just adds `Authorization: Basic YWxpY2U6c2VjcmV0`, base64 of `alice:secret`.

## Compressed responses

```bash
curl -s --compressed http://app/
```

Asks for gzip and decompresses it for you. Without it, a server that compresses anyway gives you binary
garbage; `--compressed` fixes that.

## Saving files

```bash
curl -s -o report.pdf http://app/files/report.pdf      # name it yourself
curl -s -O http://app/files/report.pdf                 # name from the URL: report.pdf
curl -s -OJ 'http://app/download?id=3'                 # name from Content-Disposition
curl -sf -o x.zip http://app/x.zip || echo failed      # -f: fail on 4xx/5xx instead of saving the error page
```

## Write-out variables

`-w` prints facts about the request after it finishes:

```bash
curl -s -o /dev/null -w '%{http_code} %{size_download} %{content_type}\n' http://app/
curl -s -o /dev/null -w '%{http_code} %{redirect_url}\n' http://app/old
curl -s -o /dev/null -w '%{time_total}s\n' http://app/
```

```text
200 5120 text/html; charset=utf-8
302 http://app/login
```

Check many paths at once:

```bash
for p in admin backup .git/HEAD api robots.txt; do
  printf '%s %s\n' "$(curl -s -o /dev/null -w '%{http_code}' "http://app/$p")" "$p"
done
```

## HTTPS in a lab

```bash
curl -sk https://portal.example.com/      # -k: accept a self-signed certificate
curl -s --resolve portal.example.com:443:10.0.0.30 https://portal.example.com/   # name to IP by hand
curl -s -H 'Host: portal.example.com' http://10.0.0.30/   # plain HTTP, pick the virtual host
```

## Through an SSH tunnel

When the site is only reachable from the bastion, forward it and use your own browser or curl:

```bash
ssh -L 8080:app:80 alice@10.0.0.5
curl -s http://localhost:8080/
```
