# Design Review: Cross-Document Consistency — 2026-03-27

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **Feature 002 `_index.md`** (`docs/system-design/features/002-order-lifecycle/_index.md`) claims "19 acceptance criteria" but `requirements.md` contains 21 (AC-OL-01..21). The global `_features/_index.md` correctly states 21. **Authoritative source:** `requirements.md`.

2. **Feature 003 `_index.md`** (`docs/system-design/features/003-ioc-fok-orders/_index.md`) claims "25 acceptance criteria (AC-IOC-01..10, AC-FOK-01..15)" but `requirements.md` contains 26 — AC-FOK-16 was added. The global `_features/_index.md` correctly states 26. **Authoritative source:** `requirements.md`.

3. **Feature 004 `_index.md`** (`docs/system-design/features/004-pre-trade-checks/_index.md`) claims "139 acceptance criteria" but `requirements.md` contains 153 (AC-PT-01..153). The global `_features/_index.md` correctly states 153. **Authoritative source:** `requirements.md`.

4. **Feature 005 `_index.md`** (`docs/system-design/features/005-fix-session/_index.md`) claims "20 ACs (AC-FS-01..20)" but `requirements.md` contains 26 (AC-FS-01..26). The global `_features/_index.md` correctly states 26. **Authoritative source:** `requirements.md`.

5. **Feature 007 — AC count and rule range:** The global `_features/_index.md` claims "23 ACs (AC-ST-01..23)" but `requirements.md` contains 25 (AC-ST-01..25). The feature-level `_index.md` also only describes rules "F-08..F-09" while `requirements.md` contains F-08 through F-15. **Authoritative source:** `requirements.md` (25 ACs; rules F-08..F-15).

6. **Feature 009 `_index.md`** (`docs/system-design/features/009-persistence/_index.md`) claims "44 ACs" but `requirements.md` contains 47. The global `_features/_index.md` correctly states 47. **Authoritative source:** `requirements.md`.

7. **Feature 011 — AC count:** The feature `_index.md` claims "89 acceptance criteria (AC-RFQ-01..88 plus AC-RFQ-54a)" but `requirements.md` contains 106 total (AC-RFQ-01..99 plus lettered variants 13a, 13b, 29a, 29b, 54a, 55a, 55b). The global `_features/_index.md` correctly states 106 but its enumeration description omits AC-RFQ-96..99 ("89..95" should be "89..99"). **Authoritative source:** `requirements.md`.

8. **Feature 011 — component count:** The feature `_index.md` describes the design.md as "13 components including QuoteTypeEnforcer + 3 pluggable interfaces" but `design.md` names 14 components (`RfqProcessorPool` was added). **Authoritative source:** `design.md` (14 components + 3 pluggable interfaces).

9. **RFQ component `_index.md`** (`docs/system-design/components/rfq/_index.md`) claims the overview.md has a "12-component breakdown" but `overview.md` lists 13 components. **Authoritative source:** `overview.md` (13 components).

---

## Counts Verified

| Item | Claimed | Actual | Status |
|------|---------|--------|--------|
| Feature 001 ACs | 30 | 30 | ✓ |
| Feature 006 ACs | 57 | 57 | ✓ |
| Feature 008 ACs | 13 | 13 | ✓ |
| Feature 010 ACs | 9 | 9 | ✓ |
| Feature 001 derivation notes | 12 rows | 12 rows | ✓ |
| Feature 004 derivation notes | 17 rows | 17 rows | ✓ |
| Feature 004 implementation components | 16 components | 16 | ✓ |
| Feature 011 derivation notes | 20 rows | 20 rows | ✓ |

---

## Inconsistencies Found

**Feature 002 — AC count:**
- `002-order-lifecycle/_index.md`: 19
- `002-order-lifecycle/requirements.md` (actual): 21 (AC-OL-01..21)
- `features/_index.md`: 21 ✓
- Resolution: update the feature `_index.md` to "21 acceptance criteria"

**Feature 003 — AC count:**
- `003-ioc-fok-orders/_index.md`: "25 acceptance criteria (AC-IOC-01..10, AC-FOK-01..15)"
- `003-ioc-fok-orders/requirements.md` (actual): 26 (AC-IOC-01..10 + AC-FOK-01..16)
- `features/_index.md`: 26 ✓
- Resolution: update the feature `_index.md` to "26 acceptance criteria (AC-IOC-01..10, AC-FOK-01..16)"

