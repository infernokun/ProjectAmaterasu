"""Text sessions on the mock's machines, shared by the VNC console and the SSH server.

A session is line based: it shows a prompt, takes one line, and answers with the text to print. The console
starts at a getty login prompt; an SSH login starts straight in a shell. A shell can ssh to the machines it
reaches, which opens a nested session the same way a real hop through a bastion does."""

import base64
import fnmatch
import gzip
import io
import ipaddress
import posixpath
import random
import re
import shlex
import string
import tarfile
import time
from datetime import datetime, timezone

from machines import Machine

CLEAR = "\x0c"  # form feed: the terminal clears the screen


class Session:
    """One prompt at a time: feed() takes a line and returns what to print before the next prompt."""

    done = False

    @property
    def prompt(self) -> str:
        raise NotImplementedError

    @property
    def echo(self) -> bool:
        return True

    def feed(self, line: str) -> str:
        raise NotImplementedError

    def interrupt(self) -> str:
        return "^C\n"


# Login screens


class ConsoleLogin(Session):
    """The getty on a VM's console: login, password, then a shell; logging out comes back here."""

    def __init__(self, machine: Machine):
        self.machine = machine
        self.user: str | None = None
        self.shell: Session | None = None

    def banner(self) -> str:
        m = self.machine
        if m.windows:
            return f"{m.image.pretty}\n{m.hostname}\n\n"
        return f"{m.image.pretty} {m.hostname} tty1\n\n"

    @property
    def prompt(self) -> str:
        if self.shell:
            return self.shell.prompt
        if self.user is None:
            return "Username: " if self.machine.windows else f"{self.machine.hostname} login: "
        return "Password: "

    @property
    def echo(self) -> bool:
        return self.shell.echo if self.shell else self.user is None

    def feed(self, line: str) -> str:
        if self.shell:
            out = self.shell.feed(line)
            if self.shell.done:
                self.shell = None
                return out + "\n" + self.banner()
            return out
        if self.user is None:
            self.user = line.strip()
            return ""
        user, self.user = self.user, None
        if not user or not self.machine.check_login(user, line):
            return "\nLogin incorrect\n" if not self.machine.windows else "The user name or password is incorrect.\n"
        self.shell = open_shell(self.machine, user)
        return welcome(self.machine, user, "tty1")

    def interrupt(self) -> str:
        if self.shell:
            return self.shell.interrupt()
        self.user = None
        return "\n"


def welcome(machine: Machine, user: str, where: str) -> str:
    """The text after a login; where is the source address, or "tty1" on the console."""
    if machine.windows:
        return "\n"
    lines = []
    if machine.image.login_banner:
        lines += [machine.image.login_banner, ""]
    lines += [" * This system is simulated by the Amaterasu Proxmox mock. Type 'help' for what works.", ""]
    stamp = datetime.now().strftime("%a %b %d %H:%M:%S %Y")
    lines.append(f"Last login: {stamp} {'on' if where.startswith('tty') else 'from'} {where}")
    return "\n".join(lines) + "\n"


def open_shell(machine: Machine, user: str) -> Session:
    return Cmd(machine, user) if machine.windows else Shell(machine, user)


class SshClient(Session):
    """`ssh user@host` from inside a shell: up to three password tries, then a shell (or one command) there."""

    def __init__(self, target: Machine, user: str, host: str, command: str | None, source: Machine):
        self.target = target
        self.source = source
        self.user = user
        self.host = host
        self.command = command
        self.tries = 0
        self.shell: Session | None = None

    @property
    def prompt(self) -> str:
        return self.shell.prompt if self.shell else f"{self.user}@{self.host}'s password: "

    @property
    def echo(self) -> bool:
        return self.shell.echo if self.shell else False

    def feed(self, line: str) -> str:
        if self.shell:
            out = self.shell.feed(line)
            if self.shell.done:
                self.done = True
                return out + f"Connection to {self.host} closed.\n"
            return out
        if not self.target.running:
            self.done = True
            return f"\nssh: connect to host {self.host} port 22: No route to host\n"
        if not self.target.check_login(self.user, line):
            self.tries += 1
            if self.tries >= 3:
                self.done = True
                return f"\n{self.user}@{self.host}: Permission denied (publickey,password).\n"
            return "\nPermission denied, please try again.\n"
        shell = open_shell(self.target, self.user)
        if self.command:
            self.done = True
            return "\n" + shell.feed(self.command)
        self.shell = shell
        return "\n" + welcome(self.target, self.user, self.source.address_on(self.target))

    def interrupt(self) -> str:
        if self.shell:
            return self.shell.interrupt()
        self.done = True
        return "^C\n"


# The shells


class BaseShell(Session):
    def __init__(self, machine: Machine, user: str):
        self.machine = machine
        self.user = user
        self.cwd = machine.home(user)
        self.child: Session | None = None
        self.history: list[str] = []

    @property
    def prompt(self) -> str:
        return self.child.prompt if self.child else self.own_prompt()

    def own_prompt(self) -> str:
        raise NotImplementedError

    @property
    def echo(self) -> bool:
        return self.child.echo if self.child else True

    def interrupt(self) -> str:
        if self.child:
            out = self.child.interrupt()
            if self.child.done:
                self.child = None
            return out
        return "^C\n"

    def feed(self, line: str) -> str:
        if self.child:
            out = self.child.feed(line)
            if self.child.done:
                self.child = None
            return out
        if not self.machine.running:
            self.done = True
            return ""
        line = line.strip()
        if not line:
            return ""
        self.history.append(line)
        return self.run(line)

    def run(self, line: str) -> str:
        raise NotImplementedError

    # Files, with the machine's writable overlay on top of its image

    def overlay(self) -> dict[str, str | None]:
        return self.machine.world.overlays.setdefault(self.machine.vmid, {})

    def all_files(self) -> dict[str, str]:
        files = self.machine.files()
        for path, content in self.overlay().items():
            if content is None:
                files.pop(path, None)
            else:
                files[path] = content
        return files

    def resolve_ip(self, host: str):
        return self.machine.resolve(host)

    # Network tools shared by both shells

    def ssh(self, args: list[str]) -> str:
        user, port, rest = self.user, 22, []
        i = 0
        while i < len(args):
            a = args[i]
            if a in ("-p", "-l", "-i", "-o", "-J", "-L", "-D", "-F") and i + 1 < len(args):
                if a == "-p":
                    port = int(args[i + 1]) if args[i + 1].isdigit() else 22
                elif a == "-l":
                    user = args[i + 1]
                i += 2
                continue
            if a.startswith("-"):
                i += 1
                continue
            rest = args[i:]
            break
        if not rest:
            return "usage: ssh [-l login_name] [-p port] destination [command]\n"
        dest, command = rest[0], " ".join(rest[1:]) or None
        if "@" in dest:
            user, dest = dest.rsplit("@", 1)
        target = self.machine.resolve(dest)
        if not target:
            if not looks_like_ip(dest):
                return f"ssh: Could not resolve hostname {dest}: Name or service not known\n"
            return f"ssh: connect to host {dest} port {port}: No route to host\n"
        if target.image.services.get(port) != "ssh":
            return f"ssh: connect to host {dest} port {port}: Connection refused\n"
        self.child = SshClient(target, user, dest, command, self.machine)
        return ""

    def ping_lines(self, host: str, count: int) -> tuple[str | None, list[str], int]:
        """The target's address, one reply line per packet, and how many came back."""
        target = self.machine.resolve(host)
        address = target.address_on(self.machine) if target else (host if looks_like_ip(host) else None)
        if address is None:
            return None, [], 0
        if not target:
            own = next((i.ip for i in self.machine.interfaces
                        if ipaddress.ip_address(address) in ipaddress.ip_interface(f"{i.ip}/{i.prefix}").network),
                       next((i.ip for i in self.machine.interfaces if i.lab), "127.0.0.1"))
            return address, [f"From {own} icmp_seq={n} Destination Host Unreachable" for n in range(1, count + 1)], 0
        ttl = 128 if target.windows else 64
        replies = [f"64 bytes from {address}: icmp_seq={n} ttl={ttl} time={random.uniform(0.2, 0.9):.3f} ms"
                   for n in range(1, count + 1)]
        return address, replies, count

    def http_get(self, url: str) -> tuple[str | None, str]:
        """(page, error) for a GET from this machine."""
        match = re.match(r"^(?:(https?)://)?([^/:]+)(?::(\d+))?(/.*)?$", url)
        if not match:
            return None, f"Could not parse {url}"
        scheme, host, port_text, _ = match.groups()
        port = int(port_text) if port_text else (443 if scheme == "https" else 80)
        target = self.machine.resolve(host)
        if not target:
            if not looks_like_ip(host):
                return None, f"Could not resolve host: {host}"
            return None, f"Failed to connect to {host} port {port} after 3001 ms: No route to host"
        page = target.web_page(port)
        if page is None:
            return None, f"Failed to connect to {host} port {port} after 0 ms: Connection refused"
        return page, ""


