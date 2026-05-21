# HOWTO: Implementation Design Synthesis

> Guide for the agent responsible for populating [synthesis.md](synthesis.md).

---

## 1. Purpose

Performs a cross-design consistency check across all implementation design documents. Identifies contradictions, gaps, and alignment issues between module designs, cross-cutting concerns, the interface catalog, and reference documents. This is the quality gate before implementation begins.

**Consumers:** The implementation planning agent uses findings to determine readiness. Human reviewers use it as a checklist before approving the tech design. All tech design agents use action items to fix issues in their documents.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| All module designs | `tech/modules/*/module-design.md` | Primary documents to check for consistency |
| All cross-cutting docs | `tech/cross-cutting/*.md` | Cross-cutting patterns that modules must follow |
| Interface catalog | `tech/interface-catalog.md` | Cross-module contracts to verify |
| Reference docs | `tech/reference/*.md` | Tech stack, conventions, and layout to verify against |
| Traceability | `tech/traceability.md` | Coverage status of system design elements |
| System synthesis | `system/synthesis.md` | Upstream consistency findings that may affect tech design |

## 3. Process

1. **Define the review scope.** List every tech design document with its last review date. This establishes the audit trail.
2. **Check cross-document consistency.** For each pair of documents that should agree, verify they do:
   - Module designs vs. interface catalog: do method signatures match?
   - Module designs vs. cross-cutting concerns: do threading models, error handling, and allocation strategies align?
   - Reference docs vs. module designs: do class names follow coding conventions? Do dependencies match the dependency management table?
3. **Check cross-cutting alignment.** For each cross-cutting concern (threading, error handling, observability, security), verify it's consistently applied across all module designs.
4. **Identify coverage gaps.** Check that every expected document exists and is complete. Are any module designs missing? Are any cross-cutting concerns unaddressed?
5. **Create action items.** For each finding, propose a resolution and assign it to the relevant document owner.

**When to involve the human designer:** Do not involve the human during the synthesis process itself — this is a mechanical verification. Present the completed synthesis to the human so they can see the full picture and prioritize action items.

**How to present findings:** "Finding: The matching module design specifies `MatchingEngine.submit(Command)` but the interface catalog specifies `MatchingEngine.submit(MatchingCommand)`. These must agree — I recommend aligning on `MatchingCommand` since it carries only matching-critical fields, which is consistent with ADR 007 (minimal matching payload). Resolution: update the module design to use `MatchingCommand`."

## 4. Section-by-Section Guidance

### Section 1: Review Scope

- **What it captures:** Every document reviewed, with date and reviewer.
- **How to populate:** List every tech design document. Record the date of this synthesis run and identify yourself as the reviewer. This creates an audit trail.
- **Completeness check:** Every tech design document is listed. No document is missed.

### Section 2: Consistency Findings

- **What it captures:** Specific contradictions or mismatches between documents.
- **How to populate:** Systematically compare document pairs. For each finding: assign a severity (Critical — blocks implementation, Major — causes confusion, Minor — cosmetic), identify the conflicting documents, describe the issue specifically, and propose a resolution. When the resolution is clear, state it as recommended. When multiple resolutions exist, present options: "The matching module lists `OrderBook` as a public API class, but the coding conventions say internal implementation classes shouldn't be public. Options: (1) make OrderBook internal and expose only through MatchingEngine; (2) keep OrderBook public as it's a legitimate API type. I recommend option 1 — most matching engine APIs hide the order book behind the engine interface."
- **Completeness check:** Every Critical and Major finding has a proposed resolution. Findings reference specific sections in specific documents.

### Section 3: Cross-Cutting Alignment

- **What it captures:** Whether cross-cutting concerns are consistently applied.
- **How to populate:** For each cross-cutting concern (threading, error handling, serialization, observability, persistence, security), check every module design for consistency. Create a row per concern with the documents checked and status (Consistent/Conflict). When a conflict exists, describe it in the notes.
- **Completeness check:** Every cross-cutting concern document is checked against every module design.

### Section 4: Coverage Gaps

- **What it captures:** Expected documentation that is missing or incomplete.
- **How to populate:** Check against the expected set of documents: one module design per building block, one test design per module, all cross-cutting concerns addressed, all reference docs complete. Report missing or incomplete documents.
- **Completeness check:** Every expected document is accounted for.

### Section 5: Action Items

- **What it captures:** Specific remediation tasks with owners and priority.
- **How to populate:** One action item per Critical or Major finding. Each has an ID, action description, owner (which document/agent), priority (based on severity), and status. Minor findings can be grouped into a single "cleanup" action item.
- **Completeness check:** Every Critical and Major finding has an action item. No action item lacks an owner.

## 5. Quality Criteria

- [ ] Every tech design document is in the review scope
- [ ] Method signatures match between module designs and interface catalog
- [ ] Threading models in module designs are consistent with the concurrency document
- [ ] Error handling in module designs is consistent with the error model document
- [ ] Class names follow coding conventions
- [ ] Dependencies match the dependency management table
- [ ] Every Critical/Major finding has an action item with an owner
- [ ] No expected document is missing

## 6. Common Pitfalls

- **Superficial review:** "Checked module X — looks fine" is not a finding. Compare specific elements: method signatures, property names, threading contracts.
- **Missing cross-cutting checks:** Each cross-cutting concern must be verified against every module that it applies to. Skipping modules leaves inconsistencies hidden.
- **Findings without resolutions:** "These two documents disagree" is incomplete. Propose which one should change and why.
- **Stale synthesis:** If documents change after synthesis, the synthesis becomes stale. Note the review date and flag when upstream documents have been modified.
- **Ignoring Minor findings:** While Minor findings don't block implementation, accumulating them creates inconsistency. Group them into cleanup tasks.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Implementation planning agent | Readiness assessment — are all Critical items resolved? | Sections 2, 5 |
| Human reviewer | Full consistency picture for sign-off | All sections |
| Tech design agents | Action items to fix in their documents | Section 5 |
| Change management | Baseline for post-change re-synthesis | All sections |
