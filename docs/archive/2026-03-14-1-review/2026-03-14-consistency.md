# Design Review: Cross-Document Consistency — 2026-03-14

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

All normative rule text is coherent and internally consistent. The issues below are index/metadata drift — stale counts and ranges from pre-review-round documents. No contradictions exist in the normative rule text itself.

## Conditions

1. **Feature _index.md AC counts are stale for features 001, 004, 006, 007, 009, 011** — all understated due to post-initial-spec additions from design review rounds.
2. **Feature _index.md rule-range descriptions are stale for features 005, 006, 007, 009** — ranges do not reflect rules added in later rounds.
3. **`docs/system-design/features/_index.md` status column** shows "Not Started" for all features — should reflect current completion state per `docs/progress.md`.
4. **`docs/system-design/system/_index.md`** describes constitution NFRs as "N-01..N-09" but N-10 was added for RFQ GC impact.
5. **`docs/tech-design/reference/java-conventions.md`** contains a broken cross-reference path to domain-model.md (`../../design/system/domain-model.md` should be `../../system-design/system/domain-model.md`).
6. **`docs/system-design/components/rfq/overview.md`** is stale: QuoteCollector responsibilities omit Q-S-5 and Q-S-6; component list omits PerQuoteExpiryMonitor and QuoteTypeEnforcer.
7. **Feature 001 `_index.md`** derivation row count stated as 8; design.md has 12 rows.
8. **Feature 011 `_index.md`** derivation row count stated as 16; design.md has ~20 rows; component count stated as 12, actual 13.
9. **Feature 010 `requirements.md` introduces rule labelled "N-09"** (structured logging) that collides with the NFR identifier N-09 in `constitution.md` (latency budget). Rename observability rule to O-09 or LOG-1.

---

## Counts Verified

| Feature | _index.md stated ACs | Actual ACs | Match |
|---------|---------------------|------------|-------|
| 001 — CLOB Matching Engine | 21 | 26 (AC-CLOB-01..26) | **NO** |
| 002 — Order Lifecycle | 19 | 19 (AC-OL-01..19) | YES |
| 003 — IOC/FOK Orders | 24 | 24 | YES |
| 004 — Pre-Trade Checks | 100 | 128 | **NO** |
| 011 — RFQ Engine | 58 | 86 (AC-RFQ-01..86) | **NO** |
| 016 — Market Phases/Auctions | 42 | 42 | YES |

ADR count: decisions/_index.md lists ADR 001–012; 12 files present on disk. **Consistent.**

Module names: all nine modules spelled consistently across architecture.md, build-and-test.md, java-conventions.md, and CLAUDE.md. **Consistent.**

TradingState enum: 10 states consistent across domain-model.md, feature 016, and architecture.md. **Consistent.**

tradingMode values (ORDER / RFQ / BOTH, default ORDER): consistent across constitution, domain-model.md, feature 011, and ADR 009. **Consistent.**

RfqSession states: consistent across domain-model.md, feature 011, and rfq/overview.md. **Consistent.**

RFQ wire event types: consistent between api-contracts.md and feature 011 design.md. **Consistent.**

MatchingCommand size (72 bytes): consistent in architecture.md and api-contracts.md. **Consistent.**

---

## Inconsistencies Found

**I-1 — Feature 001 `_index.md`: AC count and derivation count stale**
- Stated: "21 acceptance criteria", "derivation Q&A (8 rows)"
- Actual: 26 ACs (AC-CLOB-01..26); 12 derivation rows
- Cause: ACs AC-CLOB-22..26 added by later review rounds

**I-2 — Feature 004 `_index.md`: AC count, pipeline step count, and component count stale**
- Stated: "25-step pipeline", "100 ACs", "14 components", "16 derivation rows"
- Actual: 128 ACs; 29 steps (steps 24a, 1a, 9a, 9b, 14a, 16a added); ~17 named components
- Cause: Multiple review rounds added rules (N-2F, P-PEG-1..4, notional guard) and associated ACs

