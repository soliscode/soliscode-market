# Design Review: System Architecture — 2026-03-14

> Reviewer: agents/system-review/architecture-reviewer.md

I have now read all required documents. I have comprehensive coverage of the architecture. Let me produce the structured review report.

---

## Review Status: APPROVED WITH CONDITIONS

## Conditions

1. **[Section 4 — Threading Model, Shutdown]** The graceful shutdown sequence is documented in §3.14 of architecture.md. However, the documented sequence does not explicitly call out how the RFQ Timer thread is stopped relative to the RFQ Command Consumer thread. Since the RFQ Timer thread submits synthetic commands to the RFQ command queue, it must be stopped before the RFQ Command Consumer is drained, following the same rule that applies to the GTD Expiry Monitor. This ordering should be added to §3.14.

2. **[Section 4 — Threading Model, Sequencer Shutdown Hook]** The graceful shutdown sequence in §3.14 step 4 ("Sequencer drains and flushes Chronicle Queue log") is stated only at summary level. The sequencer's shutdown hook — specifically, whether it drains its `MpscArrayQueue` fully before closing the Chronicle Queue appender, and how it signals readiness to the matching layer — is not documented in the sequencer component overview or the architecture. This is implied by the overall drain sequence but should be explicitly stated in the sequencer overview.

3. **[Section 4 — Threading Model, Snapshot Thread Safety]** The snapshot protocol (§3.8) documents that the matching thread serializes state into a pre-allocated `UnsafeBuffer` and sets `volatile snapshotReady = true`, and the background I/O thread polls that flag. The safety of this handoff — specifically that the matching thread does not modify the buffer after setting `snapshotReady` and before the I/O thread clears it — is mechanically correct given the volatile flag acts as a memory barrier, but this invariant (the matching thread must not write the buffer during the flush phase) is stated only implicitly. It should be explicitly documented as an invariant in the snapshot protocol.

4. **[Section 5 — Data Flow Coverage, Cancel/Replace Flow]** The architecture documents seven explicit data flows, and §3.15 covers IOC/FOK and §3.16 covers GTD expiry. However, there is no explicit data flow diagram for `OrderCancelReplaceRequest`. The `pendingReplace` flag protocol is fully documented in the domain model, but the end-to-end sequence (FIX client → session layer → sequencer → matching → response → session → client) is not diagrammed. Given the complexity of the `pendingReplace` flag interaction, this gap should be filled with a data flow entry.

5. **[Section 6 — NFR Traceability, N-06 Test Seam]** NFR N-06 (each layer independently unit-testable) is enforced structurally by the module dependency graph and by `InProcessTransport`. However, there is no architecture-level statement describing how `market-matching` is tested in isolation (i.e., what test double stands in for the inbound command source and the outbound event consumer). The JMH benchmark in `market-matching` covers throughput, but there is no documented test seam for injecting commands without the session layer. This should be documented as a short note in the build-and-test or framework-patterns reference.

6. **[Section 6 — Success Criteria, SC-7 OrdRejReason]** The architecture documents that a market order with no liquidity can be `CANCEL`led or `REJECT`ed based on `market.matching.market-order-no-liquidity`, and Rule R9 (price collar) documents `OrdRejReason=0` for collar rejections. However, there is no explicit statement of which `OrdRejReason` code is emitted when a market order is rejected by `REJECT_IF_EMPTY`. The feature requirement (Rule 8 in Feature 001) documents only the mode, not the rejection code. This should be specified in the API contracts error codes table.

7. **[Section 6 — Success Criteria, SC-13 ClOrdId Scope]** The `ClOrdIdRegistry` (secondary index on `OrderContextStore`) is per-session, and the D-1 rule in Feature 004 prevents reuse within a session. The architecture is clear. However, the architecture does not document what happens if the same `ClOrdID` is used by two different sessions for two different orders — whether this is permitted, and whether the matching layer needs to distinguish between them. Given orderId encoding (session bits in the upper 16 bits), this is safe, but the explicit statement is missing. A one-line documentation addition to the domain model or api-contracts would close the gap.

