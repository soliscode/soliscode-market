# Electronic Market — Quality Requirements

> Non-functional requirements and quality scenarios.

---

## 1. Quality Attribute Overview

| ID | Attribute | Priority | Summary |
|----|-----------|----------|---------|
| N-01 | Latency | Must | Order-to-execution-report round trip ≤ 1 ms on loopback under moderate load |
| N-02 | Throughput | Must | Sustain ≥ 10,000 matched orders/second per instrument |
| N-03 | GC Impact (Hot Path) | Must | Execution critical path must not allocate heap objects per order (Topology B/C) |
| N-04 | GC Impact (Off-Path) | Must | Non-critical tasks offloaded off the matching thread, must not block or slow it |
| N-05 | Correctness | Must | No crossed book (bids ≥ asks) after any operation |
| N-06 | Testability | Must | Matching engine, order book, and session layer independently unit-testable |
| N-07 | Scalability | Must | Session, matching, and market-data layers scale independently |
| N-08 | Extensibility | Must | New matching algorithm, transport, or RFQ strategy requires only a new implementation — no business logic changes |
| N-09 | Observability | Must | Structured async log output; logging must not allocate on the matching thread |
| N-10 | RFQ GC Impact | Must | RFQ consumer thread must not allocate heap objects per RfqCommand (Topology B/C) |
| N-11 | Topology Coverage | Must | Each topology's differentiating characteristics must be validated by an automated test suite before go-live; Topology A is the CI/CD fast path; Topology B/C requires a dedicated integration test gate |

## 2. Quality Scenarios

### N-01: Latency

| Element | Description |
|---------|-------------|
| **Source** | FIX client submitting an order |
| **Stimulus** | New limit order sent via FIX |
| **Environment** | System under moderate load, loopback network |
| **Response** | Order matched and execution report returned |
| **Measure** | Round trip ≤ 1 ms |

### N-02: Throughput

| Element | Description |
|---------|-------------|
| **Source** | Multiple FIX clients submitting orders |
| **Stimulus** | Sustained order flow on a single instrument |
| **Environment** | Normal operating conditions |
| **Response** | Orders matched and execution reports generated |
| **Measure** | ≥ 10,000 matched orders/second per instrument; instruments are independent and scale horizontally across cores |

### N-03: GC Impact (Hot Path)

| Element | Description |
|---------|-------------|
| **Source** | Matching engine processing orders |
| **Stimulus** | Each order flowing through the execution critical path (inbound queue → matching → outbound queue) |
| **Environment** | Topology B/C (multi-process deployments) |
| **Response** | Order processed using pre-allocated objects and object pools |
| **Measure** | Zero heap allocations per order on the critical path. In Topology A (single-process, intended for development/testing/simulation) N-03 does not apply — the critical path inherits normal Java GC behaviour from co-located layers; allocation-free optimizations in the matching engine are retained on a best-effort basis |

### N-04: GC Impact (Off-Path)

| Element | Description |
|---------|-------------|
| **Source** | Non-critical subsystems (logging, market data, audit) |
| **Stimulus** | Logging, market data dissemination, or audit triggered by matching events |
| **Environment** | All topologies |
| **Response** | Work offloaded to separate threads |
| **Measure** | Non-critical tasks must not block or slow the matching thread |

### N-05: Correctness

| Element | Description |
|---------|-------------|
| **Source** | Any sequence of order operations |
| **Stimulus** | Order insert, cancel, modify, or match |
| **Environment** | All operating conditions |
| **Response** | Book invariants maintained |
| **Measure** | No crossed book (bids ≥ asks) after any operation; enforced by invariant checks in tests |

### N-06: Testability

| Element | Description |
|---------|-------------|
| **Source** | Development team |
| **Stimulus** | Need to verify component behavior in isolation |
| **Environment** | Test environment |
| **Response** | Components testable without requiring other layers |
| **Measure** | Matching engine, order book, and session layer are independently unit-testable |

### N-07: Scalability

| Element | Description |
|---------|-------------|
| **Source** | Operational demand for more capacity |
| **Stimulus** | Need to handle more instruments or higher throughput |
| **Environment** | Multi-process deployment |
| **Response** | Add capacity at the needed layer |
| **Measure** | Session, matching, and market-data layers scale independently; adding a second matching process for additional instruments requires only a config change |

### N-08: Extensibility

| Element | Description |
|---------|-------------|
| **Source** | Development team adding new capabilities |
| **Stimulus** | New matching algorithm, transport, or RFQ strategy needed |
| **Environment** | Development |
| **Response** | Implement new strategy class |
| **Measure** | Adding a new `MatchingEngine` implementation, `Transport` implementation, or RFQ window/selection/anonymization strategy requires only a new strategy implementation; no changes to business logic in any case |

### N-09: Observability

