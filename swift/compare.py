#!/usr/bin/env python3
"""Sends the same requests to two boards and says where their answers differ.

    compare.py http://127.0.0.1:8798 http://127.0.0.1:8797

Start both on spare ports, each with its own copy of the same board.json: the requests change what they are given.
Times differ between two servers by a few milliseconds, so a time counts as equal to any other time, and a number
of minutes as equal within a twentieth.
"""
import json, os, re, sys, urllib.request, urllib.error

SLACK = int(os.environ.get("TIME_SLACK_MS", "120000"))      # how far the two clocks may be apart
A, B = sys.argv[1].rstrip("/"), sys.argv[2].rstrip("/")
bad = 0
done = 0


def ask(base, method, path, body=None, kind="application/json", raw=None):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else (b"" if method in ("POST", "PATCH", "PUT") else None))
    q = urllib.request.Request(base + path, data=data, method=method)
    if kind and method in ("POST", "PATCH", "PUT"):
        q.add_header("Content-Type", kind)
    try:
        with urllib.request.urlopen(q, timeout=60) as r:
            return r.status, r.read(), r.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        return e.code, e.read(), e.headers.get("Content-Type", "")


def differ(a, b, at=""):
    """The first place two answers differ, or None."""
    if isinstance(a, dict) and isinstance(b, dict):
        for k in sorted(set(a) | set(b)):
            if k in ("version",):
                continue
            if k not in a or k not in b:
                return f"{at}.{k}: only in {'first' if k in a else 'second'} ({json.dumps(a.get(k, b.get(k)))[:80]})"
            d = differ(a[k], b[k], f"{at}.{k}")
            if d:
                return d
        return None
    if isinstance(a, list) and isinstance(b, list):
        if len(a) != len(b):
            return f"{at}: {len(a)} against {len(b)} entries"
        for i, (x, y) in enumerate(zip(a, b)):
            d = differ(x, y, f"{at}[{i}]")
            if d:
                return d
        return None
    if isinstance(a, bool) or isinstance(b, bool):
        return None if a is b else f"{at}: {a!r} against {b!r}"
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        if a > 1.6e12 and b > 1.6e12:
            return None if abs(a - b) < SLACK else f"{at}: times {a} against {b}"
        return None if abs(a - b) <= 0.05 else f"{at}: {a!r} against {b!r}"
    return None if a == b else f"{at}: {str(a)[:120]!r} against {str(b)[:120]!r}"


def same(method, path, body=None, text=False, **more):
    global bad, done
    done += 1
    (ca, ba, ta), (cb, bb, tb) = ask(A, method, path, body, **more), ask(B, method, path, body, **more)
    why = None
    if ca != cb:
        why = f"status {ca} against {cb}: {ba[:150]!r} against {bb[:150]!r}"
    elif text or not ba or not bb:
        strip = lambda s: re.sub(rb"\d{4}-\d\d-\d\d \d\d:\d\d|:\d{4,5}\b|\d+ h \d+ min|\d+ h\b", b"T", s)
        if strip(ba) != strip(bb):
            la, lb = strip(ba).split(b"\n"), strip(bb).split(b"\n")
            first = next((i for i, (x, y) in enumerate(zip(la, lb)) if x != y), min(len(la), len(lb)))
            why = f"text differs at line {first + 1}: {la[first:first+1]} against {lb[first:first+1]}"
    else:
        try:
            why = differ(json.loads(ba), json.loads(bb))
            # How broken JSON is described comes from each language's own reader. Both refuse it with 400.
            if why and ca == 400 and re.search(rb"Unexpected JSON token|Expected start of|is required for type|Failed to convert", ba):
                why = None
        except ValueError:
            why = None if ba == bb else "bodies differ and are not JSON"
    if why:
        bad += 1
        print(f"DIFFERENT  {method} {path}\n           {why}")
    try:
        return ca, json.loads(ba) if ba and not text else ba
    except ValueError:
        return ca, ba


# ---- what is there already
_, board = same("GET", "/api/board")
same("GET", "/api", text=True)
same("GET", "/api/leases")
same("GET", "/api/agents")
same("GET", "/api/agents")
same("GET", "/api/board")
runs = [r["run"] for r in board["runs"]]
for r in runs:
    same("GET", f"/api/runs/{r['id']}")
    same("GET", f"/api/runs/{r['code'].lower()}/ready")
    same("GET", f"/api/runs/{r['code']}/handoff", text=True)
