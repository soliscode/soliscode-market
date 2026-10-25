# HOWTO: Change Summary

> Guide for the agent responsible for populating [summary.md](summary.md).

---

## 1. Purpose

Documents the scope, rationale, and impact of a post-implementation design change. Created when system or implementation design documents are modified after the initial implementation has begun. This is the anchor document for the change — tasks and progress files reference it.

**Consumers:** The change task agent derives implementation work from this summary. The changelog agents (system and tech) reference it for changelog entries. Human reviewers use it to understand and approve the change before work begins.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Modified design documents | `system/*.md` and/or `tech/**/*.md` | The actual changes to summarize |
| Triggering event | Conversation, bug report, or new requirement | Why the change is needed |
| System changelog | `system/changelog.md` | Previous changes for context |
| Tech changelog | `tech/changelog.md` | Previous changes for context |
| Human designer | Conversation | Change rationale and scope confirmation |

## 3. Process

1. **Describe the change.** Write 1-2 paragraphs explaining what is changing and why.
2. **Catalog modified documents.** For each modified system and tech design document, note the section and summarize what changed.
3. **Explain the rationale.** Link to the triggering event — a bug report, a new requirement, a performance finding.
4. **Assess impact.** Determine which modules and features are affected, whether there are breaking changes, and the risk level.
5. **Add changelog references.** Link to the system and tech changelog entries.

**When to involve the human designer:** Every design change should be confirmed by the human before implementation begins. Present the change summary with impact assessment and ask for approval.

**How to present decisions:** "This change adds a Suspended state to the Order lifecycle to support trading halts. It modifies the system domain model (new state and transitions), the matching module design (new command handler), and the session module design (new FIX message handling). Three modules are affected, no breaking changes to existing behavior — the Suspended state is additive. Risk: Low — it's a new state with no impact on existing order processing. I recommend proceeding. Do you approve this change?"

## 4. Section-by-Section Guidance

### Section 1: Overview

- **What it captures:** 1-2 paragraphs describing what is changing and why.
- **How to populate:** Lead with what changed ("Adding a Suspended state to the Order lifecycle"), then explain why ("to support trading halts triggered by circuit breakers"). Keep it concise — detailed rationale goes in Section 3.
- **Completeness check:** A reader can understand the change from this section alone.

### Section 2: Scope

- **What it captures:** Tables of modified system and tech design documents.
- **How to populate:** For each modified document, list the document name (with link), the specific section that changed, and a one-line summary of the change. Be specific — "Section 3: State Machines — added Suspended state and two new transitions" not "Updated domain model."
- **Completeness check:** Every document that was modified has an entry. Section references are specific.

### Section 3: Rationale

- **What it captures:** Why this change is needed.
- **How to populate:** Link to the triggering event. If the change was requested by the human, reference the conversation. If it was discovered during implementation, explain what was found. Keep it factual.
- **Completeness check:** The rationale clearly connects the triggering event to the change.

### Section 4: Impact

- **What it captures:** Assessment of modules affected, features affected, breaking changes, migration needs, and risk.
- **How to populate:** For each impact area, assess and document. Modules: list affected modules from the tech design changes. Features: list features whose behavior changes. Breaking changes: would existing behavior change? Migration: does existing data need to change? Risk: Low (additive, no existing behavior changes), Medium (modifies existing behavior, tested), High (fundamental architectural change). When risk assessment is uncertain, recommend a conservative assessment: "The change modifies the matching engine's core loop. Even though the modification is additive, I recommend rating this as Medium risk because it touches the hot path. Integration testing should verify no latency regression."
- **Completeness check:** All five impact areas are assessed. Risk has a justification.

### Section 5: Changelog References

- **What it captures:** Links to system and tech changelog entries.
- **How to populate:** After adding entries to the system and tech changelogs, link them here. If only system documents changed, the tech changelog reference is "N/A" and vice versa.
- **Completeness check:** Both changelog references are present (or explicitly "N/A").

## 5. Quality Criteria

- [ ] Overview is concise and self-contained
- [ ] Every modified document is listed with specific section references
- [ ] Rationale links to a triggering event
- [ ] Impact assessment covers all five areas
- [ ] Risk level has a justification
- [ ] Changelog references are present

## 6. Common Pitfalls

- **Vague scope:** "Updated several documents" is not a scope description. List every document and section.
- **Missing rationale:** A change without a documented reason is hard to evaluate. Always link to the triggering event.
- **Under-assessing risk:** Changes to the hot path or core data model are rarely "Low" risk, even if they're additive. Assess honestly.
- **Starting implementation before approval:** The summary should be reviewed and approved by the human before creating tasks and starting work.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Change task agent | Scope to derive implementation tasks | Sections 2, 4 |
| System changelog agent | Change summary for changelog entry | Sections 1, 2, 3 |
| Tech changelog agent | Change summary for changelog entry | Sections 1, 2, 3 |
| Human reviewer | Full change proposal for approval | All sections |
