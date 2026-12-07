# Electronic Market — Constitution

> Language-agnostic, immutable principles. Do not modify this document to accommodate implementation choices. If a constraint here conflicts with a proposed design, the design must change.

---

## 1. Goals

Build a production-grade electronic market that:

- Accepts order flow and quote requests from participants over the FIX protocol
- Matches orders using a pluggable matching engine, with a Central Limit Order Book (CLOB) as the first implementation
- Supports RFQ (Request-for-Quote) workflows via a pluggable RFQ engine; each instrument may be configured for order entry, RFQ, or both
- Publishes execution reports and market data back to participants over FIX
- Aims for the **session-layer and market-data FIX implementations to be a reference implementation** of the protocol — correct and spec-conformant (FIX 4.4 and FIXT.1.1 / FIX 5.0 SP2), exercising the protocol the way the standard intends — *in addition to* being high-performance and configurable. Pragmatic shortcuts are acceptable as interim steps but the standing goal is conformance; deviations from the spec are tracked as conformance tasks, not left as silent dialect quirks
- Achieves both low latency and high throughput by keeping the execution critical path allocation-free and GC-pause-free
- Offloads all non-execution work (logging, market data broadcast, audit/reporting) to separate threads or processes so they cannot stall matching
- Is horizontally scalable at every layer — session handling, matching, and market data can each be scaled independently
- Supports three deployment topologies via pluggable inter-layer transport: single process, multi-process on one machine, and multi-process across machines — selectable by configuration with no code changes
- Is structured cleanly so that an agentic coding team can extend it incrementally

The system supports multiple configurable instruments from the start, each with its own independent order book.

---

## 2. Scope

### In Scope (v1)

