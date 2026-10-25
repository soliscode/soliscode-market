# Agent: System Architecture Reviewer

## Purpose

Review the overall system architecture for structural soundness, completeness, and internal consistency. This reviewer operates at the system level — not within any single domain — and focuses on the concerns that fall between the domain-specific reviewers: layer isolation, module dependency direction, topology completeness, threading model coverage, data flow completeness, NFR traceability, API contract coverage, and operational readiness. It does not re-audit FIX protocol correctness, matching algorithm correctness, or latency specifics (those belong to the domain reviewers).

## Documents to Read (in order)

### Foundation

1. `docs/system-design/system/constitution.md` — goals, scope, NFRs, layer isolation laws, anti-patterns, success criteria
2. `docs/system-design/system/architecture.md` — layer diagram, topologies, data flows, threading model, config schema, transport matrix, T-01..T-13, C-01..C-04

### Implementation Design

3. `docs/tech-design/reference/build-and-test.md` — module dependency graph, persistence module placement, SBE codegen
4. `docs/tech-design/reference/java-conventions.md` — class names by module, data structure choices
5. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, topology selection, @ConditionalOnProperty wiring
6. `docs/tech-design/reference/dependency-management.md` — full tech stack, rationale

### System Contracts

7. `docs/system-design/system/domain-model.md` — core domain concepts, message types, order types, TimeInForce
8. `docs/system-design/system/api-contracts.md` — wire format field tables, FIX message definitions, TextCodec

### Architecture Decisions (all ADRs)

9. `docs/system-design/system/decisions/001-language-and-framework.md`
10. `docs/system-design/system/decisions/002-fix-library.md`
11. `docs/system-design/system/decisions/003-matching-engine-design.md`
12. `docs/system-design/system/decisions/004-transport-design.md`
13. `docs/system-design/system/decisions/005-codec-design.md`
14. `docs/system-design/system/decisions/006-persistence-design.md`
15. `docs/system-design/system/decisions/007-market-data-design.md`
16. `docs/system-design/system/decisions/008-session-layer-design.md`
17. `docs/system-design/system/decisions/009-rfq-design.md`
18. `docs/system-design/system/decisions/010-sequencer.md`
19. `docs/system-design/system/decisions/011-lease-management.md`

### Component Overviews

20. `docs/system-design/components/sequencer/overview.md`

### Feature Overviews (requirements.md only — not design.md)

21. `docs/system-design/features/001-clob-matching-engine/requirements.md`
22. `docs/system-design/features/002-order-lifecycle/requirements.md`
23. `docs/system-design/features/004-pre-trade-checks/requirements.md`
24. `docs/system-design/features/005-fix-session/requirements.md`
25. `docs/system-design/features/006-market-data/requirements.md`
26. `docs/system-design/features/008-cancel-on-disconnect/requirements.md`
27. `docs/system-design/features/009-persistence/requirements.md`
28. `docs/system-design/features/010-observability/requirements.md`
29. `docs/system-design/features/011-rfq-engine/requirements.md`

### High Availability Reference

30. `.ai/references/high-availability/tactics.md` — redundancy, failover, replication, partitioning, graceful degradation
31. `.ai/references/high-availability/consensus-and-leader-election.md` — consensus protocols, leader election patterns, split-brain prevention
32. `.ai/references/high-availability/recovery-patterns.md` — WAL, snapshot-and-replay, event sourcing, crash recovery sequences

### Low Latency Reference

33. `.ai/skills/java-coding/references/tactics.md` — allocation-free design, pooling, flyweights, data structures, buffer ownership, bounded work
34. `.ai/skills/java-coding/references/threading-and-queues.md` — single-writer principle, lock-free queues, backpressure, wait strategies, thread-per-instrument
35. `.ai/skills/java-coding/references/jvm-optimization.md` — GC tuning, JIT patterns, off-heap memory, warm-up, benchmarking

---

## Review Checklist

### 1. Layer Isolation Law Enforcement

The constitution defines four layers with a strict isolation law: no compile-time inter-layer dependencies; all communication via the Transport interface.

