#!/bin/sh
# Builds the Swift board, with the checks that belong to it run first and last.
#
#   swift/build.sh            everything
#   swift/build.sh --no-model skip the model checker (no Rust needed)
#
# 1. The model checker tla-rs (https://github.com/fabracht/tla-rs, Rust, MIT OR Apache-2.0) is pulled to its newest state
#    and built, then run on docs/leases.tla. It lives in tools/tla-rs, which Git ignores: it is somebody else's program,
#    fetched and never kept here. This step is skipped, with a line saying so, when Rust (cargo) is not installed.
#    To stay on one version of it instead of the newest: TLA_RS_REF=v0.6.1 swift/build.sh
# 2. The board is built.
# 3. `board check-leases` tries every order of events on the lease code that was just built.
set -e
cd "$(dirname "$0")/.."
REPO=https://github.com/fabracht/tla-rs
if [ "$1" = "--no-model" ]; then
  echo "model check: skipped, as asked"
elif ! command -v cargo >/dev/null 2>&1 || ! command -v git >/dev/null 2>&1; then
  echo "model check: skipped, Rust is not installed (https://rustup.rs). The check on the code itself still runs below"
else
  mkdir -p tools
  if [ -d tools/tla-rs/.git ]; then
    git -C tools/tla-rs fetch --quiet --tags origin
  else
    git clone --quiet "$REPO" tools/tla-rs
  fi
  if [ -n "$TLA_RS_REF" ]; then
    git -C tools/tla-rs checkout --quiet "$TLA_RS_REF"
  else
    git -C tools/tla-rs checkout --quiet "$(git -C tools/tla-rs symbolic-ref --short refs/remotes/origin/HEAD | sed 's#^origin/##')"
    git -C tools/tla-rs merge --quiet --ff-only '@{u}'
  fi
  echo "model check: tla-rs at $(git -C tools/tla-rs describe --tags --always)"
  (cd tools/tla-rs && cargo build --quiet --release --locked --bin tla)
  tools/tla-rs/target/release/tla docs/leases.tla --config docs/leases.cfg
fi
(cd swift && swift build -c release)
swift/.build/release/board check-leases
echo "built: swift/.build/release/board"