- FIX 4.4 session layer (logon, logout, heartbeat, resend request, sequence reset)
- Order entry: new order (limit, market, IOC, FOK, stop, stop-limit), cancel, cancel/replace; `TimeInForce` values: Day, GTC, GTD, IOC, FOK
- Pre-trade checks applied in the session layer before order entry: tick-size conformance, optional price bounds, optional price band (relative to configurable market reference), quantity bounds, lot-size conformance, `TransactTime` staleness, trading hours enforcement, GTD expiry validation
- CLOB matching engine (price-time priority); pluggable via `MatchingEngine` interface
- Execution reports for all order lifecycle events
- Multiple instruments configured via a config file; each instrument has its own order book
- Configurable market depth market data on a **separate port** from order entry; depth is a server-wide setting; all subscribers receive the same depth
- Prices represented internally as 64-bit fixed-point values (price × 10⁹, 9 decimals, one venue-wide scale; ADR 046)
- Object pooling and pre-allocated data structures on the execution critical path to eliminate per-order heap allocation
- Asynchronous logging (allocation-free on the calling thread) via a dedicated logging thread
- Non-execution work (market data broadcast, audit/trade reporting) handled off the matching thread
- **Pluggable inter-layer transport**: every layer boundary is crossed via a `Transport` interface; concrete implementations include in-process ring buffer, TCP socket, and high-performance shared memory
- **Minimal matching payload**: the command that the matching engine decodes contains only matching-critical fields (164 bytes SBE, with its audit enrichment). On a matching cluster, a new order's log entry also carries the order as the client sent it (the client block), which the engine never decodes. The session layer also retains its session context until gateways read their state back (ADR 054; T-0520, the user's decision of 2026-12-02). The engine also keeps each order's `ClOrdID` and `ExecInst` flags, for the order's life, and writes them, with the firm and the execution time, into each fill record, so that drop copy is made from the output alone (T-0606, the user's decision "b, the narrower version"; ADR 064): an exception to ADR 054's rule that client data stays out of the engine, for these two fields
- **Pluggable codec**: the encoding of commands and events is a separate concern from the transport; two implementations — binary (production) and human-readable (debugging)
- The codec is irrelevant in single-process deployments (objects are passed by reference with no encoding)
- **Three deployment topologies** selectable by configuration: single process, multi-process single machine, multi-machine
- **Persistence and crash recovery** (multi-process deployments only): every command received and every event produced are durably logged before processing; periodic snapshots bound replay time on restart; single-process topology is fully in-memory
- **Observability — metrics**: six metric categories captured (latency, throughput, queue health, JVM/GC, business/book state, error rates); hot-path counters use off-heap storage (zero allocation); a background thread bridges counters into a metrics registry; Prometheus pull and StatsD push backends independently configurable
- **RFQ engine**: multi-dealer and single-dealer quote workflows; configurable quote window strategy (timer, min-dealer-threshold, requester-controlled, first-response); configurable quote selection (best-price, best-price-and-size, weighted); configurable anonymization (full-disclosure, anonymous, post-trade); explicit and auto-best execution modes; optional single-round negotiation; RFQ trade prints published to market data feed; fully isolated from the order book
- **Drop copy**: read-only FIX session(s) that receive a copy of all execution reports for a firm; used by compliance, risk, and back-office systems
- **Pre-trade risk limits**: cumulative position limits, notional limits, and message rate throttling per session/account; enforced in the session layer via the existing risk-layer insertion point; includes per-order notional cap (fat-finger protection) as Rule N-1. On a matching cluster with several gateways, the limits that cross a session (a firm's open exposure and resting orders, an account's position and daily volume) are checked by each gateway against its own count plus the other gateways' shares that the aggregation replicas publish, within a bound on their age; an exact firm-wide limit needs all of the firm's sessions on one gateway (ADR 058; the user's decision of 2026-12-05)
- **Kill switch**: operator action to instantly cancel all orders for a firm/session/account and block new order entry; distinct from cancel-on-disconnect and halt
- **Operator admin API**: defined interface (FIX admin session, REST, or CLI) for operator commands — halt, resume, kill switch, circuit breaker override, instrument state transitions
- **Trade bust / correction**: ability to cancel or correct a trade after execution; rare but operationally necessary
- **Iceberg / hidden orders**: orders that display only a portion of their quantity; the hidden portion refills when the displayed clip is fully consumed; configurable display priority rule (`SAME_PRIORITY` or `DISPLAY_FIRST`); per-instrument minimum display quantity; supported on limit and stop-limit orders
- **Minimum quantity orders**: orders that require a minimum fill size per execution (distinct from FOK)
- **Peg orders**: orders that automatically reprice to track the best bid/ask or midpoint
- **Incremental market data feed**: publish book deltas (add/modify/delete) in addition to full snapshots for bandwidth-efficient deep-book distribution
- **Capacity management / rate limiting**: explicit session-level and firm-level message rate limiting with configurable thresholds, beyond queue overflow rejection
- **Order audit trail**: nanosecond-precision timestamps at each stage of the order lifecycle for regulatory compliance (CAT / MiFID II RTS 25). Timestamps are captured using `System.nanoTime()` at three points: (1) FIX message receive in the session layer, (2) matching-thread command processing, and (3) fill event generation. All timestamps propagate as `int64` nanosecond values in SBE `receiptTimestampNs` and `executionTimestampNs` fields (see `api-contracts.md` MatchingCommand and MatchingEvent layouts).
- **End-of-day processing**: position calculation, settlement file generation, and clearing submission; two trigger modes (scheduled close and administrative cut for 24/7 markets); two settlement modes (EOD batch and continuous/rolling T+N)

### Out of Scope (v1)

- Authentication beyond FIX CompID validation
- Multi-venue routing
- GUI or REST API
- Per-subscriber market depth (all subscribers receive the same server-configured depth)
- Cross-instrument (package) RFQ trades
- Multi-round RFQ negotiation (more than one counter-quote round)
- Streaming / ESP (electronic streaming prices) — distinct from request-based RFQ
- RFQ liquidity sharing with the CLOB order book
- Trade capture batch files (end-of-day CSV/FpML export of trades) — drop copy is real-time FIX only in v1

---

## 3. Non-Functional Requirements

| ID | Requirement |
|----|-------------|
| N-01 | **Latency** — order-to-execution-report round trip headline target: p99 ≤ 500 µs on production hardware, ≤ 5 ms on development hardware, under moderate load (single instrument, single session, warm). Full SLI/SLO/SLA matrix — including session lifecycle, market data, RFQ, drop-copy, mass operations, failover RTO, and trading-hours availability — is consolidated in [performance-targets.md](performance-targets.md) |
| N-02 | **Throughput** — sustain ≥ 10,000 matched orders/second per instrument; instruments are independent and scale horizontally across cores |
| N-03 | **GC impact** — in Topology B/C the execution critical path (inbound queue → matching → outbound queue) must not allocate heap objects per order; object pools and pre-allocated structures are used instead. In Topology A (single-process, intended for development/testing/simulation) N-03 does not apply — the critical path inherits normal Java GC behaviour from co-located layers; allocation-free optimizations in the matching engine are retained on a best-effort basis |
| N-04 | **GC impact** — non-critical tasks (logging, market data dissemination, audit) are offloaded off the matching thread and must not block or slow it |
| N-05 | **Correctness** — no crossed book (bids ≥ asks) after any operation; enforced by invariant checks in tests |
| N-06 | **Testability** — matching engine, order book, and session layer are independently unit-testable |
| N-07 | **Scalability** — session, matching, and market-data layers scale independently; adding a second matching process for additional instruments requires only a config change |
| N-08 | **Extensibility** — adding a new matching algorithm requires only a new `MatchingEngine` implementation; adding a new transport requires only a new `Transport` implementation; adding a new RFQ window, selection, or anonymization strategy requires only a new strategy implementation; no changes to business logic in any case |
| N-09 | **Observability** — structured log output (one line per significant event) via an async appender; logging must not allocate on the matching thread |
| N-10 | **RFQ GC impact** — in Topology B/C the RFQ consumer thread (inbound queue → RfqProcessor → outbound queue) must not allocate heap objects per `RfqCommand`. `RfqProcessor` and `QuoteCollector` instances are pooled and reset between RFQ sessions. The same Topology A relaxation as N-03 applies |
| N-11 | **Sequencer failover** — sequencer failover (active-passive standby) must complete within the window bounded by the matching-layer lease TTL; no command is lost because the standby tails the same durable command log. RTO is bounded by the standby promotion time (lease acquisition + connection re-establishment). This NFR is subsumed by N-01 (latency) and N-08 (extensibility) in normal operation and is documented here for sequencer-failover design traceability. **RPO exception (machine crash):** "no state loss" applies to *process-crash* scenarios — on process crash the OS page-cache is intact and zero commands are lost. On *machine crash* (kernel panic, power loss) the Chronicle Queue command log uses page-cache-only writes; up to one OS page-cache flush interval (≤30 s) of the most-recently sequenced commands may be lost. This is accepted risk R-006 and represents a deliberate RPO trade-off in favour of sequencer hot-path throughput. Operators requiring zero machine-crash RPO must configure persistent memory or synchronous OS writes. See [architecture.md §3.9a](architecture.md) and [sequencer/overview.md §5](../../components/sequencer/overview.md) for the full RPO breakdown. |

---

## 4. Layer Isolation Laws

The system is composed of five independent layers. **No layer has a compile-time dependency on any other layer's internals.** Every boundary is crossed exclusively through the `Transport` interface or the sequencer log.

1. The session layer knows only external protocol messages and domain commands/events; it has no knowledge of matching logic or sequencer internals.
2. The sequencer layer knows only commands and their ordering; it has no knowledge of FIX protocol, matching logic, or market data. Its sole responsibilities are sequence number assignment, durable logging, and log ownership.
3. The matching layer knows only domain objects and prices; it has no protocol, networking, or sequencer dependency beyond reading from the sequencer log via `SequencerLogTransport`.
4. Market data and audit layers are consumers of events only; they cannot affect the matching hot path.
5. A future risk layer would insert between session and sequencer as a `Transport` interceptor, requiring no changes to either layer.

**Exception — `market-admin`:** `market-admin` is an intentional exception to the annotation-free layer isolation rule. It contains Spring MVC annotations (`@RestController`, `@RequestMapping`) on `AdminRestController` only, and depends on `market-api` and `market-transport` (for `AdminTransport` and SBE-encoded admin messages). It does not depend on any business-logic module (`market-session`, `market-matching`, `market-rfq`, `market-sequencer`). This is acceptable because the admin API is not on the latency-critical path.

**Spring confinement.** Spring annotations live only in the application and composition modules: `market-app` (all venue DI wiring), `market-admin` (its operator-facing REST/JMX surface, per the exception above), and the standalone Spring Boot processes that are not venue processes — `market-orchestrator` (ADR-026) and `market-event-feed`, the market event feed's Kafka output (ADR-037, T-0197). Every other module, including `market-event-feed-core`, has zero Spring imports.

---

## 5. Anti-Patterns (Never Do These)

- **Allocate per-order on the matching hot path.** Pre-allocate or use object pools.
- **Allow non-critical work to block or slow matching.** Market data, audit, logging, and metrics are off-path concerns.
- **Couple layers with direct dependencies.** All cross-layer communication goes through the `Transport` interface or the sequencer log. The RFQ engine and CLOB matching engine are independent; they must not share mutable state.
- **Write to the command log from the matching layer.** The sequencer is the sole writer of the durable command log; the matching layer is a pure consumer and must not append to it.
- **Share liquidity between the order book and RFQ quotes.** The two execution paths are fully isolated; a quote does not consume or interact with resting orders.
- **Put session-context data in matching commands.** The matching payload contains only matching-critical fields; all session data stays in the session layer. The one exception is each order's `ClOrdID` and `ExecInst` flags, which the engine keeps and writes into its fill records for drop copy (ADR 064; "Minimal matching payload", above).
- **Add a transport or codec dependency to business-logic modules.** The wiring of transports and codecs is a deployment concern, not a business-logic concern.

---

## 6. Success Criteria

The v1 system is considered complete when all of the following are true:

| # | Criterion | How Verified |
|---|-----------|--------------|
| 1 | A FIX client can log on, submit a limit order, and receive a New acknowledgement | Integration test |
| 2 | Two opposing limit orders at the same price produce fill execution reports for both sides | Integration test |
| 3 | A partial fill leaves the residual in the book and the book remains sorted | Unit test on CLOB |
| 4 | A cancel request removes the resting order and sends a Cancelled execution report | Integration test |
| 5 | A cancel/replace that decreases quantity only preserves queue priority when the engine is configured to `PRESERVE_ON_DECREASE_ONLY`; a cancel/replace that changes price or increases quantity always resets priority in both modes | Unit test on CLOB |
| 6 | A market order consumes all available liquidity and any unfilled residual is cancelled | Unit test on CLOB |
| 7 | After logout (clean or detected disconnect), all of the participant's open orders are cancelled. For unexpected TCP disconnects, detection latency is bounded by `min(2 × HeartBtInt, tcp-keepalive-idle-seconds + ~5 s)` when `market.sessions.tcp-keepalive-idle-seconds` is configured per architecture §5.3. | Integration test |
| 8 | The book never enters a crossed state after any sequence of operations | Property-based / fuzz test |
| 9 | Swapping the CLOB engine for a stub implementation requires no changes outside the application wiring class | Code review |
| 10 | Throughput benchmark reports ≥ 10,000 matched orders/second on a single thread | Benchmark |
| 11 | After a simulated matching-layer crash and restart, all pre-crash resting orders are present in the recovered order book with correct prices, quantities, and time priority | Integration test |
| 12 | A command that was logged but not yet processed at crash time is applied exactly once after recovery (no duplicate fills, no lost orders) | Integration test |
| 13 | After a snapshot is written and pre-snapshot log segments are trimmed, recovery loads only the snapshot and replays only post-snapshot commands | Integration test |
| 14 | When market depth is set to N > 1, each market data snapshot contains exactly min(N, available levels) bid entries and min(N, available levels) ask entries in price-priority order | Integration test |
| 15 | A multi-dealer RFQ collects quotes from eligible dealers, presents them to the requester in ranked order, and produces execution reports for both parties upon acceptance | Integration test |
| 16 | Swapping the quote window strategy, quote selection strategy, or anonymization strategy requires no changes outside the application wiring class | Code review |
| 17 | An RFQ trade on an instrument in BOTH mode does not affect the resting order book, and a CLOB fill on the same instrument does not affect any open RFQ session | Integration test |
