# HOWTO: Feature Tasks

> Guide for the agent responsible for populating [tasks.md](tasks.md).

---

## 1. Purpose

Breaks a feature into implementable tasks — phased, with dependencies, module assignments, and acceptance criteria per task. Each task should be small enough to complete in one coding session with a clear definition of done.

**Consumers:** Code generation agents use tasks as work units. The progress tracking agent marks tasks complete. The implementation planning agent uses task dependencies for scheduling.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Feature implementation design | `tech/features/{NNN}/implementation.md` | Module impact and implementation details to break into tasks |
| Feature test design | `tech/features/{NNN}/test-design.md` | Test scenarios to create as testing tasks |
| Feature requirements | `system/features/{NNN}/requirements.md` | Acceptance criteria for task verification |
| Implementation order | `plan/initial/implementation-order.md` | Prerequisites from other features |
| Human designer | Conversation | Task granularity preferences |

## 3. Process

1. **Identify implementation tasks.** From the feature implementation design, create one task per logical unit of work — typically one task per module change, or per class for complex modules. Each task should be completable in a single session.
2. **Identify testing tasks.** From the feature test design, create one task per test category (unit tests for module X, integration tests for flow Y).
3. **Phase the tasks.** Group tasks into phases based on dependencies. Phase 1 has no dependencies. Phase 2 tasks depend on Phase 1. Etc.
4. **Add acceptance criteria.** For each task, define how to verify it's done — typically "compiles," "tests pass," or "specific behavior observable."

**When to involve the human designer:** Task granularity is a judgment call. Propose a breakdown and adjust if the human wants larger or smaller tasks. Never ask "How should I break this down?" — propose a specific breakdown.

**How to present decisions:** "For Feature 001 (basic order entry), I propose 8 implementation tasks and 4 testing tasks across 3 phases. Phase 1: T-1 (create Order and OrderBook domain classes in market-api) and T-2 (create MatchingEngine interface in market-api). Phase 2: T-3 (implement ClobOrderBook with price-time priority in market-matching) and T-4 (implement FIX message translation in market-session). Phase 3: T-5 (wire end-to-end in market-app). Each task is scoped to a single module and completable in one session. Does this granularity feel right, or would you prefer smaller/larger tasks?"

## 4. Section-by-Section Guidance

### Task Breakdown

- **What it captures:** Phased implementation tasks with IDs, descriptions, modules, dependencies, and acceptance criteria.
- **How to populate:** For each task:
  - **ID:** Sequential within this feature (T-1, T-2, ...).
  - **Description:** Specific, actionable. "Implement ClobOrderBook with price-time priority matching" not "Do matching."
  - **Module:** Which module this task creates or modifies.
  - **Dependencies:** Which task IDs must complete first (or "none" for Phase 1 tasks).
  - **Acceptance:** How to verify completion. Prefer automated checks: "Unit tests pass," "Integration test passes," "Compiles with no warnings."
  Derive tasks from the implementation design — each Module Impact entry typically produces 1-3 tasks. When a module change is complex, split into smaller tasks: "The matching module has three concerns: order book management, fill generation, and result publishing. I recommend splitting into three tasks — T-3 (OrderBook), T-4 (FillGenerator), T-5 (ResultPublisher) — so each can be tested independently."
- **Completeness check:** Every module change from the implementation design has a task. Dependencies form a valid DAG (no cycles). Every task has an acceptance criterion.

### Testing Tasks

- **What it captures:** Test creation tasks with IDs, descriptions, modules, and test types.
- **How to populate:** Derive from the feature test design. One testing task per test category/module combination. Testing tasks should depend on the implementation tasks they test (you can't test what doesn't exist). When test scope is large, split: "TT-1: Unit tests for OrderBook (15 scenarios). TT-2: Unit tests for FIX translation (8 scenarios). TT-3: Integration test for end-to-end order flow (5 scenarios)."
- **Completeness check:** Every test category from the test design has a task. Testing tasks depend on corresponding implementation tasks.

### Notes

- **What it captures:** Sequencing constraints, risks, or implementation hints.
- **How to populate:** Document anything that doesn't fit in the task table but affects implementation: "The SBE schema must be updated before T-3 because ClobOrderBook depends on generated message types." Keep it brief.
- **Completeness check:** Any known risk or constraint is documented.

## 5. Quality Criteria

- [ ] Every module change from the implementation design has a task
- [ ] Tasks are small enough to complete in one session
- [ ] Dependencies form a valid DAG — no cycles
- [ ] Every task has a specific acceptance criterion
- [ ] Testing tasks cover every test category from the test design
- [ ] Testing tasks depend on corresponding implementation tasks
- [ ] Task descriptions are specific and actionable

## 6. Common Pitfalls

- **Tasks too large:** "Implement the matching engine" is not a task — it's a project. Break it into module-level or class-level tasks.
- **Tasks too small:** "Add import statement" is too granular. Tasks should represent meaningful units of work.
- **Missing dependencies:** If T-3 uses classes created in T-1 but doesn't list T-1 as a dependency, parallel execution will fail.
- **Vague acceptance criteria:** "It works" is not verifiable. "All 15 unit tests pass" is.
- **Forgetting testing tasks:** Implementation tasks without corresponding testing tasks lead to untested code. Every implementation task should have test coverage.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Task descriptions as work units | Task Breakdown |
| Progress tracking agent | Task list for status tracking | Task Breakdown, Testing Tasks |
| Implementation planning agent | Dependencies for scheduling | Task Breakdown (Dependencies) |
| Human reviewer | Work plan for review | All sections |
