Run one or more design review agents against the project documentation and save the findings to `docs/reviews/`.

## Available Reviewers

### Prerequisite Gate (run alone first; domain reviewers assume this passes)

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `completeness` | `.ai/agents/system-review/feature-completeness-reviewer.md` | Feature structural completeness and tech-design readiness | sonnet |

### Domain Reviewers

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `matching` | `.ai/agents/system-review/matching-algorithm-validator.md` | CLOB matching algorithm correctness | sonnet |
| `fix` | `.ai/agents/system-review/fix-standard-validator.md` | FIX protocol and session correctness | sonnet |
| `rfq` | `.ai/agents/system-review/rfq-workflow-validator.md` | RFQ state machine and workflow | sonnet |
| `consistency` | `.ai/agents/system-review/consistency-checker.md` | Cross-document consistency | sonnet |
| `pretrade` | `.ai/agents/system-review/pretrade-validation-expert.md` | Pre-trade validation completeness | sonnet |
| `latency` | `.ai/agents/system-review/low-latency-reviewer.md` | Low-latency design | sonnet |
| `architecture` | `.ai/agents/system-review/architecture-reviewer.md` | System architecture | sonnet |
| `persistence` | `.ai/agents/system-review/persistence-recovery-validator.md` | Persistence and recovery correctness | sonnet |
| `marketdata` | `.ai/agents/system-review/market-data-validator.md` | Market data pipeline correctness | sonnet |
| `auction` | `.ai/agents/system-review/auction-phase-validator.md` | Market phase state machine and auction uncrossing algorithm | sonnet |
| `tradebust` | `.ai/agents/system-review/trade-correction-validator.md` | Trade bust/correction workflow and risk accumulator rollback | sonnet |
| `eod` | `.ai/agents/system-review/eod-settlement-validator.md` | EOD processing, position computation, and clearing file generation | sonnet |
| `security` | `.ai/agents/system-review/security-validator.md` | TLS, authentication, authorization, credential lifecycle | sonnet |
| `runbook` | `.ai/agents/system-review/operator-runbook-validator.md` | Operational readiness: config, failure scenarios, observability, alerts | sonnet |
| `observability` | `.ai/agents/system-review/observability-reviewer.md` | Metric naming, tag cardinality, metric/log/alert catalogue completeness | sonnet |
| `api` | `.ai/agents/system-review/api-design-reviewer.md` | Admin API completeness, idempotency, error taxonomy, cross-interface consistency | sonnet |

### Meta

| Argument | Agent file | Domain | Model |
|----------|-----------|--------|-------|
| `all` | gate + all domain reviewers + synthesis | Full design review with cross-cutting synthesis | (per-reviewer model above; synthesis uses opus) |
| `synthesize` | `.ai/agents/system-review/synthesis-reviewer.md` | Synthesize the most recent review set | sonnet |

## Instructions

The user invoked: `/design-review $ARGUMENTS`

0. **Move previous reviews to the archive**
   - If there are any previous reviews in the 'docs/reviews' folder, create a folder in 'docs/archive/' named with the date the reviews were
     run, an additional digit to disambiguate multple reviews on the smae day, and the suffix '-review.
   - Move all the previous review files and folders in 'docs/reviews' to the new folder in the archive.

1. **Determine which reviewers to run:**
   - If `$ARGUMENTS` is empty or `all`: run the prerequisite gate first (see step 2a), then run all domain reviewers in parallel (see step 2b), then run synthesis (see step 4b).
   - If `$ARGUMENTS` is `synthesize`: skip to step 4b (synthesis only, no domain reviews).
   - If `$ARGUMENTS` is `completeness`: run only the prerequisite gate reviewer (skip domain reviewers and synthesis).
   - Otherwise: run only the reviewer(s) whose argument keyword matches `$ARGUMENTS` (space-separated keywords are allowed, e.g. `rfq matching`). Skip the prerequisite gate and synthesis.
   - If `$ARGUMENTS` does not match any keyword, tell the user the available keywords and stop.

2. **Run reviewers:**

   **2a. Prerequisite gate (only when `$ARGUMENTS` is `all` or empty, or `completeness`):**
   - Read `.ai/agents/system-review/feature-completeness-reviewer.md`.
   - Launch it as a sub-agent and wait for the result before proceeding.
   - Save the result to `docs/reviews/$CURRENT_DATE-completeness.md`.
   - If the gate returns **BLOCKED**, report the blocking issues to the user and stop — do not run domain reviewers.

   **2b. Domain reviewers:**
   - For each domain reviewer to run, read the agent definition file listed in the table above.
   - Launch it as a sub-agent using the Agent tool with `subagent_type=general-purpose` and the `model` set to the value in the **Model** column for that reviewer. Pass the full contents of the agent definition file as the prompt, adding: "Today's date is $CURRENT_DATE. Read all documents listed in your 'Documents to Read' section, then produce the structured report described in your 'Output Format' section."
   - Run all domain reviewers in parallel (they are independent of each other).

3. **Save each domain review result:**
   - Output file path: `docs/reviews/$CURRENT_DATE-{keyword}.md`
   - File format:
     ```
     # Design Review: {Domain} — $CURRENT_DATE

     > Reviewer: .ai/agents/system-review/{agent-filename}

     {full agent output}
     ```

4. **Synthesis step:**

   **4a. When to run synthesis:**
   - Always run synthesis after step 3 when `$ARGUMENTS` is `all` or empty.
   - Run synthesis standalone when `$ARGUMENTS` is `synthesize`.

   **4b. Determine which review files to synthesize:**
   - If running after `all`: use the review files just created in step 3.
   - If running standalone (`synthesize`): find the most recent date that has review files in `docs/reviews/` and use all files from that date. If no review files exist, tell the user to run `/design-review all` first and stop.

   **4c. Run the synthesis agent:**
   - Read `.ai/agents/system-review/synthesis-reviewer.md`.
   - Launch it as a sub-agent with `subagent_type=general-purpose` and `model=opus`. Pass the full contents of the synthesis reviewer file as the prompt, followed by:
     ```
     Today's date is $CURRENT_DATE.

     Read the following review files in full, then produce the synthesis report described in your Output Format section:
     {list each review file path, one per line}
     ```
   - Save the result to `docs/reviews/$CURRENT_DATE-synthesis.md` using the format:
     ```
     # Design Review: Synthesis — $CURRENT_DATE

     > Synthesised from: {comma-separated list of review files}

     {full synthesis agent output}
     ```

5. **Report to the user:**
   - List each review file created with its path (including the synthesis file if produced).
   - Show the Overall Review Status from the synthesis report (APPROVED / APPROVED WITH CONDITIONS / BLOCKED).
   - Show the Tier 1 issue count — these require immediate attention.
   - If any reviewer could not be run (missing document, error), report it clearly.
