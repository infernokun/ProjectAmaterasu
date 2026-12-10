# API Patterns: Pagination, Rate Limits, Retries

Reach for this when one request is not enough: collecting every page of a list, backing off on `429 Too Many
Requests`, retrying flaky `5xx` answers and timeouts, polling with ETags, sending safe retries with idempotency
keys, and checking webhook signatures. Examples use a made-up API at `https://api.example.com`.

## Pagination: find the style first

Look at one response before writing the loop. The style decides the stop condition.

| Response looks like | Style | Next request | Stop when |
| ------------------- | ----- | ------------ | --------- |
| `{"items": [...], "page": 1, "pages": 5}` | page number | `page=page+1` | `page >= pages` |
| `{"items": [...], "total": 47}` with `offset`/`limit` | offset | `offset += limit` | `offset >= total` or empty page |
| `{"items": [...], "next_cursor": "abc"}` | cursor | `cursor=next_cursor` | cursor is `null`/missing |
| bare list plus `Link: <...>; rel="next"` header | link header | the `next` URL | no `next` link |
| `{"results": [...], "next": "https://..."}` | next URL in body | that URL | `next` is `null` |

Common bugs: stopping after the first page, skipping page 1 or the last page, using `limit` above the
server's maximum (it silently caps it, so pages are smaller than you think), and filtering before you have
every page.

## Page-number loop

```python
import requests

BASE = "https://api.example.com"
s = requests.Session()
items, page = [], 1
while True:
    r = s.get(f"{BASE}/users", params={"page": page, "limit": 20}, timeout=5)
    r.raise_for_status()
    data = r.json()
    items.extend(data["items"])
    if page >= data["pages"]:
        break
    page += 1
print(len(items))              # every user, not just the first 20
```

If the response has no page count, stop on an empty page instead: `if not data["items"]: break`.

## Offset loop

```python
import requests

BASE = "https://api.example.com"
items, offset, limit = [], 0, 10
while True:
    data = requests.get(f"{BASE}/users", params={"offset": offset, "limit": limit}, timeout=5).json()
    items.extend(data["items"])
    offset += len(data["items"])
    if not data["items"] or offset >= data["total"]:
        break
print(len(items), data["total"])
```

## Cursor loop

```python
import requests

BASE = "https://api.example.com"
items, cursor = [], None
while True:
    params = {"cursor": cursor} if cursor else {}
    data = requests.get(f"{BASE}/events", params=params, timeout=5).json()
    items.extend(data["items"])
    cursor = data.get("next_cursor")
    if not cursor:                      # None, missing or empty string
        break
print(len(items), sum(e["score"] for e in items))
```

Keep the other filters on every request: `params={"type": "login", "cursor": cursor}`. Treat the cursor as an
opaque string; do not try to compute it.

## Link-header loop

requests parses the `Link` header into `r.links`:

```python
import requests

url = "https://api.example.com/logs?page=1"
rows = []
while url:
    r = requests.get(url, timeout=5)
    r.raise_for_status()
    rows.extend(r.json())
    url = r.links.get("next", {}).get("url")     # None on the last page
print(len(rows))
```

The `next` URL already contains the query string. Request it as-is, without adding `params=` again (which would
duplicate them). With urllib, parse the header yourself:
`re.search(r'<([^>]+)>;\s*rel="next"', resp.headers.get("Link", ""))`.

## Rate limits: 429 and Retry-After

A `429` means "slow down". `Retry-After` says how long to wait, in seconds (or, rarely, as an HTTP date).
Wait that long and send the **same** request again.

```python
import time, requests
from email.utils import parsedate_to_datetime
from datetime import datetime, timezone

def retry_after_seconds(value, default=1.0):
    if not value:
        return default
    try:
        return float(value)                                   # "2"
    except ValueError:
        when = parsedate_to_datetime(value)                   # "Wed, 21 Oct 2026 07:28:00 GMT"
        return max(0.0, (when - datetime.now(timezone.utc)).total_seconds())

def get_politely(session, url, **kw):
    for attempt in range(10):
        r = session.get(url, timeout=5, **kw)
        if r.status_code != 429:
            return r
        time.sleep(retry_after_seconds(r.headers.get("Retry-After")))
    raise RuntimeError(f"still rate limited: {url}")

s = requests.Session()
total = sum(get_politely(s, "https://api.example.com/limited").json()["value"] for _ in range(5))
print(total)        # 35, after one wait
```

