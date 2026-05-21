# Design Review: Cross-Document Consistency — 2026-03-21

> Reviewer: agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. [`docs/system-design/features/007-stop-order-trigger/_index.md`, `docs/system-design/features/_index.md`] Feature 007 `_index.md` claims "22 ACs (AC-ST-01..22)" but `requirements.md` contains 23 acceptance criteria (AC-ST-01 through AC-ST-23). The parent `features/_index.md` repeats this as "22 ACs (AC-ST-01..22)". Both should be updated to "23 ACs (AC-ST-01..23)". The requirements file is authoritative.

2. [`docs/system-design/features/011-rfq-engine/_index.md`, `docs/system-design/features/_index.md`] Feature 011 `_index.md` claims "89 ACs (AC-RFQ-01..88 plus AC-RFQ-54a)" but `requirements.md` contains 91 acceptance criteria: AC-RFQ-01..88, AC-RFQ-54a, AC-RFQ-89, and AC-RFQ-90. Both files should be updated to "91 ACs (AC-RFQ-01..90 plus AC-RFQ-54a)". The requirements file is authoritative.

3. [`docs/system-design/features/004-pre-trade-checks/_index.md`, `docs/system-design/features/_index.md`] Feature 004 `_index.md` claims "139 ACs" but `requirements.md` contains 140 (AC-PT-01 through AC-PT-134 with no gaps). Both files should be updated to "140 ACs". The requirements file is authoritative.

4. [`docs/system-design/features/009-persistence/_index.md` vs `docs/system-design/features/_index.md`] The feature-level `009/_index.md` claims "45 ACs" while the parent `features/_index.md` claims "44 ACs"; actual count in `requirements.md` is 44 (AC-P- entries, 44 total). The `009/_index.md` should be corrected from "45 ACs" to "44 ACs" to match the actual count and the parent index. The requirements file is authoritative.

5. [`docs/system-design/system/architecture.md` §3.5a, `docs/system-design/system/constitution.md`] Section 3.5a in `architecture.md` is titled "Kill Switch Signal Path (NFR N-10 — operator kill switch ≤1 s)". However, constitution.md N-10 is "RFQ GC impact" — not a kill switch latency NFR. No NFR in constitution.md covers the kill switch ≤1 s bound. The section title in `architecture.md` should drop the "(NFR N-10)" label. If a formal ≤1 s kill switch latency NFR is desired, it should be added to constitution.md with the next available NFR number. `constitution.md` is authoritative for NFR numbering.

6. [`docs/system-design/system/architecture.md` §5.9, `docs/tech-design/reference/framework-patterns.md`] Architecture config table lists key `market.metrics.reporting-interval-ms` with default `1000`. `framework-patterns.md` shows `@Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")` — a different key name and unit. The Java binding in `framework-patterns.md` is the implementation source of truth. Architecture §5.9 should be corrected to `market.metrics.reporting-interval-seconds` with default `10`.

7. [`docs/system-design/system/_index.md`] The `architecture.md` description reads "eight data-flow diagrams". The file now contains 23 numbered data-flow sections (§3.1–§3.20 plus §3.3a, §3.5a, §3.9a). The description should be updated to remove the stale count. The architecture file itself is authoritative.

8. [`docs/system-design/components/_index.md`] The sequencer row links to `[sequencer/](sequencer/)` (bare directory). Every other row in the same table uses an explicit `_index.md` link (e.g. `[domain-api/](domain-api/_index.md)`). The link should be updated to `[sequencer/](sequencer/_index.md)` for consistency.

---

## Counts Verified

**AC Counts:**

| Feature | `_index.md` count | Actual count in `requirements.md` | Match? |
|---------|------------------|----------------------------------|--------|
| 001-clob-matching-engine | 30 (AC-CLOB-01..30) | 30 | Yes |
| 002-order-lifecycle | 19 | 19 | Yes |
| 003-ioc-fok-orders | 25 (AC-IOC-01..10, AC-FOK-01..15) | 25 | Yes |
| 004-pre-trade-checks | 139 | 140 | No — Condition 3 |
| 005-fix-session | 20 (AC-FS-01..20) | 20 | Yes |
| 006-market-data | 57 (AC-MD-01..57) | 57 | Yes |
| 007-stop-order-trigger | 22 (AC-ST-01..22) | 23 | No — Condition 1 |
| 008-cancel-on-disconnect | 11 (AC-COD-01..10 with 02a/02b) | 11 | Yes |
| 009-persistence | `_index.md`=45, `features/_index.md`=44 | 44 | Inconsistent — Condition 4 |
| 010-observability | 9 (AC-OB-01..09) | 9 | Yes |
| 011-rfq-engine | 89 (AC-RFQ-01..88 plus AC-RFQ-54a) | 91 | No — Condition 2 |

**ADR count:** `decisions/_index.md` lists ADRs 001–012; actual filesystem contains exactly 12 ADR files. Consistent.

**Component count:** `components/_index.md` lists 9 components; 9 corresponding subfolders with `overview.md` files exist. Consistent.

**NFR count:** `system/_index.md` claims "NFRs (N-01..N-10)"; `constitution.md` contains exactly 10 NFRs. Consistent.

**Success criteria count:** `system/_index.md` claims "17 success criteria"; `constitution.md` contains exactly 17 rows. Consistent.