- [ ] `market-session` and `market-matching` are listed as depending only on `market-api`. Verify that no feature requirement or design document introduces a dependency from session into matching or vice versa (e.g., session calling an OrderManager method directly).
- [ ] `market-app` is the only module that imports both session and matching. Is this explicitly enforced in the module graph? Is there a Maven `<exclusion>` or equivalent compile-time gate described?
- [ ] `market-transport` provides Transport and Codec implementations. Do the architecture documents confirm that `market-session` and `market-matching` depend on Transport/Codec *interfaces* (in `market-api`) rather than the implementations (in `market-transport`)?
- [ ] The RFQ engine — is it placed in `market-matching` (sharing the matching module), in a separate `market-rfq` module, or in `market-session`? Does the module placement respect the isolation law? If RFQ state machines run on a separate thread pool, what module owns that pool?
- [ ] Pre-trade validation pipeline runs on the session thread. Which module contains `PreTradeValidator`? If it's in `market-session`, does it require access to any data (e.g., `PositionStore`, `DailyVolumeStore`) that is logically owned by the matching layer? If so, how is that data accessed without a cross-layer dependency?
- [ ] The anti-patterns list prohibits "coupling layers directly." Are there any data stores (e.g., `OrderContextStore`, `ClOrdIdRegistry`, `ParticipantRegistry`) that are shared between layers? If so, is their ownership and access protocol documented?

---

### 2. Module Dependency Graph Completeness

The module graph in `build-and-test.md` lists the following modules: market-api, market-transport, market-session, market-sequencer, market-matching, market-rfq, market-marketdata, market-audit, market-app.

- [ ] Is there a `market-rfq` module, or does RFQ live inside `market-matching`? If RFQ is inside `market-matching`, does the RFQ engine access FIX-layer objects (QuoteRequest fields), which would create a hidden cross-layer dependency?
- [ ] `market-sequencer` is documented as depending only on `market-api` and `market-transport`. Verify this: `SequencerProcessor` must not import classes from `market-session` or `market-matching`. Does the module graph confirm this?
- [ ] `market-marketdata` depends on what? It needs to receive `BookChanged` events from `market-matching`. Does it depend on `market-api` only (receiving events through the Transport interface), or does it directly reference `InstrumentProcessor` or `BookChanged` classes from `market-matching`?
- [ ] `market-audit` receives matching events for logging. Same question: does it depend on `market-api` only?
- [ ] Is there a module for pre-trade validation components (`PreTradeValidator`, `PositionStore`, `RateLimiter`, etc.)? Or do these live inside `market-session`? If inside `market-session`, does `market-session` then become a large module mixing FIX parsing, order routing, and risk management concerns?
- [ ] The persistence components (`CommandLogWriter`, `SnapshotWriter`, etc.) are listed in `market-matching`. Does `market-session` also need persistence (e.g., `OrderContextStore` persistence)? If yes, is the persistence boundary clear?
- [ ] Are all modules' compile-time dependency edges documented in a dependency graph? Can circular dependencies arise (e.g., market-api depending on anything)?

---

### 3. Topology Completeness

Three topologies are defined: A (single process), B (multi-process, single machine), C (multi-machine).

