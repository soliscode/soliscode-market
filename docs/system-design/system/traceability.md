# Electronic Market — Traceability

> Maps goals, quality requirements, architectural decisions, building blocks, features, and runtime scenarios to ensure completeness and consistency across the system design.

---

## 1. Goals → Quality Scenarios → Architectural Tactics → Building Blocks

<!-- Each goal from goals-and-constraints.md is traced through the quality scenarios it motivates, the architectural tactics that address those scenarios, and the building blocks that realize the tactics. -->

| Goal | Quality Scenarios | Architectural Tactics | Building Blocks | ADRs |
|------|------------------|----------------------|-----------------|------|
| Accept order flow over FIX | N-06 (Testability) | QuickFIX/J FIX 4.4 session management; pre-trade checks in session layer | Session Layer | ADR 008 |
| Match orders via pluggable CLOB | N-05 (Correctness), N-08 (Extensibility) | Price-time priority CLOB; pluggable `MatchingEngine` interface; crossed-book guard | Matching Layer | ADR 003 |
| Support RFQ workflows | N-08 (Extensibility), N-10 (RFQ GC Impact) | Separate RFQ engine with pluggable strategies (window, selection, anonymization); dedicated FIX port and sequencer | RFQ Engine | ADR 009 |
| Publish execution reports and market data over FIX | N-04 (Off-Path GC), N-09 (Observability) | Off-path queues for market data broadcast; separate market data port; configurable depth | Session Layer, Market Data Layer | ADR 007, ADR 008 |
| Allocation-free, GC-pause-free critical path | N-01 (Latency), N-02 (Throughput), N-03 (GC Hot Path) | Object pools, pre-allocated data structures, off-heap counters, minimal matching payload (~56 bytes) | Matching Layer, Sequencer | ADR 003, ADR 006 |
| Offload non-execution work to separate threads | N-04 (Off-Path GC), N-09 (Observability) | Async logging, off-path queues for market data and audit, background metrics reporter | Market Data Layer, Audit Layer | ADR 006, ADR 007 |
| Horizontally scalable at every layer | N-07 (Scalability) | Static instrument partitioning; independent layer scaling; multiple session/matching/market-data instances | All layers | ADR 001, ADR 002, ADR 010 |
| Three deployment topologies via pluggable transport | N-07 (Scalability), N-08 (Extensibility) | Pluggable `Transport` and `Codec` interfaces; topology selected by configuration | All layers (wired in market-app) | ADR 004 |
| Clean structure for agentic extension | N-06 (Testability), N-08 (Extensibility) | Layer isolation (compile-time via Maven modules); annotation-free business logic; DI in market-app only | All layers | ADR 001 |

## 2. Features → Components → Runtime Scenarios

<!-- Each feature is mapped to the building blocks it touches and the runtime scenarios that exercise it. -->

