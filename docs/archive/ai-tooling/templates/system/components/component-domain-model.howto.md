# HOWTO: Component Domain Model

> Guide for the agent responsible for populating [component-domain-model.md](component-domain-model.md).

---

## 1. Purpose

Captures the domain concepts — entities, state machines, commands, events, and relationships — scoped to a single component. This is a focused drill-down of the system-level domain model, containing only the entities this component owns or directly interacts with.

**Consumers:** The tech module design agent maps these entities to concrete classes. The component overview agent verifies consistency between the component's responsibilities and its domain model. The traceability agent checks that every component-level entity has an tech counterpart.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| System domain model | `system/domain-model.md` | Source entities, state machines, and message types to scope down |
| Component overview | `system/components/{component}-overview.md` | Responsibility and boundary — determines which entities belong here |
| Building block view | `system/building-block-view.md` | Inter-component interfaces that define command/event flows |
| Feature requirements | `system/features/*/requirements.md` | Rules that govern entity behavior within this component |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain domain design (e.g., allocation-free invariants) |
| Human designer | Conversation | Boundary clarification when entity ownership is ambiguous |

## 3. Process

1. **Read the component overview.** Identify the component's responsibility and boundary statements ("owns" and "does not own"). These determine which entities from the system domain model belong in this component's domain model.
2. **Extract relevant entities from the system domain model.** Copy entities that fall within this component's boundary. Include their fields, types, and descriptions. Add component-specific fields not present in the system-level model (e.g., internal state fields only this component needs).
3. **Scope the state machines.** If the system domain model defines a state machine for an entity this component owns, include the full state machine. If the component only observes certain states (but another component drives transitions), include only the relevant subset and note which transitions are driven externally.
4. **Catalog component-specific commands and events.** Commands are what this component receives (from other components or external actors). Events are what this component produces. Derive from the building block view's interface definitions and the system-level message types.
5. **Map relationships.** For every entity in this component that references or is referenced by an entity in another component, document the relationship. Derive from the building block view and domain model aggregate boundaries.
6. **Cross-reference with component overview.** Verify that every responsibility claimed by the component overview has corresponding entities, and that no entity here falls outside the component's stated boundary.

**When to involve the human designer:** Most of the component domain model is a scoping exercise — filtering the system domain model to this component. Involve the human only when:
- An entity could reasonably belong to two components and the component overview doesn't resolve the ambiguity
- The component needs fields or state transitions not present in the system domain model (a potential gap)
- Relationships between components imply shared ownership that contradicts the "single owner" principle

Do not ask the human to validate entity scoping decisions that are clearly resolved by the component overview's boundary statements.

**How to present decisions:** When entity ownership is ambiguous between two components, present both options with implications: "The StopOrder entity could belong to the matching component (since it triggers matching logic) or be a separate stop-list component (since it has distinct lifecycle management). Most matching engines keep stop orders in a separate sub-component because stop triggering has different performance characteristics than order matching. I recommend placing StopOrder in the matching component's domain model with a separate internal sub-component, matching the internal structure from the component overview. Does this align with your intent?"

## 4. Section-by-Section Guidance

### Section 1: Entities

- **What it captures:** Each entity this component owns, with fields, types, and invariants.
- **How to populate:** Start from the system domain model's entity definitions. Include only entities within this component's boundary. Add component-specific fields (e.g., internal indices, cached computations) that don't appear in the system-level model — note these as "component-internal." Invariants should be copied from the system domain model's aggregate invariants for entities in this scope, plus any component-specific invariants. When an entity's field list differs from the system model, explain why: "This component adds a `lastMatchTime` field not in the system domain model because it is used internally for priority calculations and never exposed externally."
- **Completeness check:** Every entity listed in the component overview's "owns" list has a definition here. Every invariant from the system domain model that applies to these entities is included.

### Section 2: State Machines

