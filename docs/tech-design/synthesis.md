# Java Design Synthesis

> Generated: 2026-03-19 (updated 2026-03-19 — second pass)
> Refreshed: 2026-04-03 — Phases 1–7 complete: closed CM-26, CM-27, CM-28, CM-29, CM-30, AL-19, AL-20; java-conventions.md §2 now has complete sections for all 10 modules
> Module designs reviewed: 10 / 10 components (including market-admin)
> Feature designs reviewed: 22 / 22 design-complete features

## Overall Status: GAPS REMAINING

---

## Coverage Summary

### Module Coverage

| Component | Module Design | Status |
|-----------|--------------|--------|
| market-api (domain-api) | docs/tech-design/modules/market-api.md | Complete |
| market-transport (transport) | docs/tech-design/modules/market-transport.md | Complete |
| market-session (session-layer) | docs/tech-design/modules/market-session.md | Complete |
| market-sequencer (sequencer) | docs/tech-design/modules/market-sequencer.md | Complete |
| market-matching (matching-layer) | docs/tech-design/modules/market-matching.md | Complete — CM-23/CM-24/CM-25 resolved |
| market-rfq (rfq) | docs/tech-design/modules/market-rfq.md | Complete — CM-33 resolved 2026-03-20 |
| market-marketdata (market-data) | docs/tech-design/modules/market-marketdata.md | Complete — see CM-28 (java-conventions gap only) |
| market-audit (audit) | docs/tech-design/modules/market-audit.md | Complete — see CM-30 (java-conventions gap only) |
| market-app (application) | docs/tech-design/modules/market-app.md | Complete — AL-11 resolved 2026-03-20 |
| market-admin | docs/tech-design/modules/market-admin.md | Complete — CM-34 resolved 2026-03-20; see CM-27 |

The following auxiliary modules are documented in `java-conventions.md` but have no dedicated design files (acceptable — coverage via module and reference docs):

| Module | Coverage Location |
|--------|-----------------|
| `market-sink-questdb` | java-conventions.md §2 + market-marketdata.md §8 + feature 006 |
| `market-sink-timescaledb` | java-conventions.md §2 + market-marketdata.md §8 + feature 006 |
| `market-sink-influxdb` | java-conventions.md §2 + market-marketdata.md §8 + feature 006 |
| `market-metrics-prometheus` | java-conventions.md §2 + framework-patterns.md §7 + feature 010 |
| `market-metrics-statsd` | java-conventions.md §2 + framework-patterns.md §7 + feature 010 |

### Feature Coverage

| Feature | Status (system-design) | Feature Design | Tech Design Status |
|---------|----------------------|----------------|-------------------|
| 001 — CLOB Matching Engine | Designed | docs/tech-design/features/001-clob-matching-engine.md | Complete |
| 002 — Order Lifecycle | Designed | docs/tech-design/features/002-order-lifecycle.md | Complete |
| 003 — IOC/FOK Orders | Designed | docs/tech-design/features/003-ioc-fok-orders.md | Complete |
| 004 — Pre-Trade Checks | Designed | docs/tech-design/features/004-pre-trade-checks.md | Complete |
| 005 — FIX Session | Designed | docs/tech-design/features/005-fix-session.md | Complete |
| 006 — Market Data | Designed | docs/tech-design/features/006-market-data.md | Complete |
| 007 — Stop Order Trigger | Designed | docs/tech-design/features/007-stop-order-trigger.md | Complete |
| 008 — Cancel on Disconnect | Designed | docs/tech-design/features/008-cancel-on-disconnect.md | Complete |
| 009 — Persistence | Designed | docs/tech-design/features/009-persistence.md | Complete |
| 010 — Observability | Designed | docs/tech-design/features/010-observability.md | Complete |
| 011 — RFQ Engine | Designed | docs/tech-design/features/011-rfq-engine.md | Complete |
| 012 — Matching Layer HA | Designed | docs/tech-design/features/012-matching-ha.md | Complete |
| 013 — Market Data HA | Designed | docs/tech-design/features/013-marketdata-ha.md | Complete |
| 014 — Session Layer HA | Designed | docs/tech-design/features/014-session-ha.md | Complete |
| 015 — Audit Layer HA | Designed | docs/tech-design/features/015-audit-ha.md | Complete |
| 016 — Market Phases and Auctions | Designed | docs/tech-design/features/016-market-phases-auctions.md | Complete |
| 017 — Drop Copy | Designed | docs/tech-design/features/017-drop-copy.md | Complete |
| 018 — Pre-Trade Risk Limits | Not Designed | MISSING | N/A |
| 019 — Fat-Finger Protection | Subsumed by 004 | N/A | N/A |
| 020 — Kill Switch | Designed | docs/tech-design/features/020-kill-switch.md | Complete |
| 021 — Operator Admin API | Designed | docs/tech-design/features/021-operator-admin-api.md | Complete |
| 022 — Trade Bust / Correction | Not Designed | MISSING | N/A |
| 023 — Iceberg Orders | Designed | docs/tech-design/features/023-iceberg-orders.md | Complete |
| 024 — Minimum Quantity Orders | Designed | docs/tech-design/features/024-minimum-quantity-orders.md | Complete |
| 025 — Peg Orders | Not Designed | MISSING | N/A |
| 026 — Incremental Market Data Feed | Not Designed | MISSING | N/A |
| 027 — Rate Limiting | Designed | docs/tech-design/features/027-rate-limiting.md | Complete |
| 028 — Order Audit Trail | Not Designed | MISSING | N/A |
| 029 — End-of-Day Processing | Not Designed | MISSING | N/A |

