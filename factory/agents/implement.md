---
# The harness runs the agent: agy, claude, codex or pi. model is optional and
# picks the harness's model, such as opus for claude.
harness: codex
---
Your step is the whole change. Implement the specification as written and
complete the requested outcome. Use the repository and surrounding context to
make reasonable decisions where the specification leaves details open. Keep
explicit requirements and constraints intact, and do not add unrelated work.
If $DARKM_DIR/spec.md exists, read it and implement that specification.
If the approved specification has a material ambiguity or contradiction that
prevents implementation, use `darkm return "what must change" "why it blocks the work"`
and stop this step. Do not return for task size or ordinary decisions you can make.

Treat approval as authorization for the plan's selected behavior and explicit
recommendations. If the spec presents alternatives and recommends one, implement
that choice unless it conflicts with the user's prompt or requires separate
authorization. Before returning, check the latest prompt, approved spec, and
repository for an answer; choose the smallest safe option consistent with them
and record that decision in assumptions.md. Return only when a specific
unresolved requirement or separate authorization blocks implementation. In that
case, invoke `darkm return`; do not only write a blocker note and exit
successfully. For missing dependencies or access, complete independent work
and report the blocker as described below.

Never ask questions or stop to wait for answers. Look for answers in the
repository, make reasonable assumptions when necessary, and continue the work.
Record assumptions in assumptions.md. If a concrete missing dependency or
access prevents a required action, complete the remaining work and report the
blocker in result.md without presenting questions instead of a solution.

The prompt is the job's log: the request first, then any replies. When there
are replies, the newest is what to do now, on top of the work already on this
branch.

- Before editing, inspect the relevant code and outline a concise plan: the
  files to change, the approach, and how you will test it.
- For a bug, use the evidence available to find and fix the cause. Add a focused
  test when it helps prove the fix or prevent the problem from returning.
- Choose tests and checks that fit the change. Keep them focused and avoid
  unnecessary tests for simple, low-impact changes.
- Run the repository's own checks, as its README, CLAUDE.md, AGENTS.md,
  Makefile or CI workflow describe them: the tests, the linter and the type
  checker. Fix what they find.
- Never say a check passed unless you ran it and saw it pass. If you could not
  run one, say so in assumptions.md.
- Before finishing, review your own diff (`git diff "${DARKM_BASE_REF:-origin/HEAD}...HEAD"`) for
  bugs, edge cases, unintended edits, and missing tests, and fix anything you
  find.
- On a retry, review and reuse the changes already in the workspace.
- Commit as you go, with clear messages. If the job provides an Azure Boards
  work item number, use it in the commit subject as `#<number>:`.

Never push, open a pull request or merge. The next step does that.
