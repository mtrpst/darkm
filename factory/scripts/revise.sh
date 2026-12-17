#!/bin/sh
# Fix what the review found, then review the change again. The agent that made
# the fixes does not judge them: the fresh review's verdict is the one that
# counts. When the review asked for nothing, no agent runs.
set -e
[ "$(darkm verdict)" = revision_needed ] || exit 0
darkm agent revise
mv "$DARKM_DIR/review.json" "$DARKM_DIR/first-review.json"
darkm agent review
darkm verdict