8. **[Section 7 — API Contract, MatchingEvent Missing Fields]** The `MatchingEvent` wire format table in `api-contracts.md` carries `execType` values 0–6. The SBE appendix in `java-conventions.md` maps `execType` numeric value `8` to Rejected, but the api-contracts table only lists `4` (Rejected). Cross-referencing: the ExecType-to-SBE mapping table in api-contracts uses SBE value `8` for Rejected but `4` for Cancelled. The SBE appendix in java-conventions shows `execType` values 0–6 for MatchingEvent (0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired). There is no value `8` in the appendix for MatchingEvent, but the api-contracts ExecType mapping table uses `8` for Rejected. This inconsistency between the two documents should be reconciled: the SBE appendix in java-conventions should be the normative source, and api-contracts should reference it rather than re-listing SBE values independently.

9. **[Section 8 — Configuration Schema, Missing Keys]** Several config keys present in the feature requirement documents and config schema are absent from the checklist template or inconsistently named across documents. Specific gaps:
   - `market.session.cancel-on-disconnect` is not present as a top-level key; it is a per-session boolean (`market.sessions[].cancel-on-disconnect`). The checklist expected a global key; the per-session key is correct and should be noted as intentional.
   - `market.session.heartbeat-interval` is not a top-level key; it is per-session (`market.sessions[].heartbeat-interval`) with a global default (`market.order-entry.default-heartbeat-interval`). This should be clarified in the config schema documentation.
   - `market.metrics.latency-sample-rate` appears in Feature 010 config as the parameter name but the architecture schema §5.9 calls it `market.metrics.latency-sample-rate`. These are consistent — no action needed. However, the schema §5.9 omits `market.metrics.latency-window-size` (present in Feature 010 config but not in §5.9). This should be added to §5.9.
   - `market.persistence.directory` is referenced in the CLAUDE.md but the actual schema uses `market.persistence.command-log-dir`, `market.persistence.event-log-dir`, etc. — separate per-log-type keys. The CLAUDE.md reference to a single `market.persistence.directory` should be updated.

10. **[Section 9 — Operational Readiness, Chronicle Queue Failure Handling]** The persistence edge cases table in Feature 009 states "Append failure on command log, event log, or OrderContext log: FATAL + process exit." This is documented. However, the architecture does not document what the sequencer does on Chronicle Queue append failure (disk full, I/O error). Given the sequencer is the sole writer of the command log, an append failure there would halt command ordering. The failure mode (FATAL + exit) should be explicitly stated in the sequencer overview, as it is not currently covered in §3.7 or the sequencer component overview.

11. **[Section 9 — Operational Readiness, FIX Reconnect Beyond CoD]** The architecture documents the Cancel-on-Disconnect flow and the reconnect sequence. For sessions with `cancel-on-disconnect=false`, the architecture notes that resting orders remain in the book and GTC orders are cancelled at market close. However, the case of a brief TCP disconnect followed by reconnect — where in-flight orders have been filled during the disconnect window — relies on the session layer's event-log catch-up to deliver fills via `ResendRequest`. This path is documented for crash recovery (§3.12) but not explicitly called out for a simple reconnect scenario with `CoD=false`. A short note should be added.

12. **[Section 12 — High Availability, RPO and fsync Policy]** The architecture states that the sequencer appends to Chronicle Queue. The fsync policy — whether each `SequencedCommand` is fsynced before the matching layer can read it, or whether OS page cache is relied upon — is not documented in the sequencer overview, the ADRs, or the architecture. The recovery-patterns reference identifies this as the dominant latency factor and a critical correctness decision. The current documentation (Feature 009 edge cases) says "Append failure: FATAL + exit" but does not state whether commands are acknowledged to the session layer before or after a durable fsync. This gap affects RPO: if page cache only, a machine crash loses the last batch of commands. This should be explicitly documented as a design decision (e.g., "per-entry fsync is not used for the sequencer log in v1; page-cache durability is relied upon; a machine crash may lose the most recently appended commands").

13. **[Section 12 — High Availability, RTO Breakdown]** The architecture references a TTL of 10 seconds (default) for the etcd lease, but does not provide an RTO breakdown by phase (detection + election + snapshot load + replay + readiness signal). Feature 009 Rule P-10 targets "recovery fast enough that FIX clients experience only a brief TCP disconnect" but does not quantify this. A target RTO (e.g., "target < 30 seconds") and a per-phase breakdown would make the design intent verifiable.

