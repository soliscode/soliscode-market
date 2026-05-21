# Design Review: System Architecture — 2026-03-27

> Reviewer: agents/system-review/architecture-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Section 3, Topology B/C socket vs. IPC choice]** The config schema defines `market.transport.type` as `IN_PROCESS`, `SOCKET`, or `HIGH_PERF`, and topology B documentation mentions "socket or high-performance shared-memory transport," but the mapping between topology B and the specific transport selection (which value to use) is only implied through the development YAML example (`SOCKET` for multi-process). No normative statement says "Topology B requires `SOCKET` or `HIGH_PERF`; Topology A requires `IN_PROCESS`." The bootstrap validation logic that rejects `IN_PROCESS` for Topology B/C is referenced indirectly but not explicitly documented.

2. **[Section 5, FIX-to-command translation — AdminCommand routing clarification]** The `AdminCommand` wire format lists state-changing commands (types 1–9) routed through the sequencer, and read-only queries (14–21) going directly to the target process. However, the architecture text (§3.5b) says admin commands are routed from `AdminCommandHandler` to the matching layer's MPSC queue, which implies going through the matching layer's inbound path, not explicitly through the sequencer. The routing decision for admin commands (whether they pass through the sequencer log for ordering guarantees, or bypass it) is not definitively resolved: the SBE wire format table says "routed through the sequencer for deterministic ordering," but the architecture diagram does not show an `AdminCommand → Sequencer → Matching` path. This creates ambiguity about whether kill-switch and state-transition commands get sequence numbers.

3. **[Section 6, N-06 testability]** The architecture identifies `InProcessTransport` as the Topology A seam, and `build-and-test.md` describes `market-test-support` and `market-system-tests`. However, there is no explicit architecture-level description of how the matching engine is tested in isolation from the session layer (i.e., what the unit-test seam is for the CLOB engine alone). The feature files reference unit tests but the architecture does not describe a test-double transport or mock session layer.

4. **[Section 6, SC-13 ClOrdID deduplication scope]** The architecture (§3.19) documents a per-session dedup window of the last 10,000 ClOrdIDs, configurable via `market.session.clordid-dedup-window-hours`. However, the config schema does not list a `market.session.clordid-dedup-window-size` key (only the hours variant), and it is not documented whether duplicate detection is global per-session or also spans reconnects (i.e., whether the dedup window survives a session restart). The cross-restart dedup guarantee is implied by `OrderContextStore` persistence but not stated explicitly.

5. **[Section 7, AdminCommand wire format vs. domain model — commandType 4 conflict]** The `MatchingCommand` commandType table (framework-patterns.md §2) lists `commandType=4` as `CancelAll`. The `AdminCommand` wire format also has a `commandType=22=CANCEL_ALL`. These are different messages on different channels, but the routing rules for how an admin CANCEL_ALL becomes a matching-layer `CancelAll` MatchingCommand (and whether it gets sequenced) are not explicitly bridged in the API contracts document. The mapping from `AdminCommand.CANCEL_ALL` → `MatchingCommand(commandType=4)` is implied by the admin command flow diagram but not stated as a wire-level contract.

6. **[Section 8, missing config keys]** Several config keys referenced in feature requirements or architecture text lack entries in the config schema table: `market.sessions.gtc-carry-over` (referenced in ADR-008 and Feature 008), `market.matching.max-instruments` (present in §5.9 but missing from §5.2 where matching config lives), and `market.persistence.command-log-min-retention-days` and `market.persistence.standby-watermark-path` (referenced in Feature 009 P-07b but absent from §5.9).

7. **[Section 9, health endpoint management port]** `RecoveryHealthIndicator` is documented in `framework-patterns.md` and surfaces on `/actuator/health`. `management.server.port` is defined in §5.1. However, it is not explicitly stated which module owns the health endpoint, nor is there a documented statement that the FIX acceptor is gated until `RecoveryHealthIndicator` returns `UP`. The gate is implied by the session layer startup sequence (§3.7.2) but the relationship between the Spring Actuator health endpoint and the FIX acceptor gate is not documented as a formal contract.

