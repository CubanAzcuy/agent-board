#!/bin/sh
# The watchdog: starts the agent board (8790), the post page (8791) and the door (8792, 8793) again if one of them has stopped.
# It is the Swift program (live/board-swift keepalive, from swift/Sources/board/Keepalive.swift) when that has been built.
# The loop below does the same work without it, and KEEPALIVE_ENGINE=sh asks for the loop.
# Every five minutes it runs `board alert`, which writes to the owner's inbox when work stalls or an agent goes silent.
# The door is started only when live/door.address names the address it listens on.
# Start it from a terminal, not from launchd: macOS does not let a launchd job into ~/Documents without a click at the Mac.
#   nohup ~/Documents/git/agent-board/live/keepalive.sh >/dev/null 2>&1 &
B=$HOME/Documents/git/agent-board; P=$HOME/Documents/git/agent-post; LOG=$HOME/Library/Logs/agent-keepalive.log
[ -x "$B/live/board-swift" ] && [ "$KEEPALIVE_ENGINE" != sh ] && exec "$B/live/board-swift" keepalive
up() { curl -s -m 5 -o /dev/null "$1" || { sleep 10; curl -s -m 5 -o /dev/null "$1"; }; }
while true; do
  # live/engine says which board runs: "swift" (live/board-swift, built from swift/) or anything else for the Kotlin one.
  # If the Swift one does not answer after starting, the Kotlin one is started in its place: both read the same file.
  if ! up http://127.0.0.1:8790/api && ! pgrep -f "agent-board/live/server/li[b]" >/dev/null && ! pgrep -f "live/board-swif[t]$" >/dev/null; then
    if [ "$(head -1 "$B/live/engine" 2>/dev/null)" = swift ] && [ -x "$B/live/board-swift" ] && [ -f "$B/live/res/guide.txt" ]; then
      echo "$(date '+%F %T') board was down: starting it (swift)" >> "$LOG"
      (cd "$B" && PORT=8790 BOARD_RES="$B/live/res" nohup live/board-swift >> data/server.log 2>&1 &)
      sleep 8
      if ! up http://127.0.0.1:8790/api; then
        echo "$(date '+%F %T') the swift board did not answer: starting the kotlin one instead" >> "$LOG"
        pkill -f "live/board-swif[t]$"
        (cd "$B" && PORT=8790 nohup live/server/bin/server >> data/server.log 2>&1 &)
      fi
    else
      echo "$(date '+%F %T') board was down: starting it" >> "$LOG"
      (cd "$B" && PORT=8790 nohup live/server/bin/server >> data/server.log 2>&1 &)
    fi
  fi
  # The mail page: `post serve`, which is the Swift program once agent-post/swift/build.sh has built it. If that one does not answer, the Python one is started.
  if ! up http://127.0.0.1:8791/ && ! pgrep -f "post(\.py)? serve" >/dev/null; then
    echo "$(date '+%F %T') post page was down: starting it" >> "$LOG"
    (cd "$P" && nohup ./post serve >/dev/null 2>&1 &)
    sleep 3
    if ! up http://127.0.0.1:8791/; then
      echo "$(date '+%F %T') the post page did not answer: starting the python one instead" >> "$LOG"
      pkill -f "agent-post/live/pos[t] serve"
      (cd "$P" && POST_ENGINE=python nohup ./post serve >/dev/null 2>&1 &)
    fi
  fi
  # The door can only listen while its address exists: off the VPN it is tried again every round, and says so once an hour.
  # live/door-engine says which door runs: "swift" (live/board-swift door) or anything else for live/remote.py.
  # Both keep the same sign-in record, so whoever is signed in stays signed in. If the Swift one does not answer, the Python one is started.
  if [ -s "$B/live/door.address" ] && ! pgrep -f "live/remote.p[y]" >/dev/null && ! pgrep -f "live/board-swif[t] door [0-9a-f]" >/dev/null; then
    A=$(head -1 "$B/live/door.address" | tr -cd '0-9a-fA-F.:')
    N=$(date +%s)
    [ $((N - ${SAID:-0})) -ge 3600 ] && { echo "$(date '+%F %T') door was down: starting it on $A" >> "$LOG"; SAID=$N; }
    if [ "$(head -1 "$B/live/door-engine" 2>/dev/null)" = swift ] && [ -x "$B/live/board-swift" ] && "$B/live/board-swift" door check >/dev/null 2>&1; then
      (cd "$B" && nohup live/board-swift door "$A" >> "$HOME/Library/Logs/agent-door.out" 2>&1 &)
      sleep 3
      if ! curl -s -m 5 -o /dev/null "http://$A:8792/door"; then
        echo "$(date '+%F %T') the swift door did not answer: starting the python one instead" >> "$LOG"
        pkill -f "live/board-swif[t] door [0-9a-f]"
        (cd "$B" && nohup /usr/bin/python3 live/remote.py "$A" >> "$HOME/Library/Logs/agent-door.out" 2>&1 &)
      fi
    else
      (cd "$B" && nohup /usr/bin/python3 live/remote.py "$A" >> "$HOME/Library/Logs/agent-door.out" 2>&1 &)
    fi
  fi
  # Every five minutes: write to the owner's inbox about what has gone wrong since the last look.
  T=$(date +%s)
  if [ $((T - ${ALERTED:-0})) -ge 300 ]; then
    ALERTED=$T
    if [ -x "$B/live/board-swift" ]; then "$B/live/board-swift" alert >/dev/null 2>&1; else /usr/bin/python3 "$B/hooks/alert.py" >/dev/null 2>&1; fi
  fi
  sleep 20
done
