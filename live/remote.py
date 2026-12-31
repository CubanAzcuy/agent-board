#!/usr/bin/env python3
"""A door to the agent board and the mail page for another device on the home network (or its VPN).

The board (8790) and the mail page (8791) keep answering this machine only. This program listens on one address of
this computer, lets in whoever signs in, and passes the request on. Agents are not affected: they keep using 127.0.0.1.

    remote.py ADDRESS            board on ADDRESS:8792, mail on ADDRESS:8793
    remote.py reset              forget the password and the authenticator, so the setup link works again
    remote.py signout            sign out every device; the password and the authenticator stay

Signing in takes a password and a six-digit code from an authenticator app (Google Authenticator, 1Password, any TOTP app).

First time:  open  http://ADDRESS:8792/door?token=TOKEN  (the token is in remote.token beside this file).
             Choose a password, add the key it shows to your authenticator, type one code. The token is then deleted.
After that:  http://ADDRESS:8792/ asks for the password and a code, then keeps you signed in on that device for 30 days.

What is kept, in remote.auth.json (readable by you only): the password as a salted PBKDF2 hash, never the password;
the authenticator key; and a hash of each sign-in, never the cookie itself.

It is plain HTTP, so what you type is protected only by the network it crosses: a VPN is, the internet is not.
Never open it to the internet. From outside, only files already listed on a task or a run can be read. Python standard library only.
"""
import base64
import gzip
import hashlib
import hmac
import html
import http.client
import json
import os
import re
import secrets
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlparse

HERE = os.path.dirname(os.path.realpath(__file__))
AUTH = os.environ.get("DOOR_AUTH") or os.path.join(HERE, "remote.auth.json")
TOKEN = os.environ.get("DOOR_TOKEN_FILE") or os.path.join(HERE, "remote.token")
NAMES = os.environ.get("DOOR_NAMES_FILE") or os.path.join(HERE, "door.names")
PASSED_ON = ("Content-Type", "Accept", "Accept-Encoding", "Range")
PASSED_BACK = ("Content-Type", "Content-Encoding", "Cache-Control", "X-Content-Type-Options", "ETag", "Last-Modified", "Vary",
               "Content-Security-Policy", "Referrer-Policy", "Content-Range", "Accept-Ranges", "Content-Disposition")
ROUNDS = 600_000
STAY = 30 * 86400
lock = threading.Lock()
pending = {}                    # setup in progress: the authenticator key shown, until it is confirmed with a code
fails = {}                      # wrong tries, by the address they came from: {"count", "until"}
BROKEN = {"broken": True}       # the sign-in record is there but can't be read: nobody gets in until `remote.py reset`


