# {Project Name} — Implementation Design Changelog

> Aggregated log of implementation design changes made after the initial implementation design was complete.

---

## How to Use This Changelog

<!-- Add a new entry at the top of the Entries table for each implementation design change.
     Each entry corresponds to a plan/changes/NNN folder that describes the change in detail.
     If the change also modified system-level design, link to the matching system changelog entry. -->

## 1. Entries

| Change ID | Date | Title | Tech Documents Modified | Summary | System Changelog Entry | Change Folder |
|-----------|------|-------|------------------------|---------|----------------------|---------------|
| {NNN} | {YYYY-MM-DD} | {Short title of the change} | {Comma-separated list of modified tech docs} | {One-line summary of what changed at the implementation level} | {Link to system changelog entry, or "N/A"} | `plan/changes/{NNN}/` |

## 2. Entry Detail

<!-- Repeat this section for each change. Provide enough context so a reader can understand
     the implementation impact without opening every modified document. -->

### Change {NNN} — {Title}

| Attribute | Value |
|-----------|-------|
| **Change ID** | {NNN} |
| **Date** | {YYYY-MM-DD} |
| **System Changelog Entry** | {Link to system changelog entry, or "N/A"} |
| **Change Folder** | `plan/changes/{NNN}/` |

**Tech Documents Modified**

| Document | What Changed |
|----------|-------------|
| {path/to/tech/doc.md} | {Description of what was added, removed, or revised} |

**Summary**

{Paragraph describing the implementation design change: what motivated it, what was modified,
and any downstream effects on modules, cross-cutting concerns, or feature implementations.}

**Key Decisions**

<!-- List any implementation-level decisions made as part of this change. -->

| Decision | Rationale |
|----------|-----------|
| {What was decided} | {Why} |
