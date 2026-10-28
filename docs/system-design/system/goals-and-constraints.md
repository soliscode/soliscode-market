# Electronic Market — Goals and Constraints

> Project goals, scope boundaries, and immutable constraints. Do not modify this document to accommodate implementation choices. If a constraint here conflicts with a proposed design, the design must change.

---

## 1. Goals

Build a production-grade electronic market that:

- Accepts order flow and quote requests from participants over the FIX protocol
- Matches orders using a pluggable matching engine, with a Central Limit Order Book (CLOB) as the first implementation
- Supports RFQ (Request-for-Quote) workflows via a pluggable RFQ engine; each instrument may be configured for order entry, RFQ, or both
- Publishes execution reports and market data back to participants over FIX
- Achieves both low latency and high throughput by keeping the execution critical path allocation-free and GC-pause-free
- Offloads all non-execution work (logging, market data broadcast, audit/reporting) to separate threads or processes so they cannot stall matching
- Is horizontally scalable at every layer — session handling, matching, and market data can each be scaled independently
- Supports three deployment topologies via pluggable inter-layer transport: single process, multi-process on one machine, and multi-process across machines — selectable by configuration with no code changes
- Is structured cleanly so that an agentic coding team can extend it incrementally

The system supports multiple configurable instruments from the start, each with its own independent order book.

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
- **Minimal matching payload**: commands to the matching layer contain only matching-critical fields (~56 bytes); all session context is retained locally by the session layer
- **Pluggable codec**: the encoding of commands and events is a separate concern from the transport; two implementations — binary (production) and human-readable (debugging)
- The codec is irrelevant in single-process deployments (objects are passed by reference with no encoding)
- **Three deployment topologies** selectable by configuration: single process, multi-process single machine, multi-machine
- **Persistence and crash recovery** (multi-process deployments only): every command received and every event produced are durably logged before processing; periodic snapshots bound replay time on restart; single-process topology is fully in-memory
- **Observability — metrics**: six metric categories captured (latency, throughput, queue health, JVM/GC, business/book state, error rates); hot-path counters use off-heap storage (zero allocation); a background thread bridges counters into a metrics registry; Prometheus pull and StatsD push backends independently configurable
- **RFQ engine**: multi-dealer and single-dealer quote workflows; configurable quote window strategy (timer, min-dealer-threshold, requester-controlled, first-response); configurable quote selection (best-price, best-price-and-size, weighted); configurable anonymization (full-disclosure, anonymous, post-trade); explicit and auto-best execution modes; optional single-round negotiation; RFQ trade prints published to market data feed; fully isolated from the order book
- **Drop copy**: read-only FIX session(s) that receive a copy of all execution reports for a firm; used by compliance, risk, and back-office systems
- **Pre-trade risk limits**: cumulative position limits, notional limits, and message rate throttling per session/account; enforced in the session layer via the existing risk-layer insertion point; includes per-order notional cap (fat-finger protection) as Rule N-1
- **Kill switch**: operator action to instantly cancel all orders for a firm/session/account and block new order entry; distinct from cancel-on-disconnect and halt
- **Operator admin API**: defined interface (FIX admin session, REST, or CLI) for operator commands — halt, resume, kill switch, circuit breaker override, instrument state transitions
- **Trade bust / correction**: ability to cancel or correct a trade after execution; rare but operationally necessary
- **Iceberg / hidden orders**: orders that display only a portion of their quantity; the hidden portion refills when the displayed clip is fully consumed; configurable display priority rule (`SAME_PRIORITY` or `DISPLAY_FIRST`); per-instrument minimum display quantity; supported on limit and stop-limit orders
- **Minimum quantity orders**: orders that require a minimum fill size per execution (distinct from FOK)
- **Peg orders**: orders that automatically reprice to track the best bid/ask or midpoint
- **Incremental market data feed**: publish book deltas (add/modify/delete) in addition to full snapshots for bandwidth-efficient deep-book distribution
- **Capacity management / rate limiting**: explicit session-level and firm-level message rate limiting with configurable thresholds, beyond queue overflow rejection
- **Order audit trail**: nanosecond-precision timestamps at each stage of the order lifecycle for regulatory compliance (CAT / MiFID II RTS 25)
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

### Future Scope

Not yet documented.

## 3. Constraints

### Technical Constraints

| ID | Constraint | Rationale |
|----|-----------|-----------|
| TC-1 | Allocation-free execution critical path (inbound queue → matching → outbound queue) — no heap objects allocated per order in Topology B/C | Eliminates GC pauses on the hot path to meet latency and throughput targets (N-01, N-02, N-03) |
| TC-2 | Minimal matching payload (~56 bytes SBE) — matching commands carry only matching-critical fields; session context stays in `OrderContextStore` | Minimizes serialization cost and cache footprint on the hot path |
| TC-3 | Single-threaded per instrument — each instrument's `OrderBook` and `StopList` are owned by one `InstrumentProcessor`; no locking needed | Lock-free design for correctness and performance |
| TC-4 | Three deployment topologies (single process, multi-process single machine, multi-machine) selectable by configuration with no code changes | Flexibility requirement; all layer boundaries use the `Transport` interface |

### Layer Isolation Laws

The system is composed of five independent layers. **No layer has a compile-time dependency on any other layer's internals.** Every boundary is crossed exclusively through the `Transport` interface or the sequencer log.

1. The session layer knows only external protocol messages and domain commands/events; it has no knowledge of matching logic or sequencer internals.
2. The sequencer layer knows only commands and their ordering; it has no knowledge of FIX protocol, matching logic, or market data. Its sole responsibilities are sequence number assignment, durable logging, and log ownership.
3. The matching layer knows only domain objects and prices; it has no protocol, networking, or sequencer dependency beyond reading from the sequencer log via `SequencerLogTransport`.
4. Market data and audit layers are consumers of events only; they cannot affect the matching hot path.
5. A future risk layer would insert between session and sequencer as a `Transport` interceptor, requiring no changes to either layer.

### Organizational Constraints

Not yet documented.

## 4. Assumptions

Not yet documented.

## 5. Anti-Patterns

<!-- Things the system must never do. -->

- **Allocate per-order on the matching hot path.** Pre-allocate or use object pools.
- **Allow non-critical work to block or slow matching.** Market data, audit, logging, and metrics are off-path concerns.
- **Couple layers with direct dependencies.** All cross-layer communication goes through the `Transport` interface or the sequencer log. The RFQ engine and CLOB matching engine are independent; they must not share mutable state.
- **Write to the command log from the matching layer.** The sequencer is the sole writer of the durable command log; the matching layer is a pure consumer and must not append to it.
- **Share liquidity between the order book and RFQ quotes.** The two execution paths are fully isolated; a quote does not consume or interact with resting orders.
- **Put session-context data in matching commands.** The matching payload contains only matching-critical fields; all session data stays in the session layer.
- **Add a transport or codec dependency to business-logic modules.** The wiring of transports and codecs is a deployment concern, not a business-logic concern.
