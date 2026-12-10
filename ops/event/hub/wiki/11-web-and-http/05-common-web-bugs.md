# Common Web Bugs to Recognize

Reach for this when a lab asks you to review a training web app or a web log and you need to recognize
three classic mistakes: IDOR, SQL injection and path traversal. This is about spotting and confirming them
in your own lab app, not a list of attack strings.

## At a glance

| Bug | What the app does wrong | Quick sign |
| --- | --- | --- |
| IDOR | Uses an id from the request without checking it belongs to you | Changing `id=12` to `id=13` shows someone else's data |
| SQL injection | Glues your input into an SQL query as text | A single `'` gives a 500 or a database error |
| Path traversal | Builds a file path from your input | `../` in a file parameter changes which file you get |

## IDOR: insecure direct object reference

The app shows `/invoice?id=1042` for your invoice. The server must check that invoice 1042 is yours. If it
only checks that you are logged in, any id works.

How to test it in your lab app:

```bash
curl -s -b jar.txt 'http://app/api/orders/1042'      # yours
curl -s -b jar.txt 'http://app/api/orders/1041'      # someone else's?
curl -s -b jar.txt -o /dev/null -w '%{http_code}\n' 'http://app/api/orders/1041'
```

- 200 with another user's data: IDOR.
- 403 or 404: the app checks ownership.

Ids are not only in URLs: look in JSON bodies (`"user_id": 7`), hidden form fields, cookies and headers.
Sequential numbers are easy to walk:

```bash
for i in $(seq 1035 1045); do
  printf '%s %s\n' "$i" "$(curl -s -b jar.txt -o /dev/null -w '%{http_code}' "http://app/api/orders/$i")"
done
```

The same idea applies to actions: `POST /api/users/7/role` working for a normal user is a missing
permission check.

## SQL injection: signs and the single-quote test

When an app builds a query like `SELECT * FROM items WHERE name = '` + input + `'`, a quote in the input
breaks the query. The test is one character:

```bash
curl -s -o /dev/null -w '%{http_code}\n' 'http://app/search?q=shoes'
curl -s -o /dev/null -w '%{http_code}\n' "http://app/search?q=shoes'"
curl -s "http://app/search?q=shoes'" | grep -iE 'sql|syntax|sqlite|mysql|postgres|odbc|ORA-'
```

Signs the input reaches SQL unescaped:

- The quote turns a 200 into a 500.
- The page shows a database error (`syntax error at or near`, `unrecognized token`, `You have an error in
  your SQL syntax`).
- Two quotes (`''`) make the error go away again.

A safe app treats the quote as an ordinary character and simply finds nothing. Report the parameter name
and the evidence; the fix is parameterized queries.

What injection attempts look like in an access log (URL-encoded):

```text
GET /search?q=shoes%27 HTTP/1.1" 500
GET /item?id=7%20OR%201%3D1 HTTP/1.1" 200
GET /item?id=7%27%20UNION%20SELECT%20... HTTP/1.1" 200
```

```bash
grep -iE "%27|'|union|select|%20or%20|sleep\(" access.log
```

Decode a line to read it: `python3 -c 'import sys,urllib.parse; print(urllib.parse.unquote(sys.argv[1]))' 'q=shoes%27'`.

## Path traversal

An app that serves files like `/download?file=report.pdf` might build the path as
`/srv/app/files/` + input. `..` means "the folder above", so input with `../` can climb out of the files
folder.

How to test it in your lab app with a harmless, always-present file:

```bash
curl -s 'http://app/download?file=report.pdf' -o /dev/null -w '%{http_code}\n'
curl -s 'http://app/download?file=../../../../etc/hostname'
curl -s --path-as-is 'http://app/static/../../../../etc/hostname'
```

- `--path-as-is` stops curl from tidying `../` out of the URL path before sending it. Without it you test
  nothing. Parameters (after `?`) are sent as they are.
- If the file you get is not from the files folder, the app is vulnerable.
- Encoded forms (`%2e%2e%2f`) appear in logs too.

In a log:

```bash
grep -E '\.\./|%2e%2e|%2f' access.log
```

## Write it up

For each finding note: the URL and parameter, the request you sent, the response that proves it (status
code, a line of output), and which user you were logged in as. That is what a fix needs.
