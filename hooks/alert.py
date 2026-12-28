#!/usr/bin/python3
"""Writes to the owner's inbox when something has gone wrong that nobody may be looking at: `alert.py`, run every few minutes by live/keepalive.sh.

One message for each thing, when it begins: a run that stalled, a task that is stranded, a note or report that is not getting through,
an agent that stopped checking its mail. Nothing is said twice while it lasts; when it is over it is forgotten, so the next time is said again.
It only reads the board and the mail page, and sends with `post`. Python standard library only.
"""
import json, os, subprocess, sys, urllib.request

BOARD = os.environ.get("BOARD_URL", "http://127.0.0.1:8790")
MAIL = os.environ.get("POST_URL", "http://127.0.0.1:8791")
POST = os.path.expanduser("~/Documents/git/agent-post/post")
KEPT = os.environ.get("ALERT_KEPT") or os.path.expanduser("~/Library/Caches/agent-board/alerts.json")
OWNER = "robert"
# A push to the owner's phone goes through ntfy.sh, an outside service, to a topic only the owner knows (live/push.topic).
# It says only what kind of thing happened, never a name of a run, task, agent or file: those stay on this computer.
TOPIC = os.path.join(os.path.dirname(os.path.dirname(os.path.realpath(__file__))), "live", "push.topic")
KINDS = {"stalled": "a run has stalled", "stranded": "a task is stranded", "problem": "something is not getting through", "silent": "an agent stopped checking its mail"}


def push(keys):
    """One push for everything new. Nothing happens when there is no topic file, or the service can't be reached."""
    try:
        with open(TOPIC) as f:
            topic = f.read().strip()
    except OSError:
        return
    kinds = sorted({KINDS.get(k.split(" ")[0], "something needs a look") for k in keys})
    if not topic or not kinds:
        return
    text = "Agent board: " + "; ".join(kinds) + ". Open your home page for the details."
    try:
        urllib.request.urlopen(urllib.request.Request("https://ntfy.sh/" + topic, data=text.encode(), headers={"Title": "Agent board", "Tags": "warning"}), timeout=10).read()
    except (OSError, ValueError):
        pass


def asked(url):
    try:
        with urllib.request.urlopen(url, timeout=15) as r:
            return json.loads(r.read())
    except (OSError, ValueError):
        return None


def found():
    """{key: (subject, body)} of everything that is wrong now. None when the board can't be asked: then nothing is known, which is not the same as nothing wrong."""
    board = asked(BOARD + "/api/board")
    if board is None:
        return None
    out = {}
    for r in board["runs"]:
        run = r["run"]
        if r["summary"].get("stalled"):
            out["stalled " + run["id"]] = ("Run %s has stalled: %s" % (run["code"], run["name"][:80]), "Nothing in it has moved for half an hour and no agent is at work on it.")
        for t in r["tasks"]:
            if t.get("stranded"):
                out["stranded " + t["task"]["id"]] = ("Task %s is stranded: %s" % (t["task"]["id"], t["task"]["title"][:80]), t["stranded"])
    for i, p in enumerate(board.get("problems", [])[:5]):
        out["problem " + str(p)[:80]] = ("Not getting through on the board", str(p)[:600])
    mail = asked(MAIL + "/api/state")
    for a in (mail or {}).get("agents", []):
        # The same rule as the mail page: mail came since it last looked, and that was over half an hour ago.
        if a["name"] != OWNER and a["unread"] and a["seen"] >= 1800 and a["newest"] and a["seenAt"] < a["newest"]:
            out["silent %s %s" % (a["name"], a["newest"])] = ("%s is not checking its mail" % a["name"], "%d unread, and it last looked %d min ago." % (a["unread"], a["seen"] // 60))
    return out


def main():
    now = found()
    if now is None:
        return
    try:
        with open(KEPT) as f:
            told = set(json.load(f))
    except (OSError, ValueError):
        told = None         # the first run: what is wrong already is noted, not sent, so starting this does not flood the inbox
    new = [] if told is None else [k for k in now if k not in told]
    dry = "--dry" in sys.argv
    for key in new[:8]:
        subject, body = now[key]
        if dry:
            print(subject, "|", body)
        else:
            subprocess.run([POST, "--as", "board", "send", OWNER, subject[:200], body, "-k", "note", "--new"], capture_output=True, timeout=10)
    if new and not dry:
        push(new[:8])
    if not dry:
        os.makedirs(os.path.dirname(KEPT), exist_ok=True)
        # Only what was said and still lasts is kept: what was held back this round is said in the next.
        with open(KEPT, "w") as f:
            json.dump(sorted(set(now) & ((set(now) if told is None else told) | set(new[:8]))), f)


if __name__ == "__main__":
    try:
        main()
    except Exception:       # a watcher must never be the thing that breaks
        pass
