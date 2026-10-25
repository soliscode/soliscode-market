# HOWTO: Domain Model

> Guide for the agent responsible for populating [domain-model.md](domain-model.md).

---

## 1. Purpose

Captures the core domain concepts — entities, aggregates, state machines, message types, and value objects — in tech-neutral terms. This is the canonical reference for *what things exist* in the domain and *how they relate*.

**Consumers:** Tech design agents use this to map domain concepts to classes and data structures. The API contracts agent uses it to derive message field tables. Code gen agents use it as the source of truth for entity definitions. The traceability agent verifies every domain concept has an tech counterpart.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Scope boundaries — what entities are in scope |
| Context and scope | `system/context-and-scope.md` | Actors and external systems that produce or consume domain objects |
| Feature requirements | `system/features/*/requirements.md` | Rules that define entity behavior and state transitions |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain domain design (e.g., "orders must be processed without allocation") |
| Human designer | Conversation | Domain expertise, entity identification, state machine validation |

## 3. Process

1. **Read all feature requirements.** Extract every noun that represents a persistent concept, a transient message, or a classification. These are candidate entities, messages, and enums.
2. **Identify core entities.** Derive the entity list from the requirements — most entities are obvious from the nouns that appear repeatedly across rules. For each entity, pull fields from feature requirements (what data does each rule reference?) and from the context (what data comes in from actors or goes out?).
3. **Identify aggregates and boundaries.** Look for phrases in requirements like "must always", "never without", "atomically" — these signal aggregate boundaries. Group entities into aggregates with a root entity and state the invariants.
4. **Build state machines.** For each entity with a lifecycle, extract states and transitions from the feature requirements. Each transition needs a trigger (what causes it), a guard (what must be true), and an action (what side effect occurs).
5. **Catalog message types.** Separate inbound commands (what actors request) from outbound events (what the system reports). Each message needs a description and its key fields. Derive these from actor interactions in context-and-scope.
6. **Define value objects.** Identify fields that carry domain semantics beyond their primitive type (e.g., Price is not just a number — it has precision, range, and comparison rules).
7. **Cross-reference with glossary.** Every entity, enum value, and message type should appear in the glossary. Add missing terms.

**When to involve the human designer:** Most of the domain model can be derived from feature requirements and context-and-scope. Involve the human only when:
- An entity's purpose or boundaries are genuinely unclear from the requirements
- Aggregate boundaries could reasonably be drawn in multiple ways with different trade-offs
- A state machine has ambiguous transitions — same trigger could lead to different states and the requirements don't specify which
- You discover what appears to be a gap in the requirements (a concept referenced but never defined)

Do not ask the human to validate entities, fields, or state machines that are clearly and unambiguously specified in the requirements. Make the call and move on.

## 4. Section-by-Section Guidance

### Section 1: Core Entities

- **What it captures:** Each entity with its fields, types, and descriptions.
- **How to populate:** Derive fields from feature requirements and actor interactions. Ask the human about field types — use logical types (e.g., "quantity", "price", "timestamp"), not implementation types (e.g., "long", "BigDecimal").
- **Completeness check:** Every entity referenced in any feature requirement has a definition. Every field referenced in a rule is present.

### Section 2: Aggregates and Boundaries

- **What it captures:** Which entities form consistency boundaries, what the root entity is, and what invariants must hold.
- **How to populate:** Look for phrases in requirements like "must always", "never without", "atomically" — these signal aggregate boundaries. Most boundaries are derivable from the requirements. Only involve the human when boundaries could reasonably be drawn in multiple ways with meaningful design trade-offs.
- **Completeness check:** Every entity belongs to exactly one aggregate. Every aggregate has stated invariants.

### Section 3: State Machines

- **What it captures:** Lifecycle states, transitions, triggers, guards, and actions for entities that have lifecycles.
- **How to populate:** Extract states from feature requirements. Look for phrases like "when X is in state Y" or "transitions to Z". Build the Mermaid diagram, then fill the transition table. Only involve the human if transitions are ambiguous in the requirements (same trigger, multiple possible target states, no distinguishing guard).
- **Completeness check:** Every state is reachable from the initial state. Every state has at least one outgoing transition (except terminal states). No state has ambiguous transitions (two transitions with the same trigger and no distinguishing guard).

### Section 4: Message Types

- **What it captures:** Commands (inbound) and events (outbound) with descriptions and key fields.
- **How to populate:** Derive from actor interactions in context-and-scope and from feature requirements. Commands map to actor requests; events map to system notifications. If a state transition affects external actors but no corresponding event is obvious from the requirements, add the event — only ask the human if the event's content or semantics are ambiguous.
- **Completeness check:** Every actor interaction in context-and-scope has a corresponding message. Every state transition that affects external actors produces an event.

### Section 5: Value Objects

- **What it captures:** Domain-specific types that carry semantics beyond their primitive representation.
- **How to populate:** Look for fields that appear in multiple entities with the same constraints (e.g., Price appears in Order, Fill, and MarketData). Derive representation constraints (precision, range, comparison rules) from the requirements. Only ask the human if the requirements don't specify constraints that are needed for the domain to function correctly.
- **Completeness check:** Every field in the entity tables that is not a simple primitive or ID has a value object definition.

## 5. Quality Criteria

- [ ] Every entity referenced in any feature requirement has a definition with fields
- [ ] Every state machine has a Mermaid diagram and a transition table that match
- [ ] Every state is reachable; no dead states
- [ ] No state has ambiguous transitions (same trigger, no guard distinction)
- [ ] Aggregate boundaries are explicitly stated with invariants
- [ ] Commands and events cover all actor interactions from context-and-scope
- [ ] Value objects are defined for all non-trivial field types
- [ ] All entity names, state names, and message names appear in the glossary
- [ ] No implementation-specific types (use "quantity" not "int", "price" not "long")

## 6. Common Pitfalls

- **Jumping to implementation:** Using Java/language types instead of logical types. This is a tech-neutral document — say "fixed-point decimal" not "long with 8 decimal places".
- **Missing states:** Forgetting error or edge-case states (e.g., "Rejected", "Expired", "Suspended"). Ask the human: "What can go wrong with this entity?"
- **Conflating commands and events:** A command is a *request* that might be rejected. An event is a *fact* that already happened. Keep them separate.
- **Over-modeling:** Not every noun needs to be an entity. If it has no lifecycle and no fields beyond an ID, it might just be a field on another entity. Ask the human.
- **Under-specifying aggregates:** Saying "Order is an aggregate" without stating the invariants defeats the purpose. The invariant is what defines the boundary.
- **Mermaid diagram / table mismatch:** If the Mermaid state diagram shows a transition, it must appear in the table, and vice versa. Check both directions.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| API contracts agent | Entity fields and message types to derive wire format field tables | Sections 1, 4, 5 |
| Component domain model agents | Entity definitions and aggregates for their component scope | Sections 1, 2, 3 |
| Tech design agents (module design) | Entities and state machines to map to classes | Sections 1, 2, 3 |
| Tech traceability agent | Complete list of domain concepts to verify tech coverage | All sections |
| Code gen agents | Entity fields, state enums, and message types for code generation | Sections 1, 3, 4, 5 |
| Glossary agent | Terms to define | All entity, enum, state, and message names |