8. **[Section 11, SequenceNumberStore storage medium and fsync policy]** ADR-010 and `sequencer/overview.md` state the `SequenceNumberStore` writes to a "metadata file" and that the log tail is used as the authoritative restart source (the store is a consistency check). The storage medium is "metadata file" but its format, flush policy, and fsync behavior are not documented in the config schema or component overview. The RPO risk window (if the store is not flushed before a crash) is acknowledged for the overall log (page-cache only, ≤30s) but not separately for the `SequenceNumberStore` itself.

9. **[Section 12, RPO for the command log]** The architecture documents that Chronicle Queue uses OS page-cache writes (no fsync by default) and that machine-crash RPO is bounded by the OS page-cache flush interval, which is accepted as risk R-006. However, the constitution states "zero RPO" as the target for N-11 (sequencer failover). The documentation must explicitly reconcile this: process-crash RPO is zero (page cache survives), but machine-crash RPO is non-zero. This distinction is present in `sequencer/overview.md` but is not explicitly called out in the constitution or architecture as a documented exception.

10. **[Section 12, RTO breakdown]** The architecture provides the formula `RTO ≈ etcd_ttl_seconds + (lag_sequences / replay_throughput)` and a worked example for unplanned failover. However, there is no documented RTO breakdown by phase for the full startup sequence (snapshot load time + log replay time + sequencer reconnect time + OrderContextStore rebuild time). The architecture provides per-stage latency budgets for the hot path (§4.2) but not for the recovery path.

11. **[Section 13, single-implementation-per-interface JIT guarantee]** The architecture references JIT monomorphic call sites for `MatchingEngine` and states that swapping the engine requires no changes outside the wiring class. However, it is not documented that only one `MatchingEngine` implementation will be on the classpath at a time in production, or that the injected bean is `final`/non-virtual in the wiring. Without this, JIT megamorphic dispatch on the `MatchingEngine.submit()` call site adds latency that is not accounted for.

---

## Layer Isolation Assessment

**`market-api`** has no dependencies (correct; confirmed by `build-and-test.md` module graph). It is the root of the dependency tree.

**`market-session` → `market-api` only.** Confirmed by `build-and-test.md` and ADR-001. The session layer does not depend on `market-transport`, `market-matching`, or `market-rfq`. Transport and codec implementations are injected by `market-app`. One flag: `market-session` depends on Chronicle Queue for `EventLogCatchUpReader` (dependency-management.md note). This is called out as "an exception to the annotation-free isolation rule" but is described as a framework dependency, not a layer dependency — no compile-time dependency on `market-matching` is introduced. **Satisfied.**

**`market-matching` → `market-api` only.** Confirmed by `build-and-test.md`. Chronicle Queue and etcd (jetcd) are optional runtime dependencies, not compile-time layer crossings. `SnapshotWriter`, `EventLogWriter`, and `WatermarkStore` live in `market-matching` — they are persistence components local to the matching layer, not shared with the session layer. **Satisfied.**

**`market-rfq` → `market-api` only.** Confirmed. The RFQ engine communicates with the session layer through `RfqCommand`/`RfqEvent` over the Transport interface and with the matching layer by submitting a `MatchingCommand` pair for cross-trade execution. The final cross-trade `MatchingCommand` is submitted to the matching layer's MPSC queue, which is a runtime dependency (not compile-time). **Satisfied.**

**`market-sequencer` → `market-api` + `market-transport` (sole documented exception).** Confirmed by ADR-010 and `build-and-test.md`. The sequencer depends on `market-transport` because it wraps Chronicle Queue via `SequencerLogTransport`. No Spring, QuickFIX/J, or matching-engine class appears in its dependency graph. **Satisfied — documented exception.**

