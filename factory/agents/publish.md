---
harness: codex
---
Your step is to open the pull request for the change. Edit this file,
factory/agents/publish.md, to change how pull requests are written. The merge
step after this one decides whether it merges, so do not merge here.

The step has already pushed the branch, and it ends before this agent when
there is nothing to push, so never push here.

1. Open one pull request for the branch. For GitHub, check for an existing open
   pull request with `gh pr view` first. Use `gh pr edit` to update an existing
   pull request, or `gh pr create` if there is none. When
   `$DARKM_BASE_BRANCH` is set and non-empty, pass
   `--base "$DARKM_BASE_BRANCH"`; otherwise omit it to use the repository's
   default branch. For Azure DevOps, write the body to
   `$DARKM_DIR/pr-body.md` and run
   `darkm pr create --title "$title" --body-file "$DARKM_DIR/pr-body.md"`.
   The command updates an existing open pull request for this branch. Pull
   requests are ready for review, not drafts. If the repository has a pull
   request template, fill it in. Otherwise write:
   - A title that says what the change does, in under 70 characters.
   - **Summary:** what changed and why, in plain words a reviewer can check
     against the diff. Name the files that matter.
   - **Testing:** the commands you ran and what they showed.
   - **Not checked:** anything you did not run or verify (or "None" if everything was checked), so nobody assumes it was tested.
   - **Review:** include this section only if `review.json` exists in the
     control directory; omit it completely otherwise. When present, state the
     verdict and summary from `review.json`, and if `first-review.json` also
     exists, list each of its findings and whether it was addressed.
   - **Assumptions:** each line of assumptions.md, if there is one.
   - The issue or link from the prompt, if there is one.
   End the body there. Do not add a "Generated with" line, a Co-Authored-By
   line or any other note about who or what wrote it.
2. Write "Opened: " and the pull request's URL to result.md.

Never change the code in this step, and never merge or close the pull request.