- [ ] For each topology, is it documented which Transport implementation is selected, which Codec is used, whether persistence is active, and whether `CommandLogWriter` is on the critical path?
- [ ] **Topology A**: `InProcessTransport` is used. The `CommandLogWriter` is described as a no-op. Is this stated explicitly in the design? Is there a test configuration that exercises Topology A end-to-end?
- [ ] **Topology B**: `SocketTransport` or `IpcTransport` is used between processes on the same machine. Is the socket vs. IPC choice documented? Is the port/address configuration defined in the config schema?
- [ ] **Topology C**: `SocketTransport` over a network. What changes from Topology B? Is there any design for network partitioning or reconnection (or is it explicitly out of scope)?
- [ ] **Instrument partitioning** (topology B/C): "Static disjoint assignment across multiple matching processes." How is the instrument-to-process mapping configured? Is there a config key for this? What happens when a session thread receives a NewOrderSingle for an instrument assigned to a different matching process?
- [ ] **RFQ in multi-process topologies**: The RFQ engine has its own thread pool. In Topology B/C, does the RFQ engine run in the same process as the matching engine, or as a third process? Is this specified?
- [ ] The transport matrix lists "high-perf" as a fourth option. Is this documented as a variant of Topology B, or a distinct topology? What transport library backs it?
- [ ] **Sequencer HA in Topology B/C**: The sequencer may have an active-passive standby. Is the failover mechanism documented? Does `SequenceNumberStore` persist the last-assigned sequence number durably enough to survive a failover without gaps or duplicate sequence numbers? Is Topology A's embedded counter (no sequencer process) explicitly distinguished from Topology B/C's external `SequencerProcessor`?

---

### 4. Threading Model Completeness

The architecture lists the following threads: session order-entry pool, matching pool, market-data session pool, market data consumer, audit consumer, snapshot scheduler, metrics reporter, async log appender, GTD expiry monitor, sequencer processor (Topology B/C), and (for RFQ) timer threads.

- [ ] For each thread or thread pool, verify that the architecture documents its: name/type, owner module, input queue or trigger, output queue or side effect, and lifecycle (startup order, shutdown hook).
- [ ] **Shutdown sequence**: When the application shuts down, in what order are threads stopped? Specifically:
  - If session threads are stopped first, in-flight commands may be in the matching queue.
  - If the matching thread is stopped first, session threads may block on enqueue.
  - Is a graceful shutdown sequence (e.g., stop accepting new connections → drain inbound queue → stop matching → drain outbound queues → stop consumers) documented?
- [ ] **Audit consumer thread**: This thread drains the audit queue from the matching thread. If the audit consumer falls behind, what is the queue overflow policy? Is this documented?
- [ ] **Market data consumer thread**: Same question — if it falls behind the `BookChanged` queue, is overflow policy documented?
- [ ] **Snapshot scheduler**: This runs on a background thread. Does it share any data structures with the matching thread without synchronization? (E.g., if it reads the current `OrderBook` state, is that read thread-safe?)
- [ ] **GTD expiry monitor thread**: When it fires, it submits a synthetic cancel command to the matching queue. Does this path use the same `MpscArrayQueue` as session threads? Is queue ownership documented for the GTD monitor?
- [ ] **RFQ timer threads** (`GtdExpiryMonitor`, `QuoteWindowManager`, `PerQuoteExpiryMonitor`): Are these separate threads from the GTD order expiry monitor, or the same? Do they share a queue or use a separate `MpscArrayQueue`?
- [ ] **Sequencer processor thread** (Topology B/C): `SequencerProcessor` runs a single-threaded drain loop per shard, draining its `MpscArrayQueue` and appending commands to the Chronicle Queue log. Is the shard routing ownership — `SessionDispatcher` in the session layer — explicitly documented? Is the sequencer's shutdown hook defined (drain-and-flush before Chronicle Queue close)?
- [ ] **Metrics reporter**: Reads Agrona `CountersManager` off-heap. Does this thread share the counters with the matching thread? Is the read safe under concurrent writes?
- [ ] Is there a documented thread count ceiling? In Topology A with many FIX sessions, the number of session threads equals the number of connected clients. Is there a maximum session count in the config schema?

---

### 5. Data Flow Completeness

The architecture documents seven data flows: new limit order (no match), full match, order cancel, stop activation, cancel-on-disconnect, market data subscription, and crash recovery.

- [ ] **Missing flows to check**: Are the following flows documented, or implicitly covered?
  - IOC/FOK order entry and immediate execution/cancellation
  - Order cancel/replace (not just cancel)
  - ExecutionReport for a resting order that partially fills across multiple incoming orders
  - GTD order expiry
  - RFQ workflow end-to-end (QuoteRequest → Quote → QuoteResponse → ExecutionReport)
  - Allocation and trade confirmation (if in scope)
  - Market data snapshot request (distinct from subscription)
  - Multi-instrument session (one session trading multiple instruments)
