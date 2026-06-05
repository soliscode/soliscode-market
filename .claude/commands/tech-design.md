Run Java design agents as a coordinated team to produce implementation design documents in `docs/tech-design/`.

**These agents produce design documents, not source code.** Output is structured markdown describing Java class structures, interfaces, data flows, and patterns. Code snippets are included where they clarify intent.

## Agent Team

| Agent | Agent file | Domain | Output |
|-------|-----------|--------|--------|
| API Contract Designer | `.ai/agents/tech-design/api-contract-designer.md` | Cross-module interfaces, domain types, enums | `docs/tech-design/modules/market-api.md` |
| Module Designer | `.ai/agents/tech-design/module-designer.md` | Maven module internals | `docs/tech-design/modules/{name}.md` |
| Wiring Designer | `.ai/agents/tech-design/wiring-designer.md` | Spring Boot DI and configuration | `docs/tech-design/modules/market-app.md` |
| Concurrency Designer | `.ai/agents/tech-design/concurrency-designer.md` | Threading, queues, memory, allocation-free path | `docs/tech-design/concurrency.md` |
| Serialization Designer | `.ai/agents/tech-design/serialization-designer.md` | SBE schema, codecs, buffers, wire format boundaries | `docs/tech-design/serialization.md` |
| Feature Designer | `.ai/agents/tech-design/feature-designer.md` | Feature implementation across modules | `docs/tech-design/features/{NNN}-{slug}.md` |
| Test Designer | `.ai/agents/tech-design/test-designer.md` | Test strategy and test class design | `docs/tech-design/modules/{name}-tests.md` or `docs/tech-design/features/{NNN}-tests.md` |
| Synthesis | `.ai/agents/tech-design/synthesis.md` | Cross-design consistency check | `docs/tech-design/synthesis.md` |

## Team Execution Phases

When multiple agents run, they execute in dependency order so that later agents can build on earlier outputs:

```
Phase 0: API Contract Designer
   ↓ market-api interface contracts available
Phase 1: Module Designers + Wiring Designer + Concurrency Designer + Serialization Designer (parallel)
   ↓ module designs + cross-cutting designs available
Phase 2: Feature Designers (parallel)
   ↓ feature designs available
Phase 3: Test Designers (parallel)
   ↓ test designs available
Phase 4: Synthesis
   ↓ if interface mismatches found, user can re-run: /tech-design api reconcile
```

Each phase waits for the previous phase to complete and save its output before starting. Agents in later phases read the documents produced by earlier phases to ensure consistency.

## Available Commands

| Argument | What runs | Phases |
|----------|----------|--------|
| `api` | API contract designer (market-api interfaces) | 0 only |
| `api reconcile` | API contract designer in reconcile mode (reads existing module designs, resolves mismatches) | 0 only |
| `module {name}` | Module designer for one module (not market-api — use `api` for that) | 1 only |
| `module all` | Module designer for all non-api modules (parallel) | 1 only |
| `wiring` | Wiring designer (market-app) | 1 only |
| `concurrency` | Concurrency/threading/memory designer | 1 only |
| `serialization` | Serialization/wire format designer | 1 only |
| `feature {NNN}` | Feature designer for one feature | 2 only (reads existing Phase 0+1 designs) |
| `feature all` | Feature designer for all design-complete features (parallel) | 2 only |
| `test module {name}` | Test designer for one module | 3 only (reads existing module + feature designs) |
| `test feature {NNN}` | Test designer for one feature | 3 only |
| `test integration` | Integration test infrastructure design | 3 only |
| `test system` | System test scenario generator — reads all feature requirements, filters to wire-observable ACs, maps each to a FIX scenario | 3 only |
| `synthesize` | Synthesis across all existing designs | 4 only |
| `all` | Full team run — all phases in order | 0 → 1 → 2 → 3 → 4 |
| `update` | Run synthesis first, then re-run affected agents in update mode | 4 → targeted updates |
| `update api` | Update API contract design (market-api) | update only |
| `update module {name}` | Update one module design | update only |
| `update module all` | Update all non-api module designs | update only |
| `update wiring` | Update wiring design (market-app) | update only |
| `update concurrency` | Update concurrency design | update only |
| `update serialization` | Update serialization design | update only |
| `update feature {NNN}` | Update one feature design | update only |

## Instructions

The user invoked: `/tech-design $ARGUMENTS`

### Step 1: Parse arguments and plan the run

Determine which agents to run based on `$ARGUMENTS`:

- **`api`**: API contract designer only. Scope defaults to `all`.
- **`api reconcile`**: API contract designer in reconcile mode — re-reads all existing module designs and resolves interface mismatches.
- **`module {name}`**: Single module. Valid names: `market-transport`, `market-session`, `market-sequencer`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`. For `market-api`, use `api` instead. For `market-app`, use `wiring` instead.
- **`module all`**: All 8 non-api, non-app modules. Use module-designer for each.
- **`wiring`**: Wiring designer only (market-app).
- **`concurrency`**: Concurrency/threading/memory designer only. Scope defaults to `all`.
- **`serialization`**: Serialization/wire format designer only. Scope defaults to `all`.
- **`feature {NNN}`**: Single feature. Look up feature name from `docs/system-design/features/{NNN}/_index.md`.
- **`feature all`**: Scan `docs/system-design/features/` for all features that have both `requirements.md` and `design.md`. Run feature-designer for each.
- **`test module {name}`**: Test designer with input `module {name}`.
- **`test feature {NNN}`**: Test designer with input `feature {NNN}`.
- **`test integration`**: Test designer with input `integration`.
- **`test system`**: System test scenario generator. Reads all feature `requirements.md` files, filters ACs to those observable via FIX wire (ExecutionReports, MarketData, filesystem outputs), and maps each surviving AC to a concrete FIX scenario (what to send, what to assert). No decision elicitation — exempt from the two-pass model. Output: `docs/tech-design/system-tests-scenarios.md`.
- **`synthesize`**: Synthesis agent only.
- **`all`**: Full team run across all 5 phases (0–4).
- **`update`** (no target): Run synthesis first (Phase 4) to identify what changed, then re-run all affected agents in update mode. See "Update Mode Execution" below.
- **`update {target}`**: Re-run a specific agent in update mode without running synthesis first. Valid targets: `api`, `module {name}`, `module all`, `wiring`, `concurrency`, `serialization`, `feature {NNN}`. The agent reads its existing output file and the current language-agnostic docs, then produces an incremental update with a Change Log.
- If arguments don't match any of the above, show available commands and stop.

### Step 2: Decision Elicitation (Two-Pass Model)

Before launching any production agent, run a **Pass 1 analysis agent** to surface implementation decisions where two or more options are genuinely viable. Then present each decision to the user one at a time before producing the document.

**Applies to:** All single-agent commands — `api`, `module {name}`, `wiring`, `concurrency`, `serialization`, `feature {NNN}`, `test module {name}`, `test feature {NNN}`, `test integration`, and all `update {target}` variants.

**Exempt:** `all`, `module all`, `feature all` (batch runs — too many parallel agents for interactive decisions), `synthesize` (reads only, makes no design choices), and `test system` (reads all features and maps ACs to scenarios — no design choices to surface).

---

#### Pass 1 — Decision Elicitation

Launch a lightweight analysis agent before each production agent run.

**Analysis agent prompt:**

```
Today's date is $CURRENT_DATE.

TASK: Decision Elicitation (Pass 1 of 2)
INPUT: {MODULE_NAME={name} | FEATURE_NUMBER={NNN} | SCOPE=all | TEST_TARGET={target}}
MODE: {INITIAL | UPDATE}

Read the same documents the production agent would read for this command.

Your goal is NOT to produce the design document. Your goal is to identify every implementation decision where two or more options are genuinely viable — where a reasonable Java engineer could choose either and both would be defensible given the requirements, applicable design patterns, and Java best practices.

**What qualifies as a decision to surface:**
- A choice between data structures where performance or allocation trade-offs are real and non-trivial (e.g., HashMap vs. LongHashMap vs. array-indexed; synchronized vs. lock-free)
- A class decomposition choice where responsibilities could reasonably go in different places (e.g., inline in caller vs. extracted class)
- A concurrency approach where two valid patterns exist (e.g., per-record locking vs. copy-on-write vs. CAS)
- An interface design choice that meaningfully affects caller ergonomics or testability
- A caching or pooling strategy where the trade-offs between memory, latency, and complexity are real
- A Spring/DI wiring choice that affects flexibility or startup behavior
- A test strategy choice where unit vs. integration vs. property-based has meaningful implications
- An SBE schema layout or codec choice where multiple valid designs exist

**What does NOT qualify (make these choices yourself):**
- Decisions where one option is clearly superior given the allocation-free constraint, existing module conventions, or existing ADRs
- Decisions already resolved in the system-design documents or existing tech-design documents
- Minor naming or formatting choices
- Decisions identical to ones already made in sibling module or feature designs

**Return format — output ONLY this block, nothing else:**

DECISIONS_START
{If no decisions need user input, output exactly: NO_DECISIONS_REQUIRED}
{Otherwise, one entry per decision:}