class Shell(BaseShell):
    """A bash-like shell on a Linux image."""

    COMMANDS = ("awk base64 bash cat cd chmod clear cp crontab cut date echo env exit export false file find grep "
                "head help history hostname id ip less logout ls mkdir more nmap ping printenv ps pwd rm seq sh sort "
                "ss ssh stat su sudo sysctl tail tar touch tr true uname uniq uptime w wc wget which whoami xargs "
                "curl").split()

    def __init__(self, machine: Machine, user: str):
        super().__init__(machine, user)
        home = machine.home(user)
        self.env = {"HOME": home, "USER": user, "LOGNAME": user, "SHELL": machine.image.shell,
                    "PATH": "/usr/local/bin:/usr/bin:/bin" + (":/usr/local/sbin:/usr/sbin:/sbin" if user == "root" else ""),
                    "LANG": "C.UTF-8", "TERM": "xterm-256color", "HOSTNAME": machine.hostname}
        # A login shell has run ~/.bashrc, so its exports are set
        for line in self.all_files().get(f"{home}/.bashrc", "").splitlines():
            found = EXPORT.match(line.strip())
            if found:
                self.env[found[1]] = unquote(found[2])
        self.errors: list[str] = []
        self.terminal = True

    def own_prompt(self) -> str:
        home = self.machine.home(self.user)
        where = "~" + self.cwd[len(home):] if self.cwd == home or self.cwd.startswith(home + "/") else self.cwd
        return f"{self.user}@{self.machine.hostname}:{where}{'#' if self.user == 'root' else '$'} "

    def has(self, tool: str) -> bool:
        return tool in self.machine.image.tools

    def err(self, text: str) -> str:
        """Writes to stderr, which a pipe or $(...) does not capture. Returns "" for the caller's stdout."""
        self.errors.append(text if text.endswith("\n") else text + "\n")
        return ""

    def run(self, line: str) -> str:
        out = []
        for raw in line.splitlines():
            loop = FOR_LOOP.match(raw.strip())
            parts = [raw] if loop else split_unquoted(raw, ";", "&&", "||")
            for part in parts:
                part = part.strip()
                if part:
                    out.append(self.for_loop(*loop.groups()) if loop else self.pipeline(part))
                if self.done or self.child:
                    return "".join(out)
        return "".join(out)

    def for_loop(self, name: str, items: str, body: str, tail: str | None = None) -> str:
        words, _ = self.expand(items)
        out = []
        for word in words[:500]:
            self.env[name] = word
            out.append(self.run(body))
        if not tail:
            return "".join(out)
        stdout, stderr = self.capture(tail, "".join(out))
        return stderr + stdout

    def pipeline(self, line: str) -> str:
        stdout, stderr = self.capture(line, terminal=True)
        return stderr + stdout

    def capture(self, line: str, stdin: str | None = None, terminal: bool = False) -> tuple[str, str]:
        """Runs a pipeline: (stdout, stderr), after any redirections. stdin feeds the first command."""
        data: str | None = stdin
        stderr = []
        stages = split_unquoted(line, "|")
        for index, stage in enumerate(stages):
            outer, self.errors = self.errors, []
            words, redirects = self.expand(stage.strip())
            # Like ls, some commands print differently to a terminal than into a pipe or a file
            self.terminal = terminal and index == len(stages) - 1 and ">" not in redirects
            if "<" in redirects:
                content, problem = self.read(redirects["<"])
                if content is None:
                    self.errors = outer
                    return "", stderr_text(stderr) + f"-bash: {problem}\n"
                data = content
            if not words:
                result = data if "<" in redirects else ""
            else:
                result = self.command(words, data if index or "<" in redirects or stdin is not None else None)
            errors, self.errors = self.errors, outer
            if redirects.get("2") == "&1":
                result = "".join(errors) + (result or "")
            elif redirects.get("2"):
                problem = self.write_redirect(redirects["2"], "".join(errors), False)
                if problem:
                    stderr.append(problem)
            else:
                stderr += errors
            if redirects.get(">") == "&2":
                stderr.append(result or "")
                result = ""
            elif ">" in redirects:
                append = redirects.get(">>") is not None
                problem = self.write_redirect(redirects[">"], result or "", append)
                if problem:
                    stderr.append(problem)
                result = ""
            data = result
            if self.done or self.child:
                break
        return data or "", stderr_text(stderr)

    def write_redirect(self, target: str, text: str, append: bool) -> str | None:
        if target == "/dev/null":
            return None
        path = self.path(target)
        if not self.can_write(path):
            return f"-bash: {target}: Permission denied\n"
        if self.is_dir(path, self.all_files()):
            return f"-bash: {target}: Is a directory\n"
        self.overlay()[path] = (self.all_files().get(path, "") if append else "") + text
        return None

    def command(self, args: list[str], stdin: str | None) -> str:
        name, rest = args[0], args[1:]
        assignment = ASSIGNMENT.match(name)
        if assignment and not rest:
            self.env[assignment[1]] = assignment[2]
            return ""
        handler = getattr(self, "cmd_" + name, None)
        tool_needed = name in ("curl", "wget", "ping", "ssh", "ip", "ss", "nmap")
        if handler is None or (tool_needed and not self.has(name)):
            return self.err(f"-bash: {name}: command not found")
        return handler(rest, stdin) or ""

    # Expansion: words as bash splits them, with $VAR, $(...), {a..b} and globs

    def expand(self, text: str) -> tuple[list[str], dict[str, str]]:
        words: list[str] = []
        redirects: dict[str, str] = {}
        pending: str | None = None  # the redirection waiting for its target word
        word, started, special = "", False, False
        i, n = 0, len(text)

        def finish():
            nonlocal word, started, special, pending
            if not started:
                return
            if pending:
                redirects[pending] = word
                if pending == ">>":
                    redirects[">"] = word
                pending = None
            elif special:
                words.extend(self.glob(w) for w in braces(word))
            else:
                words.append([word])
            word, started, special = "", False, False

        while i < n:
            c = text[i]
            if c in " \t":
                finish()
                i += 1
            elif c == "#" and not started:
                break
            elif c == "'":
                end = text.find("'", i + 1)
                end = n if end < 0 else end
                word += text[i + 1:end]
                started = True
                i = end + 1
            elif c == '"':
                i += 1
                started = True
                while i < n and text[i] != '"':
                    if text[i] == "\\" and i + 1 < n and text[i + 1] in '"\\$`':
                        word += text[i + 1]
                        i += 2
                    elif text[i] == "$":
                        value, i = self.dollar(text, i)
                        word += value
                    else:
                        word += text[i]
                        i += 1
                i += 1
            elif c == "\\":
                if i + 1 < n:
                    word += text[i + 1]
                    started = True
                i += 2
            elif c == "$":
                value, i = self.dollar(text, i)
                pieces = value.split()
                if not pieces:
                    continue
                if value[:1].isspace():
                    finish()
                word += pieces[0]
                started = True
                for piece in pieces[1:]:
                    finish()
                    word, started = piece, True
                if value[-1:].isspace():
                    finish()
            elif c in "<>" or (c == "&" and text[i:i + 2] == "&>"):
                fd = word if started and word in ("1", "2") and not pending else None
                if fd:
                    word, started = "", False
                else:
                    finish()
                op = ">>" if text[i:i + 2] == ">>" else ("&>" if c == "&" else c)
                i += len(op)
                if text[i:i + 2] in ("&1", "&2"):
                    redirects["2" if fd == "2" or op == "&>" else ">"] = text[i:i + 2]
                    i += 2
                    continue
                if op == "&>":
                    pending = ">"
                    redirects["2"] = "&1"
                elif fd == "2":
                    pending = "2"
                else:
                    pending = op
            elif c == "~" and not started and (i + 1 == n or text[i + 1] in "/ \t"):
                word += self.env.get("HOME", self.machine.home(self.user))
                started = True
                i += 1
            else:
                if c in "*?[{":
                    special = True
                word += c
                started = True
                i += 1
        finish()
        return [w for group in words for w in group], redirects

    def dollar(self, text: str, i: int) -> tuple[str, int]:
        """The value of the $ expression at text[i], and where it ends."""
        rest = text[i + 1:]
        if rest.startswith("(("):
            end = text.find("))", i + 3)
            end = len(text) if end < 0 else end
            return arithmetic(text[i + 3:end], self.variable), end + 2
        if rest.startswith("("):
            depth, j, quote = 0, i + 1, None
            while j < len(text):
                ch = text[j]
                if quote:
                    quote = None if ch == quote else quote
                elif ch in "'\"":
                    quote = ch
                elif ch == "(":
                    depth += 1
                elif ch == ")":
                    depth -= 1
                    if depth == 0:
                        break
                j += 1
            inner = text[i + 2:j]
            out = []
            for part in split_unquoted(inner, ";", "&&", "||"):
                if part.strip():
                    stdout, stderr = self.capture(part.strip())
                    out.append(stdout)
                    if stderr:
                        self.errors.append(stderr)
            return "".join(out).rstrip("\n"), j + 1
        braced = re.match(r"^\{(\w+)\}", rest)
        if braced:
            return self.variable(braced[1]), i + 1 + len(braced[0])
        plain = re.match(r"^([A-Za-z_]\w*|[?$#0-9])", rest)
        if plain:
            return self.variable(plain[1]), i + 1 + len(plain[0])
        return "$", i + 1

    def variable(self, name: str) -> str:
        if name == "RANDOM":
            return str(random.randrange(32768))
        if name == "PWD":
            return self.cwd
        if name in ("?", "#"):
            return "0"
        if name == "$":
            return "1401"
        if name == "0":
            return "-bash"
        return self.env.get(name, "")

    def glob(self, pattern: str) -> list[str]:
        """Paths matching a pattern, spelled the way the pattern was; the pattern itself if none do."""
        if not any(ch in pattern for ch in "*?["):
            return [pattern]
        absolute = pattern.startswith("/") or pattern.startswith("~")
        base = "/" if absolute else self.cwd
        parts = [p for p in self.path(pattern).split("/") if p] if absolute else [p for p in pattern.split("/") if p]
        files = self.all_files()
        found = [base]
        for part in parts:
            matches = []
            for current in found:
                if not any(ch in part for ch in "*?["):
                    candidate = posixpath.normpath(posixpath.join(current, part))
                    if candidate in files or self.is_dir(candidate, files):
                        matches.append(candidate)
                    continue
                if not self.is_dir(current, files) or not self.can_read(current):
                    continue
                for name in self.listing(current, files):
                    if (not name.startswith(".") or part.startswith(".")) and fnmatch.fnmatchcase(name, part):
                        matches.append(posixpath.join(current, name))
            found = matches
        if not found:
            return [pattern]
        if absolute:
            return sorted(found)
        return sorted(posixpath.relpath(p, self.cwd) for p in found)

    # Paths and permissions

    def path(self, target: str) -> str:
        home = self.machine.home(self.user)
        if target == "~" or target.startswith("~/"):
            target = home + target[1:]
        return posixpath.normpath(posixpath.join(self.cwd, target)) if target else self.cwd

    def can_read(self, path: str) -> bool:
        if self.user == "root":
            return True
        if path == "/etc/shadow" or path == "/root" or path.startswith("/root/"):
            return False
        if path == "/var/spool/cron" or path.startswith("/var/spool/cron/"):
            return False
        if path.startswith("/home/") and not (path + "/").startswith(f"/home/{self.user}/"):
            return False
        return True

    def can_write(self, path: str) -> bool:
        if self.user == "root":
            return True
        return path.startswith(self.machine.home(self.user) + "/") or path.startswith("/tmp/")

    def is_dir(self, path: str, files: dict[str, str]) -> bool:
        prefix = path.rstrip("/") + "/"
        return path == "/" or any(p.startswith(prefix) for p in files) or path in ("/tmp", "/home", "/root", "/etc")

    def listing(self, path: str, files: dict[str, str]) -> list[str]:
        prefix = "/" if path == "/" else path.rstrip("/") + "/"
        names = {p[len(prefix):].split("/")[0] for p in files if p.startswith(prefix)}
        if path == "/":
            names |= {"bin", "etc", "home", "root", "tmp", "usr", "var"}
        return sorted(n for n in names if n)

    def owner(self, path: str) -> str:
        return self.user if path in self.overlay() else self.machine.owner(path)

    def walk(self, start: str, files: dict[str, str]) -> list[str]:
        """Every path under start, directories included, in the order find lists them."""
        if start in files:
            return [start]
        prefix = "/" if start == "/" else start.rstrip("/") + "/"
        found = {start}
        for p in files:
            if p.startswith(prefix):
                parts = p[len(prefix):].rstrip("/").split("/")
                for k in range(1, len(parts) + 1):
                    found.add(prefix + "/".join(parts[:k]))
        return sorted(found, key=lambda p: p.split("/"))

    # Commands

    def cmd_help(self, args, stdin):
        tools = sorted(set(self.COMMANDS) - {"curl", "wget", "ping", "ssh", "ip", "ss", "nmap"}
                       | set(self.machine.image.tools))
        return ("This is a simulated machine from the Amaterasu Proxmox mock. These commands work here:\n  "
                + " ".join(tools) + "\nPipes (|), ;, &&, $VAR, $(...), globs, for loops and > or 2> redirection "
                "work too.\n")

    def cmd_whoami(self, args, stdin):
        return self.user + "\n"

    def cmd_id(self, args, stdin):
        if self.user == "root":
            return "uid=0(root) gid=0(root) groups=0(root)\n"
        users = [u for u in self.machine.accounts if u != "root"]
        uid = 1000 + (users.index(self.user) if self.user in users else 0)
        groups = f"{uid}({self.user})" + (",27(sudo)" if self.user in self.machine.image.sudoers else "")
        return f"uid={uid}({self.user}) gid={uid}({self.user}) groups={groups}\n"

    def cmd_hostname(self, args, stdin):
        if args and args[0] in ("-I", "-i"):
            return " ".join(i.ip for i in self.machine.interfaces) + " \n"
        return self.machine.hostname + "\n"

    def cmd_uname(self, args, stdin):
        k = self.machine.image.kernel
        if "-a" in args:
            return f"Linux {self.machine.hostname} {k} #1 SMP x86_64 GNU/Linux\n"
        if "-r" in args:
            return k + "\n"
        if "-n" in args:
            return self.machine.hostname + "\n"
        return "Linux\n"

    def cmd_pwd(self, args, stdin):
        return self.cwd + "\n"

    def cmd_cd(self, args, stdin):
        target = self.path(args[0] if args else "~")
        files = self.all_files()
        if not self.is_dir(target, files):
            what = "Not a directory" if target in files else "No such file or directory"
            return self.err(f"-bash: cd: {args[0]}: {what}")
        if not self.can_read(target):
            return self.err(f"-bash: cd: {args[0]}: Permission denied")
        self.cwd = target
        return ""

    def cmd_ls(self, args, stdin):
        flags = "".join(a[1:] for a in args if a.startswith("-") and not a.startswith("--"))
        targets = [a for a in args if not a.startswith("-")] or ["."]
        files = self.all_files()
        out, listed = [], []

        def order(names):
            return sorted(names, key=natural) if "v" in flags else sorted(names)

        def entry(name, full):
            return self.long_entry(name, full, files) if "l" in flags else name

        plain = [t for t in targets if self.path(t) in files]
        for t in sorted(plain, key=natural) if "v" in flags else plain:
            listed.append(entry(t, self.path(t)))
        if listed:
            out.append("\n".join(listed) if "l" in flags or "1" in flags or not self.terminal else "  ".join(listed))
        directories = [t for t in targets if t not in plain]
        for t in directories:
            path = self.path(t)
            if not self.is_dir(path, files):
                self.err(f"ls: cannot access '{t}': No such file or directory")
                continue
            if not self.can_read(path):
                self.err(f"ls: cannot open directory '{t}': Permission denied")
                continue
            names = [n for n in self.listing(path, files) if ("a" in flags or "A" in flags) or not n.startswith(".")]
            names = order(names)
            if "a" in flags:
                names = [".", "..", *names]
            if len(targets) > 1:
                out.append(("\n" if out else "") + f"{t}:")
            if "l" in flags:
                out.append(f"total {len(names) * 4}")
                out += [self.long_entry(n, posixpath.normpath(posixpath.join(path, n)), files) for n in names]
            elif names:
                out.append("\n".join(names) if "1" in flags or not self.terminal else "  ".join(names))
        return "\n".join(out) + "\n" if out else ""

    def long_entry(self, name: str, full: str, files: dict[str, str]) -> str:
        directory = full not in files
        owner = self.owner(full)
        mode = "drwxr-xr-x" if directory else "-rw-r--r--"
        if directory and full == self.machine.home(owner):
            mode = "drwx------"
        size = 4096 if directory else nbytes(files[full])
        return f"{mode} 1 {owner} {owner} {size:>5} Nov 16 09:00 {name}"

    def read(self, target: str) -> tuple[str | None, str]:
        path = self.path(target)
        files = self.all_files()
        if not self.can_read(path):
            return None, f"{target}: Permission denied"
        if path not in files:
            if self.is_dir(path, files):
                return None, f"{target}: Is a directory"
            return None, f"{target}: No such file or directory"
        return files[path], ""

    def cmd_cat(self, args, stdin):
        names = [a for a in args if not a.startswith("-") or a == "-"]
        if not names:
            return stdin or ""
        out = []
        for a in names:
            if a == "-":
                out.append(stdin or "")
                continue
            content, problem = self.read(a)
            out.append(content if content is not None else self.err(f"cat: {problem}"))
        return "".join(out)

    cmd_less = cmd_cat
    cmd_more = cmd_cat

    def inputs(self, name: str, files: list[str], stdin: str | None) -> str | None:
        """The text of the named files, or stdin without any; None (after an error) if one can't be read."""
        if not files:
            return stdin or ""
        texts = []
        for f in files:
            if f == "-":
                texts.append(stdin or "")
                continue
            content, problem = self.read(f)
            if content is None:
                self.err(f"{name}: {problem}")
                return None
            texts.append(content)
        return "".join(texts)

    def head_tail(self, name, args, stdin, pick):
        count, files, i, chars = 10, [], 0, None
        while i < len(args):
            a = args[i]
            if a == "-c" and i + 1 < len(args) and args[i + 1].isdigit():
                chars = int(args[i + 1])
                i += 2
                continue
            if a == "-n" and i + 1 < len(args):
                count = int(args[i + 1].lstrip("+-") or 10) if args[i + 1].lstrip("+-").isdigit() else 10
                i += 2
                continue
            if re.match(r"^-n?\d+$", a):
                count = int(a.lstrip("-n"))
            elif not a.startswith("-") or a == "-":
                files.append(a)
            i += 1
        text = self.inputs(name, files, stdin)
        if text is None:
            return ""
        if chars is not None:
            return text[:chars] if name == "head" else text[-chars:]
        return "".join(x + "\n" for x in pick(text.splitlines(), count))

    def cmd_head(self, args, stdin):
        return self.head_tail("head", args, stdin, lambda lines, n: lines[:n])

    def cmd_tail(self, args, stdin):
        return self.head_tail("tail", args, stdin, lambda lines, n: lines[-n:] if n else [])

    def cmd_wc(self, args, stdin):
        flags = "".join(a[1:] for a in args if a.startswith("-") and a != "-") or "lwc"
        files = [a for a in args if not a.startswith("-") or a == "-"]
        rows = []
        for name in files or [None]:
            text = self.inputs("wc", [name] if name else [], stdin)
            if text is None:
                continue
            counts = {"l": text.count("\n"), "w": len(text.split()), "c": nbytes(text), "m": len(text)}
            values = [counts[k] for k in "lwmc" if k in flags]
            rows.append((values, name))
        if len(rows) > 1:
            rows.append(([sum(r[0][k] for r in rows) for k in range(len(rows[0][0]))], "total"))
        out = []
        for values, name in rows:
            if len(values) == 1 and name is None:
                out.append(str(values[0]))
            else:
                width = 7 if name is None else max(len(str(v)) for r in rows for v in r[0])
                out.append(" ".join(f"{v:>{width}}" for v in values) + (f" {name}" if name else ""))
        return "\n".join(out) + "\n" if out else ""

    def cmd_grep(self, args, stdin):
        flags, rest = "", []
        for a in args:
            if a.startswith("--"):
                flags += {"--only-matching": "o", "--count": "c", "--recursive": "r", "--ignore-case": "i",
                          "--invert-match": "v", "--line-number": "n", "--files-with-matches": "l"}.get(a, "")
            elif a.startswith("-") and len(a) > 1 and not rest:
                flags += a[1:]
            else:
                rest.append(a)
        if not rest:
            return self.err("Usage: grep [OPTION]... PATTERNS [FILE]...")
        pattern, targets = rest[0], rest[1:]
        source = re.escape(pattern) if "F" in flags else pattern
        if "E" not in flags and "F" not in flags:
            # Basic regular expressions: \| \( \) \+ \? are the operators, the bare characters are literal
            source = re.sub(r"\\([|()+?{}])|([|()+?])", lambda m: m[1] or "\\" + m[2], source)
        try:
            regex = re.compile(source, re.I if "i" in flags else 0)
        except re.error:
            regex = re.compile(re.escape(pattern), re.I if "i" in flags else 0)
        files = self.all_files()
        sources: list[tuple[str, str | None]] = []
        if not targets:
            sources.append(("(standard input)", stdin or ""))
        for t in targets:
            path = self.path(t)
            if "r" in flags.lower() and self.is_dir(path, files) and path not in files:
                if not self.can_read(path):
                    self.err(f"grep: {t}: Permission denied")
                    continue
                for p in self.walk(path, files):
                    if p in files and not p.endswith("/"):
                        if self.can_read(p):
                            shown = p if t.startswith("/") else posixpath.relpath(p, self.cwd)
                            sources.append((shown, files[p]))
                        elif not p.startswith("/var/spool/cron/"):
                            self.err(f"grep: {p}: Permission denied")
                continue
            content, problem = self.read(t)
            if content is None:
                self.err(f"grep: {problem}")
                continue
            sources.append((t, content))
        many = len(sources) > 1 or "r" in flags.lower()
        out = []
        for name, content in sources:
            if is_binary(content):
                if regex.search(content) and "v" not in flags:
                    out.append(f"grep: {name}: binary file matches")
                continue
            hits = 0
            for number, line in enumerate(content.splitlines(), 1):
                if bool(regex.search(line)) == ("v" in flags):
                    continue
                hits += 1
                if "c" in flags or "l" in flags:
                    continue
                prefix = (f"{name}:" if many and "h" not in flags else "") + (f"{number}:" if "n" in flags else "")
                if "o" in flags and "v" not in flags:
                    out += [prefix + m[0] for m in regex.finditer(line) if m[0]]
                else:
                    out.append(prefix + line)
            if "l" in flags and hits:
                out.append(name)
            elif "c" in flags:
                out.append(f"{name}:{hits}" if many else str(hits))
        return "\n".join(out) + "\n" if out else ""

    def cmd_echo(self, args, stdin):
        newline, escapes = True, False
        while args and args[0] in ("-n", "-e", "-ne", "-en", "-E"):
            newline = newline and "n" not in args[0]
            escapes = escapes or "e" in args[0]
            args = args[1:]
        text = " ".join(args)
        if escapes:
            text = text.replace("\\n", "\n").replace("\\t", "\t")
        return text + ("\n" if newline else "")

    def cmd_touch(self, args, stdin):
        for a in args:
            path = self.path(a)
            if not self.can_write(path):
                return self.err(f"touch: cannot touch '{a}': Permission denied")
            self.overlay().setdefault(path, self.all_files().get(path, ""))
        return ""

    def cmd_rm(self, args, stdin):
        recursive = any(a.startswith("-") and ("r" in a or "R" in a) for a in args)
        files = self.all_files()
        for a in (x for x in args if not x.startswith("-")):
            path = self.path(a)
            if path not in files:
                if recursive and self.is_dir(path, files):
                    if not self.can_write(path + "/"):
                        return self.err(f"rm: cannot remove '{a}': Permission denied")
                    for p in [p for p in files if p.startswith(path + "/")]:
                        self.overlay()[p] = None
                    continue
                if self.is_dir(path, files):
                    return self.err(f"rm: cannot remove '{a}': Is a directory")
                return self.err(f"rm: cannot remove '{a}': No such file or directory")
            if not self.can_write(path):
                return self.err(f"rm: cannot remove '{a}': Permission denied")
            self.overlay()[path] = None
        return ""

    def cmd_clear(self, args, stdin):
        return CLEAR

    def cmd_exit(self, args, stdin):
        self.done = True
        return "logout\n"

    cmd_logout = cmd_exit

    def cmd_history(self, args, stdin):
        return "".join(f"{n:>5}  {line}\n" for n, line in enumerate(self.history, 1))

    def cmd_date(self, args, stdin):
        return datetime.now(timezone.utc).strftime("%a %b %d %H:%M:%S UTC %Y") + "\n"

    def cmd_uptime(self, args, stdin):
        minutes = self.machine.uptime // 60
        span = f"{minutes // 60}:{minutes % 60:02d}" if minutes >= 60 else f"{minutes} min"
        return f" {datetime.now().strftime('%H:%M:%S')} up {span},  1 user,  load average: 0.00, 0.01, 0.00\n"

    def cmd_w(self, args, stdin):
        return self.cmd_uptime(args, stdin) + f"USER     TTY      FROM             LOGIN@   IDLE\n{self.user:<8} pts/0    -                09:00    0.00s\n"

    def cmd_ps(self, args, stdin):
        rows = ["    PID TTY          TIME CMD", "      1 ?        00:00:01 systemd"]
        if 22 in self.machine.image.services:
            rows.append("    612 ?        00:00:00 sshd")
        if 80 in self.machine.image.services:
            rows.append("    655 ?        00:00:00 nginx" if self.machine.image.key != "alpine" else "    655 ?        00:00:00 httpd")
        rows += ["   1401 pts/0    00:00:00 bash", "   1422 pts/0    00:00:00 ps"]
        return "\n".join(rows) + "\n"

    def cmd_which(self, args, stdin):
        out = []
        for a in args:
            if a in self.COMMANDS and (a not in ("curl", "wget", "ping", "ssh", "ip", "ss", "nmap") or self.has(a)):
                out.append(f"/usr/bin/{a}")
        return "\n".join(out) + "\n" if out else ""

    def cmd_sysctl(self, args, stdin):
        value = "0" if self.machine.is_bastion else "1"
        if any("ip_forward" in a for a in args):
            if any("=" in a for a in args) and self.user != "root":
                return "sysctl: permission denied on key \"net.ipv4.ip_forward\"\n"
            return f"net.ipv4.ip_forward = {value}\n"
        return "usage: sysctl [options] [variable[=value] ...]\n"

    def cmd_sudo(self, args, stdin):
        if self.user != "root" and self.user not in self.machine.image.sudoers:
            return f"{self.user} is not in the sudoers file.  This incident will be reported.\n"
        if not args:
            return "usage: sudo -h | -K | -k | -V\n"
        if args[0] in ("-i", "-s", "su", "bash", "-iu"):
            self.child = Shell(self.machine, "root")
            return ""
        return Shell(self.machine, "root").run(shlex.join(args))

    def cmd_su(self, args, stdin):
        if self.user == "root":
            target = next((a for a in args if not a.startswith("-")), "root")
            if target not in self.machine.accounts and target != "root":
                return f"su: user {target} does not exist\n"
            self.child = Shell(self.machine, target)
            return ""
        return "Password: \nsu: Authentication failure\n"

    def cmd_ssh(self, args, stdin):
        return self.ssh(args)

    def cmd_ip(self, args, stdin):
        what = args[0] if args else ""
        if what in ("a", "addr", "address"):
            rows = ["1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 qdisc noqueue state UNKNOWN group default qlen 1000",
                    "    link/loopback 00:00:00:00:00:00 brd 00:00:00:00:00:00",
                    "    inet 127.0.0.1/8 scope host lo"]
            for n, i in enumerate(self.machine.interfaces, 2):
                net = ipaddress.ip_interface(f"{i.ip}/{i.prefix}").network
                rows += [f"{n}: {i.name}: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc fq_codel state UP group default qlen 1000",
                         f"    link/ether {i.mac} brd ff:ff:ff:ff:ff:ff",
                         f"    inet {i.ip}/{i.prefix} brd {net.broadcast_address} scope global {i.name}"]
            return "\n".join(rows) + "\n"
        if what in ("r", "route"):
            rows = []
            for i in self.machine.interfaces:
                net = ipaddress.ip_interface(f"{i.ip}/{i.prefix}").network
                if not i.lab and not rows:
                    rows.append(f"default via {net.network_address + 1} dev {i.name} proto dhcp src {i.ip} metric 100")
                rows.append(f"{net} dev {i.name} proto kernel scope link src {i.ip}")
            return "\n".join(rows) + "\n"
        return "Usage: ip [ OPTIONS ] OBJECT { COMMAND | help }\n       where  OBJECT := { address | route }\n"

    def cmd_ss(self, args, stdin):
        rows = ["State  Recv-Q Send-Q Local Address:Port Peer Address:Port Process"]
        for port in sorted(self.machine.image.services):
            rows.append(f"LISTEN 0      128          0.0.0.0:{port:<5}      0.0.0.0:*")
        return "\n".join(rows) + "\n"

    def cmd_ping(self, args, stdin):
        count, host, i = 4, None, 0
        while i < len(args):
            if args[i] == "-c" and i + 1 < len(args):
                count = max(1, min(int(args[i + 1]) if args[i + 1].isdigit() else 4, 20))
                i += 2
                continue
            if not args[i].startswith("-"):
                host = args[i]
            i += 1
        if not host:
            return "ping: usage error: Destination address required\n"
        address, replies, received = self.ping_lines(host, count)
        if address is None:
            return f"ping: {host}: Name or service not known\n"
        loss = 100 - received * 100 // count
        out = [f"PING {host} ({address}) 56(84) bytes of data.", *replies, "",
               f"--- {host} ping statistics ---",
               f"{count} packets transmitted, {received} received, {loss}% packet loss, time {count * 1000 - 1000}ms"]
        if received:
            out.append("rtt min/avg/max/mdev = 0.214/0.402/0.887/0.120 ms")
        return "\n".join(out) + "\n"

    def cmd_curl(self, args, stdin):
        urls = [a for a in args if not a.startswith("-")]
        if not urls:
            return "curl: try 'curl --help' or 'curl --manual' for more information\n"
        page, error = self.http_get(urls[0])
        if page is None:
            code = 6 if error.startswith("Could not resolve") else 7
            return f"curl: ({code}) {error}\n"
        if "-I" in args:
            return "HTTP/1.1 200 OK\nServer: nginx\nContent-Type: text/html\n\n"
        return page

    def cmd_wget(self, args, stdin):
        urls = [a for a in args if not a.startswith("-") and a != "-"]
        if not urls:
            return "wget: missing URL\n"
        page, error = self.http_get(urls[0])
        if page is None:
            return f"wget: unable to connect: {error}\n"
        if "-O" in args and args[args.index("-O") + 1:args.index("-O") + 2] == ["-"]:
            return page
        name = urls[0].rstrip("/").split("/")[-1] if urls[0].count("/") > 2 else "index.html"
        path = self.path(name)
        if not self.can_write(path):
            return f"wget: {name}: Permission denied\n"
        self.overlay()[path] = page
        return f"Connecting to {urls[0]}... connected.\nHTTP request sent, awaiting response... 200 OK\n'{name}' saved [{len(page)}]\n"

    def cmd_nmap(self, args, stdin):
        targets = [a for a in args if not a.startswith("-") and not re.match(r"^\d+(,\d+)*$", a)]
        if not targets:
            return "Nmap 7.93 ( https://nmap.org )\nUsage: nmap [Scan Type(s)] [Options] {target specification}\n"
        ping_only = "-sn" in args
        started = time.time()
        hosts = []
        try:
            network = ipaddress.ip_network(targets[0], strict=False)
        except ValueError:
            target = self.machine.resolve(targets[0])
            if not target:
                return f"Failed to resolve \"{targets[0]}\".\nNmap done: 0 IP addresses (0 hosts up) scanned\n"
            hosts.append((target.address_on(self.machine), target))
            network = None
        if network is not None:
            seen = set()
            for other, iface in self.machine.neighbours():
                if ipaddress.ip_address(iface.ip) in network and iface.ip not in seen:
                    seen.add(iface.ip)
                    hosts.append((iface.ip, other))
        out = [f"Starting Nmap 7.93 ( https://nmap.org ) at {datetime.now().strftime('%Y-%m-%d %H:%M %Z').strip()}"]
        for ip, host in sorted(hosts, key=lambda h: ipaddress.ip_address(h[0])):
            out.append(f"Nmap scan report for {ip}")
            out.append("Host is up (0.00031s latency).")
            if not ping_only:
                out.append("PORT     STATE SERVICE")
                for port, service in sorted(host.image.services.items()):
                    out.append(f"{f'{port}/tcp':<8} open  {service}")
            out.append("")
        total = network.num_addresses if network is not None else 1
        out.append(f"Nmap done: {total} IP address{'es' if total != 1 else ''} ({len(hosts)} host"
                   f"{'s' if len(hosts) != 1 else ''} up) scanned in {time.time() - started + 1.2:.2f} seconds")
        return "\n".join(out) + "\n"

    # Finding and reading files

    def cmd_find(self, args, stdin):
        files = self.all_files()
        starts = []
        while args and not args[0].startswith("-") and args[0] not in ("!", "(", ")"):
            starts.append(args.pop(0))
        tests, action, i = [], None, 0
        while i < len(args):
            a = args[i]
            if a in ("!", "-not"):
                tests.append(("not", None))
                i += 1
            elif a in ("-name", "-iname", "-type", "-user", "-size", "-maxdepth", "-mindepth", "-path") \
                    and i + 1 < len(args):
                tests.append((a, args[i + 1]))
                i += 2
            elif a in ("-exec", "-execdir"):
                end = next((k for k in range(i + 1, len(args)) if args[k] in (";", "+")), len(args))
                action = args[i + 1:end]
                if end == len(args):
                    return self.err("find: missing argument to `-exec'")
                i = end + 1
            elif a in ("-print", "-type", "-ls", "-o", "(", ")", "-a"):
                i += 1
            else:
                return self.err(f"find: unknown predicate `{a}'")
        users = self.machine.users
        for kind, value in tests:
            if kind == "-user" and value not in users and not value.isdigit():
                return self.err(f"find: '{value}' is not the name of a known user")
        maxdepth = next((int(v) for k, v in tests if k == "-maxdepth" and v.isdigit()), None)
        mindepth = next((int(v) for k, v in tests if k == "-mindepth" and v.isdigit()), 0)
        found = []
        for start in starts or ["."]:
            root = self.path(start)
            if root not in files and not self.is_dir(root, files):
                self.err(f"find: '{start}': No such file or directory")
                continue
            blocked: list[str] = []
            for p in self.walk(root, files):
                if any(p == b or p.startswith(b.rstrip("/") + "/") for b in blocked):
                    continue
                depth = 0 if p == root else p[len(root.rstrip("/")):].count("/")
                shown = start.rstrip("/") + p[len(root.rstrip("/")):] if p != root else start
                if shown.startswith("//"):
                    shown = shown[1:]
                directory = p not in files
                if directory and not self.can_read(p):
                    blocked.append(p)
                    if self.matches(p, shown, directory, tests, files) and depth >= mindepth:
                        found.append(shown)
                    self.err(f"find: '{shown}': Permission denied")
                    continue
                if maxdepth is not None and depth > maxdepth:
                    continue
                if depth >= mindepth and self.matches(p, shown, directory, tests, files):
                    found.append(shown)
        if action:
            out = []
            for item in found:
                words = [item if w == "{}" else w for w in action]
                stdout, stderr = self.capture(shlex.join(words))
                out.append(stdout)
                if stderr:
                    self.errors.append(stderr)
            return "".join(out)
        return "".join(f + "\n" for f in found)

    def matches(self, path, shown, directory, tests, files) -> bool:
        negate = False
        for kind, value in tests:
            if kind == "not":
                negate = True
                continue
            name = posixpath.basename(path) or "/"
            if kind == "-name":
                ok = fnmatch.fnmatchcase(name, value)
            elif kind == "-iname":
                ok = fnmatch.fnmatchcase(name.lower(), value.lower())
            elif kind == "-path":
                ok = fnmatch.fnmatchcase(shown, value)
            elif kind == "-type":
                ok = (value == "d") == directory and value in ("f", "d")
            elif kind == "-user":
                ok = self.owner(path) == value
            elif kind == "-size":
                ok = not directory and size_matches(nbytes(files[path]), value)
            else:
                continue
            if ok == negate:
                return False
            negate = False
        return True

    def cmd_file(self, args, stdin):
        files = self.all_files()
        out = []
        for a in (x for x in args if not x.startswith("-")):
            path = self.path(a)
            if path not in files:
                kind = "directory" if self.is_dir(path, files) else f"cannot open `{a}' (No such file or directory)"
            elif not self.can_read(path):
                kind = f"cannot open `{a}' (Permission denied)"
            else:
                kind = describe(files[path])
            out.append(f"{a}: {kind}")
        return "\n".join(out) + "\n" if out else self.err("Usage: file [-bcdEhikLlNnprsSvzZ0] [file ...]")

    def cmd_stat(self, args, stdin):
        files = self.all_files()
        out = []
        for a in (x for x in args if not x.startswith("-")):
            path = self.path(a)
            if path not in files and not self.is_dir(path, files):
                self.err(f"stat: cannot statx '{a}': No such file or directory")
                continue
            directory = path not in files
            size = 4096 if directory else nbytes(files[path])
            owner = self.owner(path)
            uid = 0 if owner == "root" else self.uid(owner)
            mode = "0755/drwxr-xr-x" if directory else "0644/-rw-r--r--"
            out += [f"  File: {a}",
                    f"  Size: {size:<10}\tBlocks: {-(-size // 4096) * 8:<10} IO Block: 4096   "
                    f"{'directory' if directory else 'regular file'}",
                    f"Access: ({mode})  Uid: ({uid:>5}/{owner:>8})   Gid: ({uid:>5}/{owner:>8})",
                    "Modify: 2026-11-16 09:00:00.000000000 +0000"]
        return "\n".join(out) + "\n" if out else ""

    def uid(self, user: str) -> int:
        users = [u for u in self.machine.accounts if u != "root"]
        if user in users:
            return 1000 + users.index(user)
        system = list(self.machine.image.system_users)
        return 998 - system.index(user) if user in system else 65534

    def cmd_base64(self, args, stdin):
        decode = any(a in ("-d", "--decode", "-di", "-id") for a in args)
        names = [a for a in args if not a.startswith("-")]
        text = self.inputs("base64", names, stdin)
        if text is None:
            return ""
        if decode:
            try:
                raw = base64.b64decode("".join(text.split()), validate=True)
            except (ValueError, base64.binascii.Error):
                return self.err("base64: invalid input")
            return from_bytes(raw)
        encoded = base64.b64encode(to_bytes(text)).decode()
        return "".join(encoded[i:i + 76] + "\n" for i in range(0, len(encoded), 76))

    def cmd_tar(self, args, stdin):
        opts, words, archive, directory, i = "", [], None, None, 0
        if args and not args[0].startswith("-"):
            args = ["-" + args[0], *args[1:]]
        while i < len(args):
            a = args[i]
            if a in ("--list", "--extract", "--to-stdout", "--gzip", "--verbose"):
                opts += {"--list": "t", "--extract": "x", "--to-stdout": "O", "--gzip": "z", "--verbose": "v"}[a]
            elif a.startswith("--file="):
                archive = a[7:]
            elif a.startswith("--directory="):
                directory = a[12:]
            elif a == "-C" and i + 1 < len(args):
                directory = args[i + 1]
                i += 1
            elif a.startswith("-") and len(a) > 1:
                for k, ch in enumerate(a[1:]):
                    if ch == "f":
                        archive = a[k + 2:] or (args[i + 1] if i + 1 < len(args) else None)
                        if not a[k + 2:]:
                            i += 1
                        break
                    if ch == "C" and i + 1 < len(args):
                        directory = args[i + 1]
                        i += 1
                        continue
                    opts += ch
            else:
                words.append(a)
            i += 1
        if "c" in opts or "r" in opts or "u" in opts:
            return self.err("tar: creating archives is not simulated here; only -t and -x work")
        if "t" not in opts and "x" not in opts:
            return self.err("tar: You must specify one of the '-Acdtrux', '--delete' or '--test-label' options")
        if not archive:
            return self.err("tar: Refusing to read archive contents from terminal (missing -f option?)")
        content, problem = self.read(archive)
        if content is None:
            return self.err(f"tar: {problem}\ntar: Error is not recoverable: exiting now")
        try:
            members = untar(content)
        except (tarfile.TarError, OSError, EOFError, UnicodeEncodeError):
            return self.err("tar: This does not look like a tar archive\n"
                            "tar: Exiting with failure status due to previous errors")
        chosen = [m for m in members if not words or any(m[0] == w or m[0].startswith(w.rstrip("/") + "/")
                                                          for w in words)]
        for w in words:
            if not any(m[0] == w or m[0].startswith(w.rstrip("/") + "/") for m in members):
                self.err(f"tar: {w}: Not found in archive")
        if "t" in opts:
            if "v" in opts:
                return "".join(f"-rw-r--r-- root/root {len(body):>9} 2026-02-25 06:13 {name}\n" for name, body in chosen)
            return "".join(name + "\n" for name, _ in chosen)
        if "O" in opts:
            return "".join(from_bytes(body) for _, body in chosen)
        target = self.path(directory or ".")
        out = []
        for name, body in chosen:
            path = posixpath.normpath(posixpath.join(target, name))
            if not self.can_write(path):
                self.err(f"tar: {name}: Cannot open: Permission denied")
                continue
            self.overlay()[path] = from_bytes(body)
            if "v" in opts:
                out.append(name + "\n")
        return "".join(out)

    # Environment and scheduling

    def cmd_env(self, args, stdin):
        return "".join(f"{k}={v}\n" for k, v in {**self.env, "PWD": self.cwd}.items())

    def cmd_printenv(self, args, stdin):
        if not args:
            return self.cmd_env(args, stdin)
        return "".join(self.variable(a) + "\n" for a in args if a in self.env or a == "PWD")

    def cmd_export(self, args, stdin):
        for a in args:
            found = ASSIGNMENT.match(a)
            if found:
                self.env[found[1]] = found[2]
        if not args or args == ["-p"]:
            return "".join(f'declare -x {k}="{v}"\n' for k, v in self.env.items())
        return ""

    def cmd_crontab(self, args, stdin):
        user = self.user
        if "-u" in args:
            index = args.index("-u")
            wanted = args[index + 1] if index + 1 < len(args) else ""
            if wanted != self.user and self.user != "root":
                return self.err("crontab: must be privileged to use -u")
            user = wanted
        if "-l" not in args:
            return self.err("crontab: crontabs are read-only on this simulated machine; use crontab -l")
        table = self.all_files().get(f"/var/spool/cron/crontabs/{user}")
        return table if table is not None else self.err(f"no crontab for {user}")

    # Text tools

    def cmd_sort(self, args, stdin):
        flags, key, sep, names, i = "", None, None, [], 0
        while i < len(args):
            a = args[i]
            if a in ("-k", "-t") and i + 1 < len(args):
                key, sep = (args[i + 1], sep) if a == "-k" else (key, args[i + 1])
                i += 2
                continue
            if a.startswith("-k") and len(a) > 2:
                key = a[2:]
            elif a.startswith("-t") and len(a) > 2:
                sep = a[2:]
            elif a.startswith("-") and len(a) > 1:
                flags += a[1:]
            else:
                names.append(a)
            i += 1
        text = self.inputs("sort", names, stdin)
        if text is None:
            return ""
        lines = text.splitlines()
        field = int(re.match(r"\d+", key)[0]) if key and re.match(r"\d+", key) else None

        def pick(line):
            if field is None:
                return line
            parts = line.split(sep) if sep else line.split()
            return parts[field - 1] if len(parts) >= field else ""

        def order(line):
            value = pick(line)
            if "n" in flags or (key and "n" in key):
                found = re.match(r"^\s*(-?\d+(\.\d+)?)", value)
                return (0, float(found[1]) if found else 0.0, line)
            if "V" in flags:
                return (0, natural(value), line)
            return (0, value.lower() if "f" in flags else value, line)

        lines.sort(key=order, reverse="r" in flags)
        if "u" in flags:
            seen, unique = set(), []
            for line in lines:
                if pick(line) not in seen:
                    seen.add(pick(line))
                    unique.append(line)
            lines = unique
        return "".join(x + "\n" for x in lines)

    def cmd_uniq(self, args, stdin):
        flags = "".join(a[1:] for a in args if a.startswith("-") and len(a) > 1)
        names = [a for a in args if not a.startswith("-") or a == "-"]
        text = self.inputs("uniq", names[:1], stdin)
        if text is None:
            return ""
        runs: list[list] = []
        for line in text.splitlines():
            if runs and runs[-1][0] == line:
                runs[-1][1] += 1
            else:
                runs.append([line, 1])
        if "d" in flags:
            runs = [r for r in runs if r[1] > 1]
        if "u" in flags:
            runs = [r for r in runs if r[1] == 1]
        return "".join((f"{n:>7} {line}" if "c" in flags else line) + "\n" for line, n in runs)

    def cmd_tr(self, args, stdin):
        flags = "".join(a[1:] for a in args if re.match(r"^-[dsc]+$", a))
        sets = [expand_set(a) for a in args if not re.match(r"^-[dsc]+$", a)]
        text = stdin or ""
        if not sets:
            return self.err("tr: missing operand")
        if "d" in flags:
            text = "".join(ch for ch in text if ch not in sets[0])
        elif len(sets) > 1:
            target = sets[1] + sets[1][-1:] * max(0, len(sets[0]) - len(sets[1]))
            text = text.translate(str.maketrans(sets[0], target[:len(sets[0])]))
        if "s" in flags:
            squeeze = sets[-1]
            text = re.sub("([" + re.escape(squeeze) + "])\\1+", r"\1", text) if squeeze else text
        return text

    def cmd_cut(self, args, stdin):
        delimiter, fields, chars, names, i = "\t", None, None, [], 0
        while i < len(args):
            a = args[i]
            if a in ("-d", "-f", "-c") and i + 1 < len(args):
                value = args[i + 1]
                i += 2
            elif re.match(r"^-[dfc].", a):
                a, value = a[:2], a[2:]
                i += 1
            else:
                names.append(a)
                i += 1
                continue
            if a == "-d":
                delimiter = value
            elif a == "-f":
                fields = value
            else:
                chars = value
        if fields is None and chars is None:
            return self.err("cut: you must specify a list of bytes, characters, or fields")
        text = self.inputs("cut", names, stdin)
        if text is None:
            return ""
        out = []
        for line in text.splitlines():
            if chars is not None:
                picked = pick_ranges(list(line), chars)
                out.append("".join(picked))
            elif delimiter not in line:
                out.append(line)
            else:
                out.append(delimiter.join(pick_ranges(line.split(delimiter), fields)))
        return "".join(x + "\n" for x in out)

    def cmd_awk(self, args, stdin):
        sep, program, names, i = None, None, [], 0
        while i < len(args):
            a = args[i]
            if a == "-F" and i + 1 < len(args):
                sep = args[i + 1]
                i += 2
                continue
            if a.startswith("-F"):
                sep = a[2:]
            elif program is None:
                program = a
            else:
                names.append(a)
            i += 1
        rule = AWK.match(program or "")
        if not rule:
            return self.err("awk: this simulated awk runs programs like '{print $1}', '/pattern/ {print $2, $3}' "
                            "and 'END {print NR}'")
        when, pattern, action = rule.groups()
        text = self.inputs("awk", names, stdin)
        if text is None:
            return ""
        out = []
        lines = text.splitlines()
        for number, line in enumerate(lines, 1):
            if when:
                continue
            if pattern and not re.search(pattern, line):
                continue
            out.append(awk_print(action, line, number, sep))
        if when == "END":
            out.append(awk_print(action, lines[-1] if lines else "", len(lines), sep))
        return "".join(x + "\n" for x in out)

    def cmd_seq(self, args, stdin):
        numbers = [int(a) for a in args if re.match(r"^-?\d+$", a)]
        if not numbers:
            return self.err("seq: missing operand")
        first, step, last = (1, 1, numbers[0]) if len(numbers) == 1 else (
            (numbers[0], 1, numbers[1]) if len(numbers) == 2 else tuple(numbers[:3]))
        if step == 0:
            return self.err("seq: invalid Zero increment value: '0'")
        return "".join(f"{n}\n" for n in range(first, last + (1 if step > 0 else -1), step)[:100000])

    def cmd_xargs(self, args, stdin):
        while args and args[0].startswith("-"):
            args = args[2:] if args[0] in ("-n", "-I", "-d") else args[1:]
        words = (stdin or "").split()
        command = args or ["echo"]
        if not words:
            return ""
        stdout, stderr = self.capture(shlex.join([*command, *words]))
        if stderr:
            self.errors.append(stderr)
        return stdout

    def cmd_mkdir(self, args, stdin):
        parents = any(a.startswith("-") and "p" in a for a in args)
        files = self.all_files()
        for a in (x for x in args if not x.startswith("-")):
            path = self.path(a)
            if path in files or self.is_dir(path, files):
                if not parents:
                    self.err(f"mkdir: cannot create directory '{a}': File exists")
                continue
            if not self.can_write(path):
                self.err(f"mkdir: cannot create directory '{a}': Permission denied")
                continue
            self.overlay()[path + "/"] = ""
        return ""

    def cmd_cp(self, args, stdin):
        recursive = any(a.startswith("-") and set(a[1:]) & set("raR") for a in args)
        paths = [a for a in args if not a.startswith("-")]
        if len(paths) < 2:
            return self.err("cp: missing destination file operand")
        files = self.all_files()
        *sources, dest = paths
        target = self.path(dest)
        into = self.is_dir(target, files) and target not in files
        for source in sources:
            path = self.path(source)
            if not self.can_read(path):
                self.err(f"cp: cannot open '{source}' for reading: Permission denied")
                continue
            where = posixpath.join(target, posixpath.basename(path)) if into else target
            if path in files:
                copies = {where: files[path]}
            elif self.is_dir(path, files):
                if not recursive:
                    self.err(f"cp: -r not specified; omitting directory '{source}'")
                    continue
                copies = {where + p[len(path):]: c for p, c in files.items() if p.startswith(path + "/")}
                copies[where + "/"] = ""
            else:
                self.err(f"cp: cannot stat '{source}': No such file or directory")
                continue
            if not self.can_write(where):
                self.err(f"cp: cannot create regular file '{dest}': Permission denied")
                continue
            self.overlay().update(copies)
        return ""

    def cmd_chmod(self, args, stdin):
        for a in [x for x in args if not x.startswith("-")][1:]:
            path = self.path(a)
            if not self.can_write(path) and not self.can_write(path + "/"):
                self.err(f"chmod: changing permissions of '{a}': Operation not permitted")
        return ""

    def cmd_true(self, args, stdin):
        return ""

    cmd_false = cmd_true

    def cmd_bash(self, args, stdin):
        flags = "".join(a[1:] for a in args if a.startswith("-"))
        script = next((a for a in args if not a.startswith("-")), None)
        if "c" in flags and script:
            stdout, stderr = self.capture(script) if ";" not in script else (self.run(script), "")
            if stderr:
                self.errors.append(stderr)
            return stdout
        return self.err("bash: nested shells are not simulated here; you are already in one")

    cmd_sh = cmd_bash