- [ ] **Crash recovery flow**: The recovery data flow mentions `SnapshotLoader`, `WatermarkStore`, and `CommandLogReplayer`. Who triggers the recovery? Is it automatic on startup in Topology B/C, or operator-initiated? Is the startup ordering (snapshot before replay, replay before accepting FIX connections) documented?
- [ ] **FIX-to-command translation gaps**: For every FIX message the session layer accepts (NOS, OCR, OCRR, OSR, QuoteRequest, QuoteResponse, QuoteCancel, QuoteStatusRequest), is there a corresponding `MatchingCommand` or `RfqCommand` in the domain model? Are there any FIX messages accepted by the session that have no command representation?
- [ ] **Event-to-FIX translation gaps**: For every `MatchingEvent` or `RfqEvent` produced by the engine (Fill, Cancelled, Rejected, QuoteAccepted, QuoteExpired, etc.), is there a corresponding outbound FIX message? Are there any events that are produced but have no consumer?
- [ ] **Market data path**: `BookChanged` events flow from the matching thread → market data consumer → `DepthCache` → `SnapshotPublisher` → FIX subscribers. Is each step's queue type, buffer ownership, and overflow policy documented end-to-end?
- [ ] **Sequencer command log path** (Topology B/C): Commands flow from session layer → `SessionDispatcher` → `SequencerProcessor` (`MpscArrayQueue`) → `SequencerLogWriter` (Chronicle Queue) → `SequencerLogTransport` (tailed by matching layer). Is each step's queue type and the tail-follow mechanism documented? Is it clear that the sequencer does not inspect or transform the command payload (schema-agnostic opaque bytes)?

---

### 6. NFR and Success Criteria Traceability

The constitution defines NFRs N-01 through N-09 and 17 success criteria. Verify that the architecture provides a design mechanism for each.

#### NFRs

| NFR | Requirement | Design Mechanism Present? |
|-----|-------------|--------------------------|
| N-01 | ≤1ms round-trip latency | Low-latency reviewer covers this |
| N-02 | ≥10,000 matched orders/second | Threading model + queue design |
| N-03 | Allocation-free critical path | Low-latency reviewer covers this |
| N-04 | Off-path work offloaded | Audit/market-data consumer threads |
| N-05 | No crossed books | Invariant check in matching engine |
| N-06 | Testability — layers independently testable | Module isolation, in-process transport |
| N-07 | Scalable — adding instruments does not require redesign | Instrument-pinned matching threads |
| N-08 | Extensible — pluggable matching engine | `MatchingEngine` interface |
| N-09 | Structured async logging | Audit consumer, structured log format |

- [ ] N-05: Is the crossed-book invariant check documented in the matching engine design? Is it checked after every book-modifying operation?
- [ ] N-06: Is there an architecture-level description of how each layer is tested in isolation? Is `InProcessTransport` the test seam, or is there a separate test-double transport?
- [ ] N-07: Is the "adding instruments = adding a thread, not redesigning" property explicitly stated? Are there per-instrument data structures that could become a bottleneck (e.g., a global instrument registry that requires locking)?
- [ ] N-08: Is the `MatchingEngine` interface defined in `market-api`? Is it the only interface at the matching engine boundary, or are there other extension points?
- [ ] N-09: What structured log format is used (JSON, key-value)? What log appender library? Is this in the dependency list?

#### Success Criteria (check that each has a design mechanism)