14. **[Section 13 — Low Latency, GC Collector Choice]** The JVM optimization reference recommends ZGC or Shenandoah as the collector choice and treats it as an architectural decision. The architecture, constitution, and dependency documents do not specify the GC collector. For Topology B/C (where N-03 applies), the GC collector choice is a JVM startup flag, but it should be documented as a recommended setting in the build-and-test or framework-patterns reference. The absence of this documentation means each deployment operator must independently discover the correct collector.

15. **[Section 13 — Low Latency, Warm-Up Procedure]** The JVM optimization reference specifies a warm-up procedure (process 50,000–100,000 synthetic orders per instrument before opening FIX acceptors). No such procedure is documented in the build-and-test reference or the operational setup. This should be documented as a recommended startup procedure for Topology B/C deployments.

16. **[Section 13 — Low Latency, Latency Budget Absent]** No per-stage latency budget is documented for the critical path. NFR N-01 states ≤1ms round-trip under moderate load on loopback, and the low-latency threading reference gives typical sequencer latencies (200ns–1µs without fsync, 50–200µs with fsync). These figures are not reconciled in the architecture. A simple table mapping each stage to an approximate latency target (even order-of-magnitude estimates) would make N-01 verifiable and flag architectural violations early.

---

## Layer Isolation Assessment

**market-session → market-api only:** Confirmed. ADR 001, build-and-test.md module graph, and java-conventions.md all confirm `market-session` depends only on `market-api`. `PreTradeValidator` in `market-session` accesses `PositionStore`, `DailyVolumeStore`, `LastTradePriceCache`, and `BestPriceCache`, all of which are session-layer-owned structures — no cross-layer dependency. `BestPriceCache` is populated from `PriceReference` events delivered via the `Transport` interface, which is correct.

**market-matching → market-api only:** Confirmed. Build-and-test.md states `market-matching` depends only on `market-api`. Chronicle Queue and etcd are optional runtime dependencies (not compile-time dependencies on other domain modules). `LeaseManager` interface is in `market-api`; implementations `InMemoryLeaseManager` and `EtcdLeaseManager` are in `market-matching` — both within the same module, no cross-module dependency violation.

**market-rfq → market-api only:** Confirmed. `market-rfq` depends only on `market-api`. RFQ state machines have no compile-time reference to `market-session` or `market-matching`. The cross-trade MatchingCommand submitted by `RfqEngine` at execution time flows through the `Transport<MatchingCommand>` interface, not through a direct call to the matching layer.

**market-sequencer → market-api + market-transport:** Confirmed as the documented exception. ADR 010, build-and-test.md, and the sequencer overview all state this explicitly. `SequencerLogTransport` lives in `market-transport` and is used by both `market-sequencer` (appender) and `market-matching` (tailer). The schema-agnostic design (bytes copied verbatim, no payload inspection) is confirmed by the sequencer overview §5.

**market-marketdata → market-api only:** Confirmed. Build-and-test.md confirms the dependency. `BookChangedLogTransport` is in `market-transport` and is injected by `market-app`; `market-marketdata` references only the `Transport` interface from `market-api`.

**market-audit → market-api only:** Confirmed. Build-and-test.md confirms.

**market-app:** `market-app` correctly imports all domain modules and both market-transport and all optional modules. It is the sole location of Spring annotations. This is confirmed by framework-patterns.md §1.

**Anti-pattern compliance:** No evidence of session→matching direct calls, matching→sequencer writes, or RFQ↔CLOB shared mutable state.

---

## Threading Model Assessment