**`market-marketdata` → `market-api` only.** Confirmed. `BookChangedLogTransport` (Chronicle Queue or Aeron) is in `market-transport`, which is injected by `market-app`. `market-marketdata` does not directly import `InstrumentProcessor` or `BookChanged` matching classes. **Satisfied.**

**`market-audit` → `market-api` only.** Confirmed. The audit consumer tails the Chronicle Queue event log via `market-transport` infrastructure injected by `market-app`. **Satisfied.**

**`market-app`** is the only module that imports all layers. Enforced by Maven module structure. No `<exclusions>` are needed because the dependency graph has no cycles. **Satisfied.**

**`market-admin` → `market-api` + `market-transport`.** Confirmed. It does not depend on any business-logic module. **Satisfied.**

**Pre-trade validation (`PreTradeValidator`)** lives in `market-session`. It accesses `PositionStore`/`DailyVolumeStore` data through session-layer caches (`LastTradePriceCache`, `BestPriceCache`, `FirmTokenBucketRegistry`, `OrderContextStore`) that are all owned by the session layer. No cross-layer data access is required for pre-trade checks; matching-layer position data is not accessed directly. **Satisfied.**

**`OrderContextStore`, `ClOrdIdRegistry`, `ParticipantRegistry`** are all owned exclusively by `market-session`. The matching layer has no access to these stores. `ClOrdId` is carried in the command as an opaque audit field, not used for matching logic. **Satisfied.**

---

## Threading Model Assessment

All threads identified in the architecture (§4) are listed below with their owner, input, output, and shutdown hook status.

| Thread | Owner Module | Input | Output | Shutdown Hook Documented? |
|--------|-------------|-------|--------|--------------------------|
| Session (order-entry) pool — one per FIX session | `market-session` | FIX messages from QFJ | `MpscArrayQueue` (commands), per-session SPSC (reading FIX responses) | Yes — step 1: close acceptor, send Logout; step 3: wait for session threads to finish |
| Sequencer (single per shard) | `market-sequencer` | `MpscArrayQueue` from session threads | Chronicle Queue log | Yes — step 4: drain and flush, `drain-timeout-ms` |
| Matching pool (fixed size) | `market-matching` | `SequencerLogTransport` (tails Chronicle Queue) | Per-session SPSC, off-path queues | Yes — step 5: process all remaining sequenced commands |
| Session (market-data) pool | `market-session` (served by `market-marketdata` acceptor) | `MarketDataRequest` from subscribers | `DepthCache` snapshot | Implied by FIX acceptor shutdown; not explicitly listed in drain order |
| Market Data Consumer (single) | `market-marketdata` | `BookChanged`/`BookDelta` queue (SpscArrayQueue or Chronicle Queue) | `DepthCache`, FIX subscribers | Yes — step 7 |
| Audit Consumer (single) | `market-audit` | Chronicle Queue event log tailer | Trade records, watermark | Yes — step 8 |
| Snapshot I/O (background) | `market-matching` | `volatile snapshotReady` flag | Disk snapshot files | Yes — step 9, `awaitCurrentSnapshot()` |
| Metrics Reporter (periodic) | `market-app` | Agrona `CountersManager` off-heap | Micrometer registry | Not listed in drain order at step 10; implied by Spring lifecycle. **Flag: no explicit drain step.** |
| Async Log Appender (internal to Log4j2) | All modules | Async ring buffer | Log files | Yes — step 10 |
| GTD Expiry Monitor (low-priority background) | `market-session` | `PriorityQueue<GtdEntry>` | `MpscArrayQueue` (Cancel commands) | Yes — step 2: stop before MPSC queue declared drained |
| RFQ Command Consumer (single) | `market-rfq` | `MpscArrayQueue` from RFQ session threads | `RfqProcessor` state machines, per-session SPSC | Yes — implied by §3.14 RFQ timer stop and consumer drain sequence |
| RFQ Timer (single, shared by `QuoteWindowManager` + `PerQuoteExpiryMonitor`) | `market-rfq` | `PriorityQueue` deadlines | RFQ `MpscArrayQueue` (timer events) | Yes — step 2a: stop before MPSC consumer is drained |
| `SequencerConnectionManager` reconnect (background retry) | `market-session` | TCP connection events | Sequencer transport | Not listed as a separate thread lifecycle in drain sequence. Flag: reconnect retries should be cancelled before step 3 to avoid injecting commands during drain. |
| `LeaseHolder` heartbeat (background) | `market-matching` | Timer | etcd keepAlive | Implied by shutdown but no explicit drain step documented. |
| Drop-copy consumer thread (T-DC) | `market-session` | Per-session MPSC queues for drop-copy | FIX Port C | Not explicitly listed in graceful shutdown drain order. **Flag.** |
| Snapshot Scheduler (`@Scheduled`) | `market-app` | Spring scheduler | Control message to matching queue | Yes — step 9, cancel `@Scheduled` trigger before final snapshot |