**I-3 — Feature 005 `_index.md`: rule range omits S-05**
- Stated: "S-01..S-04, F-01..F-05 and F-12, E-01..E-03"
- Actual: S-01..S-05 (S-05 covers sequence number reset and ClOrdID registry)

**I-4 — Feature 006 `_index.md`: rule range severely understated**
- Stated: "Requirements D-01..D-05"
- Actual: D-01..D-19; 49 ACs (AC-MD-01..49)

**I-5 — Feature 007 `_index.md`: rule range severely understated**
- Stated: "Requirements F-08..F-09"
- Actual: F-08..F-15; 19 ACs (AC-ST-01..19)

**I-6 — Feature 009 `_index.md`: rule range understated**
- Stated: "Requirements P-01..P-10"
- Actual: P-01..P-17; 26 ACs including sub-ACs (AC-P-16a..f, AC-P-17a..e)

**I-7 — Feature 011 `_index.md`: AC count, derivation count, and component count stale**
- Stated: "58 acceptance criteria", "16 derivation rows", "12 components + 3 pluggable interfaces"
- Actual: 86 ACs; ~20 derivation rows; 13 components (PerQuoteExpiryMonitor and QuoteTypeEnforcer added)

**I-8 — Feature 010 rule identifier collision (BLOCKING)**
- Feature 010 requirements.md introduces rule "N-09" (structured logging) using the same identifier as NFR N-09 in constitution.md (latency budget).
- Recommendation: Rename observability rule to O-09 or LOG-1.

**I-9 — RFQ component overview omits two components and two rules**
- Components listed: 11 — omits PerQuoteExpiryMonitor and QuoteTypeEnforcer
- QuoteCollector responsibilities listed as "enforces Q-S-1..Q-S-4" — omits Q-S-5 and Q-S-6

---

## Broken References

**R-1 — java-conventions.md: broken relative path to domain-model.md**
- Written: `../../design/system/domain-model.md`
- Correct: `../../system-design/system/domain-model.md`
- Impact: Any tooling or reader following the relative link will get a 404 (old pre-restructure path)

---

## Stale Index Files

| File | Stale Content | Correct Value |
|------|--------------|---------------|
| `docs/system-design/system/_index.md` | "NFRs (N-01..N-09)" | N-01..N-10 |
| `docs/system-design/features/_index.md` | Status "Not Started" for features 001–011 and others | Reflect completion state per progress.md |
| `docs/system-design/features/001-clob-matching-engine/_index.md` | "21 ACs", "8 derivation rows" | 26 ACs, 12 derivation rows |
| `docs/system-design/features/004-pre-trade-checks/_index.md` | "25-step pipeline", "100 ACs", "14 components", "16 derivation rows" | 29 steps, 128 ACs, ~17 components |
| `docs/system-design/features/005-fix-session/_index.md` | "S-01..S-04" | S-01..S-05 |
| `docs/system-design/features/006-market-data/_index.md` | "D-01..D-05" | D-01..D-19, 49 ACs |
| `docs/system-design/features/007-stop-order-trigger/_index.md` | "F-08..F-09" | F-08..F-15, 19 ACs |
| `docs/system-design/features/009-persistence/_index.md` | "P-01..P-10" | P-01..P-17, 26 ACs |
| `docs/system-design/features/011-rfq-engine/_index.md` | "58 ACs", "16 derivation rows", "12 components" | 86 ACs, ~20 derivation rows, 13 components |
| `docs/system-design/components/rfq/overview.md` | 11 components, QuoteCollector enforces Q-S-1..4 | 13 components; Q-S-1..6 |

**Priority:**
- **Blocking**: I-8 (N-09 identifier collision — normative text has an ambiguous identifier)
- **High**: I-1, I-2, I-4, I-5, I-6, I-7 (stale index counts mislead future authors about scope)
- **Medium**: I-9, R-1 (stale component list could cause implementation drift; broken link)
- **Low**: stale "Not Started" status rows; omission of S-05 in feature 005 _index
