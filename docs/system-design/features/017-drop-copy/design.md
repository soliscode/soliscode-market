# Feature 017 — Drop Copy: Design

## Summary

Drop copy provides read-only FIX sessions that receive `TradeCaptureReport` (MsgType=AE) messages for every fill involving a firm. The architecture adds three components: (1) a `DropCopyAcceptor` on a dedicated port (port C) that accepts drop copy FIX sessions and rejects any order-entry or market data messages; (2) a `DropCopyDispatcher` that maps `firmId → active drop copy sessions` and fans out TradeCaptureReports asynchronously via per-session SPSC queues; (3) a `TradeCaptureReportBuilder` that constructs FIX 4.4 TradeCaptureReport messages from fill events, carrying both sides of each trade.

Only fills trigger drop copy. Order lifecycle events (New, Cancel, Replace, Rejected) and OrderCancelReject messages are not sent to drop copy sessions.

## As built (T-0606, ADR 064)

[ADR 064](../../system/decisions/064-drop-copy-from-the-output.md) replaces the queue-based design below. Where
this file still names `DropCopyDispatcher`, the SPSC queues, the consumer thread, `TradeIdGenerator` or the
FileStore, read this section instead; the rest (the report's format, the BusinessMessageReject rules, the session
configuration, RFQ's reports) stands.

- **From the output.** A trade is the two fill records of one command with the same fill id, paired whatever their
  firms (`DropCopyPairer`); the first is the aggressor's, and in an auction the buy leg. The engine writes each
  side's `ClOrdID`, `ExecInst` flags, firm and execution time into its fill record, so the pairing reads nothing
  from `OrderContextStore`. Account is sent by name for a registered account only.
- **Where it runs.** On a matching cluster, in the `drop-copy` role (`DropCopyRoleConfiguration`,
  `DropCopyRoleReader` in `market-app`): a process with no order-entry sessions that reads every shard's output
  from followers (ADR 063 rule 1), serves one partition of firms on its own port, and runs as two instances that
  both serve. It accepts Logons, and reports ready, only once its reader has caught up with every shard. A gateway
  with drop copy on a cluster is refused at start. Off a cluster, in the session process, fed from the outbound
  poller (`DropCopyConfiguration`); RFQ's trades go in as before.
- **The window, not queues.** `DropCopyWindow` keeps `market.drop-copy.replay-days` trading dates of reports
  (default 2), bounded by one date for every instrument: the earliest current trading date among the
  instruments and the newest earlier dates that have reports, so a weekend is no gap. Each logged-on session has a
  place in it, and one sender thread (`DropCopyService`) sends each session's next reports in turn; a send refused
  for back-pressure is tried again. A session whose place leaves the window is logged out and told how far behind
  it was.
- **Recovery by subscription.** No message store: a session starts at 1 at each Logon, gets a News message
  (35=B) saying what is kept, then its default subscription (the current trading date, or `none`), then the live
  reports. A TradeCaptureReportRequest (35=AD) asks for reports from a start, moved back by the recovery margin,
  and is answered by an AQ; type 1 tags the later reports with its `TradeRequestID`. Reports that may be repeats
  are marked `PossResend=Y`. Sequence-number recovery is T-0611.
- **Ids.** On a cluster 571 and 17 are the first leg's `ExecID` (`VenueIds.execId(incarnation, shard,
  recordNumber)`), the same for every recipient and every send; off a cluster both are the fill id, and an RFQ
  trade's `R` and the trade id. 571 no longer rises one by one.
- **The handler.** `DropCopySessionHandler` (`market-session`) takes a drop-copy session's messages: a
  TradeCaptureReportRequest goes to `DropCopyService`, anything else gets a BusinessMessageReject.
- **Gone:** `DropCopyDispatcher`, `DropCopySessionState`, `DropCopyConsumerThread`, `TradePairingCoordinator`,
  `TradeReportIdGenerator`, `market.drop-copy.queue-size`, `market.drop-copy.store-path`, and the queue metrics.

## Scope

**In scope:**
- Session type distinction (`ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`) in session configuration
- `DropCopyAcceptor` — dedicated QFJ acceptor on port C
- `DropCopyDispatcher` — firm-to-session routing and asynchronous fan-out
- `TradeCaptureReportBuilder` — constructs MsgType=AE with NoSides repeating group
- Per-session SPSC queue for drop copy delivery isolation
- QFJ FileStore for gap-fill on reconnect
- Logon gating (recovery-complete gate)
- BusinessMessageReject for unsupported message types
- Metrics (delivered, queued, queue-full counters)

**Out of scope:**
- ~~Drop copy for RFQ trade executions~~ *In scope since T-0307 (Feature 011 RQ-7, ADR 049): one
  TradeCaptureReport per RFQ trade, from the session layer's reader of the RFQ event journal, to
  both firms' drop-copy sessions. See "RFQ trades and the mechanism (T-0307)" below.*
- Filtered drop copy (per-instrument or per-account filtering — all fills for the firm are delivered)
- Drop copy compression or throttling beyond queue-full handling
- Order lifecycle events on drop copy (by design — TradeCaptureReport covers fills only)
- Trade capture batch files (end-of-day CSV/FpML export of trades) — future version; v1 provides real-time FIX drop copy only

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| ExecutionReport copy or TradeCaptureReport? | TradeCaptureReport (MsgType=AE) | Purpose-built for post-trade reporting; carries both trade sides in one message; omits order-lifecycle noise (New, Cancel, Replace); cleaner for compliance, risk, and back-office consumers |
| Separate port or same port as order entry? | Separate port (port C) | Clean isolation: different QFJ `Application` implementation, different session semantics; matches the port A / port B pattern already established |
| How to identify firms? | `firmId` string on session config | Simple, explicit; avoids overloading `SenderCompID` semantics; a firm may have multiple order-entry sessions |
| What triggers a drop copy message? | Fill events only (ExecType=PartialFill or Fill) | TradeCaptureReport is a post-trade message; order lifecycle events are not relevant |
| Both sides in one message? | Yes, via NoSides repeating group | FIX 4.4 standard for TradeCaptureReport; gives the drop copy consumer full trade context |
| Off-critical-path delivery? | Per-session SPSC queue + dedicated consumer thread | Same pattern as market data fan-out; primary session send completes before drop copy fan-out begins |
| Gap-fill on reconnect? | QFJ FileStore per drop copy session | Reuses existing QFJ infrastructure; standard ResendRequest replays stored messages |
| Queue-full handling? | Skip enqueue, increment counter; report already in FileStore | No data loss — FileStore is the durable record; consumer catches up via ResendRequest if needed |

## Implementation Approach

### Component Placement

Drop copy is a **session-layer concern**. It operates entirely within `market-session`:

- `DropCopyAcceptor` is a separate `Application` implementation (alongside `MarketAcceptor` for port A and `MarketDataAcceptor` for port B)
- `TradeCaptureReportBuilder` and `DropCopyDispatcher` are injected into `ExecutionReportBuilder`
- No changes to the matching layer, sequencer, or market data layer

This respects layer isolation: the matching layer produces `MatchingEvent`s; the session layer decides who receives the resulting FIX messages and in what format.

### TradeCaptureReportBuilder

Constructs a FIX 4.4 `TradeCaptureReport` (MsgType=AE) from fill event data. Called by `ExecutionReportBuilder` when a fill event (ExecType=PartialFill or Fill) is processed.

#### Input

The builder receives fill data from both sides of the trade:

| Field | Source |
|-------|--------|
| Fill price | `MatchingEvent.fillPrice` |
| Fill quantity | `MatchingEvent.fillQuantity` |
| Instrument symbol | `OrderContext.instrumentId` → `InstrumentRegistry.getSymbol()` |
| Aggressive side: orderId, clOrdId, side, account, cumQty, leavesQty, ordStatus | Aggressive `OrderContext` (updated by `ExecutionReportBuilder`) |
| Passive side: orderId, clOrdId, side, account, cumQty, leavesQty, ordStatus | Passive `OrderContext` (looked up by passive orderId from `MatchingEvent`) |

#### Output

A QFJ `Message` with:

| Tag | Field | Value |
|-----|-------|-------|
| 35 | MsgType | `AE` |
| 571 | TradeReportID | `TradeIdGenerator.next()` — monotonically increasing long, formatted as string |
| 487 | TradeReportTransType | `0` (New) for normal fills |
| 828 | TrdType | `0` (Regular Trade) |
| 55 | Symbol | Instrument symbol string |
| 32 | LastQty | Fill quantity |
| 31 | LastPx | Fill price (fixed-point converted to decimal) |
| 75 | TradeDate | Current date (YYYYMMDD) |
| 60 | TransactTime | Fill timestamp |
| 17 | ExecID | Execution identity from the matching layer |
| 552 | NoSides | `2` (always two sides) |

NoSides group entry (repeated twice — buy side and sell side):

| Tag | Field | Value |
|-----|-------|-------|
| 54 | Side | `1` (Buy) or `2` (Sell) |
| 37 | OrderID | Server-assigned order identity (orderId as string) |
| 11 | ClOrdID | Client-assigned order identity |
| 1 | Account | Client account (if present; omitted if no account) |
| 14 | CumQty | Cumulative filled quantity for this order |
| 151 | LeavesQty | Remaining open quantity |
| 39 | OrdStatus | `1` (PartiallyFilled) or `2` (Filled) |

#### Accessing Both Sides

The matching layer produces **two fill events per trade**: one for the aggressive order and one for the passive (resting) order. `ExecutionReportBuilder` processes both events and can extract data for both sides. The `TradeCaptureReportBuilder` is called once per trade (not once per side), after both fill events have been processed.

**Implementation approach:** When `ExecutionReportBuilder` processes a fill event for the aggressive side, it stores the fill data temporarily. When it processes the corresponding passive-side fill event (which immediately follows in the event stream, per Feature 001 Rule 7), it invokes `TradeCaptureReportBuilder` with both sides' data. The aggressive fill always precedes the passive fill in the event stream because the matching engine emits aggressive-side events first during a sweep.

#### TradeIdGenerator

A simple `AtomicLong` counter starting at 1. Thread-safe because `TradeCaptureReportBuilder` is called from the session thread. The `TradeReportID` is formatted as a decimal string for the FIX wire.

In multi-process deployments, the counter could be seeded from the sequencer's sequence number to ensure global uniqueness. For single-process, a per-process counter is sufficient since only one matching process exists.

### DropCopyAcceptor

`DropCopyAcceptor` implements QFJ's `Application` interface and owns a separate `SocketAcceptor` on port C.

#### Logon Handling

Same gating as `MarketAcceptor`:
1. **Recovery-complete gate** — reject logon if recovery is incomplete
2. No PendingCancelAll gate (drop copy sessions don't submit orders)

On successful logon:
- Register the session in `DropCopyDispatcher` under its configured `firmId`(s)
- The session becomes eligible to receive TradeCaptureReports

#### Message Handling

`fromApp()` rejects all application-level messages with `BusinessMessageReject`:

| Inbound MsgType | Response |
|------------------|----------|
| D (NewOrderSingle) | BusinessMessageReject, BusinessRejectReason=3, Text="Order entry not supported on drop copy session" |
| F (OrderCancelRequest) | BusinessMessageReject, BusinessRejectReason=3, Text="Order entry not supported on drop copy session" |
| G (OrderCancelReplaceRequest) | BusinessMessageReject, BusinessRejectReason=3, Text="Order entry not supported on drop copy session" |
| V (MarketDataRequest) | BusinessMessageReject, BusinessRejectReason=3, Text="Market data not supported on drop copy session" |
| Any other | BusinessMessageReject, BusinessRejectReason=3, Text="Message type not supported on drop copy session" |

#### Logout / Disconnect

On logout or disconnect:
- Unregister the session from `DropCopyDispatcher`
- No cancel-on-disconnect (no orders to cancel)
- QFJ FileStore retains all sent messages for future ResendRequest

### DropCopyDispatcher

Central component that routes TradeCaptureReports to drop copy sessions.

#### State

```
firmId (String) → List<DropCopySession>
```

Each `DropCopySession` holds:
- `SessionID` — QFJ session identifier
- `SpscArrayQueue<Message>` — bounded queue (capacity = `market.drop-copy.queue-size`)
- `firmId` — the firm this session subscribes to

#### Fan-Out Path

Called by `TradeCaptureReportBuilder` after constructing the report:

```
fanOut(aggressiveFirmId, passiveFirmId, tradeCaptureReport):
    firmIds = deduplicate(aggressiveFirmId, passiveFirmId)  // avoid double-send on self-trade

    for each firmId in firmIds:
        sessions = firmIndex.get(firmId)
        if sessions == null or sessions.isEmpty():
            continue

        for each dcSession in sessions:
            if dcSession.queue.offer(tradeCaptureReport):
                drop_copy_reports_queued.increment(dcSession)
            else:
                drop_copy_queue_full_total.increment(dcSession)
                // Report is NOT lost: written to FileStore by the consumer thread
