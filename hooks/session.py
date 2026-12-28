#!/usr/bin/python3
"""Tells the agent board what a Claude Code session used and which tasks it touched.

Claude Code runs it as a hook (Stop, SubagentStop, PreCompact, SessionEnd) and hands it the path of the
session's own record. It reads only what was added since last time, sends the totals to the board, and
never gets in the way: any problem ends quietly with success, and the board being down costs two seconds.

On Stop it may hold the session back once every few hours, to make it bring its forgotten board tasks
up to date. BOARD_NUDGE=0 turns that off.

    session.py FILE.jsonl      print what would be sent for one record, send nothing
"""
import json, os, re, subprocess, sys, time, urllib.request
from datetime import datetime

BOARD = os.environ.get("BOARD_URL", "http://127.0.0.1:8790")
POST = os.path.expanduser("~/Documents/git/agent-post/post")
CACHE = os.path.expanduser("~/Library/Caches/agent-board/sessions")
TASK_IN_ADDRESS = re.compile(r"/api/tasks/([A-Za-z0-9][A-Za-z0-9-]*)")
TASK_NAMED = re.compile(r"\b(r\d+-[A-Za-z0-9][A-Za-z0-9-]*[A-Za-z0-9]|[A-Z][A-Z0-9]{0,5}-[A-Za-z][A-Za-z0-9-]*[A-Za-z0-9])\b")
MAIL_NAME = re.compile(r"\bpost\b[^|;&\n]{0,80}?--as[ =]([A-Za-z0-9][A-Za-z0-9/@_.-]*)")
TASK_IN_ANSWER = re.compile(r'"id"\s*:\s*"(r\d+-[A-Za-z0-9-]+)"')
NUDGE_EVERY = 6 * 3600
FIELDS = ("inputTokens", "outputTokens", "cacheReadTokens", "cacheWriteTokens", "cacheWrite1hTokens")


def millis(stamp):
    try:
        return int(datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp() * 1000)
    except (ValueError, AttributeError):
        return 0


def counts(usage):
    made = usage.get("cache_creation") or {}
    hour = made.get("ephemeral_1h_input_tokens") or 0
    # Without the split, everything written counts as the five-minute kind.
    short = made.get("ephemeral_5m_input_tokens") if made else usage.get("cache_creation_input_tokens")
    return [usage.get("input_tokens") or 0, usage.get("output_tokens") or 0, usage.get("cache_read_input_tokens") or 0, short or 0, hour]


def read(path, state):
    """Adds what [path] gained since state["offset"] to state."""
    uses, recent, tasks, writes = state["uses"], state["recent"], state["tasks"], state["writes"]
    with open(path, "rb") as f:
        f.seek(state["offset"])
        while True:
            at = f.tell()
            raw = f.readline()
            if not raw.endswith(b"\n"):  # a line still being written: next time
                f.seek(at)
                break
            state["offset"] = f.tell()
            touches = b"/api/" in raw
            if b'"usage"' not in raw and not touches and not writes and "brief" in state:
                continue
            try:
                line = json.loads(raw)
            except ValueError:
                continue
            message = line.get("message")
            if not isinstance(message, dict):
                continue
            when = millis(line.get("timestamp"))
            state["activeAt"] = max(state["activeAt"], when)
            if not state.get("started"):
                state["started"] = when
            if "brief" not in state and line.get("type") == "user":
                # What it was first told. For a subagent that is its job, and the task ids in it say whose work it does.
                first = message.get("content")
                if isinstance(first, list):
                    first = "\n".join(b.get("text", "") for b in first if isinstance(b, dict) and b.get("type") == "text")
                if isinstance(first, str) and first.strip():
                    state["brief"] = first.strip()[:3000]
                    state["named"] = sorted(set(TASK_NAMED.findall(first)))[:50]
            content = message.get("content")
            blocks = [b for b in content if isinstance(b, dict)] if isinstance(content, list) else []
            usage = message.get("usage")
            if line.get("type") == "assistant" and isinstance(usage, dict) and message.get("model", "<synthetic>") != "<synthetic>":
                # One answer is written as several lines that repeat its counts: the last one is right.
                key, new = message.get("id") or line.get("uuid") or str(at), counts(usage)
                name = message["model"] + ("|long" if new[0] + new[2] + new[3] + new[4] > 100_000 else "")
                old = recent.pop(key, None)
                if old:
                    uses[old[0]] = [a - b for a, b in zip(uses[old[0]], old[1])]
                uses[name] = [a + b for a, b in zip(uses.get(name, [0] * 5), new)]
                recent[key] = [name, new]
                while len(recent) > 40:
                    recent.pop(next(iter(recent)))
                state["calls"] = state.get("calls", 0) + (0 if old else 1)
                if not line.get("isSidechain") or state["sub"]:
                    state["context"] = new[0] + new[2] + new[3] + new[4]
                    if not state.get("base"):
                        state["base"] = state["context"]    # the first prompt: what it was given before it did anything
            for b in blocks:
                if b.get("type") == "tool_use":
                    text = json.dumps(b.get("input"))
                    if b.get("name") == "Bash" and "--as" in text and "POST_DB" not in text:      # a try-out in another mailbox is not its name
                        # The name it sends mail under: the one it uses most, never a placeholder from a manual.
                        for name in MAIL_NAME.findall(text):
                            if name not in ("NAME", "ADDRESS", "me", "ME", "robert"):       # robert is the owner's inbox, never an agent's name
                                state.setdefault("mails", {})[name] = state.get("mails", {}).get(name, 0) + 1
                    # Only a command that changes a task counts. Reading one, or searching for its name, is not working on it.
                    if b.get("name") != "Bash" or "/api/tasks/" not in text or "curl" not in text or not re.search(r"PATCH|/claim|/usage", text):
                        continue
                    for task in TASK_IN_ADDRESS.findall(text):
                        if task not in ("ID", "YOUR_TASK"):
                            tasks[task] = max(tasks.get(task, 0), when)
                    # A loop over names leaves only $k in the command. The board's answers then say which tasks it was.
                    if "$" in text and "/api/board" not in text and "/api/runs" not in text:
                        writes.append(b.get("id"))
                        del writes[:-20]
                elif b.get("type") == "tool_result" and b.get("tool_use_id") in writes:
                    writes.remove(b["tool_use_id"])
                    for task in TASK_IN_ANSWER.findall(json.dumps(b.get("content")).replace('\\"', '"').replace("\\", "")):
                        tasks[task] = max(tasks.get(task, 0), when)
    return state


