# Design Review: Cross-Document Consistency — 2026-04-03

> Reviewer: .ai/agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[`004-pre-trade-checks/_index.md` and `features/_index.md` vs `requirements.md`]** Both index files state "153 ACs" but `requirements.md` contains 162 rows matching `^| AC-PT-`. The additional 9 ACs were added (covering RF-N-3/RF-N-4 dealer checks, AC-PT-129..AC-PT-137) without updating the index counts. `requirements.md` is authoritative.

2. **[`007-stop-order-trigger/_index.md` and `features/_index.md` vs `requirements.md`]** Both index files state "25 ACs (AC-ST-01..25)" but `requirements.md` contains 31 rows (`AC-ST-01..AC-ST-31`). Six additional ACs (`AC-ST-26..AC-ST-31`) were added for DEFERRED mode and INLINE comparison tests without updating the index. `requirements.md` is authoritative.

3. **[`011-rfq-engine/_index.md` vs `requirements.md`]** The `_index.md` states "106 ACs" — two additional ACs were added (`AC-RFQ-89a` and `AC-RFQ-89b`) without updating the index, giving 108 actual rows. The count should be 108.

4. **[`011-rfq-engine/design.md` JDBC seed vs `architecture.md` §5.10]** The JDBC seed in `design.md` contains `INSERT INTO market_config_properties VALUES ('market.rfq.quantity-matching', 'false')`. Architecture §5.10 defines `market.rfq.quantity-matching` as an enum (`EXACT`, `DEALER_QUANTITY`, `MINIMUM`; default `EXACT`). The value `'false'` is not a valid enum value. The JDBC seed value should be `'EXACT'`. `architecture.md` is authoritative on valid values.

5. **[`011-rfq-engine/design.md` WARN text vs `requirements.md` WARN text]** The startup WARN for `AUTO_BEST + DEALER_QUANTITY` differs between the two files. `design.md` recommends `"Consider quantity-matching=FULL_OR_NOTHING or REQUESTER_QUANTITY"` — both of which are **not valid enum values**. `requirements.md` correctly says `"Consider quantity-matching=EXACT"`. `requirements.md` is authoritative; `design.md` must be corrected.

6. **[`components/rfq/_index.md` vs `011-rfq-engine/_index.md`]** `rfq/_index.md` describes "13-component breakdown" (`overview.md` §4 Internal Structure has 13 rows). `011-rfq-engine/_index.md` says "14 components" (design.md adds `RfqProcessorPool` as the 14th). `RfqProcessorPool` is present in `java-conventions.md` and `design.md` but absent from `overview.md` §4. The `rfq/_index.md` and `rfq/overview.md` should be updated to include `RfqProcessorPool`.

7. **[`constitution.md` N-11 vs `architecture.md`]** N-11 links to `architecture.md §3.9`. The sequencer RPO discussion is in §3.9a ("Sequencer Rolling Update (Topology B/C)"), not §3.9. The reference should point to `architecture.md §3.9a`.

8. **[`system/_index.md` vs `architecture.md`]** The `_index.md` describes `architecture.md` as containing "24 data-flow diagrams (§3.1–§3.15, including §3.6a)". `architecture.md` now has 25 subsections through §3.20 with 33 mermaid diagrams. The description is stale.

9. **[`features/_index.md` link formats]** Features 001–016 link to their per-feature `_index.md` file; features 017–029 link only to the directory (and use `README.md` internally). Cosmetic inconsistency in naming convention.

10. **[`CLAUDE.md` module table]** `market-admin` described as "Admin REST API — kill switch, halt, participant management, runtime config reload." Should include "FIX 4.4 admin session" alongside REST per Feature 021.

---

## Counts Verified

| Feature | `_index.md` count | Actual count | Verdict |
|---------|------------------|--------------|---------|
| 001-clob-matching-engine | 30 ACs (AC-CLOB-01..30) | 30 | MATCH |
| 002-order-lifecycle | 21 ACs | 21 | MATCH |
| 003-ioc-fok-orders | 26 ACs (AC-IOC-01..10, AC-FOK-01..16) | 26 | MATCH |
| 004-pre-trade-checks | 153 ACs | 162 | MISMATCH (Condition 1) |
| 005-fix-session | 26 ACs (AC-FS-01..26) | 26 | MATCH |
| 006-market-data | 57 ACs (AC-MD-01..57) | 57 | MATCH |
| 007-stop-order-trigger | 25 ACs (AC-ST-01..25) | 31 | MISMATCH (Condition 2) |
| 008-cancel-on-disconnect | 13 ACs (AC-COD-01, 02a, 02b, 03..12) | 13 | MATCH |
| 009-persistence | 47 ACs | 47 | MATCH |
| 010-observability | 9 ACs (AC-OB-01..09) | 9 | MATCH |
| 011-rfq-engine | 106 ACs | 108 | MISMATCH (Condition 3) |

Additional counts verified:
- Feature 001 design.md "12 rows" derivation notes: confirmed 12. MATCH.
- Feature 004 design.md "16 components": confirmed 16. MATCH.
- Feature 011 design.md "20 rows" derivation notes: confirmed 20. MATCH.
- Feature 011 design.md "14 components + 3 pluggable interfaces": confirmed 14 + 3. MATCH (but rfq/overview.md lists only 13 — see Condition 6).
- matching-layer/overview.md "12-component breakdown": confirmed 12. MATCH.
- constitution.md "17 success criteria": confirmed 17. MATCH.
- constitution.md "N-01..N-11": confirmed 11 NFRs. MATCH.
- decisions/_index.md "ADRs 001–013": confirmed 13 ADR files present. MATCH.

---

## Inconsistencies Found

**1. `market.rfq.quantity-matching` JDBC seed value**
- `design.md` JDBC seed: `'false'`
- `architecture.md` §5.10: enum `EXACT | DEALER_QUANTITY | MINIMUM`, default `EXACT`
- Resolution: Change seed value to `'EXACT'`.

**2. AUTO_BEST + DEALER_QUANTITY WARN message text**
- `design.md`: recommends `quantity-matching=FULL_OR_NOTHING or REQUESTER_QUANTITY` (non-existent values)
- `requirements.md`: recommends `quantity-matching=EXACT` (correct)
- Resolution: `design.md` must be corrected.

**3. constitution.md N-11 section reference**
- N-11: links to `architecture.md §3.9`
- Actual: §3.9 = "Matching-Layer Rolling Update"; §3.9a = "Sequencer Rolling Update"
- Resolution: Change to `architecture.md §3.9a`.

**4. RFQ component count**
- `rfq/_index.md`: "13-component breakdown"
- `011-rfq-engine/_index.md` and `design.md`: "14 components" (includes `RfqProcessorPool`)
- Resolution: Add `RfqProcessorPool` to `rfq/overview.md` §4 and update count.

---

## Broken References

None found. All rule IDs, ADR cross-references, FIX message types, and section references resolve correctly (with the one section-number precision issue noted in Condition 7). FIX version is consistently stated as FIX 4.4 throughout.

---

## Stale Index Files

- `system/_index.md` — architecture diagram count and section range stale (Condition 8)
- `004-pre-trade-checks/_index.md` — AC count stale (Condition 1)
- `007-stop-order-trigger/_index.md` — AC count stale (Condition 2)
- `011-rfq-engine/_index.md` — AC count stale (Condition 3)
- `components/rfq/_index.md` — component count stale (Condition 6)
- `features/_index.md` — link format inconsistency for features 017–029 (Condition 9)
