# HOWTO: Initial Implementation Progress

> Guide for the agent responsible for populating [progress.md](progress.md).

---

## 1. Purpose

Provides a roll-up view of the entire initial implementation's status — bootstrap tasks, feature progress, integration milestones, and blockers. This is the single place to check overall project progress.

**Consumers:** Human reviewers use this for status reporting. The implementation planning agent uses it to identify bottlenecks. Feature task agents check prerequisites.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Implementation order | `plan/initial/implementation-order.md` | Bootstrap tasks and milestones to track |
| Feature progress files | `plan/initial/features/*/progress.md` | Per-feature status to roll up |

## 3. Process

1. **Initialize from the implementation order.** Copy bootstrap tasks and milestones. Create a row per feature from the feature build order.
2. **Update regularly.** As bootstrap tasks complete and features progress, update this file. Pull status from per-feature progress files.
3. **Track blockers.** If anything blocks progress, document it here with the affected area and what's needed to unblock.

**When to involve the human designer:** This is a mechanical roll-up — no human decisions needed. Present blockers to the human for resolution.

**How to present blockers:** Never present a bare "we're blocked." Always include: what's blocked, why, and a proposed resolution. "Feature 003 is blocked because Feature 001's matching infrastructure isn't complete yet. The implementation order shows Feature 001 should complete this week. I recommend continuing with Feature 004 (which has no dependency on 001) while waiting."

## 4. Section-by-Section Guidance

### Status

- **What it captures:** Overall project status: Not Started, In Progress, Blocked, or Complete.
- **How to populate:** Derive from the state of bootstrap, features, and milestones. "Not Started" if nothing has begun. "In Progress" if any work is underway. "Blocked" only if all active work items are blocked. "Complete" when all features and milestones are done.
- **Completeness check:** Status accurately reflects the current state.

### Bootstrap

- **What it captures:** Status of pre-feature infrastructure tasks.
- **How to populate:** Copy task list from implementation-order.md. Update status as tasks are completed. This is mechanical — no decisions needed.
- **Completeness check:** Every bootstrap task from the implementation order has a row.

### Features

- **What it captures:** Per-feature status with links to detailed progress.
- **How to populate:** One row per feature from the implementation order. Status is pulled from each feature's progress.md. Include a notes column for brief context.
- **Completeness check:** Every feature has a row. Status matches per-feature progress files.

### Integration Milestones

- **What it captures:** Status of integration verification points.
- **How to populate:** Copy milestones from implementation-order.md. Mark as complete when verification passes. Record the date of completion.
- **Completeness check:** Every milestone from the implementation order has a row.

### Blockers

- **What it captures:** Anything preventing progress.
- **How to populate:** Document each blocker with: what's affected, why it's blocked, and a proposed resolution. Remove blockers when resolved. If no blockers exist, state "(none)."
- **Completeness check:** Every known impediment is listed. Each has a proposed resolution.

## 5. Quality Criteria

- [ ] Overall status accurately reflects the state of all work items
- [ ] Every bootstrap task has a status
- [ ] Every feature has a status matching its progress.md
- [ ] Milestones have completion dates when done
- [ ] Blockers include proposed resolutions

## 6. Common Pitfalls

- **Stale status:** Progress files that aren't updated create false confidence. Update on every task completion.
- **Missing blockers:** If work is stalled, document why. Undocumented blockers are invisible blockers.
- **Inconsistent with feature progress:** If a feature's progress.md says "In Progress" but this file says "Not Started," someone is wrong. Keep them in sync.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Human reviewer | Overall project status | All sections |
| Implementation planning agent | Bottleneck identification | Blockers, Features |
| Feature task agents | Prerequisite completion status | Bootstrap, Features |
