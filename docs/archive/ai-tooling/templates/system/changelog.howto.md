# HOWTO: System Design Changelog

> Guide for the agent responsible for populating [changelog.md](changelog.md).

---

## 1. Purpose

Maintains an aggregated record of system design changes made after initial implementation begins. Each entry summarizes what changed, why, and links to the corresponding change plan in `plan/changes/`.

**Consumers:** Change management agents use this to understand the history of design evolution. Tech design agents check for upstream system changes that require tech updates. Human reviewers use it to track design drift from the original baseline.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Modified system design documents | `system/*.md` | The actual changes to record |
| Change plan summary | `plan/changes/NNN/summary.md` | Context, rationale, and scope of the change |
| Previous changelog entries | `system/changelog.md` | Continuation and consistent numbering |

## 3. Process

1. **Trigger:** A changelog entry is created whenever a system design document is modified after the initial implementation has begun. Changes during the initial design phase (before any code) do not need changelog entries.
2. **Assign a change ID.** Use sequential numbering: CL-001, CL-002, etc. Match the NNN from the corresponding `plan/changes/NNN/` folder.
3. **Write the entry.** Record: date, link to the change plan, which documents were modified, and a 1-3 sentence summary of what changed and why.
4. **Add the entry at the top** of the Changes section so the most recent change is first.

**When to involve the human designer:** Do not involve the human for mechanical changelog population. The change decision itself was already made elsewhere — the changelog just records it.

**How to present decisions:** No decisions are needed in this document — it is a factual record.

## 4. Section-by-Section Guidance

### Changes Section

- **What it captures:** One entry per design change, most recent first.
- **How to populate:** Copy the structure from the template. Fill in: change ID, date, link to plan/changes/NNN/summary.md, list of modified documents, and summary. The summary should be derived from the change plan — do not reinvent the rationale.
- **Completeness check:** Every `plan/changes/NNN/` folder has a corresponding changelog entry. Entries are in reverse chronological order.

## 5. Quality Criteria

- [ ] Every post-implementation system design change has a changelog entry
- [ ] Each entry links to the corresponding change plan
- [ ] Document lists are accurate — every modified document is named
- [ ] Summaries are concise (1-3 sentences) and explain both what and why
- [ ] Entries are in reverse chronological order

## 6. Common Pitfalls

- **Forgetting to add entries:** The most common failure. Make changelog updates part of the design change workflow — never modify a system design document post-implementation without a changelog entry.
- **Vague summaries:** "Updated domain model" is not helpful. "Added Suspended state to Order lifecycle to support trading halts (see Change 003)" is.
- **Missing the change plan link:** Every changelog entry must link to its change plan. Without it, the reader can't find the full rationale.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech changelog agent | System changes that may require tech updates | All entries |
| Human reviewer | History of design evolution | All entries |
| Traceability agent | Change history to verify tech coverage is current | All entries |
