#!/bin/sh
# Checks the lease model (docs/leases.tla) with the Rust TLA+ checker tla-rs.
# Runs by itself before every build of the board (see Plugins/ModelCheck), and from build.sh.
# It keeps its own copy of tla-rs in tools/ (not in git), brings it up to date and builds it.
# TLA_RS_REF=v0.6.1 pins a version. --no-model skips the whole step.
set -e
cd "$(dirname "$0")/.."
PATH="$HOME/.cargo/bin:$PATH"
REPO=https://github.com/fabracht/tla-rs
TLA=tools/tla-rs/target/release/tla

[ -n "$BOARD_MODEL_DONE" ] && exit 0   # build.sh has just run it
[ "$1" = "--no-model" ] && { echo "model check: skipped, as asked"; exit 0; }

# "swift build" shuts its pre-build steps in a box: no network, no writing outside its own folder.
if mkdir -p tools 2>/dev/null && touch tools/.writable 2>/dev/null; then
  rm -f tools/.writable
  if command -v cargo >/dev/null 2>&1 && command -v git >/dev/null 2>&1; then
    if [ ! -d tools/tla-rs/.git ]; then
      git clone --quiet "$REPO" tools/tla-rs || echo "model check: could not fetch tla-rs"
    else
      git -C tools/tla-rs fetch --quiet --tags origin || echo "model check: could not reach the tla-rs repository, using the copy here"
    fi
    if [ -d tools/tla-rs/.git ]; then
      if [ -n "$TLA_RS_REF" ]; then
        git -C tools/tla-rs checkout --quiet "$TLA_RS_REF"
      else
        git -C tools/tla-rs checkout --quiet "$(git -C tools/tla-rs symbolic-ref --short refs/remotes/origin/HEAD | sed 's#^origin/##')"
        git -C tools/tla-rs merge --quiet --ff-only '@{u}'
      fi
      (cd tools/tla-rs && cargo build --quiet --release --locked --bin tla)
    fi
  elif [ ! -x "$TLA" ]; then
    echo "model check: skipped, Rust is not installed (https://rustup.rs)"; exit 0
  fi
elif [ -x "$TLA" ]; then
  echo "model check: using the tla-rs already built (this build may not fetch or build it: use swift/build.sh, or swift build --disable-sandbox)"
fi

if [ ! -x "$TLA" ]; then
  echo "model check: skipped, tla-rs is not built yet. Run swift/build.sh once"; exit 0
fi
echo "model check: tla-rs at $(git -C tools/tla-rs describe --tags --always 2>/dev/null || echo unknown)"
"$TLA" docs/leases.tla --config docs/leases.cfg