class Cmd(BaseShell):
    """cmd.exe on the Windows image."""

    def own_prompt(self) -> str:
        return self.cwd.replace("/", "\\") + ">"

    def winpath(self, target: str) -> str:
        target = target.replace("\\", "/")
        if target.startswith("/"):
            target = self.cwd[:2] + target
        if re.match(r"^[A-Za-z]:", target):
            path = target
        else:
            path = posixpath.join(self.cwd, target)
        drive, rest = path[:2].upper(), path[2:] or "/"
        rest = posixpath.normpath(rest)
        return drive + (rest if rest != "." else "/")

    def find(self, path: str, files: dict[str, str]) -> str | None:
        lower = path.lower()
        return next((p for p in files if p.lower() == lower), None)

    def run(self, line: str) -> str:
        try:
            args = shlex.split(line, posix=False)
        except ValueError:
            args = line.split()
        name, rest = args[0].lower(), args[1:]
        files = self.all_files()
        if name in ("exit", "logout"):
            self.done = True
            return ""
        if name == "help":
            return ("This is a simulated Windows machine from the Amaterasu Proxmox mock. These commands work here:\n"
                    "  cd cls curl dir echo exit hostname ipconfig net ping ssh systeminfo type ver whoami\n")
        if name == "whoami":
            return f"{self.machine.hostname.lower()}\\{self.user.lower()}\n"
        if name == "hostname":
            return self.machine.hostname + "\n"
        if name == "ver":
            return "\nMicrosoft Windows [Version 10.0.20348.2849]\n"
        if name == "cls":
            return CLEAR
        if name == "echo":
            return " ".join(rest) + "\n"
        if name == "cd":
            if not rest:
                return self.cwd.replace("/", "\\") + "\n"
            path = self.winpath(" ".join(rest))
            prefix = path.lower().rstrip("/") + "/"
            if not any(p.lower().startswith(prefix) for p in files) and path.lower() not in ("c:/", "c:/users"):
                return "The system cannot find the path specified.\n"
            self.cwd = path.rstrip("/") or path
            return ""
        if name == "dir":
            path = self.winpath(rest[0]) if rest else self.cwd
            prefix = path.lower().rstrip("/") + "/"
            names = sorted({p[len(prefix):].split("/")[0] for p in files if p.lower().startswith(prefix)})
            out = [f" Directory of {path.replace('/', chr(92))}", ""]
            for n in names:
                full = prefix + n
                entry = self.find(full, files)
                size = f"{len(files[entry]):>14}" if entry else "    <DIR>     "
                out.append(f"11/16/2026  09:00 AM {size} {n}")
            out.append(f"               {len(names)} File(s)")
            return "\n".join(out) + "\n"
        if name == "type":
            if not rest:
                return "The syntax of the command is incorrect.\n"
            entry = self.find(self.winpath(rest[0]), files)
            return files[entry] if entry else "The system cannot find the file specified.\n"
        if name == "ipconfig":
            out = ["", "Windows IP Configuration", ""]
            for i in self.machine.interfaces:
                net = ipaddress.ip_interface(f"{i.ip}/{i.prefix}").network
                out += [f"Ethernet adapter {i.name}:", "",
                        "   Connection-specific DNS Suffix  . :",
                        f"   IPv4 Address. . . . . . . . . . . : {i.ip}",
                        f"   Subnet Mask . . . . . . . . . . . : {net.netmask}", ""]
            return "\n".join(out) + "\n"
        if name == "systeminfo":
            return (f"\nHost Name:                 {self.machine.hostname.upper()}\n"
                    f"OS Name:                   Microsoft {self.machine.image.pretty}\n"
                    "OS Version:                10.0.20348 N/A Build 20348\n")
        if name == "net" and rest[:1] and rest[0].lower() == "user":
            users = "  ".join(self.machine.accounts)
            return f"\nUser accounts for \\\\{self.machine.hostname.upper()}\n\n{users}  Guest\nThe command completed successfully.\n\n"
        if name == "ping":
            host = next((a for a in rest if not a.startswith("-")), None)
            if not host:
                return "Usage: ping [-n count] target_name\n"
            address, replies, received = self.ping_lines(host, 4)
            if address is None:
                return f"Ping request could not find host {host}. Please check the name and try again.\n"
            target = self.machine.resolve(host)
            ttl = 128 if target and target.windows else 64
            lines = [f"Reply from {address}: bytes=32 time<1ms TTL={ttl}" if received else "Destination host unreachable."
                     for _ in replies]
            return f"\nPinging {address} with 32 bytes of data:\n" + "\n".join(lines) + (
                f"\n\nPing statistics for {address}:\n    Packets: Sent = 4, Received = {received}, Lost = {4 - received}\n")
        if name == "curl":
            urls = [a for a in rest if not a.startswith("-")]
            if not urls:
                return "curl: try 'curl --help' for more information\n"
            page, error = self.http_get(urls[0])
            return page if page is not None else f"curl: (7) {error}\n"
        if name == "ssh":
            return self.ssh(rest)
        return f"'{args[0]}' is not recognized as an internal or external command,\noperable program or batch file.\n"


