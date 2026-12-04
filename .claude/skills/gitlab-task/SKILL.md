---
name: gitlab-task
description: The project's GitLab task workflow — how to file, start, block, progress, finish and merge a task (issue IID = T-number, workflow:: labels, one branch per task, acceptance checkboxes, dependency reconciliation). Use when creating, starting, updating, blocking or closing a task, or when asked what to work on next.
---

# GitLab task workflow

All work is tracked as GitLab issues in `soliscode/soliscode-market` (project ID `82409862`, group `soliscode`). Use the GitLab MCP tools: `list_issues`, `get_issue`, `create_issue`, `update_issue`, `create_issue_note` and `create_issue_link`. The issue board is the only source of truth for what is planned, in flight, blocked or done. Don't infer status from anywhere else.

**Task identity:** issue IID = task number, and the tag is `T-<IID padded to 4>` (`#141` is `T-0141`). Tasks up to T-0140 were migrated from the old `BOARD.md`, with their original front matter kept in a fenced block (`docs/archive/`).

## Status

| Column | Representation |
|--------|----------------|
| Planned | open + `workflow::planned` |
| In progress | open + `workflow::in-progress` |
| Blocked | open + `workflow::blocked` + a `**Blocked by:** #N` line at the top of the description + a *relates to* link to each blocker. Use all three, never a subset (native "blocks" links need GitLab Premium). |
| Done | closed, no `workflow::` label, every acceptance checkbox ticked |

**Labels:**
- `feature::F-###` maps to `docs/system-design/features/NNN-*/`. Never guess one: an ADR number is not a feature number.
- `component:C-XXX`, one per affected component.
- A few curated topical labels (`performance`, `artio`, `claude`, …).

**`update_issue` labels replace the whole set.** Read the current labels first and pass the full list with only the `workflow::` label changed.

## Filing a task

1. `create_issue` with a title, a description holding the task body and a `- [ ]` acceptance list, and labels (`workflow::planned` or `workflow::blocked`, plus feature, component and topical labels).
2. Prefix the title with the returned IID through `update_issue`: `T-0142: <title>`.
3. If the task is blocked, add all three blocked markers (see the table).

## Working a task

1. **Start.** Run `git checkout -b T-####-<kebab-slug>` off the tip of `master`, before any edit. Swap the label to `workflow::in-progress`. One branch per filed task, never reused. Sub-tasks you track in the session stay on the parent's branch. Design-only tasks get a branch too.
2. **Progress notes.** Checkpoints, decisions and findings go as issue comments (`create_issue_note`), not in repo files.
3. **Finish.**
   - Tick every acceptance checkbox. Edit only `[ ]` to `[x]` and leave the rest of the description byte-identical.
   - Review the branch with the `codex-review` skill. A design task gets its design review the same way. The stand-in reviewer (`code-reviewer`, Opus, high effort) runs until it approves. Codex then reviews the approved version once, and again only after behaviour-changing fixes the stand-in has approved. If Codex is at its limit, the stand-in's approval is enough.
   - Get a green full suite on the committed branch: `scripts/release/system-suite.sh`. It records a result only for a clean tree, so commit first. A review fix that changes behaviour needs a green suite on the fixed commit. A branch that changes no file under `market-*/`, `scripts/`, `config/` or `.mvn/`, and no `pom.xml`, needs no suite run (#551); `release.sh` still needs a record for the tree it releases, so a `/release` straight after such a merge runs the suite first.
   - Squash-merge to `master` with `Closes #N` in the commit message, then push.
   - Close the issue and remove its `workflow::` label.
4. **No release here.** A merge doesn't make a release. Releases happen only when the user runs `/release` (the `release` skill), and they stay local. The branch's green suite still matters: a squash merge's tree is the branch's, so a later `/release` can use that run's record.
5. **Dependency reconciliation.** After closing, list the open `workflow::blocked` issues. For each whose blockers are now all closed, swap the label to `workflow::planned` and annotate the line: `**Blocked by:** #91 — cleared YYYY-MM-DD`.

## Commits

- Stage explicitly. Don't use `git commit -a` or a bare `git stash`.
- Never commit `.idea/dictionaries/project.xml`, or the Eclipse `.classpath`, `.factorypath` and `.settings/` files the Java language server rewrites.