```

**Self-trade deduplication:** When both sides of a trade belong to the same firm (a self-trade that passed SMP checks), the `deduplicate()` step ensures the firm's drop copy sessions receive exactly one TradeCaptureReport, not two.

#### Consumer Thread

A single dedicated thread drains all drop copy SPSC queues in a round-robin pattern:

```
while running:
    for each dcSession in allSessions:
        message = dcSession.queue.poll()
        if message != null:
            Session.sendToTarget(message, dcSession.sessionID)
            drop_copy_reports_delivered_total.increment(dcSession.firmId)
    if noMessagesPolled:
        LockSupport.parkNanos(...)
```

This is a single thread because drop copy is not latency-sensitive (compliance/risk systems typically tolerate milliseconds of delay). If throughput becomes a concern, the thread pool can be made configurable (similar to market data I/O threads), but a single thread is the initial design.

#### Registration Lifecycle

```mermaid
sequenceDiagram
    participant DCA as DropCopyAcceptor
    participant DCD as DropCopyDispatcher

    Note over DCA: FIX Logon received
    DCA->>DCD: register(sessionID, firmId)
    DCD->>DCD: firmIndex.computeIfAbsent(firmId).add(session)

    Note over DCA: FIX Logout / Disconnect
    DCA->>DCD: unregister(sessionID, firmId)
    DCD->>DCD: firmIndex.get(firmId).remove(session)
