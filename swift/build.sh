#!/bin/sh
# Builds the Swift board with everything checked:
#   1. the lease model, by model.sh (fetches, updates and builds tla-rs first)
#   2. the board itself
#   3. the same lease rules tried on the built code: board check-leases
# Plain "swift build" in this folder also runs step 1 by itself, with the tla-rs already built.
# --no-model skips step 1.
set -e
cd "$(dirname "$0")"
./model.sh "$@"
BOARD_MODEL_DONE=1 swift build -c release
.build/release/board check-leases
echo "built: swift/.build/release/board"