sessions = set()
for r in board["runs"]:
    for t in r["tasks"][:40]:
        same("GET", f"/api/tasks/{t['task']['id']}/agents")
        if t.get("session"):
            sessions.add(t["session"]["id"])
        for i, _f in enumerate(t["task"].get("files", [])[:2]):
            same("GET", f"/api/tasks/{t['task']['id']}/files/{i}")
for s in sorted(sessions)[:25]:
    same("GET", f"/api/sessions/{s}/tail", text=True)
    same("GET", f"/api/sessions/{s}/notices")
    same("GET", f"/api/sessions/{s}/quiet?after=10")
same("GET", "/api/sessions/nobody/tail")
same("GET", "/api/sessions/nobody/screen")
same("POST", "/api/sessions/nobody/open")
same("POST", "/api/sessions/nobody/type", {"text": "hello"})
same("GET", "/api/runs/NOPE")
same("GET", "/api/runs/NOPE/handoff")
same("GET", "/api/tasks/nope/agents")
same("GET", "/api/tasks/nope/files/0")
same("GET", "/lite.html", text=True)
same("GET", "/nothing-here.html", text=True)

# ---- a run from start to end
same("POST", "/api/runs", {"name": ""})
same("POST", "/api/runs", {"name": "x", "maxParallel": 0})
same("POST", "/api/runs", {"name": "x", "budgetUsd": -1})
same("POST", "/api/runs", {"name": "x", "nmae": 1})
same("POST", "/api/runs", {"name": "x"}, kind="text/plain")
same("POST", "/api/runs", raw=b"{not json")
same("POST", "/api/runs", {"name": "x", "code": "1bad"})
code, run = same("POST", "/api/runs", {"name": "Swift Compare run", "goal": " See both boards agree ", "budgetUsd": 3.5, "maxParallel": 2, "notDoing": "nothing"})
rid, rc = run["id"], run["code"]
same("POST", "/api/runs", {"name": "Second", "code": rc})
same("POST", "/api/runs", {"name": "Swift Compare run"})
T = f"/api/runs/{rc}/tasks"
same("POST", T, {"tasks": []})
same("POST", T, {"tasks": [{"key": "a b", "title": "t", "needs": ["claude-code"]}]})
same("POST", T, {"tasks": [{"key": "a", "title": " ", "needs": ["claude-code"]}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": []}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t"}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": ["claude-code"], "deps": ["zz"]}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": ["claude-code"], "deps": ["b"]}, {"key": "b", "title": "t", "needs": ["claude-code"], "deps": ["a"]}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": ["claude-code"], "area": "x" * 30}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": ["claude-code"], "reviews": "a"}]})
same("POST", T, {"tasks": [{"key": "a", "title": "t", "needs": ["claude-code"], "extra": 1}]})
same("POST", T, {"tasks": [
    {"key": "plan", "title": " Plan it ", "needs": ["claude-code", "claude-code"], "estimateMin": 5, "area": "Core"},
    {"key": "build", "title": "Build it", "needs": ["claude-code"], "deps": ["plan"], "estimateMin": 20, "priority": "low", "area": "Core"},
    {"key": "check", "title": "Check it", "needs": ["claude-code"], "deps": ["build"], "reviews": "build", "priority": "high"},
    {"key": "docs", "title": "Write it up", "needs": ["claude-code"], "deps": ["plan"], "info": "words", "model": "claude-haiku-5-5"},
    {"key": "radar", "title": "Needs what is not there", "needs": ["no-such-api"]},
    {"key": "local", "title": "Needs a key", "needs": ["claude-api"], "estimateMin": 2.5},
]})
same("POST", T, {"tasks": [{"key": "plan", "title": "again", "needs": ["claude-code"]}]})
same("GET", f"/api/runs/{rid}")
same("GET", f"/api/runs/{rc}/ready")
P = f"/api/tasks/{rc}-"
same("POST", P + "build/claim", {"agent": "a1"})
same("POST", P + "radar/claim", {})
same("POST", P + "plan/claim", {"agent": "planner", "model": "claude-opus-5-6", "x": 1})
same("POST", P + "plan/claim", {"agent": "planner", "model": "claude-opus-5-6"})
same("POST", P + "plan/claim", {"agent": "other"})
same("PATCH", P + "plan", {"progress": 101})
same("PATCH", P + "plan", {"etaMin": -1})
same("PATCH", P + "plan", {"progress": 40, "etaMin": 3, "log": "Half way"})
same("PATCH", P + "plan", {"area": "Elsewhere"})
same("PATCH", P + "plan", {"title": "  "})
same("PATCH", P + "plan", {"links": [{"label": "x", "url": "file:///etc/passwd"}]})
same("PATCH", P + "plan", {"files": [{"path": "relative.txt"}]})
same("PATCH", P + "plan", {"status": "review"})
same("PATCH", P + "plan", {"status": "done"})
same("PATCH", P + "plan", {"ask": "Is it right?", "options": ["yes", "no"]})
same("GET", f"/api/runs/{rid}")
same("PATCH", P + "plan", {"status": "review", "ask": "Is this plan right?", "options": ["yes", "no"], "result": "The plan"})
same("PATCH", P + "plan", {"status": "running", "log": "You: go on"})
same("POST", P + "plan/usage", {"inputTokens": 1000, "outputTokens": 500, "cacheReadTokens": 20000, "cacheWriteTokens": 300, "cacheWrite1hTokens": 10})
same("POST", P + "plan/usage", {"model": "who-knows", "inputTokens": 5})
same("POST", P + "plan/usage", {"inputTokens": -5})
same("POST", P + "plan/usage", {"costUsd": 0.5})
same("PATCH", P + "plan", {"status": "done", "result": "Planned", "files": [{"path": "/etc/hosts", "note": "look", "line": 3}, {"path": "~/.ssh/id_rsa"}, {"path": "/nope/none"}, {"path": "/tmp/"}]})
for i in range(5):
    same("GET", P + f"plan/files/{i}")
