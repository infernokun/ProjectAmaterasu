# HTTP APIs with requests

Reach for this when you call a REST API from Python: GET with query parameters, headers and timeouts, reading
status codes and JSON, logging in with a token or password, and sending JSON, forms and files. Examples use a
made-up API at `https://api.example.com`.

## Explore with curl first

| Goal | Command |
| ---- | ------- |
| GET and pretty-print JSON | `curl -s https://api.example.com/users/u1 \| jq .` |
| See status line and headers | `curl -si https://api.example.com/users/u1` |
| Headers only | `curl -sI https://api.example.com/users` (sends HEAD) |
| Query parameters | `curl -s 'https://api.example.com/users?role=admin&page=2'` |
| Send a header | `curl -s -H 'Authorization: Bearer TOKEN' https://api.example.com/me` |
| POST JSON | `curl -s -X POST -H 'Content-Type: application/json' -d '{"a": 1}' URL` (curl 7.82+: `--json '{"a": 1}'`) |
| Read the API's own docs | try `/docs`, `/openapi.json`, `/swagger.json`, `/api` |

Once the call works in curl, turn it into Python.

## GET with parameters, headers and a timeout

```python
import requests

BASE = "https://api.example.com"
r = requests.get(
    f"{BASE}/users",
    params={"role": "admin", "page": 1, "limit": 5},   # becomes ?role=admin&page=1&limit=5 (URL-encoded)
    headers={"Accept": "application/json"},
    timeout=5,                                          # seconds; without it a dead server hangs forever
)
r.raise_for_status()                                    # raise HTTPError for 4xx/5xx
data = r.json()
print(r.status_code, r.url)
for user in data["items"]:
    print(user["id"], user["name"])
```

- Let `params=` build the query string. It encodes spaces and `&` correctly (`city=New York` becomes
  `city=New+York`).
- A list value repeats the key: `params={"tag": ["a", "b"]}` sends `?tag=a&tag=b`.
- Always pass `timeout=`. `timeout=(3, 10)` sets connect and read timeouts separately.

## Read the response

| Attribute | Gives |
| --------- | ----- |
| `r.status_code` | `200`, `404`, ... |
| `r.ok` | `True` for status below 400 |
| `r.raise_for_status()` | raises `requests.HTTPError` for 4xx/5xx, does nothing otherwise |
| `r.json()` | body parsed as JSON (raises if the body is not JSON) |
| `r.text`, `r.content` | body as text / as bytes |
| `r.headers["Content-Type"]` | a response header (case-insensitive lookup) |
| `r.headers.get("Retry-After")` | header or `None` |
| `r.links.get("next", {}).get("url")` | parsed `Link` header |
| `r.url` | final URL after redirects |
| `r.history` | redirect responses that led here |
| `r.elapsed.total_seconds()` | how long the request took |
| `r.request.method`, `.url`, `.headers`, `.body` | what was actually sent |

Error responses often carry a useful JSON body. Read it before raising:

```python
import requests

r = requests.get("https://api.example.com/users/nobody", timeout=5)
if r.status_code == 404:
    print("not found:", r.json().get("error"))       # not found: not_found
elif not r.ok:
    print(r.status_code, r.text[:200])
```

## Status codes you will meet

| Code | Meaning | What to do |
| ---- | ------- | ---------- |
| 200 OK, 201 Created, 204 No Content | success (204 has no body: do not call `.json()`) | read `Location` on 201 |
| 301, 302, 303, 307, 308 | redirect | requests follows them for you; see `r.history` |
| 304 Not Modified | your cached copy is still current | reuse it (see API Patterns) |
| 400 Bad Request | malformed request | check the body and parameter names |
| 401 Unauthorized | missing, wrong or expired credentials | log in again or refresh the token |
| 403 Forbidden | you are known but not allowed | different account or scope |
| 404 Not Found | wrong path or id | check spelling and the docs |
| 405 Method Not Allowed | wrong verb | check the `Allow` header |
| 406 Not Acceptable | the server cannot return the type in your `Accept` header | change `Accept` |
| 409 Conflict | duplicate or conflicting state | read the error body |
| 412 Precondition Failed | `If-Match` ETag no longer current | GET again, reapply the change |
| 415 Unsupported Media Type | wrong body format (JSON vs form) | change how you send it |
| 422 Unprocessable Entity | valid format, invalid field | the body usually names the field |
| 429 Too Many Requests | rate limited | wait `Retry-After` seconds |
| 500, 502, 503, 504 | server-side failure | retry with backoff |