- [ ] SC-1 (FIX logon/logout): FIX session requirements doc covers this.
- [ ] SC-3 (partial fill priority preserved across cancel/replace): Is the cancel/replace priority mode documented at the architecture level or only in the matching engine design?
- [ ] SC-7 (market order fill or reject, never rest): Is this an architectural constraint or only a matching engine rule? If no liquidity, what OrdRejReason is returned?
- [ ] SC-8 (Cancel-on-Disconnect): Is this an architecture-level feature (session layer cancels on disconnect) or a matching-layer feature (matching engine receives synthetic cancels)? Which module owns CoD?
- [ ] SC-9 (no crossed books): Same as N-05.
- [ ] SC-10 (pluggable matching): Same as N-08.
- [ ] SC-11 (throughput ≥10K/s): Is there a benchmark or load test design?
- [ ] SC-12 (crash recovery): Is the persistence design linked to the architecture? Does the architecture state which topologies support recovery?
- [ ] SC-13 (duplicate deduplication): ClOrdID deduplication is a session-layer concern. Is it documented which module owns `ClOrdIdRegistry` and what its scope is (per-session? global?)?
- [ ] SC-14 (snapshots): Which module owns the snapshot writer? Is the snapshot trigger (time-based, command-count-based, operator-triggered) documented?
- [ ] SC-15 (market depth): Is the `market.market-data.depth` config key in the config schema? Does the architecture document that the BookChanged wire format is variable-length up to `depth` levels?
- [ ] SC-16 (multi-dealer RFQ): Is the maximum number of dealers per RFQ documented? Is there a limit?
- [ ] SC-17 (matching strategy swappable): Can the matching strategy be changed without restarting? Or only at startup? Is this documented?

---

### 7. API Contract Completeness

- [ ] Does `docs/system-design/system/api-contracts.md` define a wire format entry for every `MatchingCommand` type listed in `docs/system-design/system/domain-model.md`? Check each command: NewOrder, CancelOrder, ReplaceOrder, CancelAll (for CoD), and any synthetic commands (stop trigger, GTD expiry).
- [ ] Does it define a wire format entry for every `MatchingEvent` type? Check each event: Fill, Cancelled, Rejected, Replaced, Expired, BookChanged, and any status events.
- [ ] Does it define wire formats for all `RfqCommand` and `RfqEvent` types?
- [ ] Are the SBE field names and types in `api-contracts.md` consistent with the field names used in `java-conventions.md`?
- [ ] Is the `TextCodec` format documented separately from the SBE format? If both codecs must represent the same commands and events, is there a mapping table?
- [ ] Are there any commands or events present in the domain model that do not have a corresponding wire format entry (or vice versa)?

---

### 8. Configuration Schema Completeness

The config schema in `architecture.md` §7 defines YAML keys for all major subsystems.

- [ ] For each configurable component, verify a config key exists:

| Component | Expected Config Key | Present? |
|-----------|--------------------|---------|
| Topology selection | `market.topology` | |
| Matching thread count | `market.matching.threads` | |
| Cancel/replace priority mode | `market.matching.cancel-replace-priority` | |
| Self-match prevention mode | `market.matching.self-match-prevention` | |
| Market order no-liquidity behaviour | `market.matching.market-order-no-liquidity` | |
| Order entry port | `market.session.port` | |
| RFQ port | `market.rfq.port` | |
| Market data port | `market.market-data.port` | |
| Market data depth | `market.market-data.depth` | |
| Heartbeat interval | `market.session.heartbeat-interval` | |
| Cancel-on-disconnect flag | `market.session.cancel-on-disconnect` | |
| Price band width | `market.pretrade.price-band` | |
| Transact-time tolerance | `market.pretrade.transact-time-tolerance` | |
| Persistence enabled flag | `market.persistence.enabled` | |
| Snapshot interval | `market.persistence.snapshot-interval` | |
| Chronicle Queue directory | `market.persistence.directory` | |
| Metrics sample rate | `market.metrics.latency-sample-rate` | |
| Metrics export interval | `market.metrics.export-interval` | |

- [ ] Are JDBC seed data inserts documented for each config key (in `market_config_properties`)? Is the YAML config source and JDBC config source exhaustive and in sync?
- [ ] Is there a documented config validation step at startup? What happens if a required key is missing or a value is out of range?

---

### 9. Operational Readiness

