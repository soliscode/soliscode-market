# HOWTO: Feature Implementation Design

> Guide for the agent responsible for populating [implementation.md](implementation.md).

---

## 1. Purpose

Defines how a feature is realized across modules — which modules are affected, what classes change, the detailed implementation approach per module, configuration additions, and migration steps. This bridges the gap between the system-level feature design (component-level approach) and the actual code.

**Consumers:** Code generation agents use this to implement the feature. The feature test design agent derives test scenarios from the implementation details. The traceability agent verifies every feature requirement has a implementation path. The implementation planning agent uses module impact to schedule work.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Feature requirements | `system/features/{NNN}/requirements.md` | Rules and acceptance criteria to implement |
| Feature design | `system/features/{NNN}/design.md` | Approach and data flow to realize |
| Module designs | `tech/modules/*/module-design.md` | Existing module APIs and structures to extend |
| Interface catalog | `tech/interface-catalog.md` | Cross-module interfaces to use or extend |
| Cross-cutting concerns | `tech/cross-cutting/*.md` | Patterns to follow (threading, error handling, etc.) |
| Coding conventions | `tech/reference/coding-conventions.md` | Naming and style for new classes |
| Human designer | Conversation | Implementation trade-off decisions |

## 3. Process

1. **Identify affected modules.** From the feature design's data flow, determine which modules need changes. For each, identify whether it's new classes, modified existing classes, or new interfaces.
2. **Design the implementation per module.** For each affected module, specify the changes: new classes with method signatures, modifications to existing classes, new configuration properties.
3. **Verify cross-cutting consistency.** Check that the implementation follows threading, error handling, and allocation conventions from the cross-cutting documents.
4. **Define configuration.** Aggregate new configuration properties from all affected modules.
5. **Plan migration/rollout.** If the feature requires data migration, feature flags, or phased enablement, document the steps.

**When to involve the human designer:** Implementation decisions that affect the public API shape or introduce new architectural patterns need human confirmation. For straightforward implementations that follow existing patterns, proceed and present for review.

**How to present decisions:** "For implementing self-trade prevention in the matching module, there are two approaches: (1) Check in the OrderBook.match() method — simplest, keeps all matching logic in one place, but adds a branch to every match attempt. (2) Add a pre-match filter step — separates STP concern from matching, cleaner but adds a method call. Most matching engines use option 1 because STP is rare and the branch predictor handles it well — the branch is almost never taken. I recommend option 1 for simplicity."

## 4. Section-by-Section Guidance

### Section 1: Module Impact

- **What it captures:** Which modules are affected and how.
- **How to populate:** For each affected module, list the changes (new classes, modified classes, new interfaces) and any new types introduced. Derive from the feature design's data flow — each component in the flow maps to a module. When the impact is unclear, trace the data flow step by step: "The NewOrderSingle message enters at the session module (validation), flows to the sequencer (sequence assignment), then to matching (order book insertion). All three modules are affected."
- **Completeness check:** Every module touched by the feature design's data flow has an entry. No module is affected without being listed.

### Section 2: API Changes

- **What it captures:** New or modified interfaces and classes per module.
- **How to populate:** For each affected module, list the type (interface/class), name, and whether it's new or modified. For modifications, describe what changes. Names must follow coding conventions. When a new interface is needed, check the interface catalog first — it may already exist. If adding to an existing interface, consider backward compatibility: "Adding `cancelOrder()` to the existing `MatchingEngine` interface. Since this is a new method, existing implementations will need to implement it. I recommend adding it with a default no-op implementation to avoid breaking existing code during phased implementation."
- **Completeness check:** Every new class from the implementation details appears here. Every modified existing class is listed.

### Section 3: Implementation Details

- **What it captures:** Detailed design per module — method signatures, data flow, key algorithms.
- **How to populate:** For each module, describe the implementation in enough detail that a code generation agent can write the code. Include method signatures, data flow within the module, key algorithms, and how the module interacts with the feature's other modules. Follow the cross-cutting patterns for threading, error handling, and allocation. When an algorithm has multiple viable approaches, recommend one: "For price-time priority matching, I recommend walking the opposite side of the order book from best price to worst, filling at each level until the incoming order is exhausted or the book side is empty. This is the standard CLOB matching algorithm used by virtually all lit equity exchanges."
- **Completeness check:** A code generation agent ca techement the feature from this section alone. Method signatures include parameters and return types. Algorithms are specific enough to implement.

### Section 4: Configuration

- **What it captures:** New configuration properties across all affected modules.
- **How to populate:** Aggregate new properties from the implementation details. Use the configuration namespace from the assembly-and-config document. For each property, specify type, default, module, and description. Propose sensible defaults: "Self-trade prevention mode defaults to `CANCEL_RESTING` — this is the most common mode in equity exchanges."
- **Completeness check:** Every configurable aspect of the feature has a property. Defaults are specified.

### Section 5: Migration / Rollout

- **What it captures:** Steps for migrating data or enabling the feature incrementally.
- **How to populate:** If the feature can be deployed as-is, state "No migration needed." For features that require data migration, feature flags, or phased rollout, list the steps in order. When a feature flag is appropriate, recommend one: "I recommend a `market.matching.stp-enabled` feature flag defaulting to `false` in the first release. This allows the feature to be enabled per-environment without a code change."
- **Completeness check:** If migration is needed, steps cover both forward migration and rollback.

### Section 6: Dependencies on Other Features

- **What it captures:** Feature dependencies with their type and notes.
- **How to populate:** Derive from the feature requirements' dependency section. For each dependency, classify: "Requires" (must be implemented first), "Extends" (adds to existing feature behavior), "Conflicts" (incompatible if both enabled simultaneously). When a dependency could be worked around, note it: "This feature requires Feature 001 (basic order entry) — the matching logic builds on the order book infrastructure. No workaround possible."
- **Completeness check:** Every dependency from the feature requirements is listed with type classification.

## 5. Quality Criteria

- [ ] Every module in the feature design's data flow has a implementation entry
- [ ] New classes and interfaces follow coding conventions
- [ ] Method signatures include parameters, return types, and pre/post conditions
- [ ] Implementation follows cross-cutting patterns (threading, error handling, allocation)
- [ ] Configuration properties have defaults and follow the namespace convention
- [ ] Feature dependencies are classified and consistent with requirements
- [ ] Implementation is detailed enough for a code generation agent to write the code

## 6. Common Pitfalls

- **Designing in isolation:** Feature implementations must work within the existing module structure. Don't design a feature's implementation without reading the affected module designs first.
- **Ignoring cross-cutting concerns:** If the feature adds a new operation to the hot path, it must follow the allocation-free convention. If it introduces a new error case, it must use the error model hierarchy.
- **Missing module impact:** If a feature touches a module but it's not listed in Module Impact, downstream agents won't know to update that module's code.
- **Over-designing migration:** Not every feature needs a migration plan. If it's a new capability with no data to migrate, state "No migration needed" and move on.
- **Duplicating module design content:** This document describes feature-specific changes. The module design describes the module's overall structure. Don't repeat the module design here — reference it and describe only what changes.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Implementation details for code writing | Sections 2, 3 |
| Feature test design agent | Implementation specifics for test scenario design | Sections 1, 3 |
| Implementation planning agent | Module impact for work scheduling | Section 1 |
| Traceability agent | Requirement-to-implementation mapping | All sections |
| Operators | Migration/rollout procedures | Section 5 |
