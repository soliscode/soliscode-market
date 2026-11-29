# Feature 038 — FIX Market Data Plugins

A plugin SPI for the venue's FIX market-data emission path, supporting FIX 4.2, FIX 4.4, FIX 5.0 (FIXT.1.1), and overlay-based per-counterparty dialect extensions. F-038 strangler-fig-replaces Feature 026's monolithic FIX 4.4 MD encoder while preserving F-026's per-session framing, `IoThread` writer pool, MDReqID substitution, slot-coalesce machinery, and entitlement model. Parallel to Feature 037's SBE plugin SPI per ADR 030 — both SPIs share only upstream data (matching events, `DepthCacheStore`).

| Document | Purpose |
|----------|---------|
| [`_problem-statement.md`](_problem-statement.md) | Seed document that opened the design phase: framing, constraints, ten design decisions to resolve |
| [requirements.md](requirements.md) | Rules (FMP, EXT, DIA, SUB, DIC, MIG, OBS) + 28 acceptance criteria + configuration + edge cases |
| [design.md](design.md) | Plugin SPI, dialect/extension model, dictionary loading, subscription-state architecture, migration plan from F-026, performance targets, test strategy, phasing; consolidated change log records the iterative passes (Tier 1 → CR-4 → CR-1/CR-3 → final Tier 2 → final Tier 3) |

## What this feature delivers

- **Plugin SPI** (`MdFixFormatPlugin`) for declaring `(formatId, schemaVersion, beginString, optional applVerId, optional extendsBase)`, an effective FIX dictionary, an outbound body-encode contract (five message types: incremental refresh, snapshot full refresh, trade print, security status, system event), per-session framing, and two narrow inbound dialect hooks (`parseDialectMdReqExtensions`, `encodeMdRequestReject`).
- **Translation-only scope** (ADR 029): plugins encode dialect-specific message bytes; the platform owns FIX sessions, the shared subscription registry, entitlement checks, dispatch, and fan-out.
- **Overlay composition**: dictionary-merge-driven; overlay plugins declare `extendsBase` and ship only their extension fragment. Boot-time conflict detection prevents silent tag overrides.
- **Two-stage encode + per-session framing**: matching dispatch thread body-encodes once per loaded plugin (allocation-free); per-session writer threads frame and write. Cuts per-event encode cost from O(N subscribers) to O(N plugins).
- **F-026 strangler migration** (ADR 031): the reference `fix.4.4.standard` plugin lifts F-026's `DeltaEncoder` and `SnapshotEncoder` body-encoders into the plugin SPI; everything else in F-026's MD pipeline stays. Byte-or-behaviourally-identical wire output preserved (`AC-4`).
- **Plugin isolation**: `SafePluginProxy` decorator centralises exception isolation, sliding-window failure counting (primitive `long[]` ring buffer; allocation-free), and `MD-PLUGIN-DEGRADED` admin-event emission via an MPSC queue + dedicated low-priority writer thread (admin publish never happens on the matching dispatch thread).
- **Subscribe-time ordering**: `PENDING_SNAPSHOT` → `ACTIVE` state transition guarantees the initial `35=W` reaches the wire before any incremental `35=X` for a new subscription, regardless of concurrent matching-layer events on the same instrument.

## Architectural decisions

Three ADRs filed alongside this feature capture the load-bearing system-design decisions:

- [ADR 029 — FIX MD plugin SPI is translation-only](../../system/decisions/029-fix-md-plugin-translation-only-scope.md) (D1)
- [ADR 030 — Two parallel MD plugin SPIs (SBE and FIX)](../../system/decisions/030-parallel-md-spis.md) (D5)
- [ADR 031 — F-026 → F-038 strangler-fig migration via body-encoder seam](../../system/decisions/031-fix-md-strangler-fig.md) (D6)

## Status

**Design complete — implementation pending.** All four compound risks (CR-1 through CR-4) from the 2026-05-18 multi-reviewer design review are closed. The feature has been through:

- Tier 1 design-pass (7 foundation items: buffer ownership, registry concurrency, module assignments, threading model, ADRs, HA standby init, coalesce-path SPI routing)
- CR-4 observability sub-pass (4 items: MD-PLUGIN-DEGRADED payload + re-fire policy, metric naming + missing counters, per-session dialect query surface, frameForSession log fields)
- CR-1 / CR-3 closing pass (2 items: subscribe ordering with PENDING_SNAPSHOT; SafePluginProxy hot-path discipline with MPSC admin queue)
- Final Tier 2 sweep (16 items: lifecycle exception semantics, parseDialectMdReqExtensions contract, zero-length body contract, canonical MdRejectReason enum, RptSeq event-arg, halt/EOD SPI dispatch, overlay base-encoder delegation, FIX-version-specific wire constraints, MIG-4 BeginString constraint, MIG-5 pre-strangler retention, disabled-plugin × overlay, F-005 validation ordering, HA replication note)
- Final Tier 3 doc-pass (14 items: broken cross-feature paths, missing `_index.md` entries, FMP-5 event name, SPMC→MPSC wording, cross-feature one-liners, design polish, plugin-private config note, unsubscribe flow, rollback detail)

