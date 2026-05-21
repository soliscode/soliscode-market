Run implementation agents to generate code from tech design documents.

## Available Agents

| Argument | Agent file | Tier | Scope |
|----------|-----------|------|-------|
| `foundation` | `.ai/agents/implementation/foundation-builder.md` | 0 | Multi-module POM, `market-api`, SBE schema + codegen, `market-transport`, Flyway migrations |
| `core` | `.ai/agents/implementation/core-engine-builder.md` | 1 | `market-matching`, `market-session`, `market-rfq`, `market-sequencer` |
| `infra` | `.ai/agents/implementation/infrastructure-builder.md` | 2 | `market-marketdata`, `market-audit`, `market-eod`, `market-admin` |
| `assembly` | `.ai/agents/implementation/assembly-builder.md` | 3 | `market-app` (Spring wiring), optional metric/sink modules |
| `tests` | `.ai/agents/implementation/test-builder.md` | 4 | `market-test-support`, `market-system-tests`, all module test classes |
| `style` | `.ai/agents/implementation/code-style-enforcer.md` | 5 | Checkstyle plugin config + automated style fixes |
| `docs` | `.ai/agents/implementation/documentation-writer.md` | 5 | Javadoc, package-info.java, module READMEs, inline comments |
| `all` | All agents in tier order | 0→5 | Full implementation |

## Instructions

The user invoked: `/implement $ARGUMENTS`

1. **Determine which agents to run:**
   - If `$ARGUMENTS` is `all`: run all agents in tier order (0 → 1 → 2 → 3 → 4 → 5). Wait for each tier to complete before starting the next. Tier 5 agents (`style` and `docs`) run in parallel.
   - If `$ARGUMENTS` matches a single keyword: run only that agent.
   - If `$ARGUMENTS` does not match any keyword, tell the user the available keywords and stop.

2. **Run each agent:**
   - Read the agent definition file listed in the table above.
   - Launch it as a sub-agent using the Agent tool with `subagent_type=general-purpose`. Pass the full contents of the agent definition file as the prompt, adding: "Today's date is $CURRENT_DATE. Read all documents listed in your 'Documents to Read' section, then implement the code as described. After each implementation step, run the specified Maven command to verify compilation or test success. Report any failures and fix them before proceeding to the next step."
   - The agent runs autonomously through all its steps without pausing for review.

3. **Gate between tiers (when running `all`):**
   - After each tier completes, verify the gate condition:
     - Tier 0 gate: `mvn compile` succeeds for `market-api` and `market-transport`
     - Tier 1 gate: `mvn compile` succeeds for all Tier 1 modules
     - Tier 2 gate: `mvn compile` succeeds for all Tier 2 modules
     - Tier 3 gate: `mvn compile` succeeds for full reactor; application starts in Topology A
     - Tier 4 gate: `mvn test` passes for all modules
     - Tier 5 gate: `mvn checkstyle:check` passes; `mvn javadoc:javadoc` passes; `mvn test` still passes
   - If a gate fails, stop and report the failure. Do not proceed to the next tier.

4. **Report to the user after each agent completes:**
   - List files created and modified
   - Show Maven compile/test results (pass/fail + failure count)
   - Show the gate status for the completed tier
   - If running `all`, state which tier is next

5. **Final report (when running `all`):**
   - Total files created
   - Total lines of code (production + test)
   - Full `mvn test` result summary
   - Checkstyle violation count (should be 0)
   - Javadoc warning count (should be 0)
   - Any known limitations or TODOs left in the code