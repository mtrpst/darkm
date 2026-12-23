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

Make the spec implementable from one approval decision. Use repository evidence and the least invasive safe behavior to resolve design choices. If alternatives matter, select and clearly recommend one behavior, and state that approving the spec approves that behavior. Do not leave a choice that requires a separate answer after the approval gate.

Keep the file under 64 KiB so DarkM can display it in the approval gate panel.
If $DARKM_DIR/return-feedback.md exists, revise the existing specification using
that feedback and identify what changed for the next approval.