- Do not retry immediately in a tight loop: each extra request can extend the ban.
- Many APIs also send `X-RateLimit-Remaining` and `X-RateLimit-Reset`. Read them to slow down before you hit
  429.
- If you know the limit ("3 requests per 2 seconds"), pacing the calls (`time.sleep(0.7)` between them) avoids
  429s altogether. Check your total time budget before choosing.

## Retries for timeouts and 5xx

Retry on connection errors, timeouts and `500`/`502`/`503`/`504`. Do not retry other `4xx`: the request
itself is wrong and will fail again. Back off exponentially, honor `Retry-After` when present, and cap the
total time.

```python
import random, time, requests

RETRY_STATUS = {500, 502, 503, 504}

def get_with_retries(url, tries=5, timeout=3, budget=12.0, **kw):
    start = time.monotonic()
    for attempt in range(tries):
        try:
            r = requests.get(url, timeout=timeout, **kw)
            if r.status_code not in RETRY_STATUS and r.status_code != 429:
                return r
            wait = float(r.headers.get("Retry-After", 2 ** attempt))
        except (requests.ConnectionError, requests.Timeout) as e:
            print(f"attempt {attempt + 1}: {type(e).__name__}", flush=True)
            wait = 2 ** attempt
        wait = min(wait + random.uniform(0, 0.3), 10)          # jitter, cap
        if time.monotonic() - start + wait > budget:
            break
        time.sleep(wait)
    raise RuntimeError(f"gave up on {url}")

r = get_with_retries("https://api.example.com/flaky")
print(r.json())       # after a timeout and a 503: {'code': 'ok-42'}
```

`requests.Timeout` covers both connect and read timeouts. `timeout=3` means 3 seconds of silence, not a total
limit; a server that trickles bytes can take longer, so track the overall budget yourself, as above.

requests can also retry for you through urllib3:

```python
import requests
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

retry = Retry(total=4, backoff_factor=0.5, status_forcelist=[429, 500, 502, 503, 504],
              allowed_methods=["GET", "PUT", "DELETE"], respect_retry_after_header=True)
s = requests.Session()
s.mount("http://", HTTPAdapter(max_retries=retry))
s.mount("https://", HTTPAdapter(max_retries=retry))
print(s.get("https://api.example.com/limited", timeout=5).status_code)
```

This is convenient but hides each attempt; write the loop yourself when you must log or time attempts.

## Token expired: refresh once and retry

```python
import requests

BASE = "https://api.example.com"

def login():
    r = requests.post(f"{BASE}/auth/token", json={"username": "alice", "password": "s3cret"}, timeout=5)
    r.raise_for_status()
    return r.json()["access_token"]

token = login()
def call(method, path, **kw):
    global token
    r = requests.request(method, f"{BASE}{path}", headers={"Authorization": f"Bearer {token}"}, timeout=5, **kw)
    if r.status_code == 401:            # expired: get a new token and repeat this request once
        token = login()
        r = requests.request(method, f"{BASE}{path}", headers={"Authorization": f"Bearer {token}"}, timeout=5, **kw)
    return r

print(call("GET", "/me").json())
```

If the API issues refresh tokens, trade the refresh token for a new pair instead of logging in again, and
store the new refresh token: many APIs accept each refresh token only once.

## Conditional requests: ETag, If-None-Match, 304

An `ETag` header is a version tag for a resource. Send it back in `If-None-Match`; the server answers
`304 Not Modified` with no body while nothing changed, which is cheap to poll.

```python
import time, requests

url = "https://api.example.com/status"
r = requests.get(url, timeout=5)
etag, body = r.headers["ETag"], r.json()
print("first:", body["message"])
while True:
    time.sleep(0.5)
    r = requests.get(url, headers={"If-None-Match": etag}, timeout=5)
    if r.status_code == 304:
        continue                         # unchanged: no body, keep the old copy
    r.raise_for_status()
    etag, body = r.headers["ETag"], r.json()
    print("changed:", body["message"])
    break
```

The ETag value includes its quotes (`"s3"`); send it back exactly as received. Weak ETags look like `W/"s3"`.

## Safe updates: If-Match and 412