DECISION: {short title}
CONTEXT: {1-2 sentences: why this decision matters and what it affects in the implementation}
CRITERIA: {The 2-3 most relevant considerations for this decision — requirements being served, applicable Java/domain pattern, performance constraint}
OPTIONS:
  A) {option — concrete description including key classes/patterns involved} — {key trade-off}
  B) {option — concrete description} — {key trade-off}
  [C) optional third option if genuinely viable]
RECOMMENDATION: {A|B|C} — {one sentence rationale grounded in the criteria}

---
{repeat for each decision}
DECISIONS_END
```

**After receiving the analysis agent output:**

1. Parse the `DECISIONS_START...DECISIONS_END` block.
2. If the output is `NO_DECISIONS_REQUIRED`, skip to Pass 2 immediately.
3. Otherwise, present decisions **one at a time**. For the first decision:

```
Before producing the [document name], I need your input on [N] implementation decision(s). Here's decision 1 of N:

**Decision 1 — {title}**
{CONTEXT}

**Key considerations:** {CRITERIA}

  A) {description} — {trade-off}
  B) {description} — {trade-off}

  Recommendation: **{letter}** — {rationale}

Your choice? [A/B/C or press Enter to accept recommendation]
```

4. Wait for the user to respond. Accept:
   - A letter (`A`, `B`, `C`) to choose that option
   - Enter / blank to accept the recommendation
   - Free text to specify a custom answer (use verbatim in the production prompt)
5. Record the answer, then present the next decision in the same format. Repeat until all decisions are answered.
6. Once all decisions are answered, proceed to Pass 2.

---

#### Pass 2 — Document Production

Launch the production agent with all decisions pre-resolved. Prepend the following to the standard agent prompt:

```
PRE-DECIDED CHOICES (use these exactly — do not reconsider them):
  Decision: {title} → {chosen option letter}: {chosen option description}
  [repeat for each decision]

