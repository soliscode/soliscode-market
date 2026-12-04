---
name: codex-review
description: The design review and the MR review of every task, to one standard (.claude/review-standard.md). The code-reviewer agent (Opus, high effort) goes first and runs until it approves; Codex (the `codex review` CLI) then reviews the approved version once, again only after behaviour-changing fixes the stand-in has approved; if Codex is at its limit the stand-in's approval is enough. Use before merging any task, and on any design task.
argument-hint: "[base branch, default master]"
---

# Review the current branch

Codex and the `code-reviewer` agent hold the same standard: `.claude/review-standard.md`. Codex reaches it through `AGENTS.md`.

**Every design review and every MR review goes this way** (decided with the user on 2026-10-30):

1. **The stand-in reviewer goes first.** This is the `code-reviewer` agent, Opus at high effort. Run it on the branch.
   - **Brief the first round tightly.** Give it the task's acceptance list, the cause and the fix in a few lines, the files that matter, the risks to check hard, what the diff leaves out on purpose and why, and which gates and tests are already green. A reviewer that has to re-derive what the task already settled spends most of its tokens doing so.
   - Verify each finding (step 5), then fix or answer it; file the "To file" ones (step 4).
   - Re-run the affected gates.
   - **Later rounds resume the same agent** (`SendMessage` to its id), not a new one. Point it at the commits since the round it reviewed (`git diff <reviewed>..HEAD`), with what changed per finding. A fresh agent re-reads the whole branch.
   - **Documentation-only follow-ups need no round of their own** (a wording fix, a comment, a stale paragraph the reviewer named). Fold them into the next round, or skip the round when nothing else changed.
   - Keep going until it approves (no blocking finding left).
2. **Codex then reviews that approved version, once.** Codex's token window is limited, so it is spent only on a version the stand-in has approved, where it finds what the stand-in missed.
   - Commit first: Codex reviews committed changes against the base. To review uncommitted work instead, pass `--uncommitted` in place of `--base`.
   - **Set the editor files aside first.** Codex reads the working tree, and the Java language server's rewrites of `.settings/`, `.classpath` and `.factorypath` (dozens of files) fill its window and its log. Save them as a patch in the scratchpad, `git checkout --` them, and reapply the patch when Codex is done, as before a suite run.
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
4. **"To file" findings are logged, not fixed** (`.claude/review-standard.md`, "Which findings block, and which are filed"; the user's decision on #551). For each one, verify it, then add it with its scenario as a comment on an open issue that covers its area, or file a new `workflow::planned` task for it, and list those issues in a comment on the task's issue. It needs no fix, no new round and no question to the user, and it does not hold up the merge. The author may move a reviewer's blocking finding to "To file" only if it meets all four of the standard's tests (never a regression, an unmet ticked criterion or a documented guarantee), and names each such move in the report (step 7) so the user sees it.
5. **Verify every finding** against the code before acting; a reviewer can be wrong.
   - Fix it, with the user's go-ahead where the fix goes beyond the task.
   - Or answer it with the evidence: the line or the measurement that disproves it.
   - Re-run the affected gates.
6. **If Codex is at its limit** (quota or token window), or is otherwise unavailable (not installed, not logged in, crash), the stand-in's approval is enough to merge. Say that Codex did not review and why.

7. **Report to the user:**
   - each reviewer: the agent's rounds, and Codex's version and model from the transcript's header;
   - each finding with its resolution, the issues the "To file" findings went to, and any finding moved from blocking to "To file";
   - the verdict.

   Post it to the task's issue (`glab issue note N -R soliscode/soliscode-market`) only if the user asks.