**Summary:** 22 features have complete tech designs. 6 features (018, 022, 025, 026, 028, 029) remain at "Not Designed" in the system layer and cannot receive tech designs until the system design team defines their requirements. Feature 019 is subsumed by Feature 004.

---

## Prior Issues: Resolution Status

All issues from the previous synthesis (2026-03-18) and first-pass of the 2026-03-19 synthesis are tracked here.

| Issue | Resolution |
|-------|-----------|
| CM-14 — commandType=5 collision (Features 016 and 020) | **Resolved.** Feature 016 now explicitly states `commandType=5 = StateTransition` and that values 6/7/8 are reserved for KillSwitch. Feature 020 uses values 6/7/8. `java-conventions.md` Appendix updated to list all 8 values. |
| CM-15 — SBE templateId collision (Features 011 and 021) | **Resolved.** Feature 021, `market-admin.md`, `serialization.md`, and `java-conventions.md` all now use templateId=7 for AdminCommand and templateId=8 for AdminResponse. RfqCommand=5 and RfqEvent=6 are unchanged. |
| CM-16 — InstrumentStateStore naming conflict | **Resolved.** `market-session.md` now uses `SessionTradingStateCache` with a dedicated design note distinguishing it from `InstrumentStateStore` in `market-matching`. |
| CM-17 — MatchingEngine return-list reuse constraint undocumented | **Resolved.** `java-conventions.md` §2 market-api `MatchingEngine` row now includes a note: "returns a pre-allocated reusable internal list; caller must not hold a reference beyond the current `submit()` invocation." AL-21 is closed. |
| CM-18 — AdminInstrumentResolver naming | **Resolved.** `market-admin.md` now uses `AdminInstrumentResolver` throughout, with a design note distinguishing it from `InstrumentRegistry` in `market-session`. |
| CM-19 — KillSwitchAck eventType value | **Resolved.** Feature 020 uses `eventType=5` for `KillSwitchAck`; Feature 016 uses `eventType=4` for `PhaseChange`. `java-conventions.md` Appendix now lists `4=PhaseChange, 5=KillSwitchAck`. `DuplicateEventFilter` eventSeqNo=0 pass-through rule is documented for KillSwitchAck in Feature 020. |
| CM-20 — MdSbeInstrumentRouter dispatch table incomplete | **Resolved.** `market-matching.md` §MdSbeInstrumentRouter class inventory entry now documents broadcast for `CANCEL_ALL` and `KILL_SWITCH_*`, and routing of AdminCommand frames (templateId=7) to `AdminCommandProcessor`. |
| CM-21 — AdminCommandProcessor not in market-matching.md | **Resolved.** `market-matching.md` §2 Package Structure and §3 Class Inventory now include `AdminCommandProcessor.java`. |
| CM-22 — SequencerAdminCommandHandler not in market-sequencer.md | **Resolved.** `market-sequencer.md` now fully documents `SequencerAdminCommandHandler` with class detail, constructor dependencies, and integration notes. |
| CF-04 — commandType collision | **Resolved.** See CM-14. |
| CF-05 — templateId collision | **Resolved.** See CM-15. |
| CF-06 — InstrumentStateStore naming | **Resolved.** See CM-16. |
| CF-07 — StateTransition routing through sequencer | **Resolved.** Feature 016 §TradingScheduler interaction now explicitly states: "TradingScheduler submits StateTransition commands via the existing SessionDispatcher → MpscArrayQueue path. It does not call matching-layer code directly and does not bypass the sequencer." |
| CF-08 — IcebergPriorityMode not in market-matching.md | **Resolved.** `market-matching.md` Package Structure and Class Inventory now list `IcebergPriorityMode`, `IcebergDisplayChangePriority`, and `IcebergHiddenChangePriority`. `java-conventions.md` §2 market-matching table also includes all three. CM-23 is closed. |
| CF-09 — WeightedTokenBucket and FirmRateLimiter not in market-session.md | **Partially Resolved.** `market-session.md` Package Structure now lists `WeightedTokenBucket`, `FirmTokenBucket`, `FirmTokenBucketRegistry`, `MessageWeightTable`, `OrderToTradeMonitor`, `RateLimitChecker`, `SessionRateLimitContext`, and documents all of them in the Class Inventory. `FirmRateLimiter` was subsequently removed from the `PreTradeValidator` constructor — `market-session.md` now uses `FirmTokenBucketRegistry` directly, and a design note confirms that `FirmRateLimiter` was a stale name. CM-25 is closed. (T-0375 later removed `FirmTokenBucket` and `FirmTokenBucketRegistry` with the firm bucket.) |
| CF-10 — Drop copy thread missing from concurrency.md | **Resolved.** `concurrency.md` §1 Thread Inventory now lists T18 `drop-copy-consumer` with module, topology, pinning, and purpose. |
| AL-10 — SBE Field Values commandType table outdated | **Resolved.** `java-conventions.md` Appendix now lists all commandType values 1–8 and all eventType values 1–5. |
| AL-11 — market-app.md SessionConfiguration wiring incomplete | **Open.** `market-app.md` §4.3 `SessionConfiguration` still constructs `PreTradeValidator` with only four arguments (LastTradePriceCache, BestPriceCache, MarketStateManager, props.preTrade). The authoritative constructor in `market-session.md` requires 17 dependencies. Thirteen @Bean definitions are entirely absent from `market-app.md`. This is a blocking implementation gap — the application will not compile without them. See new issue details in AL-11 section below. |
| AL-12 — Feature 016 classes missing from market-matching.md | **Resolved.** `market-matching.md` now lists `AuctionManager`, `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore` in Package Structure and Class Inventory. |
| AL-13 — Feature 017 DropCopy classes missing from market-session.md | **Resolved.** `market-session.md` Package Structure and Class Inventory now include `DropCopySessionState` and `DropCopyConsumerThread`. |
| AL-14 — Feature 015 audit classes missing from market-audit.md | **Resolved.** `market-audit.md` now lists `JdbcAuditEventLogWatermark`, `AuditRecoveryCoordinator`, `ShardTailerState`. |
| AL-15 — StandbyLagMonitor missing from market-matching.md | **Resolved.** `market-matching.md` now lists `StandbyLagMonitor` and `MatchingHaMetrics`. |
| AL-16 — MarketDataStandbyLagMonitor / MarketDataHandoffGate missing from market-marketdata.md | **Resolved.** Both classes are now in `market-marketdata.md` Package Structure and Class Inventory. |
| AL-17 — CodCompletionNotifier interface undefined | **Resolved.** `market-api.md` §2.8 now defines `CodCompletionNotifier` as a functional interface; it appears in the package structure and is listed in the type consumption table for `market-audit`. |
| AL-18 — market-app.md AdminConfiguration stale placeholder note | **Resolved (2026-03-19 second pass).** `market-app.md` §2 `AdminConfiguration` row no longer contains the stale note. See AL-18 issue section for details. |
| AL-19 — java-conventions.md §2 market-matching table incomplete | **Resolved (2026-04-03).** All Feature 012/016/021 classes now present. See AL-19 issue section. |
| AL-20 — java-conventions.md §2 market-session table missing ~28 classes | **Resolved (2026-04-03).** Table now has 44 classes including all Features 008, 014, 016, 017, 020, 021, 027 additions plus 3 new auth classes (PasswordAuthenticator, CertificateCompIdValidator, AuthFailureThrottler). See AL-20 issue section. |
| AL-21 — MatchingEngine return-list reuse constraint undocumented | **Resolved (2026-03-19 second pass).** See CM-17 row above. |
| CM-23 — Iceberg enums missing from market-matching.md | **Resolved (2026-03-19 second pass).** `market-matching.md` and `java-conventions.md` §2 now list all three enums. |
| CM-24 — ParticipantSuspensionRegistry and SessionAdminCommandHandler missing from market-session.md | **Resolved (2026-03-19 second pass).** Both classes now in `market-session.md`. `SessionAdminCommandHandler` adopted as authoritative name. Market-app wiring remains open under AL-11. |
| CM-25 — FirmRateLimiter undefined | **Resolved (2026-03-19 second pass).** `market-session.md` now uses `FirmTokenBucketRegistry`; `FirmRateLimiter` confirmed as stale name and removed. |