**Feature 001 derivation notes:** `001/_index.md` states "derivation Q&A (12 rows)"; `design.md` contains exactly 12 data rows in the Derivation Notes table. Consistent.

---

## Inconsistencies Found

**1. Feature 007 AC count (AC-ST-23 missing from index files)**
- `docs/system-design/features/007-stop-order-trigger/_index.md`: "22 ACs (AC-ST-01..22)"
- `docs/system-design/features/_index.md`: "22 ACs (AC-ST-01..22)"
- `docs/system-design/features/007-stop-order-trigger/requirements.md`: 23 ACs (last entry AC-ST-23)
- Resolution: Update both index files to "23 ACs (AC-ST-01..23)".

**2. Feature 011 AC count (AC-RFQ-89 and AC-RFQ-90 missing from index files)**
- `docs/system-design/features/011-rfq-engine/_index.md`: "89 ACs (AC-RFQ-01..88 plus AC-RFQ-54a)"
- `docs/system-design/features/_index.md`: "89 ACs (AC-RFQ-01..88 plus AC-RFQ-54a)"
- `docs/system-design/features/011-rfq-engine/requirements.md`: 91 ACs (01..88, 54a, 89, 90)
- Resolution: Update both index files to "91 ACs (AC-RFQ-01..90 plus AC-RFQ-54a)".

**3. Feature 004 AC count off by one**
- `docs/system-design/features/004-pre-trade-checks/_index.md`: "139 ACs"
- `docs/system-design/features/_index.md`: "139 ACs"
- `docs/system-design/features/004-pre-trade-checks/requirements.md`: 140 ACs (AC-PT-01..AC-PT-134)
- Resolution: Update both index files to "140 ACs".

**4. Feature 009 AC count split between its own `_index.md` and parent**
- `docs/system-design/features/009-persistence/_index.md`: "45 ACs"
- `docs/system-design/features/_index.md`: "44 ACs"
- `docs/system-design/features/009-persistence/requirements.md`: 44 AC-P- entries
- Resolution: Correct `009/_index.md` to "44 ACs".

**5. Architecture §3.5a references N-10 for wrong NFR**
- `docs/system-design/system/architecture.md` §3.5a title: "Kill Switch Signal Path (NFR N-10 — operator kill switch ≤1 s)"
- `docs/system-design/system/constitution.md` N-10: "RFQ GC impact"
- Resolution: Remove "(NFR N-10)" from the §3.5a section title. If a kill switch latency NFR is needed, add it to constitution.md.

**6. `market.metrics.reporting-interval-ms` vs `reporting-interval-seconds`**
- `docs/system-design/system/architecture.md` §5.9: `market.metrics.reporting-interval-ms`, default `1000`
- `docs/tech-design/reference/framework-patterns.md`: `market.metrics.reporting-interval-seconds`, default `10`
- Resolution: Update architecture §5.9 to use `market.metrics.reporting-interval-seconds` with default `10`.

**7. Stale "eight data-flow diagrams" in `system/_index.md`**
- `docs/system-design/system/_index.md`: "eight data-flow diagrams"
- `docs/system-design/system/architecture.md`: 23 numbered flow sections
- Resolution: Remove the specific count from the description.

**8. Inconsistent link format for sequencer in `components/_index.md`**
- `docs/system-design/components/_index.md`: sequencer row uses `[sequencer/](sequencer/)`
- All other rows use explicit `subfolder/_index.md` links
- Resolution: Change to `[sequencer/](sequencer/_index.md)`.

---

## Broken References

None found. Specific checks performed:

- All ADR cross-references in `architecture.md` resolve to existing files in `docs/system-design/system/decisions/`.
- All feature cross-references in `design.md` files (e.g. Feature 001 referencing Feature 007 design.md, Feature 009 referencing P-17d) point to rules that exist in the respective `requirements.md` files.
- `session-layer/overview.md` reference to "api-contracts.md §7" (ExecutionReportBuilder translation steps) — section exists.
- `session-layer/overview.md` reference to "ADR 012" — file `decisions/012-reference-price-persistence.md` exists.
- `architecture.md` references to feature HA files (012, 013, 014, 015) — all exist.
- `api-contracts.md` references to `features/006-market-data/design.md`, `features/017-drop-copy/design.md`, `features/023-iceberg-orders/requirements.md` — all exist.
- `java-conventions.md` Appendix reference to "build-and-test.md §6" — that Queue Sizing Rationale section exists.
- `build-and-test.md` reference to "ADR 010" — exists.
- `decisions/_index.md` lists exactly the 12 ADRs that exist on disk (001–012).

---

## Stale Index Files

| File | Issue |
|------|-------|
| `docs/system-design/features/007-stop-order-trigger/_index.md` | AC count "22" is one short of actual 23 |
| `docs/system-design/features/011-rfq-engine/_index.md` | AC count "89" is two short of actual 91 |
| `docs/system-design/features/004-pre-trade-checks/_index.md` | AC count "139" is one short of actual 140 |
| `docs/system-design/features/009-persistence/_index.md` | AC count "45" should be "44" (over-counts by one) |
| `docs/system-design/features/_index.md` | AC counts for features 004, 007, 009, and 011 repeat the errors from their respective `_index.md` files |
| `docs/system-design/system/_index.md` | "eight data-flow diagrams" is stale; architecture.md now has 23 numbered flow sections |
| `docs/system-design/components/_index.md` | Sequencer link uses bare directory reference instead of `_index.md` link |
