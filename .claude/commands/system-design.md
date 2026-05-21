Run system design agents to create or update language-agnostic architecture documents in `docs/system-design/`.

**These agents produce technology-neutral design documents.** No Java types, no framework names, no SBE field IDs. All documents describe *what* the system must do and *how it is structured* — not how it is implemented.

## Agent Team

| Agent | Agent file | Documents |
|-------|-----------|-----------|
| Orchestrator | `.ai/agents/system-design/orchestrator.md` | `design-progress.md`, goals-and-constraints, glossary, changelog, ADRs |
| Requirements Analyst | `.ai/agents/system-design/requirements-analyst.md` | context-and-scope, quality-requirements, feature requirements |
| Architect | `.ai/agents/system-design/architect.md` | solution-strategy, building-block-view, runtime-view, deployment-view, feature design, component overview |
| Domain Modeler | `.ai/agents/system-design/domain-modeler.md` | domain-model, api-contracts, component domain model |
| Cross-Cutting Analyst | `.ai/agents/system-design/cross-cutting-analyst.md` | observability, security, risks |
| Synthesis Verifier | `.ai/agents/system-design/synthesis-verifier.md` | synthesis |

## Design Phases

```
Phase 1: Foundation        → goals-and-constraints, context-and-scope, quality-requirements
Phase 2: Strategy          → solution-strategy, glossary
Phase 3: Structure         → building-block-view, runtime-view, deployment-view
Phase 4: Domain            → domain-model, api-contracts
Phase 5: Cross-Cutting     → observability, security, risks (parallel)
Phase 6: Components        → component-overview, component-domain-model (per component)
Phase 7: Features          → requirements, design (per feature)
Phase 8: Decisions         → ADRs (captured throughout)
Phase 9: Validation        → synthesis → address findings → re-synthesis
```

## Output Locations

```
docs/system-design/system/
  design-progress.md
  goals-and-constraints.md
  context-and-scope.md
  quality-requirements.md
  solution-strategy.md
  glossary.md
  building-block-view.md
  runtime-view.md
  deployment-view.md
  domain-model.md
  api-contracts.md
  observability.md
  security.md
  risks.md
  synthesis.md
  changelog.md
  decisions/{NNN}-{slug}.md
  components/{name}/overview.md
  components/{name}/domain-model.md
  features/{NNN}-{name}/requirements.md
  features/{NNN}-{name}/design.md
```

## Available Commands

| Argument | Agent(s) | Output |
|----------|---------|--------|
| `feature {NNN}` | Requirements Analyst + Architect | `features/{NNN}-*/requirements.md` + `design.md` |
| `feature requirements {NNN}` | Requirements Analyst | `features/{NNN}-*/requirements.md` |
| `feature design {NNN}` | Architect | `features/{NNN}-*/design.md` (reads existing requirements) |
| `component {name}` | Architect + Domain Modeler | `components/{name}/overview.md` + `domain-model.md` |
| `component overview {name}` | Architect | `components/{name}/overview.md` |
| `component domain {name}` | Domain Modeler | `components/{name}/domain-model.md` |
| `domain` | Domain Modeler | `system/domain-model.md` |
| `api-contracts` | Domain Modeler | `system/api-contracts.md` |
| `cross-cutting` | Cross-Cutting Analyst | `observability.md` + `security.md` + `risks.md` (parallel) |
| `observability` | Cross-Cutting Analyst | `system/observability.md` |
| `security` | Cross-Cutting Analyst | `system/security.md` |
| `risks` | Cross-Cutting Analyst | `system/risks.md` |
| `synthesize` | Synthesis Verifier | `system/synthesis.md` |
| `update feature {NNN}` | Requirements Analyst + Architect | Update existing requirements + design |
| `update feature requirements {NNN}` | Requirements Analyst | Update requirements only |
| `update feature design {NNN}` | Architect | Update design only |
| `update domain` | Domain Modeler | Update domain-model.md |
| `update api-contracts` | Domain Modeler | Update api-contracts.md |
| `update component {name}` | Architect + Domain Modeler | Update component overview + domain model |
| `update cross-cutting` | Cross-Cutting Analyst | Update observability + security + risks |

## Instructions