| Thread | Owner Module | Input | Output | Shutdown Hook | Notes |
|--------|-------------|-------|--------|---------------|-------|
| Session order-entry threads (1 per session) | market-session | FIX messages (QFJ callback) + SPSC outbound (from matching) | MPSC inbound (to sequencer/matching) + FIX responses to clients | Stop accepting Logons → drain → send Logout | Lifecycle documented in §3.14 |
| Sequencer thread (1 per shard, Topo B/C) | market-sequencer | MPSC inbound from session threads | Chronicle Queue log | Drain MPSC → flush Chronicle Queue → signal matching | Explicit shutdown not documented in sequencer overview (Condition 2) |
| Matching threads (pool, fixed size) | market-matching | SequencerLogTransport (Topo B/C) / MpscArrayQueue (Topo A) | SPSC per session + off-path queues | Drain all inbound → flush outbound SPSC → done | §3.14 step 5–6 |
| Market Data Consumer thread (single) | market-marketdata | BookChangedLogTransport (Topo B/C) / in-memory SpscArrayQueue (Topo A) | DepthCache + SnapshotPublisher → FIX subscribers | Drain BookChanged queue → flush DepthCache | §3.14 step 7 |
| Audit Consumer thread (single) | market-audit | Chronicle Queue event log (Topo B/C) / SpscArrayQueue (Topo A) | TradeRecordWriter + AuditEventLogWatermark | Drain queue → write remaining records → advance watermark | §3.14 step 8 |
| Snapshot I/O background thread | market-matching | volatile `snapshotReady` flag | Disk files | Waited synchronously at shutdown | §3.14 step 9 |
| Metrics Reporter thread | market-app | Off-heap Agrona counters (volatile reads) | Micrometer registry | Not created if disabled; no explicit shutdown step in §3.14 (implied: no queue to drain, just stop the scheduler) | |
| Async Log Appender thread | Log4j2 (market-app config) | Internal ring buffer | File/stdout | Drain ring buffer last (§3.14 step 10) | |
| GTD Expiry Monitor thread | market-session | PriorityQueue\<expiry events\> | MPSC inbound queue | Stopped before session threads finish (§3.14 step 2) | |
| RFQ Command Consumer thread | market-rfq | MpscArrayQueue (RFQ) | SPSC per session (RfqEvents) | Not explicitly ordered relative to RFQ Timer in §3.14 (Condition 1) | |
| RFQ Timer thread | market-rfq | System clock | RFQ command queue (synthetic timer events) | Must stop before RFQ Command Consumer drained (Condition 1) | |
| Session market-data threads | market-session/market-marketdata | MarketDataRequest FIX messages | SnapshotPublisher | Independent of order-entry thread lifecycle | |
| TradingScheduler threads | market-app | Spring @Scheduled (cron) | CancelAll via MPSC, MarketStateManager | Stopped as part of Spring context shutdown | |

All identified threads have documented inputs and outputs. The two gaps are the sequencer shutdown hook (Condition 2) and the RFQ Timer → RFQ Consumer drain ordering (Condition 1).

---

## Data Flow Coverage

| Flow | Documented | Complete | Notes |
|------|-----------|---------|-------|
| New limit order (no match) | Yes | Yes | §3.1 |
| New limit order (full match) | Yes | Yes | §3.2 |
| Order cancel | Yes | Yes | §3.3 |
| Stop order activation | Yes | Yes | §3.4 |
| Cancel-on-disconnect | Yes | Yes | §3.5 |
| Market data subscription | Yes | Yes | §3.6 |
| Crash recovery (Topo B/C) | Yes | Yes | §3.7 |
| Periodic snapshot | Yes | Yes | §3.8 |
| Matching-layer rolling update | Yes | Yes | §3.9 |
| RFQ engine rolling update | Yes | Yes | §3.10 |
| Market data layer rolling update | Yes | Yes | §3.11 |
| Session layer recovery / rolling update | Yes | Yes | §3.12 |
| Audit layer recovery | Yes | Yes | §3.13 |
| Graceful shutdown drain order | Yes | Yes | §3.14 |
| IOC/FOK order entry | Yes | Yes | §3.15 |
| GTD order expiry | Yes | Yes | §3.16 |
| RFQ end-to-end | Yes | Yes | §3.17 |
| OrderCancelReplaceRequest flow | No | Partial | Described in domain model and api-contracts protocol interactions; no sequence diagram. Condition 4. |
| Simple FIX reconnect with CoD=false | No | Partial | Covered in crash recovery context but not standalone. Condition 11. |
| ExecutionReport for resting partial fill | Implied | Yes | Covered by §3.2 and Feature 002; no dedicated diagram needed |

The documented flows are comprehensive. The two missing explicit flows (cancel/replace sequence diagram and CoD=false reconnect) are informational gaps, not structural omissions.

---

