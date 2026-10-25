# HOWTO: Goals and Constraints

> Guide for the agent responsible for populating [goals-and-constraints.md](goals-and-constraints.md).

---

## 1. Purpose

Captures the project's non-negotiable goals, scope boundaries, constraints, and anti-patterns. This is the foundational document — everything else in the design must be traceable back to a goal or constrained by a constraint listed here.

**Consumers:** Every design agent reads this first to understand what matters and what is off-limits. The quality requirements agent derives measurable scenarios from goals. The solution strategy agent selects approaches that satisfy constraints. The synthesis agent verifies all designs align with these goals.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Human designer | Conversation | Project vision, priorities, constraints, scope decisions |
| Project brief / charter | External documents | Formal goals and requirements |
| Existing system knowledge | Domain expertise | What has worked or failed in comparable systems |

## 3. Process

1. **Elicit goals.** Ask the human: "What must this system accomplish?" Capture goals as "The system must..." statements. Each goal should be specific enough to verify — "fast" is not a goal; "process orders with sub-millisecond latency" is.
2. **Define scope.** Ask what is in scope for v1, what is explicitly excluded, and what is planned for later. Scope is about capabilities, not features — features are decomposed later.
3. **Capture constraints.** Distinguish technical constraints (imposed by technology or physics) from organizational constraints (imposed by team, budget, or process). For each, record why it is non-negotiable. If the human states a constraint without rationale, ask why — a constraint without rationale may actually be a preference.
4. **List assumptions.** Identify assumptions that, if wrong, would invalidate the design. These are risks with a specific trigger — not general concerns.
5. **Define anti-patterns.** Ask: "What must this system never do?" Capture behaviors that are actively harmful, not just suboptimal.

**When to involve the human designer:** This document is almost entirely human-driven — the agent's role is to structure and probe, not to invent goals. However, the agent should identify gaps: if goals mention performance but no constraint addresses it, prompt the human. If scope is ambiguous, present options with recommendations.

**How to present decisions:** When scope boundaries are unclear, frame the decision with context from comparable systems. For example: "Most order matching engines exclude risk management from the critical path and implement it as a pre-trade gateway. This keeps the matching engine simple and fast. I recommend excluding risk management from the core system scope and treating it as an external pre-trade check. Do you agree, or should risk management be in scope?"

## 4. Section-by-Section Guidance

### Section 1: Goals

- **What it captures:** The essential outcomes the system must deliver.
- **How to populate:** Elicit from the human. Rewrite vague goals into testable statements. If the human says "it should be fast," ask: "What does fast mean for this system? Sub-millisecond per order? 10,000 orders per second?" Present benchmarks from comparable systems to calibrate: "Typical CLOB matching engines target single-digit microsecond per-order latency. Is that the right ballpark, or does this system have different requirements?"
- **Completeness check:** Each goal is specific enough that you could write a test for it. Goals cover functional purpose, key quality attributes, and any business outcomes.

### Section 2: Scope

- **What it captures:** What the system will and won't do, and what is deferred.
- **How to populate:** Start with goals and ask what capabilities are needed to achieve them. For each capability, ask if it's v1 or later. For out-of-scope items, ask who handles them (another system? manual process? not needed?). When the human is unsure about a capability's scope, present what comparable systems include vs. exclude: "Most electronic markets include instrument reference data management as an administrative function within the system, but some treat it as an external master data feed. Including it internally is simpler for standalone deployments. I recommend including it in scope unless you have an existing reference data system."
- **Completeness check:** In-scope and out-of-scope lists together cover all capabilities the human has mentioned. Future scope items have a rationale for deferral.

### Section 3: Constraints

- **What it captures:** Non-negotiable rules that the design must obey.
- **How to populate:** Ask the human about constraints in each category:
  - Technical: language, platform, protocol, performance floor, allocation rules
  - Organizational: team size, timeline, compliance requirements, existing infrastructure
  For each constraint, record the rationale. If the human states something as a constraint that sounds like a preference (e.g., "we should use Java"), probe: "Is Java a hard constraint, or a preference? If Java were clearly wrong for this problem, would you consider alternatives?" Constraints without rationale are suspect.
- **Completeness check:** Every constraint has a rationale. No constraint contradicts a goal.

### Section 4: Assumptions

- **What it captures:** Conditions that, if false, would require design changes.
- **How to populate:** Review goals and constraints and ask: "What must be true for this to work?" Focus on assumptions about the environment (network, hardware), user behavior (order rates, concurrency), and dependencies (external systems available, protocols stable).
- **Completeness check:** Each assumption is falsifiable. No assumption restates a constraint.

### Section 5: Anti-Patterns

- **What it captures:** Things the system must never do.
- **How to populate:** Ask the human directly. Also derive from constraints — if a constraint says "no heap allocation on the hot path," the anti-pattern is "allocating objects per order in the matching loop." When comparable systems have well-known anti-patterns, suggest them: "A common anti-pattern in matching engines is locking shared state between instruments. This serializes what should be independent processing. Should I add 'shared mutable state across instruments' as an anti-pattern?"
- **Completeness check:** Anti-patterns are stated as observable behaviors, not vague principles. Each has an explanation of why it is harmful.

## 5. Quality Criteria

- [ ] Every goal is a testable "The system must..." statement
- [ ] Scope covers all capabilities mentioned by the human — nothing is left ambiguous
- [ ] Every constraint has a rationale explaining why it is non-negotiable
- [ ] Assumptions are falsifiable conditions, not restatements of constraints
- [ ] Anti-patterns describe specific harmful behaviors, not vague principles
- [ ] No goal contradicts a constraint; no constraint contradicts another constraint
- [ ] Out-of-scope items explain who or what handles the excluded capability

## 6. Common Pitfalls

- **Vague goals:** "The system should be reliable" is not actionable. Push for specifics: reliable against what failure mode? Measured how?
- **Preferences masquerading as constraints:** If the rationale for a constraint is "we like it" or "it's what we know," it's a preference, not a constraint. Capture it but flag that it could change.
- **Scope creep via ambiguity:** If scope says "order management" without specifying boundaries, every agent will interpret it differently. Be explicit about what order management includes and excludes.
- **Missing anti-patterns:** These often emerge from past experience. Ask: "What has gone wrong in similar systems you've seen?"
- **Conflating system scope with v1 scope:** The system's overall scope is what it will eventually do. v1 scope is the first deliverable. Both matter — don't merge them.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Context and scope agent | Scope boundaries to define system boundary | Section 2 |
| Quality requirements agent | Goals to derive measurable quality scenarios | Sections 1, 3 |
| Solution strategy agent | Constraints to evaluate architectural approaches | Sections 1, 3 |
| Domain model agent | Scope to determine which entities are in scope | Section 2 |
| Feature requirements agents | Scope to determine feature boundaries | Section 2 |
| Synthesis agent | Goals and constraints as the ultimate consistency check | All sections |