| Feature ID | Feature Name | Building Blocks | Runtime Scenarios |
|-----------|-------------|-----------------|-------------------|
| 001 | CLOB Matching Engine | Matching Layer (OrderBook, MatchingEngine) | Scenario 1 (no match), Scenario 2 (full match), Scenario 7 (IOC), Scenario 8 (FOK) |
| 002 | Order Lifecycle | Matching Layer (OrderManager), Session Layer (OrderContextStore) | Scenario 1, Scenario 2, Scenario 3 (cancel) |
| 003 | IOC/FOK Orders | Matching Layer (MatchingEngine) | Scenario 7 (IOC partial fill), Scenario 8 (FOK full fill vs. no fill) |
| 004 | Pre-Trade Checks | Session Layer (PreTradeValidator) | Scenario 1 (pre-trade checks note), all order scenarios |
| 005 | FIX Session | Session Layer (QuickFIX/J acceptor, FIXTranslator) | All scenarios (FIX message framing) |
| 006 | Market Data | Market Data Layer (DepthCache, SnapshotPublisher) | Scenario 6 (market data subscription) |
| 007 | Stop Order Trigger | Matching Layer (StopList, InstrumentProcessor) | Scenario 4 (stop order activation) |
| 008 | Cancel on Disconnect | Session Layer, Matching Layer (OrderManager session index) | Scenario 5 (cancel-on-disconnect) |
| 009 | Persistence | Sequencer (CommandLog), Matching Layer (EventLog, Snapshot, Watermark) | Scenario 11 (periodic snapshot), Scenario 12 (graceful shutdown) |
| 010 | Observability | All layers (off-heap counters, MetricsReporter) | (cross-cutting, no dedicated scenario) |
| 011 | RFQ Engine | RFQ Engine (RfqProcessor, QuoteCollector), Session Layer (RFQ port) | Scenario 10 (RFQ end-to-end) |
| 012 | Matching HA | Matching Layer (standby), Sequencer (SequencerLogTransport) | (recovery flows in deployment-view.md S4) |
| 013 | Market Data HA | Market Data Layer (lease-based SnapshotPublisher) | (recovery flows in deployment-view.md S4) |
| 014 | Session HA | Session Layer (OrderContextStore persistence, event-log catch-up) | (recovery flows in deployment-view.md S4) |
| 015 | Audit HA | Audit Layer (watermark-based recovery) | (recovery flows in deployment-view.md S4) |
| 016 | Market Phases and Auctions | Matching Layer (TradingState, AuctionStrategy, CircuitBreakerMonitor) | (no dedicated runtime scenario yet) |
| 017 | Drop Copy | Session Layer (drop copy FIX sessions, port C) | (no dedicated runtime scenario yet) |
| 018 | Pre-Trade Risk Limits | Session Layer (PreTradeValidator risk rules) | (no dedicated runtime scenario yet) |
| 019 | Fat-Finger Protection | Session Layer (PreTradeValidator rule N-1) | (no dedicated runtime scenario yet) |
| 020 | Kill Switch | Session Layer, Matching Layer | (no dedicated runtime scenario yet) |
| 021 | Operator Admin API | Session Layer (admin interface) | (no dedicated runtime scenario yet) |
| 022 | Trade Bust / Correction | Matching Layer | (no dedicated runtime scenario yet) |
| 023 | Iceberg Orders | Matching Layer (display/hidden qty management) | (no dedicated runtime scenario yet) |
| 024 | Minimum Quantity Orders | Matching Layer | (no dedicated runtime scenario yet) |
| 025 | Peg Orders | Matching Layer (auto-reprice on BBO change) | (no dedicated runtime scenario yet) |
| 026 | Incremental Market Data | Market Data Layer | (no dedicated runtime scenario yet) |
| 027 | Rate Limiting | Session Layer (message rate throttling) | (no dedicated runtime scenario yet) |
| 028 | Order Audit Trail | Audit Layer (nanosecond timestamps) | (no dedicated runtime scenario yet) |
| 029 | End-of-Day Processing | Session Layer, Matching Layer, Audit Layer | (no dedicated runtime scenario yet) |

## 3. Constraints → Decisions (ADRs)

<!-- Each technical constraint from goals-and-constraints.md is mapped to the ADR(s) that address it. -->

| Constraint ID | Constraint | ADR(s) | How Addressed |
|--------------|-----------|--------|---------------|
| TC-1 | Allocation-free execution critical path — no heap objects per order in Topology B/C | ADR 003 (Matching Engine Design), ADR 006 (Observability) | Object pools, pre-allocated data structures (SortedLongKeyMap, pooled OrderEntry, pooled ArrayDeque), off-heap counters for metrics; hot path does not allocate |
| TC-2 | Minimal matching payload (~56 bytes SBE) — session context stays in OrderContextStore | ADR 001 (Layer Decoupling), ADR 003 (Matching Engine Design), ADR 008 (Session Layer Design) | MatchingCommand carries only matching-critical fields; OrderContextStore retains session context keyed by orderId; AccountRegistry maps FIX Account string to int32 |
| TC-3 | Single-threaded per instrument — no locking | ADR 002 (Matching Concurrency) | Fixed thread pool; each instrument pinned to one thread via `instrumentId % poolSize`; MPSC inbound, SPSC outbound queues |
| TC-4 | Three deployment topologies selectable by configuration | ADR 004 (Transport and Codec), ADR 010 (Sequencer), ADR 011 (Lease Management) | Pluggable Transport/Codec interfaces; InProcessTransport (Topo A), SocketTransport (Topo B/C), HighPerfTransport (Topo B/C); topology selected by config |
| Layer Isolation Law 1 | Session layer has no knowledge of matching logic | ADR 001 (Layer Decoupling), ADR 008 (Session Layer Design) | Maven module isolation; market-session depends only on market-api; Transport interface is the sole boundary |
| Layer Isolation Law 2 | Sequencer has no knowledge of FIX or matching logic | ADR 010 (Sequencer) | Sequencer treats command payloads as opaque byte blobs; prepends sequence number only |
| Layer Isolation Law 3 | Matching layer has no protocol or networking dependency | ADR 001 (Layer Decoupling), ADR 003 (Matching Engine Design) | market-matching depends only on market-api; reads from SequencerLogTransport |
| Layer Isolation Law 4 | Market data and audit are event consumers only | ADR 007 (Market Data), ADR 001 (Layer Decoupling) | Off-path queues; cannot affect matching hot path |
| Layer Isolation Law 5 | Future risk layer inserts as Transport interceptor | ADR 001 (Layer Decoupling) | Transport interface design allows interceptor insertion with no changes to existing layers |

