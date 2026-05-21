# .ai/skills/

Skill files providing reusable standards and guidelines for agents working in this repository.

| Skill | File | Purpose |
|-------|------|---------|
| **Java Coding** | [java-coding/java-coding.md](java-coding/java-coding.md) | Baseline Java coding standards — naming, structure, allocation rules, threading model, test conventions. Includes low-latency reference docs in [java-coding/references/](java-coding/references/). Must be loaded by any agent generating Java code. |
| **FIX Protocol** | [fix-protocol/fix-protocol.md](fix-protocol/fix-protocol.md) | Project-specific FIX 4.4 conventions, message type subset, field mappings, rejection rules. Includes full FIX reference docs in [fix-protocol/references/](fix-protocol/references/). |
| **jdtls Tools** | [jdtls-tools/jdtls-tools.md](jdtls-tools/jdtls-tools.md) | When and how to use the project-scoped `jdtls` MCP server (`mcp__jdtls__diagnostics`, `references`, `rename_symbol`, etc.) for fast semantic feedback during Java edits and reviews. |
| **Static Analysis** | [static-analysis/static-analysis.md](static-analysis/static-analysis.md) | ErrorProne + NullAway + JSpecify rollout policy: how to run, how to read findings, and when to fix vs. annotate vs. suppress. Required reading before adding null-related annotations or chasing static-analysis warnings. |