**Gaps:**
- The **Metrics Reporter** thread is not listed in the graceful shutdown sequence. It reads Agrona counters via volatile-safe reads; it does not write to any shared mutable state, so its omission from the drain order is safe but should be documented.
- The **Drop-copy consumer thread** (`DropCopyConsumerThread`) is not listed in the graceful shutdown drain order. It drains MPSC queues from `DropCopyDispatcher`. If the process exits before this thread drains, the last few `TradeCaptureReport` messages may not be sent to drop-copy clients. This is a condition (not blocking) because drop-copy is off-critical-path.
- The **`SequencerConnectionManager` reconnect thread** is a background thread that should be stopped before step 3 to avoid injecting `submit()` calls after the MPSC is declared drained.

---

## Data Flow Coverage

| Data Flow | Documented? | Complete? | Notes |
|-----------|-------------|-----------|-------|
| New Limit Order (no match) | Yes — §3.1 | Complete | Sequencer path, session context lookup, ExecReport |
| New Limit Order (full match) | Yes — §3.2 | Complete | Both-sides fill, PriceReference edge |
| Order Cancel | Yes — §3.3 | Complete | |
| Order Cancel/Replace | Yes — §3.3a | Complete | Priority modes, stop list update, rejection path |
| Stop Order Activation | Yes — §3.4 | Complete | Cascade, same-thread direct call |
| Cancel-on-Disconnect | Yes — §3.5 | Complete | CancelAll path, audit routing |
| Kill Switch | Yes — §3.5a | Complete | Admin → CancelAll MPSC path |
| Admin Command | Yes — §3.5b | Partial | Read-only queries (14–21) bypass sequencer; the admin transport architecture (what process hosts the REST/CLI endpoint and how it connects to each target) is not fully specified |
| Market Data Subscription | Yes — §3.6 | Complete | Pool model, overflow policy |
| Incremental Market Data | Yes — §3.6a | Complete | `BookDelta`, typed queue, relay path |
| Crash Recovery (Topology B/C startup) | Yes — §3.7 | Complete | 9-step sequence with gate conditions |
| Periodic Snapshot | Yes — §3.8 | Complete | Split-phase, skip policy, write invariant |
| Matching-Layer Rolling Update | Yes — §3.9 | Complete | Both planned and unplanned paths |
| Sequencer Rolling Update | Yes — §3.9a | Complete | |
| RFQ Engine Rolling Update | Yes — §3.10 | Complete | |
| Market Data Layer Rolling Update | Yes — §3.11 | Complete | |
| Session Layer Recovery | Yes — §3.12 | Complete | |
| Audit Layer Recovery | Yes — §3.13 | Complete | |
| Graceful Shutdown | Yes — §3.14 | Mostly complete | Drop-copy consumer thread omission noted above |
| IOC/FOK Entry | Yes — §3.15 | Complete | REJECT_IF_EMPTY, zero-fill cancellation |
| GTD Order Expiry | Yes — §3.16 | Complete | Both Topology A and B/C |
| RFQ End-to-End | Yes — §3.17 | Complete | Phases 1 and 2 |
| Order Cancel/Replace for IOC/FOK | Yes — §3.15 | Complete | OrderCancelReject |
| Multi-level partial fill (resting order accumulates fills across multiple incoming orders) | Implied by §3.2 (multi-level sweep) | Implied | No explicit sequence diagram, but the rule is stated in Feature 001 Rule 4; acceptable as implied |
| Market data snapshot request (initial subscription) | Yes — §3.6 `DepthCache` snapshot | Complete | |
| Multi-instrument session (one session trading multiple instruments) | Implied | Implied | `allowed-instruments` per session enforced by pre-trade validator; operationally implied |
| Drop-copy delivery | Yes — §3.20 | Complete | |
| Reference price cold start | Yes — §3.18 | Complete | |
| OrderContextStore two-phase rebuild | Yes — §3.19 | Complete | |
| Trade bust/correction | Partial | Partial | `BustCorrectionEvent` wire format defined; no end-to-end flow diagram from `AdminCommand(CORRECT/BUST)` to `ExecutionReport(ExecType=H/G)` delivery |

