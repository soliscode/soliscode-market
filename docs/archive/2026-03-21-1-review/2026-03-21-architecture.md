# Design Review: System Architecture — 2026-03-21

> Reviewer: agents/system-review/architecture-reviewer.md

---

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **Architecture §5 — Sequencer NFR gap:** No explicit RTO or RPO target is stated for sequencer failover. Architecture §3.9a documents the sequencer's planned and unplanned failover protocol but the constitution's NFR table (N-01 through N-10) contains no latency bound for sequencer failover. Recommend adding a sequencer-specific NFR (e.g., "sequencer unplanned failover ≤ etcd TTL + one Chronicle Queue segment drain, default ≤10 s") or explicitly stating it is subsumed by the matching-layer RTO calculation.

2. **Architecture §3 / Build-and-test §2 — `market-admin` threading model not in architecture data flows:** The `market-admin` module and its `AdminCommandHandler`/`AdminCommandProcessor` path are documented in java-conventions.md and build-and-test.md but there is no data-flow diagram in architecture.md for the operator admin command path (halt, resume, kill switch, instrument state transition). Recommend adding a §3.5a-equivalent sequence diagram for the admin command flow (operator → AdminTransport → AdminCommandHandler → matching layer MPSC → AdminCommandProcessor).

3. **Architecture §5 / Config schema — `market.sessions.tcp-keepalive-idle-seconds` referenced in success criterion #7 but not in the configuration schema table:** Constitution success criterion #7 explicitly references `market.sessions.tcp-keepalive-idle-seconds` as a tunable for TCP disconnect detection latency. This key does not appear in the configuration enum values table in framework-patterns.md §8, nor in the YAML examples in build-and-test.md. Recommend adding it to the config schema documentation and the build-and-test.md Topology A YAML example.

4. **Domain model / API contracts — `market-admin` SBE template IDs documented in java-conventions.md but AdminCommand/AdminResponse field tables absent from api-contracts.md:** Template IDs 7 and 8 appear in the SBE field-values appendix. The api-contracts.md document covers MatchingCommand, MatchingEvent, PriceReference, BookChanged, RfqCommand, and RfqEvent exhaustively but omits AdminCommand and AdminResponse wire format tables. Recommend adding AdminCommand and AdminResponse field tables to api-contracts.md §2.

5. **Feature scope — incremental market data feed stated as in-scope (constitution §2) but architecture §3.6 uses full-snapshot model only:** The constitution lists "incremental market data feed" as an in-scope v1 feature. The architecture's data flow §3.6 and ADR 007 describe only a full-snapshot model. ADR 007 notes the pool model is chosen to "preserve every event in FIFO order, required to support a future incremental feed" — implying the delta feed is future work. The constitution text should be reconciled with the architecture's actual design.

6. **Config schema gap — `market.rfq.max-concurrent-rfqs` and `market.matching.order-state-pool-size` startup validation not listed in `MarketConfigValidator` table:** Framework-patterns.md §9 lists four startup validations. The startup validation table does not include checks for `max-concurrent-rfqs > 0` or for pool sizes being positive. Recommend extending the MarketConfigValidator constraint table to include pool-size bounds.

---

## Layer Isolation Assessment

**Overall: Enforced at module and compile-time boundaries.**

The module dependency graph in build-and-test.md §2 enforces the constitution's isolation laws exactly:

- `market-session`, `market-matching`, and `market-rfq` each depend only on `market-api`. Neither references the other, nor any transport or codec implementation. The compiler rejects violations before runtime.
- `market-app` is the sole module that imports all business layers simultaneously. Dependency injection via Spring profiles and `@ConditionalOnProperty` is confined to `market-app`; no business module carries Spring annotations.
- `market-sequencer` is the documented sole exception: it depends on `market-transport` to own `SequencerLogTransport` and the Chronicle Queue appender. This exception is explicitly noted in the constitution, build-and-test.md, ADR 010, and the sequencer component overview.
- `market-admin` depends on `market-api` and `market-transport` only — consistent with the isolation law. It does not depend on any business-logic module.
- The RFQ engine (`market-rfq`) is correctly placed: it depends only on `market-api`, communicates with the session layer through the existing `Transport<C,E>` interface with `RfqCommand`/`RfqEvent` types, and has zero compile-time coupling to `market-matching`.
- Pre-trade validation (`PreTradeValidator`) lives inside `market-session`. The session layer resolves all FIX/business validation locally and only forwards structurally valid commands to the sequencer.
- Shared data stores (`OrderContextStore`, `LastTradePriceCache`, `BestPriceCache`, `KillSwitchRegistry`) are owned entirely by the session layer. The matching layer knows nothing about their existence.
- The `InstrumentStateStore` / `SessionTradingStateCache` split is clean: the matching layer owns `InstrumentStateStore` (single-threaded, matching-thread-only); the session layer reads a separate `SessionTradingStateCache` populated by the admin/scheduler thread.

