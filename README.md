# Agent board

[![License: Apache 2.0](https://img.shields.io/badge/license-Apache_2.0-blue)](LICENSE)
![State: experimental](https://img.shields.io/badge/state-experimental-orange)

See what your AI agents are doing on this computer: which tasks exist, who is on each one, what it has cost, what is waiting for you, and what has gone quiet. Agents fill it in through an HTTP API. You watch and answer on a web page.

> [!WARNING]
> **Vibe coded and highly experimental.** Almost all of this code was written by AI, directed by one person. It is not ready for real use:
> expect bugs, missing parts and changes that break your setup without notice.

| Where | What |
|---|---|
| `http://127.0.0.1:8790` | the board page |
| `http://127.0.0.1:8790/api` | the guide agents read: every call they can make |
| `data/board.json` | all runs and tasks, one file |
| `docs/task-states.md` | the rules a task follows, drawn by the tests |

## Files and documents

A file listed on a task (`files`) opens on the board, and so do the documents of a run (`docs`, shown at its top):
Markdown, code at a line, HTML pages, pictures, PDF, video and sound. Only listed paths are opened; a page's scripts are kept away from the board.
Through the door they can be read, and nothing new can be listed from outside.

## Start it

    ./board            # builds, starts the board and opens the page
    ./board desktop    # the desktop app; the board has to be running

To keep it running without a terminal, see [Running it all the time](#running-it-all-the-time).

Make a run on the page, press **More → Copy prompt for** the run, and paste it into Claude Code. The agent does the rest through the API.

## Words

- **Run**: one piece of work with a goal, like "Port the app to Android". It has a short code, like `SMA`.
- **Task**: one job inside a run, like `SMA-nav-bars`. It is queued, running, waiting for you (review), done, failed or cancelled.
- **Session**: one Claude Code conversation. The **main session** talks to you; a **helper** (subagent) is started by a session for one job.

## What the page shows

- **Columns**: To do, In progress, Needs you, Done. Click a card for everything about the task.
- **Needs you**: the agent asked one question. Answer it in the task, with a ready-made answer or your own words.
- **Top buttons**: one per run. Pick one, several or all. **Finished** lists runs that are complete, and runs you put away.
- **Bottom bar**: progress, time left, cost, how many are running, and warnings (see below).
- **More**: new run, the APIs agents can use, and per run: copy its prompt, stop it, put it away, delete it.

### A task's words for "is anybody working on this?"

| The card says | It means |
|---|---|
| Running | the agent reported in the last 10 minutes |
| No report for 25m | no report, but its session is busy: it is alive and forgot to say so |
| Checked: working, no report for 2h | after 30 minutes the board looked at the session itself: it is at work |
| Checked: working through 3 helpers | the session is an orchestrator waiting for its helpers, and they are at work. That counts as working |
| Checked: not working for 45m | the session has done nothing for that long. It can still be reached |
| Quiet for 15m | no report, and nothing is known yet about its session |
| Agent gone | its session has closed |
| **Stranded** | nobody is left who can carry on. Put it back in To do, or cancel it |

### Warnings in the bottom bar

- **Stopped**: somebody pulled the cord on this run (see [Stopping a run](#stopping-a-run)).
- **Stalled**: work is left that does not wait for you, and no agent has done anything for 30 minutes.
- **Stranded**: how many running tasks have no agent left.
- **Not getting through**: the queue to an agent is not working. Either a note you wrote has not been picked up for 15 minutes (it says whether the agent is idle, closed, or working with its hook off), or a session is working but its hook has been silent for over 2 hours, so its cost, context and notes are out of date. Restarting that session turns its hook on.

### Inside a task

- **The work**: the write-up, files (Open shows the file and what changed since the last commit), links and pictures.
- **Activity**: the newest log lines first.
- **Agents on this task**: the main session and each helper whose job names the task. For each one:
  - the context it **began with** and what it **carries now**, in tokens. "Large" means 250,000 or more: every turn rereads it.
  - what it was told (a helper's whole job, or how the session began)
  - **What is it doing?** shows the last things it said and did
  - **Write to this agent**: two ways to reach a main session
    - **Type it to the agent now**: typed into its terminal pane through Rex, as if you sat there. It works for an idle session too. Only offered when the session runs in a Rex pane and Claude Code is still running in it
    - **Leave a note**: waits on the board until the session next finishes a step
  - **See its terminal** shows what its pane shows. **Show in Rex** brings the pane to the front on the Mac
  - A helper has no terminal. **Follow it in a Rex tab** opens a tab that prints what the helper says and does as it happens
- **Facts** on the right: agent, model, time, cost, session, and the buttons to queue again, put back or cancel.

## How the numbers work

- **Can start**: every task it waits for is done, every API it needs passes its check, and the run is not stopped. A command check means installed, not signed in.
- **Time left**: what the agent said, else its pace so far, else the estimate. "At least" means some tasks have no estimate.
- **Cost on a task**: only what an agent reported for that task. Nothing reported shows as "not reported", never $0.
- **Cost of a session**: measured from the session's own record, at Claude API list prices (`shared/.../Pricing.kt`). It covers everything that session did, which may be more than one task. Claude plans are not billed this way, so read it as "what this would cost on the API".
- **Cache prices**: reading the cache costs a fraction of input. Writing it costs 1.25 times input for the 5-minute cache and 2 times for the 1-hour cache, which is what Claude Code mostly uses.

## Rules the board enforces

The full chart is in `docs/task-states.md`. The ones that matter day to day:

- **One agent per task.** A claim works only on a queued task, so two agents can't both start it.
- **Done needs the work.** "Done" is refused unless a result, file, link or picture is attached. You can still mark a task done yourself, and your yes to a review counts.
- **A review needs a question.** One clear question, with ready-made answers if possible.
- **Whoever did the work can't review it.** A task can name the task it reviews (`reviews`). The agent name that did the work can't claim it, and a review done by the same session is marked "not a second pair of eyes".
- **A stopped run starts nothing.**

## Stopping a run

When going on would pile work on something broken, anybody can stop the run: an agent through the API with a reason, or you with **More → Stop**. Then:

- no task in that run can start, and queued tasks show "Blocked" with the reason
- every session working in it is told once to finish or park what it holds
- running work is not killed
- only you let it go on: **More → Let it go on**

### Stopping everything

The home page and the plain board have a **Stop everything** panel, for when you do not want to pick runs one by one. It asks why, then offers:

- **Stop: nothing new starts**: every run with open work is stopped as above, with the one reason. Running work finishes. The call is `POST /api/stop {"reason","by"}`
- **Stop and interrupt every agent** (press twice): the same, and the board also presses Escape in every agent's terminal, which interrupts what it is doing, and types why and that it should wait for you. The call adds `"hard":true`. It reaches the main sessions that run in a Rex pane; helpers stop with the session that started them. Nothing is undone: a change half made stays half made
- **Let everything go on** (`POST /api/resume`): releases the runs stopped this way. A run that was stopped by itself stays stopped

The answer lists the runs it stopped and, for the hard stop, the sessions it interrupted and the ones it could not reach.

A run can also carry a **decided against** list (`notDoing`): what you rejected, so no agent builds it anyway.

## What runs in Swift

Since 2026-12-28 everything that runs all day is a Swift program built from `swift/` (and the mailbox from `agent-post/swift/`):

| Part | Swift | Kept as fall-back |
|---|---|---|
| Board server | `live/board-swift` | the Kotlin server in `live/server` |
| Door (sign-in for the phone) | `board door` | `live/remote.py` |
| Session hook and lease hook | `board hook session`, `board hook lease` | `hooks/session.py`, `hooks/lease.py` |
| Alerts to your inbox and phone | `board alert` | `hooks/alert.py` |
| Following a helper in a tab | `board watch FILE` | `hooks/watch.py` (the Kotlin board still uses it) |
| Mailbox and mail page | `agent-post/live/post` | `agent-post/post.py` |
| Watchdog | `board keepalive` | the shell loop in `live/keepalive.sh` |
| Comparing the two boards | `board compare URL URL` | none: it replaced `swift/compare.py` |
| The mailbox's tests | `swift test` in `agent-post/swift` | none: they replaced `test_post.py` |

Not Swift: the pages themselves (HTML, and the full board, which is Kotlin compiled for the browser), the fall-backs in the table, the Kotlin board's own tests, and a few launchers of five lines or so that pick between a Swift program and its fall-back (`hooks/run`, `live/keepalive.sh`, `agent-post/post`, `swift/build.sh`).

## The session hook

`board hook session` is what makes the board know about sessions (the Swift board's own program; `hooks/session.py` is the same thing in Python, kept for a computer without the Swift build). Claude Code runs it when a session finishes a step, when a helper stops, before a compact and when a session ends. It reads the session's own record and tells the board:

- real token counts and cost, never counted twice
- the context it began with and carries now
- which tasks it changed, and which tasks a helper's job names

When a session finishes a step it also hands over what is waiting for it:

- a note you wrote to it on the page
- "this run was stopped"
- "these tasks of yours have had no report for hours: bring them up to date" (at most every 6 hours)
- "your helper stopped and its task is still running"

Turn it on by adding this to `~/.claude/settings.json` under `"hooks"`, for each of `Stop`, `SubagentStop`, `PreCompact` and `SessionEnd`:

    [{"hooks": [{"type": "command", "timeout": 10,
      "command": "~/Documents/git/agent-board/hooks/run session 2>/dev/null || true"}]}]

`hooks/run` starts `live/board-swift hook session` when that program is there, and the Python script when it is not.

- `BOARD_NUDGE=0` keeps the reporting and turns the messages to sessions off.
- It keeps its place in each record in `~/Library/Caches/agent-board/sessions-swift/` (the Python one in `sessions/`). Delete that folder after changing what the hook measures.
- `board session FILE.jsonl` prints what would be sent for one record and sends nothing. On 2026-12-28 it printed the same as `hooks/session.py FILE.jsonl` for all 313 records tried, and both hooks left two test boards with the same 17 sessions.
- It never breaks a session: any problem ends quietly, and the board being down costs two seconds.

Each report also says where the session can be reached: its Rex pane (`REX_BLOCK`), the Claude Code process, its folder, and the name it sends mail under.

Two limits to know:

- A session only hears from the board when it finishes a step. An idle session hears nothing until it next works.
- A note from the page is delivered as a request. The board can't prove who typed it, so agents are told not to treat it as approval for anything risky.

## Handing a run over

`GET /api/runs/RUN/handoff` writes the run up in Markdown from what is on the board: the goal, what was decided against, where it stands, your open questions, running and stranded work, what was done with what is attached, files, and cost.

**More → Put away** takes a finished run off the board. It is written whole to `data/archive/RUN.json` with its handoff beside it, stays listed under **Finished**, and one click brings it back unchanged. This keeps the board small.

## Several runs at once

Each workflow is its own run. Agents only touch the run they were given or made. The API accepts `SMA` and `SMA-nav-bars` wherever it accepts `r3` and `r3-nav-bars`.

A task can say which part of the project it belongs to (`area`, like Android). The bar above the columns shows how far each area is. **Sort** changes the order of the cards.

## The plain board

`http://127.0.0.1:8790/lite.html` is the board as an ordinary web page, made for a phone: what needs your answer first, then what is running, failed, not started and done, and an Agents tab. You can answer and approve tasks and write to agents from it. It uses the same calls as the full board and needs nothing but a browser.

## Seeing and reaching the agents

**Agents** in the top bar lists every session that is still there, the most recently active first, with its helpers at work under it. `http://127.0.0.1:8790/#agents` opens it directly.

Each one shows where it works, whether it is working or idle, the context it began with and carries now, what it has used, the tasks it holds, and the same buttons as in a task: what it is doing, its terminal, write to it.

A session leaves the list when it closes. One that was killed or crashed is closed by the board when its process is gone, and a note it never read goes with it.

## Files and small jobs

**Leases** keep two sessions from changing the same file at once. A session asks for a file (`POST /api/leases`), gets it for ten minutes, and keeps it by changing it again. Anybody else who asks is told who has it and for how long. A folder (a path ending in `/`) and the files in it count together. A lease ends by itself, and a closed session holds nothing. Leases live in memory only: a restart of the board frees every file.

`board hook lease` does the asking by itself (`hooks/lease.py` is the same in Python). Add `~/Documents/git/agent-board/hooks/run lease` to `~/.claude/settings.json` as a `PreToolUse` hook on `Edit|Write|NotebookEdit`. It never refuses anything when the board is down, and never asks for a file in a temporary folder. `BOARD_LEASE=0` turns it off for one session.

`board check-leases` tries every order of events on them (see Tests), and `LeaseTest` checks the Kotlin ones with random steps: no file is ever in two hands, and a refused request changes nothing.

**Small jobs** need only a title: `POST /api/jobs {"title": "..."}`, or the box on the home page. They wait in a run of their own, JOBS, for any agent that is free.

## Running it all the time

`./board` rebuilds and runs in your terminal. To keep a build running on its own:

    ./gradlew :server:distTar
    mkdir -p live && tar xf server/build/distributions/server.tar -C live
    PORT=8790 nohup live/server/bin/server >> data/server.log 2>&1 &
    nohup live/keepalive.sh >/dev/null 2>&1 &

- `live/keepalive.sh` starts the watchdog: `live/board-swift keepalive` when that program is there, and its own shell loop when not (`KEEPALIVE_ENGINE=sh` asks for the loop). After a new `live/board-swift`, stop the watchdog and start it again to run the new one.
- The watchdog starts the board, the mail page and the door again if one has stopped: a part counts as stopped when it does not answer and nothing holds its port. All three are Swift programs now; for each, the watchdog starts the older one (Kotlin board, Python mail page, Python door) if the Swift one does not answer. It never stops anything. The door is started on the address in `live/door.address`.
- If `live/push.topic` holds a topic name, each new problem is also pushed to your phone through ntfy.sh (subscribe to that topic in the ntfy app). The push says only what kind of thing happened; names of runs, tasks, agents and files never leave this computer. Delete the file to turn pushes off.
- Every five minutes it runs `board alert` (`hooks/alert.py` when there is no Swift build), which writes to the `robert` inbox once for each new stalled run, stranded task, thing not getting through, or agent that stopped checking mail.
- Start these from a terminal, not from launchd: macOS does not let a launchd job into `~/Documents`.
- Don't run `./board` while this copy is up. They use the same port.
- To put a new build in: build, copy `data/board.json` somewhere, stop the running server, unpack over `live/server`, start it again. Rehearse on a copy of the data with another `PORT` and `BOARD_DATA` first.
- Memory is capped at 160 MB of Java heap in `server/build.gradle.kts`.

### The Swift board

`swift/` holds the same server written in Swift, on Foundation alone: same API, same `board.json`, same answers. It is one 1.3 MB program that needs no Java, and used 29 MB of memory where the Kotlin one used 222 MB on the same board.

    swift/build.sh
    cp swift/.build/release/board live/board-swift
    ./gradlew :server:processResources && rm -rf live/res && cp -R server/build/resources/main live/res
    echo swift > live/engine

- The lease model is checked before every build, without anyone asking. `swift build` runs `swift/model.sh` first (the package's `ModelCheck` plugin does that), which runs [tla-rs](https://github.com/fabracht/tla-rs) (a TLA+ model checker in Rust, no Java) on `docs/leases.tla` with `docs/leases.cfg`. If the model breaks a promise, the build stops.
- `swift build` does not let a pre-build step use the network or write outside its own folder. So a plain `swift build` checks with the tla-rs that is already built in `tools/tla-rs`, and skips the check with a note if there is none. Fetching the newest tla-rs and building it happens in `swift/build.sh` (or `swift build --disable-sandbox`). `swift/build.sh` then also builds the board and runs `board check-leases`. Run it the first time, and whenever you want the checker brought up to date.
- Without Rust the model step says so and is skipped; `--no-model` skips it on purpose; `TLA_RS_REF=v0.6.1` stays on one version. `tools/` is not in Git: the checker is somebody else's program. On 2026-12-28 on this Mac, with tla-rs at `5145a09e`: 29,782 different states, no errors, about 10 seconds, which is the time the check adds to every build. With the folder rule broken on purpose in a copy of the model, it reported `InvNoTwoHolders` broken in two steps (one takes `p/`, two takes `p/a`)
- `live/engine` says which board the watchdog starts: `swift`, or anything else (or no file) for the Kotlin one. To go back: `echo kotlin > live/engine` and stop the Swift board; the watchdog starts the other within a minute
- If the Swift board does not answer after starting, the watchdog starts the Kotlin one in its place and says so in `~/Library/Logs/agent-keepalive.log`
- `BOARD_RES` names the folder with `guide.txt` and `web/` (the Kotlin build keeps them inside its jar). `HOST`, `PORT`, `BOARD_DATA` and `BOARD_TOKEN` mean the same as for the Kotlin one
- It does not compress its answers. The door does that for whatever arrives unpacked, so the phone gets the same sizes
- What differs: how a broken request body is described (both answer 400, each in its language's own words). Nothing else is known to
- It builds and runs on macOS and on Linux (Ubuntu 26.04, arm64, Swift 6.4.4): there the comparison below gave the same answers as on the Mac. The terminal calls need Rex, so on a computer without it they answer 409. Windows would need the socket code in `Http.swift` written for Winsock; that is not done
- **Any change to the rules goes into both** (`server/.../Store.kt` and `swift/Sources/board/Store.swift`, and likewise `Planner`, `Model`, `Handoff`), and then `board compare` has to say they agree. See Tests

## Reaching it from another device

The board answers on this computer only. Two ways to reach it from elsewhere:

- **On your own network or VPN**: `board door ADDRESS` (in Python: `live/remote.py ADDRESS`) listens on `ADDRESS:8792` (board) and `ADDRESS:8793` (mail page). Signing in takes a password and a six-digit code from an authenticator app.
  - **First time**: open `http://ADDRESS:8792/door?token=TOKEN` (the token is in `live/remote.token`). Choose a password, add the key it shows to your authenticator, type one code. The token file is then deleted, so the link opens nothing
  - **After that**: `http://ADDRESS:8792/` asks for the password and a code, and keeps that device signed in for 30 days. `/door/out` signs it out, and `live/board-swift door signout` on this computer signs out every device
  - **What is kept** in `live/remote.auth.json`, readable by you only: a salted PBKDF2 hash of the password (never the password), the authenticator key, and a hash of each sign-in
  - Five wrong tries from one address lock signing in for that address for 5 minutes, then longer. A code works once
  - If `live/remote.auth.json` is damaged the door lets nobody in until `live/board-swift door reset`
  - **Lost the password or the phone**: on this computer run `live/board-swift door reset`, start the door again, and use the new setup link
  - It is plain HTTP: what you type is protected by the VPN, not by the door. Never put it on the internet. Of the files on the computer only those already listed on a task or a run can be read through it (see Files and documents), nothing new can be listed through it, and a session can't be registered through it: only sessions on this computer say which terminal pane they are
- **The door in Swift**: `board door ADDRESS` is the same door inside the Swift board's program (`swift/Sources/board/Door.swift`), with the same pages, rules and files, so `live/remote.py` is no longer needed. `board door reset` and `board door signout` do what the Python ones do.
  - It keeps the same `live/remote.auth.json`: each door signs in with the record the other one wrote, so switching signs nobody out
  - It is the door in use since 2026-12-28: `live/door-engine` says `swift`. Anything else in that file, or no file, and the watchdog starts `live/remote.py`. It also starts that one if the Swift door does not answer three seconds after starting (tried with a stand-in that never answers)
  - Its hash functions (SHA-256, SHA-1, HMAC, PBKDF2) are written out in `Hashes.swift`, so it needs Foundation only. `board door check` tries them on the published test answers, and the watchdog runs that before every start
  - Checked on 2026-12-28 against the Python door: 102 requests to each (setup, signing in, wrong tries, lock-out, signed out, files refused, pass-through, mail), all the same but two. A request that claims a body over 11 MB is dropped where Python answers 413, and an address starting `//` is refused with 400 where Python lets it through as `/`
  - On Linux it builds and passes its check, but leaves answers unpacked there unless zlib's headers are installed
  - **Home page**: `http://ADDRESS:8792/home` is where signing in lands. It says what needs you, gives live numbers, links to the board, the agents and the mail, and lists every change asked for or suggested (`docs/changes.md`)
- **On the internet**: set `HOST=0.0.0.0` and a long random `BOARD_TOKEN`, put HTTPS in front, and visit `https://your-site/#token=YOUR_TOKEN`.

## Code

| Folder | What |
|---|---|
| `shared` | models, prices, what can start, time left (JVM and WebAssembly) |
| `app` | the page and the desktop app, in Compose Multiplatform |
| `server` | the API in Ktor. It also serves the page |
| `swift` | the same server in Swift, with the door, the hooks, the alerts and the follow view in the same program, the watchdog, and `board compare`, which checks the two servers give the same answers |
| `hooks` | `run`, which Claude Code calls as its hook, and the Python scripts it falls back to |
| `live` | scripts for a copy that runs all the time. Builds, tokens and backups in it are not in Git |
| `docs` | the task chart the tests draw |

## Tests

    ./gradlew :server:test :shared:jvmTest

- `ServerTest`: the API, one behaviour per test.
- `RulesTest`: every status step from every status, then 8,000 random steps with the promises in `docs/task-states.md` checked after each. It also draws that file: after changing the rules, copy `server/build/task-states.md` to `docs/`.
- `StrandedTest`: who can still carry on with a silent task, with a clock moved by hand.

**Every order of events on the leases.**

    swift/.build/release/board check-leases

Tries every order in which two agents can ask for files, give them back, close, open again and let time pass, on the board's own lease code, and stops at the first order that breaks a promise, printing the steps. It is the idea of a model checker such as TLA+'s, on the code itself. `docs/leases.tla` is the same rules as a TLA+ model, which `swift/build.sh` checks with tla-rs when Rust is installed. Run it after any change to the leases.

**The two servers against each other.** Start both on spare ports, each with its own copy of the same `board.json`, then:

    swift/.build/release/board compare http://127.0.0.1:8798 http://127.0.0.1:8797

It sends about 1,100 requests to both: everything on the board as it is, one run from start to end with every refusal on the way, sessions, notes, leases, small jobs, APIs, archive and restore, then four runs of random steps. Every status code and every answer must be the same, times aside. It never types into a terminal or opens a window: those calls are only tried on sessions that do not exist. `TIME_SLACK_MS` says how far apart the two clocks may be, for a board on another machine.

The mail between sessions is a separate tool: `~/Documents/git/agent-post`.

## License

[Apache License 2.0](LICENSE). [How to help](CONTRIBUTING.md) • [Code of conduct](CODE_OF_CONDUCT.md) • [Reporting a security problem](SECURITY.md)
