# HOWTO: Implementation Design Changelog

> Guide for the agent responsible for populating [changelog.md](changelog.md).

---

## 1. Purpose

Maintains an aggregated record of implementation design changes made after the initial implementation design is complete. Each entry summarizes what changed at the tech level, links to the corresponding change plan, and references the system changelog entry if the change originated upstream.

**Consumers:** Change management agents track tech design evolution. The traceability agent checks that tech changes maintain coverage. Human reviewers use it to understand design drift from the original baseline.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Modified tech design documents | `tech/**/*.md` | The actual changes to record |
| Change plan summary | `plan/changes/NNN/summary.md` | Context, rationale, and scope |
| System changelog | `system/changelog.md` | Upstream system changes that triggered tech changes |
| Previous tech changelog entries | `tech/changelog.md` | Continuation and consistent numbering |

## 3. Process

1. **Trigger:** An entry is created whenever an tech design document is modified after the initial implementation design is complete. Changes during the initial design phase do not need entries.
2. **Assign a change ID.** Match the NNN from the `plan/changes/NNN/` folder.
3. **Write the entries table row.** Record: change ID, date, title, modified documents, summary, system changelog reference, change folder link.
4. **Write the entry detail.** For each modified document, describe what changed. Include key decisions made as part of the change.
5. **Add the entry at the top** of both the Entries table and the Entry Detail section.

**When to involve the human designer:** Do not involve the human for mechanical changelog population. The change decision was already made elsewhere. The changelog records it.

**How to present decisions:** No decisions are needed — this is a factual record. If you discover that a change hasn't been recorded, add the entry. Do not ask whether to record it.

## 4. Section-by-Section Guidance

### Section 1: Entries

- **What it captures:** Summary index of all tech design changes, most recent first.
- **How to populate:** One row per change. Derive the summary from the change plan's summary document. The "Tech Documents Modified" column lists every tech document that was changed. The "System Changelog Entry" links to the upstream system change if applicable, or "N/A" if the change is tech-only.
- **Completeness check:** Every `plan/changes/NNN/` folder has a corresponding row. Entries are in reverse chronological order.

### Section 2: Entry Detail

- **What it captures:** Per-change detail with modified documents and key decisions.
- **How to populate:** For each change:
  - **Attribute table:** Change ID, date, system changelog reference, change folder link.
  - **Tech Documents Modified table:** For each modified document, describe what was added, removed, or revised. Be specific: "Added `StopListManager` class to the matching module design" not "Updated matching module."
  - **Summary:** A paragraph describing the implementation impact — what motivated it, what changed, and downstream effects.
  - **Key Decisions:** If the change required implementation-level decisions (not already captured in the system changelog), list them with rationale.
- **Completeness check:** Every modified document is listed with a specific description of what changed.

## 5. Quality Criteria

- [ ] Every post-design tech change has a changelog entry
- [ ] Each entry links to the corresponding change plan
- [ ] System changelog references are accurate (or "N/A" for tech-only changes)
- [ ] Document modification descriptions are specific, not vague
- [ ] Summaries explain both what changed and why
- [ ] Entries are in reverse chronological order

## 6. Common Pitfalls

- **Forgetting entries:** The most common failure. Make changelog updates part of the change workflow — never modify an tech document post-design without a changelog entry.
- **Vague modification descriptions:** "Updated module design" tells the reader nothing. "Added StopListManager class and updated threading model to assign stop processing to a dedicated thread" is actionable.
- **Missing system changelog cross-reference:** If the tech change was triggered by a system design change, the link to the system changelog entry is essential for traceability.
- **Inconsistent change IDs:** Change IDs must match the `plan/changes/NNN/` folder numbering. Mismatches break cross-references.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Traceability agent | Change history to verify tech coverage is current | All entries |
| Human reviewer | History of tech design evolution | All entries |
| System changelog agent | Corresponding tech changes for system-level changes | Section 1 (System Changelog Entry column) |
| Re-synthesis agent | Changes since last synthesis to determine re-review scope | Section 1 (dates) |
