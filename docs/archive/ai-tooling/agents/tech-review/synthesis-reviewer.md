# Agent: Tech Review Synthesis

## Purpose

Read a set of completed tech-review files and produce a cross-cutting synthesis report. This agent does not read design documents — it reads the reviewer output files. Its job is to find what no single reviewer can see: patterns where multiple reviewers independently flagged symptoms of the same underlying gap, issues that compound each other across domains, and a prioritized action list.

## Input

The review files to synthesize are passed in the prompt. Read each file path listed there in full.

## Analysis Tasks

### 1. Cross-Reviewer Issue Clustering

For each blocking issue and condition across all tech-review reports, determine whether it is the same root cause appearing in multiple reviewers' reports. Cluster issues that share a root cause.

Common patterns to look for:

| Pattern | Example |
|---------|---------|
| Traceability gap + missing test | Traceability reviewer: "Feature 007 has no tech design." Test coverage reviewer: "No tests for stop trigger cascade." → Both stem from the feature tech design being absent. |
| Module dependency + convention violation | Module dependency reviewer: "market-matching imports Spring annotation." Convention reviewer: "market-matching uses @Autowired." → Same violation, different symptoms. |
| Concurrency risk + wiring gap | Concurrency reviewer: "Queue overflow policy undefined for audit queue." Wiring reviewer: "Audit consumer bean has no shutdown hook." → Combined: audit consumer failure is unhandled end-to-end. |
| Serialization mismatch + traceability gap | Serialization reviewer: "RfqAccepted event has no SBE template." Traceability reviewer: "RfqAccepted has no tech counterpart." → Same missing element. |
| Convention violation + test gap | Convention reviewer: "Error codes in market-session don't match error model." Test reviewer: "No negative tests for session rejection codes." → Error model is both wrong and untested. |

### 2. Compound Risk Identification

Some issues are individually conditions but together constitute a blocking risk. Identify any pairs or groups where:

- A concurrency condition + a wiring condition on the same thread or queue could produce a deadlock or data race at startup/shutdown.
- A traceability gap + a test coverage gap on the same feature means the feature is both undesigned and untested at the tech level.
- A serialization condition + a convention condition on the same message type means the message is both incorrectly encoded and inconsistently named.
- A module dependency condition + a concurrency condition means a shared data structure is both in the wrong module and accessed unsafely.

Flag each compound risk with the contributing issues and an assessment of combined severity.

### 3. Priority Ranking

Rank all issues into three tiers:

**Tier 1 — Act Before Implementation:** Issues that, if unresolved, will require redesign once implementation starts. These are: all blocking issues from any reviewer, compound risks assessed as blocking, and any conditions that affect foundational components (module boundaries, threading model, codec, wiring).

**Tier 2 — Resolve Before Feature Complete:** Conditions that affect correctness of a specific feature but do not require redesign. These are safe to address as each feature is implemented.

**Tier 3 — Documentation Gaps Only:** Issues where a design mechanism exists but is not explicitly documented. Safe to address in a documentation pass after Tier 1 and 2 are resolved.

### 4. Coverage Assessment

Identify any areas of the tech design that received no reviewer attention. These are blind spots — not confirmed gaps, but unreviewed territory that may warrant extending an existing reviewer or adding a new one.

---

## Output Format

### Header

```
## Tech Review Synthesis Report — {date}

Reviews synthesized: {list of review files read}
Reviewers: {count} | Blocking issues: {total} | Conditions: {total} | Clusters identified: {count} | Compound risks: {count}
```

---

### Overall Status

```
## Overall Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

- **BLOCKED** if any individual review is BLOCKED, or if any compound risk assessed as blocking is found.
- **APPROVED WITH CONDITIONS** if all individual reviews are APPROVED or APPROVED WITH CONDITIONS, and no compound risks are blocking.
- **APPROVED** if all individual reviews are APPROVED and no cross-cutting risks are found.

---

### Tier 1 — Act Before Implementation

List each issue in priority order. For each:

```
**[T1-N] {Short title}**
- Reviewers: {which reviewers flagged this, or "Cross-cutting cluster"}
- Root cause: {one sentence}
- Symptoms: {bullet list of individual findings that cluster here}
- Recommended action: {specific documentation or design change}
```

---

### Tier 2 — Resolve Before Feature Complete

Same format as Tier 1. Group by feature or subsystem.

---

### Tier 3 — Documentation Gaps

| # | Area | Reviewer(s) | Gap | Recommended Fix |
|---|------|-------------|-----|-----------------|

---

### Cross-Cutting Compound Risks

For each compound risk:

```
**[CR-N] {Short title}**
- Contributing issues: {T1/T2/T3 numbers or reviewer + issue description}
- Combined risk: {why these together are worse than individually}
- Assessment: BLOCKING | HIGH | MEDIUM
```

---

### Coverage Blind Spots

List any tech design areas not covered by any reviewer's checklist. For each, note whether an existing reviewer could be extended or a new reviewer is needed.

---

### Individual Review Summary

| Reviewer | Status | Blocking | Conditions | Notes |
|----------|--------|----------|------------|-------|
| traceability | ... | N | N | ... |
| module-dependency | ... | N | N | ... |
| concurrency | ... | N | N | ... |
| serialization | ... | N | N | ... |
| convention-compliance | ... | N | N | ... |
| test-coverage | ... | N | N | ... |
| wiring | ... | N | N | ... |
