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
    ML->>SL: SPSC (aggressor)
    ML->>FCR: SPSC (resting) — session thread
    ML->>MDL: off-path queue
    SL->>FCA: ExecType=Fill
    FCR->>FCR: ExecType=Fill
```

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

### 3.4 Stop Order Activation

All within the Matching Layer, on a single thread — no cross-thread communication:

```mermaid
graph TD
    A["MatchingEngine produces fill"]
    B["OrderManager records last trade price"]
    C["StopList.checkTriggers(lastPx)"]
    D["For each triggered stop:\ncreate synthetic command (Market or Limit)\nsubmit back to MatchingEngine (same thread, direct call)\nmay produce further fills (cascade)\nall fills enqueued to SPSC / off-path queues normally"]

    A --> B
    B --> C
    C --> D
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

Buffer ownership: the matching thread claims a pre-allocated `DirectBuffer` from a per-instrument pool (`SpscArrayQueue`), writes the depth snapshot, and enqueues the reference. The market-data consumer reads it, updates `DepthCache`, publishes to subscribers, then releases the buffer back to the pool. If the pool is exhausted, the event is dropped and an overflow counter is incremented (slow-consumer backpressure). The pool model (not single-slot) preserves every event in FIFO order, required for future incremental feed support. See [../../features/006-market-data/design.md](../../features/006-market-data/design.md).

### 3.7 Crash Recovery (startup, Topology B/C)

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
        sessLayer["Session Layer\nreceives 'recovery complete' signal\nbegin accepting Logon requests"]

        SL_snap --> WS
        WS --> SLR
        SLR --> sessLayer
    end
```

Notes:
- The sequencer may resume accepting and logging new commands before the matching process finishes recovery; those commands accumulate in the log and are applied by the matching process as it catches up
- During replay, events are not re-published to the session layer (clients are not connected yet); the event log is not re-written for replayed commands
- The session layer's order-context store is rebuilt in parallel by replaying its own log; if the log is incomplete, the store starts partial and clients must re-query open orders

### 3.8 Periodic Snapshot

All within the Matching Layer, on a dedicated background thread — does not interrupt the matching thread:

```mermaid
graph TD
    SW["SnapshotWriter\n(background thread, periodic interval)"]
    requestTail["request current command-log tail position → T"]
    perInstrument["For each instrument:\nserialize order book (all resting orders with price, qty, identity, time priority)\nserialize stop list (trigger price, order identity, order type, limit price if applicable)\nwrite to snapshot file: header(instrumentId, T) + order data\natomically rename temp file → live snapshot file"]
    notifyTrim["After all instruments written:\nnotify log-trimming job: all command-log segments ending before T are safe to delete"]

    SW --> requestTail
    requestTail --> perInstrument
    perInstrument --> notifyTrim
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
    participant AU as Audit Consumer
    participant SS as Snapshot Scheduler
    participant LOG as Async Log Appender

    Op->>SL: SIGTERM / shutdown signal
    Note over SL: 1. Close FIX acceptor port (no new Logons)
    SL->>SL: Send FIX Logout to all sessions<br/>trigger cancel-on-disconnect for each session
    Note over GTD: 2. Stop GTD Expiry Monitor<br/>(no new Cancel commands injected)
    Note over SL: 3. Wait for all session threads to finish<br/>encoding their final commands<br/>(MPSC inbound queue drained)
    SL->>SEQ: MPSC queue fully drained
    Note over SEQ: 4. Sequencer drains and flushes Chronicle Queue log<br/>(Topology B/C) signals matching layer
    Note over ML: 5. Matching threads process all remaining<br/>sequenced commands to exhaustion<br/>Enqueue final BookChanged and audit events
    Note over ML: 6. Wait for all outbound SPSC queues to drain<br/>(all ExecutionReports delivered to session threads)
    Note over SL: 6a. ReferencePriceStore.persist(lastTradePriceCache)<br/>(writes current reference prices to durable storage,<br/>runs after all fills processed — cache is fully up to date)
    ML->>MD: off-path queue fully drained
    ML->>AU: off-path queue fully drained
    Note over MD: 7. Market Data Consumer drains BookChanged queue<br/>flushes DepthCache. closes Chronicle Queue tailer
    Note over AU: 8. Audit Consumer drains audit event queue<br/>writes remaining fill records<br/>advances and persists AuditEventLogWatermark
    Note over SS: 9. Snapshot Scheduler takes a final snapshot<br/>(records clean checkpoint. log-trim candidate emitted)
    Note over LOG: 10. Async Log Appender drains internal ring buffer<br/>flushes all pending structured log entries
    Note over Op: Process exits cleanly