same("GET", P + "plan/files/x")
same("POST", P + "plan/files/2/reveal")
same("POST", P + "plan/files/9/reveal")
same("GET", f"/api/runs/{rc}/ready")
same("POST", P + "docs/claim", {"agent": "writer"})
same("POST", P + "docs/usage", {"inputTokens": 150000, "outputTokens": 1000})
same("POST", P + "build/claim", {"agent": "builder", "model": "claude-fable-5-2[1m]"})
same("PATCH", P + "build", {"status": "failed", "log": "It broke"})
same("PATCH", P + "build", {"status": "running"})
same("GET", f"/api/runs/{rid}")
same("PATCH", P + "build", {"status": "queued"})
same("POST", P + "build/claim", {"agent": "builder"})
same("PATCH", P + "build", {"status": "done"})
same("PATCH", P + "build", {"status": "done", "log": "You: fine"})
same("POST", P + "check/claim", {})
same("POST", P + "check/claim", {"agent": "Builder"})
same("POST", P + "check/claim", {"agent": "fresh-eyes"})
png = bytes.fromhex("89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c6360000002000001e221bc330000000049454e44ae426082")
same("PUT", P + "check/images/shot.png", raw=png, kind="image/png")
same("PUT", P + "check/images/bad%20name.png", raw=png, kind="image/png")
same("PUT", P + "check/images/empty.png", raw=b"", kind="image/png")
same("GET", P + "check/images/shot.png", text=True)
same("GET", P + "check/images/other.png")
same("PATCH", P + "check", {"status": "done"})
same("PATCH", P + "docs", {"status": "cancelled"})
same("GET", f"/api/runs/{rc}/handoff", text=True)

# ---- stop the line
same("POST", f"/api/runs/{rc}/stop", {"reason": " "})
same("POST", f"/api/runs/{rc}/stop", {"reason": "Tests are red", "by": "checker"})
same("POST", f"/api/runs/{rc}/stop", {"reason": "again"})
same("POST", P + "local/claim", {"agent": "x"})
same("GET", f"/api/runs/{rid}")
same("POST", f"/api/runs/{rc}/resume")
# Everything at once. Never with "hard": the boards hold copies of real sessions, and that would interrupt their terminals.
same("POST", "/api/stop", {})
same("POST", "/api/stop", {"reason": " "})
same("POST", "/api/stop", {"reason": "x", "more": 1})
same("POST", f"/api/runs/{rc}/stop", {"reason": "Stopped by itself", "by": "checker"})
same("POST", "/api/stop", {"reason": "  The build is broken  ", "by": " owner "})
same("GET", "/api/board")
same("POST", "/api/stop", {"reason": "again"})
same("POST", "/api/resume")
same("GET", "/api/board")
same("POST", "/api/resume", {})
same("POST", f"/api/runs/{rc}/resume")
same("PATCH", f"/api/runs/{rc}", {"name": " Renamed ", "goal": "g", "code": "zq9", "notDoing": "n"})
rc = "ZQ9"
same("PATCH", f"/api/runs/{rc}", {"code": runs[0]["code"] if runs else "JOBS"})
same("PATCH", f"/api/runs/{rc}", {"name": ""})

