---
gitlab-project: soliscode/soliscode-market
gitlab-project-id: 82409862
---
# soliscode-market: the project file for the soliscode plugin

The values the soliscode plugin's shared skills and agents read for this project (soliscode-parent's `docs/design/reference/claude-plugin.md`, "The project file"). Added in T-0461, which turned the plugin on for its `soliscode:docs` skill. Market keeps its own task workflow and reviews (`.claude/skills/gitlab-task`, `.claude/skills/codex-review`, `.claude/agents/code-reviewer.md`, `.claude/review-standard.md`); where `CLAUDE.md` departs from the shared rules, `CLAUDE.md` wins.

## Project

SolisCode Market, a production-grade electronic market in Java 25: FIX 4.4 and FIXP/SBE order entry, a CLOB matching engine, RFQ, market-data broadcast, audit, end of day, admin and orchestration.

## Labels

- `workflow::planned`, `workflow::in-progress`, `workflow::blocked`: a task's status (the `gitlab-task` skill).
- `feature::F-###`: the feature folder `docs/system-design/features/NNN-*/` the task belongs to. Never guessed: an ADR number is not a feature number.
- `component:C-XXX`: one per component the task touches (`component:C-BUILD` for the build and its gates).
- A few curated topical labels (`performance`, `artio`, `claude`, …).
- The label picker shows every group label. Never put one on an issue here unless it fits the above, and never delete or rename a group label: that changes it for every project in the group.

## Other projects

soliscode-parent is `soliscode/soliscode-parent` (`72688995`), soliscode-common `soliscode/soliscode-common` (`88563715`), soliscode-test `soliscode/soliscode-test` (`72689075`), soliscode-quant `soliscode/soliscode-quant` (`88456548`). A blocker there is written fully qualified (`**Blocked by:** soliscode/soliscode-parent#M`) and linked with that project's ID as `target_project_id`.

## Decisions that are the user's

A change to the FIX or SBE wire, a start-up refusal, a setting or its default; a new compile-scope dependency; anything `CLAUDE.md` lists as needing the user's approval in the current session (a skip switch, configuration that narrows a parent gate, a per-file suppression, `@SuppressWarnings("NullAway")` or `@SuppressWarnings("checkstyle:…")` on production code); how to handle a gate that fires on code the task did not touch; splitting or descoping a task's acceptance list.

## Design

Read `docs/system-design/system/constitution.md` and `architecture.md` before writing code, the feature's folder under `docs/system-design/features/` before designing or implementing it, and `docs/tech-design/reference/build-and-test.md` for a change to the build or the tests. The system design is language-agnostic; Java design goes under `docs/tech-design/`. Where the docs and the code disagree, the code says what exists; fix the doc in the task, or say why not.

## Implement

- For a bug, reproduce it first with a failing test, and keep the test.
- New public behaviour gets a unit test in its own module; a new `*SystemTest` is registered in a `ForkGroup*` suite.
- Keep the docs that describe what changed in step. What a caller of the venue sees differently, and every settings change, goes under `## Unreleased` in `RELEASES.md`, with the task listed.

## Review focus

Review to `.claude/review-standard.md`: it says what to read first, what to look for in this project (correctness, concurrency, the FIX contract, repeated and reordered input, failure paths, leaks, the hot path, tests that cannot fail, the gates, settings and the docs), how to report, and the read-only commands a reviewer may run. Never `mvn install` in a review.
