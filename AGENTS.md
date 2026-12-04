# Instructions for Codex and other agents

This project's instructions are written for Claude Code and apply to every agent. Read them before reviewing or changing anything:

- [`CLAUDE.md`](CLAUDE.md): the build and the gates, the test policy, the design constraints, the conventions, and the task workflow (GitLab issues; issue #N is task T-N).
- [`.claude/review-standard.md`](.claude/review-standard.md): how a change is reviewed here, by you and by the `code-reviewer` agent alike. It says what to review against, what to look for, and how to report.
- [`.claude/skills/`](.claude/skills/): the procedures (`gitlab-task`, `codex-review`, `release`) and the FIX specification reference (`fix-protocol`).
- `~/.claude/plugins/marketplaces/soliscode-0.1.19/claude-plugin/rules.md`: the rules every SolisCode project shares, from the Claude Code plugin `soliscode`, pinned to soliscode-parent 0.1.19 in `.claude/settings.json`, with this project's values in [`.claude/soliscode-project.md`](.claude/soliscode-project.md). Where `CLAUDE.md` departs from them (it names each departure), `CLAUDE.md` wins; reviews here follow `.claude/review-standard.md`, not the plugin's.
- [`docs/system-design/`](docs/system-design/): the system design (constitution, architecture, ADRs, API contracts) and the feature docs. [`docs/tech-design/`](docs/tech-design/) holds the Java design.

When reviewing:
- Verify each finding against the code and cite `path:line`.
- Give each finding a severity (Blocker, Major, Minor, Nit), and end with a verdict (APPROVE or CHANGES REQUESTED).
- Sort the findings into blocking and "To file" as `.claude/review-standard.md` ("Which findings block, and which are filed") says: a new edge case in a venue-side crash, failover, takeover, restart or replay is "To file" (but never a regression, an unmet ticked criterion or a guarantee a document states; in doubt, it blocks), and "To file" findings alone give APPROVE.
- A wrong finding costs more than a missed nit.
- A review reports: change nothing and write nothing to GitLab unless the user asks for a fix.

The `LSP` tool CLAUDE.md mentions is Claude Code's. You have no semantic Java tooling:
- Find every use of a symbol with a text search across `market-*/src`, main and test.
- Get compile errors from `mvn -o -pl <module> -am -Djacoco.check.skip=true -DskipTests -Dskip.system.tests=true compile`.