| Element | Description |
|---------|-------------|
| **Source** | System producing operational logs |
| **Stimulus** | Significant events during order processing |
| **Environment** | All topologies |
| **Response** | Structured log output via async appender |
| **Measure** | One line per significant event; logging must not allocate on the matching thread |

### N-11: Topology Coverage

| Element | Description |
|---------|-------------|
| **Source** | Development and release process |
| **Stimulus** | A build is promoted toward production |
| **Environment** | CI/CD pipeline and dedicated integration test environment |
| **Response** | Each topology's key differentiators are exercised by automated tests |
| **Measure** | (a) Topology A: every integration test passes in CI on every commit. (b) Topology B: a multi-process integration test suite — using real Chronicle Queue, real socket transport, and real persistence — exercises crash recovery, standby replication, and sequencer ordering on every release branch. (c) Topology C: a multi-host connectivity smoke test confirms that session and matching processes on separate hosts communicate correctly via the sequencer log and that sequenced ordering is preserved end-to-end. (d) Topology switching: a config-only change from Topology A to Topology B starts the system without code changes, confirmed by a topology-switching smoke test. |

### N-10: RFQ GC Impact

| Element | Description |
|---------|-------------|
| **Source** | RFQ engine processing quote workflows |
| **Stimulus** | Each RfqCommand flowing through the RFQ consumer thread (inbound queue → RfqProcessor → outbound queue) |
| **Environment** | Topology B/C (multi-process deployments) |
| **Response** | RfqCommand processed using pooled and reset `RfqProcessor` and `QuoteCollector` instances |
| **Measure** | Zero heap allocations per RfqCommand on the RFQ consumer thread. The same Topology A relaxation as N-03 applies |

## 3. Success Criteria

| ID | Criterion | Verification Method |
|----|-----------|-------------------|
| SC-1 | A FIX client can log on, submit a limit order, and receive a New acknowledgement | Integration test |
| SC-2 | Two opposing limit orders at the same price produce fill execution reports for both sides | Integration test |
| SC-3 | A partial fill leaves the residual in the book and the book remains sorted | Unit test on CLOB |
| SC-4 | A cancel request removes the resting order and sends a Cancelled execution report | Integration test |
| SC-5 | A cancel/replace that decreases quantity only preserves queue priority when the engine is configured to `PRESERVE_ON_DECREASE_ONLY`; a cancel/replace that changes price or increases quantity always resets priority in both modes | Unit test on CLOB |
| SC-6 | A market order consumes all available liquidity and any unfilled residual is cancelled | Unit test on CLOB |
| SC-7 | After logout, all of the participant's open orders are cancelled | Integration test |
| SC-8 | The book never enters a crossed state after any sequence of operations | Property-based / fuzz test |
| SC-9 | Swapping the CLOB engine for a stub implementation requires no changes outside the application wiring class | Code review |
| SC-10 | Throughput benchmark reports ≥ 10,000 matched orders/second on a single thread | Benchmark — see [benchmark-spec.md](benchmark-spec.md) for harness, order-type mix, hardware profile, and pass/fail definition |
| SC-11 | After a simulated matching-layer crash and restart, all pre-crash resting orders are present in the recovered order book with correct prices, quantities, and time priority | Integration test |
| SC-12 | A command that was logged but not yet processed at crash time is applied exactly once after recovery (no duplicate fills, no lost orders) | Integration test |
| SC-13 | After a snapshot is written and pre-snapshot log segments are trimmed, recovery loads only the snapshot and replays only post-snapshot commands | Integration test |
| SC-14 | When market depth is set to N > 1, each market data snapshot contains exactly min(N, available levels) bid entries and min(N, available levels) ask entries in price-priority order | Integration test |
| SC-15 | A multi-dealer RFQ collects quotes from eligible dealers, presents them to the requester in ranked order, and produces execution reports for both parties upon acceptance | Integration test |
| SC-16 | Swapping the quote window strategy, quote selection strategy, or anonymization strategy requires no changes outside the application wiring class | Code review |
| SC-17 | An RFQ trade on an instrument in BOTH mode does not affect the resting order book, and a CLOB fill on the same instrument does not affect any open RFQ session | Integration test |
| SC-18 | In Topology B, a matching process crash and restart recovers the full order book from snapshot and command log replay using real Chronicle Queue; the standby was continuously replicating and can be promoted within one snapshot interval | Multi-process integration test |
| SC-19 | In Topology B, an admin command routed through the sequencer is applied by both the primary and standby matching process at the same sequence position | Multi-process integration test |
| SC-20 | A system configured for Topology A (in-process transport, no persistence) starts, processes orders, and shuts down cleanly; the same codebase configured for Topology B (socket transport, Chronicle Queue) starts, processes orders, and shuts down cleanly — no code changes required between topologies | Topology-switching smoke test |
