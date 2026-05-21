# Design Review: Cross-Document Consistency — 2026-03-18

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[`docs/system-design/features/_index.md`, `docs/system-design/features/001-clob-matching-engine/_index.md`] — AC count stale.** `_index.md` for feature 001 reads "27 ACs"; actual count in `requirements.md` is **30 rows** (AC-CLOB-28 through AC-CLOB-30 were added for pool-sizing WARN behaviour but the index was not updated). The feature's own `_index.md` (not just `features/_index.md`) says 27. Authoritative source: `requirements.md`. Fix: update both `_index.md` files to "30 ACs".

2. **[`docs/system-design/features/006-market-data/_index.md`, `docs/system-design/features/_index.md`] — AC count stale (two conflicting stale values).** `006/_index.md` reads "53 ACs (AC-MD-01..52)"; `features/_index.md` reads "56 ACs (AC-MD-01..56)"; actual unique ACs in `requirements.md` run through **AC-MD-57** (57 distinct criteria). Both index entries are stale; `requirements.md` is authoritative.

3. **[`docs/system-design/features/007-stop-order-trigger/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** Both files read "20 ACs (AC-ST-01..20)"; actual is **22 rows** (AC-ST-21 and AC-ST-22 were added for notional guard and cascade fan-out behaviour). Authoritative source: `requirements.md`.

4. **[`docs/system-design/features/009-persistence/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** Both files read "35 ACs"; actual is **44 total rows** (21 base-numbered ACs with extensive sub-letter variants: e.g. AC-P-07a/b/c, AC-P-17a/b/c/d, AC-P-18a/b/c/d, AC-P-19a/b/c/d/e, AC-P-20a/b/c). The "35" figure does not correspond to any counting method that can be reconciled with the file. Authoritative source: `requirements.md`.

5. **[`docs/system-design/features/011-rfq-engine/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** `features/_index.md` reads "87 ACs"; `011/_index.md` reads "87 ACs (AC-RFQ-01 through AC-RFQ-87)"; actual is **88 rows** (AC-RFQ-88 was added). Authoritative source: `requirements.md`.

6. **[`docs/system-design/features/004-pre-trade-checks/_index.md`] — Derivation row count stale.** The `_index.md` description reads "derivation Q&A (17 rows)"; the actual derivation notes table in `design.md` has **18 rows**. Authoritative source: `design.md`.

7. **[`docs/system-design/features/008-cancel-on-disconnect/_index.md`, `docs/system-design/features/_index.md`] — AC count description ambiguous.** Both say "10 ACs (AC-COD-01..10)"; actual table has **11 rows** because AC-COD-02 was expanded into sub-items AC-COD-02a and AC-COD-02b. The intended count (10 logical criteria) is defensible, but the physical row count is 11. Update to "11 AC rows (10 criteria, AC-COD-02 split into 02a/02b)" or renumber to avoid ambiguity.

8. **[`docs/system-design/features/013-marketdata-ha/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** Both read "16 ACs"; actual `requirements.md` has **17 rows** (AC-MDA-17 exists). Authoritative source: `requirements.md`.

9. **[`docs/system-design/features/014-session-ha/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** Both read "16 ACs"; actual `requirements.md` has **17 rows** (AC-SL-17 exists). Authoritative source: `requirements.md`.

10. **[`docs/system-design/features/015-audit-ha/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** `features/_index.md` reads "8 ACs"; actual `requirements.md` has **10 rows**. Authoritative source: `requirements.md`.

11. **[`docs/system-design/features/021-operator-admin-api/_index.md`, `docs/system-design/features/_index.md`] — AC count stale.** `features/_index.md` reads "28 ACs"; actual `requirements.md` has **30 rows** (AC-AD-29 and AC-AD-30 exist). Authoritative source: `requirements.md`.

12. **[`docs/system-design/components/rfq/overview.md`] — `PerQuoteExpiryMonitor` absent from internal structure table.** `feature 011/design.md` and `java-conventions.md` both include `PerQuoteExpiryMonitor` as a named class; `rfq/overview.md` internal structure table omits it (lists 12 components; the `rfq/_index.md` also says "12-component breakdown"). `feature 011/_index.md` says "13 components including QuoteTypeEnforcer". Authoritative source: `feature 011/design.md` (13 components). Fix: add `PerQuoteExpiryMonitor` row to `rfq/overview.md` table and update `rfq/_index.md` to "13-component breakdown".

13. **[`docs/tech-design/reference/java-conventions.md`] — `QuoteTypeEnforcer` absent.** `rfq/overview.md`, `feature 011/design.md`, and `feature 011/_index.md` all name `QuoteTypeEnforcer` as a component in `market-rfq`, but `java-conventions.md` §2 (market-rfq class table) does not list it. Authoritative source: `feature 011/design.md`. Fix: add `QuoteTypeEnforcer` row to the `market-rfq` table in `java-conventions.md`.

14. **[`docs/tech-design/reference/build-and-test.md`] — Broken relative link to ADR 010.** Two occurrences reference `../../design/system/decisions/010-sequencer.md`; the actual path relative to `docs/tech-design/reference/` is `../../system-design/system/decisions/010-sequencer.md`. The `docs/design/` directory does not exist.

15. **[`docs/tech-design/reference/java-conventions.md`] — Broken relative link to `domain-model.md`.** The file header references `../../design/system/domain-model.md`; the correct relative path is `../../system-design/system/domain-model.md`.

16. **[`docs/tech-design/reference/framework-patterns.md`] — `market.rfq.fix-port` and `market.rfq.quote-type.require-dealer-specification` absent from JDBC seed data.** The seed data block in `framework-patterns.md §6` does not include any `market.rfq.*` keys. These keys are authoritatively defined in `feature 011/design.md` JDBC seed. This is a condition (not blocking) because the two sources are meant to serve different purposes — `framework-patterns.md` shows the minimal core config, `feature 011/design.md` shows the RFQ-specific additions. If `framework-patterns.md` is intended to be a complete reference seed, add the missing RFQ keys.

17. **[`docs/system-design/features/_index.md`] — Status column reads "Not Started" for all features, contradicting `progress.md`.** `progress.md` records features 001–011 and 016 as "requirements and design complete", feature 017 and 023 similarly. `features/_index.md` lists all features as "Not Started". These statuses are stale. Authoritative source: `progress.md`. The status column in `features/_index.md` should reflect at minimum "Designed" for features with both `requirements.md` and `design.md` complete.

---

## Counts Verified

| Feature | `_index.md` AC count claimed | Actual AC row count | Match? |
|---------|------------------------------|---------------------|--------|
| 002-order-lifecycle | 19 | 19 | Yes |
| 003-ioc-fok-orders | 25 | 25 | Yes |
| 004-pre-trade-checks | 139 | 139 | Yes |
| 005-fix-session | 20 | 20 | Yes |
| 010-observability | 9 (AC-OB-01..09) | 9 | Yes |
| 012-matching-ha | 15 | 15 | Yes |
| 016-market-phases-auctions | 42 | 42 | Yes |
| 017-drop-copy | 16 | 16 | Yes |
| 020-kill-switch | 26 | 26 | Yes |
| 023-iceberg-orders | 27 | 27 | Yes |
| 024-minimum-quantity-orders | 24 | 24 | Yes |
| 027-rate-limiting | 30 | 30 | Yes |

**ADR index:** `decisions/_index.md` lists ADRs 001–012 and all 12 files (001–012) exist in the directory. No missing or extra entries.

**Feature 011 derivation table:** `011/_index.md` claims "20 rows"; actual table has 20 data rows. Correct.

**Feature 011 component count:** `011/_index.md` claims "13 components including QuoteTypeEnforcer + 3 pluggable interfaces"; `design.md` lists exactly 13 named components. Correct.

**Feature 004 component count:** `004/_index.md` claims "16 components"; exactly 16 `**-marked` component bullets present in `design.md`. Correct.

**Module names:** All files consistently use `market-api`, `market-transport`, `market-session`, `market-sequencer`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-app`. No obsolete name `market-engine` found anywhere.

**State names:** Order lifecycle states (`New`, `Partially Filled`, `Filled`, `Cancelled`, `Rejected`) are consistent across `domain-model.md`, `feature 002/requirements.md`, and `api-contracts.md`. RFQ session states (`OPEN`, `QUOTES_PRESENTED`, `NEGOTIATING`, `EXECUTED`, `EXPIRED`, `CANCELLED`) are consistent across `domain-model.md`, `feature 011/requirements.md`, and `rfq/overview.md`. Per-dealer quote states (`ACTIVE_INDICATIVE`, `ACTIVE_TRADEABLE`, `PASSED`, `WITHDRAWN`, `QUOTE_EXPIRED`, `COUNTERED`) are consistent across all files that name them.

**`tradingMode` values:** `ORDER`, `RFQ`, `BOTH` are used consistently in `constitution.md`, `domain-model.md`, `feature 011/requirements.md`, `feature 011/design.md`, and `rfq/overview.md`. Default value `ORDER` is consistently stated.

**FIX version:** All files consistently use FIX 4.4. `api-contracts.md` explicitly notes "Both the order-entry port and the market data port use FIX 4.4 (not FIX 4.2)." FIX 4.2 is mentioned only as a historical contrast in the `ExecType` mapping table and `ExecTransType` field note. No file incorrectly claims FIX 4.2 for any active message.

**`OrderCancelReject` (35=9) vs `ExecutionReport` (35=8):** These are not confused in any file. Cancel rejections consistently use 35=9; order state changes consistently use 35=8.

**Config keys cross-check:**
- `market.rfq.fix-port` — in `architecture.md` config table, in `feature 011/design.md` YAML and JDBC seed.
- `market.rfq.quote-type.require-dealer-specification` — in `architecture.md` config table, in `feature 011/design.md` YAML and JDBC seed. Name is consistent.
- `market.matching.cancel-replace-priority` — in `architecture.md`, `framework-patterns.md` JDBC seed, and `feature 001/requirements.md`. Values `RESET_ON_ANY_CHANGE` / `PRESERVE_ON_DECREASE_ONLY` consistent.
- `market.market-data.depth` — in `architecture.md`, `framework-patterns.md` YAML and JDBC seed, `ADR 007`.

---

## Inconsistencies Found

### AC Count Discrepancies

| Feature | Source A | Source A value | Source B | Source B value | Actual |
|---------|----------|----------------|----------|----------------|--------|
| 001 | `features/_index.md` | 27 ACs | `001/_index.md` | 27 ACs | 30 rows |
| 006 | `features/_index.md` | 56 ACs (AC-MD-01..56) | `006/_index.md` | 53 ACs (AC-MD-01..52) | 57 rows |
| 007 | `features/_index.md` | 20 ACs (AC-ST-01..20) | `007/_index.md` | 20 ACs | 22 rows |
| 008 | `features/_index.md` | 10 ACs | `008/_index.md` | 10 ACs | 11 rows |
| 009 | `features/_index.md` | 35 ACs | `009/_index.md` | 35 ACs | 44 rows |
| 011 | `features/_index.md` | 87 ACs | `011/_index.md` | 87 ACs | 88 rows |
| 013 | `features/_index.md` | 16 ACs | `013/_index.md` | 16 ACs | 17 rows |
| 014 | `features/_index.md` | 16 ACs | `014/_index.md` | 16 ACs | 17 rows |
| 015 | `features/_index.md` | 8 ACs | `015/_index.md` | 8 ACs | 10 rows |
| 021 | `features/_index.md` | 28 ACs | (no own _index.md count) | — | 30 rows |

Authoritative source for all: `requirements.md`.

### Component Inventory Discrepancy

- **`rfq/overview.md` vs `feature 011/design.md`:** `rfq/overview.md` lists 12 components in its internal structure table; `feature 011/design.md` lists 13 (adds `PerQuoteExpiryMonitor`). `rfq/_index.md` says "12-component breakdown" (matching overview), but `feature 011/_index.md` says "13 components". Recommended resolution: `feature 011/design.md` is the authoritative design source; add `PerQuoteExpiryMonitor` to `rfq/overview.md` and update `rfq/_index.md` to "13-component breakdown".

- **`java-conventions.md` market-rfq table vs `rfq/overview.md`:** `java-conventions.md` lists 15 classes: it includes `PerQuoteExpiryMonitor`, `RfqTimerCommandPublisher`, `RfqTimerStateTracker`, and `RfqLeaseHolder`, which are absent from `rfq/overview.md`. The overview legitimately omits HA-infrastructure classes (`RfqLeaseHolder`, `RfqTimerCommandPublisher`, `RfqTimerStateTracker`) because they are topology-B/C concerns documented elsewhere; however `PerQuoteExpiryMonitor` is a core functional component and should appear in both. `QuoteTypeEnforcer` appears in `rfq/overview.md` and `feature 011/design.md` but is absent from `java-conventions.md`. Resolution: add `QuoteTypeEnforcer` to the `market-rfq` table in `java-conventions.md`.

### Derivation Note Count Discrepancy

- **`feature 004/_index.md`:** claims "derivation Q&A (17 rows)"; actual table in `design.md` has 18 data rows. Update `_index.md` to "18 rows".

### Status Column Discrepancy

- **`docs/system-design/features/_index.md`:** all 22 features with `requirements.md`/`design.md` pairs are marked "Not Started". `docs/progress.md` records features 001–011, 016, 017, 023 as design-complete. Authoritative source: `progress.md`.

---

## Broken References

1. **`docs/tech-design/reference/build-and-test.md`** — Two occurrences of `../../design/system/decisions/010-sequencer.md`. The `docs/design/` directory does not exist; the correct path from `docs/tech-design/reference/` is `../../system-design/system/decisions/010-sequencer.md`.

2. **`docs/tech-design/reference/java-conventions.md`** — File header reference `../../design/system/domain-model.md` uses the same non-existent `docs/design/` path; correct path is `../../system-design/system/domain-model.md`.

---

## Stale Index Files

| File | Stale Content |
|------|---------------|
| `docs/system-design/features/_index.md` | AC counts for features 001, 006, 007, 008, 009, 011, 013, 014, 015, 021; status column "Not Started" for all 22 designed features |
| `docs/system-design/features/001-clob-matching-engine/_index.md` | Claims 27 ACs; actual is 30 |
| `docs/system-design/features/006-market-data/_index.md` | Claims "53 ACs (AC-MD-01..52)"; actual is 57 |
| `docs/system-design/features/007-stop-order-trigger/_index.md` | Claims "20 ACs (AC-ST-01..20)"; actual is 22 |
| `docs/system-design/features/008-cancel-on-disconnect/_index.md` | Claims "10 ACs (AC-COD-01..10)"; actual row count is 11 |
| `docs/system-design/features/009-persistence/_index.md` | Claims "35 ACs"; actual row count is 44 |
| `docs/system-design/features/011-rfq-engine/_index.md` | Claims "87 ACs"; actual is 88 |
| `docs/system-design/features/013-marketdata-ha/_index.md` | Claims "16 ACs"; actual is 17 |
| `docs/system-design/features/014-session-ha/_index.md` | Claims "16 ACs"; actual is 17 (AC-SL-17 present) |
| `docs/system-design/features/015-audit-ha/_index.md` | Claims "8 ACs"; actual is 10 |
| `docs/system-design/features/004-pre-trade-checks/_index.md` | Claims "derivation Q&A (17 rows)"; actual is 18 |
| `docs/system-design/components/rfq/_index.md` | Claims "12-component breakdown"; should be 13 (missing `PerQuoteExpiryMonitor`) |