```

**Key ordering rules:**

- The GTD Expiry Monitor must stop before session threads finish, so no new Cancel commands are injected after the MPSC queue is declared drained.
- Matching threads must fully drain before the Market Data Consumer and Audit Consumer are stopped; off-path queues may still contain events at the point matching threads signal done.
- The Snapshot Scheduler's final snapshot runs after matching threads have drained, guaranteeing the snapshot reflects a fully settled book state.
- The Async Log Appender drains last — structured log entries from every prior step (including the watermark advance) are flushed before exit.

**Topology A (single process):** all layers share one JVM; in-process queues (no Chronicle Queue); the same drain sequence applies but steps 4 and 9 are no-ops (no sequencer thread; snapshot optional).

**Topology B/C (multi-process):** each process shuts down independently. The matching layer process follows steps 4–9; session and audit processes follow their respective subset. Chronicle Queue persistence means the audit consumer can always catch up after a restart even if it exits before fully draining (watermark-based recovery — see §3.13).

---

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
- The GTD monitor uses the same MPSC inbound queue as FIX client session threads; no special priority or dedicated channel.
- If the client has disconnected by the time the expiry fires, the `ExecutionReport` is routed to the audit queue only (same behaviour as cancel-on-disconnect).
- On session layer restart (Topology B/C crash recovery): the `GtdExpiryMonitor` rebuilds its priority queue from `OrderContextStore` during event-log catch-up; orders whose `expireAt` has already passed are expired immediately on recovery.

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
    Note over SL: pre-trade checks (RF-1..RF-6)<br/>encode RfqCommand(OPEN)<br/>add rfqId to ActiveRfqSet
    SL->>RFQSEQ: enqueue RfqCommand
    Note over RFQSEQ: assign seq#<br/>append to RFQ log
    Note over RFQE: create RfqSession<br/>start window timer<br/>select invited dealers
    RFQE->>D1: QuoteStatusReport (35=AI, QuoteStatus=16 Active — invited)
    RFQE->>D2: QuoteStatusReport (35=AI, QuoteStatus=16 Active — invited)
    D1->>SL: Quote (35=S, QuoteType=1 Tradeable)
    SL->>RFQSEQ: enqueue RfqCommand(QUOTE_RECEIVED)
    Note over RFQE: validate, store quote in RfqSession
    RFQE->>D1: QuoteStatusReport (35=AI, QuoteStatus=0 Accepted)
    D2->>SL: Quote (35=S, QuoteType=1 Tradeable)
    SL->>RFQSEQ: enqueue RfqCommand(QUOTE_RECEIVED)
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
        mdc["In Topology B/C: tails Chronicle Queue BookChanged log (Topology B) or Aeron stream (Topology C) via BookChangedLogTransport\nIn Topology A: drains in-memory off-critical-path queue\nUpdates DepthCache, triggers SnapshotPublisher if lease is held"]
    end

    subgraph auditConsumer["Thread: Audit Consumer (single)"]
        ac["In Topology B/C: tails Chronicle Queue event log per shard from last watermark position\nIn Topology A: drains in-memory off-critical-path queue\nWrites trade records, bridges to async logger, advances AuditEventLogWatermark after each commit"]
    end

    subgraph snapshotScheduler["Thread: Snapshot Scheduler (periodic background)"]
        ss["Wakes at configured snapshot interval\nSerialises order book + stop list per instrument to disk\nRecords command-log tail position in snapshot header\nNotifies log-trimming job after all instruments snapshotted\nNot created in Topology A"]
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
    match -->|"snapshot trigger"| ss
    rfqc -->|"SPSC"| soe
```

