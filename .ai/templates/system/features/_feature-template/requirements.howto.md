# HOWTO: Feature Requirements

> Guide for the agent responsible for populating [requirements.md](requirements.md).

---

## 1. Purpose

Captures the precise, testable rules that define what a feature must do. This is the source of truth for feature behavior — everything downstream (design, implementation, tests) traces back to these rules and acceptance criteria.

**Consumers:** The feature design agent uses rules to derive the implementation approach. The test design agent uses acceptance criteria to create test cases. The domain model agent extracts entities and state transitions from rules. The traceability agent verifies every acceptance criterion has a corresponding test.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Scope boundaries — what is in scope for this feature |
| Context and scope | `system/context-and-scope.md` | Actors and interactions relevant to this feature |
| Domain model | `system/domain-model.md` | Entities and state machines this feature involves |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain feature behavior (e.g., latency bounds) |
| Other feature requirements | `system/features/*/requirements.md` | Dependencies and interactions between features |
| Human designer | Conversation | Domain expertise, business rules, edge case identification |

## 3. Process

1. **Read the goals and context documents.** Identify which actors interact with this feature and what system-level goals it serves. This scopes the feature.
2. **Draft candidate rules.** Extract business rules from the domain knowledge. Each rule should be a precise, testable statement — not a vague goal. Start with the happy path, then systematically consider error paths and edge cases.
3. **Refine rules with the human.** Present each draft rule and ask the human to confirm, refine, or extend. For each rule, propose a specific formulation and ask "Is this correct, or does it need adjustment?"
4. **Derive acceptance criteria.** For each rule, create one or more observable, testable conditions. Each criterion should specify what is observable and how it can be verified.
5. **Identify configuration parameters.** Look for values in the rules that might vary between deployments or environments. For each, propose a default and allowed values.
6. **Catalog edge cases.** Systematically consider: what happens at boundaries? What happens with empty inputs? What happens under concurrent access? What happens when dependencies fail?
7. **Map dependencies.** Identify which other features this feature depends on or interacts with. Check existing feature requirements for conflicts.

**When to involve the human designer:** Feature requirements are fundamentally a human-driven artifact — the agent helps structure and formalize, but the human provides the domain knowledge. However, the agent should never present a blank question. For every rule, propose a specific formulation based on domain model analysis and comparable system behavior, then ask the human to confirm or adjust.

**How to present decisions:** When a rule could go multiple ways, present options with precedent: "For partial fills on IOC orders, the options are: (1) cancel the remaining quantity immediately after the partial fill — this is how most equity exchanges handle IOC; (2) leave the remaining quantity as a resting order — this is non-standard for IOC but some dark pools do it; (3) reject the entire order if it can't be fully filled — this is FOK behavior, not IOC. I recommend option 1 (cancel remaining) as it matches the standard IOC semantics. Does this match your intent?"

## 4. Section-by-Section Guidance

### Section: Rules

- **What it captures:** Precise, testable statements of what the feature must do.
- **How to populate:** Each rule gets a number and a descriptive name (e.g., "Rule 1 — Price-Time Priority"). The body is a precise statement, not a user story. Include examples where the rule is non-obvious. Derive initial rules from the domain model's state machines and entity invariants. When a rule involves domain-specific behavior, propose the standard industry behavior first: "Rule 3 — Self-Trade Prevention: When an incoming order would match against a resting order from the same participant, the system cancels the resting order and continues matching the incoming order. This is the 'cancel resting' STP mode used by most equity exchanges. Alternative modes include 'cancel incoming' and 'cancel both.' I recommend starting with 'cancel resting' as the default. Which mode should this system support?"
- **Completeness check:** Every state transition in the domain model that this feature governs has a corresponding rule. Every actor interaction relevant to this feature has a rule. No rule is ambiguous — two developers reading it would implement the same behavior.

### Section: Acceptance Criteria