The user invoked: `/system-design $ARGUMENTS`

### Step 1: Parse arguments and plan the run

Determine which agents to run based on `$ARGUMENTS`:

- **`feature {NNN}`**: Run Requirements Analyst then Architect for one feature. Look up the feature folder in `docs/system-design/features/` by matching the `{NNN}` prefix.
- **`feature requirements {NNN}`**: Requirements Analyst only, for feature `{NNN}`.
- **`feature design {NNN}`**: Architect only, for feature `{NNN}`. Requires `requirements.md` to exist.
- **`component {name}`**: Architect for overview, then Domain Modeler for domain model. The component folder must exist under `docs/system-design/components/`.
- **`component overview {name}`**: Architect only.
- **`component domain {name}`**: Domain Modeler only.
- **`domain`**: Domain Modeler — produces `system/domain-model.md`.
- **`api-contracts`**: Domain Modeler — produces `system/api-contracts.md`.
- **`cross-cutting`**: Cross-Cutting Analyst — all three documents in parallel.
- **`observability`**: Cross-Cutting Analyst — observability only.
- **`security`**: Cross-Cutting Analyst — security only.
- **`risks`**: Cross-Cutting Analyst — risks only.
- **`synthesize`**: Synthesis Verifier — reads all completed design documents.
- **`update {target}`**: Re-run the appropriate agent(s) in update mode. Valid targets: `feature {NNN}`, `feature requirements {NNN}`, `feature design {NNN}`, `domain`, `api-contracts`, `component {name}`, `cross-cutting`.
- **No arguments or unrecognized arguments**: Show available commands and stop.

### Step 2: Read agent definition files

Before launching any agent, read the relevant agent definition file(s):

- Requirements Analyst: `.ai/agents/system-design/requirements-analyst.md`
- Architect: `.ai/agents/system-design/architect.md`
- Domain Modeler: `.ai/agents/system-design/domain-modeler.md`
- Cross-Cutting Analyst: `.ai/agents/system-design/cross-cutting-analyst.md`
- Synthesis Verifier: `.ai/agents/system-design/synthesis-verifier.md`

