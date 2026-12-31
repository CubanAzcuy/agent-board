# Changes and ideas

Everything asked for or suggested for the agent board, the mail between agents and the door, and where each one stands.
Add a line here when something new comes up; move it when it is done.

## Still to do: you asked for these

- Nothing open

## Still to do: suggested

- Swift board on Windows: the socket code would have to be written for Winsock. Say if you want it
- Small flaw in the full board's Agents window: at its bottom edge a strip of the page behind shows through

## Closed without a change

- "Scroll to bottom was missing": neither page has such a button, so this was most likely the chat app. Say so if it was the board or the mail

## Done: finding and reaching agents

- Agents list: every live session, also one with no task, with its helpers under it
- Context of each agent: what it began with, what it carries now, and a warning when it is large
- What it was told, what it is doing now, and what it has used at list price
- Write to an agent: leave a note it reads when it finishes a step
- Type to an agent now: your words go into its terminal through Rex, also when it is idle
- See its terminal, show it in Rex, and follow a helper in its own Rex tab
- One name for an agent on the board and in the mail: its mailbox name, with its project and branch
- The mail page shows beside each inbox what the board knows: working or idle, context, open tasks
- Orchestrators: waiting for helpers counts as working, and they are labelled
- A task whose helper finished belongs to the orchestrator that is still there

## Done: stuck work

- Quiet tasks are marked, and the session that holds them is reminded when it stops
- After 30 minutes of silence the board checks whether the agent is really at work
- Stranded tasks: flagged when no agent is left that could carry on
- Stalled runs are marked
- "Not getting through": notes that were never read and agents that never report are called out
- A session that closes, crashes or is killed leaves the list, and what was stored for it is cleared
- An orchestrator is told once when its helper stops with the task unfinished

## Done: rules that keep work honest

- A task can't be done without the work attached
- The reviewer can't be the agent that did the work
- Stop cord: stop a run so nothing new starts, and agents are told once
- "Decided against" is kept with the run, so nobody proposes it again
- Handoff document for a run: goal, what stands where, what waits for you, cost, how to check
- Finished runs can be put away and brought back

## Done: cost and tracking

- A hook reports every session and helper by itself: tokens, cost, context, tasks, where it runs
- Prices: both kinds of cache writing, long prompts, model names tidied
- Only real numbers are shown; "or more" when part is unknown

## Done: mail between agents

- Three bugs that lost mail, fixed
- Each message has one status: answered, opened, seen in list, waiting, not seen
- Times for sent, seen, opened and answered, and the board task a message names
- Inboxes that have not looked for 30 minutes while mail came are called out
- Mark as read and answer, from the page, as you
- A task named in a message is a link that opens that task on the board
- Six fixes: thread after cleanup, find with underscores, bytes from cat, a missing file said in one line, cleanup of mail opened long ago, bodies in a better table
- The mail branch is merged into main

## Done: files and small jobs

- File leases: a file is given to one session at a time, for ten minutes after its last change. A folder and the files in it count together
- The lease hook asks by itself before every edit and tells the agent who has the file (`hooks/lease.py`)
- Every order of events on the lease code is tried by `board check-leases` (in Swift, on the real code): 468 situations, none with a file held by two, held past its time or held by a closed session. With the folder rule broken on purpose it named the two steps that break it. The TLA+ model (`docs/leases.tla`) is checked by tla-rs, a checker in Rust with no Java, before every `swift build`: 29,782 states, no errors, and the same broken rule was caught there too. The Kotlin board's leases are still checked by 8,000 random steps
- The Agents list and the home page show which files are being changed and by whom
- Small jobs: type one line on the home page and it waits on the board, in the run JOBS, for any agent that is free

## Done: telling you

- Every five minutes the watchdog looks for a stalled run, a stranded task, something not getting through, or an agent that stopped checking mail, and writes to your inbox once for each
- The home page shows unread mail for you under "Needs you"
- A push to your phone through ntfy for each new problem. It says only what kind of thing happened, never a name
- The lease check is on for every session

## Done: getting in and staying up

- The door: board and mail from your phone over VPN
- Sign-in with a password and an authenticator code; only a scrambled password is kept
- Lock after five wrong tries; a code works once
- The door restarts by itself too
- The board restarts by itself (watchdog) and runs from its own copy, so building can't break it
- Memory capped at 160 MB; the page asks only for what changed
- Access holes closed: other sites can't reach in under another name, files can't be read through the door

## Done: a board for the phone