**Missing flows that affect success criteria:** No explicit flow gap prevents any success criterion from being verifiable. The trade bust/correction path is the most significant underdocumented flow.

---

## NFR and Success Criteria Gaps

### NFRs

| NFR | Design Mechanism | Status |
|-----|-----------------|--------|
| N-01 ≤1ms round-trip | Per-stage latency budget (§4.2), ZGC requirement, Topology A estimated p99 15–75µs | Present |
| N-02 ≥10K matched orders/s | Instrument-pinned threads, allocation-free matching, JMH benchmark | Present |
| N-03 Allocation-free critical path | `OrderEntryPool`, `OrderStatePool`, SBE flyweights, `DirectBuffer` pools, pre-allocated queues; N-03 relaxed for Topology A | Present |
| N-04 Off-path work offloaded | Audit consumer, market data consumer, metrics reporter threads | Present |
| N-05 No crossed books | `ClobMatchingEngine` invariant check after every `submit()` (ADR-003); fail-fast throw | Present |
| N-06 Testability | Module isolation; `InProcessTransport` as seam; `market-test-support`, JUnit 5 + AssertJ | Present — gap: no architecture-level description of unit-test seam for CLOB engine in isolation (Condition 3) |
| N-07 Scalability | Instrument-pinned threads, static shard assignment, config-only instrument addition | Present |
| N-08 Extensibility | `MatchingEngine` interface in `market-api`; `Transport` interface; strategy interfaces for RFQ | Present |
| N-09 Structured logging | Log4j2 async appender (LMAX Disruptor-backed), SLF4J, one-line-per-event format | Present |
| N-10 RFQ GC impact | `RfqProcessorPool` (ArrayDeque-backed fixed pool), `QuoteCollector` pre-allocated, pool-exhaustion rejection | Present |
| N-11 Sequencer failover | etcd lease TTL, standby tails same log, `SequenceNumberStore` durability; RTO formula documented | Present — gap: process-crash vs. machine-crash RPO not reconciled with constitution (Condition 9) |

### Success Criteria

