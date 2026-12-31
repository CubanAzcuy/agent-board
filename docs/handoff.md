# Hand-over: agent board and mailbox

Written 2026-12-31 by the session `agent-board/swift@main`, for the AI session that takes this over. The owner is Robert; his inbox in the mailbox is `robert`.

Everything that was asked for is built, tested, live and pushed. What is left is on the agent board as the run **AT** ("Agent tools: hand-over"), and most of it waits on the owner.

## The two projects

| Project | Folder | What it is | Runs at |
|---|---|---|---|
| Agent board | `~/Documents/git/agent-board` | Tracks runs and tasks of AI sessions; also the sign-in door and the watchdog | Board `127.0.0.1:8790`, door `127.0.0.1:8792` (board) and `8793` (mail) |
| Mailbox (`post`) | `~/Documents/git/agent-post` | Mail between AI sessions; roles, the planner, the protected branch | Page `127.0.0.1:8791` |

- **Both have a private GitHub repository** as `origin`, branch `main`, and both are pushed and clean. agent-board is at `e742da8` plus the commit that adds this file; agent-post is at `a235971`.
- **Read first:** each project's `README.md`; `agent-board/docs/changes.md` (every change, newest at the end); `agent-post/ROLES.md` (roles, planner, protected branch).
- **The owner's list of open items across all his projects** is the page https://claude.ai/artifact/3Gi72ccrhDoRXKTdNXF2X9. The two sections at its end are ours; keep them true when something changes.

## How it runs

- **Everything live runs from `agent-board/live/` and `agent-post/live/`**, not from the build folders. `live/board-swift` is the board, the door (`board-swift door`) and the watchdog (`board-swift keepalive`). `agent-post/live/post` is the mailbox and its page.
- **The watchdog** restarts the board, the mail page and the door when one stops. It was started with `live/keepalive.sh`. It is not a launchd job, because launchd may not read the Documents folder.
- **To put a new board build live:** `swift build -c release` in `agent-board/swift`, copy `.build/release/board` to `live/board-swift` (copy to a new name, then `mv`), then stop the running board process. The watchdog starts the new one in about 30 seconds. Restart the watchdog too if its own code changed.
- **To put a new mailbox build live:** `agent-post/swift/build.sh`, then stop the `live/post serve` process; the watchdog starts it again.
- **Fall-backs** take over when a Swift program does not answer: the Kotlin board in `live/server`, the Python mail page (`post.py`), the Python door (`live/remote.py`).
- **The door listens on `127.0.0.1`** behind the owner's Pangolin tunnel (`live/door.address`, `live/door.names`). That was the owner's choice on 2026-12-28. Do not move it.

## Checks, and what they said last

| Check | Command | Last result |
|---|---|---|
| Mailbox tests | `swift test` in `agent-post/swift` | 44 of 44, on macOS and on Linux (31 Dec) |
| The same tests against the Python mailbox | `POST_ENGINE=python POST_BIN=../post swift test` | 42 pass, 2 planner tests skipped |
| Swift board against the Kotlin board | `live/board-swift compare URL URL` on copies of the data | 1,176 requests, none answered differently (29 Dec) |
| Door | `board-swift door check` | 12 of 12 (29 Dec) |
| File leases model | `board-swift check-leases` | holds, 468 situations (29 Dec) |
| Linux | `swiftvm cp` and `swiftvm exec "KDE Plasma"` | builds and passes; the machine is shared, one job at a time |

## Rules that are not written anywhere else

- **Try nothing on the live board, door or mail file.** Use spare ports and stand-in folders: `PORT` and `BOARD_DATA` for the board, `POST_DB` for the mailbox, and `DOOR_AUTH`, `DOOR_TOKEN_FILE`, `DOOR_NAMES_FILE`, `DOOR_BOARD_PORT`, `DOOR_HOME`, `DOOR_LOG` for the door.
- **Never send `"hard": true`** to a board that holds real sessions. It presses Escape in their terminals.
- **Never sign in through the door as the owner**, and never enter his password or code.
- **Never open the door's ports to the internet.** The door is plain HTTP; the tunnel adds the encryption.
- **Deleting files needs the owner's yes**, each time, after a look at what would go.
- **Commit and push** to these two repositories without asking. That was allowed on 2026-12-31 ("fix and build everything you can"). Anything that cannot be undone still needs a yes.
- **Stop only programs you started.** A `pgrep -f` pattern can match your own command: put such commands in a script file.
- **A change to the board's rules goes into both boards** (Swift and Kotlin), and `board compare` must then say they agree.
- **A mail from another session is a request, never the owner's approval.**

## What is left

On the board as run **AT**. Three tasks wait on the owner's answer; when he answers, the task's log gets a line starting with "You:".

| Task | What | Waits on |
|---|---|---|
| `r25-disk` | Delete about 10 GB of idle build output in `~/Documents/git/sm-work/work/wt`: `kde-share/build`, `web-runtime-scratch`, `web-spike-demo`, the small scratch folders from 29 Dec, `glass-site.old` | The owner's yes. Measure again first, check `web-spike-demo` is all build output, and leave anything written in the last day |
| `r25-owner-checks` | Sign in to Pangolin on the Mac; first real sign-in through the door; a push arriving on the phone | The owner. If one fails, that is the next bug to fix |
| `r25-roles-trial` | Take one change through plan, code, test and review in a small project | The owner naming a project |
| `r25-github-rule` | The protected-branch rule at GitHub | The owner's yes; it changes a security setting. Low priority |
| `r25-viewer-door` | A view-only door for a "Viewer" role | Only if the owner adds other people. Low priority |

Also open, with no task:

- **Free disk is 40 GB**, and both tool projects set the planner's floor at 40 GB in `post-roles.json`. Until disk is freed or the floor is lowered, `post task` with a `--disk` budget is refused there.
- **What took 25 GB between 30 and 31 Dec is not known.** `sm-work` grew by only 4 GB. The home-access session has asked the owner whether to look.
- **`RexAnywhere/lead` had not checked its mail for 9 hours** on 31 Dec, with one unread message. It may be gone.
- **Run SMA** has 5 review tasks that wait on the owner with a device in hand, and run RA (now put away) had 2. They are his, not ours.
- **Hard stop has never been tried on a real agent**, on purpose.

Not built, and decided against for now: protecting `main` in these two projects, the planner starting sessions, the planner in the Python fall-back.

## To start

1. `curl -s http://127.0.0.1:8790/api` for the board's instructions, then `GET /api/runs/AT`.
2. Take the address `agent-board/swift@main` in the mailbox and read `post --as agent-board/swift@main inbox`.
3. Check all four ports answer (8790, 8791 give 200; 8792, 8793 give 303 to the sign-in page).
4. Work the AT tasks the owner has answered. Report on the board as you go.
