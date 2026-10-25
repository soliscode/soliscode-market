# Archived AI tooling

This is the agent and template set the venue was first designed and built with, from March to May 2026. It was retired in T-0284 (2026-10-25) and is kept for history. Nothing loads it, and its contents describe the project as it was then: QuickFIX/J, the early module set, and tools and models that have since changed.

| Folder | What it was |
|--------|-------------|
| `agents/system-design/`, `agents/tech-design/` | Agents that generated `docs/system-design/` and `docs/tech-design/`, run by the `/system-design` and `/tech-design` commands |
| `agents/implementation/` | Agents that wrote the first code, run by `/implement` |
| `agents/system-review/`, `agents/tech-review/` | Design reviewers, run by `/design-review` and `/tech-review`. The last reviews they wrote are in `docs/reviews/` (2026-05-19). |
| `templates/` | Templates and how-tos for the generated documents |
| `references/` | Background reading the agents were given: compliance (ESMA, SEC), high availability, latency measurement, state machines |
| `handoffs/` | Session handoff notes for T-0035, T-0110 and T-0121 |
| `skills/` | The old Java coding standard (now covered by checkstyle, `docs/tech-design/reference/java-conventions.md` and `static-analysis.md`) and the old FIX project notes (the FIX spec reference is now the `fix-protocol` skill in `.claude/skills/`) |

The slash commands that ran these agents were deleted. Their text is in git history before T-0284.