---

## Cross-Module Issues

### Issue CM-23: Feature 023 Iceberg Enums Missing from market-matching.md — RESOLVED

- **Modules:** market-matching, feature 023
- **Resolution (2026-03-19 second pass):** `market-matching.md` §2 Package Structure and §3 Class Inventory now list `IcebergPriorityMode`, `IcebergDisplayChangePriority`, and `IcebergHiddenChangePriority`. `java-conventions.md` §2 market-matching table also includes all three enums. This issue is closed.

### Issue CM-24: Feature 021 Adds ParticipantSuspensionRegistry and SessionAdminCommandHandler to market-session But market-session.md Does Not List Them — RESOLVED

- **Modules:** market-session, feature 021
- **Resolution (2026-03-19 second pass):** `market-session.md` now includes `ParticipantSuspensionRegistry` in the Package Structure and Class Inventory. The Class Inventory clarifies that `AdminCommandHandler` (Feature 020 origin) and `SessionAdminCommandHandler` (Feature 021 name) are the same class — the module design adopts `SessionAdminCommandHandler` as the authoritative name and documents both Feature 020 and Feature 021 responsibilities together. `ParticipantSuspensionRegistry` is also listed as a constructor dependency of `PreTradeValidator` in `market-session.md` §5.4. This issue is closed. Note: `market-app.md` wiring of `ParticipantSuspensionRegistry` remains open under AL-11.

