# Design Review: Cross-Document Consistency — 2026-03-17

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

---

## Conditions

**1. `docs/system-design/features/_index.md` — Feature 003 AC count**
States "24 ACs" but the actual count in `requirements.md` is 25 (AC-IOC-01..10 + AC-FOK-01..15). The feature's own `003/_index.md` correctly states "25 acceptance criteria". Update the Feature 003 row in `features/_index.md` from "24 ACs" to "25 ACs".
Authoritative source: `docs/system-design/features/003-ioc-fok-orders/requirements.md`

**2. `docs/system-design/features/_index.md` — Feature 006 AC range**
States "53 ACs (AC-MD-01..52)". The count of 53 is correct, but the parenthetical range is wrong — the highest AC is AC-MD-53, not AC-MD-52. Update to "(AC-MD-01..53)".
Authoritative source: `docs/system-design/features/006-market-data/requirements.md`

**3. `docs/system-design/features/_index.md` AND `docs/system-design/features/011-rfq-engine/_index.md` — Feature 011 AC count**
Both files state "86 ACs" / "86 acceptance criteria (AC-RFQ-01 through AC-RFQ-86)". The actual count in `requirements.md` is 87 (AC-RFQ-87 was added during T2-6 design review). Update both index files to 87.
Authoritative source: `docs/system-design/features/011-rfq-engine/requirements.md`

**4. `docs/system-design/components/rfq/_index.md` — component count**
States "11-component breakdown" but `rfq/overview.md` Section 4 lists 12 internal components. QuoteTypeEnforcer was added to the overview during a design review but the `_index.md` was not updated. Change "11-component breakdown" to "12-component breakdown".
Authoritative source: `docs/system-design/components/rfq/overview.md`

**5. `docs/system-design/system/decisions/005-persistence-recovery.md` — Topology D reference**
The Consequences section mentions "Topology B, C, and D". No Topology D exists anywhere in the project; the system defines only Topologies A, B, and C. Change "Topology B, C, and D" to "Topology B and C".
Authoritative source: `docs/system-design/system/architecture.md`, `docs/system-design/system/constitution.md`

**6. `docs/system-design/system/decisions/006-observability.md` — broken section reference**
The Implementation section references "build-and-test.md §3b for module structure". Section §3b does not exist in `build-and-test.md`; that file has top-level sections 1–7 with no subsection 3b. The nearest correct target is Section 2 (Module Graph). Update the reference to "build-and-test.md §2 (Module Graph)".
Authoritative source: `docs/tech-design/reference/build-and-test.md`

---

## Counts Verified

| Feature | Index States | Actual (requirements.md) | Match? |
|---------|-------------|--------------------------|--------|
| 001 | 27 ACs | 27 | ✓ |
| 002 | 19 ACs | 19 | ✓ |
| 003 | 24 ACs | 25 | **NO** — Condition 1 |
| 004 | 139 ACs | 139 | ✓ |
| 005 | 20 ACs | 20 | ✓ |
| 006 | 53 ACs (AC-MD-01..52) | 53 / highest AC-MD-53 | **Partial** — Condition 2 |
| 007 | 20 ACs | 20 | ✓ |
| 008 | 10 ACs | 10 | ✓ |
| 009 | 35 ACs | 35 | ✓ |
| 010 | 9 ACs | 9 | ✓ |
| 011 | 86 ACs | 87 | **NO** — Condition 3 |

---

## Verified Consistent

- **Module names** — all 9 modules (`market-api`, `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-sequencer`, `market-transport`, `market-audit`, `market-app`) spelled identically across `CLAUDE.md`, `build-and-test.md`, `java-conventions.md`, `dependency-management.md`, `traceability.md`, and all component/feature files.
- **ADR index** — `decisions/_index.md` lists ADRs 001–012; all 12 files confirmed present on disk with matching titles.
- **RfqSession states** — OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED consistent across `domain-model.md`, `rfq/overview.md`, and `011-rfq-engine/requirements.md`.
- **TradingMode enum** — ORDER, RFQ, BOTH named consistently across `constitution.md`, `domain-model.md`, `architecture.md`, `rfq/overview.md`, and feature 011.
- **MatchingCommand SBE field values** — templateId 1–4 and execType 0–6 match between `api-contracts.md` and `java-conventions.md` SBE appendix.
- **FIX version** — FIX 4.4 used uniformly across all `api-contracts.md`, feature requirements, and component overviews.
- **Config keys** — `market.matching.cancel-replace-priority`, `market.market-data.depth`, `market.rfq.fix-port`, `market.rfq.quote-type.require-dealer-specification` all present in both `architecture.md` config schema and their respective feature design YAML blocks.
- **Matching-layer component count** — `matching-layer/_index.md` states "12-component breakdown"; `overview.md` confirms 12. Consistent.
- **Pluggable strategy interfaces** — QuoteWindowStrategy, QuoteSelectionStrategy, AnonymizationStrategy correctly named in all documents.
- **Topology names** — A/B/C used uniformly everywhere except the isolated Topology D error in ADR 005 (Condition 5).

---

## Broken References

| Location | Reference | Problem |
|----------|-----------|---------|
| `decisions/005-persistence-recovery.md`, Consequences | "Topology B, C, and D" | Topology D does not exist — Condition 5 |
| `decisions/006-observability.md`, Implementation | "build-and-test.md §3b" | No §3b in that file — Condition 6 |

---

## Stale Index Files

| File | Stale Field | Current Value | Correct Value |
|------|------------|---------------|---------------|
| `features/_index.md` | Feature 003 AC count | 24 ACs | 25 ACs |
| `features/_index.md` | Feature 006 AC range | AC-MD-01..52 | AC-MD-01..53 |
| `features/_index.md` | Feature 011 AC count | 86 ACs | 87 ACs |
| `features/011-rfq-engine/_index.md` | AC count and range | 86 / AC-RFQ-01..86 | 87 / AC-RFQ-01..87 |
| `components/rfq/_index.md` | Component count | 11-component breakdown | 12-component breakdown |
