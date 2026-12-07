"""Hoshizora Tea's staff portal: a deliberately vulnerable web app for the Web Basics lab.

Bugs on purpose: a flag in an HTML comment, a backup file listed in robots.txt, a login built by
string concatenation (SQL injection) and orders shown without an ownership check (IDOR).
The flags are stand-ins."""

import html
import http.cookies
import secrets
import sqlite3
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

FLAGS = {
    "source": "AMATERASU{mock_v13w_th3_s0urce}",
    "backup": "AMATERASU{mock_b4ckup_f1les_l3ak}",
    "sqli": "AMATERASU{mock_sql_1nj3ct10n_l0g1n}",
    "idor": "AMATERASU{mock_1d0r_0th3r_0rders}",
}

db = sqlite3.connect(":memory:", check_same_thread=False)
lock = threading.Lock()
sessions: dict[str, dict] = {}


def setup() -> None:
    db.executescript("""
        CREATE TABLE users (id INTEGER PRIMARY KEY, username TEXT, password TEXT, role TEXT);
        CREATE TABLE orders (id INTEGER PRIMARY KEY, user_id INTEGER, item TEXT, total TEXT, note TEXT);
    """)
    db.executemany("INSERT INTO users VALUES (?, ?, ?, ?)", [
        (1, "admin", secrets.token_urlsafe(24), "admin"),
        (2, "guest", "guest", "staff"),
        (3, "hana", secrets.token_urlsafe(24), "staff"),
    ])
    db.executemany("INSERT INTO orders VALUES (?, ?, ?, ?, ?)", [
        (1001, 1, "Gyokuro, 1 kg (supplier sample)", "0.00", "Supplier portal code: " + FLAGS["idor"]),
        (1002, 3, "Sencha, 200 g", "18.00", "Gift wrap"),
        (1003, 2, "Hojicha, 100 g", "9.50", ""),
        (1004, 3, "Matcha whisk", "24.00", ""),
        (1005, 2, "Genmaicha, 250 g", "12.00", "Leave at the back door"),
    ])


PAGE = """<!DOCTYPE html>
<html><head><title>{title} - Hoshizora Tea</title></head>
<body>
<p><a href="/">Home</a> | <a href="/orders">My orders</a> | <a href="/admin">Admin</a> | {who}</p>
<h1>{title}</h1>
{body}
</body></html>
"""

HOME = """<p>Staff portal for the shop. Log in to see your orders.</p>
<!-- TODO before launch: remove the debug flag {flag} and the old backups -->
"""

ROBOTS = "User-agent: *\nDisallow: /backup/\n"

BACKUP = f"""# config.py.bak - copy taken before the move to the new host
DATABASE = "sqlite:///shop.db"
DEBUG = True
SECRET_KEY = "{FLAGS['backup']}"
"""

LOGIN = """<form method="post" action="/login">
<p><label>Username <input name="username"></label></p>
<p><label>Password <input name="password" type="password"></label></p>
<p><button>Log in</button></p>
</form>
<p>{error}</p>
"""


class Handler(BaseHTTPRequestHandler):
    server_version = "HoshizoraPortal/0.9"

    def log_message(self, format: str, *args) -> None:
        print(f"{self.address_string()} {format % args}", flush=True)

    def user(self) -> dict | None:
        cookie = http.cookies.SimpleCookie(self.headers.get("Cookie", ""))
        token = cookie["session"].value if "session" in cookie else ""
        return sessions.get(token)

    def send(self, status: int, body: str, content_type: str = "text/html", headers: dict | None = None) -> None:
        data = body.encode()
        self.send_response(status)
        self.send_header("Content-Type", f"{content_type}; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(data)

    def page(self, title: str, body: str, status: int = 200) -> None:
        user = self.user()
        who = f"Logged in as {html.escape(user['username'])}" if user else '<a href="/login">Log in</a>'
        self.send(status, PAGE.format(title=title, body=body, who=who))

    def redirect(self, where: str, headers: dict | None = None) -> None:
        self.send(303, "", headers={"Location": where, **(headers or {})})

    def do_GET(self) -> None:
        url = urlparse(self.path)
        query = parse_qs(url.query)
        user = self.user()
        if url.path == "/":
            self.page("Hoshizora Tea", HOME.format(flag=FLAGS["source"]))
        elif url.path == "/robots.txt":
            self.send(200, ROBOTS, "text/plain")
        elif url.path == "/backup/":
            self.page("Index of /backup/", '<ul><li><a href="config.py.bak">config.py.bak</a></li></ul>')
        elif url.path == "/backup/config.py.bak":
            self.send(200, BACKUP, "text/plain")
        elif url.path == "/login":
            self.page("Log in", LOGIN.format(error=""))
        elif url.path == "/logout":
            self.redirect("/", {"Set-Cookie": "session=; Path=/; Max-Age=0"})
        elif url.path == "/orders":
            if not user:
                return self.redirect("/login")
            with lock:
                rows = db.execute("SELECT id, item FROM orders WHERE user_id = ?", (user["id"],)).fetchall()
            items = "".join(f'<li><a href="/order?id={i}">Order {i}</a>: {html.escape(item)}</li>' for i, item in rows)
            self.page("My orders", f"<ul>{items}</ul>")
        elif url.path == "/order":
            if not user:
                return self.redirect("/login")
            order_id = (query.get("id") or [""])[0]
            if not order_id.isdigit():
                return self.page("Order", "<p>Which order?</p>", 400)
            with lock:
                row = db.execute("SELECT id, item, total, note FROM orders WHERE id = ?", (int(order_id),)).fetchone()
            if not row:
                return self.page("Order", "<p>No such order.</p>", 404)
            self.page(f"Order {row[0]}", f"<p>{html.escape(row[1])}</p><p>Total: {row[2]}</p>"
                                         f"<p>Note: {html.escape(row[3])}</p>")
        elif url.path == "/admin":
            if not user:
                return self.redirect("/login")
            if user["role"] != "admin":
                return self.page("Admin", "<p>Admins only.</p>", 403)
            self.page("Admin", f"<p>Welcome back. Deploy key: {FLAGS['sqli']}</p>")
        else:
            self.page("Not found", "<p>Nothing here.</p>", 404)

    def do_POST(self) -> None:
        if urlparse(self.path).path != "/login":
            return self.page("Not found", "<p>Nothing here.</p>", 404)
        length = int(self.headers.get("Content-Length") or 0)
        form = parse_qs(self.rfile.read(length).decode(errors="replace"))
        username = (form.get("username") or [""])[0]
        password = (form.get("password") or [""])[0]
        # The bug: the query is built from the form as text
        query = f"SELECT id, username, role FROM users WHERE username = '{username}' AND password = '{password}'"
        try:
            with lock:
                row = db.execute(query).fetchone()
        except sqlite3.Error as e:
            return self.page("Log in", LOGIN.format(error=f"Database error: {html.escape(str(e))}"), 500)
        if not row:
            return self.page("Log in", LOGIN.format(error="Wrong username or password."), 401)
        token = secrets.token_urlsafe(16)
        sessions[token] = {"id": row[0], "username": row[1], "role": row[2]}
        self.redirect("/admin" if row[2] == "admin" else "/orders",
                      {"Set-Cookie": f"session={token}; Path=/; HttpOnly"})


if __name__ == "__main__":
    setup()
    ThreadingHTTPServer(("0.0.0.0", 80), Handler).serve_forever()