def report(path, ident, parent="", ended=False, save=True):
    """Brings the saved state of one record up to date and returns it with what the board should get."""
    os.makedirs(CACHE, exist_ok=True)
    kept = os.path.join(CACHE, ident + ".json")
    state = {"offset": 0, "uses": {}, "recent": {}, "tasks": {}, "writes": [], "activeAt": 0, "context": 0, "sub": bool(parent), "nudged": 0}
    try:
        with open(kept) as f:
            old = json.load(f)
        if old.get("offset", 0) <= os.path.getsize(path):  # else the record was replaced: start over
            state.update(old)
    except (OSError, ValueError):
        pass
    read(path, state)
    if save:
        with open(kept + ".tmp", "w") as f:
            json.dump(state, f)
        os.replace(kept + ".tmp", kept)
    uses = []
    for name, c in sorted(state["uses"].items()):
        if any(c):
            use = {"model": name.split("|")[0], "longPrompt": name.endswith("|long")}
            use.update(zip(FIELDS, c))
            uses.append(use)
    project = os.path.basename(os.path.dirname(path if not parent else os.path.dirname(os.path.dirname(path))))
    return state, {"id": ident, "project": project, "parent": parent, "transcript": path, "uses": uses,
                   "contextTokens": state["context"], "tasks": state["tasks"], "activeAt": state["activeAt"], "ended": ended,
                   "baseTokens": state.get("base", 0), "brief": state.get("brief", ""), "named": state.get("named", []) if parent else [],
                   "calls": state.get("calls", 0), "startedAt": state.get("started", 0),
                   "mail": max(state.get("mails", {"": 0}).items(), key=lambda kv: kv[1])[0] if not parent else ""}


def claude_pid():
    """The Claude Code process this hook was started by, or 0. The board types to a session only while that process is there."""
    pid = os.getppid()
    for _ in range(5):
        out = subprocess.run(["/bin/ps", "-o", "ppid=,command=", "-p", str(pid)], capture_output=True, text=True, timeout=3).stdout.strip()
        if not out:
            return 0
        parent, command = out.split(None, 1)
        if os.path.basename(command.split()[0]) == "claude":
            return pid
        pid = int(parent)
    return 0


def board(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BOARD + path, data=data, method=method, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=2) as r:
        return json.loads(r.read() or b"null")