- [ ] **Health endpoint**: Is there a health/liveness check endpoint defined? Which module owns it? Is it on the management port (`server.port` in bootstrap config)?
- [ ] **Graceful shutdown**: Is a graceful shutdown sequence documented? Does it define the drain order for all queues?
- [ ] **Startup ordering**: Is the startup sequence defined? (e.g., persistence layer initialised → instruments loaded → matching threads started → FIX acceptors opened). If matching threads start before instruments are loaded, what happens to an early NOS?
- [ ] **Operational scope boundaries**: The constitution lists several items as out of scope (authentication beyond CompID, multi-venue routing, GUI/REST). Are there any architecture components that appear to drift into out-of-scope territory?
- [ ] **Error handling for infrastructure failures**: If the Chronicle Queue write fails (disk full), what happens? Is this documented? Does the matching thread throw, block, or log-and-continue?
- [ ] **FIX session reconnect**: If a FIX client disconnects and reconnects, what happens to in-flight orders? Is this documented beyond Cancel-on-Disconnect?

---

### 10. Scope Consistency Check

The constitution's out-of-scope items:
- Authentication beyond CompID/password
- Multi-venue order routing
- GUI or REST API
- Per-subscriber market depth (FIX tag 264)
- Cross-instrument RFQ
- Multi-round iterative negotiation (beyond one counter-offer)
- Streaming ESP (Electronic Streaming Prices)
- RFQ/CLOB liquidity sharing

- [ ] Does any feature requirement or architecture document introduce a component that serves any of the above out-of-scope items?
- [ ] Does the market data design accidentally implement per-subscriber depth (i.e., does it filter depth per subscriber rather than applying a server-wide depth to all subscribers equally)?
- [ ] Does the RFQ design support more rounds of counter-offer than the constitution permits? Is the counter-offer limit (one round?) explicitly stated?
- [ ] Does any ADR reference an in-scope item that contradicts the out-of-scope list?

---

### 11. Sequencer Design

The sequencer (`market-sequencer`) is the sole writer of the durable command log in Topology B/C. It is schema-agnostic: it appends opaque byte blobs from the session layer without parsing or transforming the command payload. `SequencerLogTransport` in `market-matching` tails the log as the matching layer's inbound source.

- [ ] **Schema-agnostic design**: Does any document or requirement cause the sequencer to inspect, validate, or transform command payloads? If so, this would couple the sequencer to `market-api` command types and violate the schema-agnostic guarantee.
- [ ] **Sole writer invariant**: Is it documented that only one `SequencerProcessor` instance is the active writer per shard at any time? In active-passive HA, is the lease or lock mechanism that enforces the single-writer guarantee described? (See ADR 011 for lease management.)
- [ ] **Command ordering**: The sequencer imposes a total order over all commands for a shard. Is it documented that the sequence number is monotonically increasing, gap-free, and that the matching layer will reject or block on gaps?
- [ ] **Shard routing ownership**: `SessionDispatcher` in the session layer is responsible for routing commands to the correct shard's sequencer queue. Is this ownership stated explicitly? Is the instrument-to-shard mapping documented (static vs. dynamic)?
- [ ] **`SequencerLogTransport` as matching inbound**: In Topology B/C the matching layer receives commands by tailing the Chronicle Queue through `SequencerLogTransport` rather than from an `MpscArrayQueue` written by session threads directly. Is this substitution of transport implementation documented as a topology-specific wiring decision in `market-app`?
- [ ] **`SequenceNumberStore` durability**: The store persists the last-assigned sequence number so that after a failover the new active sequencer does not re-use sequence numbers. Is the storage medium (Chronicle Map, flat file, JDBC) and flush policy (sync vs. async) specified? Is there a documented risk window if the store is not flushed before a crash?
- [ ] **Topology A embedded counter**: In Topology A there is no sequencer process; the session layer assigns sequence numbers inline with a simple atomic counter. Is this explicitly documented as the Topology A variant, and is it clear that this embedded counter is not the `SequencerProcessor` class?
- [ ] **`market-sequencer` dependency scope**: ADR 010 states `market-sequencer` depends only on `market-api` and `market-transport`. Does the component overview confirm that no Spring, QuickFIX/J, or matching-engine class appears in `market-sequencer`'s compile-time graph?