## Authentication

```python
import requests

BASE = "https://api.example.com"

# Bearer token: log in, then send the token on every call
login = requests.post(f"{BASE}/auth/token", json={"username": "alice", "password": "s3cret"}, timeout=5)
login.raise_for_status()
token = login.json()["access_token"]
me = requests.get(f"{BASE}/me", headers={"Authorization": f"Bearer {token}"}, timeout=5)
print(me.json())

# HTTP Basic: requests builds the Authorization header
r = requests.get(f"{BASE}/basic", auth=("alice", "s3cret"), timeout=5)
print(r.status_code)

# API key in a header (the header name comes from the API docs)
r = requests.get(f"{BASE}/key", headers={"X-API-Key": "k-123"}, timeout=5)
print(r.status_code)
```

The word `Bearer`, one space, then the token. A 401 often includes a `WWW-Authenticate` header that names the
scheme the server expects.

## Sessions: shared headers, cookies and connection reuse

A `Session` keeps headers, auth and cookies across calls and reuses the TCP connection, which is faster.

```python
import requests

BASE = "https://api.example.com"
s = requests.Session()
s.headers.update({"Accept": "application/json", "User-Agent": "report-script/1.0"})

r = s.post(f"{BASE}/login", data={"user": "alice"}, timeout=5)   # form login; server sets a cookie
print(r.status_code, r.history[0].status_code if r.history else None)   # 200 303: redirect was followed
print(s.cookies.get_dict())                                       # {'session': 'abc123'}
print(s.get(f"{BASE}/dashboard", timeout=5).json())              # cookie sent automatically
```

`allow_redirects=False` stops at the redirect so you can read its `Location` and `Set-Cookie` yourself.

## Send data: JSON, form, file

| Body type | requests | Content-Type sent |
| --------- | -------- | ----------------- |
| JSON | `json={"title": "x"}` | `application/json` |
| HTML form | `data={"name": "alice", "group": ["ops", "dev"]}` | `application/x-www-form-urlencoded` |
| File upload | `files={"file": ("report.csv", text, "text/csv")}, data={"note": "x"}` | `multipart/form-data` |
| Raw bytes or text | `data="raw", headers={"Content-Type": "text/plain"}` | what you set |

A list value in `data=` repeats the field (`group=ops&group=dev`). Do not set `Content-Type` yourself for
`json=` or `files=`; requests adds it (for multipart, with the boundary).

```python
import requests

BASE = "https://api.example.com"
print(requests.post(f"{BASE}/form", data={"name": "alice", "group": ["ops", "dev"]}, timeout=5).json())
print(requests.post(f"{BASE}/form", json={"name": "alice"}, timeout=5).status_code)        # 415: wants a form

csv_text = "id,name\nu1,alice\n"
r = requests.post(f"{BASE}/upload", data={"note": "weekly"},
                  files={"file": ("users.csv", csv_text, "text/csv")}, timeout=5)
print(r.status_code, r.json())     # 201 {'note': 'weekly', 'filename': 'users.csv', 'bytes': 17}
```

Ask for a different response format with `Accept`:

```python
import csv, io, requests

r = requests.get("https://api.example.com/export", headers={"Accept": "text/csv"}, timeout=5)
rows = list(csv.DictReader(io.StringIO(r.text)))
print(r.headers["Content-Type"], rows[0])    # text/csv {'id': 'u1', 'name': 'user1'}
```

## Create, update and delete