### 4.1 Queue Overflow / Backpressure Policies

Each in-memory queue has an explicit overflow policy. The `BookChanged` buffer pool policy is documented in §3.6; the remaining four queues are specified below.

| Queue | Type | Producer → Consumer | Overflow Policy |
|-------|------|---------------------|-----------------|
| Inbound command queue | `MpscArrayQueue` | Session threads → Sequencer (Topo B/C) or Matching (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled — internal queue full")` back to the client. The rejection is counted via `queue.inbound.overflow` metric. |
| Per-session outbound queue | `SpscArrayQueue` | Matching thread → owning session thread | **Fail-fast assertion**: the queue must be sized to hold the maximum possible events a single matching cycle can produce (bounded by book depth × sessions). If `offer()` returns `false`, this indicates a sizing bug — the system logs an error, increments `queue.outbound.overflow` metric, and terminates the session with a FIX Logout. In correctly sized deployments this condition never occurs. |
| Audit queue (Topology A) | `SpscArrayQueue` | Matching thread → Audit consumer | **Drop + increment counter**: audit is off-critical-path. If `offer()` returns `false`, the event is dropped and `queue.audit.overflow` is incremented. The audit consumer can recover dropped events from the matching-layer event log on next restart (watermark-based catch-up). |
| RFQ command queue | `MpscArrayQueue` | RFQ session threads → RFQ Sequencer (Topo B/C) or RFQ Engine (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `BusinessMessageReject (35=j)` with `BusinessRejectReason=4 (Application not available)` and `Text="RFQ queue full"` back to the client. The rejection is counted via `queue.rfq.overflow` metric. |

---

## 5. Configuration Schema

> Schema structure only (what keys exist and what they control). YAML/SQL examples and binding mechanics are in [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md) and [../../tech-design/reference/build-and-test.md](../../tech-design/reference/build-and-test.md).

### 5.1 Bootstrap (always from file)

Always read from the static configuration file regardless of config source:

| Key | Type | Description |
|-----|------|-------------|
| `market.config.source` | enum | `YAML` or `JDBC` — selects where all `market.*` config is loaded from |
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
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` (reject order with `OrdRejReason=99`) or `ALLOCATE` (fall back to heap allocation with warning); default `REJECT` |
| `market.sharding.shard-count` | integer | Number of matching shards; each shard gets its own matching thread(s) and sequencer instance (Topology B/C); default `1` |

### 5.2.1 Instrument-to-Shard Mapping

`SessionDispatcher` routes each command to the correct matching shard by instrument. The mapping is configured per-instrument via `shard-id` in the instrument config block (§5.5). If `shard-id` is absent, the instrument is assigned to shard `instrumentId % market.sharding.shard-count`.

### 5.3 Order Entry and Market Data

| Key | Type | Description |
|-----|------|-------------|
| `market.order-entry.port` | integer | FIX order-entry acceptor port |
| `market.order-entry.default-heartbeat-interval` | integer | Default heartbeat interval (seconds) |
| `market.market-data.port` | integer | FIX market-data acceptor port (separate from order entry) |
| `market.market-data.depth` | integer | Price levels per side in each snapshot; default 1 = top of book only; positive integer |
| `market.market-data.pool-size` | integer | Number of pre-allocated `DirectBuffer` entries in the per-instrument `BookChanged` buffer pool; must be ≥ 2; default `4` |
| `market.session.max-count` | integer | Maximum number of concurrent FIX session connections; absent = unlimited |
| `market.session.store-type` | enum | `FILE` or `MEMORY`; `FILE` required for Topology B/C message resend (gap-fill); default `FILE` |
| `market.session.store-path` | string | Directory for QFJ message store files (required when `store-type=FILE`) |
| `market.session.log-path` | string | Directory for QFJ session log files |
| `market.session.quiescence.min-quiet-seconds` | integer | Duration all quiescence conditions must hold before graceful shutdown is triggered; default 5 |
| `market.session.quiescence.max-wait-seconds` | integer | Maximum time to wait for quiescence; 0 = unlimited; default 300 |
| `market.session.quiescence.timeout-action` | enum | `ALERT` (emit alert and continue waiting) or `FORCE` (proceed with logout immediately after timeout); default `ALERT` |
| `market.session.reference-price.store-type` | enum | `NONE` (default), `FILE`, `JDBC`; selects reference price persistence backend; independent of `market.persistence.enabled`; active in all topologies |
| `market.session.reference-price.file-path` | string | File path for reference price storage (required when `store-type=FILE`); format: CSV with one row per instrument |

When `store-type=JDBC`, the existing `market.config.datasource.*` connection is reused; a Flyway migration adds the `market_reference_prices` table. Reference prices are persisted at market close and graceful shutdown, and loaded into `LastTradePriceCache` at startup before event-log catch-up (see §3.7). See [ADR 012](decisions/012-reference-price-persistence.md).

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
| `tick-size` | integer | Minimum price increment (fixed-point × 10,000); always required |
| `min-price` | integer | Optional lower price bound |
| `max-price` | integer | Optional upper price bound |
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
| `heartbeat-interval` | integer | Overrides the global default |
| `cancel-on-disconnect` | boolean | Cancel all orders on logout |
| `allowed-instruments` | list or `"*"` | Permitted instrument symbols; `"*"` = all |

### 5.7 Transport and Codec

| Key | Type | Description |
|-----|------|-------------|
| `market.transport.type` | enum | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.codec.type` | enum | `SBE` (production binary), `TEXT` (human-readable); ignored for `IN_PROCESS` |

### 5.8 Lease Management

Governs the matching-layer and RFQ-layer primary/standby lease in Topology B/C. Ignored in Topology A (lease is always held by the sole process).

| Key | Type | Description |
|-----|------|-------------|
| `market.lease.type` | enum | `IN_MEMORY` (Topology A) or `ETCD` (Topology B/C); defaults to `IN_MEMORY` when `market.topology = SINGLE_PROCESS`, `ETCD` otherwise |
| `market.lease.etcd.endpoints` | list | etcd endpoint URLs, e.g. `["http://localhost:2379"]`; single entry for Topology B, multiple for Topology C cluster |
| `market.lease.etcd.lease-key` | string | etcd key used for the lease, namespaced by shard, e.g. `market/matching/lease/shard-0` |
| `market.lease.etcd.ttl-seconds` | integer | Lease TTL; how long the standby waits before taking over after a primary crash; default 10 |
| `market.lease.etcd.heartbeat-interval-seconds` | integer | How often the primary renews the lease; must be ≤ `ttl-seconds / 2`; default 3 |
| `market.rfq.lease.etcd.lease-key` | string | Separate etcd key for the RFQ-layer lease, e.g. `market/rfq/lease/shard-0`; independent of the matching-layer lease key |
| `market.marketdata.lease.etcd.lease-key` | string | Separate etcd key for the market data layer lease, e.g. `market/marketdata/lease`; independent of matching and RFQ lease keys |

### 5.9 Metrics, Persistence

| Key | Description |
|-----|-------------|
| `market.metrics.enabled` | Toggle all hot-path metrics and the reporting thread |
| `market.metrics.reporting-interval-seconds` | How often the metrics reporter runs |
| `market.metrics.latency-sample-rate` | Sample every Nth command for latency measurement |
| `market.metrics.latency-window-size` | Sliding-window size (number of samples) |
| `market.persistence.enabled` | Must be true for Topology B/C |
| `market.persistence.command-log-dir` | Directory for command log files |
| `market.persistence.event-log-dir` | Directory for event log files |
| `market.persistence.order-context-log-dir` | Directory for session-layer context log |
| `market.persistence.snapshot-dir` | Directory for order book snapshots |
| `market.persistence.snapshot-interval-seconds` | How often snapshots are taken |
| `market.persistence.audit-log-retention-days` | Independent retention for audit/event log |
| `market.market-data.book-changed-log-dir` | Directory for the `BookChanged` Chronicle Queue log (Topology B only; not applicable in Topology A or C) |

### 5.10 RFQ Engine

All `market.rfq.*` keys are ignored when `market.rfq.enabled=false`.

| Key | Type | Description |
|-----|------|-------------|
| `market.rfq.enabled` | boolean | Enable the RFQ engine and its FIX 4.4 acceptor; default `false` |
| `market.rfq.fix-port` | integer | FIX 4.4 RFQ acceptor port (separate from the order entry port) |
| `market.rfq.quote-window.default-type` | enum | Default window strategy: `TIMER`, `MIN_DEALER`, `REQUESTER_CLOSE`, `FIRST_RESPONSE` |
| `market.rfq.quote-window.timer-seconds` | integer | Window duration for `TIMER` strategy (seconds) |
| `market.rfq.quote-window.max-timer-seconds` | integer | Hard cap on requester-supplied `ExpireTime` (tag 126); requester values above this are silently capped |
| `market.rfq.quote-window.min-dealer-count` | integer | Number of `ACTIVE_TRADEABLE` dealer quotes that trigger early window close for `MIN_DEALER` strategy |
| `market.rfq.quote-type.require-dealer-specification` | boolean | If `true`, a `Quote` (35=S) omitting `QuoteType` (tag 537) is rejected; default `false` |
| `market.rfq.quote-type.default` | enum | Default `QuoteType` applied when absent and not required: `INDICATIVE` or `TRADEABLE`; default `TRADEABLE` |
| `market.rfq.quote-selection.strategy` | enum | Quote ranking strategy: `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, or `WEIGHTED`; selected at startup; requires restart to change |
| `market.rfq.anonymization.strategy` | enum | Dealer identity disclosure: `FULL_DISCLOSURE`, `ANONYMOUS`, or `POST_TRADE`; selected at startup; requires restart to change |
| `market.rfq.execution-mode` | enum | `EXPLICIT` (requester sends `HIT_LIFT`) or `AUTO_BEST` (auto-execute top quote at window close) |
| `market.rfq.allow-dealer-quote-update` | boolean | Whether dealers may submit a second `Quote` replacing the first; default `true` |
| `market.rfq.allow-negotiation` | boolean | Enable single-round counter-quote negotiation; default `false` |
| `market.rfq.negotiation-timeout-seconds` | integer | Seconds the engine waits for a dealer counter-response; `0` = disabled (window timer is sole backstop); default `0` |
| `market.rfq.selection-timeout-seconds` | integer | Seconds the requester may hold `QUOTES_PRESENTED` before forced expiry; `0` = disabled; default `0` |
| `market.rfq.quantity-matching` | enum | Quote-vs-request quantity policy: `EXACT` (quoted qty must equal requested qty), `DEALER_QUANTITY` (execute at quoted qty), `MINIMUM` (execute at `min(quotedQty, requestedQty)`); default `EXACT` |
| `market.rfq.done-away-notification` | boolean | Notify non-selected dealers via `QuoteResponse(DONE_AWAY)` on trade execution; default `false` |
| `market.rfq.max-dealers` | integer | Maximum number of dealers that may be invited to a single RFQ; absent = unlimited; operators should set this to bound quote collection latency (recommended: 5–10) |
| `market.rfq.max-concurrent-rfqs` | integer | Pool size for `RfqProcessor` instances; bounds concurrent active RFQs; `QuoteRequest` rejected when pool is exhausted; default `1024` |

> **Strategy selection is startup-only.** The quote window strategy (`market.rfq.quote-window.default-type`), quote selection strategy (`market.rfq.quote-selection.strategy`), and anonymization strategy (`market.rfq.anonymization.strategy`) are injected once at application startup by the `market-app` wiring class. Swapping a strategy requires only a config change and a process restart — no code changes are needed (SC-16). Live strategy swap without restart is not supported.

---

## 6. Transport × Codec Matrix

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