### Anti-Pattern Guard

| Anti-Pattern | Preventing Constraint/ADR |
|-------------|--------------------------|
| Allocate per-order on matching hot path | TC-1, ADR 003 |
| Non-critical work blocks matching | TC-1, ADR 006, ADR 007 |
| Couple layers with direct dependencies | Layer Isolation Laws, ADR 001 |
| Write to command log from matching layer | ADR 010 (Sequencer is sole writer) |
| Share liquidity between order book and RFQ | ADR 009 (full isolation) |
| Session-context data in matching commands | TC-2, ADR 001, ADR 008 |
| Transport/codec dependency in business-logic modules | Layer Isolation Laws, ADR 001 |

## 4. Quality Requirements → Success Criteria → Verification Approach

<!-- Each quality requirement is mapped to its success criteria and the verification method. -->

| Quality Req | Category | Success Criteria | Verification Method |
|------------|----------|-----------------|-------------------|
| N-01 (Latency) | Latency | SC-10: Throughput benchmark ≥ 10,000 matched orders/sec on single thread | Benchmark |
| N-02 (Throughput) | Throughput | SC-10: ≥ 10,000 matched orders/second per instrument | Benchmark |
| N-03 (GC Hot Path) | GC Impact | Zero heap allocations per order on critical path (Topo B/C); SC-10 implicitly validates allocation-free path sustains throughput | Benchmark, allocation profiling |
| N-04 (Off-Path GC) | GC Impact | Non-critical tasks do not block matching thread; off-path queue backpressure policies (drop + counter for audit, overflow counter for market data) | Integration test, queue overflow metric verification |
| N-05 (Correctness) | Correctness | SC-3: Partial fill residual sorted; SC-5: Cancel/replace priority; SC-6: Market order liquidity; SC-8: No crossed book | Unit test (CLOB), property-based / fuzz test |
| N-06 (Testability) | Testability | SC-9: Swapping CLOB engine requires no changes outside wiring class; SC-16: Swapping RFQ strategies same | Code review |
| N-07 (Scalability) | Scalability | Session, matching, market-data scale independently; adding matching process requires config change only | Integration test, deployment verification |
| N-08 (Extensibility) | Extensibility | SC-9: New MatchingEngine impl; SC-16: New RFQ strategy; both require only new implementation class | Code review |
| N-09 (Observability) | Observability | Structured async log output; logging does not allocate on matching thread | Integration test, allocation profiling |
| N-10 (RFQ GC Impact) | GC Impact | Zero heap allocations per RfqCommand on RFQ consumer thread (Topo B/C) | Benchmark, allocation profiling |

### Success Criteria Detail

| SC ID | Criterion | Quality Reqs Verified | Verification Method |
|-------|----------|----------------------|-------------------|
| SC-1 | FIX logon, submit limit order, receive New ack | N-06 | Integration test |
| SC-2 | Two opposing limits produce fill reports for both sides | N-05, N-06 | Integration test |
| SC-3 | Partial fill leaves sorted residual in book | N-05 | Unit test on CLOB |
| SC-4 | Cancel request removes order, sends Cancelled report | N-06 | Integration test |
| SC-5 | Cancel/replace priority behaviour matches configured mode | N-05 | Unit test on CLOB |
| SC-6 | Market order consumes all liquidity; unfilled residual cancelled | N-05 | Unit test on CLOB |
| SC-7 | After logout, all participant's open orders cancelled | N-06 | Integration test |
| SC-8 | Book never enters crossed state | N-05 | Property-based / fuzz test |
| SC-9 | Swapping CLOB engine requires no changes outside wiring class | N-06, N-08 | Code review |
| SC-10 | Throughput ≥ 10,000 matched orders/sec on single thread | N-01, N-02 | Benchmark |
| SC-11 | After crash and restart, all pre-crash orders present with correct state | N-05 | Integration test |
| SC-12 | Command logged but not yet processed at crash is applied exactly once | N-05 | Integration test |
| SC-13 | After snapshot + log trim, recovery loads snapshot and replays post-snapshot only | N-05 | Integration test |
| SC-14 | Market data depth = min(N, available levels) per side | N-06 | Integration test |
| SC-15 | Multi-dealer RFQ collects quotes, ranks, produces fills on acceptance | N-06 | Integration test |
| SC-16 | Swapping RFQ strategy requires no changes outside wiring class | N-06, N-08 | Code review |
| SC-17 | RFQ trade does not affect CLOB book; CLOB fill does not affect RFQ | N-05 | Integration test |

