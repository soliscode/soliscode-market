# Design Review: Consistency — 2026-05-18

> Reviewer: .ai/agents/system-review/consistency-checker.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **design.md §7.1 — Fictitious encoder class name `MdMessageEncoder`**
   - `design.md` (line ~278): *"F-026's `MdMessageEncoder.encodeIncrementalRefresh` (and equivalents for snapshot, trade, security-status)"*
   - Authoritative source (tech-design for F-026): F-026's encoder classes are `DeltaEncoder` (for `35=X` bodies) and `SnapshotEncoder` (for `35=W` bodies). There is no `MdMessageEncoder` in any F-026 document.
   - Fix: replace `MdMessageEncoder.encodeIncrementalRefresh` with `DeltaEncoder.encode` and `SnapshotEncoder.encode`.

2. **design.md §7.2 — Fictitious writer-pool class name `MarketDataExecutorService`**
   - `design.md` (table row "Writer thread pool (`MarketDataExecutorService`)"): No such class exists in F-026 documentation.
   - Authoritative source: F-026 tech-design identifies the per-subscriber write path as `IoThread` (and the fan-out coordinator as `IoDispatcher`).
   - Fix: replace `MarketDataExecutorService` with `IoThread pool` (or the exact class name `IoThread`).

3. **design.md §10 — Performance target cites wrong source for ~14 ms p99**
   - `design.md` line ~476: *"≤ F-026 baseline (~5–10 ms p50 / ~14 ms p99 per F-037's `_index.md` reference)"*
   - `F-037/_index.md` mentions only "~5–10 ms p50"; the ~14 ms p99 figure appears in `F-037/design.md §10` performance table. The `_index.md` is the incorrect citation.
   - Fix: change citation to *"per F-037's `design.md §10` reference"*.

4. **requirements.md §Dependencies — Wrong path for Feature 014**
   - `requirements.md` line ~282: `[Feature 014 — Session-Layer Recovery](../014-session-layer-recovery/_index.md)`
   - Actual directory is `014-session-ha/`, not `014-session-layer-recovery/`. The same broken path exists in F-037 and was copied into F-038.
   - Fix: change link to `../014-session-ha/_index.md`. (Note: the feature name "Session-Layer Recovery" may also need updating to match the `_index.md` title in that directory.)

5. **requirements.md §Dependencies — Wrong path and number for Feature 015 (Config Service)**
   - `requirements.md` line ~283: `[Feature 015 — Config Service](../015-config-service/_index.md)`
   - Feature 015 is `015-audit-ha` (Audit Layer High Availability). The Config Service is Feature 031, implemented under `docs/tech-design/features/031-config-service.md` with no system-design directory yet. The same broken reference exists in F-037.
   - Fix: either remove the F-015/031 dependency row (Config Service has no `_index.md` to link to yet) or update the feature number and name to F-031 and use a plain-text reference until a system-design directory exists.

6. **design.md §5.2 — Incorrect source attribution for `DepthCacheSnapshotProvider`**
   - `design.md` (table row for `DepthCacheStore` + `DepthCacheSnapshotProvider`): *"Source: F-006 / T-0104"*
   - T-0104 is tagged as F-037 in BOARD-DONE.md; the component lives in `market-marketdata` added as part of F-037 Phase 2. Attributing it to F-006 is misleading.
   - Fix: change source column to `F-037 / T-0104`.

7. **requirements.md FMP-5 — "SecurityStatus" vs "SecurityStateEvent" naming inconsistency**
   - FMP-5 (requirements.md line ~34): *"inbound `BookChanged` / `BookDelta` / `Trade` / `SecurityStatus` notifications"*
   - design.md §4.4 and §4.8 correctly use the matching-layer event type name `SecurityStateEvent` throughout.
   - Fix: change FMP-5 in requirements.md to *"BookChanged / BookDelta / Trade / SecurityStateEvent"* to match the matching-layer event taxonomy used everywhere else.

8. **design.md §3 ("D-06") — Wrong attribution of serialize-once rule**
   - `design.md` (Derivation Notes row, line ~53): *"preserves F-026's serialize-once invariant (D-06)"*; and line ~477: *"Matches F-037 PLG-5 / F-026 D-06 encode-cost budget"*
   - Rule D-06 (Serialize-Once Encoding) is defined in **Feature 006** requirements, not Feature 026. F-026's design.md correctly says it is "a direct extension of Feature 006 Rule D-06". F-038 mislabels it as "F-026 D-06".
   - Fix: change both instances to "F-006 Rule D-06".

9. **features `_index.md` — F-037 and F-038 are absent**
   - `docs/system-design/features/_index.md` lists features through F-034 only. F-035, F-036, F-037, and F-038 directories exist on disk but have no entry.
   - Fix: add rows for F-035 through F-038 (and any between) to the index table. The F-038 row should note status "Design complete — implementation pending."

---

## Blocking Issues

None. No rule ID referenced in design.md points to a non-existent rule in requirements.md; no two rules contradict each other on observable behaviour; no component named in the design is wholly absent from the implementation guide in a way that would cause an implementer to build the wrong thing.

---

## Counts Verified