def split_unquoted(text: str, *seps: str) -> list[str]:
    """Splits on any of seps outside quotes, escapes and $(...)."""
    parts, current, quote, depth, i = [], "", None, 0, 0
    while i < len(text):
        ch = text[i]
        if quote:
            current += ch
            if ch == quote:
                quote = None
        elif ch == "\\" and i + 1 < len(text):
            current += text[i:i + 2]
            i += 2
            continue
        elif ch in "'\"":
            quote = ch
            current += ch
        elif text[i:i + 2] == "$(":
            depth += 1
            current += "$("
            i += 2
            continue
        elif ch == ")" and depth:
            depth -= 1
            current += ch
        elif not depth and (sep := next((s for s in sorted(seps, key=len, reverse=True)
                                         if text.startswith(s, i)), None)):
            if sep == "|" and text.startswith("||", i):
                current += "||"
                i += 2
                continue
            parts.append(current)
            current = ""
            i += len(sep)
            continue
        else:
            current += ch
        i += 1
    parts.append(current)
    return parts


EXPORT = re.compile(r"^export\s+([A-Za-z_]\w*)=(.*)$")
ASSIGNMENT = re.compile(r"^([A-Za-z_]\w*)=(.*)$", re.S)
FOR_LOOP = re.compile(r"^for\s+([A-Za-z_]\w*)\s+in\s+(.*?)\s*;\s*do\s+(.*?);?\s*done\s*(?:\|\s*(.*))?$", re.S)
AWK = re.compile(r"^\s*(BEGIN|END)?\s*(?:/(.*?)/)?\s*(?:\{\s*print\s*(.*?)\s*;?\s*\})?\s*$", re.S)
GZIP = "\x1f\x8b"