---

### 12. High Availability and Recovery

Evaluate the architecture's HA posture against the patterns in the HA reference documents. Not every system requires every tactic — the goal is to verify that the chosen tactics are consistent, complete, and explicitly documented.

#### Redundancy and Failover

- [ ] For each component identified as a single point of failure (sequencer, matching engine, market data distributor), is a redundancy model documented? Use the HA tactics catalog to verify the model is appropriate for the component type (e.g., active-passive for single-writer components, N+1 for stateless components).
- [ ] Is the failover strategy (cold, warm, or hot) documented for each redundant component? Is the chosen strategy consistent with the system's RTO target?
- [ ] For active-passive components (sequencer, command log writer): is the failure detection mechanism documented (heartbeat, lease, health probe)? Is the detection interval consistent with the stated RTO?
- [ ] For stateless components (session handlers, market data distributors): is load-balanced N+1 redundancy documented, or are they implicitly single-instance?

#### Leader Election and Split-Brain Prevention

- [ ] For the sequencer's active-passive HA (referenced in checklist §3 and §11): is the leader election mechanism documented? Does it use lease-based election, consensus-based election (etcd/ZK), or static assignment? Is the choice justified?
- [ ] Is a fencing mechanism documented to prevent split-brain? Verify that either fencing tokens, STONITH, or quorum checks are specified. The sequence number itself can serve as a fencing token — is this stated?
- [ ] Is the lease TTL specified? Is it consistent with the HA reference guidance (10-30 seconds for single-writer components)?
- [ ] What happens during the failover window (between old leader failure and new leader promotion)? Are in-flight commands queued, rejected, or lost? Is this documented?

#### Recovery and Durability

- [ ] Is the crash recovery sequence documented end-to-end? Compare against the 9-step recovery sequence in `recovery-patterns.md` (detect → elect → fence → load → locate → replay → verify → signal → accept). Identify any missing steps.
- [ ] For the matching engine: is the recovery model snapshot-and-replay from the command log (as recommended in the HA reference)? Is the snapshot watermark management documented — specifically, is the watermark written atomically with the snapshot?
- [ ] Is the RPO explicitly stated for each component that holds durable state? For the command log: is every acknowledged command written durably before acknowledgment (zero RPO)? Is the fsync policy (per-entry, per-batch, or OS page cache) documented?
- [ ] Is the RTO broken down by phase (failure detection + election + snapshot load + log replay + readiness signal)? Does the sum fall within the stated availability target?
- [ ] Is the dual-write anti-pattern avoided? Verify that the command log is the single source of truth and all other state (order book, stop list, position tracking) is derived from it — not written independently.

#### Graceful Degradation

- [ ] Are degraded-service modes documented for partial failures? For example: if the market data distributor fails, can order entry continue? If the audit consumer fails, does the matching engine block or continue?
- [ ] Is load shedding documented for the order entry path? If the matching queue is full, are new orders rejected with an appropriate FIX reject reason?

---

### 13. Low Latency Design Posture

Evaluate the architecture's latency posture against the patterns in the low-latency reference documents. The detailed per-component latency audit is performed by the low-latency reviewer — this section focuses on architectural-level latency decisions that cut across components.

#### Allocation Strategy

- [ ] Is the allocation-free hot path constraint stated as an architectural law (not just a per-component guideline)? Is the hot path (critical path) explicitly defined — which threads, which operations, which data structures?
- [ ] For each building block on the hot path, is the allocation approach documented (pre-allocation, pooling, flyweight)? Use the low-latency tactics reference to verify the approach is appropriate.
- [ ] Is the session thread's allocation posture documented separately from the matching thread's? Session-thread allocation is tolerated but contributes to GC pressure — is this acknowledged?

#### Threading Model and Queue Design

