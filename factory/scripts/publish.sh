#!/bin/sh
# Have agents/publish.md prepare the pull request. DarkM validates and pushes
# the branch when the agent calls darkm pr create.
set -e
base_ref="${DARKM_BASE_REF:-origin/HEAD}"
ahead=$(git rev-list --count "$base_ref..HEAD")
if [ "$ahead" = 0 ]; then
  [ -s "$DARKM_DIR/result.md" ] || echo "The work needed no change." > "$DARKM_DIR/result.md"
  exit 0
fi
darkm agent publish