- **What it captures:** Observable, testable conditions with verification method.
- **How to populate:** Each criterion has an ID (AC-1, AC-2, ...), a condition, and a verification type (unit, integration, manual). Derive criteria from rules — each rule should produce at least one criterion. The condition must be observable: "When a limit buy order at 10.00 is submitted and a resting sell at 10.00 exists, a fill is produced at 10.00" not "The matching works correctly." When the verification method is unclear, recommend based on scope: "This criterion spans the session and matching components, so I recommend integration test. A unit test would only cover the matching logic in isolation."
- **Completeness check:** Every rule has at least one acceptance criterion. Every criterion specifies a verification type. No criterion is vague or untestable.

### Section: Configuration

- **What it captures:** Parameters that control feature behavior, with allowed values and defaults.
- **How to populate:** Look for magic numbers, thresholds, or mode switches in the rules. For each, propose a configuration parameter with a sensible default. When the default is unclear, cite comparable systems: "The maximum order quantity limit defaults to 1,000,000 in most equity exchanges. I recommend this default with a configurable override. Does this range make sense for your instruments?"
- **Completeness check:** Every value in the rules that could reasonably vary between environments has a configuration parameter. Every parameter has a default.

### Section: Edge Cases

- **What it captures:** Boundary conditions and unusual scenarios with correct behavior specified.
- **How to populate:** Systematically probe each rule for edge cases. Use these categories as prompts:
  - **Boundaries:** Zero quantity, maximum quantity, minimum price increment, price at limit
  - **Timing:** Simultaneous submissions, orders arriving during state transitions
  - **Empty/missing:** No resting orders, no liquidity, empty order book
  - **Duplicates:** Same order submitted twice, duplicate client order IDs
  - **Failures:** Downstream component unavailable, disk full, network partition
  For each edge case, propose the correct behavior: "Edge case: Order submitted with quantity = 0. Proposed behavior: Reject with INVALID_QUANTITY. Most exchanges reject zero-quantity orders at the session validation layer. Does this match your expectation?"
- **Completeness check:** At least one edge case for each rule. Each edge case specifies the correct behavior, not just the scenario.

### Section: Dependencies

- **What it captures:** Which other features this feature depends on or interacts with.
- **How to populate:** Check each rule — does it reference behavior defined in another feature? Check the domain model — does this feature's state machine share states with another feature's? Document the relationship type: "requires" (must be implemented first), "extends" (adds to existing behavior), or "interacts with" (shared state or messages).
- **Completeness check:** Every cross-feature reference in the rules has a dependency entry. No circular "requires" dependencies exist.

## 5. Quality Criteria

- [ ] Every rule is precise and testable — two developers would implement the same behavior
- [ ] Every rule has at least one acceptance criterion
- [ ] Every acceptance criterion specifies a verification type
- [ ] Configuration parameters have defaults and allowed values
- [ ] Edge cases cover boundary conditions, empty inputs, and failure scenarios
- [ ] Dependencies are documented with relationship types
- [ ] Rules use domain model terminology consistently
- [ ] No rule contradicts another rule in this or other features

## 6. Common Pitfalls

- **Vague rules:** "The system should handle orders efficiently" is not a rule. "A limit order is added to the order book in O(log n) time where n is the number of price levels" is a rule (though that specific constraint might belong in quality requirements).
- **Missing error paths:** Happy-path rules are easy to write. For every rule, ask: "What happens when this fails? What happens when the input is invalid?"
- **Untestable acceptance criteria:** "The system performs well" is not testable. "Order-to-acknowledgement latency is under 100μs at p99" is testable.
- **Configuration without defaults:** Every configuration parameter needs a default. If you can't determine a sensible default, that's a sign the parameter needs human input — propose one anyway based on comparable systems.
- **Forgetting cross-feature interactions:** Features rarely exist in isolation. If this feature modifies an entity that another feature also modifies, the interaction must be documented.
- **Over-specifying implementation:** Requirements say *what*, not *how*. "Orders are stored in a red-black tree" is implementation. "Orders are retrievable by price level in sorted order" is a requirement.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Feature design agent | Rules to derive implementation approach | Rules, Edge Cases |
| Test design agent | Acceptance criteria to create test cases | Acceptance Criteria, Edge Cases |
| Domain model agent | Entity behaviors and state transitions | Rules |
| Traceability agent | Complete list of requirements to verify coverage | Acceptance Criteria |
| Implementation planning agent | Dependencies to determine feature build order | Dependencies |