## NFR and Success Criteria Gaps

| ID | Requirement | Design Mechanism | Status |
|----|-------------|-----------------|--------|
| N-01 | ≤1ms round-trip | Allocation-free hot path, in-process queues, no fsync on matching thread | Present; no per-stage budget documented (Condition 16) |
| N-02 | ≥10K matched orders/sec/instrument | Thread-per-instrument, MPSC/SPSC queues, JMH benchmark planned | Present; benchmark command documented in build-and-test |
| N-03 | Allocation-free critical path (Topo B/C) | Object pools, SortedLongKeyMap, Agrona LongHashMap, pre-allocated buffers | Present; Topo A relaxation explicit |
| N-04 | Off-path work offloaded | Separate audit/market-data threads, drop policies on off-path queues | Present |
| N-05 | No crossed books | Invariant check after every submit() (Rule 10, Feature 001) | Present |
| N-06 | Layers independently testable | Module isolation; InProcessTransport as test seam; JMH in market-matching | Partially documented; matching-layer test seam not described (Condition 5) |
| N-07 | Scalable — adding instruments = config change | Thread-per-instrument; pool assignment by instrumentId % poolSize | Present; explicitly documented in ADR 002 |
| N-08 | Extensible — pluggable matching engine | `MatchingEngine` interface in market-api | Present |
| N-09 | Structured async logging | Log4j2 Async Appender, JSON Lines format (AC-OB-09) | Present |
| N-10 | RFQ GC impact (Topo B/C) | RfqProcessor pool + reset between sessions | Present |
| SC-1 | FIX logon/logout | Feature 005 | Present |
| SC-3 | Cancel/replace priority preserved | PRESERVE_ON_DECREASE_ONLY mode; Rule 5 Feature 001 | Present |
| SC-5 (original numbering) | Cancel produces Cancelled | Feature 002 | Present |
| SC-7 | Market order fill or reject | Rule 8 Feature 001 + REJECT_IF_EMPTY mode | Present; OrdRejReason not specified (Condition 6) |
| SC-8 | Cancel-on-Disconnect | Feature 008; CancelAll via MPSC; owned by session layer | Present |
| SC-9 | No crossed books | Same as N-05 | Present |
| SC-10 | Pluggable matching | `MatchingEngine` interface | Present |
| SC-11 | Throughput ≥10K/s | JMH benchmark AC-CLOB-21 | Present |
| SC-12 | Crash recovery | Feature 009; full persistence and replay design | Present |
| SC-13 | Duplicate deduplication | Per-session ClOrdIdRegistry; D-1 rule | Present; cross-session interaction undocumented (Condition 7) |
| SC-14 | Snapshots | SnapshotWriter + SnapshotScheduler; time-based trigger | Present |
| SC-15 | Market depth config | market.market-data.depth; BookChanged variable-length | Present |
| SC-16 | Multi-dealer RFQ + swappable strategies | market-rfq module; QuoteWindowStrategy, QuoteSelectionStrategy, AnonymizationStrategy | Present |
| SC-17 | Matching strategy swappable | MatchingEngine interface; config-driven swap at startup | Present; live swap not supported (documented) |

---

## Configuration Schema Gaps

The config schema in architecture.md §5 is comprehensive. The following gaps relative to the checklist were found:

| Expected Key | Status | Notes |
|-------------|--------|-------|
| `market.topology` | Present (§5.2) | |
| `market.matching.threads` | Present as `market.matching.thread-count` | Minor naming variation from checklist template |
| `market.matching.cancel-replace-priority` | Present (§5.2) | |
| `market.matching.self-match-prevention` | Present (§5.2) | |
| `market.matching.market-order-no-liquidity` | Present (§5.2) | |
| `market.order-entry.port` | Present as `market.order-entry.port` (§5.3) | Note: checklist expected `market.session.port` — actual key is correct |
| `market.rfq.fix-port` | Present (§5.10) | Checklist expected `market.rfq.port` |
| `market.market-data.port` | Present (§5.3) | |
| `market.market-data.depth` | Present (§5.3) | |
| `market.order-entry.default-heartbeat-interval` (global) | Present (§5.3) | Per-session override via `sessions[].heartbeat-interval` |
| `market.sessions[].cancel-on-disconnect` | Present as per-session key (§5.6) | Condition 9: should clarify this is per-session not global |
| `market.pre-trade.price-band.width-bps` | Present (§5.4) | |
| `market.pre-trade.transact-time-max-age-seconds` | Present (§5.4) | Checklist key was `market.pretrade.transact-time-tolerance` |
| `market.persistence.enabled` | Present (§5.9) | |
| `market.persistence.snapshot-interval-seconds` | Present (§5.9) | |
| `market.persistence.command-log-dir` | Present (§5.9) | Checklist expected `market.persistence.directory` — actual is split per log type |
| `market.metrics.latency-sample-rate` | Present (§5.9) | |
| `market.metrics.reporting-interval-seconds` | Present (§5.9) | Checklist used `market.metrics.export-interval` |
| `market.metrics.latency-window-size` | Missing from §5.9 | Present in Feature 010 config; should be added (Condition 9) |

