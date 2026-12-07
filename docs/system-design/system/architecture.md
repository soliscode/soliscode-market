# Electronic Market — Architecture

> Language-agnostic structural description. For Java class names and implementation details, see [../../tech-design/reference/java-conventions.md](../../tech-design/reference/java-conventions.md) and [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. Logical Layers

The system is composed of five independent layers. Every boundary between layers is crossed exclusively through a `Transport` interface or the sequencer log.

```mermaid
graph TD
    session["Session Layer\nOne thread per FIX session\nTranslates FIX messages ↔ domain Commands/Events"]
    sequencer["Sequencer\nAssigns monotonic sequence numbers, sole writer of command log\nSingle-threaded, one instance per matching shard\nNo business logic — ordering, durability, and log ownership only"]
    matching["Matching Layer (primary)\nTails sequencer log, applies commands in sequence order\nOrder Manager + MatchingEngine (pluggable)\nFixed thread pool, each instrument pinned to one thread\nAll hot-path state pre-allocated, no per-order allocation"]
    standby["Matching Layer (standby)\nTails same sequencer log\nStays warm for handoff"]
    marketdata["Market Data Layer\nDepth cache + snapshot publisher, port B"]
    audit["Audit / Reporting Layer\nTrade records, async logging\n(off critical path)"]

    session -->|"Transport&lt;MatchingCommand&gt;"| sequencer
    sequencer -->|"SequencerLog (tailed independently by primary and standby via SequencerLogTransport)"| matching
    sequencer -->|"SequencerLog"| standby
    matching -->|"Transport&lt;Event&gt;"| marketdata
    matching -->|"Transport&lt;Event&gt;"| audit
```

---

## 2. Deployment Topologies

Three topologies are supported, all running the same code — selected entirely by configuration:

### Topology A — Single Process
All layers in one process; in-process transport (no encoding). No persistence. The sequencer is embedded in-process as a trivial sequence-number counter with no separate thread and no durable log. Intended for development, testing, and simulation — not for high-performance production.

**Allocation constraints in Topology A:** N-03 (allocation-free critical path) does not apply. Because all layers share a single JVM, the critical path inherits the allocation profile of the weakest component (session layer, pre-trade validation, QuickFIX/J). Normal Java application GC behaviour is expected. Allocation-free optimizations in the matching engine (pooled `OrderEntry`, pooled `ArrayDeque`, `SortedLongKeyMap`) are retained on a best-effort basis — they reduce GC pressure but cannot eliminate it, since surrounding layers allocate freely. No GC-tuning NFRs target Topology A.

### Topology B — Multi-Process, Single Machine
Session, Sequencer, and Matching each run in their own process; socket or high-performance shared-memory transport connects them. The sequencer owns the durable command log. Persistence active. An active-passive standby matching process continuously tails the same sequencer log, staying warm for zero-downtime handoff. The sequencer itself may also have an active-passive standby; its failover is simpler because it carries no order book state.

### Topology C — Multi-Machine
Session, Sequencer, Matching, and market-data processes may run on different hosts; socket or high-performance network transport connects them. Multiple session-layer instances may run in parallel and route commands to the correct sequencer (and thus matching) process by instrument-shard assignment in config. As in Topology B, each matching process runs with an active-passive standby that continuously tails the sequencer log.

**RFQ engine process placement:** in Topology B, the RFQ engine (`market-rfq`) runs as a separate process co-located with the matching engine on the same machine. In Topology C, the RFQ engine runs as a separate process on a dedicated host or co-located with the matching engine, depending on load. The RFQ engine communicates with the session layer via the FIX acceptor port and with the matching engine via the sequencer.

**The aggregation cluster (ADR 054, ADR 055; T-0539).** Where matching runs as a cluster, replicas of the aggregation cluster run beside it, each a process of its own (the role `aggregation-replica`). A replica reads every matching shard's output and log recordings from the members' archives, always from a follower, and keeps each open order's record: the order as its client sent it, its current `ClOrdID` and its quantities. It writes checkpoints, which are a store, and a replica that has none copies another's. Replicas agree by reading the same records, not by talking: equal places give equal records. A replica decides nothing about a request. One replica, which holds an etcd lease, decides the venue's breach levels (T-0588, ADR 060): it alone sends to the shards, as producer 4094, and its epochs, opened under the lease's token, fence any earlier holder; the others send nothing. Since T-0513 (ADR 056) a session process on a matching cluster (a gateway) reads its state back from a replica at every start and at a takeover, before it binds: its open orders, the used `ClOrdID`s and each session's exposure. At a participant's Logon it fetches from a replica the reports that the session may lack. It keeps no session journal and no saved FIX session state, so each of its sessions starts again at 1 after the gateway is lost or restarted. A matching cluster with a session process therefore needs at least one replica, and two if the venue must not stop for one. The totals for risk limits are T-0522. Topology A and the topologies without a matching cluster have no replica.

### Topology Deployment Matrix

| Topology | Sequencer | Session | Matching | Market Data | RFQ | HA | Notes |
|----------|-----------|---------|----------|-------------|-----|----|-------|
| A | In-process | In-process | In-process | In-process | In-process | None | Single JVM, dev/test |
| B | Separate process | Separate process | Separate process | Separate process | Co-located with Matching | Active/Standby per module | Multi-process, single machine |
| C | Separate process | Separate process | Separate process | Separate process | Separate process | Active/Standby, separate machines | Full HA, production |

### Topology-to-Transport Mapping

The `market.transport.type` configuration value is normatively constrained by topology. `MarketConfigValidator` enforces this at startup and rejects invalid combinations with a FATAL error.

| Topology | Valid `market.transport.type` values | Invalid values |
|----------|--------------------------------------|----------------|
| A (single-process) | `IN_PROCESS` | `SOCKET`, `HIGH_PERF` |
| B (multi-process, single machine) | `SOCKET`, `HIGH_PERF` | `IN_PROCESS` |
| C (multi-machine) | `SOCKET`, `HIGH_PERF` | `IN_PROCESS` |

`IN_PROCESS` passes object references directly between layers; it cannot cross process boundaries and is therefore invalid for Topology B/C. `HIGH_PERF` requires Aeron shared-memory IPC or UDP and is the production default for Topology B/C latency-sensitive deployments. `SOCKET` is acceptable for Topology B/C in environments where Aeron is not available or for initial integration testing. See §6 for the full transport × codec matrix.

### Instrument Partitioning
Multiple matching processes may run in parallel, each owning a disjoint set of instruments. The instrument-to-process assignment is static and defined in config. Adding a second matching process for additional instruments requires only a config change — no code changes.

---

## 3. Data Flows

### 3.1 New Limit Order (no match)

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer

    FC->>SL: NewOrderSingle
    Note over SL: pre-trade checks<br/>assign orderId<br/>store order context<br/>encode command
    SL->>SEQ: enqueue to MPSC
    Note over SEQ: assign seq# N<br/>append to log<br/>(matching tails)
    Note over ML: dequeue (seq# N)<br/>OrderManager: assign state<br/>MatchingEngine: no match → rest<br/>encode Event ExecType=New
    ML->>SL: enqueue to SPSC
    Note over SL: dequeue<br/>lookup order context<br/>build ExecutionReport
    SL->>FC: ExecType=New
```

### 3.2 New Limit Order (full match)

```mermaid
sequenceDiagram
    participant FCA as FIX Client (aggressor)
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant MDL as Market Data Layer
    participant FCR as FIX Client (resting)

    FCA->>SL: NewOrderSingle
    SL->>SEQ: command
    Note over SEQ: assign seq# N<br/>append to log
    Note over ML: dequeue (seq# N)<br/>MatchingEngine: match found<br/>produce Fill events for both sides
    Note over ML: append Fill events (both sides) to the event journal (ADR 045)
    SL->>SL: session poller reads the journal from its own position
    ML->>MDL: off-path queue
    ML->>SL: PriceReference event (in the journal) — best bid/ask update
    Note over SL: BestPriceCache updated<br/>used for BEST_OPPOSITE price-band check
    SL->>FCA: ExecType=Fill
    FCR->>FCR: ExecType=Fill
```

> **Outbound path (ADR 045):** matching appends every event to the shard's event journal and never waits for the session layer; the session layer's poller reads the journal from its own position and sends the reports (both sides of a fill in this diagram).
>
> **PriceReference edge:** After each fill that changes the best bid or best ask, the `InstrumentProcessor` emits a `PriceReference` event (eventType=3) to the event journal. The session layer's `BestPriceCache` is updated from this event and used for the `BEST_OPPOSITE` price-band check (Rule P-3). See §2 `PriceReference` entity and `api-contracts.md §PriceReference Event`.

### 3.3 Order Cancel

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer

    FC->>SL: OrderCancelRequest
    Note over SL: lookup orderId<br/>encode Cancel command
    SL->>SEQ: MPSC
    Note over SEQ: assign seq# N<br/>append to log
    Note over ML: dequeue (seq# N)<br/>OrderManager: remove from book<br/>StopList: remove if stop order
    ML->>SL: SPSC (ExecType=Cancelled)
    SL->>FC: ExecutionReport
```

### 3.3a Order Cancel/Replace (OrderCancelReplaceRequest)

`OrderCancelReplaceRequest` (FIX tag 35=G) follows the same session→sequencer→matching path as a cancel, but the session layer encodes a `CancelReplace` command (`templateId=3`) carrying the new price, quantity, and/or side. At the matching layer, `InstrumentProcessor` atomically removes the resting order and re-inserts it at the new parameters. Queue priority depends on `market.matching.cancel-replace-priority`: `RESET_ON_ANY_CHANGE` (order loses time priority on any change) or `PRESERVE_ON_DECREASE_ONLY` (time priority preserved on quantity decrease only). The matching layer emits a single `ExecType=Replace` event; the session layer builds an `ExecutionReport` with `ExecType=5 (Replace)` and the updated `LeavesQty`.

**Cancel/replace for stop orders:** if the target order is a resting stop (not yet triggered), the `StopList` entry is updated with the new stop price and/or limit price. The order retains its position in the stop list as if it had been cancelled and re-added with the new parameters.

**Rejection path:** if the order is not found, is in a terminal state, or is an IOC/FOK (already resolved), the session layer returns `OrderCancelReject (35=9)` with the appropriate `CxlRejReason` without forwarding a command to the matching layer.

### 3.4 Stop Order Activation

All within the Matching Layer, on a single thread — no cross-thread communication. The trigger mode is governed by `market.matching.stop-trigger-mode` (`DEFERRED` by default; `INLINE` available for backward compatibility).

**DEFERRED mode (default):** `checkTriggers()` enqueues triggered stops into a pre-allocated `deferredStopsQueue` ring buffer rather than submitting them inline. The `InstrumentProcessor` main loop drains the deferred queue before dequeuing each subsequent inbound command, processing up to `stop-trigger-batch-size` stops per cycle. This matches the approach used by CME Globex, ICE, and LSE Turquoise, and bounds the latency contribution of any stop cascade to `stop-trigger-batch-size × per-stop-cost` per inbound-command cycle.

```mermaid
graph TD
    A["InstrumentProcessor main loop"]
    B["Drain deferredStopsQueue\n(up to stop-trigger-batch-size stops)\nFor each stop:\n  enqueue ExecType=New re-entry to SPSC\n  submit to MatchingEngine\n  checkTriggers() → adds any new stops to deferredStopsQueue"]
    C["Dequeue one inbound command\nfrom MpscArrayQueue"]
    D["Process command\nMatchingEngine.submit()\ncheckTriggers() → adds triggered stops to deferredStopsQueue"]

    A --> B
    B --> C
    C --> D
    D --> A
```

**INLINE mode (legacy):** `checkTriggers()` submits triggered stops directly and recursively on the matching thread. Bounded by `stop-cascade-depth-limit` and `stop-trigger-fan-out-limit`. Worst-case burst = `fan-out-limit × cascade-depth-limit` submissions per fill event. This mode is retained for operators who require single-cycle cascade completion; it is not recommended for latency-sensitive deployments.

```mermaid
graph TD
    A2["MatchingEngine produces fill"]
    B2["OrderManager records last trade price"]
    C2["StopList.checkTriggers(lastPx)"]
    D2["For each triggered stop (up to fan-out-limit, cascade-depth-limit):\nenqueue ExecType=New re-entry to SPSC\nsubmit back to MatchingEngine (same thread, direct call)\nmay produce further fills (cascade)\nall fills enqueued to SPSC / off-path queues normally"]

    A2 --> B2
    B2 --> C2
    C2 --> D2
```

### 3.5 Cancel-on-Disconnect

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant ML as Matching Layer
    participant AL as Audit Layer

    FC-xFC: disconnect / logout
    Note over SL: QFJ fires onLogout callback<br/>encode CancelAll(sessionId)
    SL->>ML: MPSC
    Note over ML: OrderManager: cancel all orders for sessionId<br/>produce Cancelled events<br/>(no SPSC: session gone)
    ML->>AL: audit queue
```

The CancelAll command carries a session identifier. The OrderManager maintains a session→orders index and cancels each order. Resulting events are routed only to the off-path audit queue; the session's outbound queue is discarded once the session is torn down. `BookChanged` events are coalesced: individual cancels suppress per-cancel `BookChanged` emission, and a single `BookChanged` is emitted per instrument after all cancels for that instrument complete (see [Feature 008 design](../features/008-cancel-on-disconnect/design.md)).

**Latency profile — O(N) matching-thread spike:** `CancelAll` processing is not bounded per cycle. The matching thread processes all `N` resting orders for the session in a single pass before returning to the inbound queue. Estimated latency: `CancelAll latency ≈ N_resting_orders × per-cancel-cost-µs` (approximately 0.5–2 µs per cancel on reference hardware). At the default maximum session order count (see Feature 004 Rule N-1), this is bounded in practice; however, a kill-switch `CancelAll` over all sessions can amplify this to `N_sessions × N_orders_per_session` if sessions hold large resting books. Operators should monitor the `queue.inbound.depth` metric after kill-switch or mass-disconnect events; sustained high depth indicates the matching thread is draining a large CancelAll batch and inbound orders are queuing.

### 3.5a Kill Switch Signal Path (operator kill switch ≤1 s)

Kill switch signal path: operator sends kill switch command via the admin API → admin process forwards `AdminCommand` to the sequencer via `AdminTransport` → sequencer assigns a sequence number and appends to the command log → matching layer reads the sequenced command and processes `CancelAll`, cancelling all resting orders for the target session/firm/account. The ≤1 s latency bound covers the path from API call receipt to the last order being cancelled; it is guaranteed by the CancelAll coalescing rule (single `BookChanged` per instrument), the MPSC queue drain time, and the low additional latency of sequencer logging (single-digit microseconds).

### 3.5b Admin Command Data Flow

```mermaid
sequenceDiagram
    participant OP as Operator
    participant AT as AdminTransport
    participant SEQ as Sequencer
    participant ML as Matching Layer

    OP->>AT: AdminCommand (halt, resume, kill switch, state transition)
    Note over AT: encode as SBE frame (templateId=7)
    AT->>SEQ: deliver to sequencer
    Note over SEQ: assign sequence number<br/>append to command log
    SEQ->>AT: AdminResponse (ack with sequence number)
    SEQ->>ML: SequencerLogTransport (sequenced command)
    Note over ML: AdminCommandProcessor<br/>applies on matching thread
```

Admin commands are routed from the operator via `AdminTransport` depending on the command scope (Rule AD-3, [Feature 021](../features/021-operator-admin-api/requirements.md)):

- **State-changing commands affecting matching** (types 1–9: halt, resume, kill switch, suspend, cancel-all) are forwarded to the **sequencer**, which assigns a sequence number, appends the command to the log, and returns an acknowledgement. The matching layer reads the sequenced command from the log and applies it via `AdminCommandProcessor`. This guarantees deterministic ordering relative to client order flow and ensures the standby matching process applies admin state changes at the same sequence position as the primary (Rule AD-12).
- **State-changing commands affecting the session layer only** (types 10–13: participant suspend/unsuspend, block/unblock) are routed directly to the session layer. These do not require sequencer ordering because they do not affect matching state.
- **Read-only query commands** (types 14–26) are routed directly to the target process by `AdminCommandRouter` and return results inline.

The admin process receives a response after the sequencer acknowledgement (command logged, sequence number assigned) — it does not wait for matching-layer application. Operators can query instrument/session state to confirm the command has been applied.

**Sequencer latency impact on kill switch:** Routing admin commands through the sequencer adds single-digit microseconds of latency (one Chronicle Queue append). This is negligible relative to the ≤1 s kill switch latency bound (§3.5a) and is justified by the standby consistency guarantee it provides.

**Deterministic ordering (kill switch vs. in-flight client orders):** Because both admin commands and client orders pass through the sequencer, their relative ordering is determined by arrival order at the sequencer. A kill switch command and a `NewOrder` from a client are assigned adjacent sequence numbers; the matching layer processes them in sequence-number order. Both orderings produce correct results — if `NewOrder` is sequenced first, it rests briefly before the subsequent `CancelAll` cancels it; if the kill switch is sequenced first, the session is blocked before the order reaches the matching layer. Operators must not assume a kill switch cancels orders submitted in the same millisecond window. On a matching cluster (T-0587, ADR 059) the engine refuses nothing for a block: each shard writes a record of the kill switch to its output, every gateway blocks the target from it, and each gateway cancels its own orders of the target that a shard accepted after the record (Feature 020, Rules KS-13 and KS-14).

### 3.6 Market Data Subscription

```mermaid
sequenceDiagram
    participant MDS as Market Data Subscriber
    participant MDL as Market Data Layer
    participant ML as Matching Layer

    MDS->>MDL: MarketDataRequest(V)
    Note over MDL: SubscriptionRegistry<br/>record subscriber + symbol<br/>send DepthCache snapshot
    MDL->>MDS: MarketDataSnapshot(W)

    Note over ML: (after any book change)<br/>claim buffer from pool<br/>write depth snapshot
    ML->>MDL: BookChanged (buffer) via SpscArrayQueue
    Note over MDL: DepthCache update<br/>SnapshotPublisher
    MDL->>MDS: MarketDataSnapshot(W)
    MDL->>ML: release buffer to pool (SpscArrayQueue, recycle)
```

Buffer ownership: the matching thread claims a pre-allocated `DirectBuffer` from a per-instrument pool (`SpscArrayQueue`), writes the depth snapshot, and enqueues the reference. The market-data consumer reads it, updates `DepthCache`, publishes to subscribers, then releases the buffer back to the pool. If the pool is exhausted, the event is dropped and an overflow counter is incremented (slow-consumer backpressure). The pool model (not single-slot) preserves FIFO ordering for events that are not dropped, which is required by the incremental market data feed (Feature 026) — see §3.6a for the incremental data flow. Note: pool exhaustion still causes individual events to be dropped (see drop-on-full policy above); FIFO ordering applies to the non-dropped events that do flow through the queue. See [../../features/006-market-data/design.md](../../features/006-market-data/design.md).

**`BookChanged` SPSC queue write policy:** The `BookChanged` SPSC queue between the matching thread and the market data consumer uses `SpscArrayQueue` (JCTools). The market data consumer's write policy is drop-on-full: if the queue is full (the market data consumer is behind), the `BookChanged` event is dropped, the `market.data.book_changed.dropped` counter is incremented, and the matching thread returns immediately without blocking. This is consistent with Rule D-04's pool-exhaustion caveat.

### 3.6a Incremental Market Data Subscription

```mermaid
sequenceDiagram
    participant MDS as Market Data Subscriber
    participant MDL as Market Data Layer
    participant ML as Matching Layer
    participant RP as Relay Process (Topology B/C only)

    MDS->>MDL: MarketDataRequest(V) MDUpdateType=1
    Note over MDL: SubscriptionRegistry<br/>record subscriber as incremental<br/>send DepthCache snapshot
    MDL->>MDS: MarketDataSnapshot(W) initial baseline

    Note over ML: (after any book change)<br/>write BookDelta (type=0x01) or BookChanged (type=0x02)<br/>enqueue to typed SpscArrayQueue
    ML->>MDL: typed event (BookDelta or BookChanged) via SpscArrayQueue

    Note over MDL: branch on type byte<br/>BookChanged → SnapshotPublisher (35=W) for snapshot subscribers<br/>BookDelta → DeltaPublisher (35=X) for incremental subscribers<br/>DepthCache patched in place for both types

    alt snapshot subscriber
        MDL->>MDS: MarketDataSnapshot(W)
    else incremental subscriber
        MDL->>MDS: MarketDataIncrementalRefresh(X) RptSeq continuity
    end

    Note over MDL: serialize-once: 35=X body encoded once<br/>per-subscriber FIX framing applied at write time

    opt Topology B/C relay path
        MDL->>RP: DELTA frame (0x05) pre-encoded body
        RP->>MDS: MarketDataIncrementalRefresh(X) per-session framing
    end
```

The typed off-critical-path queue carries both `BookDelta` (type prefix `0x01`) and `BookChanged` (type prefix `0x00`) events for each instrument, distinguished by a one-byte type field. FIFO ordering across both event types ensures `RptSeq` continuity — incremental subscribers can detect gaps by checking that each `RptSeq` is exactly one greater than the previous. The `DepthCache` is patched in place on `BookDelta` events (individual level add/modify/delete) and fully overwritten on `BookChanged` events (full snapshot), keeping the cache consistent for new subscribers and reconnects. See [../../features/026-incremental-market-data/design.md](../../features/026-incremental-market-data/design.md).

### 3.7 Crash Recovery (startup, Topology B/C)

#### 3.7.1 Canonical Startup Order

Processes must start in the following order. A later process must not open its client-facing interface until all listed preconditions are satisfied.

| Step | Process | Precondition | Notes |
|------|---------|--------------|-------|
| 1 | Sequencer | Disk accessible, command log readable | Resumes appending from log tail seqNo + 1; may begin accepting session-layer commands immediately |
| 2 | Matching (primary) | Sequencer running and reachable | Loads snapshot, replays command log, signals `RECOVERED` |
| 3 | Matching (standby) | Sequencer running and reachable | Same recovery as primary; writes to local event log; routes events to null sink |
| 4 | Session layer | Matching `RECOVERED` + event log accessible + **sequencer TCP connection established** | Rebuilds `OrderContextStore`, catches up event log, then opens FIX acceptor |
| 5 | Market data | Matching running (BookChanged stream available) | May start in parallel with matching recovery; serves no clients until `DepthCache` populated |
| 6 | RFQ engine | RFQ sequencer running and reachable | Same pattern as matching; RFQ session layer waits for RFQ engine `RECOVERED` |

The sequencer is always first. The session layer's FIX acceptor is the last client-facing port to open.

#### 3.7.2 FIX Acceptor Gate Conditions

The session layer opens the FIX acceptor only after **all** of the following conditions are satisfied:

1. `OrderContextStore` fully rebuilt from Chronicle Queue event log (SL-01)
2. Event log catch-up complete to current tail (SL-03, SL-04)
3. Matching layer `RECOVERED` signal received (SL-04, AC-SL-17)
4. **Sequencer TCP connection established and healthy** — `SequencerConnectionManager` performs a lightweight probe before the acceptor opens; if the probe fails, the session layer retries (see §3.7.3)

**Health endpoint gate contract:** `RecoveryHealthIndicator` (owned by `market-app`) reflects the aggregate gate state — it returns `UP` only when all four conditions above are satisfied, and `DOWN` or `OUT_OF_SERVICE` while any condition is pending. It is exposed on the Spring Actuator endpoint at `http://localhost:${management.server.port}/actuator/health`. The FIX acceptor is the subscriber of this gate: `MarketAcceptor` calls `RecoveryHealthIndicator.isRecovered()` before opening the acceptor socket, and will not open the port until `isRecovered()` returns `true`. External load balancers and orchestration tools (e.g., Kubernetes readiness probes) should poll `/actuator/health` to determine when the session layer is ready to accept FIX connections. This is the single authoritative gate for both FIX readiness and operational health checks.

Conditions 1–3 can be satisfied independently of the sequencer. Without condition 4, a client could log in (advancing FIX sequence numbers) and submit orders before the sequencer is reachable, producing undefined transport-layer behavior on `sequencerTransport.submit()`. Gating on condition 4 ensures clients either cannot connect at all (TCP refused while gated) or connect to a fully functional stack.

#### 3.7.3 Sequencer Connection Retry Policy (`SequencerConnectionManager`)

At session layer startup, `SequencerConnectionManager` attempts to establish the TCP connection to the sequencer with the following policy:

- **Initial connect timeout:** `market.sequencer.connect-timeout-ms` (default: 5000 ms)
- **Retry backoff:** starts at `market.sequencer.backoff-initial-ms` (default: 100 ms), doubles on each failure up to `market.sequencer.backoff-max-ms` (default: 10 000 ms)
- **During retries:** the session layer remains in startup/gated state; the FIX acceptor port is not opened; each attempt emits INFO
- **Maximum wait:** if the sequencer is unreachable for more than `market.sequencer.startup-max-wait-seconds` (default: 120 s), the session layer logs FATAL and exits — it cannot function without the sequencer

#### 3.7.4 Sequencer Unavailability Mid-Operation

If the sequencer connection drops after the session layer is already serving clients:

- In-flight `submit()` calls on `SequencerTransport` fail immediately (no blocking, no queue drain)
- The failing `submit()` causes the session thread to reject the order with `ExecutionReport(OrdStatus=Rejected, OrdRejReason=0, Text="Sequencer unavailable — order not accepted")`
- `SequencerConnectionManager` begins reconnecting with the same backoff policy as at startup
- During the reconnect window, all new `NewOrderSingle`, `OrderCancelReplaceRequest`, and `OrderCancelRequest` messages are rejected with the same error (the sequencer is required to route cancels)
- Resting orders in the matching layer are unaffected; they continue to match against incoming orders that were sequenced before the disconnect
- Once the sequencer reconnects, new orders are accepted normally; no backfill is needed for orders rejected during the outage window

#### 3.7.5 Recovery Sequence Diagram

```mermaid
graph TD
    subgraph sequencerStartup["Sequencer Process (startup)"]
        SNS["SequenceNumberStore\nread last-assigned sequence number (N)"]
        resumeSeq["resume appending from N+1\n(may begin accepting session-layer commands immediately)"]
        SNS --> resumeSeq
    end

    subgraph matchingStartup["Matching Process (startup)"]
        SL_snap["SnapshotLoader\nscan snapshot directory per instrument\nload latest valid snapshot file\nrestore order book + stop list state\nrecord snapshot's sequencer position (P)"]
        WS["WatermarkStore\nread watermark file → last confirmed sequencer position (W)\neffective replay start = max(P, W) + 1"]
        SLR["SequencerLogReplayer\nopen sequencer log at replay-start position (via SequencerLogTransport)\nfor each SequencedCommand:\n  if seqNo ≤ last-applied → skip (idempotency guard)\n  else → submit to InstrumentProcessor (same path as live)\n         update WatermarkStore\nsignal: recovery complete, begin tailing live log"]
        matchRecovered["Matching signals RECOVERED"]

        SL_snap --> WS
        WS --> SLR
        SLR --> matchRecovered
    end

    subgraph sessionStartup["Session Layer (startup)"]
        seqConn["SequencerConnectionManager\nestablish TCP connection to sequencer\n(retry with backoff; FATAL after startup-max-wait-seconds)"]
        rebuildOCS["rebuild OrderContextStore\n(event log catch-up to tail)"]
        gate["all gate conditions satisfied?\n1 OrderContextStore rebuilt\n2 event log caught up\n3 matching RECOVERED\n4 sequencer TCP established"]
        openFIX["open FIX acceptor\nbegin accepting Logon requests"]

        seqConn --> gate
        rebuildOCS --> gate
        gate -->|"yes"| openFIX
    end

    resumeSeq -->|"sequencer ready"| seqConn
    matchRecovered -->|"RECOVERED signal"| gate
```

Notes:
- **Idempotency skip position and replay start:** before command log replay begins, the `SequenceNumberStore` is checked for the last applied sequence number — this value is the replay start position (also called the idempotency skip position). Replay starts from that position + 1, not from the beginning of the log. This means only commands that were not yet applied at the time of crash are re-executed; commands with `seqNo ≤ lastApplied` are skipped by the P-02 idempotency guard and produce no side effects.
- Before replaying command log entries, the matching layer also checks for an existing `RECOVERY_FENCE` marker in the event log (see Feature 009 Rule P-19). The fence, if present, marks the end of the orphan event range from the previous partial execution. The audit consumer skips events between `eventLogSafePosition` and the fence index during recovery.
- The sequencer may resume accepting and logging new commands before the matching process finishes recovery; those commands accumulate in the log and are applied by the matching process as it catches up
- During replay, events are not re-published to the session layer (clients are not connected yet). Commands with `seqNo ≤ last-applied` are skipped by the P-02 idempotency guard and produce no event log writes (they are not re-executed). Commands with `seqNo > last-applied` (i.e. the partial command that was mid-execution at crash time) **are** re-executed and their events **are** appended to the event log, preserving a complete audit record. If the event log tail exceeds `eventLogSafePosition` at startup (indicating orphan entries from the partial execution), a `RECOVERY_FENCE` sentinel is appended before replay begins to bound the orphan range for the `AuditEventConsumer` (see Rule P-19)
- **A command that fails on replay does not stop recovery (T-0213, ADR-039).** Every command is written to the command log before it is applied, so a command that fails live is in the log for good. Replay applies it with the same code on the same state, and it fails the same way. Recovery therefore treats it as the live matching loop does: the failure is logged at ERROR with the sequence number, counted (`MatchingRecoveryCoordinator.replayFailures()`, reported in the "Recovery complete" line), and replay continues with the next command. The venue comes back in the state it was in before the crash. The one failure of this kind the matching engine checks for itself, a crossed book while matching is on, no longer throws at all: it is resolved by cancelling the order and, if needed, halting the instrument (F-001 Rule 10), and a crossed book left by an auction call is uncrossed before matching is switched on (F-016 Rule PH-13). Before this, one such command made `matchingRecoveryCoordinator` throw at every boot.
- The session layer's order-context store is rebuilt in parallel by replaying its own log; if the log is incomplete or the store cannot be fully rebuilt, the process logs FATAL and halts — partial recovery is not acceptable (P-08)
- **Sequencer Chronicle Queue append failure:** if the sequencer's `SequencerLogWriter.append()` call throws (e.g. disk full, I/O error), the sequencer logs FATAL and terminates immediately. Continuing would silently skip sequence numbers, violating the total-order guarantee for the matching layer. The session layer detects the sequencer process crash via TCP disconnect and surfaces an error; in-flight commands whose sequence assignment was pending are dropped and the client must resubmit. This is the explicit correctness-over-availability trade-off documented in P-12.

#### 3.7.6 RTO Breakdown by Recovery Phase

The full cold-start RTO for Topology B/C is the sum of sequential and parallel phases:

| Phase | Owner process | Parallelism | Approximate bound | Notes |
|-------|--------------|-------------|-------------------|-------|
| Sequencer restart: read log tail + resume appending | Sequencer | Parallel with matching/session startup | < 1 s | No order-book state; reads single Chronicle Queue `seqNo` field from log tail or `SequenceNumberStore` |
| Matching: snapshot load | Matching | Sequential (must precede log replay) | 1–10 s | Proportional to instrument count × snapshot size; at 1,000 instruments × 1 MB each ≈ 5 s on SSD with no I/O contention |
| Matching: command log replay | Matching | Sequential (after snapshot) | 0–N s | Proportional to lag since last snapshot; at 500,000 replays/s and 5 min since last snapshot ≈ 30 s replay for a sustained 50,000 cmd/s book; zero if crash occurred immediately after snapshot |
| Session: `OrderContextStore` rebuild | Session | Parallel with matching recovery | 1–5 s | Proportional to number of active orders and event-log catch-up depth; rebuild and event-log catch-up run concurrently |
| Session: sequencer TCP connection | Session | Parallel with OCS rebuild | < 1 s | Backoff retry; bounded by `market.sequencer.startup-max-wait-seconds` |
| Session: wait for matching `RECOVERED` signal | Session | Blocks FIX acceptor open | = matching recovery time | Session layer gates on this signal; OCS rebuild may finish first |
| FIX acceptor open | Session | Final gate | < 100 ms | After all four §3.7.2 conditions satisfied |

**Dominant term:** command log replay time is the dominant term in most crash scenarios. Snapshot frequency (`market.persistence.snapshot-interval-seconds`) directly controls the worst-case replay window and is the primary RTO tuning lever. Halving the snapshot interval halves the worst-case replay time.

**Formula:** `RTO ≈ max(snapshot_load_s + replay_s, ocs_rebuild_s) + acceptor_open_ms`

**Worked example (unplanned failover, Topology B):**
- Snapshot load: 2 s (200 instruments)
- Log replay: 6 s (5 min since last snapshot at 50,000 cmd/s with replay at 500,000/s)
- OCS rebuild: 3 s (runs in parallel with matching recovery — not on the critical path here)
- Acceptor open: < 1 s
- **Total ≈ 9 s**

For unplanned matching-layer failover the additional etcd TTL (default 10 s) applies before the standby acquires the lease: `RTO ≈ etcd_ttl_seconds + snapshot_load_s + (lag_sequences / replay_throughput_per_s)`.

### 3.8 Periodic Snapshot

Snapshot work is split across two threads to keep file I/O off the matching hot path:

- **Matching thread (serialization phase, < 10 µs):** when the periodic control message reaches the head of the MPSC queue, the matching thread records the current sequencer log position as `snapshotSeqNo`, serializes each instrument's `OrderBook` and `StopList` into a pre-allocated `UnsafeBuffer` (one buffer per instrument, sized at startup), then sets `volatile snapshotReady = true`. This phase is allocation-free and completes in microseconds.
- **Background I/O thread (flush phase, ~1–10 ms):** polls `snapshotReady`. When `true`, writes each instrument's pre-allocated buffer to `{snapshot-dir}/{instrumentId}_{snapshotSeqNo}.snap` (temp file → atomic rename), appends a CRC32 trailer, clears `snapshotReady`, and notifies the log-trimming job that all command-log segments ending before `snapshotSeqNo` are safe to delete.
- **Skip policy:** if the background I/O thread has not finished the previous snapshot by the time the next trigger fires, the matching thread skips serialization (does not overwrite the in-flight buffer), increments `matching.snapshot.skips.total`, and returns immediately. If consecutive skips exceed `market.persistence.snapshot-max-consecutive-skips` (default 5), a WARN is emitted via the async logger. No matching work is delayed in any case.
- **Write invariant:** the matching thread is the sole writer of both the pre-allocated snapshot buffers and the `volatile snapshotReady` flag. All buffer writes happen-before the volatile write to `snapshotReady` (Java Memory Model `volatile` guarantee). The background I/O thread reads `snapshotReady` first; if `true`, it is guaranteed to observe all buffer writes that preceded the volatile store. No explicit lock or `AtomicBoolean` CAS is needed — a plain `volatile boolean` suffices because there is exactly one writer (matching thread) and one reader (I/O thread).

```mermaid
graph TD
    trigger["Control message: snapshot trigger\n(matching thread, periodic interval via TradingScheduler)"]
    checkBusy["Is snapshotReady == true?"]
    skipIncrement["increment matching.snapshot.skips.total\ncheck consecutive-skip threshold for WARN"]
    serialize["Matching thread — serialization phase\nrecord snapshotSeqNo (current sequencer log position)\nfor each instrument: serialize OrderBook + StopList → pre-allocated UnsafeBuffer\nset volatile snapshotReady = true\nrecord matching.snapshot.serialize.ns"]
    ioThread["Background I/O thread — flush phase\npoll snapshotReady\nwrite each UnsafeBuffer to temp file\nappend CRC32 trailer\natomic rename temp → live snapshot file\nclear snapshotReady\nnotify log-trimming job: segments before snapshotSeqNo eligible for deletion\nrecord matching.snapshot.io.ns"]

    trigger --> checkBusy
    checkBusy -->|"yes (I/O thread still busy)"| skipIncrement
    checkBusy -->|"no"| serialize
    serialize -.->|"background"| ioThread
```

### 3.9 Matching-Layer Rolling Update (Topology B/C)

#### Phase 0 — Standby Warmup (before initiating update)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary)
    participant SBY as Matching (standby, starting)

    Note over SBY: load latest snapshot<br/>replay sequencer log from snapshot position<br/>pre-establish outbound Transport connections
    SEQ-->>SBY: enter steady-state tailing
    Note over PRI: holds lease
    Note over SBY: does not hold lease, discards events<br/>standby lag monitored and alertable
```

#### Phase 1 — Planned Handoff (operator-initiated; zero client interruption)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary)
    participant SBY as Matching (standby)

    Note over SEQ,SBY: operator signals handoff, standby lag confirmed within bound
    Note over PRI: resolve all TRIGGERED_PENDING stops<br/>(submit synthetic commands through N)
    PRI->>PRI: releases lease at N
    SEQ-->>SBY: standby acquires lease
    Note over SBY: apply remaining log entries to tail<br/>submit TRIGGERED_PENDING stops (idempotent)<br/>begin producing events from next seq#<br/>(outbound connections already open)
    Note over SEQ: new commands accumulate in log
    Note over PRI: old primary shuts down cleanly<br/>update deployed, process restarts<br/>loads snapshot, replays log, becomes new standby
```

#### Phase 2 — Unplanned Failover (primary crash)

```mermaid
sequenceDiagram
    participant SEQ as Sequencer
    participant PRI as Matching (primary, crashed)
    participant SBY as Matching (standby)
    participant FC as FIX Clients

    Note over PRI: CRASHED
    Note over SEQ: continues appending (commands accumulate)
    Note over SBY: etcd TTL expires (≤ configured TTL)<br/>standby acquires lease
    Note over SBY: submit TRIGGERED_PENDING stops (idempotent)<br/>begin producing events from current tail
    Note over FC: FIX clients disconnect, reconnect<br/>FIX seq# resync via ResendRequest/SequenceReset
    Note over SEQ,SBY: repaired/replaced primary deployed as new standby<br/>system returns to warm-standby steady state
```

Notes:
- The sequencer appends continuously throughout both phases; there is no back-pressure on the session layer beyond normal MPSC queue depth
- Planned handoff: FIX client connections are uninterrupted — no Logout, no sequence number reset
- Unplanned failover: FIX clients experience a TCP disconnect bounded by the etcd lease TTL; standard FIX resynchronisation recovers state with no order loss
- **Unplanned failover has no lag gate:** The standby always promotes regardless of how many commands are pending replay. No `max-promotable-lag-sequences` threshold exists; the standby never declines promotion (declining would leave the system with no primary, which is worse than a slow promotion for an exchange). The resulting RTO for unplanned failover is: `RTO ≈ etcd_ttl_seconds + (lag_sequences / replay_throughput)`. At a replay throughput of 500,000 events/second and 10-second etcd TTL, a standby with 1,000,000 lagged commands requires approximately 12 seconds to resume event production. Operators must configure the `getDifferenceFromPrimary()` lag alert threshold to a value consistent with their RTO budget, ensuring the standby never accumulates more lag than the RTO budget allows.

**Standby lag bound (Topology B/C):** The maximum lag between active primary and passive standby matching processes is bounded by the Chronicle Queue segment size and network/disk throughput. At peak throughput of 100,000 commands/second with a 64KB segment, a standby that has been isolated for 5 seconds may have up to 500,000 commands to replay. Catch-up time at full replay throughput (no I/O contention) is approximately `lag_events / replay_throughput`; the operator's RTO budget must account for this window. The matching-layer admin API (`getDifferenceFromPrimary()`) provides current lag in event count; configure alerting at the lag threshold that matches the RTO budget.

**Known Residual Risks — Sequencer Split-Brain Window:** The sequencer performs a lease validity check immediately before each `appender.writeDocument()` call (`market.sequencer.lease-check-on-write=true`). Between that check and the completion of the `writeDocument()` call, a JVM GC pause or OS scheduling delay on the primary could allow the etcd lease to expire and the standby to acquire the lease — resulting in two processes believing they hold write authority simultaneously for a brief window. The accepted mitigation is running the sequencer process under ZGC with sub-millisecond pause targets, which makes this window negligibly short in practice. This residual risk is documented in [ADR-010](decisions/010-sequencer.md) (P-12). Operators must not disable `lease-check-on-write` except in single-process (Topology A) deployments where no standby exists.

### 3.9a Sequencer Rolling Update (Topology B/C)

#### Planned Sequencer Handoff

1. Operator signals primary sequencer to drain and stop accepting new commands.
2. Primary sequencer flushes all pending writes to Chronicle Queue, records the final sequence number, releases the etcd lease, and exits cleanly.
3. Standby sequencer detects lease release, acquires the lease, and reads the Chronicle Queue log tail to determine the last written sequence number.
4. Standby begins accepting commands from the session layer with sequence numbers continuing from the primary's final number; clients experience no gap.

#### Unplanned Sequencer Failover

1. Primary sequencer process dies.
2. etcd lease TTL expires (default 10 s); standby detects the expiry.
3. Standby acquires the lease.
4. Standby reads the Chronicle Queue log tail to determine the last committed sequence number, and replays any entries that were written but not yet acknowledged (Chronicle Queue's memory-mapped file guarantees durability even on primary crash, so no writes are lost).
5. Standby resumes appending from log tail + 1.

**Client-visible gap:** up to lease TTL (default 10 s) of order acceptance disruption.

**In-flight commands during sequencer outage:** if the sequencer becomes unavailable (process crash or network partition in Topology B/C), the session layer's outbound command queue fills to its configured capacity. When capacity is reached, new inbound FIX messages are back-pressured: the FIX session thread blocks until space is available or the session's client-disconnect timeout fires. Commands in-flight at the time of sequencer loss are not retried automatically; the sequencer's replay-on-reconnect mechanism re-delivers from the last committed watermark.

### 3.10 RFQ-Engine Rolling Update (Topology B/C)

The same three-phase protocol applies to the RFQ engine. The RFQ sequencer is a separate process from the matching sequencer; its log, lease key, and standby are independent.

#### Phase 0 — Standby Warmup

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary)
    participant RFQSBY as RFQ Engine (standby, starting)

    Note over RFQSBY: tail RFQ sequencer log from beginning<br/>re-arm timers from absolute epoch timestamps in log<br/>pre-establish outbound Transport connections
    RFQSEQ-->>RFQSBY: enter steady-state tailing; discard events
```

#### Phase 1 — Planned Handoff

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary)
    participant RFQSBY as RFQ Engine (standby)

    Note over RFQSEQ,RFQSBY: operator signals handoff
    Note over RFQPRI: submit synthetic commands for<br/>any FIRED_PENDING timers (flush)
    RFQPRI->>RFQPRI: releases lease
    RFQSEQ-->>RFQSBY: standby acquires lease
    Note over RFQSBY: submit FIRED_PENDING timers (idempotent)<br/>begin producing events (connections open)
    Note over RFQPRI: old primary shuts down, update deployed, restarts as new standby
```

#### Phase 2 — Unplanned Failover

```mermaid
sequenceDiagram
    participant RFQSEQ as RFQ Sequencer
    participant RFQPRI as RFQ Engine (primary, crashed)
    participant RFQSBY as RFQ Engine (standby)
    participant FC as FIX 4.4 Clients

    Note over RFQPRI: CRASHED
    Note over RFQSEQ: continues appending
    Note over RFQSBY: etcd TTL expires<br/>standby acquires lease
    Note over RFQSBY: submit FIRED_PENDING timers (idempotent)<br/>begin producing events from current tail
    Note over FC: FIX 4.4 clients disconnect, reconnect<br/>standard FIX resynchronisation
    Note over RFQSEQ,RFQSBY: repaired/replaced primary deployed as new standby
```

Notes:
- In-flight RFQ sessions are preserved: the standby's `RfqRegistry` is up-to-date because it has been tailing the same sequencer log
- Timer state is consistent: the standby re-armed all timers from absolute epoch timestamps in the log; no timer is lost or double-fired
- Planned handoff: FIX 4.4 client connections (dealers and requesters) are uninterrupted

> Requirements: matching layer HA/rolling update → [../features/012-matching-ha/requirements.md](../features/012-matching-ha/requirements.md); RFQ HA/rolling update → [../features/011-rfq-engine/requirements.md](../features/011-rfq-engine/requirements.md) §Topology B/C Requirements; market data HA/rolling update → [../features/013-marketdata-ha/requirements.md](../features/013-marketdata-ha/requirements.md).

### 3.11 Market Data Layer Rolling Update (Topology B/C)

The market data layer warm-standby pattern differs from the matching and RFQ layers in two important ways:

1. **No sequencer** — the `BookChanged` event stream is not ordered by a separate sequencer; events arrive from the matching layer and are consumed in arrival order. No synthetic commands, no TRIGGERED_PENDING state.
2. **Inbound subscriber connections** — subscribers connect *to* the market data acceptor; the standby cannot pre-accept their sessions. On failover, subscribers experience a TCP disconnect and reconnect regardless of standby readiness.

**BookChanged event transport by topology:**
- Topology B (single machine): matching layer writes `BookChanged` events to a Chronicle Queue log (no fsync — page cache only); both primary and standby market data processes tail it independently via `BookChangedLogTransport`
- Topology C (multi-machine): matching layer publishes via Aeron multicast; both market data processes subscribe to the same stream independently

#### Phase 0 — Standby Warmup

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby, starting)

    ML-->>MDSBY: BookChanged events (Chronicle Queue B / Aeron multicast C)
    Note over MDSBY: tail BookChanged stream<br/>build DepthCache continuously<br/>lease not held, FIX acceptor not started<br/>standby lag monitored and alertable
    Note over MDPRI: holds lease<br/>publishes snapshots
```

#### Phase 1 — Planned Handoff

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary)
    participant MDSBY as Market Data (standby)
    participant SUB as Subscribers

    Note over ML,MDSBY: operator signals handoff, standby lag confirmed within bound
    Note over MDPRI: complete in-flight snapshot publications<br/>send FIX Logout to all subscriber sessions
    MDPRI->>MDPRI: releases lease
    ML-->>MDSBY: standby acquires lease
    Note over MDSBY: start FIX acceptor<br/>begin accepting subscriber connections<br/>DepthCache already current — first snapshot accurate
    Note over SUB: subscribers reconnect, resubscribe via MarketDataRequest
    Note over MDPRI: old primary shuts down cleanly<br/>update deployed, process restarts<br/>tails BookChanged stream, rebuilds DepthCache<br/>becomes new standby (does not start FIX acceptor)
```

#### Phase 2 — Unplanned Failover

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant MDPRI as Market Data (primary, crashed)
    participant MDSBY as Market Data (standby)
    participant SUB as Subscribers

    Note over MDPRI: CRASHED
    Note over ML: continues writing BookChanged events
    Note over MDSBY: continues tailing, DepthCache stays current
    Note over MDSBY: etcd TTL expires<br/>standby acquires lease
    Note over MDSBY: start FIX acceptor<br/>begin accepting subscriber connections
    Note over SUB: subscribers detect TCP disconnect, reconnect<br/>resubscribe via MarketDataRequest
    Note over MDSBY: first snapshot served is accurate
    Note over ML,MDSBY: repaired/replaced primary deployed as new standby<br/>system returns to warm-standby steady state
```

Notes:
- `DepthCache` is derived state; it is rebuilt automatically from the continuous `BookChanged` event stream — no snapshot, no replay from start, no rebuild delay on promotion
- `SubscriptionRegistry` is not replicated; it is rebuilt organically as subscribers reconnect and resubscribe
- Planned handoff: subscribers experience a Logout / Logon cycle and standard FIX sequence number resynchronisation; no order state is affected
- Unplanned failover: the outage window is bounded by the etcd lease TTL; first snapshot after reconnect is accurate because the standby's `DepthCache` was current at the moment of promotion
- Chronicle Queue for BookChanged events requires no fsync because event data is derived; page-cache durability is sufficient

**Chronicle Queue fsync mode:** Chronicle Queue supports optional `fsync` on every append (`chronicle.queue.fsync=true`); this is a general Chronicle Queue capability available for configuration but is not enabled by default. The system's configured durability policy is OS page-cache only — no explicit fsync is performed. To enable fsync, set `chronicle.queue.fsync=true` in the persistence config; this is not the default and will increase write latency. Hardware RAID with battery-backed write cache is the recommended durability mechanism for Topology B/C.

### 3.12 Session Layer Recovery and Rolling Update

The session layer does not use a warm standby. FIX client connections are inbound and cannot be pre-accepted by a standby process; clients always experience a TCP disconnect on restart regardless. The session layer's HA strategy is therefore fast, complete restart with event-log catch-up to eliminate fill gaps.

#### Crash Recovery

```mermaid
sequenceDiagram
    participant SL as Session Layer
    participant ML as Matching Layer
    participant FC as FIX Clients

    Note over SL: CRASHED
    Note over ML: continues matching<br/>writes fills to durable event log
    Note over FC: detect TCP disconnect<br/>wait / retry Logon
    Note over SL: [process restarts]<br/>if reference-price store configured: load persisted reference prices into LastTradePriceCache<br/>replay OrderContextStore Chronicle Queue log<br/>load QFJ file session state (sequence numbers)<br/>read event log from watermark position<br/>→ process missed fills into QFJ message store (overrides persisted reference prices for instruments with fills)<br/>advance watermark to current event log tail
    Note over SL: signal ready, open Logon port
    FC->>SL: clients reconnect
    Note over SL,ML: FIX ResendRequest / SequenceReset exchange<br/>missed fills replayed from QFJ message store
```

Notes:
- The matching layer continues processing during the entire outage window; resting orders, stop triggers, and fills are unaffected
- All fills that occurred during the outage are captured in the durable event log; event log catch-up ensures none are silently lost
- Clients receive missed fills via standard `ResendRequest` once they reconnect; no special client logic is required
- **ADR 045 (T-0278): catch-up and live delivery are one path.** The session poller reads the event journal from its kept positions: from *rebuild-from* it re-applies events to the order contexts without sending, up to *reported* (written after each routed event to a memory-mapped file); after that it reports as usual. Before rebuild-from moves, the rebuild records each changed order's fill state in the context log as of reported (T-0389), since the log keeps none as it changes. `EventLogCatchUpReader` is now that rebuild and the watermark below is retired; the notes below describe the pre-ADR-045 catch-up.
- **Topology B:** event log catch-up reads the matching layer's Chronicle Queue files directly via a local `ChronicleQueueTailer` (same filesystem)
- **Topology C:** event log catch-up connects to the `EventLogRelayServer` hosted by the matching layer process via point-to-point TCP (`market.persistence.event-log-relay.host:port`); the relay streams `MatchingEvent` entries from the session layer's watermark position; relay unavailability keeps `RecoveryHealthIndicator` PENDING and the Logon gate closed. See Feature 009 Rule P-18.
- **CoD=false (cancel-on-disconnect disabled):** for sessions where `cancel-on-disconnect=false`, no `CancelAll` is sent on session layer crash. Resting orders remain on the book throughout the outage; fills may occur against them while the session is unavailable. On reconnect, the client's `ResendRequest` / `SequenceReset` exchange delivers all missed fill `ExecutionReport`s. The client is responsible for reconciling its internal order state against the replayed reports. No change to the recovery sequence described above — the difference is only that no orders are cancelled.
- **As implemented (T-0237): the exchange model, in Artio terms.** The diagram's "QFJ file session state" and "QFJ message store" are the order-entry Artio engine's state and its Aeron Archive (`OrderEntrySessionStore`). They are kept across restarts in `market.persistence.session-path`; without it they are working files, kept for the process's life. Sequence numbers are kept across logons within a trading day. A report produced while its participant is logged off (whether the session layer is running or not) is sent to the participant's session held offline (`OfflineSessions`), and its `ResendRequest` fetches it at the next logon. A Logon that resets, or starts at 1, starts afresh and gives the missed reports up. At each end of day (the `EOD_CUT` marker; since T-0523, ADR 061, a shard's `DAY_CLOSED` record with outcome closed, once for the last date it closed) every session starts again at 1, and the archive is pruned to the new day. See Feature 014 Rule 1, "Sequence numbers and missed reports".

#### Rolling Update — Quiescence-Gated Planned Shutdown

```mermaid
sequenceDiagram
    participant SL as Session Layer
    participant ML as Matching Layer
    participant FC as FIX Clients

    Note over SL: operator signals update intent<br/>enter quiescence-waiting mode<br/>stop accepting new Logon requests<br/>QuiescenceMonitor: watch command rate,<br/>  active RFQ count, outbound queue depth
    Note over SL: (quiescence conditions met for min-quiet-seconds)<br/>OR max-wait-seconds exceeded (ALERT or FORCE action)
    SL->>FC: send FIX Logout
    Note over SL: wait for all connections to close<br/>record current event log position as new watermark<br/>shut down cleanly
    Note over SL: [update deployed, process restarts]<br/>rebuild OrderContextStore from Chronicle Queue log<br/>load QFJ session state<br/>read event log from watermark (minimal catch-up)<br/>signal ready, open Logon port
    FC->>SL: clients reconnect
    Note over SL,ML: FIX ResendRequest / SequenceReset
```

Notes:
- Recording the watermark at graceful shutdown bounds catch-up on restart to only the events produced during the brief shutdown-to-restart window
- The `QuiescenceMonitor` reports which condition is blocking (command rate / RFQ count / queue depth) as metrics and structured log entries; operators can diagnose delays without inspecting internals
- `timeout-action = ALERT`: system continues waiting indefinitely after `max-wait-seconds`; operator must intervene (reschedule or force)
- `timeout-action = FORCE`: system proceeds with graceful logout after `max-wait-seconds` regardless of activity; suitable for markets with maintenance windows where a predictable outcome is required

> Requirements: session layer HA/rolling update → [../features/014-session-ha/requirements.md](../features/014-session-ha/requirements.md).

### 3.13 Audit Layer Recovery (Topology B/C)

The audit layer requires no warm standby, no lease, and no quiescence gating. The matching-layer event log (Chronicle Queue) durably buffers all events during any audit process downtime. The audit layer's HA design is entirely watermark-based catch-up.

**Normal operation:** `AuditEventConsumer` tails the Chronicle Queue event log via one independent tailer per matching shard, completely isolated from the matching layer's own read path. It writes fill records to `TradeRecordWriter` and advances its per-shard `AuditEventLogWatermark` after each committed record.

**Crash or planned restart:**
```mermaid
sequenceDiagram
    participant AL as Audit Layer
    participant ML as Matching Layer
    participant EL as Event Log

    Note over AL: STOPPED
    Note over ML: continues matching
    Note over EL: fills accumulate
    Note over AL: [restart]<br/>read per-shard watermarks
    AL->>EL: resume tailing from watermark position
    Note over AL: catch up: write all fill records since watermark<br/>advance watermark to current tail<br/>enter live-tail mode
```

**Planned update:** stop the process; deploy; restart; catch up from watermark. No coordination required with any other layer. The event log retention period (`market.persistence.audit-log-retention-days`) bounds the maximum restorable catch-up window; if the watermark falls before the earliest retained segment, an alert is emitted and the audit layer resumes from the earliest available position, logging the gap.

**Multi-shard:** one tailer and one watermark entry per shard; all shards processed by the same `AuditEventConsumer` instance.

> Requirements: audit layer HA → [../features/015-audit-ha/requirements.md](../features/015-audit-ha/requirements.md).

---

### 3.14 Graceful Shutdown Drain Order

Graceful shutdown (operator `SIGTERM`, Spring `ApplicationContext.close()`, or planned update) follows a strict drain sequence to ensure no in-flight commands or events are lost and all downstream consumers reach a consistent state before the process exits.

```mermaid
sequenceDiagram
    participant Op as Operator
    participant SL as Session Layer
    participant GTD as GTD Expiry Monitor
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant MD as Market Data Consumer
    participant IO as MD I/O Writers
    participant AU as Audit Consumer
    participant MFA as MD FIX admin-writer
    participant SS as Snapshot Scheduler
    participant LOG as Async Log Appender

    Op->>SL: SIGTERM / shutdown signal
    Note over SL: 1. Close FIX acceptor port (no new Logons)
    SL->>SL: Send FIX Logout to all sessions<br/>trigger cancel-on-disconnect for each session
    Note over GTD: 2. Stop GTD Expiry Monitor<br/>(no new Cancel commands injected)
    Note over GTD: 2a. Stop RFQ timer thread (QuoteWindowManager + PerQuoteExpiryMonitor)<br/>— concurrent with GTD monitor stop at step 2<br/>both feed their respective MPSC queues<br/>stop before their respective MPSC consumers are drained
    Note over SL: 3. Wait for all session threads to finish<br/>encoding their final commands<br/>(MPSC inbound queue drained)
    SL->>SEQ: MPSC queue fully drained
    Note over SEQ: 4. Sequencer drains and flushes Chronicle Queue log<br/>(Topology B/C); waits up to market.sequencer.drain-timeout-ms<br/>for in-flight MPSC entries to be appended<br/>signals matching layer
    Note over ML: 5. Matching threads process all remaining<br/>sequenced commands to exhaustion<br/>Enqueue final BookChanged and audit events
    Note over ML: 6. Wait for all outbound SPSC queues to drain<br/>(all ExecutionReports delivered to session threads)
    Note over SL: 6a. ReferencePriceStore.persist(lastTradePriceCache)<br/>(writes current reference prices to durable storage,<br/>runs after all fills processed — cache is fully up to date)
    ML->>MD: off-path queue fully drained
    ML->>AU: off-path queue fully drained
    Note over MD: 7. Market Data Consumer drains BookChanged queue<br/>flushes DepthCache, runs F-038 MdFixEventDispatcher to drain any remaining<br/>InitialSnapshotRequest synthetic events, closes Chronicle Queue tailer
    Note over IO: 7a. MD I/O Writers drain their per-writer<br/>FrameSlot SPSC queues (F-038) and the F-026<br/>pending-slot queues; final 35=W / 35=X writes flushed
    Note over AU: 8. Audit Consumer drains audit event queue<br/>writes remaining fill records<br/>advances and persists AuditEventLogWatermark
    Note over MFA: 8a. MD FIX admin-writer (T19) drains its MPSC<br/>AdminEventQueue — waits up to<br/>market.md-fix.admin-writer.drain-timeout-millis<br/>(default 2000 ms) for queued MD-PLUGIN-DEGRADED events<br/>to publish via AdminBroadcastChannel.publish(), then exits
    Note over SS: 9. SnapshotScheduler: cancel @Scheduled trigger (no new snapshots enqueued)<br/>Call SnapshotScheduler.awaitCurrentSnapshot() — blocks until any in-progress snapshot completes<br/>Final snapshot — matching thread serializes into pre-allocated buffers<br/>Background I/O thread flushes to disk (waited synchronously at shutdown)<br/>log-trim candidate emitted after flush completes
    Note over LOG: 10. Async Log Appender drains internal ring buffer<br/>flushes all pending structured log entries
    Note over Op: Process exits cleanly
```

**Key ordering rules:**

- The GTD Expiry Monitor must stop before session threads finish, so no new Cancel commands are injected after the MPSC queue is declared drained.
- The **RFQ timer thread** (`QuoteWindowManager` / `PerQuoteExpiryMonitor`) must stop before the RFQ `MpscArrayQueue` is declared drained. The shutdown sequence for the RFQ engine is: (a) stop the timer thread (no further `WINDOW_EXPIRED` or `QUOTE_EXPIRED` synthetic commands published); (b) allow the `RfqCommandConsumer` loop to drain remaining commands already in the queue; (c) shut down the `RfqEngine`. Stopping the timer thread last would allow new synthetic commands to be injected after the consumer has exited, causing them to be silently dropped.
- Matching threads must fully drain before the Market Data Consumer and Audit Consumer are stopped; off-path queues may still contain events at the point matching threads signal done.
- When Feature 038 (FIX MD plugins) is enabled, the **MD I/O Writers must drain after the Market Data Consumer** because the Consumer runs `MdFixEventDispatcher` and may produce final `FrameSlot` entries during step 7 (e.g., draining late synthetic `InitialSnapshotRequest` events). Step 7a explicitly waits for those frame queues to drain so no `35=W` / `35=X` is lost mid-shutdown.
- The **MD FIX admin-writer (T19) must stop after the Audit Consumer** (step 8a after step 8): a plugin throwing during the matching-pipeline drain could emit one or more `MD-PLUGIN-DEGRADED` events that need to reach `AdminBroadcastChannel` before the process exits. The admin-writer waits up to `market.md-fix.admin-writer.drain-timeout-millis` (default 2 s) for queue emptiness before terminating. Events still in the queue after the timeout are dropped — an unusual condition that itself produces a structured shutdown log entry.
- Before the final snapshot, `SnapshotScheduler` must have its `@Scheduled` trigger cancelled and any in-progress snapshot awaited via `awaitCurrentSnapshot()`. Without this, Spring's executor shutdown races with the final snapshot: a scheduled snapshot started just before the trigger is cancelled may still be writing to the I/O thread when step 9 begins, causing the final snapshot to overwrite a partially flushed file or the background I/O thread to see concurrent writes. The canonical sequence is: (a) cancel the scheduled trigger, (b) call `awaitCurrentSnapshot()`, (c) invoke the final manual snapshot write.
- The final snapshot runs after matching threads have drained: the matching thread serializes into pre-allocated buffers (< 10 µs), then the background I/O thread is waited upon synchronously (unlike normal operation, the shutdown sequence blocks until flush completes to guarantee a clean checkpoint).
- The Async Log Appender drains last — structured log entries from every prior step (including the watermark advance) are flushed before exit.

**Topology A (single process):** all layers share one JVM; in-process queues (no Chronicle Queue); the same drain sequence applies but steps 4 and 9 are no-ops (no sequencer thread; snapshot optional).

**Topology B/C (multi-process):** each process shuts down independently. The matching layer process follows steps 4–9; session and audit processes follow their respective subset. Chronicle Queue persistence means the audit consumer can always catch up after a restart even if it exits before fully draining (watermark-based recovery — see §3.13).

---

### 3.14a Process Pause and Loss of the Media Driver

A venue process reaches its FIX engine and its relay channels through Aeron clients, each of which watches a media driver. A client gives the driver up when the driver's keepalive is older than the client's **driver timeout**, or when the client's own conductor was not serviced in time. Two things cause that in practice:

- **The process, or its host, was paused** for longer than the timeout: a suspended or live-migrated VM, a frozen container, a debugger, a very long safepoint. With an embedded driver, driver and clients are paused together, and on resume it is a race whether the driver refreshes its keepalive before a client looks at it.
- **The media driver died or was shut down** (an external driver in particular).

A client that gives up terminates and releases its memory-mapped buffers. Threads still using it (Artio's framer, a relay poll loop) would then read unmapped memory and the JVM would die by segmentation fault, with nothing in the venue's log. The venue prevents this:

| Step | What happens |
|------|--------------|
| 1 | The fatal Aeron error reaches the venue's handler on the client's own conductor thread, before the client releases anything. |
| 2 | The venue logs at ERROR which client terminated and why, and starts its normal shutdown with exit status **70**. |
| 3 | The conductor thread is held, so the client's buffers stay mapped while the shutdown runs. |
| 4 | The shutdown runs as in §3.14, with one difference: Artio engines and libraries are **not** closed gracefully. A graceful close has to log the libraries out through the dead client and would retry without end. They are left as they are and the process exits. |
| 5 | If the shutdown has not finished within its time limit the JVM is halted, still with status 70. |

Consequences for the rest of the system:

- FIX sessions on that process are dropped without a Logout: there is no transport left to send one. Counterparties see a disconnect and resend from their own sequence state on reconnect.
- The exit status 70 is what the orchestrator's agent records for the role process (`SupervisedProcess.lastExitCode`); it distinguishes this exit from a crash (134 for a JVM abort) and from a clean stop (0).
- Durable state is unaffected: command and event logs are written before effects are published, and recovery is the normal crash recovery of §3.7.

Settings (`market.artio.*`):

| Key | Default | Meaning |
|-----|---------|---------|
| `driver-timeout-seconds` | `60` | Driver timeout of every Aeron client the venue creates (Artio engines and libraries; relay clients unless `market.market-data.relay-channel.aeron.driver-timeout-ms` is set). Aeron's own default is 10 s, which a routine stall can exceed. 60 s matches `client-liveness-timeout-seconds`, the media driver's view of its clients: with an embedded driver the two are paused together, so there is no reason for one side to give up sooner than the other. |
| `termination-shutdown-timeout-seconds` | `20` | How long the shutdown of step 2 may take before the JVM is halted. |
| `client-liveness-timeout-seconds` | `60` | (existing) How long the embedded media driver waits for a client's keepalive. |

A pause longer than the driver timeout still ends the process: after such a pause the venue has missed heartbeats, timers and possibly a failover, and restarting through recovery is the safe course. What changed with T-0225 is that the end is orderly and explained.

### 3.15 IOC and FOK Order Entry

IOC (Immediate-or-Cancel) and FOK (Fill-or-Kill) orders are resolved entirely within a single matching call. No resting order is placed on the book.

#### IOC — Partial Fill Path

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer

    FC->>SL: NewOrderSingle (TIF=IOC)
    Note over SL: pre-trade checks<br/>assign orderId<br/>encode command (IOC flag)
    SL->>SEQ: enqueue to MPSC
    Note over SEQ: assign seq# N<br/>append to log
    Note over ML: dequeue (seq# N)<br/>MatchingEngine: sweep all available levels<br/>fill matched qty → emit Fill events<br/>cancel remaining qty → emit Cancelled event
    ML->>SL: SPSC (ExecType=New)
    ML->>SL: SPSC (ExecType=PartialFill × N)
    ML->>SL: SPSC (ExecType=Cancelled, leavesQty=0)
    SL->>FC: ExecutionReport sequence
```

**REJECT_IF_EMPTY path:** if no liquidity exists when the IOC arrives and `market.matching.market-order-no-liquidity = REJECT_IF_EMPTY`, the matching layer emits a single `ExecType=Rejected` with no preceding `ExecType=New`.

**Zero-fill cancellation:** if the IOC arrives with some liquidity that is consumed by a higher-priority resting order between pre-trade validation and matching (i.e., the book is empty by the time the command is processed), the matching layer emits `ExecType=New` followed by `ExecType=Cancelled` with `leavesQty = OrderQty` and `CumQty = 0`.

#### FOK — Full Fill vs. No Fill

```mermaid
sequenceDiagram
    participant FC as FIX Client
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer

    FC->>SL: NewOrderSingle (TIF=FOK)
    SL->>SEQ: enqueue to MPSC
    Note over SEQ: assign seq# N<br/>append to log
    Note over ML: dequeue (seq# N)<br/>MatchingEngine: dry-run — can full OrderQty be filled?
    alt Full fill possible
        Note over ML: execute sweep<br/>emit ExecType=New then Fill events
        ML->>SL: SPSC (ExecType=New → Fill × N, leavesQty=0)
        SL->>FC: Filled ExecutionReports
    else Full fill not possible
        Note over ML: do not execute<br/>emit ExecType=Cancelled (leavesQty=OrderQty, CumQty=0)
        ML->>SL: SPSC (ExecType=Cancelled)
        SL->>FC: ExecutionReport (Cancelled)
    end
```

**Cancel/replace for IOC/FOK:** by the time an `OrderCancelReplaceRequest` reaches the session layer, the IOC/FOK order has already been resolved and is in a terminal state. The session layer returns `OrderCancelReject (CxlRejReason=0, TooLate)` without forwarding a command to the matching layer.

---

### 3.16 GTD Order Expiry

A GTD (Good Till Date) order carries an absolute expiry time (`ExpireDate` / `ExpireTime`). The `GtdExpiryMonitor` thread sleeps until the next expiry and synthesises a Cancel command.

#### Topology A — Single Process

```mermaid
sequenceDiagram
    participant GTD as GTD Expiry Monitor
    participant ML as Matching Layer
    participant SL as Session Layer

    Note over GTD: wakes at expiry time<br/>encode Cancel(orderId, sessionId)
    GTD->>ML: enqueue to MPSC (no separate sequencer in Topology A)
    Note over ML: OrderManager: remove order from book<br/>emit ExecType=Cancelled event
    ML->>SL: SPSC (ExecType=Cancelled)
    SL->>SL: deliver ExecutionReport to client (if still connected)
```

#### Topology B/C — Multi-Process

In Topology B/C the `GtdExpiryMonitor` runs inside the session layer process. The Cancel command must pass through the sequencer to be durably logged and applied by the matching layer in arrival order.

```mermaid
sequenceDiagram
    participant GTD as GTD Expiry Monitor (session process)
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant SL as Session Layer (same process as GTD)

    Note over GTD: wakes at expiry time<br/>encode Cancel(orderId, sessionId)
    GTD->>SEQ: enqueue to MPSC (same path as any FIX client cancel)
    Note over SEQ: assign seq# N<br/>append to Chronicle Queue log
    Note over ML: dequeue (seq# N)<br/>OrderManager: remove order<br/>emit ExecType=Cancelled event
    ML->>SL: SPSC (outbound queue for originating session)
    SL->>SL: deliver ExecutionReport to client (if still connected)
```

Notes:
- **What the participant is told (T-0230).** The matching layer confirms the monitor's cancel with an ordinary `Cancelled` event. The session layer knows which cancels the monitor sent and reports that confirmation as `ExecType=C (Expired)`, `OrdStatus=C`.
- **Clock.** The monitor expires an order when the venue clock (`VenueClock`, T-0218) reaches its expiry, and re-reads the clock at least every 250 ms so that a moved clock takes effect.
- The GTD monitor uses the same MPSC inbound queue as FIX client session threads; no special priority or dedicated channel.
- If the client has disconnected by the time the expiry fires, the `ExecutionReport` is routed to the audit queue only (same behaviour as cancel-on-disconnect).
- On session layer restart (Topology B/C crash recovery): the recovery hook registers the recovered good-till-date orders with the `GtdExpiryMonitor` after event-log catch-up; orders whose `expireAt` has already passed are expired at once, and the acceptor refuses logons until those expiries are confirmed (F-009 Rule P-20, T-0236).
- **At the market close (T-0236).** When an instrument becomes `CLOSED`, and in the end-of-day reset, the `TradingScheduler` has the monitor expire that instrument's orders due before its next open (F-004 Rule TIF-2). Orders due later stay in the book overnight.
- **Allocation-free Cancel construction:** `GtdExpiryMonitor` constructs the synthetic Cancel command by writing into a pre-allocated `DirectBuffer` using the SBE flyweight encoder — the same buffer reused on every expiry fire. No heap allocation occurs on the expiry thread. The MPSC `offer()` passes the buffer reference to the sequencer thread (Topology B/C) or matching thread (Topology A), which reads and processes it before the GTD monitor reuses the buffer on the next expiry cycle. Because the GTD monitor is single-threaded and wakes only when the next expiry has passed (not on a tight loop), the buffer is never in concurrent use.

---

### 3.17 RFQ End-to-End Flow

The RFQ engine runs on a dedicated FIX 4.4 port with its own sequencer log, independent of the order-entry port and matching sequencer.

#### Phase 1 — Quote Collection

```mermaid
sequenceDiagram
    participant REQ as Requester (FIX 4.4)
    participant SL as Session Layer (RFQ port)
    participant RFQSEQ as RFQ Sequencer
    participant RFQE as RFQ Engine
    participant D1 as Dealer 1 (FIX 4.4)
    participant D2 as Dealer 2 (FIX 4.4)

    REQ->>SL: QuoteRequest (35=R)
    Note over SL: pre-trade checks (RF-1..RF-6)<br/>encode RfqCommand(NEW_RFQ)<br/>add rfqId to ActiveRfqSet
    SL->>RFQSEQ: enqueue RfqCommand
    Note over RFQSEQ: assign seq#<br/>append to RFQ log
    Note over RFQE: create RfqSession<br/>start window timer<br/>select invited dealers
    RFQE->>D1: QuoteStatusReport (35=AI, QuoteStatus=10 Pending — invited, Text=Invitation to quote)
    RFQE->>D2: QuoteStatusReport (35=AI, QuoteStatus=10 Pending — invited, Text=Invitation to quote)
    D1->>SL: Quote (35=S, QuoteType=1 Tradeable)
    SL->>RFQSEQ: enqueue RfqCommand(SUBMIT_QUOTE)
    Note over RFQE: validate, store quote in RfqSession
    RFQE->>D1: QuoteStatusReport (35=AI, QuoteStatus=0 Accepted)
    D2->>SL: Quote (35=S, QuoteType=1 Tradeable)
    SL->>RFQSEQ: enqueue RfqCommand(SUBMIT_QUOTE)
    RFQE->>D2: QuoteStatusReport (35=AI, QuoteStatus=0 Accepted)
```

#### Phase 2 — Selection and Execution

```mermaid
sequenceDiagram
    participant REQ as Requester (FIX 4.4)
    participant SL as Session Layer (RFQ port)
    participant RFQSEQ as RFQ Sequencer
    participant RFQE as RFQ Engine
    participant ML as Matching Layer
    participant D1 as Dealer 1 (winning)
    participant D2 as Dealer 2 (non-selected)

    Note over RFQE: window closes (timer or condition)<br/>rank quotes by selection strategy
    RFQE->>REQ: QuoteStatusReport (35=AI, QUOTES_PRESENTED)
    REQ->>SL: QuoteResponse (35=AJ, QuoteRespType=1 Hit/Lift)
    SL->>RFQSEQ: enqueue RfqCommand(HIT_LIFT)
    Note over RFQE: identify winning dealer<br/>encode MatchingCommand pair (requester + dealer)
    RFQE->>ML: MatchingCommand (cross trade)
    Note over ML: match requester order vs. winning dealer<br/>emit ExecType=Fill events for both sides
    ML->>SL: SPSC → ExecutionReport to REQ session
    ML->>SL: SPSC → ExecutionReport to D1 session
    RFQE->>D2: QuoteResponse (35=AJ, QuoteRespType=5 DoneAway)
    Note over RFQE: RfqSession → EXECUTED<br/>remove rfqId from ActiveRfqSet
    SL->>REQ: ExecutionReport (ExecType=Fill)
    SL->>D1: ExecutionReport (ExecType=Fill)
```

Notes:
- The RFQ session layer threads (FIX 4.4 port) and order-entry session threads (FIX 4.4 port) are independent; the only shared resource is the matching layer's MPSC inbound queue, to which the RFQ engine submits the final cross-trade command.
- Dealer PASS (`Quote` with `QuoteStatus=11`), requester PASS (`QuoteResponse` with `QuoteRespType=6`), and requester cancel (`QuoteCancel`, `35=Z`) follow the same `RFQSEQ → RFQE` path; the RFQ engine emits appropriate `QuoteStatusReport` notifications to remaining parties.
- `QuoteCancel (35=Z)` from the requester also removes the `rfqId` from the session layer's `ActiveRfqSet`, preventing further quotes from being routed to that RFQ session (RF-6).
- Anonymization strategy (`FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE`) controls whether dealer identity is included in `QUOTES_PRESENTED` and `DONE_AWAY` notifications.

### 3.18 Reference Price Cold Start

On matching layer cold start, the `ReferencePriceStore` loads last-known trade prices from its durable file (`market.persistence.reference-price-store-path`) before accepting any commands. If the file is absent or corrupt, all reference prices default to 0 (disabled); the collar check (Rule R9) uses 0 as a reference, which causes all collar checks to be vacuously satisfied until the first trade occurs and establishes a real reference price. Operators should treat 'reference price = 0' in metrics as a signal that the collar is not yet active for that instrument.

### 3.19 OrderContextStore Two-Phase Rebuild

On session layer restart (Topology B/C), `OrderContextStore` rebuilds in two phases: Phase 1 — load the last compaction snapshot from disk into the in-memory map, restoring all TERMINAL-state `OrderContext` entries needed for `ClOrdID` D-1 dedup; Phase 2 — replay the OrderContext log from the snapshot position to the current tail, applying all non-snapshotted entries. The rebuild is complete when the log tail is reached. Only after both phases are complete does the session layer signal `RECOVERED` and begin accepting inbound FIX connections. The log also carries each order's pending cancel or cancel/replace request and its end (T-0378), so an answer matching made before the restart and the session layer routes after it is reported as it would have been without one (ADR 045).

**SC-13 ClOrdID deduplication:** the session layer maintains a per-session ClOrdID dedup window sized by `market.session.clordid-dedup-window-size` (default 10,000 entries) and `market.session.clordid-dedup-window-hours` (default 24 hours); both limits are applied and the stricter of the two governs eviction. Duplicate detection is performed in the FIX session thread before the command is submitted to the sequencer.

**Cross-restart guarantee:** the dedup window survives session layer restarts. TERMINAL-state `OrderContext` entries (including their `ClOrdID`) are persisted in the `OrderContextStore` compaction snapshot and replayed during the §3.19 two-phase rebuild. A reconnecting client cannot reuse a `ClOrdID` that was active within the dedup window during a previous session — the rebuilt `ClOrdIdRegistry` will detect and reject it with `OrdRejReason=1 (Unknown order)` (duplicate). In Topology A (no persistence), the dedup window is in-memory only and does not survive process restart. See Feature 005 Rule SC-13 for the complete dedup specification.

### 3.20 Drop-Copy Delivery Flow (Port C)

Port C (`market.drop-copy.port`) is a separate FIX acceptor producing `TradeCaptureReport (35=AE)` for all fills.

The drop-copy path is off the critical path: fills are written to the event log by the matching thread; the audit consumer tails the log asynchronously.

The `DropCopySession` receives `MatchingEvent` notifications from `AuditConsumer` and translates each fill to a `TradeCaptureReport`.

```mermaid
sequenceDiagram
    participant MT as Matching Thread
    participant EL as Event Log (Chronicle Queue)
    participant AC as AuditConsumer
    participant DC as DropCopySession
    participant FC as FIX Drop-Copy Client (Port C)

    MT->>EL: append MatchingEvent (fill)
    AC->>EL: tail event log (async, off critical path)
    EL-->>AC: MatchingEvent (fill)
    AC->>DC: notify MatchingEvent
    DC->>DC: translate fill to TradeCaptureReport (35=AE)
    DC->>FC: send TradeCaptureReport (35=AE) on Port C
```

---

## 4. Threading Model

```mermaid
graph TD
    subgraph sessionOrderEntry["Thread pool: Session (order-entry)"]
        soe["One thread per FIX session\nValidates FIX, runs pre-trade checks, encodes command, enqueues\nAlso drains per-session outbound queue to send FIX responses"]
    end

    subgraph sequencerThread["Thread: Sequencer (single, per matching shard)"]
        seq["Drains inbound MPSC queue from session threads\nAssigns monotonic sequence number, appends SequencedCommand to Chronicle Queue log\nNot created in Topology A (embedded counter, no separate thread)"]
    end

    subgraph matchingPool["Thread pool: Matching (fixed size, configurable)"]
        match["Each thread owns a set of instruments (instrumentId % poolSize)\nTails SequencerLogTransport → MdSbeInstrumentRouter → InstrumentProcessor → OrderManager → MatchingEngine → enqueues events\nNo locking on any instrument state"]
    end

    subgraph sessionMarketData["Thread pool: Session (market-data)"]
        smd["Separate from order-entry threads\nHandles MarketDataRequest and sends snapshots"]
    end

    subgraph mdConsumer["Thread: Market Data Consumer (single)"]
        mdc["In Topology B/C: tails Chronicle Queue BookChanged log (Topology B) or Aeron stream (Topology C) via BookChangedLogTransport\nIn Topology A: drains in-memory off-critical-path queue\nUpdates DepthCache, triggers SnapshotPublisher if lease is held\nAlso routes events to MdFixEventDispatcher (Feature 038) which body-encodes per loaded FIX MD plugin and offers FrameSlots onto per-IoThread SPSC frame queues for per-session framing"]
    end

    subgraph mdIoThread["Thread pool: FIX MD I/O writers (per-MD-session, F-026 + F-038)"]
        mdio["One thread per outbound MD subscriber (existing F-026 IoThread pool)\nIn F-026 baseline: drains per-session pending-slot queue, performs per-session FIX framing + MDReqID substitution, writes to MD session socket\nWith F-038 enabled: also drains per-writer JCTools SpscArrayQueue&lt;FrameSlot&gt; populated by MdFixEventDispatcher, calls plugin.frameForSession via SafePluginProxy, on drop-on-overflow increments md.fix.plugin.missed-frames.total and logs rate-limited WARN. After initial 35=W framing write completes, transitions the SubscriberSnapshot.stateHolder.state from PENDING_SNAPSHOT to ACTIVE so subsequent incremental events fan out to that session"]
    end

    subgraph mdFixAdminWriter["Thread: MD FIX admin-event writer (single, conditional)"]
        mdfaw["Drains the MPSC ManyToOneConcurrentArrayQueue&lt;AdminEvent&gt; populated by SafePluginProxy instances on plugin exceptions\nCalls AdminBroadcastChannel.publish() synchronously off the matching dispatch thread (so a slow admin pipeline cannot block matching)\nReturns drained AdminEvent records to their owning proxy's pre-allocated pool\nNot created if F-038 (FIX MD plugins) is disabled"]
    end

    subgraph auditConsumer["Thread: Audit Consumer (single)"]
        ac["In Topology B/C: tails Chronicle Queue event log per shard from last watermark position\nIn Topology A: drains in-memory off-critical-path queue\nWrites trade records, bridges to async logger, advances AuditEventLogWatermark after each commit"]
    end

    subgraph snapshotIo["Thread: Snapshot I/O (background)"]
        ss["Polls volatile snapshotReady flag\nWhen set: writes pre-serialized UnsafeBuffers to disk\nAppends CRC32 trailer, renames temp → live snapshot file\nNotifies log-trimming job after all instruments flushed\nNot created in Topology A"]
    end

    subgraph metricsReporter["Thread: Metrics Reporter (periodic background)"]
        mr["Wakes at configured reporting interval\nReads off-heap counter slots from all layers (volatile-safe reads)\nComputes rates, sliding-window latency min/max/mean\nUpdates metrics registry (Prometheus + StatsD)\nNot created if metrics disabled"]
    end

    subgraph asyncLogAppender["Thread: Async Log Appender (internal to logging library)"]
        ala["Drains internal ring buffer\nPerforms the actual I/O, calling thread never blocks"]
    end

    subgraph gtdExpiryMonitor["Thread: GTD Expiry Monitor (low-priority background)"]
        gtd["Sleeps until next expiry time\nEncodes and enqueues Cancel commands for expired GTD orders\nNot created if no GTD orders are accepted"]
    end

    subgraph rfqConsumer["Thread: RFQ Command Consumer (single)"]
        rfqc["Drains RfqCommand MPSC queue from session threads\nDispatches to RfqProcessor by rfqId\nSingle-threaded access to all RfqProcessor instances\nNot created if market.rfq.enabled=false"]
    end

    subgraph rfqTimer["Thread: RFQ Timer (single)"]
        rfqt["Shared by QuoteWindowManager and PerQuoteExpiryMonitor\nFires window-close and per-quote expiry signals\nSignals delivered via dedicated queue to RFQ Command Consumer thread\nNot created if market.rfq.enabled=false"]
    end

    soe -->|"MPSC"| seq
    soe -->|"MPSC"| rfqc
    seq -->|"SequencerLog"| match
    match -->|"SPSC"| soe
    match -->|"off-path queue"| mdc
    match -->|"off-path queue"| ac
    match -->|"volatile snapshotReady"| ss
    rfqc -->|"SPSC"| soe
```

**Feature 038 (FIX MD plugins) threading additions:** when F-038 is enabled, the Market Data Consumer thread additionally drives `MdFixEventDispatcher` (two-stage fan-out: body-encode once per loaded plugin on the matching dispatch thread, then per-`(plugin, session)` `FrameSlot` enqueue to the per-IoThread frame queue). The existing F-026 IoThread pool (one thread per active MD subscriber) gains a second queue to drain — the F-038 `SpscArrayQueue<FrameSlot>` — and transitions subscription state from `PENDING_SNAPSHOT` to `ACTIVE` after each session's initial `35=W` framing write. A single new background thread, `md-fix-admin-writer`, drains the MPSC admin-event queue produced by `SafePluginProxy` exception handlers so the matching dispatch thread never blocks on `AdminBroadcastChannel.publish()`. F-038's allocation-free invariants and queue ownership protocols are documented in detail in the tech-design layer at [`docs/tech-design/concurrency.md`](../../tech-design/concurrency.md) §4.9 / §4.10 / §5.4 / §10.8-10.10.

**Matching-thread idle strategy:** matching threads use `BusySpinIdleStrategy` in Topology B/C (dedicated cores, no OS scheduling interference) and `SleepingIdleStrategy` in Topology A (shared JVM, avoid CPU monopolisation). The idle strategy is selected automatically based on `market.topology`; it is not separately configurable. `BusySpinIdleStrategy` is mandatory in Topology B/C to avoid the 50–100 µs OS wakeup latency that would violate N-01 under burst load.

**Buffer ownership:** after the sequencer thread writes a `MatchingCommand` to the Chronicle Queue ring buffer and advances the sequence number, ownership of that buffer slot transfers to the matching thread. The session layer must not read from or write to a submitted `MatchingCommand` slot after sequence number publication.

**Agrona counter invariant:** each Agrona `AtomicCounter` used for sequence tracking or metrics must have exactly one writer thread. Multiple readers are safe, but concurrent writes from multiple threads corrupt the counter. This invariant is enforced by the single-threaded-per-instrument design: each `InstrumentProcessor` is the sole writer of all counters associated with its instrument.

**Thread count formula:** total thread count = 1 (sequencer) + N_shards (matching threads, one per shard, `market.matching.thread-count`; each shard's `InstrumentProcessor`s share its thread) + 1 (market data broadcaster) + 1 (RFQ timer) + 1 (audit writer) + M_sessions (FIX session threads, one per connected session) + 2 (Spring Boot management threads). No setting caps the number of instruments (T-0343); more matching threads than available CPU cores causes thread contention.

### 4.1 Queue Overflow / Backpressure Policies

Each in-memory queue has an explicit overflow policy. The `BookChanged` buffer pool policy is documented in §3.6; the remaining four queues are specified below.

| Queue | Type | Producer → Consumer | Overflow Policy |
|-------|------|---------------------|-----------------|
| Inbound command queue | `MpscArrayQueue` | Session threads → Sequencer (Topo B/C) or Matching (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled — internal queue full")` back to the client. The rejection is counted via `queue.inbound.overflow` metric. |
| Event journal (matching → session layer, ADR 045) | Chronicle event log where persistence is on; in-memory ring (`market.transport.event-journal-capacity`, default 65,536) in Topology A; the cluster's output stream | Matching thread → session poller (each reader at its own position) | **Never dropped, matching never waits on the session layer.** The Chronicle log and the cluster stream are bounded by disk, not by a reader. The in-memory journal's writer waits (parks) only when the slowest reader is a whole ring behind, counted as `matching.journal.writer.waits` (WARN first time, then every 1,024). The session poller's lag is `session.journal.lag.events` / `.lag.millis`, WARN past `market.session.journal.lag-alert` (5 s). |
| Session → client (Artio) | Artio library publication, then the engine's per-connection buffer | Session poller → FIX client | **Never dropped.** A send the library refuses (back-pressure, shared by all sessions) is retried until it goes through; a disconnected client's message goes to its session held offline (T-0237). A client that does not read its connection is disconnected **alone** by Artio's engine past `market.artio.engine.slow-consumer.max-buffer-bytes` (4 MiB, about 10,000 reports) or `.timeout` (30 s), counted as `session.slow-consumer.disconnects`; everything the engine accepted was numbered and archived, so the client recovers it by resend at its next logon. (Before ADR 045 this row was "per-session outbound queue: terminate + count", never built; the code dropped refused events, the #273 bug.) |
| Audit queue (Topology A) | `SpscArrayQueue` | Matching thread → Audit consumer | **Drop + increment counter**: audit is off-critical-path. If `offer()` returns `false`, the event is dropped and `queue.audit.overflow` is incremented. The audit consumer can recover dropped events from the matching-layer event log on next restart (watermark-based catch-up). |
| RFQ command queue | `MpscArrayQueue` | RFQ session threads → RFQ Sequencer (Topo B/C) or RFQ Engine (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `BusinessMessageReject (35=j)` with `BusinessRejectReason=4 (Application not available)` and `Text="RFQ queue full"` back to the client. The rejection is counted via `queue.rfq.overflow` metric. |
| BookChanged buffer pool | Pool (`SpscArrayQueue`) | Matching thread → Market Data Consumer | **Drop + WARN**: when the per-instrument `DirectBuffer` pool is exhausted (all pre-allocated buffers are in-flight and have not yet been released by the market-data consumer), the matching thread drops the `BookChanged` event and does not enqueue it. A rate-limited WARN is logged including the instrument ID and current pool utilization. `market.data.pool.exhaustion.count` is incremented. The `DepthCache` for the affected instrument becomes stale — it will not reflect order book changes that occurred during the dropped event — and remains stale until the next successful `BookChanged` delivery for that instrument. |

### 4.2 Per-Stage Latency Budget (Topology A, Loopback, Moderate Load)

NFR N-01 requires ≤ 1 ms order-to-execution-report round trip on loopback under moderate load in Topology A (single process). The following table breaks that budget into per-stage contributions. Values are estimated p99 on commodity hardware (modern x86, DDR4, loopback TCP or in-process queue); production measurements will vary.

| Stage | Transport | Estimated p99 contribution | Notes |
|-------|-----------|---------------------------|-------|
| FIX message parsing (QuickFIX/J) | — | 5–20 µs | QFJ `Message` allocation; GC risk on session thread |
| Pre-trade validation (`PreTradeValidator`) | — | 1–5 µs | Sequential rule chain; no I/O |
| `MatchingCommand` encoding (SBE flyweight) | — | < 1 µs | Allocation-free buffer write |
| Inbound MPSC enqueue (session → sequencer/matching) | In-process | < 1 µs | JCTools false-share-free |
| Sequencer sequence number assign + dequeue (Topology A: trivial counter) | In-process | < 1 µs | No Chronicle Queue in Topology A |
| MPSC dequeue on matching thread | In-process | < 1 µs | |
| `InstrumentProcessor` pre-trade guards | — | < 1 µs | |
| CLOB engine sweep (no match, single price level) | — | 1–5 µs | Cache-warm path; `SortedLongKeyMap` binary search |
| CLOB engine sweep (full match, 10 levels) | — | 5–20 µs | Multi-level traversal; stop trigger check |
| `MatchingEvent` SBE encode | — | < 1 µs | |
| Event journal append (matching, ADR 045) | In-memory ring | < 1 µs | Topology B/C: the Chronicle append counted in the delta below |
| Event journal read on the session poller | In-process | < 1–2 µs | |
| `ExecutionReport` construction + FIX send | — | 5–20 µs | QFJ `Message` allocation; TCP loopback write |
| **Total estimated p99 (Topology A, no match)** | | **~15–55 µs** | Well within N-01 budget |
| **Total estimated p99 (Topology A, 10-level sweep)** | | **~25–75 µs** | Still within N-01 budget |

**Topology B/C delta:** Chronicle Queue appends (sequencer + matching event log) each add 1–5 µs p99. IPC transport hops (shared-memory or socket loopback) add 2–10 µs each. Total Topology B estimated p99 ≈ 30–100 µs — still sub-1 ms under moderate load, though N-01 is not the target NFR for Topology B.

> **Benchmark methodology:** see [`docs/system-design/system/benchmark-spec.md`](benchmark-spec.md) for the JMH harness, order-type mix, hardware profile, GC configuration, and pass/fail criteria used to validate SC-10 (≥ 10,000 matched orders/second) and N-01 (p99 round-trip ≤ 1 ms). The latency budget breakdown in §4.2 above represents the end-to-end Topology A measurement scope defined in benchmark-spec.md §8.

### 4.3 JIT Monomorphic Dispatch — Deployment Invariant

The CLOB engine sweep (`ClobMatchingEngine.submit()`) is the innermost loop of the hot path and accounts for 1–20 µs of the per-stage latency budget (§4.2). The latency budget assumes JIT monomorphic dispatch on the `MatchingEngine.submit()` call site — a single concrete implementation on the classpath allows the JIT to devirtualise the call and inline the method body.

**Deployment invariant:** only one concrete `MatchingEngine` implementation (`ClobMatchingEngine`) may be present on the production classpath at a time. If two implementations are on the classpath simultaneously, the JVM will observe bimorphic or megamorphic dispatch at the `MatchingEngine.submit()` call site, which prevents inlining and adds 5–20 ns per call — accumulating to 5–20 µs across a 10-level sweep and potentially breaking the N-01 latency budget.

**How it is enforced:** `market-app` wires exactly one `MatchingEngine` bean, and the `ClobMatchingEngine` class is declared `final`. No other `MatchingEngine` implementation is included in any production Maven profile. This is a deployment constraint, not a runtime check — operators must not add alternative matching engine JARs to the production classpath. Development and test profiles may include stub implementations; they must not be included in production builds.

**Swapping the engine:** replacing `ClobMatchingEngine` with a different implementation (N-08) requires only a single wiring change in `market-app` and a classpath swap; no other module changes. Only one implementation must be present at a time.

**Transport call-site isolation (same principle, Transport interface):** the same monomorphic-dispatch invariant applies to the `Transport` interface. No more than one concrete `Transport` implementation (`InProcessTransport`, `SocketTransport`, or `SharedMemoryTransport`) may be loaded on the classpath of a given JVM in production. Loading multiple Transport implementations in a single JVM (e.g. via a test profile that bundles both `InProcessTransport` and `SocketTransport`) can cause the JIT to observe bimorphic dispatch at `Transport.offer()` call sites and suppress inlining of the encode/enqueue path. Benchmark runs must use a classpath that matches the production topology being validated — mixing transport implementations in a benchmark JVM invalidates N-01 measurements.

### 4.4 InProcessTransport Buffer Ownership Protocol

> **ADR 045:** matching events no longer travel by `InProcessTransport`; the transport carries commands only, and events go through the event journal (§4.1), whose slots the journal owns. The rules below apply to commands.

`InProcessTransport` (Topology A) passes a `DirectBuffer` reference between the session thread and the matching thread without serialization. The following ownership rules prevent data races:

1. **Pre-allocated per-thread buffers:** each session thread owns exactly one pre-allocated `DirectBuffer` per outbound command slot (sized at startup). The matching thread owns exactly one pre-allocated `DirectBuffer` per inbound event slot.
2. **Transfer-on-offer:** after the session thread calls `offer(buffer)` on the inbound `MpscArrayQueue`, the session thread must not read from or write to that `DirectBuffer` until the buffer is returned to it. The buffer is considered owned by the matching thread from the moment `offer()` returns `true`.
3. **No reuse before return:** the session thread must rotate to its next pre-allocated buffer slot before constructing the next command. Reusing the same `DirectBuffer` before the matching thread has consumed and released it produces undefined behaviour (the matching thread may observe a partially-overwritten command).
4. **Matching-thread release:** after the matching thread completes `submit()` processing of a command buffer, it signals the buffer's return by writing a release token to the corresponding `SpscArrayQueue` slot. The session thread may reclaim the slot only after observing this release.
5. **Topology B/C exemption:** in Topology B/C, commands are encoded into SBE frames before queuing; `DirectBuffer` references are not shared across threads or processes. These rules apply only to `InProcessTransport` in Topology A.

**Test-profile enforcement:** benchmark and integration tests that use `InProcessTransport` must respect the same ownership rules. Benchmark code that calls `submit()` directly (bypassing the buffer-ownership protocol) may produce correct results in isolation but does not represent production behaviour and cannot be used as evidence for N-01 pass/fail.

### 4.5 Unit-Test Seam (N-06)

NFR N-06 requires the matching engine, order book, and session layer to be independently unit-testable. The CLOB engine unit-test seam is:

- **Direct instantiation:** `ClobMatchingEngine` (and its `OrderBook`/`StopList` collaborators) is instantiated directly in tests — no QuickFIX/J, no `Transport`, no `Codec`, no Spring context, no Chronicle Queue.
- **Inputs:** tests submit pre-built `MatchingCommand` flyweights (pointing at a pre-allocated `UnsafeBuffer`) directly to `ClobMatchingEngine.submit()`.
- **Outputs:** tests assert on `MatchingEvent` flyweights written to a pre-allocated output buffer by the engine. No SPSC queues, no session-layer dispatch.
- **No I/O:** no disk, no network, no FIX parsing. The engine processes commands and emits events entirely in memory.
- **Module boundary:** `ClobMatchingEngine` lives in `market-matching`, which depends only on `market-api`. Unit tests in `market-matching` never import any class from `market-session`, `market-transport`, or `market-app`.

This seam is the same one used by property-based and fuzz tests targeting SC-3, SC-5, SC-6, and SC-8 (see `quality-requirements.md`). The `InProcessTransport` (Topology A) provides the corresponding session-layer integration seam when end-to-end tests are needed without a multi-process deployment.

---

### 4.6 Scheduled Tasks (ADR-040)

Timed work stays with the component that owns it. There is no central timer service, and time is not sequenced through the command log (ADR-040 records why, and what would re-open that).

| Mechanism | What it runs | Where |
|-----------|--------------|-------|
| `TradingScheduler` (one single-thread executor) | Per-instrument schedule boundaries on trading days: open, opening uncross, pre-close, closing uncross, post-close end, intraday auctions | `market-app`, profile `admin-active` |
| `GtdExpiryMonitor` (its own low-priority thread) | Good-till-date expiry at each order's time, and at its instrument's close | `market-session`, profile `session-active` |
| RFQ timers | Quote windows and per-quote expiry | `market-rfq` |
| Deadlines carried in commands | Auction uncross deadline and freeze windows, checked by the matching thread when a command arrives | `market-matching` |
| Spring `@Scheduled` polls | Continuous settlement scan, end-of-day check, once a real minute | `market-app`, profile `session-active` |
| `EndOfDayRun` (no timer of its own) | The end-of-day run: started by the instruments' `PHASE_CHANGE` to `CLOSED`, by the admin command `END_OF_DAY`, or at start-up. Since T-0523 (ADR 061) it sends one `CLOSE_DAY` to every matching shard, learns each shard's date from its `DAY_CLOSED` records, and runs the settlement catch-up; on a matching cluster in gateway 1 only | `market-app`, profile `session-active` |

**Rules every timed task follows:**

1. It acts by sending a command through the normal inbound path. It never touches a book, a store or a session from the timer thread. The matching layer applies a state transition only if its table allows it from the state the instrument is in; one it does not allow changes nothing and is answered with the state the instrument stays in (T-0244).
2. The command is idempotent, or carries what makes it so.
3. It is fired in the process that owns the state it needs. The good-till-date expiry at the close needs the session layer's orders, so the session layer does it, on the instrument's `PHASE_CHANGE` to `CLOSED`, which reaches it in every topology. The scheduler, which may run in another process, only sends the transition (T-0242).
4. A business timer waits in venue time (`VenueClock`) and takes clock adjustments into account. FIX session timers, leases, I/O timeouts and rate-limit windows stay on real time.
5. It consults the trading calendar if it is tied to a trading day (Feature 016 Rule PH-14).
6. It has a stated misfire policy (below).
7. It can be seen: `GET /actuator/info` lists, under `timedTasks`, each task of the process with when it next fires, when it last fired and what that firing did (`TimedTasks`).

**Misfire policies.** What a task does when the venue starts, or the venue clock is moved, after the time it was due:

| Task | Policy | What happens |
|------|--------|--------------|
| Schedule boundaries (trading states) | **Reconcile** at start-up; **Skip** when the clock is moved | At start the scheduler works out the state each instrument's schedule and the calendar give for that moment (`CLOSED` outside trading hours and on a day that does not trade, `CONTINUOUS` in the session, the closing auction call inside the closing window) and sends a `STATE_TRANSITION` marked as a reconciliation (`minQuantity = 1` on the command; every other field as for an ordinary transition). The matching layer, which knows the state the instrument is in, decides: an instrument an operator halted or suspended stays so, one already in the scheduled state is left alone and nothing is announced (so is one in `PRE_OPEN` when the schedule gives `CLOSED`: the end-of-day run left it there for its next trading day), and otherwise the instrument is put into the scheduled state directly, uncrossing the book first if matching is being switched on (ADR-039). Boundaries that were missed are not replayed, and an auction whose time has passed is not run late. `market.trading-scheduler.reconcile-on-start` (default `true`) turns this off. A clock adjustment arms every boundary again and fires none for the time skipped. The two opening boundaries are sent marked as a scheduled open (`minQuantity = 2`): an instrument still `CLOSED` is taken through `PRE_OPEN` first, since `CLOSED` leads nowhere else (T-0244, Feature 016 Rule PH-1). |
| Good-till-date expiry at the order's own time | **Catch up** | Overdue orders are expired at recovery, before logons (Feature 009 Rule P-20). |
| Good-till-date expiry at the close | **Catch up** | At recovery, an order of an instrument that is closed at that moment and whose expiry falls before the instrument's next open is expired with the overdue ones, before logons: the close that would have expired it was missed. |
| End of day (`EndOfDayRun`, session layer) | **Catch up**, once per business date | At start-up one `CLOSE_DAY` is sent for the latest trading day that has ended for every instrument; each shard keeps the last date it closed, closes every later date up to it in one record, or answers already, so a restart on the same day closes nothing again. A shard that has never closed a date takes it as its starting point (a start, sent inside trading hours) and cancels nothing. Settlement then settles each date every shard has closed that has no file. No business date is saved by the process (T-0238, T-0523, Feature 029 Rule EOD-1a, ADR 061). |
| Auction uncross deadline and freeze windows | **Skip** | They belong to a call; a call that was not opened has no deadline. A call the venue is reconciled into gets a fresh deadline. |
| Settlement scan and other polls | **Catch up** | A poll does its work whenever it next wakes. |
| RFQ quote windows and quote expiry | unchanged | Not covered by ADR-040. |

**What reconciliation does not do.** It sets the state the schedule gives; it does not open the market gate (`MarketStateManager`, `market.trading-scheduler.publish-market-open-on-start`), which is a separate, venue-wide switch. It does not run on a venue-clock adjustment. And it does not make timed behaviour reproducible from the command log: the reconciliation command is logged and replayed like any other, the decision to send it is not.

## 5. Configuration Schema

> Schema structure only (what keys exist and what they control). YAML/SQL examples and binding mechanics are in [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md) and [../../tech-design/reference/build-and-test.md](../../tech-design/reference/build-and-test.md).

### 5.1 Bootstrap (always from file)

Always read from the static configuration file regardless of config source:

| Key | Type | Description |
|-----|------|-------------|
| `market.config.source` | enum | `YAML` or `JDBC` — selects where all `market.*` config is loaded from |
| `market.trading-scheduler.reconcile-on-start` | boolean | Whether the trading scheduler, when it starts, brings each instrument to the state its schedule and the trading calendar give for that moment; default `true` (§4.6, ADR-040) |
| `market.trading-schedule.mode` | `DAILY` \| `CONTINUOUS` | The venue's schedule mode; `CONTINUOUS` trades from start to stop with no boundary, no close and no scheduled end of day (Feature 016 Rule PH-15, T-0256); default `DAILY`. `market.instruments[*].schedule-mode` overrides it per instrument |
| `market.eod.trigger` | enum | `SCHEDULE` (default; the end-of-day run starts when every instrument's trading day has ended), `MANUAL` (only the admin command starts it) or `ADMIN_CUT` (T-0248: at `market.eod.admin-cut-time` on each trading day, while trading goes on) (§4.6, F-029 Rule EOD-1a) |
| `market.eod.admin-cut-time` | `HH:mm` | none; required with `trigger: ADMIN_CUT` | The administrative cut's time of day in the venue's zone (T-0248, F-029 Rule EOD-1a) |
| `market.eod.state-dir` | — | **Retired by T-0523** (ADR 061): setting it stops the venue at start-up; the last date closed is in each matching shard's state |
| `market.eod.close-timeout` | duration | How long an end-of-day run waits for every shard's `DAY_CLOSED` before it answers `WAITING`; default `30s` (T-0523, F-029 Rule EOD-1a) |
| `market.trading-calendar.trading-days` | list of day names | The days of the week the market trades on; default Monday to Friday (ADR-040, F-016 Rule PH-14) |
| `market.trading-calendar.closed-dates` | list of dates | Dates (`YYYY-MM-DD`, venue time zone) the market does not trade on |
| `market.trading-calendar.special-sessions[]` | list of `{date, open, close}` | Trading days that open or close at another time than usual; each instrument keeps its own auction lengths around the moved time |
| `market.config.datasource.*` | block | Connection details for JDBC config source |
| `management.server.port` | integer | Dedicated management/metrics port |
| `management.metrics.export.*` | block | Prometheus and StatsD backend configuration |

### 5.2 Topology and Matching

| Key | Type | Description |
|-----|------|-------------|
| `market.topology` | enum | `SINGLE_PROCESS`, `MULTI_PROCESS_LOCAL`, `MULTI_MACHINE` |
| `market.matching.thread-count` | integer | Number of matching threads in the pool |
| `market.matching.cancel-replace-priority` | enum | `RESET_ON_ANY_CHANGE` or `PRESERVE_ON_DECREASE_ONLY` |
| `market.matching.self-match-prevention` | enum | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` |
| `market.matching.self-match-prevention-key` | enum | `ACCOUNT` (default) or `FIRM`; selects whether SMP compares `accountId` or `firmId` on `MatchingCommand` |
| `market.matching.market-order-no-liquidity` | enum | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` |
| `market.matching.market-order-price-protection` | enum | `NONE`, `COLLAR` |
| `market.matching.market-order-collar.reference` | enum | `LAST_TRADE` or `BEST_OPPOSITE` |
| `market.matching.market-order-collar.width-bps` | integer ≥ 1 | Collar width in basis points; `0` is rejected at startup (see Rule R9) |
| `market.matching.order-state-pool-size` | integer | Pre-allocated `OrderState` object pool capacity per matching thread; defaults to `market.pre-trade.max-resting-orders` if absent |
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` (reject order with `OrdRejReason=0`, `Text="Order pool exhausted"`) or `THROW` (throw `PoolExhaustedException`; instrument halts, FATAL logged, operator must intervene); default `REJECT`. `ALLOCATE` is **not** a valid value — heap fallback on pool exhaustion is prohibited on the matching thread (constitution §3 N-03). |
| `market.matching.max-price-levels-per-instrument` | integer ≥ 1 | Maximum active price levels per side per instrument; pre-allocates `SortedLongKeyMap` capacity at startup; orders that would create a new level beyond this limit are rejected with `OrdRejReason=99`; default `500` |
| `market.sharding.shard-count` | integer | Number of matching shards; each shard gets its own matching thread(s) and sequencer instance (Topology B/C); default `1` |
| `market.sequencer.drain-timeout-ms` | integer ≥ 0 | Maximum milliseconds the sequencer waits for in-flight MPSC entries to be appended to the Chronicle Queue log during graceful shutdown before proceeding; `0` = wait indefinitely; default `5000` |
| `market.sequencer.lease-check-on-write` | boolean | When `true` (default), `SequencerProcessor` verifies its etcd lease is still valid before each `appender.writeDocument()` call; if the lease has been superseded, the sequencer terminates immediately without writing. This is the fencing-on-write invariant that prevents a paused former-primary from writing duplicate sequence numbers. Set `false` only in non-production single-node environments where split-brain is not a concern. **Must be `true` in Topology B/C production deployments.** A startup error is raised if this is `false` and the topology is B or C. |
| `market.sequencer.connect-timeout-ms` | integer ≥ 1 | Milliseconds the session layer's `SequencerConnectionManager` waits for a single TCP connection attempt to the sequencer to succeed; default `5000` |
| `market.sequencer.backoff-initial-ms` | integer ≥ 1 | Initial retry backoff (ms) when the sequencer is unreachable at session layer startup; doubles on each failure up to `backoff-max-ms`; default `100` |
| `market.sequencer.backoff-max-ms` | integer ≥ 1 | Maximum retry backoff (ms) for sequencer connection retries; default `10000` |
| `market.sequencer.startup-max-wait-seconds` | integer ≥ 1 | Maximum total seconds the session layer waits for the sequencer TCP connection to be established at startup; if exceeded, the session layer logs FATAL and exits; default `120` |

> **Topology A note:** sequencer configuration keys (`market.sequencer.*`) are accepted but treated as no-ops in Topology A (in-process mode). The in-process sequencer uses a direct method call rather than Chronicle Queue; no port binding or network address is required.

### 5.2.1 Instrument-to-Shard Mapping

`SessionDispatcher` routes each command to the correct matching shard by instrument. The mapping is configured per-instrument via `shard-id` in the instrument config block (§5.5). If `shard-id` is absent, the instrument is assigned to shard `instrumentId % market.sharding.shard-count`.

### 5.3 Order Entry and Market Data

| Key | Type | Description |
|-----|------|-------------|
| `market.order-entry.port` | integer | FIX order-entry acceptor port |
| `market.order-entry.default-heartbeat-interval` | integer | Default heartbeat interval (seconds) |
| `market.sessions.tcp-keepalive-idle-seconds` | integer | Sets `TCP_KEEPIDLE` on each accepted FIX connection and enables `SO_KEEPALIVE` when > 0. After this many seconds of inactivity the OS begins sending keepalive probes; the peer is declared dead within approximately `tcp-keepalive-idle-seconds + (tcp_keepalive_intvl × tcp_keepalive_probes)` — typically +3–5 s at OS defaults — at which point QFJ fires `onLogout` and CoD triggers. This provides out-of-band disconnect detection independent of `HeartBtInt`, bounding unexpected-disconnect CoD latency to `min(2 × HeartBtInt, tcp-keepalive-idle-seconds + ~5 s)`. Default `10`; set `0` to disable. For production exchange deployments `tcp-keepalive-idle-seconds ≤ HeartBtInt` is recommended. |
| `market.market-data.port` | integer | FIX market-data acceptor port (Port B, separate from order entry) |
| `market.drop-copy.port` | integer | FIX drop-copy acceptor port (Port C) for `TradeCaptureReport (35=AE)` delivery; absent = drop-copy disabled; default absent |
| `market.market-data.depth` | integer | Price levels per side in each snapshot; default 1 = top of book only; positive integer |
| `market.market-data.pool-size` | integer | Number of pre-allocated `DirectBuffer` entries in the per-instrument `BookChanged` buffer pool; must be ≥ 2; default `4` |
| `market.session.max-count` | integer | Maximum number of concurrent FIX session connections; absent = unlimited |
| `market.session.outbound-queue-size` | integer | Per-session `SpscArrayQueue` capacity (number of event slots). Must be ≥ `market.matching.max-price-levels-per-instrument` × 2 (fills per level, both sides). Default `4096`. If `offer()` returns `false` the matching thread terminates the session with `Logout` and increments `queue.outbound.overflow` — see §4.1 for policy rationale. |
| `market.session.store-type` | enum | `FILE` or `MEMORY`; `FILE` required for Topology B/C message resend (gap-fill); default `FILE` |
| `market.session.store-path` | string | Directory for QFJ message store files (required when `store-type=FILE`) |
| `market.session.log-path` | string | Directory for QFJ session log files |
| `market.session.quiescence.min-quiet-seconds` | integer | Duration all quiescence conditions must hold before graceful shutdown is triggered; default 5 |
| `market.session.quiescence.max-wait-seconds` | integer | Maximum time to wait for quiescence; 0 = unlimited; default 300 |
| `market.session.quiescence.timeout-action` | enum | `ALERT` (emit alert and continue waiting) or `FORCE` (proceed with logout immediately after timeout); default `ALERT` |
| `market.session.reference-price.store-type` | enum | `FILE` (default), `JDBC`, `NONE`; selects reference price persistence backend; independent of `market.persistence.enabled`; active in all topologies. **Do not set `NONE` in production** — doing so disables the cold-start fallback for the price-protection collar, pre-trade price band, notional check, and stop-price sanity; use an explicit `market.session.reference-price.disabled=true` override to acknowledge the consequence (see ADR 012) |
| `market.session.reference-price.file-path` | string | File path for reference price storage (required when `store-type=FILE`); format: CSV with one row per instrument |

When `store-type=JDBC`, the existing `market.config.datasource.*` connection is reused; a Flyway migration adds the `market_reference_prices` table. Reference prices are persisted at market close and graceful shutdown, and loaded into `LastTradePriceCache` at startup before event-log catch-up (see §3.7). See [ADR 012](decisions/012-reference-price-persistence.md).

### 5.3a FIX MD Plugins (Feature 038)

Configuration for the FIX MD plugin subsystem introduced by [Feature 038](../features/038-fix-market-data-plugins/_problem-statement.md). All keys are optional. When `market.md-fix.enabled=false` (default) the entire subsystem is dormant and the FIX MD path runs only through Feature 026's existing acceptor. Detailed semantics and rule cross-references are in F-038's requirements.md §Configuration.

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.md-fix.enabled` | boolean | `true` | Master switch. When `false`, no FIX MD plugins are loaded and the subsystem is dormant. Default flipped to `true` 2026-05-20 (T-0108 sub-scope E) — venue ships with the F-038 plugin runtime active. |
| `market.md-fix.plugins.<formatId>.enabled` | boolean | `true` | Per-plugin enable/disable at boot. A `false` value causes the plugin to be skipped (and treated as absent for EXT-2 / DIA-3 / DIA-7 validation). |
| `market.md-fix.dialects.<senderCompId>` | dotted string | — | Per-session dialect resolution mapping each `SenderCompID` to a loaded `formatId` (e.g., `fix.4.4.standard`, `fix.4.4.acme-2025`). Required for every FIX MD-eligible SenderCompID; absence causes Logon reject `INVALID_DIALECT_CONFIG` (F-038 Rule DIA-2). Distinct top-level namespace under `market.md-fix.*`, validated independently of F-005's session config. |
| `market.md-fix.migration.f026-compat-default` | boolean | `false` | **Deferred 2026-05-20 — not yet bound** in `MdFixProperties`. One-shot Feature 026 → Feature 038 migration compat flag (design intent: when `true`, FIX 4.4 SenderCompIDs without an explicit dialect mapping default to `fix.4.4.standard`). Pre-production deployments use `market.md-fix.default-dialect=fix.4.4.standard` for equivalent fallback behavior. (F-038 Rule MIG-4 deferral note) |
| `market.md-fix.plugin-degraded.consecutive-failures` | integer | `3` | Number of failures within the sliding window that triggers `MD-PLUGIN-DEGRADED`. Default 3 suppresses transients while reliably flagging a plugin failing on every encode call. (F-038 Rule OBS-2) |
| `market.md-fix.plugin-degraded.window-seconds` | integer | `1` | Sliding-window width in seconds for `MD-PLUGIN-DEGRADED`. Increase to absorb noisier transients; decrease for faster detection. (F-038 Rule OBS-2) |
| `market.md-fix.dictionary.validation-strictness` | enum | `STRICT` | Per-message inbound validation. `STRICT` rejects any tag not in the effective dictionary; `LENIENT` tolerates unknown trailing user-defined tags (5000+) without reject. (F-038 Rule DIC-4) |
| `market.md-fix.dictionary.load-timeout-seconds` | integer | `30` | Maximum time allowed for a single plugin's dictionary parse + overlay-merge at boot. Exceeding causes boot failure naming the offending plugin. (F-038 Rule DIC-6) |
| `market.md-fix.frame-queue.capacity` | integer | `1024` | Per-`IoThread` JCTools `SpscArrayQueue<FrameSlot>` capacity. Sized for ~1 s of typical event rate per writer. Overflow drops the frame, increments `md.fix.plugin.missed-frames.total`, logs rate-limited WARN. (F-038 design §4.5.1) |
| `market.md-fix.max-subscribers-per-plugin` | integer | `200` | Bounds the dispatcher's fan-out iteration on the matching dispatch thread. At 200 × per-enqueue cost ≈ 30 ns, dispatcher's per-event fan-out stays under 10 µs. Operators serving more should partition by SenderCompID across multiple sessions or scale-out horizontally (out of scope for v1 per [ADR 025](decisions/025-session-layer-process-cardinality.md)). (F-038 design §10) |
| `market.md-fix.admin-event-queue.capacity` | integer | `256` | Capacity of the MPSC `AdminEventQueue` drained by the `md-fix-admin-writer` thread (T19). Sized for bursts of `MD-PLUGIN-DEGRADED` notifications; not on the hot critical path. |
| `market.md-fix.admin-writer.drain-timeout-millis` | integer | `2000` | Maximum time the `md-fix-admin-writer` thread waits at shutdown for its MPSC queue to empty before exiting (§3.14 step 8a). |
| `market.md-fix.plugins.<formatId>.config.*` | plugin-specific | — | Reserved namespace for plugin-private configuration. Opaque to the venue; passed to the plugin at registration. |

**Validation ordering** (per F-038 Rule DIA-1): `SessionDialectResolver` validation (DIA-3, DIA-7) runs after Feature 005's session structural validation and after the F-038 plugin registry is fully populated. This guarantees that malformed session config is surfaced by F-005's existing validator, and that F-038's dialect-mapping validator can rely on the loaded-plugin catalogue being authoritative.

### 5.4 Pre-Trade Checks

All pre-trade check keys are optional unless noted. Absent = check disabled.

| Key | Type | Description |
|-----|------|-------------|
| `market.pre-trade.transact-time-max-age-seconds` | integer | Max staleness/skew in seconds for `TransactTime` (tag 60); absent = check disabled |
| `market.pre-trade.trading-hours.timezone` | string | Timezone identifier (e.g. `UTC`, `America/New_York`) |
| `market.pre-trade.trading-hours.open` | time | Daily open time (inclusive) |
| `market.pre-trade.trading-hours.close` | time | Daily close time (exclusive); triggers cancel-all for all resting orders |
| `market.pre-trade.market-phase-enforcement` | boolean | Enable order-type restrictions by trading phase (e.g. block market orders during pre-open); default `false` |
| `market.pre-trade.price-band.enabled` | boolean | Global price band check toggle |
| `market.pre-trade.price-band.reference` | enum | `LAST_TRADE` or `BEST_OPPOSITE` |
| `market.pre-trade.price-band.width-bps` | integer ≥ 1 | Band width in basis points; `0` is rejected at startup (see Rule P-3) |
| `market.pre-trade.max-resting-orders` | integer | Per-session cap on concurrently resting orders; also used as default for `market.matching.order-state-pool-size` |
| `market.pre-trade.rate-limit.orders-per-second` | integer | Per-session message rate limit (token bucket refill rate); absent = no limit |
| `market.pre-trade.rate-limit.burst` | integer | Token bucket burst allowance above the per-second rate; defaults to `orders-per-second` if absent |
| `market.pre-trade.max-order-notional` | long | Per-order notional cap (`price × qty`); may be overridden per-instrument; absent = no cap |
| `market.pre-trade.max-open-exposure` | long | Per-session cumulative resting notional cap; absent = no cap |
| `market.pre-trade.max-firm-open-exposure` | long | Global default firm-level cumulative resting notional cap summed across all sessions sharing a `firm-id`; `0` = disabled (default) |
| `market.pre-trade.max-net-long-position` | long | Firm-level net long position limit (qty); absent = no limit |
| `market.pre-trade.max-net-short-position` | long | Firm-level net short position limit (qty, unsigned); absent = no limit |
| `market.pre-trade.max-gross-position` | long | Firm-level gross position limit (`longQty + shortQty`); absent = no limit |
| `market.pre-trade.max-daily-qty` | long | Firm-level daily traded quantity limit; reset at market open; absent = no limit |
| `market.pre-trade.max-daily-notional` | long | Firm-level daily traded notional limit; reset at market open; absent = no limit |
| `market.pre-trade.stop-price-sanity` | boolean | Validate stop prices are on the correct side of the last-trade price; default `false` |
| `market.pre-trade.short-sell-enforcement` | boolean | Require locate confirmation (`LocateReqd=N`) for short-sell orders; default `false` |
| `market.pre-trade.ssr-enforcement` | boolean | Enforce short sale restriction (uptick rule) when SSR is triggered for an instrument; default `false` |
| `market.pre-trade.firm-level-smp` | boolean | Enable firm-level wash trade prevention (cross-session same-firm SMP); default `false` |

### 5.5 Instruments

Per-instrument config (list); each instrument has:

| Key | Type | Description |
|-----|------|-------------|
| `id` | integer | Internal instrument identifier |
| `symbol` | string | FIX symbol (tag 55) |
| `tick` | decimal string | Minimum price increment, e.g. `"0.01"`, at most 9 decimals; always required (ADR 046) |
| `lowest-price` | decimal string | Optional lower price bound |
| `highest-price` | decimal string | Optional upper price bound |
| `min-qty` | integer | Optional minimum order quantity |
| `max-qty` | integer | Optional maximum order quantity |
| `lot-size` | integer | Optional; 1 = no constraint |
| `price-band.*` | block | Optional per-instrument override of global price band settings |
| `shard-id` | integer | Matching shard this instrument is assigned to; `0`-indexed, must be `< market.sharding.shard-count`; default `instrumentId % shard-count` |
| `trading-mode` | enum | `ORDER` (order entry only), `RFQ` (RFQ only), or `BOTH`; default `ORDER` |
| `rfq.quote-window-type` | enum | Per-instrument override of the global `market.rfq.quote-window.default-type`; omit to use global |
| `rfq.dealers` | list | Optional allowlist of `SenderCompID` values eligible to respond to RFQs for this instrument; omit = all `DEALER` participants eligible |

### 5.6 Sessions

Per-session config (list); each session has:

| Key | Type | Description |
|-----|------|-------------|
| `sender-comp-id` | string | FIX SenderCompID |
| `target-comp-id` | string | FIX TargetCompID |
| `firm-id` | string | Optional firm identifier; groups sessions for firm-level checks (WT-1, N-2F, OTR-1); sessions sharing a `firm-id` are treated as belonging to the same firm; absent = session has no firm association. **All sessions sharing a `firm-id` must be assigned to the same session-layer process instance** — firm-level checks (N-2F, WT-1, OTR-1) use in-memory shared state (`FirmRegistry`, `FirmOpenOrderTracker`, `ParticipantOtrRegistry`) that is not visible across process boundaries. `MarketConfigValidator` rejects startup with FATAL if two sessions sharing a `firm-id` are assigned to different `process-instance-id` values. See v2 note below. |
| `heartbeat-interval` | integer | Overrides the global default |
| `cancel-on-disconnect` | boolean | Cancel all orders on logout |
| `gtc-carry-over` | boolean | When `false` (default), GTC orders for this session are cancelled at market close by `TradingScheduler`. When `true`, GTC orders survive market close and the business-day boundary; they remain in the book and are re-validated at next-day PRE_OPEN. Has no effect on disconnect-triggered cancellation — `cancel-on-disconnect` governs that path independently. See Feature 008 Rule C-03. |
| `allowed-instruments` | list or `"*"` | Permitted instrument symbols; `"*"` = all |
| `process-instance-id` | string | Identifies which session-layer process instance this session is assigned to in Topology C (multi-process). Sessions with the same `firm-id` must share the same `process-instance-id`. `MarketConfigValidator` enforces this at startup. Ignored in Topology A/B (single session-layer process). |

> **Same-process constraint for firm-level checks (v1):** All firm-level pre-trade checks (N-2F, WT-1, OTR-1) rely on in-memory shared state within a single session-layer process. In Topology C deployments with multiple session-layer processes, all FIX sessions belonging to the same firm must connect to the same process instance. This is a v1 architectural limitation. **v2 planned improvement:** a dedicated pre-trade risk gateway process will hold all firm-level accumulators and serve as a central authority for firm-level checks across any number of session-layer processes, eliminating the same-process constraint.

### 5.7 Transport and Codec

| Key | Type | Description |
|-----|------|-------------|
| `market.transport.type` | enum | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.transport.inbound-queue-capacity` | integer | Capacity of the `MpscArrayQueue` between the session layer and the sequencer/matching layer; must be a power of two; default 4096 |
| `market.codec.type` | enum | `SBE` (production binary), `TEXT` (human-readable); ignored for `IN_PROCESS` |
| `market.transport.high-perf.aeron-directory` | string | Aeron media driver directory (e.g., `/dev/shm/aeron`); required when `transport=HIGH_PERF` |
| `market.transport.high-perf.publication-channel` | string | Aeron channel URI for publishing (e.g., `aeron:udp?endpoint=localhost:40123`); required when `transport=HIGH_PERF` |
| `market.transport.high-perf.subscription-channel` | string | Aeron channel URI for subscribing; required when `transport=HIGH_PERF` |
| `market.transport.high-perf.stream-id` | positive integer | Aeron stream ID for the primary command/event stream; default `1` |
| `market.transport.high-perf.aeron-channel` | string | Aeron channel URI (e.g., `aeron:udp?endpoint=localhost:40123`); required when `transport=HIGH_PERF` |
| `market.transport.high-perf.sequencer-stream-id` | positive integer | Aeron stream ID for sequencer→matching messages; default `1` |
| `market.transport.high-perf.event-stream-id` | positive integer | Aeron stream ID for matching→session event messages; default `2` |
| `market.transport.high-perf.multicast-group` | string | IPv4 multicast group for market data broadcast; required when `transport=HIGH_PERF` and `topology=C` |

### 5.8 Lease Management

Governs the matching-layer and RFQ-layer primary/standby lease in Topology B/C. Ignored in Topology A (lease is always held by the sole process).

| Key | Type | Description |
|-----|------|-------------|
| `market.lease.type` | enum | `IN_MEMORY` (Topology A) or `ETCD` (Topology B/C); defaults to `IN_MEMORY` when `market.topology = SINGLE_PROCESS`, `ETCD` otherwise |
| `market.lease.etcd.endpoints` | list | etcd endpoint URLs, e.g. `["http://localhost:2379"]`; single entry for Topology B, multiple for Topology C cluster |
| `market.lease.etcd.lease-key` | string | etcd key for the matching-layer primary/standby lease, namespaced by shard, e.g. `market/matching/lease/shard-0` |
| `market.sequencer.lease.etcd.lease-key` | string | Separate etcd key for the sequencer-layer primary/standby lease, e.g. `market/sequencer/lease/shard-0`; independent of the matching-layer lease key; the sequencer's active-passive pair uses this key to arbitrate which sequencer process is the sole writer of the command log |
| `market.lease.etcd.ttl-seconds` | integer | Lease TTL; how long the standby waits before taking over after a primary crash; default 10 |
| `market.lease.etcd.heartbeat-interval-seconds` | integer | How often the primary renews the lease; must be ≤ `ttl-seconds / 2`; default 3 |
| `market.rfq.lease.etcd.lease-key` | string | **Not built: refused at start-up until RQ-10 (#310)** (T-0304). Separate etcd key for the RFQ-layer lease, e.g. `market/rfq/lease/shard-0`; independent of the matching-layer lease key |
| `market.market-data.lease.etcd.lease-key` | string | Separate etcd key for the market data layer lease, e.g. `market/market-data/lease`; independent of matching and RFQ lease keys |
| `market.sequencer.lease-check-on-write` | boolean | `true` | When `true`, the sequencer verifies it still holds the etcd lease immediately before each `appender.writeDocument()` call. Setting to `false` eliminates the per-write lease check and slightly reduces append latency, but allows a narrow window where a primary with an expired lease could write a duplicate sequence number before the standby has taken over. Must be `true` in all Topology B/C deployments; only safe to disable in Topology A (single process, no standby). See [Known Residual Risks in §3.9](#39-matching-layer-rolling-update-topologybc) and [ADR-010](decisions/010-sequencer.md). |

### 5.9 Metrics, Persistence

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.metrics.enabled` | boolean | `true` | Toggle all hot-path metrics and the reporting thread |
| `market.metrics.reporting-interval-seconds` | integer | `10` | How often the metrics reporter runs, in seconds. Bound in `MetricsReporter` via `${market.metrics.reporting-interval-seconds:10}000` ms. (Previously documented as `reporting-interval-ms` with default 1000; the authoritative Java binding uses seconds.) Unit: seconds (integer). Deprecated alias `reporting-interval-ms` (milliseconds) is accepted for backward compatibility but will be removed in v2.0. |
| `market.metrics.export.types` | list | `[prometheus]` | Canonical export backend list. Accepted values: `prometheus`, `statsd`, or both (e.g., `[prometheus, statsd]`). The `market.metrics.prometheus.enabled` and `market.metrics.statsd.enabled` keys are deprecated aliases. The canonical configuration is `market.metrics.export.types: [prometheus]` or `[statsd]` or `[prometheus, statsd]`. Deprecated keys are still accepted but log a WARN at startup. |
| `market.metrics.latency-sample-rate` | positive integer | `100` | Sample every Nth command for latency measurement |
| `market.metrics.latency-window-size` | integer | `1000` | Sliding window of the last N samples over which latency percentiles (p50, p95, p99, p999) are computed; larger values smooth statistical noise; smaller values increase responsiveness to recent bursts |
| `market.rfq.timer-batch-size` | integer | `50` | Max RFQ timer events per iteration |
| `market.session.max-sessions` | integer | `500` | Max concurrent FIX sessions |
| `market.session.max-connect-rate` | integer | `100` | Max new connections per second |
| `market.kill-switch.enabled` | Boolean | `true` | Enables the kill switch functionality. If false, kill switch commands are accepted but treated as no-ops. Runtime-configurable via admin API; does not require restart. |
| `market.kill-switch.auto-resume-seconds` | Integer | `0` | If non-zero, automatically resumes a killed participant after this many seconds. `0` = disabled (no auto-resume). Runtime-configurable via admin API; does not require restart. |
| `market.audit.enabled` | Boolean | `true` | Enables async audit logging. |
| `market.audit.queue-capacity` | Integer | `65536` | Audit event queue depth. |
| `market.audit.flush-interval-ms` | Integer | `100` | Maximum delay before flushing audit entries to disk. |
| `market.audit.log-path` | String | (required) | Filesystem path for audit log files. |
| `market.persistence.enabled` | | | Must be true for Topology B/C |
| `market.persistence.command-log-dir` | | | Directory for command log files |
| `market.persistence.event-log-dir` | | | Directory for event log files |
| `market.persistence.order-context-log-dir` | | | Directory for session-layer context log |
| `market.persistence.snapshot-dir` | | | Directory for order book snapshots |
| `market.persistence.snapshot-interval-seconds` | | | How often snapshots are taken |
| `market.persistence.snapshot-buffer-bytes` | | | Override for the pre-allocated per-instrument snapshot buffer size; if absent, auto-calculated from `order-state-pool-size × instruments × bytes-per-order-state` at startup |
| `market.persistence.snapshot-max-consecutive-skips` | | `5` | Number of consecutive skipped snapshots (I/O thread still busy) before a WARN is logged |
| `market.persistence.audit-log-retention-days` | positive integer | `7` | Independent retention period for the matching-layer event log and audit log in days (minimum: 2); `MarketConfigValidator` rejects values below 2 at startup with FATAL: `"audit-log-retention-days must be at least 2 to allow watermark-based recovery across a single planned restart; value {n} is insufficient"` |
| `market.persistence.command-log-min-retention-days` | positive integer (min: 2) | `2` | Minimum number of days to retain command log segments regardless of snapshot coverage; segments cannot be trimmed below this floor. `MarketConfigValidator` rejects values below 2 at startup. Topology B/C only; ignored in Topology A. See Feature 009 Rule P-07b. |
| `market.persistence.standby-watermark-path` | filesystem path | required in Topology B | Path to the standby matching process's watermark file (Rule P-03). Read by the log-trimmer to ensure command log segments are not deleted before the standby has consumed them (Rule P-07b). Required when topology=B; silently ignored in Topology A/C. |
| `market.session.clordid-dedup-window-size` | positive integer | `10000` | Maximum number of TERMINAL `OrderContext` entries retained per session for `ClOrdID` D-1 duplicate detection; oldest entries are evicted when the limit is reached regardless of age |
| `market.session.clordid-dedup-window-hours` | positive integer | `24` | Maximum age (hours) of TERMINAL `OrderContext` entries retained for `ClOrdID` D-1 duplicate detection; entries older than this are evicted regardless of count. Both `clordid-dedup-window-size` and `clordid-dedup-window-hours` are applied; whichever limit is reached first governs eviction |
| `market.session.context-log-compaction-strategy` | | `MARKET_CLOSE` | `MARKET_CLOSE` — compact `OrderContextStore` once at market close (Feature 009 Rule P-16 Option A); `PERIODIC` — compact on a timer suitable for 24/7 markets (Option B); must be set to `PERIODIC` when `market.pre-trade.trading-hours.close` is absent |
| `market.session.order-context.snapshot-interval-seconds` | | `3600` | `OrderContextStore` compaction interval when `context-log-compaction-strategy=PERIODIC`; ignored when strategy is `MARKET_CLOSE` |
| `market.market-data.book-changed-log-dir` | | | Directory for the `BookChanged` Chronicle Queue log (Topology B only; not applicable in Topology A or C) |
| `market.market-data.sink.enabled` | boolean | `true` | Enables the market data sink; when disabled no depth-of-book data is written to the configured sink |
| `market.market-data.sink.type` | enum | `FILE` | Sink backend type: `FILE` (write depth snapshots to disk) or `NONE` (discard); only relevant when `sink.enabled=true` |
| `market.market-data.sink.path` | string | | Filesystem path for the FILE sink; required when `sink.type=FILE` |
| `market.clock.start` | ISO-8601 instant | unset | T-0218: venue time at the anchor. Setting any `market.clock.*` property starts the venue on a custom clock, `venue time = start + (real time − anchor) × rate`; with none set the venue runs on the system clock. Alternative to `offset` |
| `market.clock.offset` | duration | unset | How far from the anchor the venue time starts (negative for the past). Alternative to `start` |
| `market.clock.rate` | number ≥ 0 | `1` | Venue seconds per real second; `0` stops the clock. Business timers scale with it; FIX session timing, leases, I/O timeouts and rate limits stay on real time |
| `market.clock.anchor` | ISO-8601 instant | process start | The real instant the clock counts from. Every process of one venue, and any system sharing its time, must be given the same value |
| `market.persistence.matching-recovery-timeout-seconds` | | | Matching-layer cold-start recovery timeout (seconds; 0 = unlimited): `SnapshotLoader` + RECOVERY_FENCE check + `SequencerLogReplayer`. FATAL on expiry. Deprecated alias: `market.persistence.recovery-timeout-seconds`. |
| `market.session.recovery-timeout-seconds` | | | Session-layer cold-start recovery timeout (seconds; 0 = unlimited): `OrderContextStore` rebuild + event log catch-up. Does not include blocking on matching RECOVERED signal. FATAL on expiry. |
| `market.rfq.recovery-timeout-seconds` | | | **Not built: refused at start-up until RQ-10 (#310)** (T-0304). RFQ engine cold-start recovery timeout (seconds; 0 = unlimited): RFQ snapshot load + RFQ command log replay. FATAL on expiry. |
| `market.persistence.event-log-relay.enabled` | boolean | `false` | Enable the `EventLogRelayServer` endpoint for Topology C session-layer event-log catch-up (see §3.12 and Feature 009 P-18) |
| `market.persistence.event-log-relay.port` | positive integer | `7321` | TCP port of `EventLogRelayServer` (Topology C only; not started in Topology B) |
| `market.persistence.event-log-relay.connect-timeout-ms` | positive integer | `5000` | Per-attempt TCP connection timeout for relay consumers |
| `market.persistence.event-log-relay.backoff-initial-ms` | positive integer | `100` | Initial reconnect backoff for relay consumers |
| `market.persistence.event-log-relay.backoff-max-ms` | positive integer | `5000` | Maximum reconnect backoff cap; `MarketConfigValidator` WARNs when `backoff-max-ms × 2 > session.recovery-timeout-seconds` |

### 5.10 RFQ Engine

All `market.rfq.*` keys are ignored when RFQ is not enabled, except that start-up refuses the retired and unbuilt keys whether or not it is (T-0304). Feature 011 requirements, "Configuration", has every key as built.

| Key | Type | Description |
|-----|------|-------------|
| `market.rfq.enabled` | boolean | Legacy alias of `RFQ` in `market.features.quote-management`, which enables the RFQ engine; default `false`. RFQ runs on the order-entry sessions (ADR 047) |
| `market.rfq.fix-port` | — | **Retired by ADR 047**; refused at start-up (T-0304) |
| `market.rfq.quote-window.default-type` | enum | Default window strategy: `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` |
| `market.rfq.quote-window.timer-seconds` | integer | Window duration for `TIMER` strategy (seconds) |
| `market.rfq.quote-window.max-timer-seconds` | integer | Hard cap on requester-supplied `ExpireTime` (tag 126); requester values above this are silently capped |
| `market.rfq.quote-window.min-timer-seconds` | integer | The shortest window a requester-supplied `ExpireTime` (tag 126) may give; closer values are raised to it, and the acknowledgement gives the close; default `0` (none), at most `max-timer-seconds` (T-0361) |
| `market.rfq.quote-window.min-dealers` | integer | Number of `ACTIVE_TRADEABLE` dealer quotes that trigger early window close for `MIN_DEALER` strategy; default 2 (`min-dealer-count` is refused at start-up) |
| `market.rfq.quote-type.require-dealer-specification` | boolean | If `true`, a `Quote` (35=S) omitting `QuoteType` (tag 537) is rejected; default `false` |
| `market.rfq.quote-type.default-value` | enum | Default `QuoteType` applied when absent and not required: `INDICATIVE` or `TRADEABLE`; default `TRADEABLE` |
| `market.rfq.quote-selection.strategy` | enum | Quote ranking strategy: `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, or `WEIGHTED`; selected at startup; requires restart to change |
| `market.rfq.anonymization.strategy` | enum | Dealer identity disclosure: `FULL_DISCLOSURE`, `ANONYMOUS`, or `POST_TRADE`; selected at startup; requires restart to change |
| `market.rfq.execution-mode` | enum | `EXPLICIT` (requester sends `HIT_LIFT`) or `AUTO_BEST` (auto-execute top quote at window close) |
| `market.rfq.allow-dealer-quote-update` | boolean | Whether dealers may submit a second `Quote` replacing the first; default `true` |
| `market.rfq.allow-negotiation` | boolean | Enable single-round counter-quote negotiation; default `false` |
| `market.rfq.negotiation-timeout-seconds` | integer | The dealer's reply window on a counter, in seconds; when it passes the counter ends and the quote stands. `0` (the default) takes the selection timeout's (T-0357) |
| `market.rfq.selection-timeout-seconds` | integer | Seconds the requester may hold `QUOTES_PRESENTED` before forced expiry; `0` = disabled; default `0` |
| `market.rfq.quantity-matching` | enum | Quote-vs-request quantity policy: `EXACT` (quoted qty must equal requested qty), `DEALER_QUANTITY` (execute at quoted qty), `MINIMUM` (execute at `min(quotedQty, requestedQty)`); default `EXACT` |
| `market.rfq.dealer-feedback` | enum | What losing dealers learn when an RFQ trades: `NONE` (QuoteStatusReport 6 only), `TRADED_AWAY` (QuoteResponse 5), `COVER` (4 to the cover dealer, 5 to the others), `BEST` (as `COVER`, with the traded price); per group and instrument too; default `TRADED_AWAY`. Replaces `done-away-notification`, refused at start-up (T-0314) |
| `market.rfq.show-size-to-dealers` | boolean | Whether RFQ invitations carry the requested size, OrderQty (38); per group and instrument too; default `true`. With it off a dealer quotes without a size and the trade is at the requested size (T-0312) |
| `market.rfq.min-quote-size` | integer | The smallest size an RFQ quote may state below the size asked, and an acceptance or counter take; per group and instrument too; default `0` (none). Each side of a quote is checked on its own (T-0358) |
| `market.rfq.quote-life` | enum | Whether a quote's `ValidUntilTime` (tag 62) may fall after quoting closes: `PAST_CLOSE` (default; the quote ends at it or with the RFQ) or `END_AT_CLOSE` (refused); per group and instrument too, resolved when each RFQ opens (T-0361) |
| `market.rfq.max-dealers` | integer | Maximum number of dealers that may be invited to a single RFQ; default 64; when more are eligible, each RFQ starts at a different one (T-0304) |
| `market.rfq.max-concurrent-rfqs` | integer | Pool size for `RfqProcessor` instances; bounds concurrent active RFQs; `QuoteRequest` rejected when pool is exhausted; default `1024` |

> **Strategy selection is startup-only.** The quote window strategy (`market.rfq.quote-window.default-type`), quote selection strategy (`market.rfq.quote-selection.strategy`), and anonymization strategy (`market.rfq.anonymization.strategy`) are injected once at application startup by the `market-app` wiring class. Swapping a strategy requires only a config change and a process restart — no code changes are needed (SC-16). Live strategy swap without restart is not supported.

### 5.11 Participants

Per-firm config (optional list); each entry applies to all sessions sharing the same `firm-id`. This block is only required when per-firm overrides of firm-level limits are needed; the global defaults (`market.pre-trade.max-firm-open-exposure`, `market.pre-trade.max-order-notional`) apply to all firms without an explicit entry.

| Key | Type | Description |
|-----|------|-------------|
| `firm-id` | string | Firm identifier; must match the `firm-id` on one or more session configs |
| `max-firm-open-exposure` | long | Per-firm override of `market.pre-trade.max-firm-open-exposure`; positive value replaces the global default; `0` = no limit for this firm; absent = inherit global |
| `max-order-notional` | long | Per-firm override of the per-order notional cap (N-1, RF-N-1D); positive value replaces `max-order-notional`; `0` = no notional cap for this firm; absent = inherit global |

**Configuration source:** The `market.participants` block can be sourced from YAML (static) or from the `market_firm_config` database table (see [framework-patterns.md §6](../../../tech-design/reference/framework-patterns.md)) when `market.config.source=JDBC`. The database source is recommended for production deployments: it enables firm onboarding and parameter changes without process restart.

**Example (YAML source):**

```yaml
market:
  pre-trade:
    max-firm-open-exposure: 10000000      # global default: 10M notional cap
    max-order-notional: 1000000           # global default: 1M per order
  participants:
    - firm-id: "PRIME_DEALER"
      max-firm-open-exposure: 50000000    # higher cap for this firm
      max-order-notional: 5000000         # higher notional cap
    - firm-id: "PROP_DESK"
      max-firm-open-exposure: 0           # no cap for this firm
  firms:
    - name: "PRIME_DEALER"
      sessions:
        - target-comp-id: "PRIME_DEALER_1"
        - target-comp-id: "PRIME_DEALER_2"
    - name: "PROP_DESK"
      sessions:
        - target-comp-id: "PROP_DESK_SESSION"
    - name: "RETAIL_BROKER"
      sessions:
        - target-comp-id: "RETAIL_SESSION_1"
  sessions:
    acceptor-comp-id: "EXCHANGE"
    list:
      - target-comp-id: "MDCLIENT1"
        session-type: MARKET_DATA
```

> **Firm-nested session model (as of 2026-04-12).** Sessions are defined
> under `market.firms[].sessions[]`; each session inherits its parent firm's
> identity. Infrastructure sessions (market data, admin) that have no firm
> affiliation go in `market.sessions.list[]` with implicit firmId=0. The
> shared acceptor CompID (e.g. `"EXCHANGE"`) is configured once at
> `market.sessions.acceptor-comp-id` rather than repeated on every session.
> See [`MarketProperties.Firm`](../../../market-app/src/main/java/com/soliscode/market/app/MarketProperties.java)
> and the JDBC schema in [`docs/remaining-work.md`](../../remaining-work.md).

### 5.12 Venue Feature Catalog

The `market.features` block is the venue's declarative capability statement — it enumerates which FIX-protocol features this platform exposes across 13 categories. Default for every category is empty (feature off); production market-definition YAMLs enumerate explicitly. Test YAMLs import `application-features-full.yml` as a baseline. See [Feature 034 — Venue Feature Catalog](../features/034-feature-catalog/_index.md) for the full enumeration and [ADR 017](decisions/017-feature-catalog.md) for the architectural decisions.

| Key | Type | Description |
|-----|------|-------------|
| `market.features.order-types`         | list of enum names | Subset of `{LIMIT, MARKET, STOP, STOP_LIMIT, ICEBERG, PEGGED, MOO, LOO, MOC, LOC, TRAILING_STOP, DISCRETIONARY, OCO, BRACKET}`. Disabled values cause `NewOrderSingle` with that `OrdType` to be rejected with `OrdRejReason=11` |
| `market.features.time-in-force`       | list of enum names | Subset of `{DAY, GTC, IOC, FOK, GTD, OPG, CLO, GTX}`. Disabled values reject with `OrdRejReason=8` |
| `market.features.sides`               | list of enum names | Subset of `{BUY, SELL, SELL_SHORT, SELL_SHORT_EXEMPT}`. Disabled values reject with `OrdRejReason=99` |
| `market.features.peg-types`           | list of enum names | Subset of `{PRIMARY, MIDPOINT, MARKET, BID_ASK, LAST}`. Required when `order-types` includes `PEGGED` |
| `market.features.exec-inst`           | list of enum names | Subset of `{AON, PDI, DNI, DNR, SUSPEND, CINB}`. Disabled flags reject with `OrdRejReason=11` |
| `market.features.mass-operations`     | list of enum names | Subset of `{MASS_CANCEL, MASS_STATUS, MASS_ACTION}`. Disabled `MsgType` rejects with `BusinessRejectReason=3` |
| `market.features.quote-management`    | list of enum names | Subset of `{RFQ, RFS, MASS_QUOTE, QUOTE_STATUS_REQUEST}`. Today's `market.rfq.enabled` is the deprecation alias for `RFQ` |
| `market.features.cross-and-multileg`  | list of enum names | Subset of `{CROSS, MULTILEG, SECURITY_DEFINITION_REQUEST}` |
| `market.features.post-trade`          | list of enum names | Subset of `{ALLOCATION, CONFIRMATION, MULTI_LEG_TRADE_CAPTURE}` |
| `market.features.market-data`         | list of enum names | Subset of `{SNAPSHOT, INCREMENTAL, SECURITY_STATUS, TRADING_SESSION_STATUS, LULD_STATUS}`. Today's `market.market-data.incremental.enabled` is the deprecation alias for `INCREMENTAL` |
| `market.features.pre-trade`           | list of enum names | Subset of `{SELF_MATCH_PREVENTION, SHORT_SALE_PRICE_TEST, PRICE_BAND, POSITION_LIMITS, DAILY_VOLUME_LIMITS, OPEN_EXPOSURE_LIMITS, RATE_LIMITING, DUPLICATE_CLORDID_CHECK, WASH_TRADE_PREVENTION}`. Disabling a pre-trade behaviour silently skips that engine step (no member-visible reject) |
| `market.features.session-layer`       | list of enum names | Subset of `{RESEND_REQUEST, CANCEL_ON_DISCONNECT, PASSWORD_EXPIRY, TLS, FIXT_1_1, MULTI_SESSION_PER_FIRM, OE_DIALECT_NEGOTIATION}` |
| `market.features.auxiliary-channels`  | list of enum names | Subset of `{DROP_COPY, ADMIN_FIX, ADMIN_REST}`. Today's `market.drop-copy.enabled` and `market.admin.{fix,rest}.enabled` are the deprecation aliases |

**Boot-time validation.** `MarketConfigValidator` enforces inter-feature dependency rules (e.g. `INCREMENTAL ⇒ SNAPSHOT`, `MASS_QUOTE ⇒ RFQ`, `LULD_STATUS ⇒ SECURITY_STATUS`) at startup. The full dependency-rule table is in [Feature 034 requirements.md §4](../features/034-feature-catalog/requirements.md). Violations are FATAL with a one-sentence remediation.

**Deprecation aliases.** The legacy single-concern toggles (`market.rfq.enabled`, `market.drop-copy.enabled`, `market.market-data.incremental.enabled`, `market.admin.fix.enabled`, `market.admin.rest.enabled`) remain accepted for one release cycle. At config-binding time they are mapped onto the corresponding catalog entries with a startup WARN. Conflicts with explicit catalog membership are FATAL.

**Future feature additions.** New catalog values are added as enum constants in `market-api`. Each constant carries a `FeatureStatus` of `IMPLEMENTED` or `UNIMPLEMENTED("T-NNNN")`. Configs may enable an `UNIMPLEMENTED` value; doing so emits a startup WARN and rejects inbound messages identically to the disabled path. Future feature tasks (T-0025–T-0035) flip the `FeatureStatus` from `UNIMPLEMENTED` to `IMPLEMENTED` as a one-line change in the relevant enum.

**Restart-only in v1.** Catalog values are part of `MarketProperties` (the static-baseline tier of [ADR 015](decisions/015-config-service.md)) and are not runtime-mutable. Changes require a coordinated restart of every process in the deployment.

---

## 6. Transport × Codec Matrix

See §2 "Topology-to-Transport Mapping" for the normative constraint on which `market.transport.type` values are valid for each topology.

| Transport | Binary codec | Text codec | Notes |
|-----------|-------------|------------|-------|
| In-Process | N/A | N/A | No encoding; objects passed by reference; no persistence |
| Socket | ✓ | ✓ | Text codec recommended for debugging |
| High-Perf (IPC/UDP) | ✓ | ✗ | Requires fixed-size binary frames |
| Durable (persisted) | ✓ | ✗ | Memory-mapped log; always binary; Topology B/C only |

---

## 7. Requirements Reference

### Deployment & Transport

| ID | Requirement |
|----|-------------|
| T-01 | Every boundary between layers (session↔sequencer, sequencer↔matching via SequencerLog, matching↔market-data, matching↔audit) is crossed via a `Transport` interface or the sequencer log; business logic has no direct dependency on the transport implementation |
| T-02 | Three transport implementations are provided: in-process ring buffer, TCP socket, and high-performance shared memory |
| T-03 | Deployment topology is selected entirely by configuration; no code changes are required to move between topologies |
| T-04 | In the single-process topology (Topology A) all layers share one process; N-03 (allocation-free critical path) does not apply because the critical path inherits the allocation profile of the weakest component; allocation-free optimizations in the matching engine are retained on a best-effort basis; Topology A is intended for development, testing, and simulation |
| T-05 | In the multi-process single-machine topology each layer runs in its own process; socket or high-performance transport connects them |
| T-06 | In the multi-machine topology session, matching, and market-data processes may run on different hosts |
| T-07 | Multiple session-layer instances may run in parallel and route orders to the correct matching process based on instrument-to-process mapping in config |
| T-08 | Multiple matching-engine processes may run in parallel, each owning a disjoint set of instruments; instrument-to-process (and instrument-to-sequencer) assignment is static |
| T-14 | The sequencer is the sole writer of the durable command log; the matching layer (primary and standby) reads from it exclusively via `SequencerLogTransport` |
| T-15 | In Topology B/C an active-passive standby matching process continuously tails the sequencer log; handoff is coordinated by a lease and does not require sequencer participation |
| T-09 | Commands sent to the matching layer carry only the fields required for matching; all session-level data is retained by the session layer |
| T-10 | Encoding is a separate concern from transport, governed by a `Codec` interface; codec and transport are independently configurable |
| T-11 | Two codec implementations: binary (zero-copy, allocation-free, production default) and human-readable (for debugging and development) |
| T-12 | In the single-process topology no codec is used; in-process transport passes object references directly |
| T-13 | The session layer is responsible for the full round-trip translation: protocol message → minimal command (outbound) and event → full execution report (inbound), using a local order-context store keyed on internal order identity |

### Configuration

| ID | Requirement |
|----|-------------|
| C-01 | All `market.*` configuration is loadable from either a file or a SQL database; the source is selected by `market.config.source`; all runtime behaviour is identical regardless of source |
| C-02 | When the JDBC source is selected, scalar properties are read from a key-value table, instruments from a dedicated table, and per-session configuration from session tables; the schema is managed by migrations applied at startup |
| C-03 | Each FIX session has individual configuration for: heartbeat interval, cancel-on-disconnect behaviour, and an optional allowlist of permitted instruments |
| C-04 | Configuration is loaded once at startup; live reload of running config is out of scope for v1 |

---

## 8. Open Design Items

Items that are architecturally identified but not yet designed or implemented.
Each item has a brief description and a rationale for why it matters.

### OD-1: Instrument Groups

**Status:** Designed (2026-04-30) — see [Feature 033](../features/033-instrument-groups/_index.md) and [ADR 016](decisions/016-instrument-groups.md). Implementation tracked under task T-0006. Per-instrument overrides exist (trading schedule, RFQ dealer lists, price bands); the group tier is not yet implemented.

**What it is.** An intermediate grouping layer between the global configuration
and individual instruments. Each instrument belongs to exactly one group; the
group carries configuration that all its instruments share:

- Trading schedule (open/close/auction times)
- RFQ dealer allowlists
- Circuit breaker parameters
- Price band width and reference
- Session-type eligibility (order-entry, RFQ, or both)
- Tick size and lot size

**Why it matters.**

1. **Operational scale.** Production venues trade thousands of instruments.
   Configuring schedules, dealer lists, and risk parameters per-instrument
   is unmanageable. Every major exchange (Xetra, Euronext, LSE, CME) uses
   instrument groups ("Trading Models" in Xetra, "Trading Groups" in
   Euronext, "Product Groups" in CME) as the unit of configuration.

2. **Regulatory consistency.** MiFID II and equivalent regimes require
   consistent treatment of instruments within an asset class. Per-instrument
   configuration makes it easy to accidentally apply different rules to
   similar instruments; grouping enforces uniformity.

3. **Current workaround.** The `trading-schedule.overrides` list and the
   `instruments[].rfq.dealers` list are per-instrument overrides that
   simulate groups. This works for the 2-instrument test configuration but
   does not scale.

**Proposed YAML schema (future):**

```yaml
market:
  instrument-groups:
    - name: "US Large Cap Equities"
      trading-schedule:
        opening-auction-collecting: "09:25"
        opening-auction-uncrossing: "09:30"
        closing-auction-collecting: "16:25"
        closing-auction-uncrossing: "16:30"
      rfq:
        dealers: [CLIENT2, CLIENT3]
      circuit-breaker:
        enabled: true
        threshold-bps: 500
      instruments: [1, 2, 3]   # AAPL, MSFT, GOOG
    - name: "ETFs"
      trading-schedule:
        opening-auction-collecting: "09:15"
        opening-auction-uncrossing: "09:30"
      rfq:
        dealers: [CLIENT2]
      intraday-auctions:
        - time: "12:00"
          collecting-duration-seconds: 120
      instruments: [100, 101]
```

**Dependency on existing features.** The instrument-group concept is a
prerequisite for:
- Scalable RFQ dealer configuration (Feature 011)
- Per-group trading schedules (Feature 016)
- Per-group circuit breaker parameters (Feature 016)
- Per-group risk limits (Feature 018)

**Implementation notes.** The `InstrumentRegistry` already stores
per-instrument config; adding a `groupId` field and a `GroupRegistry` that
maps groupId to shared config is the natural extension. The per-instrument
override mechanism remains for exceptions within a group.

See also: [`docs/remaining-work.md`](../../remaining-work.md) for the
full list of open items.
