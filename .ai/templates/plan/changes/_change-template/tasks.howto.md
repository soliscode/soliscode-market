# HOWTO: Change Tasks

> Guide for the agent responsible for populating [tasks.md](tasks.md).

---

## 1. Purpose

Breaks a design change into implementable tasks, similar to feature tasks but also includes a rollback plan. Each task addresses a specific module change identified in the change summary.

**Consumers:** Code generation agents use tasks as work units. The progress tracking agent marks tasks complete. Human reviewers verify the rollback plan before approving the change.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Change summary | `plan/changes/{NNN}/summary.md` | Scope and impact to derive tasks from |
| Modified design documents | Referenced in the change summary | Specific changes to implement |
| Feature tasks (if applicable) | `plan/initial/features/*/tasks.md` | Existing task patterns for consistency |
| Human designer | Conversation | Task granularity, rollback requirements |

## 3. Process

1. **Derive implementation tasks from the change summary's scope.** Each modified document/section typically produces one task. Keep tasks small and focused.
2. **Derive testing tasks.** Each implementation task needs corresponding tests. Include regression tests that verify existing behavior is preserved.
3. **Design the rollback plan.** If the change needs to be reverted, what steps are required? Consider: code rollback (git revert), data migration rollback, configuration rollback.
4. **Document notes.** Any sequencing constraints, risks, or hints not captured in the task table.

**When to involve the human designer:** Rollback plan decisions may need human input. Always propose a specific plan.

**How to present decisions:** "For the rollback plan, the options are: (1) git revert of all change commits — simplest, works if the change is a clean set of commits with no data migration. (2) Forward-fix — don't revert, instead fix issues in a new change. Preferred when the change involves data migration that's hard to reverse. Since this change is code-only with no data migration, I recommend option 1 (git revert). Does this approach work?"

## 4. Section-by-Section Guidance

### Task Breakdown

- **What it captures:** Implementation tasks with IDs, descriptions, modules, dependencies, and acceptance criteria.
- **How to populate:** Same format as feature tasks. One task per logical unit of work. Include regression tasks: "T-3: Verify existing order entry behavior is unchanged after adding Suspended state support." When a change touches multiple modules, ensure tasks are ordered correctly: "The domain model change (T-1) must be completed before the matching module change (T-2) because T-2 depends on the new Suspended state enum."
- **Completeness check:** Every change from the summary's scope has a task. Dependencies are valid.

### Testing Tasks

- **What it captures:** Test creation and regression testing tasks.
- **How to populate:** Include both new tests (for new behavior) and regression tests (for existing behavior). Regression tests are especially important for changes — they verify the change didn't break anything. When regression scope is unclear, recommend: "I recommend running the full matching module test suite as a regression task (TT-3) in addition to new tests for the Suspended state (TT-1, TT-2). This ensures no existing matching behavior was affected."
- **Completeness check:** New behavior has new tests. Existing behavior has regression tests.

### Rollback Plan

- **What it captures:** Steps to revert the change if needed.
- **How to populate:** Consider three dimensions: code (git revert), data (migration rollback), and configuration (property removal). For code-only changes, git revert is usually sufficient. For changes with data migration, document the reverse migration. For configuration changes, document the properties to remove. Present the plan as specific steps: "Step 1: Revert commits {hash range}. Step 2: Run `mvn clean test` to verify existing tests still pass. Step 3: Remove `market.matching.suspend-enabled` property from configuration."
- **Completeness check:** The rollback plan covers code, data, and configuration. Steps are specific and actionable.

### Notes

- **What it captures:** Risks, constraints, and implementation hints.
- **How to populate:** Document anything not captured elsewhere. Common notes: "This change requires updating the SBE schema — run codegen after T-1." Keep it brief.
- **Completeness check:** Known risks are documented.

## 5. Quality Criteria

- [ ] Every change from the summary's scope has a task
- [ ] Tasks are small enough to complete in one session
- [ ] Dependencies form a valid DAG
- [ ] Regression tests verify existing behavior is preserved
- [ ] Rollback plan covers code, data, and configuration
- [ ] Rollback steps are specific and actionable

## 6. Common Pitfalls

- **Missing regression tests:** Changes can break existing behavior. Every change task set should include regression testing.
- **No rollback plan:** "We'll figure it out if we need to revert" is not a plan. Document rollback before starting work.
- **Rollback that doesn't work:** A rollback plan that assumes data migration is reversible when it's destructive (e.g., dropped columns) will fail. Test rollback feasibility.
- **Ignoring configuration changes:** Code rollback without configuration rollback leaves the system misconfigured.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Task descriptions as work units | Task Breakdown |
| Progress tracking agent | Task list for status tracking | Task Breakdown, Testing Tasks |
| Human reviewer | Rollback plan for risk assessment | Rollback Plan |
| Operations | Rollback procedure if change fails | Rollback Plan |
