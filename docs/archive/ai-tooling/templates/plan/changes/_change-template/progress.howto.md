# HOWTO: Change Progress

> Guide for the agent responsible for populating [progress.md](progress.md).

---

## 1. Purpose

Tracks completion status for a design change's tasks. Same structure as feature progress — updated as tasks from tasks.md are completed.

**Consumers:** Human reviewers check change progress. The implementation planning agent identifies blockers. The changelog agents verify the change is fully implemented before marking it complete.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Change tasks | `plan/changes/{NNN}/tasks.md` | Task list to track |

## 3. Process

1. **Initialize.** Set status to "Not Started." All sections are empty.
2. **Update on task completion.** Move tasks between Completed, In Progress, and Blocked as work progresses.
3. **Track blockers.** If a task is blocked, describe what's blocking it and propose a resolution.
4. **Update overall status.** Not Started → In Progress → Complete (or Blocked if all active tasks are stuck).

**When to involve the human designer:** Progress tracking is mechanical. Involve the human only for blocker resolution. Always present blockers with a proposed resolution.

**How to present blockers:** "Task T-2 (update matching module for Suspended state) is blocked because the SBE schema update in T-1 generated a compilation error — the new SuspendedState enum conflicts with an existing field name. I recommend renaming the enum to `OrderSuspendReason` to avoid the conflict. This will unblock T-2."

## 4. Section-by-Section Guidance

### Status / Completed / In Progress / Blocked

- **What it captures:** Overall change status and per-task grouping by state.
- **How to populate:** Identical to feature progress. Move task IDs between sections as work progresses. Blocked tasks must include what's blocking them and a proposed resolution.
- **Completeness check:** Every task from tasks.md is accounted for. Status reflects actual state.

## 5. Quality Criteria

- [ ] Status reflects the actual state of all tasks
- [ ] Every task from tasks.md is accounted for in exactly one section
- [ ] Blocked tasks have descriptions and proposed resolutions
- [ ] Updates happen on every task state change

## 6. Common Pitfalls

- **Stale tracking:** Same as feature progress — update immediately on every task state change.
- **Blocked without resolution:** Always propose a way forward when reporting a blocker.
- **Declaring complete before regression tests pass:** The change isn't complete until new tests and regression tests all pass.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Human reviewer | Change-level progress | All sections |
| Changelog agents | Confirmation that change is fully implemented | Status |
| Implementation planning agent | Blocked items for scheduling decisions | Blocked |
