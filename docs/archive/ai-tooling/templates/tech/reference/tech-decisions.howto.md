# HOWTO: Technology Decisions

> Guide for the agent responsible for populating [tech-decisions.md](tech-decisions.md).

---

## 1. Purpose

Structures the technology selection process as a series of decision records. The agent populates options with pros, cons, and recommendations; the human makes the final choice. This document captures the reasoning behind every technology selection, preserving the "why" for future maintainers.

**Consumers:** The tech stack agent uses decided entries to populate the stack overview. All tech design agents reference decisions to understand technology constraints. Future maintainers use this to understand why specific technologies were chosen.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Constraints that limit options |
| Quality requirements | `system/quality-requirements.md` | NFRs that drive technology needs |
| Solution strategy | `system/solution-strategy.md` | Architectural approach that constrains choices |
| System ADRs | `system/decisions/*.md` | Architectural decisions that imply technology needs |
| Human designer | Conversation | Final technology selections |

## 3. Process

1. **Identify decision areas.** Scan the solution strategy and quality requirements for technology needs. Standard areas: primary language, build tool, application framework, serialization format, persistence engine, messaging/queuing, testing framework, metrics library, logging framework.
2. **For each area, research options.** Identify 2-4 genuinely viable alternatives. For each, document concrete pros and cons — not abstract qualities but specific capabilities relevant to this project's requirements.
3. **Present each decision to the human.** Structure every decision as: context (what drives this need), options (with pros/cons table), comparable system precedents, and a specific recommendation. The human chooses.
4. **Record the choice and implications.** After the human decides, fill in the Choice, Rationale, and Implications fields. Implications are critical — they cascade into downstream decisions.
5. **Map decision dependencies.** Some decisions constrain others (e.g., choosing Java constrains serialization to JVM-compatible options). Document these in the Dependencies section.
6. **Track open questions.** If a decision cannot be made yet (missing information, dependent on another undecided area), document the blocker.

**When to involve the human designer:** Every technology decision requires human confirmation. The agent's job is to narrow the field, present well-analyzed options, and recommend — never to present a blank "what should we use?" question.

**How to present decisions:** "TD-3: Serialization Format. Context: The system requires allocation-free encoding/decoding on the hot path (Q-3) and must support fixed-size messages for order entry. Options: (1) SBE — purpose-built for financial messaging, flyweight pattern eliminates allocation, used by LMAX Exchange and CME; cons: schema evolution limited to additive changes, smaller community. (2) Protobuf — excellent tooling and ecosystem, flexible schema evolution; cons: allocates on decode, violating Q-3. (3) FlatBuffers — zero-copy access similar to SBE, better schema evolution; cons: less mature in Java, larger encoded size. I recommend SBE because it's the industry standard for this exact use case and directly satisfies the allocation-free requirement. The schema evolution limitation is acceptable given our versioning strategy (additive-only)."

## 4. Section-by-Section Guidance

### Section 1: Decision Log

- **What it captures:** Summary index of all technology decisions with their status.
- **How to populate:** One row per decision area. Status is "Decided" when the human has chosen, "Open" when still pending. Keep this table in sync with the detailed decisions below.
- **Completeness check:** Every decision area from step 1 of the process has a row. Status reflects the current state.

### Section 2: Decisions

- **What it captures:** Per-decision detail: context, options, choice, rationale, and implications.
- **How to populate:** For each decision:
  - **Context:** Reference the specific quality requirement, constraint, or architectural decision that drives the need. "The allocation-free hot path requirement (Q-3) means the serialization library must support zero-allocation encoding/decoding."
  - **Options table:** 2-4 genuinely viable alternatives with specific pros and cons. Avoid vague entries — "good performance" means nothing without a qualifier. Say "encodes a 56-byte order message in ~20ns with zero allocation" instead.
  - **Choice and Rationale:** After the human decides, record the choice and why. The rationale must reference specific pros that outweigh cons, and explain why rejected options were inferior for this specific project.
  - **Implications:** What downstream decisions or design constraints follow? "Choosing SBE implies: (a) schema definition in XML, (b) generated Java codecs in the build pipeline, (c) message layouts are fixed-size."
- **Completeness check:** Every decision has context referencing a requirement. Options table has at least 2 entries with specific pros/cons. Rationale explains the trade-off, not just "it's better."

### Section 3: Decision Dependencies

- **What it captures:** Which decisions constrain other decisions.
- **How to populate:** After populating decisions, check for cascading constraints. Common dependencies: language constrains framework options, framework constrains persistence options, serialization constrains wire format approach. Document the relationship specifically: "TD-3 (Serialization) depends on TD-1 (Language) because SBE's Java codegen requires a JVM language."
- **Completeness check:** Every decision that constrains or is constrained by another has a dependency entry. No circular dependencies.

### Section 4: Open Questions

- **What it captures:** Decisions that cannot yet be made, with what's blocking them.
- **How to populate:** For each open decision, state what information is missing and how to obtain it. Propose an action: "TD-7 is blocked because we don't know the target deployment environment. Action: ask the human whether deployment is on-premises or cloud-based."
- **Completeness check:** Every "Open" decision in the log has an entry here. Each entry has a clear action to unblock it.

## 5. Quality Criteria

- [ ] Every technology category relevant to the project has a decision entry
- [ ] Every decision has context referencing a specific requirement or constraint
- [ ] Options tables have 2-4 genuinely viable alternatives with specific pros/cons
- [ ] Every decided entry has rationale explaining the trade-off
- [ ] Implications capture downstream effects on other decisions and design documents
- [ ] Dependencies between decisions are documented
- [ ] Open questions specify what information is needed to resolve them

## 6. Common Pitfalls

- **Presenting decisions without recommendations:** Every decision should include the agent's recommendation. The human should be confirming or overriding, not choosing from a neutral list.
- **Abstract pros/cons:** "Good performance" and "easy to use" are not specific enough. Reference concrete capabilities: "SBE encodes with zero allocation" and "Protobuf has official codegen for 10+ languages."
- **Missing implications:** A technology choice that doesn't cascade into any downstream effects probably wasn't analyzed deeply enough. Every choice constrains something.
- **Straw-man options:** Including obviously unsuitable technologies to pad the options table undermines trust. Only list alternatives that a reasonable team might actually choose.
- **Forgetting to update status:** When the human decides, update the Decision Log status immediately. An out-of-sync log causes confusion.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech stack agent | Decided technologies to record in the stack overview | Section 2 (Choice, Rationale) |
| All tech design agents | Technology constraints for their designs | Section 2 (Implications) |
| Dependency management agent | Technology versions and dependencies | Section 2 |
| System ADR authors | Technology decisions that warrant architectural ADRs | Section 2 (significant decisions) |
