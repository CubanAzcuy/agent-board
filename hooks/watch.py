#!/usr/bin/python3
"""Follows one session's record and prints what it says and does, as it happens: `watch.py FILE.jsonl`. Ctrl-C ends it."""
import json, sys, time


def show(raw):
    try:
        line = json.loads(raw)
    except ValueError:
        return
    message = line.get("message")
    if line.get("type") != "assistant" or not isinstance(message, dict) or not isinstance(message.get("content"), list):
        return
    at = (line.get("timestamp") or "")[11:16]
    for b in message["content"]:
        if not isinstance(b, dict):
            continue
        if b.get("type") == "text" and b.get("text", "").strip():
            print("\n\033[1m%s UTC  said\033[0m\n%s" % (at, b["text"].strip()), flush=True)
        elif b.get("type") == "tool_use":
            given = b.get("input") or {}
            what = given.get("description") or given.get("file_path") or given.get("pattern") or given.get("command") or ""
            print("\033[2m%s UTC  did   %s %s\033[0m" % (at, b.get("name"), str(what).replace("\n", " ")[:200]), flush=True)


def main():
    path = sys.argv[1]
    print("Following %s\n" % path, flush=True)
    with open(path, "rb") as f:
        rest = b""
        while True:
            chunk = f.read(1 << 20)
            if not chunk:
                time.sleep(1)
                continue
            lines = (rest + chunk).split(b"\n")
            rest = lines.pop()
            for raw in lines:
                show(raw)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