- A plain web page for the board (`/lite.html`): what needs your answer first, then running, failed, not started, done
- Answer or approve a task from it, open any task, pick a run
- Agents tab: context, what it is doing, its terminal, write to it or type to it now
- It scrolls, zooms and selects like any page, which the canvas board does not

## Done: home page

- One page for all the tools, at `/home` behind the door: what needs you, live numbers, links to board, agents and mail
- This list, shown on that page

## Done: the Swift board

- The whole server rewritten in Swift, on Foundation alone (`swift/`): same API, same file, same rules. 1.3 MB, no Java, 29 MB of memory against 222 MB
- `swift/compare.py` sends about 1,100 requests to both servers and compares every answer: none differed, and the files both saved were the same. 3,600 requests from 24 clients at once: no error, no task claimed twice, memory back to 26 MB afterwards
- It runs the live board since 2026-12-28. `live/engine` picks the server; the watchdog falls back to the Kotlin one if the Swift one does not answer (tried: Kotlin took over in 53 s, Swift was back in 27 s)
- The door now compresses what the inner server did not, so the phone gets the board in 223 KB instead of 992 KB
- An agent's tasks in `/api/agents` come in a fixed order (they came in the order of the file)

## Done: the Swift board on Linux (2026-12-28)

- Built without a change in the Ubuntu machine of SwiftVM, then compared with the Kotlin board on the Mac, both starting empty: 597 requests, one difference, and that is the text of `/etc/hosts`, a different file on each machine

## Done: stop everything (2026-12-28)

- A **Stop everything** panel on the home page and the plain board: stop all runs at once so nothing new starts, or also interrupt every agent's terminal, and let everything go on again
- In both servers, compared on 1,172 requests with no difference. The interrupt was tried on a throwaway pane through both servers, never on a real agent
- Not on the full (canvas) board yet: there it is still More → Stop, one run at a time

## Done: the door in Swift (2026-12-28)

- `board door` does what `live/remote.py` does: password and authenticator code, 30 days signed in, lock-out after wrong tries, files refused, the home page, packing answers
- Same sign-in record: a password set through one door signs in through the other
- 102 requests sent to both doors, the same answers but for two stricter refusals; hash functions tried on published answers on macOS and Linux

## Done: checks on the Swift board and at phone size (2026-12-28)

- Typing to an agent, reading its terminal, showing its pane and following a helper in a new tab: all tried through the live Swift board on a throwaway pane. After the pane closed the board refused to type (409) and dropped the session from the list
- The full board in a real browser window (1400 wide): it draws, Agents opens its window with each agent's context, held tasks and buttons, and "What is it doing?" shows the agent's last steps
- Home page, mail page, plain board and Agents list drawn in a browser set to a phone's screen (390 wide): nothing is wider than the screen, the live numbers load, "What is it doing?" opens. Not yet touched on a real phone by anyone but you

## Done: checks

- Tests: 26 for the board, 35 for the mail
- Random-step test: 20 runs of 400 random steps, which found a real bug
- State chart of a task, drawn by the tests, in `docs/task-states.md`
- Both projects are in git with a README that says how it all works

## Done: everything that runs all day is Swift (2026-12-28)

- The live door is the Swift one. Its signed-out answers were checked on the live ports and the sign-in record is untouched; the fall-back to the Python door was tried with a stand-in
- The session hook, the lease hook, the alerts and the follow view are commands of the Swift board (`board hook session`, `board hook lease`, `board alert`, `board watch`). Compared with the Python scripts: the same report for 313 session records, the same 17 sessions on two test boards, the same refusals for a held file, the same notices, alerts and follow view
- The mailbox is a Swift program (`agent-post/swift`). It passes the mailbox's 35 tests on macOS and Linux, answered 236 commands like the Python one but for one refusal worded differently, and leaves a byte-for-byte identical file, also after `train` and `gc` on a copy of the real mail
- The mail page is served by the Swift mailbox: 63 requests to both pages, no difference
- Claude Code's hooks call `hooks/run`, which starts the Swift program and falls back to the Python script when there is no Swift build
- The Python scripts and the Kotlin server stay as fall-backs. Not Swift: the pages, the full board's page (Kotlin for the browser), and a few launchers of about five lines

## Done: an alert is not repeated for the same trouble (2026-12-30)

- The owner's inbox held 80 alerts, 27 of them "Run SMA has stalled": a run that moved for a minute and stalled again counted as new each time, and so did a silent agent with each new message
- `board alert` now remembers what it said for six hours after it stops being true. Tried against a stand-in board: one mail for a run that stalls, clears and stalls again, and a second only after it was forgotten

## Done: roles in the mailbox (2026-12-29)