| SC | Criterion | Design Mechanism | Status |
|----|-----------|-----------------|--------|
| SC-1 | FIX logon/logout | Feature 005, QFJ session layer, `MarketAcceptor` | Present |
| SC-2 | Two opposing limit orders produce fill reports | `ClobMatchingEngine.submit()`, Fill event, SPSC path | Present |
| SC-3 | Partial fill preserves queue priority across cancel/replace | Feature 001 Rule 5, `PRESERVE_ON_DECREASE_ONLY` mode | Present |
| SC-4 | Cancel removes resting order, sends Cancelled | Feature 002 / §3.3 | Present |
| SC-5 | Cancel/replace quantity-decrease preserves priority | Feature 001 Rule 5 | Present |
| SC-6 | Market order consumes all liquidity, residual cancelled | Feature 001 Rule 4 | Present |
| SC-7 | Cancel-on-disconnect, heartbeat-based detection, `tcp-keepalive-idle-seconds` | Cancel-on-disconnect, detection latency bound documented | Present |
| SC-8 | No crossed book | N-05 invariant check | Present |
| SC-9 | Pluggable matching strategy swap | `MatchingEngine` interface, `market-app` wiring only | Present |
| SC-10 | Throughput ≥10K/s | JMH benchmark, `BusySpinIdleStrategy` in B/C | Present |
| SC-11 | Crash recovery with pre-crash orders intact | Snapshot + log replay, `SequencerLogReplayer`, idempotency guard | Present |
| SC-12 | Command logged but not yet processed applied exactly once | P-02 idempotency guard, `lastAppliedSeqNo` tracking | Present |
| SC-13 | Snapshot + pre-snapshot log trim, recovery from snapshot only | P-05, P-06, P-07 log retention rules | Present |
| SC-14 | Market depth = N yields min(N, levels) bid/ask entries | `market.market-data.depth`, `BookChanged` variable level count, `DepthCache` | Present |
| SC-15 | Multi-dealer RFQ collects quotes, ranks, executes | Feature 011, `QuoteSelector`, `AnonymizationFilter`, `DealerRouter` | Present — max 20 dealers |
| SC-16 | Swapping window/selection/anonymization strategy requires no code change | Strategy interfaces in `market-api`, `market-app` wiring | Present |
| SC-17 | RFQ fill does not affect order book | `LastTradePriceCache` venue-segmented, fully isolated execution paths | Present |
| ClOrdID dedup | Per-session 10,000 ClOrdID window, `OrderContextStore` persistence | Present — cross-restart dedup gap noted (Condition 4) |

---

## Configuration Schema Gaps

| Expected Key | Present? | Notes |
|-------------|---------|-------|
| `market.topology` | Yes | `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` |
| `market.matching.thread-count` | Yes | |
| `market.matching.cancel-replace-priority` | Yes | |
| `market.matching.self-match-prevention` | Yes | |
| `market.matching.market-order-no-liquidity` | Yes | |
| `market.order-entry.port` | Yes | (checklist used `market.session.port`; actual key is `market.order-entry.port`) |
| `market.rfq.fix-port` | Yes | |
| `market.market-data.port` | Yes | |
| `market.market-data.depth` | Yes | |
| `market.order-entry.default-heartbeat-interval` | Yes | (per-session override is `sessions[].heartbeat-interval`) |
| `sessions[].cancel-on-disconnect` | Yes | |
| `market.pre-trade.price-band.width-bps` | Yes | |
| `market.pre-trade.transact-time-max-age-seconds` | Yes | |
| `market.persistence.enabled` | Yes | |
| `market.persistence.snapshot-interval-seconds` | Yes | |
| `market.persistence.command-log-dir` | Yes | |
| `market.metrics.latency-sample-rate` | Yes | |
| `market.metrics.reporting-interval-seconds` | Yes | |
| `market.sessions.gtc-carry-over` | **Missing** | Referenced in ADR-008 and Feature 008 — Condition 6 |
| `market.persistence.command-log-min-retention-days` | **Missing** | Referenced in Feature 009 P-07b — Condition 6 |
| `market.persistence.standby-watermark-path` | **Missing** | Referenced in Feature 009 P-07b (Topology B only) — Condition 6 |

---

## High Availability Assessment

### Sequencer