**One minor observation (non-blocking):** `TradeCaptureReportBuilder` and `DropCopyDispatcher` in `market-session` consume fill events and produce FIX `TradeCaptureReport` messages for drop copy sessions. The data flow for this path is not independently diagrammed in architecture.md. This is a documentation gap only; the isolation is structurally sound.

---

## Threading Model Assessment

**Overall: Well-specified and consistent with low-latency requirements.**

| Thread | Module | Isolation | Queue role |
|--------|--------|-----------|------------|
| Session thread (one per QFJ session) | market-session | Owns `SessionHandler`, `FIXTranslator`, `PreTradeValidator`, `OrderContextStore` | Produces to inbound MPSC; drains per-session outbound SPSC |
| Sequencer thread (one per shard) | market-sequencer | Owns `SequencerProcessor`, `SequencerLogWriter` | Drains inbound MPSC; appends to Chronicle Queue |
| Matching thread (one per InstrumentProcessor group) | market-matching | Owns `OrderBook`, `StopList`, `OrderManager`, `MatchingEngine` | Tails `SequencerLogTransport`; writes to per-session SPSC and off-path queues |
| RFQ consumer thread | market-rfq | Owns `RfqEngine`, `RfqRegistry`, `RfqProcessor` pool | Drains RFQ MPSC; writes to per-session SPSC |
| RFQ timer thread | market-rfq | Owns `QuoteWindowManager`, `PerQuoteExpiryMonitor` | Writes synthetic `RfqCommand` frames to RFQ MPSC |
| Market data thread | market-marketdata | Owns `DepthCacheStore`, `SnapshotPublisher` | Tails `BookChangedLogTransport` SPSC |
| Audit consumer thread | market-audit | Owns `AuditEventConsumer` | Tails Chronicle Queue event log independently |
| Background I/O thread | market-matching | Snapshot flush | Polls `snapshotReady` volatile; writes to disk |
| MetricsReporter thread | market-app | Off-heap counter bridge | Reads Agrona counter slots; writes Micrometer registry |
| GTD expiry thread | market-session | `GtdExpiryMonitor` | Low-priority; synthesizes Cancel commands |
| Drop-copy consumer thread (T-DC) | market-session | `DropCopyConsumerThread` | Drains per-session DC MPSC queues in round-robin |

**Single-writer principle:** Each mutable data structure is owned by exactly one thread. `OrderBook`, `StopList`, and `OrderManager` are written only by the matching thread. `SessionState` and `OrderContextStore` are written only by the session thread. `DepthCacheStore` is written only by the market data consumer thread.

**Queue discipline:** All inter-thread data flows use JCTools `MpscArrayQueue` (many:1) or `SpscArrayQueue` (1:1). The use of the correct queue type for each cardinality is consistent throughout.