def token():
    if not os.path.exists(TOKEN):
        with os.fdopen(os.open(TOKEN, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
            f.write("".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(16)))      # short enough to stay on one line of a link
    with open(TOKEN) as f:
        return f.read().strip()


def same(a, b):
    return hmac.compare_digest(a.encode(), b.encode())


def load():
    """The sign-in record, None before setup, or BROKEN. A record that can't be read must never count as "not set up"."""
    try:
        with open(AUTH) as f:
            auth = json.load(f)
    except FileNotFoundError:
        return None
    except (OSError, ValueError):
        return BROKEN
    return auth if isinstance(auth, dict) and all(isinstance(auth.get(k), str) for k in ("salt", "hash", "totp")) else BROKEN


def save(auth):
    tmp = AUTH + ".tmp"
    with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        json.dump(auth, f)
    os.replace(tmp, AUTH)


def hashed(password, salt, rounds=ROUNDS):
    return hashlib.pbkdf2_hmac("sha256", password.encode(), bytes.fromhex(salt), rounds).hex()


def code_at(key, step):
    """The six digits an authenticator shows for a 30-second step (RFC 6238)."""
    digest = hmac.new(base64.b32decode(key), struct.pack(">Q", step), hashlib.sha1).digest()
    at = digest[-1] & 15
    return "%06d" % ((struct.unpack(">I", digest[at:at + 4])[0] & 0x7FFFFFFF) % 1_000_000)


def step_of(key, code, after=0):
    """The step `code` belongs to, a step early or late allowed, or None. A step at or before `after` was used already."""
    now = int(time.time()) // 30
    for step in (now, now - 1, now + 1):
        if step > after and same(code_at(key, step), code):
            return step
    return None


def locked(who):
    return max(0, int(fails.get(who, {}).get("until", 0) - time.time()))


def failed(who):
    # Five wrong tries from one address, then a wait that doubles: guessing a password or a code this way takes longer than anyone has.
    # Counted by address, so another device's wrong tries don't keep the owner out.
    now = time.time()
    if len(fails) > 2000:
        for k in [k for k, v in fails.items() if v["until"] < now]:
            del fails[k]
    f = fails.setdefault(who, {"count": 0, "until": 0.0})
    f["count"] += 1
    if f["count"] >= 5:
        f["until"] = now + min(3600, 300 * 2 ** (f["count"] - 5))


def sign_in(auth):
    """A new sign-in: the cookie's value, of which only a hash is kept."""
    value = secrets.token_urlsafe(32)
    now = time.time()
    auth["sessions"] = {k: v for k, v in auth.get("sessions", {}).items() if v > now}
    auth["sessions"][hashlib.sha256(value.encode()).hexdigest()] = now + STAY
    save(auth)
    return value


PAGE = """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Agent board: sign in</title><style>
body{margin:0;background:#101a2b;color:#e8edf5;font:16px/1.5 -apple-system,system-ui,sans-serif}
main{max-width:420px;margin:0 auto;padding:32px 20px}h1{font-size:22px;margin:0 0 4px}p{color:#a9b4c6;margin:8px 0}
label{display:block;margin:16px 0 4px;font-weight:600}input{width:100%%;box-sizing:border-box;font:inherit;padding:12px;border-radius:8px;border:1px solid #3a4a66;background:#0b1320;color:inherit}
button{margin-top:22px;width:100%%;font:inherit;font-weight:600;padding:13px;border:0;border-radius:8px;background:#6db3ff;color:#06203d}
.bad{color:#ff9a8a;font-weight:600}.key{font:600 18px ui-monospace,Menlo,monospace;letter-spacing:1px;background:#0b1320;border:1px solid #3a4a66;border-radius:8px;padding:12px;word-break:break-all}
a{color:#8cc4ff}</style></head><body><main>%s</main></body></html>"""

LOGIN = """<h1>Agent board</h1><p>Sign in to see your agents.</p>%s
<form method="post" action="/door/login"><label for="p">Password</label><input id="p" name="password" type="password" autocomplete="current-password" required autofocus>
<label for="c">Code from your authenticator</label><input id="c" name="code" inputmode="numeric" pattern="[0-9 ]*" autocomplete="one-time-code" required>
<button>Sign in</button></form>"""

SETUP = """<h1>Set up signing in</h1><p>Once. After this the setup link stops working, and signing in takes your password and a code.</p>%s
<form method="post" action="/door/setup"><input type="hidden" name="token" value="%s">
<label for="p">Choose a password</label><input id="p" name="password" type="password" autocomplete="new-password" minlength="10" required>
<p>At least 10 characters. Only a scrambled form of it is kept.</p>
<label for="q">The same password again</label><input id="q" name="again" type="password" autocomplete="new-password" minlength="10" required>
<label>Add this key to your authenticator app</label><div class="key">%s</div>
<p><a href="%s">Open it in an authenticator on this device</a>, or type the key in by hand (time based, 6 digits).</p>
<label for="c">Then type the code the app shows</label><input id="c" name="code" inputmode="numeric" pattern="[0-9 ]*" autocomplete="one-time-code" required>
<button>Save and sign in</button></form>"""


def asked(port, path):
    """What the board or the mail page on this computer answers, or None."""
    c = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        c.request("GET", path, headers={"Host": "127.0.0.1:%d" % port})
        r = c.getresponse()
        return json.loads(r.read()) if r.status == 200 else None
    except (OSError, ValueError):
        return None
    finally:
        c.close()


def summary():
    """The few numbers of the home page, from the board and the mail page."""
    out = {"board": None, "agents": None, "mail": None, "jobs": None, "files": []}
    b = asked(8790, "/api/board")
    if b:
        tasks = [t for r in b["runs"] for t in r["tasks"]]
        count = lambda status: sum(1 for t in tasks if t["task"]["status"] == status)
        going = [r for r in b["runs"] if r["summary"]["open"] or r["summary"]["running"] or any(t["task"]["status"] == "review" for t in r["tasks"])]
        jobs = [t for r in b["runs"] if r["run"]["code"] == "JOBS" for t in r["tasks"]]
        out["jobs"] = {"waiting": sum(1 for t in jobs if t["task"]["status"] == "queued"), "going": sum(1 for t in jobs if t["task"]["status"] == "running"),
                       "list": [{"id": t["task"]["id"], "title": t["task"]["title"][:120], "status": t["task"]["status"]} for t in jobs if t["task"]["status"] != "done"][-12:]}
        held = asked(8790, "/api/leases")
        out["files"] = [{"file": x["path"].rsplit("/", 1)[-1], "by": x["name"] or x["holder"][:8]} for x in (held or [])][:20]
        out["board"] = {
            "running": count("running"), "queued": count("queued"), "done": count("done"), "review": count("review"), "active": len(going),
            "stranded": sum(r["summary"]["stranded"] for r in b["runs"]), "stalled": sum(1 for r in b["runs"] if r["summary"]["stalled"]),
            "stopped": sum(1 for r in b["runs"] if r["run"].get("stopped")), "problems": [str(p)[:300] for p in b.get("problems", [])][:10],
            "runs": [{"code": r["run"]["code"], "name": r["run"]["name"][:80], "progress": r["summary"]["progress"], "running": r["summary"]["running"],
                      "review": sum(1 for t in r["tasks"] if t["task"]["status"] == "review"),
                      "flag": "Stopped" if r["run"].get("stopped") else "Stalled" if r["summary"]["stalled"] else ""} for r in going][:30]}
    a = asked(8790, "/api/agents")
    if a is not None:
        mains = [x["session"] for x in a if not x["helper"]]
        out["agents"] = {"working": sum(1 for x in mains if x["state"] == "working"), "idle": sum(1 for x in mains if x["state"] == "idle"),
                         "helpers": sum(1 for x in a if x["helper"]), "large": sum(1 for x in mains if x["contextTokens"] >= 250_000)}
    m = asked(8791, "/api/state")
    if m:
        mine = [x for x in m["agents"] if x["name"] == "robert"]
        # The same rule as the mail page: mail came since it last looked, and that was over half an hour ago.
        silent = [x["name"] for x in m["agents"] if x["name"] != "robert" and x["unread"] and x["seen"] >= 1800 and x["newest"] and x["seenAt"] < x["newest"]]
        out["mail"] = {"forYou": sum(x["unread"] for x in mine), "messages": m["stats"]["messages"], "inboxes": len(m["agents"]), "silent": silent[:12]}
    return out


def door(address, port, inner, kind):
    """kind "board" passes everything on once signed in. kind "mail" reads, marks as read and answers."""
    here = "%s:%d" % (address, port)
    # Other names this door may be asked for by, one a line in door.names: the name a tunnel gives it, as the browser sends it
    # ("board.example" or "board.example:8792"). A name that is not listed is refused, as before.
    try:
        with open(NAMES) as f:
            named = {line.strip().lower() for line in f if line.strip() and not line.startswith("#")}
    except OSError:
        named = set()
    known = {here} | named | {"%s:%d" % (n, port) for n in named if ":" not in n}

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        timeout = 15            # a request that stalls is dropped, so it can't hold a thread or the sign-in lock

        def log_message(self, fmt, *a):
            # Who asked for what and what was answered. Never a body, and a token in the address is left out.
            with open(os.path.expanduser("~/Library/Logs/agent-door.log"), "a") as f:
                f.write("%s %s :%d %s\n" % (self.log_date_time_string(), self.client_address[0], port, re.sub(r"token=[^ &]+", "token=…", fmt % a)))

        def say(self, code, text, headers=(), kind="text/plain"):
            data = text.encode()
            self.send_response(code)
            for k, v in headers:
                self.send_header(k, v)
            self.send_header("Content-Type", kind + "; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)
            return True         # answered: the caller must stop here

        def page(self, body, code=200, headers=()):
            return self.say(code, PAGE % body, headers, "text/html")

        def go(self, where, cookie=None):
            headers = [("Location", where)]
            if cookie is not None:
                headers.append(("Set-Cookie", "door=%s; HttpOnly; SameSite=Strict; Path=/; Max-Age=%d" % (cookie, STAY if cookie else 0)))
            return self.say(303, "", headers)

        def cookie(self):
            return dict(p.strip().split("=", 1) for p in self.headers.get("Cookie", "").split(";") if "=" in p).get("door", "")

        def form(self):
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = -1
            if not 0 <= length <= 10_000:
                self.close_connection = True        # the body is left unread, so nothing more is taken from this connection
                return {}
            return {k: v[0] for k, v in parse_qs(self.rfile.read(length).decode(errors="replace")).items()}

        def setup_page(self, given, problem=""):
            key = pending.setdefault("key", base64.b32encode(secrets.token_bytes(20)).decode())
            link = "otpauth://totp/%s?secret=%s&issuer=%s" % (quote("Agent board"), key, quote("Agent board"))
            shown = " ".join(key[i:i + 4] for i in range(0, len(key), 4))
            return self.page(SETUP % ('<p class="bad">%s</p>' % html.escape(problem) if problem else "", html.escape(given), shown, html.escape(link)), 400 if problem else 200)

        def signing(self, url):
            """The pages of the door itself. True when the request was one of them and is answered."""
            if not url.path.startswith("/door"):
                return False
            who = self.client_address[0]
            sent = self.form() if self.command == "POST" else {}        # read before the lock: a slow sender must not hold it
            with lock:
                auth = load()
                if url.path == "/door/out":
                    if auth:
                        auth.get("sessions", {}).pop(hashlib.sha256(self.cookie().encode()).hexdigest(), None)
                        save(auth)
                    return self.go("/door", "")
                if self.command == "GET" and url.path == "/door":
                    if auth:
                        return self.page(LOGIN % "")
                    # A link that was copied picks up things: a quote mark, a full stop, a capital from the phone's keyboard.
                    given = re.sub(r"[^a-z0-9]", "", parse_qs(url.query).get("token", [""])[0].lower())
                    if same(given, token()):
                        return self.setup_page(given)
                    wrong = '<p class="bad">That token is not the right one. Type it again, 16 letters and digits.</p>' if given else ""
                    return self.page('<h1>Agent board</h1><p>Signing in is not set up yet. Type the setup token to begin.</p>%s<form method="get" action="/door">'
                                     '<label for="t">Setup token</label><input id="t" name="token" autocapitalize="none" autocorrect="off" spellcheck="false" autocomplete="off" required autofocus>'
                                     '<button>Continue</button></form>' % wrong, 401)
                if self.command != "POST":
                    return self.say(405, "not here")
                wait = locked(who)
                if wait:
                    return self.page('<h1>Agent board</h1><p class="bad">Too many wrong tries. Try again in %d min.</p>' % (wait // 60 + 1), 429)
                code = re.sub(r"\D", "", sent.get("code", ""))
                if url.path == "/door/setup":
                    given = sent.get("token", "")
                    if auth or not same(given, token()):
                        failed(who)
                        return self.page('<h1>Agent board</h1><p class="bad">This setup link is not valid any more.</p>', 403)
                    password = sent.get("password", "")
                    if len(password) < 10:
                        return self.setup_page(given, "The password needs at least 10 characters.")
                    if password != sent.get("again", ""):
                        return self.setup_page(given, "The two passwords are not the same.")
                    step = step_of(pending.get("key", ""), code) if pending.get("key") else None
                    if step is None:
                        return self.setup_page(given, "That code does not fit the key. Add the key to the app, then type the code it shows now.")
                    salt = secrets.token_hex(16)
                    auth = {"salt": salt, "hash": hashed(password, salt), "rounds": ROUNDS, "totp": pending.pop("key"), "last_step": step, "sessions": {}}
                    fails.pop(who, None)
                    value = sign_in(auth)
                    try:
                        os.remove(TOKEN)        # used up: from here on only `remote.py reset` makes a setup link
                    except OSError:
                        pass
                    return self.go("/home" if kind == "board" else "/", value)
                if url.path == "/door/login" and auth:
                    # Both are always checked, so a wrong password and a wrong code take the same time and say the same thing.
                    right = same(hashed(sent.get("password", ""), auth["salt"], auth["rounds"]), auth["hash"])
                    step = step_of(auth["totp"], code, auth.get("last_step", 0))
                    if not right or step is None:
                        failed(who)
                        return self.page(LOGIN % '<p class="bad">The password or the code is not right. A code works once.</p>', 401)
                    auth["last_step"] = step
                    fails.pop(who, None)
                    return self.go("/home" if kind == "board" else "/", sign_in(auth))
                return self.say(404, "not here")

        def signed_in(self, url):
            """None when the request may pass, else it was answered."""
            auth = load()
            if auth:
                until = auth.get("sessions", {}).get(hashlib.sha256(self.cookie().encode()).hexdigest(), 0)
                if self.cookie() and until > time.time():
                    return None
                # A page is sent to the sign-in. A call from the page is told plainly, so the board can say so.
                if self.command == "GET" and not url.path.startswith("/api"):
                    return self.go("/door")
                return self.say(401, '{"error":"Signed out. Open the board again to sign in"}', kind="application/json")
            # Until signing in is set up, the token alone lets in, as before.
            secret = token()
            sent = self.headers.get("Authorization", "")
            if (sent.startswith("Bearer ") and same(sent[7:], secret)) or same(self.cookie(), secret):
                return None
            if url.path == "/" and same(parse_qs(url.query).get("token", [""])[0], secret):
                return self.go("/", secret)
            return self.say(401, '{"error":"Open the setup link first: /door?token=TOKEN"}', kind="application/json")

        def handle_one(self):
            # Only by the address it was started for: a page elsewhere must not be able to reach in under another name.
            if self.headers.get("Host", "").lower() not in known:
                return self.say(403, "use http://" + here)
            # One plain spelling of an address only, so this door and the program behind it can't read it two ways.
            if not self.path.startswith("/") or self.path.startswith("//") or "#" in self.path or "\\" in self.path:
                self.close_connection = True
                return self.say(400, "not a plain address")
            if load() is BROKEN:
                self.close_connection = True
                return self.say(503, "The sign-in record can't be read. On the computer, run live/remote.py reset")
            url = urlparse(self.path)
            if self.signing(url):
                return
            if self.signed_in(url) is not None:
                return
            # The home page: the door's own, with numbers from both tools.
            if kind == "board" and self.command == "GET" and url.path in ("/home", "/home/summary", "/home/changes"):
                if url.path == "/home/summary":
                    return self.say(200, json.dumps(summary()), kind="application/json")
                name = os.path.join(HERE, "home.html") if url.path == "/home" else os.path.join(HERE, "..", "docs", "changes.md")
                try:
                    with open(name, encoding="utf-8") as f:
                        return self.say(200, f.read(), kind="text/html" if url.path == "/home" else "text/plain")
                except OSError:
                    return self.say(404, "not here")
            parts = [p for p in url.path.lower().split("/") if p]
            # The viewer's own addresses pass with any file name: the board reads them itself and refuses whatever is not listed.
            viewed = kind == "board" and self.command in ("GET", "HEAD") and re.match(r"/api/view/(task|run)/[A-Za-z0-9-]+/[0-9]+/", url.path)
            if not viewed and ("/files/" in url.path.lower() or "files" in parts or "%" in url.path.split("?")[0]):
                self.close_connection = True
                return self.say(403, '{"error":"Files can only be read on the computer the board runs on"}')
            # What only the sessions on the computer do: say which pane and process they are, and take what was written to them.
            # From outside, the first would let a pane be named that is not an agent's, and words typed there would be commands.
            if kind == "board" and parts[:2] == ["api", "sessions"] and (self.command == "PUT" or parts[-2:] == ["notes", "take"]):
                self.close_connection = True
                return self.say(403, '{"error":"Only a session on the computer the board runs on can do this"}')
            # The mail page reads, and does the two things its owner can do there: mark as read and answer.
            if kind == "mail" and self.command != "GET" and not (self.command == "POST" and url.path in ("/api/read", "/api/answer")):
                self.close_connection = True
                return self.say(405, "the mail page only reads, marks as read and answers")
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = -1
            if not 0 <= length <= 12_000_000:
                self.close_connection = True
                return self.say(413, "too large")
            body = self.rfile.read(length) if length else None
            # Which files can be read is decided on the computer itself.
            if kind == "board" and self.command == "PATCH":
                try:
                    sent = json.loads(body or b"")
                    listing = "files" in sent or "docs" in sent
                except (ValueError, TypeError):
                    return self.say(400, '{"error":"Bad JSON"}')
                if listing:
                    return self.say(403, '{"error":"Files and documents can only be listed on the computer the board runs on"}')
            headers = {k: self.headers[k] for k in PASSED_ON if self.headers.get(k)}
            headers["Host"] = "127.0.0.1:%d" % inner
            c = http.client.HTTPConnection("127.0.0.1", inner, timeout=30)
            try:
                c.request(self.command, self.path, body=body, headers=headers)
                r = c.getresponse()
                data = r.read()
            except OSError:
                return self.say(502, "the board is not answering" if kind == "board" else "the mail page is not answering")
            finally:
                c.close()
            # Over the VPN the size counts. What the inner server did not pack is packed here.
            packed = False
            kind_sent = (r.getheader("Content-Type") or "").split(";")[0].strip()
            if (r.status == 200 and len(data) > 1000 and not r.getheader("Content-Encoding") and "gzip" in (self.headers.get("Accept-Encoding") or "")
                    and (kind_sent.startswith("text/") or kind_sent in ("application/json", "application/wasm", "image/svg+xml"))):
                data, packed = gzip.compress(data, 5), True
            self.send_response(r.status)
            for k in PASSED_BACK:
                if r.getheader(k):
                    self.send_header(k, r.getheader(k))
            if packed:
                self.send_header("Content-Encoding", "gzip")
                self.send_header("Vary", "Accept-Encoding")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)

        do_GET = do_HEAD = do_POST = do_PATCH = do_PUT = do_DELETE = handle_one

    return ThreadingHTTPServer((address, port), Handler)


def main():
    if len(sys.argv) == 2 and sys.argv[1] == "reset":
        for path in (AUTH, TOKEN):
            if os.path.exists(path):
                os.remove(path)
        print("Forgotten. The new setup link ends in /door?token=%s (start the door again first)" % token())
        return
    if len(sys.argv) == 2 and sys.argv[1] == "signout":
        auth = load()
        if not auth or auth is BROKEN:
            sys.exit("Signing in is not set up, so nobody is signed in")
        with_none = dict(auth, sessions={})
        save(with_none)
        print("Every device is signed out. The password and the authenticator still work")
        return
    if len(sys.argv) not in (2, 4):
        sys.exit(__doc__)
    address = sys.argv[1]
    if load() and os.path.exists(TOKEN):
        os.remove(TOKEN)        # signing in is set up, so the setup token is of no more use
    ports = [int(p) for p in sys.argv[2:4]] or [8792, 8793]
    doors = [door(address, ports[0], int(os.environ.get("DOOR_BOARD_PORT", "8790")), "board"), door(address, ports[1], 8791, "mail")]
    for d in doors[1:]:
        threading.Thread(target=d.serve_forever, daemon=True).start()
    print("board http://%s:%d/   mail http://%s:%d/   %s" % (address, ports[0], address, ports[1],
          "the sign-in record can't be read: run remote.py reset" if load() is BROKEN else "sign in with password and code" if load() else "set up at /door?token=… (token in remote.token)"), flush=True)
    try:
        doors[0].serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
