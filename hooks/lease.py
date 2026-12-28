#!/usr/bin/python3
"""Keeps two sessions from changing the same file at the same time.

Claude Code runs it as a PreToolUse hook on Edit, Write and NotebookEdit. Before the change it asks the agent board for the file,
for ten minutes, in the name of the session. Every later change renews that. If another session has the file, the change is refused
and the agent is told who has it and for how long. A helper asks in the name of the session that started it, so the two never block each other.

Nothing is refused when the board is not running, and nothing in a temporary folder or under ~/.claude is ever asked for.
`BOARD_LEASE=0` turns it off. Python standard library only.
"""
import json, os, sys, urllib.error, urllib.request

BOARD = os.environ.get("BOARD_URL", "http://127.0.0.1:8790")
MINUTES = 10
NEVER = ("/tmp/", "/private/tmp/", "/var/folders/", "/private/var/folders/", os.path.expanduser("~/.claude/"), os.path.expanduser("~/Library/"))


def main():
    if os.environ.get("BOARD_LEASE") == "0":
        return
    said = json.load(sys.stdin)
    given = said.get("tool_input") or {}
    path = given.get("file_path") or given.get("notebook_path") or ""
    session = said.get("session_id", "")
    if not path or not session:
        return
    path = os.path.realpath(os.path.join(said.get("cwd") or "/", path))      # one file has one name, however it was reached
    if path.startswith(NEVER):
        return
    body = json.dumps({"holder": session, "paths": [path], "minutes": MINUTES}).encode()
    request = urllib.request.Request(BOARD + "/api/leases", data=body, method="POST", headers={"Content-Type": "application/json"})
    try:
        urllib.request.urlopen(request, timeout=3).read()
    except urllib.error.HTTPError as e:
        if e.code != 409:
            return
        try:
            why = json.loads(e.read()).get("error", "")
        except ValueError:
            why = ""
        print(json.dumps({"hookSpecificOutput": {"hookEventName": "PreToolUse", "permissionDecision": "deny",
                                                 "permissionDecisionReason": "Not changed: " + (why or "another session is changing this file.")}}))
    except OSError:
        return          # no board, no leases: work goes on


if __name__ == "__main__":
    try:
        main()
    except Exception:       # a hook must never be the thing that breaks a session
        pass