# ---- sessions, notes, leases, jobs
S = "cmp-session-1"
same("PUT", f"/api/sessions/{S}", {"id": "x", "project": "-Users-someone-Documents-git-thing", "uses": [{"model": "claude-opus-5-6", "inputTokens": 10, "outputTokens": 20, "cacheReadTokens": 5}, {"model": "mystery", "inputTokens": 1}],
                                   "contextTokens": 300000, "baseTokens": 20000, "tasks": {f"{rc}-local": 5, f"{rid}-radar": 7}, "mail": "thing/code@main", "repo": "thing", "branch": "main", "cwd": "/tmp/thing/", "calls": 3})
same("PUT", f"/api/sessions/{S}.agent-abc", {"id": "x", "parent": S, "named": [f"{rc}-local", f"{rc}-local"], "brief": "Do the thing"})
same("PUT", "/api/sessions/bad%20id", {"id": "x"})
same("PUT", f"/api/sessions/{S}2", {"id": "x", "rex": "nonsense"})
same("PUT", f"/api/sessions/{S}2", {"id": "x", "contextTokens": -1})
same("PUT", f"/api/sessions/{S}2", {"id": "x"}, kind="text/plain")
same("GET", "/api/agents")
same("GET", f"/api/tasks/{rc}-local/agents")
same("POST", f"/api/sessions/{S}/notes", {"text": ""})
same("POST", f"/api/sessions/{S}/notes", {"text": " Please look at this ", "task": f"{rc}-local"})
same("POST", f"/api/sessions/{S}.agent-abc/notes", {"text": "hi"})
same("POST", f"/api/sessions/{S}/type", {"text": "hi"})
same("POST", f"/api/sessions/{S}.agent-abc/type", {"text": "hi"})
same("GET", f"/api/sessions/{S}/screen")
same("POST", f"/api/sessions/{S}/open")
same("POST", f"/api/sessions/{S}.agent-abc/open")
same("GET", f"/api/sessions/{S}/tail")
same("GET", "/api/agents")
same("POST", f"/api/sessions/{S}/notes/take")
same("POST", f"/api/sessions/{S}/notes/take")
same("GET", f"/api/sessions/{S}/notices")
same("PUT", f"/api/sessions/{S}.agent-abc", {"id": "x", "parent": S, "named": [f"{rc}-local"], "ended": True})
same("PUT", f"/api/sessions/{S}", {"id": "x", "ended": True, "tasks": {f"{rc}-local": 5}})
same("POST", f"/api/sessions/{S}/notes", {"text": "too late"})
same("GET", "/api/board")

L = "/api/leases"
same("POST", L, {"holder": "one", "paths": []})
same("POST", L, {"holder": "one", "paths": ["relative"]})
same("POST", L, {"holder": "one", "paths": ["/a/../b"]})
same("POST", L, {"holder": "bad holder!", "paths": ["/a"]})
same("POST", L, {"holder": "one", "paths": ["/a"], "minutes": 0})
same("POST", L, {"holder": "one", "paths": ["/cmp/a.txt", "/cmp/dir/", "/cmp/a.txt"], "name": "first", "task": "X-1"})
same("POST", L, {"holder": "two", "paths": ["/cmp/b.txt", "/cmp/a.txt"]})
same("POST", L, {"holder": "two", "paths": ["/cmp/dir/inner/file"]})
same("POST", L, {"holder": "two", "paths": ["/cmp/"]})
same("POST", L, {"holder": "two", "paths": ["/cmp/b.txt"], "minutes": 240})
same("GET", L)
same("POST", L + "/release", {"holder": "one", "paths": ["/cmp/a.txt"]})
same("POST", L, {"holder": "two", "paths": ["/cmp/a.txt"]})
same("POST", L + "/release", {"holder": "two"})
same("POST", L + "/release", {"holder": "one"})
same("GET", L)

same("POST", "/api/jobs", {"title": ""})
same("POST", "/api/jobs", {"title": "A small job from the comparison", "info": "details", "priority": "high"})
same("POST", "/api/jobs", {"title": "Another"})
same("GET", "/api/runs/JOBS")

same("POST", "/api/apis", {"id": "bad id", "name": "x", "kind": "manual"})
same("POST", "/api/apis", {"id": "cmp-url", "name": "x", "kind": "url"})
same("POST", "/api/apis", {"id": "cmp-manual", "name": "By hand", "kind": "manual", "available": True})
same("POST", "/api/apis", {"id": "cmp-env", "name": "Env", "kind": "env", "target": "HOME"})
same("POST", "/api/apis", {"id": "cmp-url", "name": "Nothing there", "kind": "url", "target": "http://127.0.0.1:9/none"})
same("POST", "/api/apis", {"id": "cmp-cmd", "name": "Missing", "kind": "command", "target": "no-such-program-here"})
same("GET", "/api/board")
for a in ("cmp-url", "cmp-manual", "cmp-env", "cmp-cmd", "cmp-none"):
    same("DELETE", f"/api/apis/{a}")

