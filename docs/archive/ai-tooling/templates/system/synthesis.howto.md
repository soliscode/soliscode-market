# HOWTO: System Design Synthesis

> Guide for the agent responsible for populating [synthesis.md](synthesis.md).

---

## 1. Purpose

Performs a comprehensive consistency check across all system design documents. Detects contradictions, gaps, stale references, and misalignments between documents that were written at different times. This is the quality gate for the system design phase.

**Consumers:** Human reviewers use this to assess design readiness before moving to tech design. The risks agent uses findings to update the risk register. Design agents use it to identify documents that need revision.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| All system design documents | `system/*.md`, `system/decisions/*.md`, `system/components/*/*.md`, `system/features/*/` | Everything being checked |
| Glossary | `system/glossary.md` | Term consistency verification |

## 3. Process

1. **Read every system design document.** This is a mechanical cross-referencing exercise. Read all documents before starting any comparisons.
2. **Check domain model vs. API contracts.** Every entity, value object, and enum that appears on the wire must have matching definitions in both documents. Flag mismatches in names, fields, or types.
3. **Check quality requirements vs. solution strategy.** Every quality requirement should be addressed by at least one tactic in the solution strategy. Flag unaddressed requirements.
4. **Check building blocks vs. runtime scenarios.** Every building block should appear in at least one runtime scenario. Every participant in a runtime scenario should be a defined block. Flag orphans in either direction.
5. **Check decision records vs. design documents.** Every ADR's chosen option should be reflected in the relevant design documents. Flag stale references to superseded decisions.
6. **Check context-and-scope vs. building blocks.** Every external actor and system should map to an integration point in the building block view.
7. **Check glossary consistency.** Scan all documents for terms that conflict with their glossary definitions, or terms used without glossary entries.
8. **Check security and observability alignment.** Verify that security trust boundaries map to building block boundaries, and that observability requirements are feasible given the architecture.
9. **Check deployment vs. runtime.** Verify that runtime data flows are realizable in every defined deployment topology.
10. **Compile findings.** Categorize as Critical, Major, or Minor. Propose resolutions. Identify coverage gaps.
11. **Create action items.** For each finding, create an actionable item with an owner and target.

**When to involve the human designer:** Do not involve the human during the analysis phase — this is mechanical cross-referencing. Present the complete findings to the human only after the synthesis is done, so they can see the full picture and prioritize fixes. Only escalate during analysis if you discover a fundamental contradiction that makes continuing the synthesis meaningless.

**How to present decisions:** When findings have multiple possible resolutions, present them: "The domain model defines an 'Expired' order state, but the API contracts don't include an expiration report message. Either (1) add an ExpirationReport message to API contracts, or (2) report expirations as a special case of ExecutionReport with status=Expired. Most FIX-based systems use approach 2 — ExecutionReport with OrdStatus=Expired. I recommend approach 2 to stay consistent with FIX conventions."

## 4. Section-by-Section Guidance

### Sections 2-9: Cross-Reference Checks

- **What each captures:** Tables showing cross-references between two documents and their consistency status.
- **How to populate:** For each check, build a table with items from the source document, their counterparts in the target document, and a status (Consistent / Mismatch / Missing). Be thorough — check every item, not just a sample.
- **Completeness check:** Every item from the source document has a row. No item is skipped.

### Section 10: Findings

- **What it captures:** Each inconsistency as a finding with severity, affected documents, issue description, and proposed resolution.
- **How to populate:** Aggregate all mismatches from the cross-reference sections. Assign severity:
  - **Critical:** Contradictions that would lead to incompatible implementations (e.g., two documents define the same concept differently)
  - **Major:** Gaps that would result in missing functionality (e.g., a feature has no corresponding building block)
  - **Minor:** Naming inconsistencies, stale references, or cosmetic issues
- **Completeness check:** Every Mismatch or Missing entry from Sections 2-9 has a corresponding finding.

### Section 11: Coverage Gaps

- **What it captures:** Areas where documentation is expected but missing or incomplete.
- **How to populate:** Check against the template structure — is every expected document present? Is every section populated? Common gaps: missing feature designs, empty deployment views, unpopulated quality scenarios.
- **Completeness check:** Every template section that is empty or missing is listed.

### Section 12: Action Items

- **What it captures:** Specific fixes needed, assigned to owners.
- **How to populate:** One action item per finding (or per group of related findings). Each needs an owner (the agent or human responsible for the source document) and a status.
- **Completeness check:** Every Critical and Major finding has an action item.

## 5. Quality Criteria

- [ ] Every system design document is included in the review scope
- [ ] Cross-references are exhaustive — every item checked, not sampled
- [ ] Findings are categorized by severity with proposed resolutions
- [ ] Coverage gaps list every missing or incomplete section
- [ ] Every Critical and Major finding has an action item
- [ ] The synthesis itself is internally consistent — no contradictory findings

## 6. Common Pitfalls

- **Incomplete cross-referencing:** Checking 5 of 20 entities and declaring "consistent" is dangerous. Check all of them.
- **Missing the glossary check:** Terminology drift is subtle. A document might use "Order" and "order request" interchangeably, but they may mean different things.
- **Severity inflation:** Not every mismatch is Critical. Reserve Critical for contradictions that would cause implementation failures. Minor naming inconsistencies are Minor.
- **Findings without resolutions:** "There's a mismatch" is not helpful without "here's how to fix it." Always propose a resolution.
- **Running synthesis too early:** If major design documents are still incomplete, the synthesis will mostly find "not yet written" gaps. Wait until the bulk of the system design is complete.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Human reviewer | Complete consistency assessment for design sign-off | All sections |
| Design agents | Specific fixes needed in their documents | Section 12 (Action Items) |
| Risks agent | New risks identified during synthesis | Section 10 (Findings) |
| Tech design agents | Confirmed-consistent system design as a foundation | All sections (as validation) |
