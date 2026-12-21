#!/bin/sh
# Clone the job's repository into the workspace and switch to the job's branch.
# A job that is run again after a lost runner goes on from what it pushed.
set -e
delay="${DARKM_CLONE_RETRY_DELAY:-2}"
attempt=1
while true; do
  status=0
  if [ "${DARKM_PROVIDER:-github}" = "azure_devops" ]; then
    azure-git clone --quiet "$DARKM_REPO_URL" . || status=$?
  else
    gh repo clone "$DARKM_REPO" . -- --quiet || status=$?
  fi
  if [ "$status" -eq 0 ]; then
    break
  fi
  if [ "$attempt" -ge 3 ]; then
    exit "$status"
  fi
  echo "checkout: clone failed (attempt $attempt of 3); retrying in ${delay}s" >&2
  sleep "$delay"
  find . -maxdepth 1 ! -name . -exec rm -rf -- {} +
  attempt=$((attempt + 1))
  delay=$((delay * 2))
done
if [ -n "${DARKM_BASE_BRANCH:-}" ]; then
  if ! git fetch --quiet origin "+refs/heads/$DARKM_BASE_BRANCH:refs/remotes/origin/$DARKM_BASE_BRANCH"; then
    echo "checkout: target base branch '$DARKM_BASE_BRANCH' does not exist on origin" >&2
    exit 1
  fi
fi
if git switch "$DARKM_BRANCH" 2> /dev/null; then
  exit 0
fi
if [ -n "${DARKM_BASE_BRANCH:-}" ]; then
  git switch --no-track -c "$DARKM_BRANCH" "origin/$DARKM_BASE_BRANCH"
else
  git switch -c "$DARKM_BRANCH"
fi