**One gap (condition #2 above):** The admin command thread path is not fully specified in the threading model. `AdminCommandProcessor` runs on a designated matching thread, and admin commands arrive via `AdminTransport`, but the threading diagram does not show who calls `AdminCommandHandler` and on which thread, or how admin commands transition from the session-layer thread pool to the matching thread's MPSC queue.

---

## Data Flow Coverage

**Overall: All major flows documented; one minor gap.**

| Flow | Location |
|------|----------|
| New limit order (no match) | Architecture §3.1 |
| New limit order (full match) | Architecture §3.2 |
| Order cancel | Architecture §3.3 |
| Order cancel/replace | Architecture §3.3a |
| Stop order activation | Architecture §3.4 |
| Cancel-on-disconnect | Architecture §3.5 |
| Kill switch signal path | Architecture §3.5a |
| Market data subscription | Architecture §3.6 |
| Crash recovery (startup, Topology B/C) | Architecture §3.7 |
| Periodic snapshot | Architecture §3.8 |
| Matching layer rolling update | Architecture §3.9 |
| Sequencer rolling update | Architecture §3.9a |
| RFQ engine rolling update | Architecture §3.10 |
| Market data rolling update | Architecture §3.11 |
| Session layer recovery and rolling update | Architecture §3.12 |
| Audit layer recovery | Architecture §3.13 |
| Graceful shutdown drain order | Architecture §3.14 |
| IOC and FOK order entry | Architecture §3.15 |

RFQ lifecycle data flows are captured in the domain model state machine and api-contracts.md but no sequence diagram is present in architecture.md. The PriceReference event path (matching layer → session SPSC → `BestPriceCache` → `PreTradeValidator` BEST_OPPOSITE check) is documented in api-contracts.md and ADR 008 but not shown in any architecture data flow diagram.

---

## NFR and Success Criteria Gaps

| NFR | Mechanism | Status |
|-----|-----------|--------|
| N-01 (≤1 ms round-trip) | ZGC required; CPU affinity documented; warm-up procedure in build-and-test.md §7-8; queue sizing formula | Covered |
| N-02 (≥10,000 orders/s per instrument) | Single-threaded matching per instrument; JMH benchmarks; pool sizing | Covered |
| N-03 (allocation-free hot path, Topology B/C) | Pre-allocated pools; exhaustion policy = REJECT; Topology A relaxation documented | Covered |
| N-04 (non-critical work off matching thread) | Market data, audit, logging all off-path via SPSC/off-heap | Covered |
| N-05 (no crossed book) | Post-submit invariant check (ADR 003); fuzz/property test in success criteria #8 | Covered |
| N-06 (independent testability) | Module boundary enforcement | Covered |
| N-07 (independent scaling) | Config-based instrument-to-shard assignment | Covered |
| N-08 (extensibility) | Pluggable `MatchingEngine`, `Transport`, `Codec`, RFQ strategy interfaces in `market-api` | Covered |
| N-09 (async logging) | Log4j2 async appender with `asyncQueueFullPolicy=Discard` | Covered |
| N-10 (RFQ GC impact, Topology B/C) | `RfqProcessorPool` pre-allocated; exhaustion = reject | Covered |

**Gap 1:** Success criterion #7 references `market.sessions.tcp-keepalive-idle-seconds` but this key is absent from all configuration schema documentation (Condition #3).

**Gap 2:** No explicit availability percentage, RTO, or RPO target is stated in the constitution's NFR table. The architecture documents the mechanism but does not express a target. Recommend adding an N-11 NFR stating the target RTO for unplanned matching-layer failover.

**Gap 3:** The constitution §2 lists nanosecond-precision timestamps at each order lifecycle stage for CAT/MiFID II RTS 25 compliance as in scope. No feature document covers which stages are timestamped, using which clock source, or how timestamps propagate through SBE encoding.

---

## Configuration Schema Gaps

Well-covered: Topology, transport, codec, persistence, queue capacities, pool sizes, thread counts, FIX session parameters, RFQ strategies, pre-trade checks, metrics, reference price store.

**Gaps:**

1. `market.sessions.tcp-keepalive-idle-seconds` — referenced in success criterion #7 but absent from schema documentation.
2. `market.sequencer.lease-check-on-write` — documented in ADR 010 but absent from framework-patterns.md §8 config enum table.
3. `market.sequencer.drain-timeout-ms` — referenced in architecture §3.14 graceful shutdown but not in the config schema table.
4. `market.persistence.audit-offline-max-hours` — referenced in Feature 009 Rule P-07a but not in the config schema table.
5. `market.matching.market-order-collar.width-bps` — referenced in framework-patterns.md §9 validation table but not in the config enum values table §8.

---

## High Availability Assessment

**Overall: Architecturally sound with appropriate active-passive patterns throughout; residual risks explicitly documented.**

**Matching layer:** Active-passive warm standby via shared sequencer log is the correct pattern for a single-writer state machine. The standby's RTO is bounded and the formula is documented: `RTO ≈ etcd_ttl + lag/replay_throughput`.

**Sequencer layer:** Active-passive with etcd lease and Chronicle Queue log tail as the restart source. The write-order invariant (log append before `SequenceNumberStore` update) prevents the store from leading the log.

**Fencing:** The etcd fencing token model (revision number as monotonically increasing token) is correctly applied. The known residual risk (JVM GC pause between lease check and `writeDocument()` completion) is explicitly documented in architecture §3.9 "Known Residual Risks" and accepted with ZGC mitigation.

**RFQ layer:** Separate sequencer, separate lease, separate standby — correctly isolated from the matching HA path. The `RfqTimerStateTracker` / `RfqTimerCommandPublisher` split cleanly handles timer state transition on failover.

**Market data layer:** No sequencer, no replay. The standby maintains a current `DepthCache` from the continuous `BookChanged` stream; on promotion the first snapshot is accurate.

**Session layer:** Does not use warm standby. Fast restart with event-log catch-up is the correct strategy. The `RecoveryHealthIndicator` gates Logon until both `OrderContextStore` replay and event-log catch-up complete.

**Audit layer:** Watermark-based catch-up only. The two-condition deletion guard (Rule P-07a: age threshold AND audit consumer watermark) protects regulatory records from premature deletion.

**One structural concern (non-blocking):** The session layer crash recovery in Topology C depends on an `EventLogRelayServer` hosted by the matching layer process. This relay is a new dependency not covered by any ADR or component overview. Its failure mode is documented in Feature 009 Rule P-18, but the relay's own HA posture, protocol, and failure detection are not yet documented. Recommend an ADR or component overview for `EventLogRelayServer`.

---

## Low Latency Assessment

**Overall: Architecturally sound and aligned with low-latency reference tactics throughout.**

**Allocation-free hot path:** The matching thread achieves zero per-order allocation: `OrderState` from pre-allocated pool, `OrderEntry` from pre-allocated pool, `StopEntry` sharing the same `OrderState` pool, `MatchingEvent` written directly into a pre-allocated `UnsafeBuffer`, `BookChanged` from per-instrument `DirectBuffer` pool. Pool exhaustion policy is REJECT (never ALLOCATE).

**Queue types:** All queues use JCTools `MpscArrayQueue`/`SpscArrayQueue`, which are false-sharing-padded. Queue capacities are powers-of-two and validated at startup.

**Full-queue handling:** The session thread emits an immediate `ExecType=Rejected` on a full inbound MPSC, never spinning. The matching thread drops events on a full outbound SPSC (never blocks). These are the correct drop-not-block policies.

**GC:** ZGC with generational mode is mandatory for Topology B/C, with min=max heap sizing, `AlwaysPreTouch`, and `DisableExplicitGC`. Log4j2 async appender uses `asyncQueueFullPolicy=Discard`.

**CPU affinity:** Kernel-level CPU isolation (`isolcpus=N`), `taskset`, and Agrona `AffinityLock` for matching threads — the full three-layer affinity approach.

**JIT-friendliness:** Hot-path interfaces are injected once at startup and are functionally monomorphic at runtime. Interface call sites on the matching hot path are therefore likely devirtualized by the JIT.

**One minor concern (non-blocking):** The `SortedLongKeyMap` O(N) insert/remove is acknowledged in java-conventions.md ("acceptable for N < ~500 active price levels"). For instruments approaching 500 price levels, insert/remove could approach ~25 µs at cache-miss costs. The existing metric instrumentation should include p99 matching latency per instrument to detect outliers on deep books.

---

## Design-Level Recommendations

1. **Document `EventLogRelayServer` for Topology C session-layer recovery.** Architecture §3.12 references it but no ADR, component overview, or feature design covers it. This is the highest-priority gap for Topology C production readiness.

2. **Add an admin command data flow diagram to architecture.md.** The kill switch path (§3.5a) is documented but the full admin command path (operator API → AdminTransport → session-layer AdminCommandHandler → matching-layer AdminCommandProcessor) is not diagrammed.

3. **Reconcile the incremental market data feed in-scope declaration.** The constitution lists it as v1 in-scope but ADR 007 and architecture §3.6 describe only full-snapshot delivery. Either add the delta-feed design or reclassify it as "architectural groundwork laid in v1; incremental feed deferred to v2."

4. **Specify the nanosecond audit trail capture.** Constitution §2 commits to nanosecond-precision timestamps at each lifecycle stage for CAT/MiFID II compliance. No feature document covers which stages are timestamped, using which clock source, or how timestamps propagate through SBE encoding.

5. **Add `market.sessions.tcp-keepalive-idle-seconds` to the config schema documentation.**

6. **Extend `MarketConfigValidator` table to cover RFQ and pool-size bounds.** Add: `max-concurrent-rfqs > 0`, `order-state-pool-size > 0`, and `rfq.max-concurrent-rfqs ≤ max-resting-orders`.

7. **Add AdminCommand and AdminResponse wire format to api-contracts.md.** The SBE template IDs (7 and 8) are defined but their field tables are absent.

8. **Consider adding an explicit availability NFR (N-11).** The constitution is strong on latency and throughput NFRs but silent on availability percentage and RTO/RPO targets.