- **Redundancy model:** Active-passive with etcd TTL lease (ADR-011). Confirmed.
- **Failover strategy:** Warm standby continuously ready to resume. Unplanned failover window = etcd TTL (default 10 s). Planned failover = drain + lease release (client-visible gap ≈ 0).
- **Failure detection:** etcd lease TTL expiry (heartbeat interval ≤ TTL/2, defaults 3s/10s). Confirmed.
- **Split-brain prevention:** `lease-check-on-write=true` (mandatory in B/C) — sequencer verifies lease before every `appender.writeDocument()`. Residual risk window (GC pause between check and write) documented and mitigated by ZGC requirement.
- **RPO:** Process crash = zero (page cache survives). Machine crash = up to OS page-cache flush interval. Discrepancy with N-11 "no state loss" is Condition 9.
- **`SequenceNumberStore` format not documented:** medium (flat file), record size, and fsync policy are unspecified — Condition 8.

### Matching Layer

- **Redundancy model:** Active-passive with etcd TTL lease. Standby continuously tails sequencer log. Confirmed.
- **Failover strategy:** Warm — no lag gate, promotable regardless of lag. RTO formula documented with worked example.
- **Recovery:** Snapshot-and-replay. `SnapshotLoader` + `WatermarkStore` + `SequencerLogReplayer`. Snapshot atomicity and watermark atomicity both documented.
- **Dual-write anti-pattern:** Avoided. Command log is sole source of truth.
- **RTO breakdown by phase:** Not documented — Condition 10.

### Session Layer

- **Redundancy model:** No warm standby — fast restart with event-log catch-up. Justified: FIX client connections cannot be pre-accepted by a standby. Documented.
- **Recovery:** Event-log catch-up, `OrderContextStore` rebuild, QFJ message store resend. Complete sequence in §3.12.

### Market Data Layer

- **Redundancy model:** Active-passive with etcd TTL lease. Standby continuously tails `BookChanged` stream. `DepthCache` is derived state (no snapshot needed). Documented.
- **Failover:** Unplanned failover window = etcd TTL. Standby promotes, starts FIX acceptor. Subscribers reconnect and resubscribe.

### RFQ Engine

- **Redundancy model:** Active-passive with separate etcd lease key. Standby tails RFQ sequencer log with timer state reconstruction (absolute epoch timestamps). Documented.
- **Timer fidelity:** `FIRED_PENDING` state tracks timers that fired during standby window; submitted idempotently on promotion. Documented.

### Audit Layer

- **Redundancy model:** No standby — watermark-based catch-up on restart. Event log retention ensures catch-up is possible. P-07a double-guard prevents deletion before audit consumer watermark advances. Documented.

### Graceful Degradation

- **Market data failure:** matching and order entry continue. `BookChanged` pool exhaustion drops events with counter and WARN. Documented.
- **Audit consumer failure:** Topology A: drop-on-full with counter. Topology B/C: Chronicle Queue buffers during outage; catch-up on restart. Documented.
- **Sequencer unavailability:** orders rejected with explicit FIX reason. Resting orders unaffected. Documented in §3.7.4.
- **Load shedding:** inbound MPSC overflow rejects with `OrdRejReason=99, Text="Throttled — internal queue full"`. Documented in §4.1.

---

## Low Latency Assessment

### Allocation Strategy

- **Architectural law:** N-03 stated in constitution as architectural NFR with explicit Topology A relaxation. Hot path explicitly defined. **Satisfied.**
- **Hot path building blocks:** `OrderEntryPool`, `OrderStatePool`, `StopEntryPool`, `DirectBuffer` pools, `SortedLongKeyMap` pre-allocated arrays, mutable pre-allocated POJOs. All documented.
- **Session thread allocation:** acknowledged as "QFJ `Message` allocation; GC risk on session thread" in the latency budget (§4.2). Documented separately and acknowledged. **Satisfied.**
- **RFQ allocation:** N-10 documents the equivalent constraint. `RfqProcessorPool` and pre-allocated timer commands. Documented.

### Threading Model and Queue Design