```python
import requests

BASE = "https://api.example.com"
s = requests.Session()
s.headers["Authorization"] = "Bearer tok-123"

r = s.post(f"{BASE}/tickets", json={"title": "Disk full on db1", "priority": 2}, timeout=5)
print(r.status_code, r.headers["Location"])          # 201 /tickets/T-101
ticket = r.json()

r = s.patch(f"{BASE}/tickets/{ticket['id']}", json={"status": "closed"}, timeout=5)   # change some fields
print(r.json()["status"], r.json()["priority"])       # closed 2 (untouched field kept)

r = s.put(f"{BASE}/tickets/{ticket['id']}", json={"title": "Disk full", "priority": 1, "status": "open"}, timeout=5)
print(sorted(r.json()))                               # PUT replaces the whole record

print(s.delete(f"{BASE}/tickets/{ticket['id']}", timeout=5).status_code)   # 204
print(s.delete(f"{BASE}/tickets/{ticket['id']}", timeout=5).status_code)   # 404 (already gone)
```

- **PATCH** changes only the fields you send. **PUT** replaces the resource: send every field, or the ones
  you leave out may be reset or rejected. To change one field with PUT, GET the record, modify it, PUT it back.
- DELETE, PUT and GET are idempotent: repeating them leaves the same state, even if the second DELETE answers
  404. POST is not: repeating it can create duplicates (see idempotency keys in API Patterns).
- A `201 Created` usually has a `Location` header with the new resource's path.

## See exactly what you sent

```python
import requests

r = requests.post("https://api.example.com/echo", params={"q": "x y"}, json={"a": 1},
                  headers={"X-Trace": "1"}, timeout=5)
req = r.request
print(req.method, req.url)       # POST https://api.example.com/echo?q=x+y
print(req.headers["Content-Type"], req.body)   # application/json b'{"a": 1}'
```

Prepare a request without sending it: `requests.Request("GET", url, params=p).prepare().url`.

## httpx: almost the same API

`httpx` looks like requests (`httpx.get(url, params=..., headers=..., timeout=5)`, `r.json()`,
`r.raise_for_status()`, `httpx.Client()` instead of `Session()`), with two differences that bite: it does
**not** follow redirects unless you pass `follow_redirects=True`, and its default timeout is 5 seconds instead
of none.

## Without requests: urllib.request

The standard library can do everything above, with more typing.

```python
import json, urllib.request, urllib.parse, urllib.error

BASE = "https://api.example.com"
qs = urllib.parse.urlencode({"role": "admin", "page": 1})
req = urllib.request.Request(f"{BASE}/users?{qs}", headers={"Accept": "application/json"})
with urllib.request.urlopen(req, timeout=5) as resp:
    print(resp.status, resp.headers["Content-Type"])
    data = json.load(resp)
print(len(data["items"]))

body = json.dumps({"username": "alice", "password": "s3cret"}).encode()
req = urllib.request.Request(f"{BASE}/auth/token", data=body, method="POST",
                             headers={"Content-Type": "application/json"})
with urllib.request.urlopen(req, timeout=5) as resp:
    token = json.load(resp)["access_token"]

try:
    urllib.request.urlopen(f"{BASE}/me", timeout=5)
except urllib.error.HTTPError as e:            # 4xx/5xx raise instead of returning
    print(e.code, json.load(e))                 # 401 {'error': 'unauthorized'}

form = urllib.parse.urlencode({"name": "alice", "group": ["ops", "dev"]}, doseq=True).encode()
req = urllib.request.Request(f"{BASE}/form", data=form, method="POST")   # form Content-Type is the default
print(json.load(urllib.request.urlopen(req, timeout=5)))
```

- `urlopen` raises `HTTPError` for 4xx/5xx; the exception has `.code`, `.headers` and a readable body.
- `doseq=True` repeats a key for list values.
- urllib follows redirects for GET, but sends no cookies back unless you build an opener with
  `urllib.request.HTTPCookieProcessor`.
