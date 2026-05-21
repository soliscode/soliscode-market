Run one or more tech review agents against the project tech-design documentation and save the findings to `docs/reviews/`.

## Available Reviewers

### Phase 1 Reviewers (structural — run first)

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `traceability` | `.ai/agents/tech-review/traceability-reviewer.md` | System-to-tech coverage: every entity, state machine, API message, quality scenario has a tech counterpart | sonnet |
| `module-dependency` | `.ai/agents/tech-review/module-dependency-reviewer.md` | Layer isolation, dependency arrows, annotation-free enforcement, library placement | sonnet |
| `serialization` | `.ai/agents/tech-review/serialization-reviewer.md` | SBE schema integrity, field offsets, enum values, codec allocation-free, TextCodec consistency | sonnet |
| `conventions` | `.ai/agents/tech-review/convention-compliance-reviewer.md` | Class names, data structures, error codes, config keys, pattern compliance | sonnet |

### Phase 2 Reviewers (runtime — benefits from Phase 1 context)

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `concurrency` | `.ai/agents/tech-review/concurrency-reviewer.md` | Thread ownership, queue types, allocation-free hot path, buffer ownership, data races | sonnet |
| `wiring` | `.ai/agents/tech-review/wiring-reviewer.md` | Bean definitions, topology wiring, config key consistency, startup/shutdown sequences | sonnet |
| `test-coverage` | `.ai/agents/tech-review/test-coverage-reviewer.md` | AC-to-test mapping, edge case coverage, test infrastructure adequacy | sonnet |
| `api-impl` | `.ai/agents/tech-review/api-implementation-reviewer.md` | Admin API HTTP codes, request validation, routing, thread safety, HA fencing, audit | sonnet |

### Phase 3 Reviewers (operational — lower priority)

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `deployment` | `.ai/agents/tech-review/deployment-reviewer.md` | Process inventory, JVM flags, resource sizing, container packaging, port matrix | sonnet |
| `observability` | `.ai/agents/tech-review/observability-reviewer.md` | Micrometer binders, counter slot sizing, Log4j2 async config, MetricsReporter semantics | sonnet |

### Meta

| Argument | Description | Model |
|----------|-------------|-------|
| `phase1` | Run all Phase 1 reviewers in parallel | sonnet |
| `phase2` | Run all Phase 2 reviewers in parallel | sonnet |
| `phase3` | Run all Phase 3 reviewers in parallel | sonnet |
| `all` | Run Phase 1, then Phase 2, then Phase 3, then synthesis | sonnet (synthesis uses opus) |
| `synthesize` | Synthesize the most recent tech-review set | opus |

## Instructions

The user invoked: `/tech-review $ARGUMENTS`

0. **Move previous tech reviews to the archive**
   - If there are any previous tech review files (`*-tech-*.md`) in the `docs/reviews/` folder, create a folder in `docs/archive/` named with the date the reviews were run, an additional digit to disambiguate multiple reviews on the same day, and the suffix `-tech-review`.
   - Move all previous tech review files from `docs/reviews/` to the new archive folder.
   - Do NOT move non-tech review files (system design reviews without `-tech-` in the name).

1. **Determine which reviewers to run:**
   - If `$ARGUMENTS` is empty or `all`: run Phase 1 reviewers first (wait for all to complete), then Phase 2 reviewers (wait for all to complete), then Phase 3 reviewers (wait for all to complete), then run synthesis (step 4).
   - If `$ARGUMENTS` is `phase1`: run only Phase 1 reviewers in parallel. Skip synthesis.
   - If `$ARGUMENTS` is `phase2`: run only Phase 2 reviewers in parallel. Skip synthesis.
   - If `$ARGUMENTS` is `phase3`: run only Phase 3 reviewers in parallel. Skip synthesis.
   - If `$ARGUMENTS` is `synthesize`: skip to step 4b (synthesis only).
   - Otherwise: run only the reviewer(s) whose argument keyword matches `$ARGUMENTS` (space-separated keywords are allowed, e.g. `concurrency serialization`). Skip synthesis.
   - If `$ARGUMENTS` does not match any keyword or phase name, tell the user the available keywords and stop.

2. **Run reviewers:**
   - For each reviewer to run, read the agent definition file listed in the table above.
   - Launch it as a sub-agent using the Agent tool with `subagent_type=general-purpose` and the `model` set to the value in the **Model** column. Pass the full contents of the agent definition file as the prompt, adding: "Today's date is $CURRENT_DATE. Read all documents listed in your 'Documents to Read' section, then produce the structured report described in your 'Output Format' section."
   - Run all reviewers within the same phase in parallel (they are independent of each other).
   - When running `all`, wait for each phase to complete before starting the next phase.

3. **Save each review result:**
   - Output file path: `docs/reviews/$CURRENT_DATE-tech-{keyword}.md`
   - File format:
     ```
     # Tech Review: {Domain} — $CURRENT_DATE

     > Reviewer: .ai/agents/tech-review/{agent-filename}

     {full agent output}
     ```

4. **Synthesis step:**

   **4a. When to run synthesis:**
   - Always run synthesis after all phases complete when `$ARGUMENTS` is `all` or empty.
   - Run synthesis standalone when `$ARGUMENTS` is `synthesize`.

   **4b. Determine which review files to synthesize:**
   - If running after `all`: use the tech review files just created in steps 2-3.
   - If running standalone (`synthesize`): find the most recent date that has tech review files (`*-tech-*.md`) in `docs/reviews/` and use all files from that date. If no tech review files exist, tell the user to run `/tech-review all` first and stop.

   **4c. Run the synthesis agent:**
   - Read `.ai/agents/tech-review/synthesis-reviewer.md`.
   - Launch it as a sub-agent with `subagent_type=general-purpose` and `model=opus`. Pass the full contents of the synthesis reviewer file as the prompt, followed by:
     ```
     Today's date is $CURRENT_DATE.

     Read the following tech review files in full, then produce the synthesis report described in your Output Format section:
     {list each tech review file path, one per line}
     ```
   - Save the result to `docs/reviews/$CURRENT_DATE-tech-synthesis.md` using the format:
     ```
     # Tech Review: Synthesis — $CURRENT_DATE

     > Synthesised from: {comma-separated list of review files}

     {full synthesis agent output}
     ```

5. **Report to the user:**
   - List each review file created with its path (including the synthesis file if produced).
   - Show the Overall Review Status from the synthesis report (APPROVED / APPROVED WITH CONDITIONS / BLOCKED).
   - Show the Tier 1 issue count — these require immediate attention.
   - If any reviewer could not be run (missing document, error), report it clearly.
   - If running a single phase (not `all`), remind the user of the recommended next phase.