- **What it captures:** Lifecycle states and transitions for entities this component owns.
- **How to populate:** Copy the relevant state machine from the system domain model. If this component drives all transitions, include the full machine. If some transitions are driven by other components, include those transitions but mark them as "externally triggered." Build the Mermaid diagram, then fill the transition table. When a state machine from the system model needs refinement at the component level (e.g., internal sub-states not visible externally), propose the refinement: "The system-level Order state machine has a single 'Active' state, but within the matching component, Active has sub-states 'Resting' and 'Partially Filled' to track matching progress. Most CLOB engines distinguish these internally. I recommend adding these sub-states."
- **Completeness check:** Every entity with a lifecycle in the system domain model that falls within this component has a state machine. Mermaid diagram and transition table match exactly.

### Section 3: Commands and Events

- **What it captures:** Inbound commands this component processes and outbound events it produces.
- **How to populate:** Derive commands from the building block view — what messages does this component receive from other components or actors? Derive events from state transitions — what notifications does this component send when state changes? Cross-reference with the system-level message types. When a system-level message maps to multiple component-level operations, break it down: "The system-level NewOrderSingle command maps to two component-level commands in the matching component: AddOrder (for limit orders) and AddMarketOrder (for market orders). Most matching engines distinguish these because the matching logic differs. I recommend the split."
- **Completeness check:** Every interface in the building block view that this component provides or consumes has corresponding commands/events. Every state transition that affects other components produces an event.

### Section 4: Relationships

- **What it captures:** How this component's entities relate to entities in other components.
- **How to populate:** For each entity, check if it references entities owned by other components (e.g., "Order references Instrument, which is owned by the reference data component"). Document the relationship type (references, contains, produces, consumes). Derive from the building block dependency rules. When a relationship implies tight coupling that might violate component boundaries, flag it: "Order directly references Instrument fields, but the matching component should not depend on the reference data component at compile time. I recommend the matching component hold only an InstrumentId and resolve instrument details through an interface. This matches the building block dependency rules."
- **Completeness check:** Every cross-component entity reference is documented. No relationship violates the building block dependency rules.

## 5. Quality Criteria

- [ ] Every entity in the component overview's "owns" list has a definition with fields and invariants
- [ ] No entity here falls outside the component's stated boundary
- [ ] State machines match the system domain model (with documented component-specific refinements)
- [ ] Mermaid diagrams and transition tables are consistent
- [ ] Commands and events cover all building block interfaces for this component
- [ ] Relationships document all cross-component entity references
- [ ] No relationship violates building block dependency rules
- [ ] Component-internal fields are clearly marked as such
- [ ] Logical types only — no implementation types

## 6. Common Pitfalls

- **Duplicating the entire system domain model:** This document should only contain entities within this component's boundary. If an entity belongs to another component, it appears only in the Relationships section, not in the Entities section.
- **Missing component-specific refinements:** The system domain model is intentionally abstract. This component model should add detail where needed (sub-states, internal fields, component-specific invariants). Don't just copy — refine.
- **Forgetting externally triggered transitions:** If another component causes a state change in an entity this component owns (e.g., a cancel command from the session component changes an order's state in the matching component), that transition must appear in the state machine, marked as externally triggered.
- **Inventing entities not in the system model:** If the component needs an entity not in the system domain model, that's a gap in the system model. Flag it and propose adding it upstream rather than silently introducing it here.
- **Relationships that imply forbidden dependencies:** If a relationship would require a compile-time dependency that violates the building block rules, the relationship is wrong. Use identifiers and interfaces instead of direct references.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech module design agent | Entities and state machines to map to classes | Sections 1, 2 |
| Tech feature design agents | Component-scoped entities for feature implementation | Sections 1, 3 |
| Component overview agent | Consistency check between responsibility and domain model | All sections |
| Traceability agent | Complete list of component-level domain concepts | All sections |
| Interface catalog agent | Commands, events, and relationships for cross-module contracts | Sections 3, 4 |