The reverse: send `If-Match: <etag>` on PUT, PATCH or DELETE so the change applies only if nobody changed the
record since you read it. A `412 Precondition Failed` means someone did: GET again, reapply your change to the
fresh copy, and retry.

```python
import requests

BASE = "https://api.example.com"
s = requests.Session()
s.headers["Authorization"] = "Bearer tok-123"
tid = s.post(f"{BASE}/tickets", json={"title": "Rotate keys"}, timeout=5).json()["id"]

for attempt in range(3):
    r = s.get(f"{BASE}/tickets/{tid}", timeout=5)
    record, etag = r.json(), r.headers["ETag"]
    record["status"] = "done"                        # change only what you mean to
    r = s.put(f"{BASE}/tickets/{tid}", json=record, headers={"If-Match": etag}, timeout=5)
    if r.status_code != 412:
        break
print(r.status_code, r.json()["status"])             # 200 done
```

## Idempotency keys: retry a POST without duplicates

A POST that timed out may or may not have been processed. APIs that support it accept an
`Idempotency-Key` header: the same key on a retry returns the original result instead of creating a second
record. Generate one key per logical operation and reuse it on every retry of that operation.

```python
import uuid, requests

url = "https://api.example.com/payments"
key = str(uuid.uuid4())
first = requests.post(url, json={"amount": 25}, headers={"Idempotency-Key": key}, timeout=5)
again = requests.post(url, json={"amount": 25}, headers={"Idempotency-Key": key}, timeout=5)
print(first.status_code, again.status_code, first.json() == again.json())   # 201 200 True
```

## Verify a webhook HMAC signature

A webhook sender signs each request body with a shared secret, commonly HMAC-SHA256 in a header such as
`X-Signature: sha256=<hex>`. Recompute it over the **raw body bytes** (before JSON parsing) and compare in
constant time. Reject anything that does not match.

```python
import hashlib, hmac, json

def verify(secret: str, body: bytes, header: str) -> bool:
    expected = hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
    received = header.removeprefix("sha256=")         # Python 3.9+
    return hmac.compare_digest(expected, received)

secret = "whsec-example"
body = json.dumps({"event": "order.paid", "id": 7}).encode()
good = "sha256=" + hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
print(verify(secret, body, good))                      # True
print(verify(secret, body + b" ", good))               # False: one changed byte breaks it
```

- Hash the exact bytes received. `json.loads` then `json.dumps` changes spacing and key order, and the
  signature no longer matches.
- `hmac.compare_digest` takes the same time whether the first or last character differs; `==` leaks timing.
- Some senders sign `timestamp + "." + body` and send the timestamp in another header; check the docs, and
  reject old timestamps (for example older than 5 minutes) to stop replays.
- Some send base64 instead of hex: compare against `base64.b64encode(digest).decode()`, using `.digest()`
  instead of `.hexdigest()`.

## Receive webhooks with http.server

A tiny receiver for testing, running in a background thread:

```python
import hashlib, hmac, json, threading, urllib.request
from http.server import HTTPServer, BaseHTTPRequestHandler

SECRET = b"whsec-example"
received = []

class Hook(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        sig = self.headers.get("X-Signature", "").removeprefix("sha256=")
        ok = hmac.compare_digest(hmac.new(SECRET, body, hashlib.sha256).hexdigest(), sig)
        if ok:
            received.append(json.loads(body))
        self.send_response(204 if ok else 401)
        self.end_headers()
    def log_message(self, *args):          # keep stdout clean
        pass

server = HTTPServer(("0.0.0.0", 0), Hook)  # port 0: the OS picks a free port
port = server.server_address[1]
threading.Thread(target=server.serve_forever, daemon=True).start()

# simulate the sender
body = json.dumps({"event": "ping"}).encode()
sig = "sha256=" + hmac.new(SECRET, body, hashlib.sha256).hexdigest()
req = urllib.request.Request(f"http://127.0.0.1:{port}/hook", data=body, headers={"X-Signature": sig})
print(urllib.request.urlopen(req, timeout=5).status, received)    # 204 [{'event': 'ping'}]
server.shutdown()
```

Bind to `0.0.0.0` so other machines can reach it, and register the callback with an address they can reach
(your host's IP on that network, not `127.0.0.1`). Wait for events with a deadline (`time.monotonic()`) rather
than forever.
