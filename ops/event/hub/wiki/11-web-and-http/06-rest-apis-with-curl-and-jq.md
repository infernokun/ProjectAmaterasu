# REST APIs with curl and jq

Reach for this when a lab gives you a JSON API: calling it with the right headers and token, passing
query parameters, walking through pages of results, and pulling answers out with jq.

## Common calls

| Goal | Command |
| --- | --- |
| GET and pretty-print | `curl -s http://app/api/items \| jq .` |
| One field | `curl -s http://app/api/items/7 \| jq -r .name` |
| Send JSON | `curl -s -H 'Content-Type: application/json' -d '{"name":"x"}' http://app/api/items` |
| Bearer token | `curl -s -H "Authorization: Bearer $TOKEN" http://app/api/me` |
| API key header | `curl -s -H "X-Api-Key: $KEY" http://app/api/items` |
| Query parameters | `curl -s -G --data-urlencode 'q=red shoes' -d limit=50 http://app/api/items` |
| Status and body | `curl -s -w '\n%{http_code}\n' http://app/api/items` |
| Count results | `curl -s http://app/api/items \| jq length` |

## Get a token and reuse it

Many APIs hand out a token at login. Save it in a variable:

```bash
TOKEN=$(curl -s -H 'Content-Type: application/json' \
  -d '{"username":"alice","password":"secret"}' http://app/api/login | jq -r .token)
echo "$TOKEN"
curl -s -H "Authorization: Bearer $TOKEN" http://app/api/me | jq .
```

If `$TOKEN` is `null`, the login reply had no `token` field. Look at the whole reply with `jq .` and use
the right name (`access_token`, `jwt`, `data.token`).

Make a shortcut for the rest of the session:

```bash
api() { curl -s -H "Authorization: Bearer $TOKEN" -H 'Accept: application/json' "http://app/api/$1"; }
api me | jq .
api 'items?limit=5' | jq '.[].name'
```

## Query parameters

```bash
curl -s 'http://app/api/items?category=books&limit=20&sort=price'    # quote the URL: & is special in bash
curl -s -G -d category=books -d limit=20 http://app/api/items         # -G turns -d into ?query
curl -s -G --data-urlencode 'q=red shoes & socks' http://app/api/search
```

Always quote URLs that contain `?` or `&`. Unquoted, bash runs everything after `&` in the background.

## jq essentials

| Goal | jq |
| --- | --- |
| Pretty-print | `jq .` |
| Field, raw text (no quotes) | `jq -r .name` |
| Nested field | `jq -r .user.address.city` |
| Every element's field | `jq -r '.[].name'` |
| Array inside an object | `jq -r '.items[].name'` |
| Filter | `jq '.[] \| select(.role == "admin")'` |
| Filter on text | `jq '.[] \| select(.email \| test("example.com$"))'` |
| Several fields as columns | `jq -r '.[] \| [.id, .name, .role] \| @tsv'` |
| Count | `jq length` or `jq '[.[] \| select(.active)] \| length'` |
| Keys of an object | `jq 'keys'` |
| Sort | `jq 'sort_by(.created)'` |
| Group and count | `jq 'group_by(.role) \| map({role: .[0].role, n: length})'` |
| Unique values | `jq -r '[.[].role] \| unique[]'` |
| Max | `jq 'max_by(.price)'` |

Example:

```bash
curl -s http://app/api/users | jq -r '.[] | [.id, .name, .role] | @tsv'
```

```text
1	alice	admin
2	bob	user
3	carol	user
```

When you do not know the shape, look before you filter:

```bash
curl -s http://app/api/users | jq 'if type == "array" then .[0] else keys end'
curl -s http://app/api/users | jq '[paths | map(if type == "number" then "[]" else . end) | join(".")] | unique'
```

## Pagination

APIs return results a page at a time. Look for the pattern in the first reply:

| Reply contains | Style | Next page |
| --- | --- | --- |
| `"page": 1, "pages": 7` | Page number | `?page=2` |
| `"next": "/api/items?page=2"` | Next link | Request that URL |
| `"offset": 0, "limit": 50, "total": 312` | Offset | `?offset=50&limit=50` |
| `"cursor": "abc..."` | Cursor | `?cursor=abc...` |
| `Link: <...>; rel="next"` header | Link header | Request that URL |

Loop over page numbers until a page comes back empty:

```bash
page=1
while :; do
  out=$(curl -s "http://app/api/items?page=$page")
  n=$(echo "$out" | jq '.items | length')
  [ "$n" -eq 0 ] && break
  echo "$out" | jq -c '.items[]'
  page=$((page + 1))
done > all.jsonl
wc -l all.jsonl
jq -s 'length' all.jsonl
```

Follow `next` links:

```bash
url='http://app/api/items'
while [ -n "$url" ] && [ "$url" != null ]; do
  out=$(curl -s "$url")
  echo "$out" | jq -c '.items[]'
  next=$(echo "$out" | jq -r '.next')
  case "$next" in /*) url="http://app$next" ;; *) url="$next" ;; esac
done > all.jsonl
```

`all.jsonl` has one JSON object per line. `jq -s` reads them all into one array for counting and sorting.

## Write requests

```bash
curl -s -X POST -H 'Content-Type: application/json' -d '{"name":"pen","qty":3}' http://app/api/items
curl -s -X PATCH -H 'Content-Type: application/json' -d '{"qty":4}' http://app/api/items/9
curl -s -X DELETE -w '%{http_code}\n' http://app/api/items/9
```

Build JSON safely with jq when values contain quotes or come from variables:

```bash
jq -n --arg name "$NAME" --argjson qty 3 '{name: $name, qty: $qty}' |
  curl -s -H 'Content-Type: application/json' -d @- http://app/api/items
```

## Read errors

```bash
curl -s -w '\nHTTP %{http_code}\n' -H "Authorization: Bearer $TOKEN" http://app/api/admin/users
```

- 401: token missing, wrong or expired. Log in again.
- 403: the token is fine but this user may not do this.
- 400 or 422: the body is wrong; the JSON reply usually names the field.
- 415: you forgot `Content-Type: application/json`.

## API documentation

Many APIs describe themselves. Try these paths and read the result with jq:

```bash
for p in api api/docs api/openapi.json openapi.json swagger.json api/v1; do
  printf '%s %s\n' "$(curl -s -o /dev/null -w '%{http_code}' "http://app/$p")" "$p"
done
curl -s http://app/openapi.json | jq -r '.paths | keys[]'
```