### Issue CM-25: FirmRateLimiter Referenced in PreTradeValidator Constructor But Not Defined Anywhere — RESOLVED

- **Modules:** market-session, feature 004, feature 027
- **Resolution (2026-03-19 second pass):** `market-session.md` §5.4 `PreTradeValidator` constructor now uses `FirmTokenBucketRegistry` in place of `FirmRateLimiter`. A design note confirms that `FirmRateLimiter` was a stale name from an earlier design iteration; the authoritative type is `FirmTokenBucketRegistry`. Feature 004 Affected Modules has been updated to match. This issue is closed.

### Issue CM-26: java-conventions.md market-sequencer Table Is Severely Incomplete — RESOLVED

- **Modules:** market-sequencer, java-conventions.md §2
- **Resolution (2026-04-03):** Added `SequencerAdminCommandHandler`, `EmbeddedSequencer`, `SequencerMetrics`, and `FrameEnvelope` to `java-conventions.md` §2 market-sequencer table. All seven sequencer-layer types are now present in the reference table.

### Issue CM-27: java-conventions.md Has No market-admin Section — RESOLVED

- **Modules:** market-admin, java-conventions.md §2
- **Resolution (2026-04-03):** Added complete `market-admin` section to `java-conventions.md` §2 with 18 classes covering all sub-packages from `market-admin.md` §2–3. Implementers can now look up correct class names for all admin-layer types from the reference table.

### Issue CM-28: java-conventions.md market-marketdata Table Missing Seven Classes — RESOLVED

- **Modules:** market-marketdata, java-conventions.md §2
- **Resolution (2026-04-03):** Added `FieldWriter`, `FieldGroup`, `DepthCacheEntry`, `TradingStatusWriter`, `SessionStatsWriter`, `OrderCountWriter`, and `LastTradeWriter` to the `java-conventions.md` §2 market-marketdata table. All field-writing abstraction classes are now present in the reference table.

### Issue CM-29: java-conventions.md market-rfq Table Missing Three Classes — RESOLVED

- **Modules:** market-rfq, java-conventions.md §2
- **Resolution (2026-04-03):** Added `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor`, and `QuoteEntry` to the `java-conventions.md` §2 market-rfq table. All thread-owning and allocation-critical RFQ types are now present in the reference table.

### Issue CM-30: java-conventions.md Has No market-audit Section — RESOLVED

- **Modules:** market-audit, java-conventions.md §2
- **Resolution (2026-04-03):** Expanded `market-audit` section in `java-conventions.md` §2 from 3 to 12 classes: `AuditEventConsumer`, `TradeRecordPublisher`, `AuditRecoveryCoordinator`, `ShardTailerState`, `FileAuditEventLogWatermark`, `JdbcAuditEventLogWatermark`, `FileTradeRecordWriter`, `JdbcTradeRecordWriter`, `TradeRecord`, `TradeRecordFormatter`, `AuditMetrics`, and `CodCompletionNotifier`. All audit-layer types are now present in the reference table.

### Issue CM-31: Config Key Inconsistency — pool-size vs order-state-pool-size

- **Modules:** java-conventions.md (Allocation Contract appendix), build-and-test.md, all module/feature designs
- **Problem:** `java-conventions.md` Appendix C (Allocation Contract) uses config key `market.matching.pool-size` in its pool sizing discussion. `build-and-test.md` §3 heap sizing formula also uses `market.matching.pool-size`. However, every module and feature design that references the pool config key uses `market.matching.order-state-pool-size`: `market-matching.md`, Feature 001, Feature 002, Feature 007, Feature 009, Feature 023, Feature 024. There is no design document that defines `market.matching.pool-size` as the correct key, and there is no migration note explaining the discrepancy. If implemented with both names, one of the two references will fail to read the config value and will silently use a default, causing the pool to be incorrectly sized.
- **Recommended fix:** Adopt `market.matching.order-state-pool-size` as the single authoritative key (it is used by the majority of documents). Update `java-conventions.md` Appendix C and `build-and-test.md` §3 to use `market.matching.order-state-pool-size`.

### Issue CM-32: Config Key Inconsistency — inbound-queue-capacity Source

- **Modules:** market-sequencer, market-transport (build-and-test.md, framework-patterns.md), java-conventions.md
- **Problem:** `build-and-test.md` §3 queue sizing table and `framework-patterns.md` §3 JCTools patterns use the config key `market.transport.inbound-queue-capacity` for the MPSC inbound queue that feeds the sequencer. `market-sequencer.md` uses `market.sequencer.inbound-queue-capacity` for what appears to be the same queue — the inbound `MpscArrayQueue<MatchingCommand>` that `SequencerProcessor` reads from. The queue is owned by the sequencer layer; both names cannot be correct simultaneously. If one module reads from `market.transport.*` and another reads from `market.sequencer.*`, the queue will be sized from two separate config values, with unpredictable results.
- **Recommended fix:** Determine ownership. Because the queue is logically the sequencer's inbound queue (not the transport's), `market.sequencer.inbound-queue-capacity` is the more semantically correct key. Update `build-and-test.md` §3 and `framework-patterns.md` §3 to use `market.sequencer.inbound-queue-capacity`, and add a note that transport does not own this queue's sizing.