The system-design layer is structurally complete; the [tech-design](../../../tech-design/features/038-fix-market-data-plugins.md) is also complete (988 lines, 24 new classes + 5 modified across 4 modules). Architecture cross-references landed in [`architecture.md`](../../system/architecture.md) §3.14 (shutdown drain) / §4 (threading model) / §5.3a (configuration). Concurrency contributions recorded in [`concurrency.md`](../../../tech-design/concurrency.md) §1, §3.1, §4.9-10, §5.4, §6.1, §10.8-10.

**Cross-cutting impact:**

- New SPI surface (`com.soliscode.market.api.fixmd.spi.*`): plugin authors depend only on `market-plugin-api`, the SPI's own versioned artifact, which `market-api` depends on (ADR 051, T-0413; this feature first put the SPI in `market-api`).
- New components in `market-marketdata`: `MdFixPluginRegistry`, `MdFixEventDispatcher`, `SafePluginProxy`, `DictionaryMerger`, `Fix44StandardPlugin` (strangler-extracted), `AdminEventQueue` + `AdminEventWriterThread` (T19).
- New component in `market-session`: `SessionDialectResolver` (extends F-005's session-establishment hook).
- New Spring wiring in `market-app`: `MdFixProperties` `@ConfigurationProperties` record + actuator info contributors for `md.fix.plugins` and `md.fix.sessions`.
- Reuses `DepthCacheStore` + `DepthCacheSnapshotProvider` (T-0104, from F-037 Phase 2) for snapshot encoding.
- Reuses F-026's `IoThread` pool, pending-slot coalesce machinery, MDReqID substitution, and entitlement model (per ADR 031).
- New configuration namespace `market.md-fix.*` (13 keys; documented in this feature's requirements.md §Configuration and integrated into [architecture.md](../../system/architecture.md) §5.3a).

**Origin:** 2026-05-18 — surfaced as a successor topic to T-0099 (F-037 Phase 2) close-out. Before starting T-0100 (F-037 Phase 3), the project agreed FIX MD needed an analogous plugin treatment to handle multi-version + custom-dialect support. The `_problem-statement.md` document is the seed for this design phase; the design subsequently completed across iterative passes against the 2026-05-18 multi-reviewer design review.

## Phasing (proposed)

These phases map onto specific acceptance criteria in `requirements.md` and `design.md §12`:

- **Phase 1 — SPI extraction.** Define the plugin SPI; extract F-026's encoder as `fix.4.4.standard` plugin; route F-026 through the SPI internally. Behaviour-preserving. No new wire formats. Phase-1 ACs: AC-1 (ServiceLoader discovery), AC-2 (duplicate identity boot-fail), AC-3 (failing-plugin isolation), AC-4 (F-026 byte-or-behaviourally-identical parity).
- **Phase 2 — FIX 4.2 plugin.** Add the most-requested legacy version. Validates the SPI handles version-difference encoding correctly. FIX 4.2 wire constraints: `MDUpdateAction` restricted to `{0, 1, 2}`; `SecurityTradingStatus` restricted to FIX 4.2 enumeration values.
- **Phase 3 — FIX 5.0 / FIXT.1.1 plugin + extension overlay model.** Adds 5.0 (separate session layer, ApplVerID="9" wire value) and the extension-overlay mechanism. FIXT.1.1 `SessionRejectReason=18` for unsupported per-message ApplVerID.
- **Phase 4 — Reference custom-extension plugin + authoring guide.** Build the deliberately-trivial reference dialect plugin (FMP-8) and write `third-party-plugin-guide.md` for external authors.

## Related

- [Feature 026 — Incremental Market Data](../026-incremental-market-data/README.md) — the existing FIX 4.4 MD subsystem F-038 plug-ifies and extends.
- [Feature 037 — SBE Market Data Feed](../037-sbe-market-data-feed/_index.md) — the SBE plugin SPI prior art; F-038's FIX MD SPI is the parallel FIX-shaped sibling per ADR 030.
- [Feature 005 — FIX Session](../005-fix-session/_index.md) — shared session machinery; F-038 extends F-005's session-establishment hook with `SessionDialectResolver`.
- [Feature 014 — Session HA](../014-session-ha/_index.md) — F-038 plugin-local subscription state replication is flagged out-of-scope for v1 here.
- T-0104 (`DepthCacheSnapshotProvider`, completed under F-037 Phase 2) — same snapshot source reused for FIX MD plugins.
- Tech-design: [`docs/tech-design/features/038-fix-market-data-plugins.md`](../../../tech-design/features/038-fix-market-data-plugins.md).
