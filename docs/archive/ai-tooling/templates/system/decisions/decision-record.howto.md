# HOWTO: Decision Record

> Guide for the agent responsible for populating [decision-record.md](decision-record.md).

---

## 1. Purpose

Captures a single architectural decision with its rationale, consequences, and implementation notes. Decision records preserve the *why* behind the architecture so future maintainers understand the trade-offs.

**Consumers:** All design agents reference decision records to ensure their work is consistent with established decisions. The synthesis agent verifies decisions are reflected in design documents. Future maintainers use them to understand why the architecture looks the way it does.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Solution strategy | `system/solution-strategy.md` | Key decisions that warrant individual ADRs |
| Quality requirements | `system/quality-requirements.md` | Quality drivers that motivate the decision |
| Goals and constraints | `system/goals-and-constraints.md` | Constraints that limit options |
| Human designer | Conversation | Decision rationale, option evaluation |

## 3. Process

1. **Identify the decision.** A decision record is warranted when: (a) the choice has significant architectural impact, (b) there are multiple viable alternatives, and (c) the rationale is non-obvious. Routine or obvious choices don't need ADRs.
2. **State the decision.** Write it in 1-2 sentences that are clear and unambiguous. Use active voice: "We will use X for Y" not "X was considered."
3. **List consequences.** What changes as a result? What does this enable? What does this prevent? Be honest about costs.
4. **Explain the rationale.** Why this option over alternatives? Reference quality requirements, constraints, or domain needs. Name the alternatives and explain why each was rejected.
5. **Note implementation.** Optionally, describe how the decision is enforced or realized in the architecture.

**When to involve the human designer:** Every decision record should be validated by the human — the agent proposes, the human decides. Present the decision with options, comparable system precedents, and a recommendation. The human should be able to confirm or redirect.

**How to present decisions:** Structure every decision presentation as:
1. The problem: "We need to decide X because..."
2. The options: 2-4 concrete alternatives with pros/cons
3. What comparable systems do: "LMAX uses option A; Nasdaq uses option B"
4. Your recommendation: "I recommend option A because [specific reasoning tied to this system's requirements]"
5. The ask: "Do you agree, or do you prefer a different approach?"

Example: "We need to decide the threading model for the matching engine. Options: (1) single global thread — simplest, sequential, but limits throughput to one core; (2) thread-per-instrument — maximum parallelism, no locking, but requires careful work partitioning; (3) thread pool with locks — standard approach, but locking on the hot path conflicts with our latency goal. LMAX uses a single thread with the Disruptor pattern. Most multi-instrument exchanges use thread-per-instrument or thread-per-shard. Given our latency requirements and multi-instrument scope, I recommend thread-per-instrument with each instrument's state owned exclusively by its thread. This eliminates locking while allowing parallel processing. Do you agree?"

## 4. Section-by-Section Guidance

### Decision

- **What it captures:** The decision itself in 1-2 clear sentences.
- **How to populate:** Write in active voice, present tense. State what will be done, not what was considered. Be specific: "Each instrument's order book is processed by a single dedicated thread" not "We'll use a good threading model."
- **Completeness check:** A reader should understand exactly what was decided without reading the rationale.

### Consequences

- **What it captures:** What this decision enables and what it costs.
- **How to populate:** List both positive and negative consequences. For each, be specific. "Enables lock-free matching" is a consequence. "It's good" is not. Include consequences for downstream design — what does this decision force other documents to do?
- **Completeness check:** At least one positive and one negative consequence. No consequence is vague.

### Rationale

- **What it captures:** Why this option was chosen and why alternatives were rejected.
- **How to populate:** Reference the quality requirements or constraints that drove the decision. Name each alternative considered and explain specifically why it was rejected (not just "it was worse"). If the human overrode the agent's recommendation, record that and the human's reasoning.
- **Completeness check:** At least two alternatives are named and rejected with specific reasons.

### Implementation

- **What it captures:** How the decision is enforced in the architecture.
- **How to populate:** Optional but valuable. Examples: "Enforced by compile-time module dependencies — matching module cannot import session module." or "Verified by the synthesis check in Section 4."
- **Completeness check:** If present, it references specific architectural mechanisms.

## 5. Quality Criteria

- [ ] Decision statement is clear enough to understand without reading the rationale
- [ ] At least one positive and one negative consequence are listed
- [ ] At least two alternatives are named with specific rejection reasons
- [ ] Rationale references specific quality requirements or constraints
- [ ] Sequential numbering is maintained (no gaps, no duplicates)

## 6. Common Pitfalls

- **Too many ADRs:** Not every choice needs a record. If the decision is obvious from the constraints, don't write an ADR. Reserve them for decisions where future maintainers would ask "why?"
- **Decision without consequences:** If there are no consequences, the decision probably isn't significant enough for an ADR.
- **Straw-man alternatives:** Listing obviously bad alternatives to make the chosen option look good defeats the purpose. Alternatives should be genuinely viable.
- **Missing the "why not" for rejected options:** "We considered X but rejected it" is incomplete. State why: "We considered X but rejected it because it would violate quality requirement Q-3 (latency under 100μs)."
- **Forgetting to reference from other documents:** An ADR that no other document references is an orphan. The solution strategy and building block view should link to relevant ADRs.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| All design agents | Decisions that constrain their design | Decision, Consequences |
| Synthesis agent | Decisions to verify against design documents | Decision, Implementation |
| Tech design agents | Decisions that influence technology and pattern choices | All sections |
| Future maintainers | Understanding of why the architecture is the way it is | Rationale |