## 5. Building Block → Responsibility → Interfaces

<!-- Each building block from building-block-view.md is mapped to its responsibilities and the interfaces it provides and consumes. -->

| Building Block | Responsibility | Interfaces Provided | Interfaces Consumed |
|---------------|---------------|-------------------|-------------------|
| Session Layer | FIX 4.4 message translation, pre-trade checks, OrderContextStore management, outbound ExecutionReport construction | FIX 4.4 order-entry acceptor (port A), FIX 4.4 RFQ acceptor (dedicated port), FIX 4.4 market-data acceptor (port B) | Transport\<MatchingCommand\> (to sequencer), Transport\<Event\> (from matching via SPSC) |
| Sequencer | Monotonic sequence number assignment, sole writer of durable command log | Durable command log (tailed via SequencerLogTransport) | MPSC queue from session threads |
| Matching Layer | Order matching (OrderManager + pluggable MatchingEngine), single-threaded per instrument, allocation-free hot path | Transport\<Event\> (to session, market data, audit) | SequencerLogTransport (from sequencer log) |
| Market Data Layer | Depth cache maintenance, snapshot publishing on port B | FIX 4.4 market data snapshots | BookChanged events (off-path queue or Chronicle Queue) |
| Audit / Reporting Layer | Trade records, async logging, off critical path | Durable trade records | Matching-layer event log (Chronicle Queue tailer) |
| RFQ Engine | Quote collection, selection, anonymization, execution; pluggable strategies | RfqEvent (to session), MatchingCommand (cross-trade to matching sequencer) | RfqCommand MPSC queue, RFQ sequencer log |

### Interface Mapping

| Interface | From | To | Mechanism | Notes |
|-----------|------|-----|-----------|-------|
| Transport\<MatchingCommand\> | Session Layer | Sequencer | MPSC queue (Topo A: direct to matching) | Session threads post commands; sequencer drains |
| SequencerLogTransport | Sequencer | Matching Layer | Chronicle Queue tailer (Topo B/C); embedded counter (Topo A) | Both primary and standby tail independently |
| Transport\<Event\> (outbound) | Matching Layer | Session Layer | Per-session SPSC queue | Matching thread enqueues; session thread drains |
| BookChanged off-path | Matching Layer | Market Data Layer | SpscArrayQueue (Topo A); Chronicle Queue / Aeron (Topo B/C) | Pre-allocated DirectBuffer pool; drop-on-overflow |
| Audit off-path | Matching Layer | Audit Layer | SpscArrayQueue (Topo A); Chronicle Queue tailer (Topo B/C) | Watermark-based recovery |
| RfqCommand | Session Layer (RFQ port) | RFQ Engine | MPSC queue → RFQ Sequencer → RFQ Engine | Separate sequencer log from order-entry |
| RfqEvent | RFQ Engine | Session Layer | Per-session SPSC queue | Same mechanism as matching events |
| Cross-trade MatchingCommand | RFQ Engine | Matching Layer | Shared MPSC inbound queue (via sequencer) | RFQ final execution submitted to matching |

## 6. Deployment Topology Traceability

<!-- Maps each topology to the constraints, transport choices, and persistence behaviour. -->

| Aspect | Topology A (Single Process) | Topology B (Multi-Process, Single Machine) | Topology C (Multi-Machine) |
|--------|---------------------------|------------------------------------------|--------------------------|
| Transport | InProcessTransport (object refs, no encoding) | Socket or shared-memory | Socket or Aeron UDP |
| Codec | None (no encoding) | SBE binary (default) or Text (debug) | SBE binary (default) or Text (debug) |
| Sequencer | Embedded counter, no separate thread | Dedicated process, Chronicle Queue log | Dedicated process, Chronicle Queue log |
| Persistence | None (fully in-memory) | Active (command log, event log, snapshots) | Active (command log, event log, snapshots) |
| N-03 (alloc-free) | Does not apply (best-effort) | Must hold — zero heap allocs per order | Must hold — zero heap allocs per order |
| Matching HA | N/A (single process) | Active-passive standby tailing sequencer log | Active-passive standby tailing sequencer log |
| Lease Manager | InMemoryLeaseManager | EtcdLeaseManager (single-node etcd) | EtcdLeaseManager (3-node etcd cluster) |
| Session scaling | Single instance | Multiple instances with shard routing | Multiple instances with shard routing |
| Matching scaling | Single thread pool | Multiple processes, each owning disjoint instruments | Multiple processes across hosts |
| Intended use | Development, testing, simulation | Staging, moderate production | High-performance production |

