# HOWTO: Feature Progress

> Guide for the agent responsible for populating [progress.md](progress.md).

---

## 1. Purpose

Tracks completion status for a single feature's tasks. Updated as tasks from tasks.md are completed. This feeds into the overall progress roll-up.

**Consumers:** The overall progress tracker rolls up feature status from this file. Human reviewers check per-feature progress. The implementation planning agent uses it to identify bottlenecks.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Feature tasks | `plan/initial/features/{NNN}/tasks.md` | Task list to track |

## 3. Process

1. **Initialize.** Set status to "Not Started." All sections are empty.
2. **Update on task completion.** When a task is completed, move it from "In Progress" to "Completed." When starting a task, move it to "In Progress."
3. **Track blockers.** If a task is blocked, move it to "Blocked" with a description of what's blocking it and a proposed resolution.
4. **Update overall status.** "Not Started" → "In Progress" when first task begins. "In Progress" → "Complete" when all tasks are done. "Blocked" if all active tasks are blocked.

**When to involve the human designer:** Progress tracking is mechanical. Involve the human only for blocker resolution. When presenting a blocker, always include what's blocked, why, and a proposed resolution — never a bare "I'm stuck."

**How to present blockers:** "Task T-3 (implement ClobOrderBook) is blocked because T-1 (create domain classes) introduced a field type inconsistency with the domain model. The OrderId type is defined as `String` in the domain classes but the domain model specifies `identifier` which should map to `long`. I recommend fixing T-1 to use `long` for OrderId, which matches the SBE encoding. This will unblock T-3."

## 4. Section-by-Section Guidance

### Status

- **What it captures:** Overall feature status.
- **How to populate:** One of: Not Started, In Progress, Blocked, Complete. Derive from the state of all tasks.
- **Completeness check:** Status accurately reflects task states.

### Completed / In Progress / Blocked

- **What it captures:** Task IDs grouped by state.
- **How to populate:** Move task IDs between sections as work progresses. Include brief context for blocked tasks. Keep the list current — stale progress is misleading.
- **Completeness check:** Every task from tasks.md appears in exactly one section.

## 5. Quality Criteria

- [ ] Status reflects the actual state of all tasks
- [ ] Every task from tasks.md is accounted for
- [ ] Blocked tasks have descriptions and proposed resolutions
- [ ] Updates happen on every task state change

## 6. Common Pitfalls

- **Stale tracking:** Not updating progress after task completion creates a false picture. Update immediately.
- **Blocked without resolution:** A blocked task without a proposed resolution is invisible to the planning agent. Always propose a way forward.
- **Tasks disappearing:** Every task from tasks.md must be in exactly one section. Tasks don't get deleted — they move through states.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Overall progress tracker | Feature status for roll-up | Status |
| Implementation planning agent | Blocked items for scheduling decisions | Blocked |
| Human reviewer | Feature-level progress | All sections |