def unquote(value: str) -> str:
    value = value.strip()
    if len(value) > 1 and value[0] == value[-1] and value[0] in "'\"":
        return value[1:-1]
    return value


def stderr_text(parts: list[str]) -> str:
    return "".join(parts)


def is_binary(content: str) -> bool:
    return content.startswith(GZIP)


def to_bytes(content: str) -> bytes:
    return content.encode("latin-1") if is_binary(content) else content.encode()


def from_bytes(raw: bytes) -> str:
    try:
        return raw.decode()
    except UnicodeDecodeError:
        return raw.decode("latin-1")


def nbytes(content: str) -> int:
    return len(to_bytes(content))


def natural(text: str) -> list:
    return [(0, int(p), "") if p.isdigit() else (1, 0, p) for p in re.split(r"(\d+)", text) if p]


def untar(content: str) -> list[tuple[str, bytes]]:
    with tarfile.open(fileobj=io.BytesIO(content.encode("latin-1")), mode="r:*") as archive:
        return [(m.name, archive.extractfile(m).read()) for m in archive.getmembers() if m.isfile()]


def describe(content: str) -> str:
    """What `file` says about a file's contents."""
    if not content:
        return "empty"
    if is_binary(content):
        raw = content.encode("latin-1")
        try:
            size = len(gzip.decompress(raw))
        except (OSError, EOFError):
            size = 0
        return f"gzip compressed data, from Unix, original size modulo 2^32 {size}"
    if content.startswith("#!"):
        return "Bourne-Again shell script, ASCII text executable"
    if content.lstrip().lower().startswith(("<!doctype html", "<html", "<h1")):
        return "HTML document, ASCII text"
    return "ASCII text" if content.isascii() else "Unicode text, UTF-8 text"