## 7. ADR Summary and Cross-References

<!-- Each ADR is mapped to the constraints, quality requirements, and building blocks it addresses. -->

| ADR | Decision | Constraints Addressed | Quality Reqs Addressed | Building Blocks Affected |
|-----|---------|----------------------|----------------------|------------------------|
| 001 | Layer Decoupling — Transport\<C,E\> interface boundary | TC-2 (minimal payload), Layer Isolation Laws 1-5 | N-06 (Testability), N-08 (Extensibility) | All layers |
| 002 | Matching Concurrency — single thread per instrument | TC-3 (single-threaded, no locking) | N-01 (Latency), N-02 (Throughput), N-05 (Correctness) | Matching Layer |
| 003 | Matching Engine Design — CLOB, fixed-point prices, GC avoidance | TC-1 (allocation-free), TC-2 (minimal payload) | N-01, N-02, N-03, N-05 | Matching Layer |
| 004 | Transport and Codec — pluggable, independent axes | TC-4 (three topologies) | N-07 (Scalability), N-08 (Extensibility) | All layers (wired in market-app) |
| 005 | Persistence and Recovery — sequencer-owned command log, snapshots | — | N-05 (Correctness, post-crash) | Sequencer, Matching Layer, Audit Layer |
| 006 | Observability — off-heap counters, background reporter | TC-1 (allocation-free) | N-01, N-03, N-09 (Observability) | All layers (metrics cross-cutting) |
| 007 | Market Data — separate port, server-wide depth, buffer pool | — | N-04 (Off-Path GC) | Market Data Layer, Matching Layer |
| 008 | Session Layer Design — pre-trade checks, OrderContextStore | TC-2 (minimal payload) | N-05 (Correctness), N-06 (Testability) | Session Layer |
| 009 | RFQ Engine Design — separate deployable, pluggable strategies | — | N-08 (Extensibility), N-10 (RFQ GC Impact) | RFQ Engine, Session Layer |
| 010 | Sequencer — dedicated process, sole log writer | TC-3 (single-writer) | N-05 (Correctness), N-07 (Scalability) | Sequencer, Matching Layer |
| 011 | Lease Management — pluggable LeaseManager, etcd for Topo B/C | TC-4 (three topologies) | N-07 (Scalability) | Matching Layer, RFQ Engine |
| 012 | Reference Price Persistence — cold-start protection | — | N-05 (Correctness) | Session Layer |

## 8. Coverage Summary

| Category | Total Items | Covered | Notes |
|----------|-----------|---------|-------|
| Goals (Section 1) | 9 | 9 | All goals traced to quality scenarios, tactics, and building blocks |
| Features (Section 2) | 29 | 29 | All features mapped to building blocks; 12 have runtime scenarios, 17 do not yet have dedicated runtime scenarios |
| Constraints (Section 3) | 9 (4 TC + 5 Laws) | 9 | All constraints traced to ADRs |
| Quality Requirements (Section 4) | 10 | 10 | All quality scenarios mapped to success criteria and verification methods |
| Success Criteria (Section 4) | 17 | 17 | All success criteria mapped to quality requirements and verification methods |
| Building Blocks (Section 5) | 6 | 6 | All building blocks mapped to interfaces |
| ADRs (Section 7) | 12 | 12 | All ADRs cross-referenced to constraints, quality requirements, and building blocks |

### Open Gaps

| ID | Category | Item | Gap Description | Priority | Action |
|----|----------|------|----------------|----------|--------|
| T-1 | Features | Features 012-029 | 17 features (012 through 029) do not yet have dedicated runtime scenarios in runtime-view.md | Medium | Add runtime scenarios as features are designed in detail |
| T-2 | Features | Features 012-015 (HA) | HA features reference recovery flows in deployment-view.md S4 but do not have standalone runtime sequence diagrams | Low | Recovery flows are documented in deployment-view.md; standalone diagrams optional |
| T-3 | Quality Requirements | N-03, N-10 allocation verification | Allocation-free guarantees require JMH allocation profiling or JFR-based verification; no automated CI gate defined yet | High | Define allocation profiling benchmark as part of CI pipeline |
| T-4 | Quality Requirements | N-01 latency target | 1 ms round-trip target defined but no dedicated latency benchmark test specified in success criteria (SC-10 covers throughput only) | Medium | Add dedicated latency benchmark measuring p99 round-trip |