These choices have been confirmed by the user. Record each one in a Decisions table in your output with its rationale. Do not present these as open questions.
```

---

### Step 3: Execute agents in phase order

For **`all`** (full team run), execute phases sequentially (no decision elicitation — batch mode):

**Phase 0 — API Contract Design:**
1. Read `.ai/agents/tech-design/api-contract-designer.md`.
2. Launch the API contract designer agent with scope `all`. Pass the full definition file as the prompt, prepended with:
   ```
   Today's date is $CURRENT_DATE.

   INPUT: SCOPE=all

   Read all documents listed in your 'Documents to Read' section, then produce the structured design document described in your 'Output Format' section. Include code snippets (interface declarations, method signatures, enum definitions) where they clarify the design, but do not produce compilable source files.
   ```
3. Save output to `docs/tech-design/modules/market-api.md`.
4. Report Phase 0 completion to the user.

**Phase 1 — Module Designs + Cross-Cutting Designs:**
1. Read all Phase 1 agent definition files: `.ai/agents/tech-design/module-designer.md`, `.ai/agents/tech-design/wiring-designer.md`, `.ai/agents/tech-design/concurrency-designer.md`, and `.ai/agents/tech-design/serialization-designer.md`.
2. Launch all Phase 1 agents in parallel:
   - 7 module-designer agents (one per module, excluding `market-api` and `market-app`)
   - 1 wiring-designer agent for `market-app`
   - 1 concurrency-designer agent with scope `all`
   - 1 serialization-designer agent with scope `all`

   Pass each agent its full definition file as the prompt, prepended with:
   ```
   Today's date is $CURRENT_DATE.

   INPUT: {MODULE_NAME={module-name} | SCOPE=all}

   IMPORTANT: The API contract design for market-api has been completed and saved to docs/tech-design/modules/market-api.md. Read this file first — it defines all cross-module interfaces, domain types, and enums that your module depends on. Your design must be consistent with these contracts.

   Read all documents listed in your 'Documents to Read' section, then produce the structured design document described in your 'Output Format' section. Include code snippets (method signatures, field declarations, key algorithm sketches) where they clarify the design, but do not produce compilable source files.
   ```
3. Save module outputs to `docs/tech-design/modules/{module-name}.md`.
4. Save concurrency output to `docs/tech-design/concurrency.md`.
5. Save serialization output to `docs/tech-design/serialization.md`.
6. Report Phase 1 completion to the user with file count.

**Phase 2 — Feature Designs:**
1. Scan `docs/system-design/features/` for features with both `requirements.md` and `design.md`.
2. Read `.ai/agents/tech-design/feature-designer.md`.
3. Launch one feature-designer agent per qualifying feature, in parallel. Include in the prompt:
   ```
   Today's date is $CURRENT_DATE.

   INPUT: FEATURE_NUMBER={NNN}

   IMPORTANT: Before starting, read the Phase 0 and Phase 1 designs. The API contract design is at docs/tech-design/modules/market-api.md. Module designs are in docs/tech-design/modules/. The concurrency design is at docs/tech-design/concurrency.md. The serialization design is at docs/tech-design/serialization.md. Read all design files relevant to this feature — they contain the interface contracts, class structures, thread ownership, and wire format boundaries you should reference.

   Then read all documents listed in your 'Documents to Read' section and produce the structured design document described in your 'Output Format' section. Include code snippets where they clarify the design, but do not produce compilable source files.
   ```
4. Look up each feature's folder name (e.g., `001-clob-matching-engine`) and save output to `docs/tech-design/features/{folder-name}.md`.
5. Report Phase 2 completion to the user.

**Phase 3 — Test Designs:**
1. Read `.ai/agents/tech-design/test-designer.md`.
2. Launch test-designer agents in parallel — one per module and one per feature that was designed in Phase 2, plus one for integration tests. Include in the prompt:
   ```
   Today's date is $CURRENT_DATE.

   INPUT: {module {name} | feature {NNN} | integration}

   IMPORTANT: Before starting, read the relevant module and feature design documents in docs/tech-design/modules/ and docs/tech-design/features/. These contain the class structures and data flows your tests should validate.

   Then read all documents listed in your 'Documents to Read' section and produce the structured design document described in your 'Output Format' section. Include code snippets where they clarify the design, but do not produce compilable test files.
   ```
3. Save module test designs to `docs/tech-design/modules/{module-name}-tests.md`.
4. Save feature test designs to `docs/tech-design/features/{folder-name}-tests.md`.
5. Save integration test design to `docs/tech-design/integration-tests.md`.
6. Report Phase 3 completion to the user.

**For `test system` (system test scenario generator):**
1. Scan `docs/system-design/features/` for all features that have a `requirements.md`.
2. Read `docs/tech-design/system-tests.md` — the system test infrastructure design.
3. Read `docs/system-design/system/api-contracts.md` — FIX message fields and wire format.
4. Launch a single production agent (no Pass 1 analysis — exempt from two-pass model) with the following prompt:
   ```
   Today's date is $CURRENT_DATE.

   TASK: System Test Scenario Generator

   Read the following documents:
   - docs/tech-design/system-tests.md — system test infrastructure (FixTestClient, MarketDataTestClient, base classes, test modules)
   - docs/system-design/system/api-contracts.md — FIX message fields and wire format
   - All docs/system-design/features/*/requirements.md files — acceptance criteria for every feature

   Your goal: produce a comprehensive system test scenario catalog at docs/tech-design/system-tests-scenarios.md.

   For each feature's acceptance criteria:
   1. Classify each AC as one of:
      - WIRE_OBSERVABLE: verifiable using only what arrives on the FIX wire (ExecutionReports, MarketData) or the filesystem (settlement files, watermarks)
      - INTERNAL_STATE: requires internal state inspection (Chronicle Queue contents, DB rows, SBE message details) — cannot be verified from outside
      - PARTIAL: partially observable on the wire with caveats
   2. For every WIRE_OBSERVABLE and PARTIAL AC, produce a concrete scenario entry.

   Output format for docs/tech-design/system-tests-scenarios.md:

   # System Test Scenario Catalog

   > Source: docs/system-design/features/*/requirements.md, docs/tech-design/system-tests.md
   > Total ACs surveyed: {N}
   > Wire-observable ACs: {N} (full) + {N} (partial)
   > Internal-state-only ACs: {N} (deferred to unit/integration tier)

   ## Coverage Summary

   | Feature | Total ACs | Wire-Observable | Partial | Internal Only |
   |---------|-----------|-----------------|---------|---------------|

   ## Scenario Catalog

   Group scenarios by test class (matching the 12 test classes defined in system-tests.md). For each scenario:

   ### {TestClassName} (Topology A / Topology B / Both)

   #### ST-{NNN}: {Scenario Name}
   **AC:** {AC-ID(s)}
   **Topology:** A / B / Both
   **Test method:** `should_{behavior}_when_{condition}`
   **Setup:** {pre-conditions — instruments, sessions, resting orders if any}
   **Steps:**
   1. Send: {FIX message type} — {key fields}
   2. Assert: {FIX message type received} — {key field assertions}
   {repeat for each step}
   **Teardown:** {if any — cancel resting orders, logout}
   **Notes:** {any caveats, especially for PARTIAL ACs}

   ## Deferred ACs (Internal State Only)

   | AC ID | Feature | Reason | Test Tier |
   |-------|---------|--------|-----------|

   At the end, update the GitLab issue(s) to reflect any task state changes (tick acceptance checkboxes, close completed issues — see CLAUDE.md §"Task Tracking").
   ```
5. Save output to `docs/tech-design/system-tests-scenarios.md`.

**Phase 4 — Synthesis:**
1. Read `.ai/agents/tech-design/synthesis.md`.
2. Launch synthesis agent with:
   ```
   Today's date is $CURRENT_DATE.

   The following design documents were produced by the Java design team. Read ALL of them, then perform the synthesis described in your checklist and produce the output described in your 'Output Format' section.

   API contract design: docs/tech-design/modules/market-api.md
   Module designs: {list all other files in docs/tech-design/modules/}
   Concurrency design: docs/tech-design/concurrency.md
   Serialization design: docs/tech-design/serialization.md
   Feature designs: {list all files in docs/tech-design/features/}
   ```
3. Save to `docs/tech-design/synthesis.md`.

For **individual commands** (not `all`), apply the two-pass model described in Step 2:
1. Read the relevant agent definition file(s).
2. **Pass 1:** Launch the analysis agent (prompt in Step 2) scoped to this command. Collect user decisions one at a time.
3. **Pass 2:** Launch the production agent with resolved decisions prepended to the standard prompt. The agent should read any existing designs from earlier phases if available on disk.

For **`api reconcile`**, run the API contract designer with scope `reconcile` — it will read all existing module designs, identify interface mismatches, and produce an updated `market-api.md` with a Reconciliation Notes section explaining what changed and why. Apply the two-pass model: the analysis agent focuses on decisions about how to resolve each mismatch.

**Update Mode Execution:**

For **`update`** (no target):
1. Run the synthesis agent first (same as `synthesize` command) to identify mismatches between language-agnostic design docs and existing Java designs.
2. Review the synthesis output. For each mismatch or stale section identified, determine which agent(s) need to re-run.
3. For each affected agent, apply the two-pass model in update mode — the analysis agent reads the existing output and identifies only decisions that have changed or are newly ambiguous.
4. Re-run each production agent with `MODE=update` and resolved decisions. The agent will read its existing output, compare against current source docs, and produce an incremental update preserving unchanged sections.
5. Save updated designs to the same file paths (overwriting the previous versions).
6. Report which agents were re-run and summarize the Change Log entries from each.

For **`update {target}`**:
1. Skip synthesis — apply the two-pass model directly to the specified agent.
2. **Pass 1:** Analysis agent reads the existing output file and identifies only decisions that have changed or are newly ambiguous due to upstream changes.
3. **Pass 2:** Launch the production agent with resolved decisions prepended, plus:
   ```
   Today's date is $CURRENT_DATE.

   INPUT: {appropriate SCOPE or MODULE_NAME or FEATURE_NUMBER} MODE=update

   Read your existing design output at {output file path}. Then read all documents listed in your 'Documents to Read' section. Compare the existing design against the current source documents and produce an updated design that preserves unchanged sections and modifies only what has changed. Include a ## Change Log section at the end listing each change with a brief reason.
   ```
4. Save the updated design to the same file path (overwriting the previous version).
5. Report the Change Log entries to the user.

### Step 3: Save outputs

**File paths:**
- API contract design: `docs/tech-design/modules/market-api.md`
- Module designs: `docs/tech-design/modules/{module-name}.md`
- Concurrency design: `docs/tech-design/concurrency.md`
- Serialization design: `docs/tech-design/serialization.md`
- Feature designs: `docs/tech-design/features/{folder-name}.md` (use the feature folder name, e.g., `001-clob-matching-engine`)
- Module test designs: `docs/tech-design/modules/{module-name}-tests.md`
- Feature test designs: `docs/tech-design/features/{folder-name}-tests.md`
- Integration test design: `docs/tech-design/integration-tests.md`
- System test scenario catalog: `docs/tech-design/system-tests-scenarios.md`
- Synthesis: `docs/tech-design/synthesis.md`

The agent output already includes its own header — save it directly without adding a wrapper.

### Step 4: Report to the user

After all phases complete:
- List every design file created, grouped by phase.
- Show total counts: modules designed, features designed, test designs created.
- If synthesis ran, show the Overall Status and Tier 1 issue count.
- If synthesis found interface mismatches between modules and market-api, suggest running `/tech-design api reconcile` to resolve them.
- If any agent failed or a source document was missing, report it clearly with the phase and agent that failed.
- Show which phases completed and which were skipped.