```

## Data Flow

```mermaid
sequenceDiagram
    participant ML as Matching Layer
    participant SH as SessionHandler (order-entry)
    participant ERB as ExecutionReportBuilder
    participant QFJ_OE as QFJ Session (port A)
    participant TCRB as TradeCaptureReportBuilder
    participant DCD as DropCopyDispatcher
    participant SPSC as SPSC Queue (per DC session)
    participant QFJ_DC as QFJ Session (port C)
    participant DC as Drop Copy Client

    ML->>SH: MatchingEvent (fill)
    SH->>ERB: translate event
    ERB->>QFJ_OE: sendToTarget(execReport) [aggressive side]
    ERB->>QFJ_OE: sendToTarget(execReport) [passive side]
    ERB->>TCRB: onFill(fillData)
    TCRB->>DCD: fanOut(aggressiveFirmId, passiveFirmId, tradeCaptureReport)
    DCD->>SPSC: enqueue per firm
    Note over SPSC: per DC session queue
    SPSC->>QFJ_DC: sendToTarget(tradeCaptureReport)
    QFJ_DC->>DC: FIX TradeCaptureReport (AE)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Drop copy session disconnects mid-day | Reports stored in QFJ FileStore; replayed via ResendRequest on reconnect | Standard FIX gap-fill mechanism; no data loss |
