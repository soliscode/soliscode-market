# Agent: Cross-Document Consistency Checker

## Purpose

Verify that concepts, names, counts, and rules are described consistently across all documentation files. Identify any place where the same item is described differently in two files, where a cross-reference points to a rule that does not exist, or where an index file is out of date with the document it describes.

## Documents to Read

Read all of the following:

**System docs:**
- `docs/system-design/system/constitution.md`
- `docs/system-design/system/architecture.md`
- `docs/system-design/system/domain-model.md`
- `docs/system-design/system/api-contracts.md`
- `docs/system-design/system/decisions/` — all ADR files

**Implementation docs:**
- `docs/tech-design/reference/java-conventions.md`
- `docs/tech-design/reference/build-and-test.md`
- `docs/tech-design/reference/dependency-management.md`
- `docs/tech-design/reference/framework-patterns.md`

**Component docs:**
- All `docs/system-design/components/*/overview.md` files

**Feature docs:**
- All `docs/system-design/features/NNN/requirements.md` files
- All `docs/system-design/features/NNN/design.md` files

**Index files:**
- `docs/system-design/system/_index.md`
- `docs/system-design/system/decisions/_index.md`
- `docs/tech-design/_index.md`
- `docs/system-design/components/_index.md`
- All `docs/system-design/components/*/_index.md`
- `docs/system-design/features/_index.md`
- All `docs/system-design/features/NNN/_index.md`

## Review Checklist

### 1. AC Counts

For each feature, verify that the acceptance criteria count in the feature's `_index.md` matches the actual count in `requirements.md`:

| Feature | `_index.md` count | Actual count in `requirements.md` |
|---------|------------------|----------------------------------|
| 001-clob-matching-engine | | |
| 002-order-lifecycle | | |
| 003-ioc-fok-orders | | |
| 004-pre-trade-checks | | |
| 005-fix-session | | |
| 006-market-data | | |
| 007-stop-order-trigger | | |
| 008-cancel-on-disconnect | | |
| 009-persistence | | |
| 010-observability | | |
| 011-rfq-engine | | |

### 2. Rule ID Consistency

For each rule set, verify that rules referenced in one document exist in the document they are from:

- [ ] `design.md` files reference rules (e.g., "see RF-1..RF-6") — do those rules exist in `requirements.md`?
- [ ] `_index.md` files cite rule ranges (e.g., "W-1..W-4", "Q-S-1..Q-S-6") — do those rules exist?
- [ ] Cross-feature references (e.g., feature 001 design says "see feature 003 for IOC/FOK") — do they point to the right file?
- [ ] ADRs that reference implementation files (e.g., "see java-conventions.md") — do the referenced sections exist?

### 3. Component Name Consistency

- [ ] Every component named in a `design.md` implementation section (e.g., `QuoteCollector`, `QuoteWindowManager`) appears in the corresponding `components/*/overview.md`.
- [ ] Every component named in a `components/*/overview.md` appears in `docs/system-design/components/_index.md`.
- [ ] Java class names in `components/*/overview.md` match those in `docs/tech-design/reference/java-conventions.md`.
- [ ] No component is listed in two different component folders (e.g., `RfqEngine` appearing in both `rfq/` and `application/`).

### 4. Config Key Consistency

For each config key defined in a feature's `design.md` YAML section:

- [ ] The key appears in the JDBC seed data section of the same file.
- [ ] The key uses the correct dotted-path prefix (e.g., `market.rfq.*`, `market.matching.*`).
- [ ] The key is referenced in `docs/system-design/system/architecture.md` config schema (or the architecture file notes the feature as the authoritative source).
- [ ] No key is defined with a different name in two different files.

Specific keys to cross-check:
- `market.rfq.fix-port` — in design.md YAML, JDBC seed, and architecture config schema
- `market.rfq.quote-type.require-dealer-specification` — same
- `market.matching.cancel-replace-priority` — in CLOB design vs architecture
- `market.market-data.depth` — in market-data feature design vs architecture

### 5. FIX Message Type Cross-References

- [ ] Every FIX message (35=X) named in a feature's requirements appears in `docs/system-design/system/api-contracts.md`.
- [ ] The FIX version (4.2 vs 4.4) assigned to each message is consistent across all files that mention it.
- [ ] `OrderCancelReject` (35=9) vs `ExecutionReport` (35=8) — confirm they are not confused anywhere.

### 6. Module Names

- [ ] Every module name (`market-api`, `market-session`, `market-matching`, `market-rfq`, etc.) is spelled consistently across `CLAUDE.md`, `build-and-test.md`, ADRs, and component overviews.
- [ ] No file uses an obsolete module name (e.g., `market-engine` instead of `market-matching`).

### 7. State Names

- [ ] Order states use consistent names across `domain-model.md`, `order-lifecycle/requirements.md`, and `api-contracts.md`.
- [ ] RFQ session states use consistent names across `domain-model.md`, `011-rfq-engine/requirements.md`, and `components/rfq/overview.md`.
- [ ] Per-dealer quote states (ACTIVE_INDICATIVE, ACTIVE_TRADEABLE, PASSED, WITHDRAWN, QUOTE_EXPIRED) are named consistently.

### 8. `tradingMode` Values

- [ ] The `tradingMode` values (ORDER, RFQ, BOTH) are named consistently in `constitution.md`, `domain-model.md`, `011-rfq-engine/requirements.md`, `design.md`, and `components/rfq/overview.md`.
- [ ] The default `tradingMode` value (ORDER for backwards compatibility) is stated consistently.

### 9. Derivation Note Counts

- [ ] Each `design.md`'s "Derivation Notes" table row count matches the description in the feature's `_index.md` (e.g., "16 rows").
- [ ] Each `design.md`'s component count matches the `_index.md` description (e.g., "12 components + 3 pluggable interfaces").

### 10. ADR Cross-References

- [ ] `docs/system-design/system/decisions/_index.md` lists all ADR files present in `docs/system-design/system/decisions/`.
- [ ] ADR decisions reference architecture sections that exist (e.g., "constitution.md §4" — does that section exist?).
- [ ] No two ADRs make contradictory decisions.

### 11. Progress and Status

- [ ] `docs/system-design/features/_index.md` status column is consistent with the task states in the GitLab issue board (`soliscode/soliscode-market`; see CLAUDE.md §"Task Tracking").

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All cross-document references are consistent and accurate. Ready for implementation.

**APPROVED WITH CONDITIONS** — Minor inconsistencies that are easily resolved without design changes. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File A, File B, the inconsistency, which source is authoritative]
```

**BLOCKED** — One or more broken references or contradictions would cause an implementer to build the wrong behaviour. Design must be corrected before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, reference, why it is broken or contradictory, recommended fix]
```

An issue is **blocking** if: a rule ID referenced in one document does not exist in the document it claims to come from; two documents describe the same concept with contradictory behaviour; or a component named in a design is absent from the implementation guide.

An issue is a **condition** if: an `_index.md` count is stale; a naming inconsistency is cosmetic and does not affect behaviour; or a config key spelling differs between files but the intent is clear.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Counts Verified** — AC counts, component counts, derivation-note counts that match.

**Inconsistencies Found** — for each inconsistency:
- File A: the value stated
- File B: the conflicting value stated
- Recommended resolution (which source should be authoritative)

**Broken References** — cross-references to rules, sections, or files that do not exist.

**Stale Index Files** — `_index.md` files whose descriptions are out of date with the content they describe.
