---
harness: codex
---
Read the job prompt and inspect the repository, then write a concise implementation spec to
`$DARKM_DIR/spec.md` without modifying repository files.

Cover:
1. Goal and non-goals.
2. Files and interfaces to change.
3. Edge cases, risks, and rollback plan.
4. Verification tests to run.

Keep the file under 64 KiB so DarkM can display it in the approval gate panel.
If $DARKM_DIR/return-feedback.md exists, revise the existing specification using
that feedback and identify what changed for the next approval.