| Drop copy queue full | Report not enqueued; counter incremented; report in FileStore for ResendRequest | Isolates slow consumers; no blocking of order-entry path |
| Order-entry message on drop copy session | BusinessMessageReject returned | Drop copy is read-only by design |
| No drop copy session for a firm | No fan-out; zero overhead | Graceful no-op when no subscribers configured |

## Open Questions

None

## Session Configuration Extension

The existing session configuration is extended with two fields:

| Field | Type | Required | Default | Description |
|-------|------|----------|---------|-------------|
| `session-type` | enum | No | `ORDER_ENTRY` | `ORDER_ENTRY`, `DROP_COPY`, or `MARKET_DATA` |
| `firm-id` | String | No | null | Firm identifier; required for drop copy fan-out |

### Startup Validation

At startup, `MarketAcceptor` and `DropCopyAcceptor` validate:

1. Every `DROP_COPY` session has a non-empty `firm-id` — fail to start otherwise
2. Every `(SenderCompID, TargetCompID)` pair is globally unique across all session types — fail to start on duplicate
3. If any `DROP_COPY` sessions are configured, `market.drop-copy.port` must be set — fail to start otherwise
4. Warning logged (not fatal) if a `DROP_COPY` session's `firm-id` does not match any `ORDER_ENTRY` session's `firm-id`

## FIX FileStore for Drop Copy Sessions

Each drop copy session has its own QFJ FileStore instance (same `FileStoreFactory` as order-entry sessions, separate directory). This ensures:

1. **Gap-fill on reconnect**: when a drop copy client reconnects after a disconnect, QFJ's standard `ResendRequest` mechanism replays stored messages
2. **Independence from order-entry FileStore**: drop copy session sequence numbers and message stores are completely separate