### Issue CM-33: QuoteTypeEnforcer.extractQuoteType() Has Unresolved TBD — No QuoteType Field in RfqCommand SBE Schema

- **Modules:** market-rfq, serialization.md
- **Problem:** `market-rfq.md` §3 Class Inventory entry for `QuoteTypeEnforcer` shows method `extractQuoteType(DirectBuffer, int offset)` with a `return -1` placeholder and a TBD comment: "encoding of QuoteType in RfqCommand not yet decided." `serialization.md` §5 RfqCommand schema (72 bytes) has no `quoteType` field — the schema defines only `rfqId`, `instrumentId`, `participantId`, `side`, `quantity`, and `priceLimit`. There is no field for `QuoteType` in the wire format. This means `QuoteTypeEnforcer` currently has no way to extract a quote type from the RfqCommand buffer; the method returns a sentinel value indicating incompleteness. Without a field definition in the SBE schema, the enforcer cannot function and any code path that calls `extractQuoteType()` will receive `-1`, which no downstream branch handles.
- **Recommended fix:** (1) Decide whether `QuoteType` belongs in the RfqCommand SBE schema or is derived from other fields (e.g., the `side` + `quantity` combination implies quote type). (2) If it belongs in the schema, add a `quoteType` field (uint8, 1 byte, offset 48 or append after existing fields) to `serialization.md` §5 RfqCommand and update the schema byte count. (3) Update `QuoteTypeEnforcer.extractQuoteType()` in `market-rfq.md` to remove the TBD and implement the correct buffer read. This must be resolved before any RFQ feature implementation begins.

### Issue CM-34: AdminCommandRouter Routing Table Omits Feature 020 Types 12, 13, 14

- **Modules:** market-admin, feature 020, feature 021
- **Problem:** `market-admin.md` §3 Class Inventory `AdminCommandRouter` routing table lists routing rules for `AdminCommandType` values: 1–9 (sequencer layer), 10–11 (session layer), 20–22 (matching layer), 23–25 (session layer). Feature 020 adds `AdminCommandType` values 12 (`BLOCK_TARGET`), 13 (`UNBLOCK_TARGET`), and 14 (`QUERY_BLOCKED`) to the session layer. None of these appear in the `AdminCommandRouter` routing table. The router will have no case branch for types 12–14 and will either drop the command silently or route it to a default/error handler — either outcome is incorrect. This omission is distinct from the `java-conventions.md` gap (CM-27): the module design itself is incomplete.
- **Recommended fix:** Add routing entries for `AdminCommandType` 12, 13, 14 to the `AdminCommandRouter` routing table in `market-admin.md` §3. These should route to the session layer via `SessionAdminCommandHandler`, matching the routing pattern for types 10–11.

---

## Cross-Feature Issues

No new cross-feature conflicts were identified in this synthesis. All previously identified conflicts (CF-04 through CF-10) are resolved or reclassified as open module update items (see AL-11, CM-26 through CM-34).

---

## Alignment Issues

### Issue AL-11: market-app.md SessionConfiguration Wiring Stub Is Severely Incomplete — RESOLVED (2026-03-20)

- **Design doc:** docs/tech-design/modules/market-app.md §4.3
- **Reference doc:** docs/tech-design/modules/market-session.md §5.4 (PreTradeValidator constructor)
- **Problem:** `market-app.md` §4.3 `SessionConfiguration.preTradeValidator()` constructs `PreTradeValidator` with only four arguments: `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager`, and `props.preTrade()`. The actual constructor in `market-session.md` §5.4 requires 17 dependencies, including: `InstrumentRegistry`, `LastTradePriceCache`, `BestPriceCache`, `MarketStateManager`, `SessionTradingStateCache`, `ParticipantRegistry`, `FirmRegistry`, `OpenOrderTracker`, `FirmOpenOrderTracker`, `PositionStore`, `DailyVolumeStore`, `FirmRateLimiter` (or `FirmTokenBucketRegistry`), `ShortSaleStateCache`, `ActiveRfqSet`, `KillSwitchRegistry`, `RateLimitChecker`, and `MarketProperties.PreTrade`. Thirteen of these beans are neither created nor referenced anywhere in `market-app.md`. Without these beans being wired, the application will not compile or start. This is a critical implementation gap.
- **Resolution (2026-03-20):** `market-app.md` now includes four new `@Configuration` classes (§4.3a `SessionRegistryConfiguration`, §4.3b `PreTradeConfiguration`, §4.3c `RateLimitConfiguration`, §4.3d `DropCopyConfiguration`) and an expanded §4.3 `SessionConfiguration` with all missing `@Bean` factory methods. `PreTradeValidator` is now wired in `PreTradeConfiguration` with all required and optional dependencies. `RateLimitChecker` and `DropCopyDispatcher` are injected as `@Autowired(required = false)` where the corresponding feature flags may be disabled. `MarketAcceptor` factory method signature is updated with 14 dependencies. `MarketProperties` record gains `RateLimit`, `Risk`, and `DropCopy` nested records. Feature flag matrix updated with `market.rate-limit.enabled` and `market.drop-copy.enabled` rows. `Rule DC-13 — Feature Enable Flag` added to `docs/system-design/features/017-drop-copy/requirements.md`. This issue is fully closed.

