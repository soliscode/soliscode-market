# HOWTO: Implementation Order

> Guide for the agent responsible for populating [implementation-order.md](implementation-order.md).

---

## 1. Purpose

Determines the sequence for building modules and features — what gets built first, what can be parallelized, and where integration milestones verify that independently built pieces work together. This is the master build plan for the initial implementation.

**Consumers:** The implementation planning agent uses this to create task breakdowns. Feature task agents use it to understand prerequisites. The progress tracking agent uses milestones to report status.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Build and CI | `tech/reference/build-and-ci.md` | Module dependency graph |
| Module designs | `tech/modules/*/module-design.md` | Module dependencies and scope |
| Feature requirements | `system/features/*/requirements.md` | Feature dependencies |
| Feature implementation designs | `tech/features/*/implementation.md` | Module impact per feature |
| Traceability | `tech/traceability.md` | Readiness — are all design elements covered? |
| Human designer | Conversation | Priority preferences, parallelism constraints |

## 3. Process

1. **Derive module build order from the dependency graph.** Modules with no dependencies go first. Modules that depend only on first-phase modules go second. Continue until all modules are scheduled.
2. **Derive feature build order from feature dependencies and module readiness.** A feature can be implemented once all its affected modules exist. Feature dependencies (from requirements) further constrain the order.
3. **Identify bootstrap tasks.** Work that must happen before any feature: project skeleton, build setup, code generation pipeline, shared test infrastructure.
4. **Define integration milestones.** After groups of features are implemented, define verification points where the integrated system is tested end-to-end.
5. **Document constraints.** Parallelism opportunities and sequencing requirements.

**When to involve the human designer:** Build order is largely derivable from dependency analysis. Involve the human for priority decisions when multiple valid orderings exist. Always propose a specific order with rationale.

**How to present decisions:** "Based on the module dependency graph, the build order is: Phase 1: market-api (no dependencies). Phase 2: market-transport and market-matching (both depend only on market-api, can be built in parallel). Phase 3: market-session (depends on market-api). Phase 4: market-sequencer (depends on market-api and market-transport). Phase 5: market-app (depends on everything). For features, Feature 001 (basic order entry) should go first — it exercises the core matching logic and establishes the end-to-end flow that all other features build on. This is the standard 'walking skeleton' approach. Does this ordering match your priorities?"

## 4. Section-by-Section Guidance

### Section 1: Module Build Order

- **What it captures:** Phased module creation sequence.
- **How to populate:** Derive from the module dependency graph in build-and-ci.md. Topologically sort the modules. Modules at the same dependency level can be built in parallel (same phase). For each module, list what it delivers (the artifact or capability that enables the next phase). Present the order as derived from the graph: "This order follows directly from the module dependency graph — it's the only valid topological sort given the constraints."
- **Completeness check:** Every module from the module graph has a phase. No module is scheduled before its dependencies.

### Section 2: Feature Build Order

- **What it captures:** Phased feature implementation sequence.
- **How to populate:** Derive from feature dependencies (requirements.md) and module readiness (a feature can't start until its modules exist). Features with no dependencies and whose modules are in early phases go first. When multiple features could go in the same phase, recommend based on value and risk: "Features 001 and 002 have no dependencies and both affect only Phase 1-2 modules. I recommend Feature 001 first because it establishes the core matching flow that Feature 002 extends. This is the 'build the core first' approach — get the fundamental path working before adding variations."
- **Completeness check:** Every feature has a phase. Prerequisites are satisfied by earlier phases. The rationale explains why each feature is in its specific phase.

### Section 3: Bootstrap Tasks

- **What it captures:** Pre-feature infrastructure work.
- **How to populate:** Standard bootstrap tasks: create the multi-module project skeleton, configure the build tool, set up code generation (SBE schema compilation), create shared test infrastructure, configure CI pipeline. Present as a checklist: "These are the standard bootstrap tasks for a multi-module Maven project. They must be completed before any feature work begins."
- **Completeness check:** Every prerequisite for the first feature is covered. Tasks are specific and actionable.

### Section 4: Integration Milestones

- **What it captures:** Points where independently built modules are integrated and verified.
- **How to populate:** After each group of related features, define a milestone that verifies end-to-end integration. For each milestone, specify what features are included and what verification is performed. Common milestones: "M-1: First end-to-end order — after Feature 001, verify a FIX NewOrderSingle flows through session → sequencer → matching and produces a FIX ExecutionReport." Present as critical verification points: "Without integration milestones, independently built modules may not fit together. I recommend a milestone after every 2-3 features."
- **Completeness check:** At least one milestone exists. Every milestone has specific verification criteria.

### Section 5: Constraints

- **What it captures:** Parallelism opportunities and hard sequencing requirements.
- **How to populate:** Document which work can be done in parallel and which must be sequential. Derive from module and feature dependencies. When parallelism is possible, highlight it: "Features 003 and 004 can be developed in parallel — they affect different modules and have no shared state. I recommend assigning them to separate work streams."
- **Completeness check:** Major parallelism opportunities and sequencing constraints are documented.

## 5. Quality Criteria

- [ ] Every module has a build phase with dependencies satisfied
- [ ] Every feature has a build phase with prerequisites met
- [ ] Bootstrap tasks cover all pre-feature infrastructure
- [ ] At least one integration milestone exists with verification criteria
- [ ] Parallelism opportunities are documented
- [ ] The order is a valid topological sort of the dependency graph

## 6. Common Pitfalls

- **Scheduling features before their modules exist:** A feature can't be implemented if its affected modules haven't been created yet. Verify module readiness for every feature phase.
- **Missing bootstrap tasks:** Jumping straight to feature implementation without project skeleton, build setup, and test infrastructure causes rework.
- **No integration milestones:** Building all features independently and integrating at the end is high-risk. Integrate early and often.
- **Over-sequencing:** If two features are truly independent, don't force them to be sequential. Identify parallelism.
- **Ignoring feature dependencies:** Feature 002 might depend on Feature 001's order book infrastructure. If 002 is scheduled before 001, it will be blocked.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Feature task agents | Prerequisites and sequencing for task breakdown | Sections 2, 5 |
| Progress tracking agent | Milestones for status reporting | Sections 3, 4 |
| Human reviewer | Overall implementation plan for approval | All sections |
| Resource planning | Parallelism opportunities for team allocation | Sections 1, 2, 5 |