- [ ] Does the architecture enforce the single-writer principle? For each mutable data structure on the hot path, verify that exactly one thread writes to it. Cross-reference against the threading model in checklist §4.
- [ ] For each inter-thread queue, is the type (SPSC/MPSC), capacity, and backpressure policy documented? Use the threading-and-queues reference to verify the queue type matches the producer/consumer cardinality.
- [ ] Is the wait strategy documented for the matching thread (busy-spin, yield, park)? Is core affinity mentioned for the matching thread in Topologies B/C?
- [ ] Are off-path consumers (audit, market data, metrics) documented as never backpressuring the matching thread? Is the overflow policy for each off-path queue explicit?

#### Latency Budget

- [ ] Is there a per-stage latency budget for the critical path (FIX parse → pre-trade → enqueue → match → enqueue → respond)? Even approximate targets (sub-microsecond, single-digit microseconds, tens of microseconds) help bound expectations.
- [ ] Is the Chronicle Queue write latency (Topologies B/C) accounted for in the latency budget? Is the fsync policy's impact on latency documented?
- [ ] Are all pre-trade validation checks documented as O(1)? Is any check potentially blocking (I/O, cross-thread lock, database)?

#### JVM-Level Architecture Decisions

- [ ] Is the GC collector choice documented as an architectural decision (not deferred to operations)? Does the choice align with the latency target?
- [ ] Is a warm-up procedure documented (synthetic traffic before accepting real connections)?
- [ ] Is it documented that only one implementation of each hot-path interface is loaded per JVM (to preserve monomorphic call sites for JIT inlining)?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — Layer isolation is enforced, all topologies are fully specified, the threading model accounts for all threads and their lifecycle, all data flows are documented, each NFR has a corresponding design mechanism, the API contracts are complete, the HA posture (redundancy, failover, recovery, split-brain prevention) is consistent and documented, and the latency posture (allocation strategy, threading model, queue design, JVM decisions) is architecturally sound.

**APPROVED WITH CONDITIONS** — The architecture is sound but has gaps that require documentation updates (not redesign). Each condition must be addressed before implementation of the affected component. Immediately follow the status line with:

```
## Conditions
1. [Section, gap, recommended documentation addition]
```

**BLOCKED** — A structural gap exists that would require redesign to fix: a layer isolation violation with no mitigation path, an undocumented threading race with no design mechanism to resolve it, a missing data flow for a success criterion, or a module dependency direction that violates the isolation law. Immediately follow the status line with:

```
## Blocking Issues
1. [Section, nature of the violation, recommended fix]
```

An issue is **blocking** if: a layer isolation law is violated with no documented workaround; a thread produces or consumes from a queue that is not documented, making the threading model incomplete; a success criterion has no corresponding design mechanism anywhere in the documentation; or a module dependency direction creates a cycle.

An issue is a **condition** if: a design mechanism exists but is not explicitly documented (e.g., a shutdown sequence is implied but not stated); a config key is missing from the schema but the component is otherwise designed; or a data flow is partially documented but has gaps in one step.

---

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Layer Isolation Assessment** — For each module boundary, state whether the isolation law is satisfied, partially satisfied, or violated. Include the evidence (which document confirms the dependency direction).

**Threading Model Assessment** — List every thread identified in the architecture. For each, note: owner module, input, output, shutdown hook. Flag any thread that lacks a documented lifecycle.

**Data Flow Coverage** — List each documented data flow and its completeness. List any missing data flows that affect success criteria.

**NFR and Success Criteria Gaps** — For each NFR and success criterion, note whether a design mechanism is present, absent, or implied but undocumented.

**Configuration Schema Gaps** — List any missing config keys relative to the checklist above.

**High Availability Assessment** — For each component with HA requirements, state the redundancy model, failover strategy, recovery mechanism, and any gaps. Flag any component that is a single point of failure without a documented mitigation.

**Low Latency Assessment** — State the allocation strategy, threading model, queue design, and JVM-level decisions. Flag any architectural-level latency risk (unbounded work on the hot path, missing backpressure policy, unacknowledged allocation, missing warm-up procedure).

**Design-Level Recommendations** — Structural documentation additions that would close identified gaps without requiring redesign.
