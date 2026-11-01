---
name: codex-review
description: The design review and the MR review of every task, to one standard (.claude/review-standard.md). The code-reviewer agent (Opus, high effort) goes first and runs until it approves; Codex (the `codex review` CLI) then reviews the approved version once, again only after behaviour-changing fixes the stand-in has approved; if Codex is at its limit the stand-in's approval is enough. Use before merging any task, and on any design task.
argument-hint: "[base branch, default master]"
---

# Review the current branch

Codex and the `code-reviewer` agent hold the same standard: `.claude/review-standard.md`. Codex reaches it through `AGENTS.md`.

**Every design review and every MR review goes this way** (decided with the user on 2026-10-30):

1. **The stand-in reviewer goes first.** This is the `code-reviewer` agent, Opus at high effort. Run it on the branch.
   - Verify each finding (step 4), then fix or answer it.
   - Re-run the affected gates.
   - Run the agent again, and keep going until it approves (no finding left that needs a change).
2. **Codex then reviews that approved version, once.** Codex's token window is limited, so it is spent only on a version the stand-in has approved, where it finds what the stand-in missed.
   - Commit first: Codex reviews committed changes against the base. To review uncommitted work instead, pass `--uncommitted` in place of `--base`.
   - Codex is called from the CLI, `codex review`; the Codex MCP server no longer works.
   - Run it in the background. A review takes 4 to 15 minutes: wait for the notification, don't poll.

   ```bash
   codex review --base master --title "<T-####: the task's title>" \
     > "<scratchpad>/codex-review-<branch>.md" 2> "<scratchpad>/codex-review-<branch>.log"
   ```

   - Codex CLI 0.162 refuses a custom prompt together with `--base`. Codex reaches the review standard through `AGENTS.md`, so no prompt is needed.

   - Standard output holds the review; standard error is the transcript, needed only if the run failed.
   - Never add `--dangerously-bypass-approvals-and-sandbox` or a sandbox override. A review needs read access only.
3. **Codex runs again only if its findings lead to changes in behaviour.** The stand-in reviews those changes first and must approve them. Only then does Codex run again.
   - A fix that changes no behaviour (wording, a comment, a test's name) needs no second Codex run.
4. **Verify every finding** against the code before acting; a reviewer can be wrong.
   - Fix it, with the user's go-ahead where the fix goes beyond the task.
   - Or answer it with the evidence: the line or the measurement that disproves it.
   - Re-run the affected gates.
5. **If Codex is at its limit** (quota or token window), or is otherwise unavailable (not installed, not logged in, crash), the stand-in's approval is enough to merge. Say that Codex did not review and why.

6. **Report to the user:**
   - each reviewer: the agent's rounds, and Codex's version and model from the transcript's header;
   - each finding with its resolution;
   - the verdict.

   Post it to the task's issue (`glab issue note N -R soliscode/soliscode-market`) only if the user asks.
