# Electronic Market — Runtime View

> Dynamic scenarios, data flows, and sequence diagrams. For Java class names and implementation details, see [../../tech-design/reference/java-conventions.md](../../tech-design/reference/java-conventions.md) and [../../tech-design/reference/framework-patterns.md](../../tech-design/reference/framework-patterns.md).

---

## 1. Key Scenarios

### Scenario 1: New Limit Order (no match)

**Trigger:** FIX Client sends `NewOrderSingle`
**Outcome:** Order rests on the book; client receives `ExecType=New`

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

### Scenario 2: New Limit Order (full match)

**Trigger:** FIX Client (aggressor) sends `NewOrderSingle` that matches a resting order
**Outcome:** Both sides receive `ExecType=Fill`; market data updated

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

### Scenario 3: Order Cancel

**Trigger:** FIX Client sends `OrderCancelRequest`
**Outcome:** Order removed from book; client receives `ExecType=Cancelled`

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

### Scenario 4: Stop Order Activation

**Trigger:** A fill produces a last trade price that triggers a stop order
**Outcome:** Synthetic command submitted to matching engine on same thread; may cascade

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

### Scenario 5: Cancel-on-Disconnect

**Trigger:** FIX Client disconnects or sends Logout
**Outcome:** All orders for the session are cancelled; events routed to audit only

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

### Scenario 6: Market Data Subscription

**Trigger:** Market data subscriber sends `MarketDataRequest(V)`
**Outcome:** Subscriber receives initial snapshot and subsequent updates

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

Buffer ownership: the matching thread claims a pre-allocated `DirectBuffer` from a per-instrument pool (`SpscArrayQueue`), writes the depth snapshot, and enqueues the reference. The market-data consumer reads it, updates `DepthCache`, publishes to subscribers, then releases the buffer back to the pool. If the pool is exhausted, the event is dropped and an overflow counter is incremented (slow-consumer backpressure). The pool model (not single-slot) preserves every event in FIFO order, required for future incremental feed support. See [Feature 006 design](../features/006-market-data/design.md).

### Scenario 7: IOC Order — Partial Fill Path

**Trigger:** FIX Client sends `NewOrderSingle (TIF=IOC)`
**Outcome:** Order sweeps available levels, fills what it can, cancels remainder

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

### Scenario 8: FOK Order — Full Fill vs. No Fill

**Trigger:** FIX Client sends `NewOrderSingle (TIF=FOK)`
**Outcome:** Either full fill or cancellation — no partial fills, no resting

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

### Scenario 9: GTD Order Expiry

**Trigger:** GTD order's `ExpireDate` / `ExpireTime` is reached
**Outcome:** Order cancelled via synthesised Cancel command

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

### Scenario 10: RFQ End-to-End Flow

**Trigger:** Requester sends `QuoteRequest (35=R)` on the RFQ FIX port
**Outcome:** Quote collection, selection, and cross-trade execution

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

### Scenario 11: Periodic Snapshot

**Trigger:** Configured snapshot interval elapses
**Outcome:** Order book + stop list serialised to disk with command-log position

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

### Scenario 12: Graceful Shutdown Drain Order

**Trigger:** Operator `SIGTERM`, Spring `ApplicationContext.close()`, or planned update
**Outcome:** All in-flight commands and events drained; downstream consumers reach consistent state before process exit

Graceful shutdown follows a strict drain sequence to ensure no in-flight commands or events are lost and all downstream consumers reach a consistent state before the process exits.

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

**Topology B/C (multi-process):** each process shuts down independently. The matching layer process follows steps 4–9; session and audit processes follow their respective subset. Chronicle Queue persistence means the audit consumer can always catch up after a restart even if it exits before fully draining (watermark-based recovery — see [deployment-view.md](deployment-view.md) §4 for recovery details).

## 2. Data Flow

See the scenario diagrams above for the primary data flows through the system. The authoritative threading model and queue descriptions are below.

## 3. Threading Model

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

### 3.1 Queue Overflow / Backpressure Policies

Each in-memory queue has an explicit overflow policy. The `BookChanged` buffer pool policy is documented in Scenario 6 (Market Data Subscription); the remaining four queues are specified below.

| Queue | Type | Producer → Consumer | Overflow Policy |
|-------|------|---------------------|-----------------|
| Inbound command queue | `MpscArrayQueue` | Session threads → Sequencer (Topo B/C) or Matching (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled — internal queue full")` back to the client. The rejection is counted via `queue.inbound.overflow` metric. |
| Per-session outbound queue | `SpscArrayQueue` | Matching thread → owning session thread | **Fail-fast assertion**: the queue must be sized to hold the maximum possible events a single matching cycle can produce (bounded by book depth × sessions). If `offer()` returns `false`, this indicates a sizing bug — the system logs an error, increments `queue.outbound.overflow` metric, and terminates the session with a FIX Logout. In correctly sized deployments this condition never occurs. |
| Audit queue (Topology A) | `SpscArrayQueue` | Matching thread → Audit consumer | **Drop + increment counter**: audit is off-critical-path. If `offer()` returns `false`, the event is dropped and `queue.audit.overflow` is incremented. The audit consumer can recover dropped events from the matching-layer event log on next restart (watermark-based catch-up). |
| RFQ command queue | `MpscArrayQueue` | RFQ session threads → RFQ Sequencer (Topo B/C) or RFQ Engine (Topo A) | **Reject**: the session thread receives a `false` return from `offer()`; it sends `BusinessMessageReject (35=j)` with `BusinessRejectReason=4 (Application not available)` and `Text="RFQ queue full"` back to the client. The rejection is counted via `queue.rfq.overflow` metric. |

## 4. Error and Recovery Flows

Recovery flows are documented in the [deployment-view.md](deployment-view.md) since they are topology-dependent:

- **Crash Recovery (startup, Topology B/C)** — see [deployment-view.md](deployment-view.md) §4
- **Matching-Layer Rolling Update** — see [deployment-view.md](deployment-view.md) §4
- **RFQ-Engine Rolling Update** — see [deployment-view.md](deployment-view.md) §4
- **Market Data Layer Rolling Update** — see [deployment-view.md](deployment-view.md) §4
- **Session Layer Recovery and Rolling Update** — see [deployment-view.md](deployment-view.md) §4
- **Audit Layer Recovery** — see [deployment-view.md](deployment-view.md) §4
