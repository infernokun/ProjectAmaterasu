# Web App Recon

Reach for this when you first meet a lab web app and want to know what it tells anyone who asks: page
source, comments, robots.txt, sitemap, JavaScript files with API paths, and revealing headers.

## First five minutes

| Goal | Command |
| --- | --- |
| Headers of the home page | `curl -sI http://app/` |
| Page source | `curl -s http://app/ \| less` (or ctrl+U in a browser) |
| robots.txt | `curl -s http://app/robots.txt` |
| sitemap | `curl -s http://app/sitemap.xml` |
| HTML comments | `curl -s http://app/ \| grep -o '<!--.*-->'` |
| Links on a page | `curl -s http://app/ \| grep -oE '(href\|src\|action)="[^"]*"' \| sort -u` |
| Scripts the page loads | `curl -s http://app/ \| grep -oE 'src="[^"]*\.js[^"]*"'` |
| Allowed methods | `curl -si -X OPTIONS http://app/ \| grep -i '^allow'` |

## Read the headers

```bash
curl -sI http://app/
```

| Header | What it gives away |
| --- | --- |
| `Server` | Web server and often its version (`nginx/1.26.3`, `Apache/2.4.62 (Debian)`) |
| `X-Powered-By` | Language or framework (`PHP/8.4.1`, `Express`) |
| `X-*` (custom) | App name, build, debug info, internal host names |
| `Set-Cookie` | Session cookie name, which hints at the framework (`PHPSESSID`, `JSESSIONID`, `connect.sid`) |
| `Location` | Where you are sent, often with the real path layout |
| `Content-Security-Policy` | Lists the other hosts the app talks to |
| `Access-Control-Allow-Origin` | Which other sites may call the API (`*` means any) |
| `WWW-Authenticate` | Which login scheme is expected (`Basic realm="..."`) |

Compare headers of a normal page, an error page and an API path. Error pages often show more.

## Page source

Things worth reading in the HTML:

- Comments: `<!-- TODO remove test account -->`, old links, build notes.
- Hidden form fields: `<input type="hidden" name="role" value="user">`.
- Disabled or hidden links and buttons (admin menus that are only hidden with CSS).
- `action=` of forms, which shows the endpoints that take input.
- Inline JavaScript with URLs, keys or feature flags.

```bash
curl -s http://app/ | grep -n -iE '<!--|hidden|todo|admin|debug|api|key|token|password'
curl -s http://app/ | grep -oE '<input[^>]*type="hidden"[^>]*>'
```

## robots.txt and sitemap.xml

`robots.txt` asks search engines not to visit some paths. Those paths are often the interesting ones:

```text
User-agent: *
Disallow: /backup/
Disallow: /internal-reports/
Sitemap: http://app/sitemap.xml
```

```bash
curl -s http://app/robots.txt
curl -s http://app/sitemap.xml | grep -oE '<loc>[^<]*</loc>' | sed -E 's/<\/?loc>//g'
```

robots.txt is advice to crawlers, not access control. A listed path is not protected by being listed.

## JavaScript files: find the API

Single-page apps put every API path in their JavaScript bundle:

```bash
curl -s http://app/ | grep -oE 'src="[^"]*\.js[^"]*"' | cut -d'"' -f2
curl -s http://app/static/app.js | grep -oE '"/api/[^"]*"' | sort -u
curl -s http://app/static/app.js | grep -oE "fetch\([^)]*\)" | sort -u
```

Minified files are one huge line. Break them up to read:

```bash
curl -s http://app/static/app.js | tr ';' '\n' | grep -n -iE 'api|token|admin|secret|key'
```

Also check for `app.js.map` (source maps): if it exists, it holds the original, readable source.

```bash
curl -s -o /dev/null -w '%{http_code}\n' http://app/static/app.js.map
```

## Common leftovers

Paths that apps often leave behind by mistake. Check each in your own lab app and note what answers:

```bash
for p in robots.txt sitemap.xml .git/HEAD .env backup/ backup.zip admin/ api/ api/docs swagger.json \
         openapi.json server-status phpinfo.php .DS_Store; do
  printf '%s %s\n' "$(curl -s -o /dev/null -w '%{http_code}' "http://app/$p")" "$p"
done
```

- `.git/HEAD` returning `ref: refs/heads/main` means the whole source repository is downloadable.
- `.env` holds settings and often passwords.
- Directory listings (`Index of /backup`) show every file in a folder.
- `swagger.json` or `openapi.json` lists every API route and its parameters.

## Directory listing

```bash
curl -s http://app/backup/ | grep -oE 'href="[^"?]*"' | cut -d'"' -f2
```

## Error pages

Ask for something that does not exist, or send a malformed parameter, and read the reply:

```bash
curl -s http://app/does-not-exist
curl -s 'http://app/item?id=abc'
```

Stack traces reveal the framework, file paths on the server and sometimes the database query.

## Recon checklist

- Headers of `/`, a 404, and an API path.
- Page source: comments, hidden fields, forms, scripts.
- robots.txt, sitemap.xml.
- Every JavaScript file: API paths, keys.
- Common leftovers list above.
- Note the software and versions you saw; they go in the report.