The `market.session.max-count` key (§5.3) correctly caps concurrent sessions, addressing the threading-model concern about session count ceiling.

---

## High Availability Assessment

**Sequencer (market-sequencer):**
- Redundancy model: Active-passive (documented in §2 Topology B, sequencer overview §5 "Sequencer HA").
- Failover: The standby reads `SequenceNumberStore` to find the last-assigned N and resumes from N+1. Detection via lease (etcd TTL); the same `LeaseManager` pattern as matching layer.
- Fencing: etcd revision number as fencing token; `SequenceNumberStore` monotonically increasing counter serves as additional fencing (matching layer rejects seq# ≤ last-applied).
- RPO: fsync policy not specified for the sequencer log (Condition 12). If page-cache only, a machine crash can lose the most recently appended commands.
- Recovery sequence alignment: Steps 1 (detect), 2 (elect), 3 (fence) are covered; steps 4–9 don't apply (no order book state). The sequencer's simpler recovery is correctly distinguished from the matching layer's.
- Gap: Sequencer HA does not have its own dedicated lease key in the config schema §5.8 (only matching and RFQ lease keys are listed). The sequencer uses the same etcd instance but its lease key should be documented.

**Matching Layer (market-matching):**
- Redundancy model: Active-passive with hot standby continuously tailing sequencer log (§3.9, T-15).
- Failover: Automatic (etcd lease TTL expiry). Both planned (operator-initiated) and unplanned (crash) are fully documented with sequence diagrams.
- Fencing: etcd revision number (ADR 011); `isHeld()` / `currentFencingToken()` checked before every SPSC write and synthetic command submission; `LeaseHolder` heartbeats on background thread.
- RPO: Zero — all commands are in the sequencer log before the matching layer processes them. Acknowledged commands are never lost.
- RTO: TTL (default 10s) + standby catches up remaining log entries (bounded by standby lag). Overall target not quantified (Condition 13).
- TRIGGERED_PENDING stops: covered in P-14; submitted idempotently on lease acquisition.
- Single point of failure: The sequencer is a shared dependency — if the sequencer log becomes unavailable, the matching layer stalls. This is a SPOF that is mitigated by sequencer active-passive, but the risk is present.
- Recovery sequence completeness: The 9-step recovery reference pattern is substantially covered: detect (etcd), elect (lease acquire), fence (fencing token), load (SnapshotLoader), locate (WatermarkStore), replay (SequencerLogReplayer), verify (CRC32 on snapshot), signal (RecoveryHealthIndicator), accept (FIX acceptor opened after signal). All 9 steps have corresponding design mechanisms.

**Market Data Layer (market-marketdata):**
- Redundancy model: Active-passive with standby continuously tailing BookChanged stream (§3.11).
- Failover: Automatic (etcd TTL). Documented for both planned and unplanned scenarios.
- State: DepthCache is derived; no snapshot needed; rebuild from live stream on promotion.
- SubscriptionRegistry: Not replicated; rebuilt organically on subscriber reconnect. This is documented and intentional.
- Degraded mode: If market data distributor fails, order entry continues (explicitly noted as a graceful degradation property — the two services are on separate ports with no shared dependency).

**RFQ Engine (market-rfq):**
- Redundancy model: Active-passive with standby tailing RFQ sequencer log (§3.10).
- Failover: Same pattern as matching layer. RFQ sequencer and matching sequencer are independent.
- FIRED_PENDING timers: covered in standby warmup; idempotent on promotion.
- `RfqLeaseHolder` in `market-rfq` uses a separate etcd lease key from the matching layer (documented in config §5.8).

**Audit Layer (market-audit):**
- No HA required (off-path). Watermark-based catch-up on restart (§3.13). Documented as intentional.

**Session Layer (market-session):**
- No warm standby (FIX clients cannot pre-connect to a standby). Fast restart with event-log catch-up (§3.12). `RecoveryHealthIndicator` gates Logon until recovery complete.

**Split-Brain Prevention:**
- Fencing tokens are systematically documented (ADR 011, §5.8 lease config).
- `isHeld()` + `currentFencingToken()` checked before every state-modifying operation.
- The sequence number itself provides additional fencing: matching layer skips seq# ≤ last-applied.
- Self-fencing (voluntary `release()` before lease TTL expiry) is documented for planned handoff.

**Graceful Degradation:**
- Queue full → order rejected with FIX rejection (§4.1). Load shedding documented.
- Audit consumer failure: matching continues; drop-and-count policy. Documented.
- Market data consumer failure: matching continues; pool exhaustion → event drop. Documented.
- Feature flagging (metrics disabled, RFQ disabled): zero-overhead paths documented.

---

## Low Latency Assessment

**Allocation Strategy:**
- Allocation-free hot path is stated as an architectural law (constitution §3 N-03, ADR 003 "GC avoidance"). The critical path is defined as "inbound queue → matching → outbound queue" and further as the matching thread's processing loop.
- Matching thread: Zero allocation per operation. `OrderState` pool, `SortedLongKeyMap` (no per-order allocation on insert after startup), `ArrayDeque` (pre-populated per price level), `LongHashMap` (Agrona, no boxing), `DirectBuffer` flyweights. All documented.
- Session thread: Allocation tolerated (FIX parsing via QuickFIX/J allocates). Constitution explicitly acknowledges this (N-03 note). `AccountRegistry`, `OrderContextStore` use standard JDK `HashMap` on session threads — acceptable.
- BookChanged buffer: Pool of pre-allocated `DirectBuffer`s per instrument. Transfer ownership model. Pool exhaustion → drop, not allocate. Fully documented.
- MatchingCommand SBE encoding: Pre-allocated `UnsafeBuffer` + `MatchingCommandEncoder` flyweight. Documented in framework-patterns §2.
- Off-path threads: Allocation acceptable. Not on critical path.
- Topology A relaxation: Explicit (constitution §3 N-03 note).
- Gap: No explicit statement that `GtdExpiryMonitor` does not allocate when constructing Cancel commands (it uses a pre-allocated encode buffer — implied by the flyweight pattern but not stated for this component).

**Threading Model and Queue Design:**
- Single-writer principle: Enforced by instrument-pinned matching threads. Each `OrderBook`, `StopList`, and `OrderManager` is written by exactly one `InstrumentProcessor`. Confirmed by ADR 002 and constitution §4.
- Queue types: MPSC (`MpscArrayQueue`) for session→matching inbound; SPSC (`SpscArrayQueue`) per session for matching→session outbound; SPSC for off-path (BookChanged, audit). All match the producer/consumer cardinality.
- Queue capacities: Documented per-queue (§4.1 overflow policies; §5.3 `market.session.outbound-queue-size`).
- Backpressure policies: Explicitly documented in §4.1 for every queue. Matching thread is never blocked.
- Wait strategy: Not explicitly documented. The matching thread's drain loop (`while(true) { poll(); }`) implies busy-spin, but the wait strategy is not named. For Topology B/C, core affinity is mentioned conceptually but no explicit documentation of `Thread.yield()` vs. `park()` vs. pure busy-spin is present. This is a condition-level gap per the JVM reference checklist.
- Off-path consumers: Documented as never backpressuring the matching thread (§4.1 audit drop policy).
- RFQ Command Consumer: Single-threaded MPSC drain; consistent with the single-writer principle for `RfqProcessor` instances.

**Latency Budget:**
- No per-stage latency budget is documented anywhere in the architecture (Condition 16). NFR N-01 states the end-to-end target (≤1ms). The threading reference provides indicative figures (sequencer ~200ns–1µs without fsync) but these are reference material, not system-specific design decisions.
- The fsync policy impact on the sequencer path is not stated (Condition 12). In Topology B/C with the sequencer on the critical path, fsync per command would add 50–200µs, making N-01 (≤1ms) potentially tight. If page cache only, this risk must be acknowledged.

**JVM-Level Architecture Decisions:**
- GC collector: Not documented as an architectural decision (Condition 14). ZGC is the appropriate choice given N-01/N-03 requirements.
- Heap pre-allocation: Not documented explicitly (implied by "production-grade" but `-Xms`=`-Xmx` is not specified anywhere in build-and-test or framework-patterns).
- Warm-up procedure: Not documented (Condition 15).
- Monomorphic call sites: The single-implementation-per-interface pattern is documented for `MatchingEngine` (ADR 003 consequence: "same `MatchingEngine` implementation" per instrument processor), `Transport`, and `Codec`. The `PreTradeValidator` chain is a potential megamorphic call site risk (noted in the JVM reference). The architecture does not address this for the validator chain.
- Tiered compilation: Not mentioned. Should be noted as enabled (default) in build-and-test.

---

## Design-Level Recommendations

1. Add an explicit note to the sequencer component overview (or §3.14) documenting the shutdown hook: drain the `MpscArrayQueue` fully, call `SequencerLogWriter.close()` which must complete pending Chronicle Queue appends, then signal the matching layer to drain its backlog.

2. Add RFQ Timer thread to the graceful shutdown sequence in §3.14 between steps 2 (GTD Monitor stop) and 3 (session thread drain), confirming it must be stopped before the RFQ Command Consumer is drained.

3. Add a short paragraph to the snapshot protocol (§3.8 or §5 Notes) explicitly stating the matching-thread invariant: after setting `volatile snapshotReady = true`, the matching thread must not write to the snapshot `UnsafeBuffer` until `snapshotReady` returns to `false`.

4. Add a sequence diagram to the architecture for `OrderCancelReplaceRequest`, covering the `pendingReplace=true` rejection path and the normal replace-confirmed path, parallel to §3.3.

5. Add a sentence to build-and-test.md or framework-patterns.md describing how `market-matching` is tested in isolation: a test harness creates an `MpscArrayQueue` directly, instantiates `InstrumentProcessor` with a no-op event sink, and submits `MatchingCommand` instances. This fulfills N-06.

6. Add `OrdRejReason` code for market order rejection under `REJECT_IF_EMPTY` to the api-contracts error codes table (§4). The closest applicable code is `OrdRejReason=3 (Order exceeds limit)` or `OrdRejReason=99 (Other)` — either is acceptable but must be specified.

7. Reconcile the SBE `execType` values between java-conventions appendix and api-contracts ExecType mapping table. Designate one as normative and have the other reference it.

8. Add `market.metrics.latency-window-size` to the configuration schema §5.9.

9. Document the sequencer Chronicle Queue fsync policy as an explicit design decision. Recommended text: "The sequencer log uses Chronicle Queue page-cache writes (no per-entry fsync) in v1. This maximises throughput and minimises latency. The RPO window on a machine crash is bounded by the OS page cache flush interval (typically 30 seconds). An explicit fsync policy will be added in a future version if zero-RPO is required."

10. Add a recommended RTO target breakdown table to the architecture or Feature 012, decomposing the 10-second lease TTL plus estimated snapshot load time and replay time into a total RTO estimate.

11. Add a "Recommended JVM flags" section to build-and-test.md specifying: GC collector (`-XX:+UseZGC -XX:+ZGenerational`), heap sizing (`-Xms` = `-Xmx`), tenuring threshold, and GC logging.

12. Add a warm-up procedure section to build-and-test.md: "Before opening FIX acceptors for production traffic, process N synthetic orders per instrument to ensure JIT compilation reaches steady state."

13. Add a one-line note to the api-contracts or domain model clarifying that `ClOrdID` uniqueness is scoped per FIX session (per `SenderCompID/TargetCompID` pair) and that two sessions may use the same `ClOrdID` value simultaneously without conflict because `orderId` encoding incorporates the session identity.