### Issue AL-18: market-app.md AdminConfiguration Has Stale "Placeholder" Note — RESOLVED

- **Design doc:** docs/tech-design/modules/market-app.md §2 Configuration Class Inventory
- **Reference doc:** docs/tech-design/modules/market-admin.md
- **Resolution (2026-03-19 second pass):** `market-app.md` §2 `AdminConfiguration` row no longer contains the stale placeholder note. The row now correctly describes `AdminConfiguration` as wiring `AdminCommandRouter`, `AdminFIXAcceptor`, `AdminRestController`, `AdminHealthAggregator`, `AdminInstrumentResolver`, `AdminCommandLogger`, response converters, and binding `AdminProperties`. This issue is closed.

### Issue AL-19: java-conventions.md §2 market-matching Table Incomplete — RESOLVED

- **Design doc:** docs/tech-design/reference/java-conventions.md §2
- **Reference doc:** docs/tech-design/modules/market-matching.md §2–3
- **Resolution (2026-03-19 second pass):** `java-conventions.md` §2 market-matching table now includes the three Feature 023 iceberg enums (`IcebergPriorityMode`, `IcebergDisplayChangePriority`, `IcebergHiddenChangePriority`) and the `MatchingEngine` row documents the pre-allocated reuse constraint. CM-23 and AL-21/CM-17 are now closed for the market-matching table.
- **Resolution (2026-04-03):** All remaining classes from Features 012/016/021 are now present in `java-conventions.md` §2 market-matching table: `AdminCommandProcessor`, `StandbyLagMonitor`, `MatchingHaMetrics`, `AuctionManager`, `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`, `InstrumentStateStore`. This issue is fully closed.

### Issue AL-20: java-conventions.md §2 market-session Table Missing Recent Additions — RESOLVED

- **Design doc:** docs/tech-design/reference/java-conventions.md §2
- **Reference doc:** docs/tech-design/modules/market-session.md §2–3
- **Resolution (2026-04-03):** `java-conventions.md` §2 market-session table updated to 44 classes, matching the current `market-session.md` §3 Class Inventory. All classes added by Features 008, 014, 016, 017, 020, 021, and 027 are now present, including `TradeCaptureReportBuilder`, `DropCopyDispatcher`, `DropCopySessionState`, `DropCopyConsumerThread`, `TradeReportIdGenerator`, `CancelOnDisconnectHandler`, `DuplicateEventFilter`, `PendingCancelAllRegistry`, `ExecIdGenerator`, `AccountRegistry`, `ParticipantRegistry`, `FirmRegistry`, `FirmConfigLoader`, `InstrumentRegistry`, `KillSwitchRegistry`, `KillSwitchNotifier`, `AdminCommandHandler`, `WeightedTokenBucket`, `FirmTokenBucket`, `FirmTokenBucketRegistry`, `MessageWeightTable`, `OrderToTradeMonitor`, `RateLimitChecker`, `SessionRateLimitContext`, `SessionTradingStateCache`, `QuiescenceMonitor`, `EventLogCatchUpReader`, `SessionEventLogWatermark`, plus 3 new auth classes: `PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler`. This issue is fully closed.

### Issue AL-21: CM-17 Still Open — MatchingEngine Return-List Reuse Constraint Undocumented — RESOLVED

- **Design doc:** docs/tech-design/reference/java-conventions.md §2
- **Reference doc:** docs/tech-design/modules/market-api.md §2.3, docs/tech-design/features/001-clob-matching-engine.md
- **Resolution (2026-03-19 second pass):** `java-conventions.md` §2 market-api `MatchingEngine` row now includes the note: "returns a pre-allocated reusable internal list; caller must not hold a reference beyond the current `submit()` invocation." The constraint is now visible to implementers at the reference layer. This issue is closed.

---

## Missing Designs (Priority Order)