FileStore path: `market.drop-copy.store-path` (default: `./data/drop-copy-sessions`)

## Interaction with Other Features

| Feature | Interaction |
|---------|-------------|
| **001 — CLOB Matching** | Fill events (one per resting order consumed) are the trigger for TradeCaptureReport generation; Rule 7 (fill event granularity) determines when the builder is invoked |
| **005 — FIX Session** | `SessionConfig` extended with `session-type` and `firm-id`; `MarketAcceptor` unchanged except for config parsing |
| **002 — Order Lifecycle** | `ExecutionReportBuilder` gains `TradeCaptureReportBuilder` + `DropCopyDispatcher` dependencies; invokes on fill events only |
| **008 — Cancel on Disconnect** | CoD-generated Cancelled events are lifecycle events, not fills — they do **not** trigger drop copy |
| **009 — Persistence/Recovery** | On restart, drop copy sessions rely on QFJ FileStore for gap-fill; no separate recovery mechanism needed |
| **011 — RFQ** | As built (T-0307): RFQ trades are copied. The RFQ response poller pairs a trade's two `TRADE_EXECUTED` legs and hands drop copy one record, the requester's side as the aggressor |
| **022 — Trade Bust** | Trade busts produce a TradeCaptureReport with `TradeReportTransType=1` (Cancel); trade corrections produce `TradeReportTransType=2` (Replace) |

## RFQ trades and the mechanism (T-0307)

As built (ADR 049 §6, decided with the user on 2026-11-03 and 04):

- **Every report** carries TrdType (828) 0 and TrdSubType (829), a venue-defined value for its
  mechanism: `market.drop-copy.trd-sub-type.order-book` (default 1) and `.rfq` (default 2); `-1`
  leaves 829 off, and a value below -1 stops the start. TrdMatchID (880) is the id both sides
  share: the order-book fill id, or the RFQ trade id; 0 (an auction fill) leaves it off.
- **An RFQ report** also carries SecondaryExecID (527), the trade id, as both of the trade's
  ExecutionReports do. Its sides' OrderIDs are `R<n>-1` (requester) and `R<n>-2` (dealer), its
  ClOrdIDs and Accounts those of the ExecutionReports, its TransactTime the time the trade
  executed.
- **TradeReportID (571)** stays one counter for every report of both mechanisms (Rule DC-13). The
  earlier plan to put the RFQ trade id there was revised, since it would have made 571 fall.
  *T-0606 replaced the counter:* an RFQ trade's 571 is `R` and its trade id ("As built (T-0606, ADR 064)").
- **Held sessions** (Rule DC-7): every configured `DROP_COPY` session has a held subscription from
  start-up, so reports queue for it before its first logon; its logon binds the subscription and
  flushes the queue; a clean logout keeps the queue for the next logon. The test reset holds them
  again. A session added at runtime is held from its first logon.
  *T-0606 removed the held queues:* a session gets the window's reports by its default subscription
  at each Logon (Rule DC-7).

## Metrics

| Metric | Type | Labels | Description |
|--------|------|--------|-------------|
| `drop_copy_reports_delivered_total` | Counter | `firm_id` | Total TradeCaptureReports delivered to drop copy sessions |
| `drop_copy_reports_queued` | Gauge | `session_id` | Current SPSC queue depth per drop copy session |
| `drop_copy_queue_full_total` | Counter | `session_id` | Times a report could not be enqueued (queue full) |
| `drop_copy_active_sessions` | Gauge | `firm_id` | Number of currently connected drop copy sessions per firm |

*T-0606:* the queue metrics went with the queues (Rule DC-18).

## Threading Model

| Thread | Responsibility |
|--------|---------------|
| QFJ session thread (order-entry) | Calls `ExecutionReportBuilder`, which on fill events calls `TradeCaptureReportBuilder` then `DropCopyDispatcher.fanOut()` to enqueue; non-blocking |
| Drop copy consumer thread | Single thread; drains all drop copy SPSC queues; calls `Session.sendToTarget()` for each; off critical path |
| QFJ I/O thread (port C) | Handles FIX protocol for drop copy sessions (heartbeats, sequence numbers, socket I/O) |

The order-entry session thread's involvement is limited to building the TradeCaptureReport and offering it to the SPSC queue (a non-blocking CAS operation). The actual socket write to the drop copy client happens on a separate thread.