def size_matches(size: int, spec: str) -> bool:
    found = re.match(r"^([+-]?)(\d+)([bckMG]?)$", spec)
    if not found:
        return False
    sign, number, unit = found[1], int(found[2]), found[3] or "b"
    scale = {"b": 512, "c": 1, "k": 1024, "M": 1024 ** 2, "G": 1024 ** 3}[unit]
    value = size if unit == "c" else -(-size // scale)
    return value > number if sign == "+" else value < number if sign == "-" else value == number


def braces(word: str) -> list[str]:
    """{1..12} and {a,b} in a word, as bash expands them."""
    found = re.search(r"\{(-?\d+)\.\.(-?\d+)\}|\{([^{},]*(?:,[^{},]*)+)\}", word)
    if not found:
        return [word]
    head, tail = word[:found.start()], word[found.end():]
    if found[1] is not None:
        a, b = int(found[1]), int(found[2])
        items = [str(n) for n in range(a, b + (1 if b >= a else -1), 1 if b >= a else -1)][:1000]
    else:
        items = found[3].split(",")
    return [w for item in items for w in braces(head + item + tail)]


def expand_set(spec: str) -> str:
    """A tr set: escapes, a-z ranges and [:classes:]."""
    classes = {"[:upper:]": string.ascii_uppercase, "[:lower:]": string.ascii_lowercase, "[:digit:]": string.digits,
               "[:space:]": " \t\n\r\f\v", "[:alpha:]": string.ascii_letters, "[:alnum:]": string.ascii_letters + string.digits,
               "[:punct:]": string.punctuation}
    for name, chars in classes.items():
        spec = spec.replace(name, chars)
    spec = spec.replace("\\n", "\n").replace("\\t", "\t").replace("\\r", "\r").replace("\\\\", "\\")
    out, i = "", 0
    while i < len(spec):
        if i + 2 < len(spec) and spec[i + 1] == "-":
            out += "".join(chr(c) for c in range(ord(spec[i]), ord(spec[i + 2]) + 1))
            i += 3
        else:
            out += spec[i]
            i += 1
    return out


def pick_ranges(items: list[str], spec: str) -> list[str]:
    picked = []
    for part in spec.split(","):
        found = re.match(r"^(\d*)(-?)(\d*)$", part)
        if not found:
            continue
        start = int(found[1]) if found[1] else 1
        end = int(found[3]) if found[3] else (len(items) if found[2] else start)
        picked += items[start - 1:end]
    return picked


def arithmetic(expression: str, lookup) -> str:
    """$((...)) on integers: + - * / % and parentheses, with variables."""
    text = re.sub(r"\$?([A-Za-z_]\w*)", lambda m: lookup(m[1]) or "0", expression)
    if not re.fullmatch(r"[\d\s+\-*/%()]*", text):
        return "0"
    try:
        return str(int(eval(text.replace("/", "//"), {"__builtins__": {}})))  # noqa: S307 - digits and operators only
    except (SyntaxError, ZeroDivisionError, TypeError, ValueError):
        return "0"


def awk_print(action: str | None, line: str, number: int, sep: str | None) -> str:
    fields = line.split(sep) if sep else line.split()
    if not action:
        return line
    values = []
    for expression in split_unquoted(action, ","):
        text = ""
        for token in re.findall(r'"[^"]*"|\$\w+|NR|NF|[^\s"$]+', expression):
            if token.startswith('"'):
                text += token[1:-1]
            elif token == "NR":
                text += str(number)
            elif token == "NF":
                text += str(len(fields))
            elif token.startswith("$"):
                ref = token[1:]
                index = len(fields) if ref == "NF" else int(ref) if ref.isdigit() else -1
                text += line if index == 0 else (fields[index - 1] if 0 < index <= len(fields) else "")
            else:
                text += token
        values.append(text)
    return " ".join(values)


def looks_like_ip(text: str) -> bool:
    try:
        ipaddress.ip_address(text)
        return True
    except ValueError:
        return False