| Priority | Type | Name | Reason |
|----------|------|------|--------|
| 1 | module update | market-app.md — PreTradeValidator wiring | **RESOLVED 2026-03-20** — AL-11 fully closed; see §4.3a–4.3d and expanded §4.3 |
| 2 | module update | market-rfq.md — QuoteTypeEnforcer.extractQuoteType() TBD | **RESOLVED 2026-03-20** — CM-33 closed; extractQuoteType() implemented; serialization.md updated with quoteType at offset 5 |
| 3 | module update | market-admin.md — AdminCommandRouter routing table | **RESOLVED 2026-03-20** — CM-34 closed; types 12/13/14 added to market-admin.md, feature 021 requirements AD-6/AD-7/AD-9/AD-15, and feature 021 design router pseudocode |
| 4 | reference update | java-conventions.md §2 — add market-admin section | **RESOLVED 2026-04-03** — CM-27 closed; complete market-admin section with 18 classes added to java-conventions.md |
| 5 | reference update | java-conventions.md §2 — add market-audit section | **RESOLVED 2026-04-03** — CM-30 closed; market-audit section expanded from 3 to 12 classes in java-conventions.md |
| 6 | reference update | java-conventions.md §2 — fix config key market.matching.pool-size | **RESOLVED 2026-03-20** — CM-31 closed; java-conventions.md §A.3 and build-and-test.md §6 updated to order-state-pool-size |
| 7 | reference update | java-conventions.md §2 — fix config key market.transport vs market.sequencer inbound-queue-capacity | **RESOLVED 2026-03-20** — CM-32 closed; market-sequencer.md config table updated to market.transport.inbound-queue-capacity (synthesis direction was reversed; market-sequencer.md was the 1-document outlier, not the 9-document majority) |
| 8 | reference update | java-conventions.md §2 market-sequencer table | **RESOLVED 2026-04-03** — CM-26 closed; SequencerAdminCommandHandler, EmbeddedSequencer, SequencerMetrics, FrameEnvelope added to java-conventions.md |
| 9 | reference update | java-conventions.md §2 market-marketdata table | **RESOLVED 2026-04-03** — CM-28 closed; FieldWriter, FieldGroup, DepthCacheEntry, TradingStatusWriter, SessionStatsWriter, OrderCountWriter, LastTradeWriter added to java-conventions.md |
| 10 | reference update | java-conventions.md §2 market-rfq table | **RESOLVED 2026-04-03** — CM-29 closed; SelectionTimeoutMonitor, NegotiationTimeoutMonitor, QuoteEntry added to java-conventions.md |
| 11 | reference update | java-conventions.md §2 market-matching table | **RESOLVED 2026-04-03** — AL-19 closed; all Feature 012/016/021 classes (AdminCommandProcessor, StandbyLagMonitor, MatchingHaMetrics, AuctionManager, MaxVolumeAuctionStrategy, MaxVolumeMidpointAuctionStrategy, CircuitBreakerMonitor, PostCloseManager, ClosingPriceStore, InstrumentStateStore) added to java-conventions.md |
| 12 | reference update | java-conventions.md §2 market-session table | **RESOLVED 2026-04-03** — AL-20 closed; table expanded to 44 classes including all Features 008, 014, 016, 017, 020, 021, 027 additions plus 3 new auth classes |
| 13 | feature | 018 — Pre-Trade Risk Limits | System design not yet complete; blocks tech design |
| 14 | feature | 022 — Trade Bust / Correction | System design not yet complete; blocks tech design |
| 15 | feature | 025 — Peg Orders | System design not yet complete; blocks tech design |
| 16 | feature | 026 — Incremental Market Data Feed | System design not yet complete; blocks tech design |
| 17 | feature | 028 — Order Audit Trail | System design not yet complete; blocks tech design |
| 18 | feature | 029 — End-of-Day Processing | System design not yet complete; blocks tech design |

---

## Action List

### Tier 1 — Must Fix Before Implementation

1. **~~Resolve QuoteType field in RfqCommand SBE schema and QuoteTypeEnforcer (CM-33)~~** — **RESOLVED 2026-03-20.** `quoteType` added to serialization.md §3 RfqCommand at offset 5 (uint8, 255=NotSpecified); `extractQuoteType()` implemented as `command.quoteType() == 0xFF ? -1 : command.quoteType()`; TBD comment in `enforceQuoteType()` replaced with encoding contract reference. Issue closed.

2. **~~Complete market-app.md SessionConfiguration PreTradeValidator wiring (AL-11)~~** — **RESOLVED 2026-03-20.** §4.3a–§4.3d added; all bean dependencies wired. Issue closed.

3. **~~Add Feature 020 types 12/13/14 to AdminCommandRouter routing table (CM-34)~~** — **RESOLVED 2026-03-20.** 9 propagation edits applied: types 12/13/14 added to market-admin.md (field comment, HA fencing Javadoc, AdminFIXTranslator Javadoc, AdminRestController unblock methods), Feature 021 requirements (AD-9 enum, AD-6 FIX mapping, AD-7 REST endpoints, AD-15 fencing scope), and Feature 021 design router pseudocode. Issue closed.

4. **~~Resolve config key inconsistency — pool-size vs order-state-pool-size (CM-31)~~** — **RESOLVED 2026-03-20.** `java-conventions.md` §A.3 `OrderState instances` row and `build-and-test.md` §6 heap sizing guidance both updated from `market.matching.pool-size` to `market.matching.order-state-pool-size`. Issue closed.