# ---- example, archive, restore, delete
code, ex = same("POST", "/api/example")
same("GET", f"/api/runs/{ex['id']}")
same("GET", f"/api/runs/{ex['code']}/handoff", text=True)
same("POST", f"/api/runs/{ex['id']}/archive")
same("DELETE", f"/api/runs/{ex['id']}")
same("DELETE", f"/api/runs/{ex['id']}")
same("PATCH", f"/api/tasks/{rc}-local", {"status": "cancelled"})
same("PATCH", f"/api/tasks/{rc}-radar", {"status": "cancelled"})
same("POST", f"/api/runs/{rc}/archive")
same("GET", f"/api/runs/{rc}")
same("POST", f"/api/archive/{rc.lower()}/restore")
same("POST", f"/api/archive/{rc}/restore")
same("GET", f"/api/runs/{rc}")
same("DELETE", "/api/runs/JOBS")
same("DELETE", f"/api/runs/{rc}")
same("GET", "/api/board")
same("GET", "/api/board", kind=None)

# ---- random steps on a run of its own: whatever order things happen in, both must say the same
import random
steps = int(sys.argv[3]) if len(sys.argv) > 3 else 400
for seed in range(4):
    rnd = random.Random(seed)
    _, run = same("POST", "/api/runs", {"name": f"Random walk {seed}", "maxParallel": rnd.randint(1, 4)})
    keys = [f"k{i}" for i in range(8)]
    same("POST", f"/api/runs/{run['id']}/tasks", {"tasks": [
        {"key": k, "title": f"Task {k}", "needs": [rnd.choice(["claude-code", "claude-code", "claude-api", "nope"])], "deps": rnd.sample(keys[:i], min(i, rnd.randint(0, 2))),
         "priority": rnd.choice(["high", "normal", "low"]), **({"estimateMin": rnd.choice([1, 5, 12.5])} if rnd.random() < 0.6 else {}), **({"reviews": rnd.choice(keys[:i])} if i and rnd.random() < 0.2 else {})}
        for i, k in enumerate(keys)]})
    for _ in range(steps // 4):
        t = f"/api/tasks/{run['code']}-{rnd.choice(keys)}"
        pick = rnd.random()
        if pick < 0.2:
            same("POST", t + "/claim", {"agent": rnd.choice(["ann", "bo", "cy", ""])})
        elif pick < 0.75:
            p = {}
            if rnd.random() < 0.6: p["status"] = rnd.choice(["queued", "running", "review", "done", "failed", "cancelled"])
            if rnd.random() < 0.3: p["progress"] = rnd.randint(0, 100)
            if rnd.random() < 0.2: p["etaMin"] = rnd.choice([0, 2, 30])
            if rnd.random() < 0.3: p["ask"] = rnd.choice(["", "Which one?"])
            if rnd.random() < 0.3: p["result"] = rnd.choice(["", "Did it"])
            if rnd.random() < 0.2: p["log"] = rnd.choice(["note", "You: yes"])
            if rnd.random() < 0.1: p["agent"] = rnd.choice(["ann", "bo"])
            if rnd.random() < 0.1: p["priority"] = rnd.choice(["high", "low"])
            same("PATCH", t, p)
        elif pick < 0.8:
            same("POST", t + "/usage", {"inputTokens": rnd.randint(0, 5000), "outputTokens": rnd.randint(0, 900), "model": rnd.choice(["", "claude-sonnet-5-6", "odd"])})
        elif pick < 0.85:
            same("POST", f"/api/runs/{run['id']}/" + rnd.choice(["stop", "resume"]), {"reason": "because"} if rnd.random() < 0.8 else None)
        elif pick < 0.93:
            same("GET", f"/api/runs/{run['id']}")
        else:
            same("GET", f"/api/runs/{run['id']}/ready")
    same("GET", f"/api/runs/{run['id']}/handoff", text=True)
    same("POST", f"/api/runs/{run['id']}/archive")
    same("DELETE", f"/api/runs/{run['id']}")
same("GET", "/api/board")

print(f"{done} requests, {bad} answered differently")
sys.exit(1 if bad else 0)
