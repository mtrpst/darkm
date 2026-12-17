#!/bin/sh
# Judge whether the pull request is safe to auto-merge under the merge policy.
# Runs without GitHub tokens so the judge is strictly local and read-only.
# Skips branches with no commits beyond the base branch or unaccepted reviews.
set -e
rm -f "$DARKM_DIR/merge-gate.json"
base_ref="${DARKM_BASE_REF:-origin/HEAD}"
ahead=$(git rev-list --count "$base_ref..HEAD")
if [ "$ahead" = 0 ]; then
  exit 0
fi
if [ -f "$DARKM_DIR/review.json" ] && [ "$(darkm verdict)" != accepted ]; then
  exit 0
fi
env -u GH_TOKEN -u GITHUB_TOKEN darkm agent merge-gate
darkm gate --tripwire --base "$base_ref"