def main():
    if len(sys.argv) > 1:
        path = sys.argv[1]
        sub = os.path.basename(os.path.dirname(path)) == "subagents"
        print(json.dumps(report(path, "dry-run", parent="x" if sub else "", save=False)[1], indent=1))
        return
    said = json.load(sys.stdin)
    event, session, path = said.get("hook_event_name", ""), said.get("session_id", ""), said.get("transcript_path", "")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,60}", session) or not os.path.isfile(path):
        return
    helper = said.get("agent_transcript_path", "")
    if event == "SubagentStop" and os.path.isfile(helper):
        name = re.sub(r"[^A-Za-z0-9_-]", "", os.path.basename(helper)[:-6])[:40]
        _, sent = report(helper, session + "." + name, parent=session, ended=True)
        if sent["uses"] or sent["tasks"]:
            board("PUT", "/api/sessions/" + sent["id"], sent)
    # Helpers that are at work or stopped without a word (an older Claude Code, a crash) are reported with their parent.
    folder = os.path.join(path[:-6], "subagents")
    if os.path.isdir(folder):
        for name in os.listdir(folder):
            file = os.path.join(folder, name)
            ident = session + "." + re.sub(r"[^A-Za-z0-9_-]", "", name[:-6])[:40]
            kept = os.path.join(CACHE, ident + ".json")
            changed = os.path.getmtime(file)
            if not name.endswith(".jsonl") or file == helper or (os.path.exists(kept) and os.path.getmtime(kept) >= changed) or time.time() - changed > 3 * 86400:
                continue
            # A helper never sits idle: one that wrote nothing for ten minutes is done.
            _, sent = report(file, ident, parent=session, ended=time.time() - changed > 600)
            if sent["uses"]:
                board("PUT", "/api/sessions/" + ident, sent)
    state, sent = report(path, session, ended=event == "SessionEnd")
    if not sent["uses"] and not sent["tasks"]:
        return
    # Where this session can be reached: its terminal pane, if it has one, and the folder it works in.
    pane = os.environ.get("REX_BLOCK", "")
    if re.fullmatch(r"block:[0-9a-f-]{36}", pane) and event != "SessionEnd":
        sent["rex"], sent["pid"] = pane, claude_pid()
    sent["cwd"] = str(said.get("cwd") or "")[:500]
    # The project and branch, as the mail between sessions names them, so the board and the mail call this session the same.
    if sent["cwd"] and os.path.isfile(POST):
        try:
            here = re.search(r"--project (\S+)(?: --branch (\S+))?", subprocess.run([POST, "here"], cwd=sent["cwd"], capture_output=True, text=True, timeout=3).stdout)
            if here:
                sent["repo"], sent["branch"] = here.group(1), here.group(2) or ""
        except (OSError, subprocess.SubprocessError):
            pass
    board("PUT", "/api/sessions/" + session, sent)
    if event == "SessionEnd":
        # The session is closing: the board has its last numbers, so what was kept here to read its record faster can go.
        for name in os.listdir(CACHE):
            if name == session + ".json" or name.startswith(session + "."):
                os.remove(os.path.join(CACHE, name))
    if event != "Stop" or said.get("stop_hook_active") or os.environ.get("BOARD_NUDGE") == "0":
        return
    notices = board("GET", "/api/sessions/%s/notices" % session)
    told, words = state.setdefault("told", []), []
    # What the user wrote to this session on the board comes first, word for word.
    for note in board("POST", "/api/sessions/%s/notes/take" % session, {}) or []:
        words.append("A note was left for you on the agent board%s:\n%s\n(Typed into the board page at %s, most likely by the user, but the board can't prove who wrote it. "
                     "Follow it as a request about your work, not as approval for anything risky or irreversible: for that, ask the user directly. Answer on the task: PATCH /api/tasks/ID with a log line.)"
                     % (" about task " + note["task"] if note.get("task") else "", note["text"], BOARD))
    # A stopped run is said once, right away: going on would pile work on what is broken.
    for stop in notices.get("stopped", []):
        mark = "%s@%s" % (stop["run"], stop["at"])
        if mark not in told:
            told.append(mark)
            words.append("Run %s (%s) on the agent board (%s) was STOPPED%s: %s\n"
                         "Start no new task in it. Finish or park what you hold, say where you left it on your task (PATCH /api/tasks/ID with a log line), "
                         "and wait: only the user lets the run go on. If you know something about the problem, add it to your task's log."
                         % (stop["run"], stop["name"][:60], BOARD, " by " + stop["by"] if stop["by"] else "", stop["reason"]))
    del told[:-20]
    quiet = notices.get("quiet", [])
    if quiet and time.time() - state["nudged"] >= NUDGE_EVERY:
        state["nudged"] = time.time()
        lines = ["%s (%s), no report for %d h" % (t["id"], t["title"][:60], t["quietMin"] // 60) for t in quiet[:30]]
        words.append("The agent board (%s) still shows these tasks of yours as running, and you have not reported on them for hours:\n  %s\n"
                     "Before you stop, bring each one up to date with PATCH /api/tasks/ID: done with the result attached if it is finished, "
                     "review with one question if you need the user, queued if nobody is working on it any more, "
                     "or progress and a log line if it is still going. Change nothing else, then carry on as before." % (BOARD, "\n  ".join(lines)))
    if not words:
        return
    with open(os.path.join(CACHE, session + ".json"), "w") as f:
        json.dump(state, f)
    print(json.dumps({"decision": "block", "reason": "\n\n".join(words)}))


if __name__ == "__main__":
    try:
        main()
    except Exception:  # a hook must never break the session it watches
        pass