5. **~~Resolve config key inconsistency — inbound-queue-capacity namespace (CM-32)~~** — **RESOLVED 2026-03-20.** `market-sequencer.md` config table updated from `market.sequencer.inbound-queue-capacity` to `market.transport.inbound-queue-capacity`. Full scan found 9 documents using `market.transport.*` (including architecture.md, all YAML test configs, and the paired outbound-queue-capacity key) vs 1 outlier (`market-sequencer.md`). Synthesis direction was reversed. Issue closed.

### Tier 2 — Fix Before Feature Complete

6. **~~Add market-admin section to java-conventions.md §2 (CM-27)~~** — **RESOLVED 2026-04-03.** Complete `market-admin` section with 18 classes added to `java-conventions.md` §2. Issue closed.

7. **~~Add market-audit section to java-conventions.md §2 (CM-30)~~** — **RESOLVED 2026-04-03.** `market-audit` section expanded from 3 to 12 classes (`AuditEventConsumer`, `TradeRecordPublisher`, `AuditRecoveryCoordinator`, `ShardTailerState`, `FileAuditEventLogWatermark`, `JdbcAuditEventLogWatermark`, `FileTradeRecordWriter`, `JdbcTradeRecordWriter`, `TradeRecord`, `TradeRecordFormatter`, `AuditMetrics`, `CodCompletionNotifier`) in `java-conventions.md` §2. Issue closed.

8. **~~Complete java-conventions.md §2 market-sequencer table (CM-26)~~** — **RESOLVED 2026-04-03.** Added `SequencerAdminCommandHandler`, `EmbeddedSequencer`, `SequencerMetrics`, and `FrameEnvelope` to `java-conventions.md` §2 market-sequencer table. Issue closed.

9. **~~Complete java-conventions.md §2 market-marketdata table (CM-28)~~** — **RESOLVED 2026-04-03.** Added `FieldWriter`, `FieldGroup`, `DepthCacheEntry`, `TradingStatusWriter`, `SessionStatsWriter`, `OrderCountWriter`, and `LastTradeWriter` to `java-conventions.md` §2 market-marketdata table. Issue closed.

10. **~~Complete java-conventions.md §2 market-rfq table (CM-29)~~** — **RESOLVED 2026-04-03.** Added `SelectionTimeoutMonitor`, `NegotiationTimeoutMonitor`, and `QuoteEntry` to `java-conventions.md` §2 market-rfq table. Issue closed.

11. **~~Complete java-conventions.md §2 market-matching table (AL-19)~~** — **RESOLVED 2026-04-03.** Added all 10 remaining classes (`AdminCommandProcessor`, `StandbyLagMonitor`, `MatchingHaMetrics`, `AuctionManager`, `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore`, `InstrumentStateStore`) to `java-conventions.md` §2 market-matching table. Issue closed.

12. **~~Update java-conventions.md §2 market-session table (AL-20)~~** — **RESOLVED 2026-04-03.** Table expanded to 44 classes matching the current `market-session.md` §3 Class Inventory, including all Features 008, 014, 016, 017, 020, 021, 027 additions plus 3 new auth classes (`PasswordAuthenticator`, `CertificateCompIdValidator`, `AuthFailureThrottler`). Issue closed.

13. **Publish system design for features 018, 022, 025, 026, 028, 029:** These six features have no system design. Implementation should not begin on any of them until requirements and design are approved. The team should not be blocked by these — all designed features can proceed independently.

### Tier 3 — Documentation Improvements

14. **Add CI pipeline documentation to build-and-test.md §4:** Still marked "Not yet documented." A skeleton covering Maven Surefire, JaCoCo, SBE code generation gate, and Testcontainers for sink modules should be added before implementation begins.

15. **Add Error Handling section to java-conventions.md §4:** Still marked "Not yet documented." Pool exhaustion, transport queue full, and admin command timeout error handling conventions should be standardised before implementation.

16. **Add Code Style section to java-conventions.md §5:** Still marked "Not yet documented." Checkstyle or Spotless configuration should be committed before the first compilation run.

17. **Add a "Module design updates required" checklist to each feature design template:** Features 012–017, 020–021, and 023 all added classes to modules but several module designs were not updated in parallel (partly resolved in this cycle, some still pending). Adding a mandatory checklist item to future feature design documents — listing which module designs must be updated before the feature is considered design-complete — would prevent recurrence of this gap pattern.

18. **Verify market-app.md MatchingConfiguration lists all Feature 016 wiring:** Feature 016 adds `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore` to `InstrumentProcessor`. Confirm `MatchingConfiguration` @Bean for `InstrumentProcessor` passes these as constructor arguments, and update §4 if not.

19. **Verify market-app.md SequencerConfiguration wires EmbeddedSequencer for Topology A:** `market-sequencer.md` defines `EmbeddedSequencer` as the adapter used when the sequencer runs in-process (Topology A). Confirm `SequencerConfiguration` in `market-app.md` conditionally creates an `EmbeddedSequencer` @Bean for Topology A and a standalone `SequencerProcessor` for Topologies B/C. Add a design note if not already present.