**Feature 004 — AC count:**
- `004-pre-trade-checks/_index.md`: "139 acceptance criteria"
- `004-pre-trade-checks/requirements.md` (actual): 153
- `features/_index.md`: "153 ACs" ✓
- Resolution: update the feature `_index.md` to "153 acceptance criteria"

**Feature 005 — AC count:**
- `005-fix-session/_index.md`: "20 ACs (AC-FS-01..20)"
- `005-fix-session/requirements.md` (actual): 26 (AC-FS-01..26)
- `features/_index.md`: "26 ACs (AC-FS-01..26)" ✓
- Resolution: update the feature `_index.md` to "26 ACs (AC-FS-01..26)"

**Feature 007 — AC count and rule range:**
- `007-stop-order-trigger/_index.md`: describes only "F-08..F-09"; no AC count stated
- `007-stop-order-trigger/requirements.md` (actual): rules F-08..F-15, 25 ACs (AC-ST-01..25)
- `features/_index.md`: "23 ACs (AC-ST-01..23)"
- Resolution: (a) update feature `_index.md` to reflect rules F-08..F-15 and 25 ACs; (b) update global `features/_index.md` from "23 ACs (AC-ST-01..23)" to "25 ACs (AC-ST-01..25)"

**Feature 009 — AC count:**
- `009-persistence/_index.md`: "44 ACs"
- `009-persistence/requirements.md` (actual): 47
- `features/_index.md`: "47 ACs" ✓
- Resolution: update the feature `_index.md` to "47 ACs"

**Feature 011 — AC count:**
- `011-rfq-engine/_index.md`: "89 acceptance criteria (AC-RFQ-01..88 plus AC-RFQ-54a)"
- `011-rfq-engine/requirements.md` (actual): 106 (AC-RFQ-01..99 + 13a, 13b, 29a, 29b, 54a, 55a, 55b)
- `features/_index.md`: "106 ACs (AC-RFQ-01..88 plus AC-RFQ-13a, 13b, 29a, 29b, 54a, 55a, 55b, 89..95)" — partially stale (misses 96..99)
- Resolution: update feature `_index.md` to "106 ACs"; update global `features/_index.md` enumeration to include AC-RFQ-96..99

**Feature 011 — component count:**
- `011-rfq-engine/_index.md`: "13 components including QuoteTypeEnforcer + 3 pluggable interfaces"
- `011-rfq-engine/design.md` (actual): 14 named components (`RfqProcessorPool` added)
- Resolution: update feature `_index.md` to "14 components + 3 pluggable interfaces"

**RFQ component `_index.md` — component count:**
- `docs/system-design/components/rfq/_index.md`: "12-component breakdown"
- `docs/system-design/components/rfq/overview.md` (actual): 13 components
- Resolution: update component `_index.md` to "13-component breakdown"

---

## Broken References

None found. All rule IDs referenced in `design.md` files exist in their respective `requirements.md` files. All ADR cross-references to `java-conventions.md` sections and component overviews resolve correctly. All FIX message types mentioned in feature requirements are present in `api-contracts.md`. The ADR `_index.md` lists exactly the 13 ADR files present on disk (001–013). Module names are spelled consistently across `CLAUDE.md`, `build-and-test.md`, ADRs, and component overviews; the obsolete name `market-engine` appears only in archive files.

---

## Stale Index Files

| File | Stale Claim | Correct Value |
|------|-------------|---------------|
| `features/002-order-lifecycle/_index.md` | "19 acceptance criteria" | 21 |
| `features/003-ioc-fok-orders/_index.md` | "25 ACs (AC-IOC-01..10, AC-FOK-01..15)" | 26 (AC-FOK-16 added) |
| `features/004-pre-trade-checks/_index.md` | "139 acceptance criteria" | 153 |
| `features/005-fix-session/_index.md` | "20 ACs (AC-FS-01..20)" | 26 (AC-FS-01..26) |
| `features/007-stop-order-trigger/_index.md` | rules "F-08..F-09" only; no AC count | Rules F-08..F-15; 25 ACs |
| `features/009-persistence/_index.md` | "44 ACs" | 47 |
| `features/011-rfq-engine/_index.md` | "89 ACs"; "13 components" | 106 ACs; 14 components |
| `features/_index.md` | Feature 007: "23 ACs (AC-ST-01..23)"; Feature 011 AC enumeration missing 96..99 | Feature 007: 25 ACs; Feature 011: add AC-RFQ-96..99 |
| `components/rfq/_index.md` | "12-component breakdown" | 13 components |