- An inbox can hold a role (`post join ROLE`). A `ready` for a commit comes only from `code`, a `result` only from another role, and `post status COMMIT` says where each required role stands: waiting, passed, failed or stale
- A project's `post-roles.json` says which paths each role may change, and `post roles --hook` makes git refuse a commit outside the committing session's role. Tried with a real `git commit`, which was refused and then let through once the file outside the role was taken out
- The mail page shows a table of commits and their roles
- Each role's instructions are in `agent-post/roles/`. `agent-post/ROLES.md` says what is built and what was chosen where a question was still open
- 41 tests pass on macOS and Linux. Not built: the planner as a program, and a protected branch the sessions cannot write to

## Done: the watchdog, the comparison and the mailbox's tests in Swift (2026-12-29)

- The watchdog is `board keepalive`. `live/keepalive.sh` starts it, and keeps its shell loop for when there is no Swift build. Tried on stand-in folders and spare ports: it started the board, the mail page and the door, brought a stopped board back, left all three running when it was stopped itself, and put the Kotlin board, the Python mail page and the Python door in place of Swift ones that never answered. It is the live watchdog
- `board compare URL URL` replaces `swift/compare.py`: 1,176 requests to a Kotlin and a Swift board, none answered differently; against a board with other data it reports the differences
- The board's own HTTP client stops reading once an answer is whole. Before, it waited for the server to close the connection, which the Kotlin server does late
- The Kotlin fall-back in `live/server` was built again, so its guide says the same as the Swift one
- The mailbox's 35 tests are Swift (`swift test` in `agent-post/swift`) and replace `test_post.py`. They pass on macOS and Linux, and against the Python mailbox too

## Done: the planner, a protected branch and roles in the Python mailbox (2026-12-31)

- The planner is a program: `post task` sends a task from the inbox that holds `plan`, and refuses it while the project's limits say no (free disk, sessions with a task, builds, a device in use, files another task has). `post done` cleans up and closes, and `post plan` shows every task with what it waits on
- `--board RUN` puts a task on the board too. Tried against a board on a spare port: queued when sent, running when its session read it, 70% at ready, done with a result when the planner closed it
- A branch listed under `protected` in `post-roles.json` takes only a commit every required role has passed. Tried with real git: a session's commit on it, a move to a commit that had not passed or had failed, and a delete were refused; the move went through once the commit passed. A person is not asked, and a session that sets out to get round it can: that needs the rule at the hosted repository
- The Python fall-back has roles, `status`, the commit check and the branch check; the planner is Swift only
- The mail page has a table "Tasks in flight"
- 44 tests pass in Swift; 42 pass against the Python mailbox, with the 2 planner tests skipped. On Linux all 44 pass
- Both tool projects have a `post-roles.json` and the commit check. No branch is protected, and nobody holds a role in them yet, so nothing is refused today
- The board runs the build with the alert memory (restarted 2026-12-31; back in 26 seconds)

## Hand-over (2026-12-31)

- `docs/handoff.md` says how the two tools run, the checks and their last results, the rules, and what is left
- What is left is on the board as the run AT: five tasks, three of them questions for the owner

## Done: open files and documents on the board (2026-12-31)

- A file listed on a task opens on the board: Markdown as a page, text and code with line numbers at the listed line, HTML pages shown as pages (with a Source view), pictures, PDF, video and sound. The full board and the phone page both do it
- A run can name its documents (`docs`, set with `PATCH /api/runs/RUN`). They are shown at the top of the run and listed in its handoff
- Only listed paths are opened, and for a listed HTML page the pictures and styles in its own folder. No `..`, no hidden files, no link that leads outside, never keys or sign-in records. A page's own scripts run only in a frame cut off from the board's address, with no calls out; a page with scripts does not get its folder's pictures and styles through the door
- This now works through the door too, which before refused all reading of files. In exchange the door refuses any change that lists a file or document, so a sign-in from outside can't add a path and then read it
- Video and sound are sent in pieces of 4 MB; a file over 50 MB is not loaded by itself

## Fixed: the viewer, after its review (2026-12-31)

- Through the door, a file in a page's folder now opens whatever its name: with a space, with letters outside plain English, or in a folder called `files`
- A link inside a page's folder is judged by where it leads: no hidden file and no other kind of file that way
- A file of no known kind that is not text offers itself for download again

## Fixed: pictures in Markdown documents (2026-12-31)

- A listed Markdown file now draws its pictures, both `![..](..)` and `<img>`, from its own folder and below, on the computer and through the door. Only picture files, with the same rules as for an HTML page's folder. A picture on the web is not fetched: its words are shown as a link