- **Acceptance criteria**: requirements.md defines exactly 20 ACs (AC-1 through AC-20). All 20 are referenced in design.md §12 phasing. No duplicates.
- **Rule groups**: FMP (8), EXT (7), DIA (7), SUB (6), DIC (7), MIG (4), OBS (5) = 44 rules total. Every rule ID referenced in design.md resolves to a rule defined in requirements.md. DIA-6 is defined in requirements but not cited by ID in design.md; it is addressed implicitly in the out-of-scope list (§2) and the boot-sequence flow (§8.5 note). This is a condition, not a blocker.
- **F-037 PLG-rule mirror claims**: FMP-2 ↔ PLG-2 (ServiceLoader), FMP-3 ↔ PLG-3 ((formatId, schemaVersion) identity pair, duplicate → boot-fail), FMP-6 ↔ PLG-6 (plugin isolation, catch-exceptions, continue to others), OBS-2 ↔ F-037's MD-PLUGIN-DEGRADED pattern — all structurally accurate. FMP-4 explicitly and correctly notes its deliberate divergence from PLG-4 (FIX plugins are not channel-owning).
- **T-0104 `DepthCacheSnapshotProvider` threading claims**: design §5.2 correctly states each FIX session thread holds its own `DepthCacheSnapshotProvider` instance, matching T-0104's "flyweight-not-shared contract" (per BOARD-DONE.md). The seq-lock retry semantics for concurrent readers are consistent with T-0104's implementation (odd/even `generation` field on `DepthCacheEntry`, retry loop with `Thread.onSpinWait()`).
- **Configuration namespace**: `market.md-fix.*` is consistent with `market.md-sbe.*` (F-037) and `market.market-data.*` (F-026). `market.md-fix.sessions.<senderCompId>.format-id` is a parallel namespace to `market.sessions[].client-comp-id` (F-005), not an extension of it — the design's language "extending F-005's session config" is architecturally accurate (a new key per session, consulted alongside F-005's existing session config) even though the config key lives in a different namespace root.
- **F-026 strangler-fig claim ("byte-identical")**: F-026's requirements confirm FIX 4.4 only, the serialize-once body pattern, and the per-session framing step; F-038's claim that the plugin replaces only the body encoder leaving framing, coalesce, writer pool, MDReqID substitution, and entitlement model untouched is accurate against F-026's design.
- **F-038 actuator endpoint (`md.fix.plugins`) vs F-037 (`md.plugins`)**: two distinct namespaces for two distinct subsystems — not an inconsistency.

---

## Inconsistencies Found

| # | File A (stated) | File B (stated) | Resolution |
|---|-----------------|-----------------|------------|
| 1 | `design.md §7.1`: encoder class `MdMessageEncoder` | `tech-design/features/026-incremental-market-data.md`: classes are `DeltaEncoder` and `SnapshotEncoder` | F-026 tech-design is authoritative |
| 2 | `design.md §7.2`: writer pool `MarketDataExecutorService` | `tech-design/features/026-incremental-market-data.md`: `IoThread` pool | F-026 tech-design is authoritative |
| 3 | `design.md §10`: p99 latency cited as "per F-037's `_index.md`" | `F-037/_index.md`: does not contain a p99 figure; the 14 ms p99 is in `F-037/design.md §10` | F-037/design.md is authoritative |
| 4 | `requirements.md FMP-5`: event name "SecurityStatus" | `design.md §4.4 / §4.8 / §7.1`: event name "SecurityStateEvent" | design.md is consistent with matching-layer taxonomy; requirements.md should adopt "SecurityStateEvent" |
| 5 | `design.md §3` and §10: "F-026 D-06" | `F-006/requirements.md Rule D-06`; `F-026/design.md`: "direct extension of Feature 006 Rule D-06" | Rule D-06 belongs to F-006 |
| 6 | `design.md §5.2`: source "F-006 / T-0104" for `DepthCacheSnapshotProvider` | BOARD-DONE.md T-0104: tagged `feature: F-037` | T-0104 belongs to F-037; correct to "F-037 / T-0104" |

---

## Broken References

| # | Location | Reference | Status |
|---|----------|-----------|--------|
| 1 | `requirements.md §Dependencies` | `../014-session-layer-recovery/_index.md` | Directory is `014-session-ha/`; path is broken |
| 2 | `requirements.md §Dependencies` | `[Feature 015 — Config Service](../015-config-service/_index.md)` | Feature 015 is `015-audit-ha`; Config Service is F-031 with no system-design directory; both the feature number and the path are wrong |
| 3 | `docs/system-design/features/_index.md` | Entries for F-035, F-036, F-037, F-038 | All four directories exist on disk but have no index entry; F-038 in particular has no `_index.md` at all |

(Items 1 and 2 are pre-existing broken references carried over from F-037's dependencies table — they are not new errors introduced by F-038, but F-038 reproduces them.)

---

## Stale Index Files

- `docs/system-design/features/_index.md`: does not list F-035, F-036, F-037, or F-038 (the last entry is F-034). All four have design documentation on disk.
- `038-fix-market-data-plugins/` has no `_index.md` at all. One should be created when the feature transitions from "design complete" to "planned for implementation."