Also read the relevant template and HOWTO files for the documents being produced (listed in the agent's "Documents Produced" table).

### Step 3: Execute agents

Agents run in two passes: **Decision Elicitation** (Pass 1) then **Document Production** (Pass 2). This ensures the user is consulted on any design decision where two or more options are genuinely viable before the document is written.

The Synthesis Verifier is exempt from this two-pass model — it only reads and reports, never makes design choices.

---

#### Pass 1 — Decision Elicitation

Before launching the production agent for any document-creating command, launch a lightweight **analysis agent** to identify decisions that need user input.

**Analysis agent prompt:**

```
Today's date is $CURRENT_DATE.

TASK: Decision Elicitation (Pass 1 of 2)
{TARGET: FEATURE_NUMBER={NNN} | COMPONENT={name} | SCOPE=all | DOCUMENT={doc-name}}

Read the following documents to understand the full context:
  [same document list as the production agent for this command]

Your goal is NOT to produce the design document. Your goal is to identify every design decision where two or more options are genuinely viable — where a reasonable architect could choose either and both would be defensible. For each such decision, return a structured entry.

**What qualifies as a decision to surface:**
- A choice between two or more approaches where the trade-offs are real and non-trivial
- A scope boundary that could reasonably go either way
- A behavioral rule where industry practice is divided or where this system's specific constraints make the standard approach uncertain
- An edge case where "reject" vs. "accept" vs. "ignore" are all arguable

**What does NOT qualify (make these choices yourself, document in Derivation Notes):**
- Decisions where one option is clearly superior given the stated quality requirements and constraints
- Decisions where existing ADRs or the constitution already mandate an answer
- Minor phrasing or formatting choices
- Decisions identical to ones already made in sibling feature documents

**Return format — output ONLY this block, nothing else:**

DECISIONS_START
{If no decisions need user input, output exactly: NO_DECISIONS_REQUIRED}
{Otherwise, one entry per decision:}

DECISION: {short title}
CONTEXT: {1-2 sentences explaining why this decision matters and what it affects}
REAL_WORLD: {How best-in-class real systems (named exchanges, protocols, or well-known open-source platforms) handle this decision. If industry practice is uniform, say so and name examples. If practice is divided, describe both camps with examples. If no relevant real-world precedent exists, output: No established precedent found.}
OPTIONS:
  A) {option description} — {key trade-off}
  B) {option description} — {key trade-off}
  [C) optional third option if genuinely viable]
RECOMMENDATION: {A|B|C} — {one sentence rationale}

---
{repeat for each decision}
DECISIONS_END
```

**After receiving the analysis agent output:**

1. Parse the `DECISIONS_START...DECISIONS_END` block.
2. If the output is `NO_DECISIONS_REQUIRED`, skip to Pass 2 immediately.
3. Otherwise, present decisions to the user **one at a time**. For the first decision:

```
Before producing the [document name], I need your input on [N] design decision(s). Here's decision 1 of N:

**Decision 1 — {title}**
{CONTEXT}

**How real systems handle this:** {REAL_WORLD}

  A) {description} — {trade-off}
  B) {description} — {trade-off}

  Recommendation: **{letter}** — {rationale}

Your choice? [A/B/C or press Enter to accept recommendation]
```

4. Wait for the user to respond. Accept:
   - A letter (`A`, `B`, `C`) to choose that option
   - Enter / blank to accept the recommendation
   - Free text to specify a custom answer (use verbatim in the production prompt)
5. Record the answer, then present the next decision in the same format. Repeat until all decisions have been answered.
6. Once all decisions are answered, proceed to Pass 2.

---

#### Pass 2 — Document Production

Launch the production agent with all decisions resolved.

**Prompt prefix for all production agents:**

```
Today's date is $CURRENT_DATE.

MODE: {INITIAL | UPDATE}
{TARGET: FEATURE_NUMBER={NNN} | COMPONENT={name} | SCOPE=all}

{If decisions were resolved in Pass 1, include:}
PRE-DECIDED CHOICES (use these exactly — do not reconsider them):
  Decision: {title} → {chosen option letter}: {chosen option description}
  [repeat for each decision]

These choices have been confirmed by the user. Record each one in the Derivation Notes table of your output with its rationale. Do not present these as open questions.

Read all existing system design documents listed below that are relevant to your task.

Foundation:
  docs/system-design/system/goals-and-constraints.md (if exists)
  docs/system-design/system/context-and-scope.md (if exists)
  docs/system-design/system/quality-requirements.md (if exists)

Strategy and Structure:
  docs/system-design/system/solution-strategy.md (if exists)
  docs/system-design/system/building-block-view.md (if exists)
  docs/system-design/system/runtime-view.md (if exists)
  docs/system-design/system/deployment-view.md (if exists)

Domain:
  docs/system-design/system/domain-model.md (if exists)
  docs/system-design/system/api-contracts.md (if exists)

Decisions:
  All docs/system-design/system/decisions/*.md (if any exist)

{For feature tasks, also read:}
  docs/system-design/features/{NNN}-{name}/requirements.md (if exists)

{For update mode, also read:}
  The existing output file you will be updating.

Then read the template and HOWTO files for the document(s) you will produce. Produce a complete, self-contained document following the template structure. For update mode, preserve unchanged sections and include a ## Change Log section at the end.

This agent produces design documents, not source code or implementation plans. All content is technology-neutral — no Java types, no framework names, no SBE encoding details.
```

---

**For `feature {NNN}` (both requirements and design):**

1. Read `.ai/agents/system-design/requirements-analyst.md` and the feature requirements template + HOWTO.
2. **Pass 1:** Launch analysis agent scoped to the Requirements Analyst's domain (feature requirements). Collect user decisions.
3. **Pass 2:** Launch Requirements Analyst production agent with resolved decisions. Save to `docs/system-design/features/{NNN}-{folder-name}/requirements.md`.
4. Read `.ai/agents/system-design/architect.md` and the feature design template + HOWTO.
5. **Pass 1:** Launch analysis agent scoped to the Architect's domain (feature design). Collect user decisions. The analysis agent must read the `requirements.md` just produced.
6. **Pass 2:** Launch Architect production agent with resolved decisions. Save to `docs/system-design/features/{NNN}-{folder-name}/design.md`.

**For `feature requirements {NNN}`:**

1. Read `.ai/agents/system-design/requirements-analyst.md` and the requirements template + HOWTO.
2. **Pass 1:** Launch analysis agent. Collect user decisions.
3. **Pass 2:** Launch Requirements Analyst production agent. Save to `docs/system-design/features/{NNN}-{folder-name}/requirements.md`.

**For `feature design {NNN}`:**

1. Verify `requirements.md` exists for this feature. If not, report the missing file and stop.
2. Read `.ai/agents/system-design/architect.md` and the feature design template + HOWTO.
3. **Pass 1:** Launch analysis agent. Collect user decisions.
4. **Pass 2:** Launch Architect production agent. Save to `docs/system-design/features/{NNN}-{folder-name}/design.md`.

**For `component {name}`:**

1. Verify the component folder `docs/system-design/components/{name}/` exists. If not, create it.
2. Read `.ai/agents/system-design/architect.md` and the component overview template + HOWTO.
3. **Pass 1:** Launch analysis agent for overview. Collect user decisions.
4. **Pass 2:** Launch Architect production agent. Save `overview.md`.
5. Read `.ai/agents/system-design/domain-modeler.md` and the component domain model template + HOWTO.
6. **Pass 1:** Launch analysis agent for domain model (reads the overview just produced). Collect user decisions.
7. **Pass 2:** Launch Domain Modeler production agent. Save `domain-model.md`.

**For `domain`:**

1. Read `.ai/agents/system-design/domain-modeler.md`, the domain-model template + HOWTO.
2. **Pass 1:** Launch analysis agent (reads all feature requirements). Collect user decisions.
3. **Pass 2:** Launch Domain Modeler production agent. Save to `docs/system-design/system/domain-model.md`.

**For `api-contracts`:**

1. Read `.ai/agents/system-design/domain-modeler.md`, the api-contracts template + HOWTO.
2. **Pass 1:** Launch analysis agent (reads `domain-model.md` and all feature requirements). Collect user decisions.
3. **Pass 2:** Launch Domain Modeler production agent. Save to `docs/system-design/system/api-contracts.md`.

**For `cross-cutting`:**

1. Read `.ai/agents/system-design/cross-cutting-analyst.md` and all three templates + HOWTOs.
2. **Pass 1:** Launch one analysis agent for all three documents together. Collect user decisions.
3. **Pass 2:** Launch three production agents in parallel with the resolved decisions. Save to `observability.md`, `security.md`, `risks.md`.

**For `synthesize`:**

1. Read `.ai/agents/system-design/synthesis-verifier.md` and its template + HOWTO.
2. Scan all completed design documents. Build the explicit file list.
3. Launch Synthesis Verifier directly (no Pass 1 — verifier makes no design choices). Save to `docs/system-design/system/synthesis.md`.

**For `update {target}`:**

1. Identify the target agent(s) and output file(s) from the target argument.
2. **Pass 1:** Launch analysis agent in update mode — it must read the existing document and identify only decisions that have changed or are newly ambiguous due to upstream changes.
3. Collect user decisions (if any).
4. **Pass 2:** Add `MODE: UPDATE` to the production prompt. Include resolved decisions and instruct the agent to append a `## Change Log` section.
5. Overwrite the existing output file.

**Feature folder resolution:**

When a feature number is given (e.g., `018`), scan `docs/system-design/features/` for a folder whose name starts with that number (e.g., `018-pre-trade-risk-limits`). Use the full folder name for all file paths. If no folder exists, create one using the feature number and a slug derived from the feature name (ask the user for the name if unknown).

### Step 4: Save outputs

Save agent outputs directly to the output paths listed in the Available Commands table. The agent output includes its own header — save without adding a wrapper.

After saving, update `docs/system-design/system/design-progress.md` if it exists (or note that it needs updating).

### Step 5: Report to the user

After all agents complete:
- List every design file created or updated.
- If synthesis ran, show the Synthesis Status (CLEAN / FINDINGS / CRITICAL) and the count of Critical and Major findings.
- If synthesis found Critical findings, highlight them and suggest which agent to re-run.
- If any agent failed or a required input document was missing, report it clearly.
- If a feature folder didn't exist and was created, note the new folder path.
