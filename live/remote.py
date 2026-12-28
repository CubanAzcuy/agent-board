#!/usr/bin/env python3
"""A door to the agent board and the mail page for another device on the home network (or its VPN).

The board (8790) and the mail page (8791) keep answering this machine only. This program listens on the home-network
address, lets in whoever has the token, and passes the request on. Agents are not affected: they keep using 127.0.0.1.

    remote.py ADDRESS            board on ADDRESS:8792, mail on ADDRESS:8793

Board:  http://ADDRESS:8792/#token=TOKEN      the page sends the token with every request, as the board's own token mode does
Mail:   http://ADDRESS:8793/?token=TOKEN      once; after that a cookie carries it

It is plain HTTP: for a home network or a VPN, never for the internet. Reading files from the Mac's disk is refused here,
as it is when the board runs with a token of its own. The token is in remote.token beside this file; delete it for a new one.
Python standard library only.
"""
import hmac
import http.client
import os
import re
import secrets
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HERE = os.path.dirname(os.path.realpath(__file__))
PASSED_ON = ("Content-Type", "Accept", "Accept-Encoding")
PASSED_BACK = ("Content-Type", "Content-Encoding", "Cache-Control", "X-Content-Type-Options", "ETag", "Last-Modified", "Vary")


def token():
    path = os.path.join(HERE, "remote.token")
    if not os.path.exists(path):
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
            f.write("".join(secrets.choice("abcdefghjkmnpqrstuvwxyz23456789") for _ in range(16)))      # short enough to stay on one line of a link
    with open(path) as f:
        return f.read().strip()


def same(a, b):
    return hmac.compare_digest(a.encode(), b.encode())


def door(address, port, inner, kind, secret):
    """kind "bearer": /api needs Authorization: Bearer TOKEN, the page itself is open (it holds nothing).
    kind "cookie": everything needs the cookie, which /?token=TOKEN gives."""
    here = "%s:%d" % (address, port)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *a):
            # Who asked for what and what was answered; a token in the address is left out.
            with open(os.path.expanduser("~/Library/Logs/agent-door.log"), "a") as f:
                f.write("%s %s :%d %s\n" % (self.log_date_time_string(), self.client_address[0], port, re.sub(r"token=[^ &]+", "token=…", fmt % a)))

        def say(self, code, text, headers=()):
            data = text.encode()
            self.send_response(code)
            for k, v in headers:
                self.send_header(k, v)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return True         # answered: the caller must stop here

        def allowed(self, url):
            """None when the request may pass, else what was answered."""
            if kind == "bearer":
                # The page's own files: plain names only, and nothing under /api however it is spelled. Everything else needs the token.
                if url.path == "/" and "token=" in url.query:
                    pass        # below: it gives the cookie
                elif self.command in ("GET", "HEAD") and re.fullmatch(r"/|(/[A-Za-z0-9._-]+)+", url.path) and url.path.split("/")[1].lower() != "api":
                    return None
                sent = self.headers.get("Authorization", "")
                if sent.startswith("Bearer ") and same(sent[7:], secret):
                    return None
            # The cookie does for both doors: a link loses the part after # in some apps, and then the page has no token to send.
            cookies = dict(p.strip().split("=", 1) for p in self.headers.get("Cookie", "").split(";") if "=" in p)
            if same(cookies.get("door", ""), secret):
                return None
            if kind == "bearer" and url.path != "/":
                return self.say(401, '{"error":"Missing or wrong token. Open the board once with /?token=TOKEN"}')
            given = parse_qs(url.query).get("token", [""])[0]
            if url.path == "/" and same(given, secret):
                self.send_response(303)
                self.send_header("Location", "/")
                self.send_header("Set-Cookie", "door=%s; HttpOnly; SameSite=Strict; Path=/; Max-Age=2592000" % secret)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return True
            return self.say(401, "Open this page once with ?token=TOKEN")

        def handle_one(self):
            # Only by the address it was started for: a page elsewhere must not be able to reach in under another name.
            if self.headers.get("Host", "") != here:
                return self.say(403, "use http://" + here)
            url = urlparse(self.path)
            if self.allowed(url) is not None:
                return
            if "/files/" in url.path.lower() or "%" in url.path.split("?")[0]:
                return self.say(403, '{"error":"Files can only be read on the computer the board runs on"}')
            if kind == "cookie" and self.command != "GET":
                return self.say(405, "the mail page only reads")
            length = int(self.headers.get("Content-Length") or 0)
            if length > 12_000_000:
                return self.say(413, "too large")
            body = self.rfile.read(length) if length else None
            headers = {k: self.headers[k] for k in PASSED_ON if self.headers.get(k)}
            headers["Host"] = "127.0.0.1:%d" % inner
            c = http.client.HTTPConnection("127.0.0.1", inner, timeout=30)
            try:
                c.request(self.command, self.path, body=body, headers=headers)
                r = c.getresponse()
                data = r.read()
            except OSError:
                return self.say(502, "the board is not answering" if kind == "bearer" else "the mail page is not answering")
            finally:
                c.close()
            self.send_response(r.status)
            for k in PASSED_BACK:
                if r.getheader(k):
                    self.send_header(k, r.getheader(k))
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(data)

        do_GET = do_HEAD = do_POST = do_PATCH = do_PUT = do_DELETE = handle_one

    return ThreadingHTTPServer((address, port), Handler)


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    address, secret = sys.argv[1], token()
    doors = [door(address, 8792, 8790, "bearer", secret), door(address, 8793, 8791, "cookie", secret)]
    for d in doors[1:]:
        threading.Thread(target=d.serve_forever, daemon=True).start()
    print("board http://%s:8792/#token=…   mail http://%s:8793/?token=…   (token in remote.token)" % (address, address), flush=True)
    try:
        doors[0].serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
