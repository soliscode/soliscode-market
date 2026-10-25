# HOWTO: Component Overview

> Guide for the agent responsible for populating [component-overview.md](component-overview.md).

---

## 1. Purpose

Drills into a single building block from the building block view, detailing its responsibilities, interfaces, boundaries, internal structure, invariants, and dependencies. One of these documents exists per component.

**Consumers:** The component domain model agent uses this to scope entity extraction. The tech module design agent maps this to a concrete module. The feature design agents reference component overviews to determine where feature logic belongs.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Building block view | `system/building-block-view.md` | Block definition, interfaces, dependency rules |
| Solution strategy | `system/solution-strategy.md` | Guiding principles and key decisions |
| Runtime view | `system/runtime-view.md` | Scenarios involving this component |
| Domain model | `system/domain-model.md` | Entities this component owns |
| Quality requirements | `system/quality-requirements.md` | Quality attributes this component must satisfy |
| Human designer | Conversation | Internal structure decisions, boundary clarification |

## 3. Process

1. **Start from the building block view.** Copy the block's responsibility, provided interfaces, consumed interfaces, and isolation rule from the building block view. These are the starting point — the component overview refines them.
2. **Elaborate the responsibility.** Expand the one-line responsibility into a 1-2 sentence description of what this component does and why it exists.
3. **Detail the interfaces.** For provided interfaces, describe what operations are exposed and who consumes them. For consumed interfaces, describe what is used and from which component.
4. **Define boundaries.** State what this component owns (data, state, concerns) and what it explicitly does not own. Derive from the building block dependency rules and domain model aggregate boundaries.
5. **Describe internal structure.** Identify sub-components or internal layers. Keep this high-level — detailed class design belongs in the tech module design.
6. **State key invariants.** What rules must always hold within this component? Derive from domain model invariants for entities this component owns.
7. **List dependencies.** Include compile-time and runtime dependencies on other components and libraries.

**When to involve the human designer:** Internal structure decisions may need human input when there are multiple valid decomposition approaches. Present options: "The matching component could be structured as (1) a flat set of order book instances managed by a dispatcher, or (2) a layered structure with an order book layer and a separate stop-order layer. Most matching engines use option 2 because stop orders have different triggering logic that benefits from separation. I recommend a two-layer internal structure. Does that match your mental model?"

**How to present decisions:** When boundary ownership is ambiguous between two components, present both options: "Order validation could live in the session component (validates before forwarding) or the matching component (validates as part of processing). Most systems validate at the trust boundary (session layer) and assume validated commands in the matching engine. This keeps the matching engine simpler and faster. I recommend session-layer validation."

## 4. Section-by-Section Guidance

### Section 1: Responsibility

- **What it captures:** What this component does and why it exists.
- **How to populate:** Refine the one-line responsibility from the building block view. The description should be specific enough to resolve ambiguity about what belongs here vs. in other components.
- **Completeness check:** A reader can determine whether a given piece of functionality belongs in this component.

### Section 2: Interfaces

- **What it captures:** Provided and consumed interfaces with descriptions.
- **How to populate:** Provided interfaces: describe what each interface exposes at the logical level (operations and data, not method signatures). Consumed interfaces: describe what is used and from which component. Cross-reference with the building block view to ensure consistency.
- **Completeness check:** Every interface listed in the building block view for this component is described here. No interface references a component not in the building block view.

### Section 3: Boundaries

- **What it captures:** Ownership and exclusion statements.
- **How to populate:** "Owns" items are derived from the domain model (which entities does this component manage?), the building block dependency rules, and the component's responsibility. "Does not own" items clarify common misconceptions — things a reader might assume this component handles but which belong elsewhere.
- **Completeness check:** Ownership is clear enough that two agents independently designing for this component would agree on its scope.

### Section 4: Internal Structure

- **What it captures:** Sub-components or internal layers.
- **How to populate:** Optional but useful for complex components. Draw a Mermaid diagram showing internal parts and their relationships. Keep it to 2-5 sub-components — more detail belongs in the tech design. When the internal structure is unclear, propose one based on comparable systems and ask the human to confirm.
- **Completeness check:** If present, the diagram covers the component's key internal concerns.

### Section 5: Key Invariants

- **What it captures:** Rules that must always hold within this component.
- **How to populate:** Derive from domain model aggregate invariants for entities this component owns. Add component-specific invariants (e.g., "the order book's bid side never contains asks"). These invariants become test assertions in the tech design.
- **Completeness check:** Every aggregate invariant from the domain model that falls within this component's scope is listed.

### Section 6: Dependencies

- **What it captures:** Compile-time and runtime dependencies.
- **How to populate:** Derive from the building block dependency rules. Distinguish compile-time dependencies (needed to build) from runtime dependencies (needed to run). Note why each is needed.
- **Completeness check:** Dependencies are consistent with the building block dependency rules. No forbidden dependency is listed.

## 5. Quality Criteria

- [ ] Responsibility is specific enough to determine ownership of ambiguous functionality
- [ ] All interfaces from the building block view are described
- [ ] Boundaries clearly state what is owned and what is excluded
- [ ] Key invariants cover all aggregate invariants from the domain model within this component's scope
- [ ] Dependencies are consistent with building block dependency rules
- [ ] No implementation details — stays at the logical/architectural level

## 6. Common Pitfalls

- **Copy-pasting the building block view:** The component overview should add detail, not just repeat the building block entry. If the component overview doesn't say anything new, it's not adding value.
- **Missing the "does not own" list:** This is often more valuable than the "owns" list, because it prevents responsibility creep.
- **Over-detailed internal structure:** Save class-level design for the tech module design. The internal structure here should be 2-5 sub-components, not 20 classes.
- **Invariants that are just descriptions:** "The order book manages orders" is a description, not an invariant. "The order book's price-time priority is never violated — earlier orders at the same price always match before later orders" is an invariant.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Component domain model agent | Scope of entities to detail | Sections 1, 3 |
| Tech module design agent | Responsibilities, interfaces, dependencies to realize | All sections |
| Feature design agents | Where feature logic belongs | Sections 1, 3 |
| Traceability agent | Component-to-module mapping verification | Sections 1, 6 |
