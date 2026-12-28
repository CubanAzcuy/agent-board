#!/bin/sh
# Starts the agent board (8790) and the post page (8791) again if one of them has stopped. It never stops anything.
# Start it from a terminal, not from launchd: macOS does not let a launchd job into ~/Documents without a click at the Mac.
#   nohup ~/Documents/git/agent-board/live/keepalive.sh >/dev/null 2>&1 &
B=$HOME/Documents/git/agent-board; P=$HOME/Documents/git/agent-post; LOG=$HOME/Library/Logs/agent-keepalive.log
up() { curl -s -m 5 -o /dev/null "$1" || { sleep 10; curl -s -m 5 -o /dev/null "$1"; }; }
while true; do
  if ! up http://127.0.0.1:8790/api && ! pgrep -f "agent-board/.*/server/lib" >/dev/null; then
    echo "$(date '+%F %T') board was down: starting it" >> "$LOG"
    (cd "$B" && PORT=8790 nohup live/server/bin/server >> data/server.log 2>&1 &)
  fi
  if ! up http://127.0.0.1:8791/ && ! pgrep -f "post serve" >/dev/null; then
    echo "$(date '+%F %T') post page was down: starting it" >> "$LOG"
    (cd "$P" && nohup /usr/bin/python3 ./post serve >/dev/null 2>&1 &)
  fi
  sleep 20
done