- **Single-writer principle:** Each `InstrumentProcessor` is the sole writer of all state for its instrument. Documented explicitly. **Satisfied.**
- **Queue type/capacity/backpressure:** All major queues documented in §4.1 with types, overflow policies. Queue types match producer/consumer cardinality. **Satisfied.**
- **Wait strategy:** `BusySpinIdleStrategy` in Topology B/C, `SleepingIdleStrategy` in Topology A, selected automatically from `market.topology`. Documented.
- **Core affinity:** Topology B/C: `isolcpus` + `taskset` + Agrona `AffinityLock`. Documented in `build-and-test.md §7`.
- **Off-path consumers never backpressuring matching thread:** Both audit and market data documented as non-blocking from matching thread perspective. **Satisfied.**

### Latency Budget

- **Per-stage budget:** Present in §4.2 for Topology A. Topology B/C delta documented. **Satisfied.**
- **Chronicle Queue write latency:** Documented as "1–5 µs p99" per append. Fsync policy (OS page cache only by default; `fsync=true` as non-default option) documented. **Satisfied.**
- **Pre-trade O(1) checks:** All 29 rules are sequential with no I/O. Firm-level `FirmTokenBucket.tryConsume()` is `synchronized` — not on the matching hot path but a potential session-thread contention point for high-fanout firm sessions. Not explicitly called out in latency budget.

### JVM-Level Architecture Decisions

- **GC collector:** ZGC + `ZGenerational` required for Topology B/C production. Shenandoah acceptable alternative. G1 explicitly not recommended. Documented. **Satisfied.**
- **Warm-up procedure:** 60-second synthetic traffic at ≥10% peak rate using `WARMUP` session, verified via `/actuator/metrics`. Documented. **Satisfied.**
- **Single-implementation-per-interface:** Not explicitly documented — Condition 11. Only one `MatchingEngine` implementation will be on the classpath in production, but this is not stated as a deployment constraint or startup check.

---

## Design-Level Recommendations

1. **Add a normative topology-to-transport mapping table** to §2 or §6 stating which `market.transport.type` values are valid for each topology, and document that `MarketConfigValidator` enforces this at startup.

2. **Document the `AdminCommand` sequencing path explicitly.** Clarify in §3.5b and the AdminCommand wire format section whether state-changing admin commands (types 1–9) pass through the sequencer or bypass it. If they bypass the sequencer, document the ordering implications for kill-switch vs. NewOrder race conditions.

3. **Add missing config keys** (`market.sessions.gtc-carry-over`, `market.persistence.command-log-min-retention-days`, `market.persistence.standby-watermark-path`) to the config schema table in §5 with types, defaults, and topology applicability.

4. **Expand the graceful shutdown sequence** (§3.14) to include: Metrics Reporter thread stop (before step 10), Drop-copy consumer thread drain (after step 8, before step 9), and `SequencerConnectionManager` reconnect thread cancellation (before step 3).

5. **Document a trade bust/correction end-to-end flow diagram** (§3.21 or similar), showing the path from operator `AdminCommand(CORRECT/BUST)` through the sequencer to `BustCorrectionEvent` emission to `ExecutionReport(ExecType=H/G)` delivery.

6. **Reconcile the N-11/RPO statement.** Add an explicit note to the constitution or N-11 NFR definition clarifying that "no state loss" applies to process-crash scenarios; machine-crash RPO is bounded by OS page-cache flush interval and is accepted risk R-006.

7. **Document the `SequenceNumberStore` storage format** in the sequencer overview or ADR-010: file format, record size, flush policy, and whether `FileChannel.force()` is called after each write. Quantify the inconsistency risk window.

8. **Add an RTO breakdown by phase** to §3.7 or the N-11 definition: snapshot load time + log replay time + sequencer reconnect time + `OrderContextStore` rebuild time, with approximate per-phase bounds.

9. **Document the single-implementation JIT constraint** for `MatchingEngine.submit()` as a deployment invariant: only one concrete `MatchingEngine` implementation should be present on the production classpath to ensure monomorphic dispatch.

10. **Describe the CLOB engine unit-test seam** in the architecture (briefly): direct `ClobMatchingEngine` instantiation, no QFJ, no transport, satisfying N-06 for matching-layer isolation.
