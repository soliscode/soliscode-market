# Feature Implementation Design: 017 — Drop Copy

> Source: docs/system-design/features/017-drop-copy/
> Status: Design complete, implementation not started.
>
> **As built (T-0606, [ADR 064](../../system-design/system/decisions/064-drop-copy-from-the-output.md)):** the design
> below, with `DropCopyDispatcher`, `DropCopySessionState`, `DropCopyConsumerThread`, `TradePairingCoordinator`,
> `TradeReportIdGenerator`, the per-session queues, `market.drop-copy.queue-size` and `.store-path`, is replaced.
> Drop copy is made from the fill records, which carry each side's `ClOrdID`, `ExecInst` flags, firm and time:
> `DropCopyPairer` pairs a trade's two records, `DropCopyService` keeps the reports in `DropCopyWindow` and sends
> them on its `drop-copy-sender` thread, and `DropCopySessionHandler` takes the `drop-copy` role's sessions
> (`market-session`). On a matching cluster the `drop-copy` role runs it (`DropCopyRoleConfiguration`,
> `DropCopyRoleReader` in `market-app`); off one, a gateway (`DropCopyConfiguration`). Recovery is by the default
> subscription and TradeCaptureReportRequest; 571 is the first leg's `ExecID` on a cluster. The module documents
> (`market-session.md`, `market-app.md`) and `concurrency.md` have the classes and threads.

---

## Summary

Drop copy delivers a real-time post-trade feed to read-only FIX sessions on a dedicated port (port C). When a CLOB fill occurs and either the aggressive or passive order belongs to a firm with one or more configured drop copy sessions, a `TradeCaptureReport` (MsgType=AE) is constructed with both trade sides and fanned out asynchronously.

The entire feature is a **session-layer concern** implemented entirely within `market-session`. The matching layer produces the same `MatchingEvent` stream it always has. No changes are required to `market-matching`, `market-sequencer`, `market-rfq`, `market-marketdata`, or `market-audit`.

The key structural decisions are:

1. `MarketAcceptor` already owns all three ports (A, B, C) and is extended to handle drop copy session Logon/Logout gating.
2. `TradeCaptureReportBuilder` (already listed in `market-session` package structure) constructs the FIX 4.4 `TradeCaptureReport` with a `NoSides` repeating group.
3. `DropCopyDispatcher` (already listed in `market-session` package structure) holds the `firmId → List<DropCopySessionState>` routing index and performs non-blocking fan-out to per-session SPSC queues.
4. A single dedicated drop-copy consumer thread drains all DC SPSC queues in round-robin and calls `Session.sendToTarget()`.
5. QFJ `FileStore` provides gap-fill on reconnect without any custom replay mechanism.

---

## Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-session` | New classes | `TradeCaptureReportBuilder`, `DropCopyDispatcher`, `TradeReportIdGenerator`, `DropCopySessionState`, `DropCopyConsumerThread` |
| `market-session` | Modified classes | `MarketAcceptor`, `SessionHandler`, `ExecutionReportBuilder`, `SessionConfig`, `ParticipantRegistry`, `FirmRegistry`, `MarketConfigValidator` |
| `market-app` | Modified | `MarketProperties` (new `DropCopyProperties` nested record), `TopologyAConfiguration` / `TopologyBCConfiguration` (wire new beans), `MarketConfigValidator` (new startup checks) |
| `market-api` | None | No changes. Domain types are unchanged. |
| `market-transport` | None | No SBE schema changes needed. Drop copy is pure session-layer. |
| `market-matching` | None | No changes. |

---

## SBE Wire Format Changes

None. Drop copy operates entirely within the session layer on the QFJ FIX wire format. The `MatchingEvent` SBE schema is unchanged. No new SBE messages are required.

The `TradeCaptureReport` is a standard FIX 4.4 QFJ `Message` constructed in `TradeCaptureReportBuilder` and sent via `Session.sendToTarget()` — the same mechanism used for `ExecutionReport`.

---

## New Classes

### `TradeCaptureReportBuilder`

**Package:** `com.soliscode.market.session`
**Thread:** Session thread (T1), invoked from `ExecutionReportBuilder` on fill events.

Constructs a FIX 4.4 `TradeCaptureReport` (MsgType=AE) from two fill events and their associated `OrderContext` objects. Called once per trade (after both the aggressive-side and passive-side fill events have been processed by `ExecutionReportBuilder`).

**Constructor dependencies:**
```java
public TradeCaptureReportBuilder(
    TradeReportIdGenerator tradeReportIdGenerator,
    InstrumentRegistry instrumentRegistry
)
```

**Key method signature:**
```java
/**
 * Builds a TradeCaptureReport for a completed trade.
 *
 * aggressorEvent  — MatchingEvent for the aggressive (incoming) side
 * aggressorCtx    — OrderContext for the aggressive order
 * restingEvent    — MatchingEvent for the passive (resting) side
 * restingCtx      — OrderContext for the passive order
 * transactTime    — UTC epoch millis of the fill (from aggressorEvent or wall clock)
 * transType       — 0=New, 1=Cancel (bust), 2=Replace (correction)
 */
quickfix.Message build(
    MatchingEvent aggressorEvent, OrderContext aggressorCtx,
    MatchingEvent restingEvent,   OrderContext restingCtx,
    long transactTime, int transType
)
```

The message is built using QFJ fluent API. Header fields, trade-level fields, and the `NoSides` repeating group are populated per the wire format specified in Rule DC-20:

- Tag 35 = `AE`
- Tag 571 (`TradeReportID`) = `tradeReportIdGenerator.next()`
- Tag 487 (`TradeReportTransType`) = `transType`
- Tag 828 (`TrdType`) = `0`
- Tag 55 (`Symbol`) = `instrumentRegistry.symbolFor(aggressorCtx.instrumentId())`
- Tag 32 (`LastQty`) = fill quantity from `aggressorEvent.fillQuantity()`
- Tag 31 (`LastPx`) = `fromFixedPoint(aggressorEvent.fillPrice())`
- Tag 75 (`TradeDate`) = wall-clock date (YYYYMMDD)
- Tag 60 (`TransactTime`) = fill timestamp
- Tag 17 (`ExecID`) = `aggressorEvent.execId()`
- Tag 552 (`NoSides`) = 2

Each `NoSides` group entry (buy side and sell side):
- Tag 54 (`Side`), Tag 37 (`OrderID`), Tag 11 (`ClOrdID`), Tag 1 (`Account`, omitted if absent), Tag 14 (`CumQty`), Tag 151 (`LeavesQty`), Tag 39 (`OrdStatus`)

**Normal fill invocation protocol:** The matching layer emits the aggressive-side fill event first, then the passive-side fill event (per Feature 001 Rule 7). `ExecutionReportBuilder` accumulates the aggressive-side data in a short-lived local holder field on the first fill event. When the passive-side fill event arrives immediately after, `TradeCaptureReportBuilder.build()` is invoked with both sides.

**Note on QFJ `Message` allocation:** `TradeCaptureReport` construction allocates a QFJ `Message` object. This is acceptable because the call occurs on the session thread (T1), which is explicitly outside the allocation-free hot path (matching thread T5). Drop copy message construction is bounded at one allocation per fill event pair.

---

### `TradeReportIdGenerator`

**Package:** `com.soliscode.market.session`
**Thread:** Session thread (T1). Since `TradeCaptureReportBuilder` is called from a single session thread, `AtomicLong` is sufficient but not strictly required; an `AtomicLong` is used for forward-compatibility with multi-threaded callers and to match the pattern of `ExecIdGenerator`.

Generates monotonically increasing, globally unique `TradeReportID` (tag 571) values.

```java
public class TradeReportIdGenerator {
    private final AtomicLong counter = new AtomicLong(1L);

    /** Returns the next TradeReportID as a decimal string (FIX tag 571). */
    public String next() {
        return Long.toString(counter.getAndIncrement());
    }
}
```

The counter starts at 1 and never resets within a process lifetime. In multi-process (Topology B/C) deployments the counter may be seeded from the sequencer's current sequence number at startup to ensure cross-process uniqueness, but a per-process counter is sufficient for Topology A and for the initial implementation.

**Persistence:** Not persisted in v1. `TradeReportID` uniqueness is per-process-lifetime. If cross-restart uniqueness is required (e.g. for regulatory deduplication), the counter should be persisted in the same `ExecIdGenerator` store. This is deferred.

---

### `DropCopyDispatcher`

**Package:** `com.soliscode.market.session`
**Thread (write path):** Session thread (T1) — `fanOut()` is called from `SessionHandler.processExecReport()`.
**Thread (registration path):** QFJ acceptor thread — `register()` and `unregister()` are called from `MarketAcceptor.onLogon()` / `onLogout()`.

Routes `TradeCaptureReport` messages to all active drop copy sessions for each relevant firm.

**State:**
```java
// firmId (int) → list of active DropCopySessionState
// ConcurrentHashMap because the registration/unregistration path runs
// on the QFJ acceptor thread, while fanOut() runs on session threads.
private final ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>> firmIndex;

// All registered DC sessions — used by the consumer thread to drain queues
// and by metrics reporting
private final CopyOnWriteArrayList<DropCopySessionState> allSessions;
```

**Key methods:**
```java
/** Called from MarketAcceptor.onLogon() when a DROP_COPY session connects. */
void register(SessionID sessionId, int firmId);

/** Called from MarketAcceptor.onLogout() when a DROP_COPY session disconnects. */
void unregister(SessionID sessionId, int firmId);

/**
 * Called from SessionHandler after a fill event is processed.
 * Enqueues tradeCaptureReport to all active DC sessions for aggressiveFirmId
 * and passiveFirmId, deduplicating when both are the same firm (self-trade).
 * Non-blocking: uses SpscArrayQueue.offer().
 */
void fanOut(int aggressiveFirmId, int passiveFirmId, quickfix.Message tradeCaptureReport);
```

**Self-trade deduplication in `fanOut()`:**
```java
void fanOut(int aggressiveFirmId, int passiveFirmId, quickfix.Message report) {
    boolean sameFirm = (aggressiveFirmId == passiveFirmId);

    dispatch(aggressiveFirmId, report);
    if (!sameFirm) {
        dispatch(passiveFirmId, report);
    }
}

private void dispatch(int firmId, quickfix.Message report) {
    List<DropCopySessionState> sessions = firmIndex.get(firmId);
    if (sessions == null || sessions.isEmpty()) return;

    for (DropCopySessionState dc : sessions) {
        if (dc.queue().offer(report)) {
            dropCopyReportsQueuedGauge.increment(dc.sessionId());
        } else {
            dropCopyQueueFullCounter.increment(dc.sessionId());
            // Report is NOT lost — it is stored in QFJ FileStore.
            // The DC client will receive it via ResendRequest on reconnect.
        }
    }
}
```

**Why `ConcurrentHashMap` / `CopyOnWriteArrayList`:** The fan-out write path is on the session thread (hot-ish, but not the matching thread); the registration/unregistration path is on the QFJ acceptor thread. `CopyOnWriteArrayList` provides safe concurrent iteration on the fan-out path with infrequent mutations on connect/disconnect. The list mutation cost (copy-on-write) is acceptable because DC sessions connect/disconnect rarely compared to fills.

---

### `DropCopySessionState`

**Package:** `com.soliscode.market.session`

A plain-data holder for one registered drop copy session. Constructed when a DC session logs on; discarded when it disconnects.

```java
public record DropCopySessionState(
    quickfix.SessionID sessionId,          // QFJ session identity
    int firmId,                            // configured firm this session subscribes to
    SpscArrayQueue<quickfix.Message> queue  // per-session bounded SPSC delivery queue
) {}
```

Queue capacity is `market.drop-copy.queue-size` (default 4096). One `SpscArrayQueue` instance is allocated per `DropCopySessionState` at logon time.

---

### `DropCopyConsumerThread`

**Package:** `com.soliscode.market.session`
**Thread:** `drop-copy-consumer` (T-DC, a new named thread, not in the existing T1–T17 inventory).

A single daemon thread that drains all active DC session SPSC queues and calls `Session.sendToTarget()` for each dequeued `TradeCaptureReport`. This is the off-critical-path delivery mechanism.

```java
public class DropCopyConsumerThread implements Runnable {
    private final DropCopyDispatcher dispatcher;
    private final CountersManager countersManager;
    private volatile boolean running = true;

    @Override
    public void run() {
        while (running) {
            boolean anyPolled = false;
            for (DropCopySessionState dc : dispatcher.allSessions()) {
                quickfix.Message msg = dc.queue().poll();
                if (msg != null) {
                    try {
                        Session.sendToTarget(msg, dc.sessionId());
                        deliveredCounter.increment(dc.firmId());
                    } catch (SessionNotFound e) {
                        // Session disconnected between offer() and poll().
                        // Report is already in QFJ FileStore; no action needed.
                    }
                    anyPolled = true;
                }
            }
            if (!anyPolled) {
                LockSupport.parkNanos(100_000L); // 100 µs park when idle
            }
        }
    }
}
```

**Thread naming:** The thread is started by `market-app` wiring and named `drop-copy-consumer`. It is a daemon thread so it does not prevent JVM shutdown.

**Single thread rationale:** Drop copy is not latency-sensitive. A single round-robin draining thread avoids coordination overhead. If DC throughput exceeds a single thread's capacity, the design allows the thread pool to be made configurable (same pattern as `MatchingThreadPool`), but this is deferred.

---

## Modified Classes

### `MarketAcceptor`

**Changes:**
1. Accepts drop copy `SessionSettings` for port C alongside the existing port A and port B settings. `MarketAcceptor` already owns all three ports per the existing `market-session.md` design (§5.1, §9.3); this change makes the port C acceptor concrete.
2. On `onLogon(SessionID)` for a `DROP_COPY` session:
   - Apply the same recovery-complete gate as order-entry (Rule DC-10 / DC-11).
   - Do NOT apply the `PendingCancelAll` gate (drop copy sessions have no orders).
   - Do NOT assign an `orderId` counter or create a full `SessionHandler`; instead call `dropCopyDispatcher.register(sessionId, firmId)`.
3. On `onLogout(SessionID)` / `onDisconnect(SessionID)` for a `DROP_COPY` session:
   - Call `dropCopyDispatcher.unregister(sessionId, firmId)`.
   - No cancel-on-disconnect for DC sessions.
4. On `fromApp(Message, SessionID)` for a `DROP_COPY` session:
   - All application messages rejected with `BusinessMessageReject(BusinessRejectReason=3)`.

The `DropCopyDispatcher` is added to the `MarketAcceptor` constructor.

**Constructor addition:**
```java
public MarketAcceptor(
    ...existing params...,
    DropCopyDispatcher dropCopyDispatcher   // new
)
```

---

### `SessionHandler`

**Changes:**
1. The existing restriction enforcement (`isFillEvent && ctx.firmId() != null → dropCopyDispatcher.dispatch(event, ctx)`) is in `processExecReport()`. This flow must be extended to:
   a. Accumulate the aggressive-side fill data on first fill event.
   b. Invoke `TradeCaptureReportBuilder.build()` and `DropCopyDispatcher.fanOut()` on the passive-side fill event.
2. A per-session short-lived `pendingAggressorFill` holder stores the aggressive-side `MatchingEvent` and `OrderContext` between the two fill events of the same trade. Because fill pairs are always consecutive in the event stream (Feature 001 Rule 7 guarantees this), the holder is always either empty or holds data for the immediately preceding event.

**Pending aggressor holder:**
```java
// Per SessionHandler instance — no synchronization needed (single session thread)
private MatchingEvent pendingAggressorEvent = null;
private OrderContext  pendingAggressorCtx   = null;

void processExecReport(MatchingEvent event) {
    OrderContext ctx = orderContextStore.get(event.orderId());
    Message execReport = executionReportBuilder.build(event, ctx);
    sendToTarget(execReport, ctx.senderCompId(), ctx.targetCompId());

    if (isFillEvent(event)) {
        if (ctx.firmId() == null) {
            // This session has no firmId; skip drop copy entirely.
            return;
        }
        if (pendingAggressorEvent == null) {
            // First fill of the pair — aggressive side.
            pendingAggressorEvent = event;
            pendingAggressorCtx   = ctx;
        } else {
            // Second fill of the pair — passive (resting) side.
            quickfix.Message tcr = tradeCaptureReportBuilder.build(
                pendingAggressorEvent, pendingAggressorCtx,
                event, ctx,
                System.currentTimeMillis(), 0 /* New */
            );
            dropCopyDispatcher.fanOut(
                pendingAggressorCtx.firmId(),
                ctx.firmId() != null ? ctx.firmId() : -1,  // -1 = no DC for passive side
                tcr
            );
            pendingAggressorEvent = null;
            pendingAggressorCtx   = null;
        }
    }
}
```

**Important invariant:** `pendingAggressorEvent` is always cleared (set to null) by the end of the passive-side fill event. An order can generate multiple fill pairs if it sweeps multiple resting levels; this is safe because the matching layer emits each pair (aggressive + passive) consecutively before starting the next pair.

**`TradeCaptureReportBuilder` is added to `SessionHandler` constructor dependencies.**

---

### `ExecutionReportBuilder`

**Changes:**
- The existing `ExecutionReportBuilder` references in `market-session.md` show it feeds `LastTradePriceCache` and `BestPriceCache` on fills. No change to its core responsibility.
- The language-agnostic design (`design.md` §Implementation Approach) originally placed the TCR construction call inside `ExecutionReportBuilder`. This design moves it to `SessionHandler.processExecReport()` because `SessionHandler` already manages the two-event pairing logic and the session-level context needed for `firmId` lookup. `ExecutionReportBuilder` remains focused on single-event `ExecutionReport` construction.
- No new method signatures required on `ExecutionReportBuilder` itself.

---

### `SessionConfig` / `ParticipantRegistry`

**`SessionConfig`** (the per-session configuration record in `market-app` or `market-session`) gains two fields:

```java
public record SessionConfig(
    ...existing fields...,
    SessionType sessionType,    // new: ORDER_ENTRY, DROP_COPY, MARKET_DATA
    String firmId               // new: nullable; required for DROP_COPY sessions
) {}
```

`SessionType` enum:
```java
public enum SessionType { ORDER_ENTRY, DROP_COPY, MARKET_DATA }
```

**`ParticipantRegistry`** stores `sessionType` and `firmId` per `(senderCompId, targetCompId)` pair. The `firmId` string is resolved to an integer via a simple intern map at startup (or reused from `FirmRegistry`). `MarketAcceptor` calls `participantRegistry.sessionTypeOf(sessionId)` and `participantRegistry.firmIdOf(sessionId)` on `onLogon()` to determine how to handle the new session.

---

### `FirmRegistry`

**Changes:**
The `FirmConfig` record already includes `List<String> dropCopySenderCompIds`. No structural change needed.

At startup, `FirmConfigLoader` populates the list of DC `SenderCompID` values for each firm. `DropCopyDispatcher` does not consult `FirmRegistry` for routing — routing is driven entirely by the live `firmIndex` (sessions currently connected). `FirmRegistry` is consulted only by `MarketConfigValidator` (startup validation) and `FIXTranslator` (SMP lookup).

---

### `MarketProperties` (market-app)

A new nested configuration record `DropCopyProperties` is added:

```java
public record DropCopyProperties(
    int port,           // required if any DROP_COPY sessions configured
    int queueSize,      // default 4096
    String storePath    // default "./data/drop-copy-sessions"
) {}
```

`MarketProperties` gains a `dropCopy` field:
```java
public record MarketProperties(
    ...existing fields...,
    DropCopyProperties dropCopy   // new
) {}
```

---

### `MarketConfigValidator` (market-app)

Four new startup validations (from Rule DC-12 / design.md §Startup Validation):

| Constraint | Error Message |
|-----------|---------------|
| Every `DROP_COPY` session must have a non-empty `firm-id` | `"DROP_COPY session {senderCompId}/{targetCompId} has no firm-id configured"` |
| Every `(SenderCompID, TargetCompID)` pair is globally unique across all session types | `"Duplicate session identity {senderCompId}/{targetCompId} across session types"` |
| If any `DROP_COPY` sessions exist, `market.drop-copy.port` must be set | `"market.drop-copy.port is required when DROP_COPY sessions are configured"` |
| Warning (non-fatal) if a DC session's `firm-id` has no matching `ORDER_ENTRY` session | `"WARN: firm-id {firmId} has a DROP_COPY session but no ORDER_ENTRY session; no fills will be routed"` |

---

## Data Flow

The complete fan-out path for a single trade (two resting orders matched):

```
Matching thread (T5)
  InstrumentProcessor emits MatchingEvent(ExecType=Fill, orderId=aggressive)
  InstrumentProcessor emits MatchingEvent(ExecType=Fill, orderId=resting)
  → both enqueued to session's SpscArrayQueue

Session thread (T1) — drains SpscArrayQueue
  [event 1: aggressive fill]
    ExecutionReportBuilder.build(aggressorEvent, aggressorCtx)
    → QFJ sendToTarget(ExecutionReport)  [order-entry, port A]
    SessionHandler: pendingAggressorEvent = aggressorEvent

  [event 2: passive fill]
    ExecutionReportBuilder.build(restingEvent, restingCtx)
    → QFJ sendToTarget(ExecutionReport)  [order-entry, port A]
    SessionHandler: pendingAggressorEvent != null, so:
      TradeCaptureReportBuilder.build(aggressorEvent, aggressorCtx,
                                      restingEvent,   restingCtx)
      → Message tcr = new Message(MsgType=AE, ...)
      DropCopyDispatcher.fanOut(aggressiveFirmId, passiveFirmId, tcr)
        → for each DC session of aggressiveFirmId:
             dcSession.queue().offer(tcr)    [non-blocking SpscArrayQueue]
        → for each DC session of passiveFirmId (if different):
             dcSession.queue().offer(tcr)    [non-blocking SpscArrayQueue]
      pendingAggressorEvent = null

Drop copy consumer thread (T-DC)
  round-robin poll across all DC session queues
  for dcSession with non-empty queue:
    Session.sendToTarget(tcr, dcSession.sessionId())  [QFJ, port C]
    → QFJ FileStore stores message (for gap-fill on reconnect)
    → FIX TradeCaptureReport sent to drop copy client
```

Key timing property: the order-entry `ExecutionReport` for both sides is sent before the drop copy fan-out begins. Drop copy fan-out is a non-blocking SPSC enqueue; it does not delay `ExecutionReport` delivery.

---

## Configuration

All configuration is in `MarketProperties` and loaded by the existing YAML / JDBC loaders.

### New top-level keys

| Key | Type | Default | Rule |
|-----|------|---------|------|
| `market.drop-copy.port` | int | required if DC sessions exist | DC-02, DC-19 |
| `market.drop-copy.queue-size` | int | `4096` | DC-17, DC-19 |
| `market.drop-copy.store-path` | path | `./data/drop-copy-sessions` | DC-07 |

### Extended per-session keys

| Key | Type | Default | Rule |
|-----|------|---------|------|
| `market.sessions[].session-type` | enum | `ORDER_ENTRY` | DC-13 |
| `market.sessions[].firm-id` | string | `null` | DC-03, DC-04, DC-13 |

Valid `session-type` values added to `MarketConfigValidator` enum table: `ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA`.

### QFJ SessionSettings for port C

The QFJ `SessionSettings` object for port C is constructed in `TopologyAConfiguration` / `TopologyBCConfiguration` (in `market-app`) using `market.drop-copy.port` and `market.drop-copy.store-path`. The `FileStoreFactory` for DC sessions uses `storePath` as the directory root, separate from the order-entry session store.

Example YAML configuration (firm-nested model — as of 2026-04-12):
```yaml
market:
  drop-copy:
    port: 9880
    queue-size: 4096
    store-path: ./data/drop-copy-sessions
  firms:
    - name: "FIRMA"
      sessions:
        - target-comp-id: FIRMA-OE
        - target-comp-id: FIRMA-DC
          session-type: DROP_COPY
  sessions:
    acceptor-comp-id: EXCHANGE
```

---

## Error Handling

| Condition | Class | Behavior | Rule |
|-----------|-------|----------|------|
| `DROP_COPY` session receives `NewOrderSingle` (D), `OrderCancelRequest` (F), or `OrderCancelReplaceRequest` (G) | `MarketAcceptor.fromApp()` | Send `BusinessMessageReject(MsgType=j, BusinessRejectReason=3, Text="Order entry not supported on drop copy session")` | DC-01 |
| `DROP_COPY` session receives `MarketDataRequest` (V) | `MarketAcceptor.fromApp()` | Send `BusinessMessageReject(MsgType=j, BusinessRejectReason=3, Text="Market data not supported on drop copy session")` | DC-18 |
| `DROP_COPY` session receives any other app message | `MarketAcceptor.fromApp()` | Send `BusinessMessageReject(MsgType=j, BusinessRejectReason=3, Text="Message type not supported on drop copy session")` | DC-18 |
| DC SPSC queue full at fan-out time | `DropCopyDispatcher.dispatch()` | `SpscArrayQueue.offer()` returns `false`; increment `drop_copy_queue_full_total`; do not enqueue. Report is in QFJ FileStore; delivered via ResendRequest on reconnect. | DC-17 |
| DC session disconnects | `MarketAcceptor.onLogout()` | `dropCopyDispatcher.unregister()`; QFJ FileStore retains all sent messages | DC-07, DC-08 |
| DC session not connected when trade occurs | `DropCopyDispatcher` | Session absent from `firmIndex`; `fanOut()` is a no-op for that session; gap delivered via ResendRequest on reconnect | DC-08 |
| No DC sessions configured for a firm | `DropCopyDispatcher` | `firmIndex.get(firmId)` returns `null` or empty list; zero overhead | DC-12 |
| Order-entry session has no `firmId` | `SessionHandler.processExecReport()` | `ctx.firmId() == null` check prevents any call to `DropCopyDispatcher` | DC-04 |
| DC logon received before recovery complete | `MarketAcceptor.onLogon()` | Same gating as order-entry: send `Logout` with `Text="Recovery in progress"` | DC-11 |
| `Session.sendToTarget()` throws `SessionNotFound` in consumer thread | `DropCopyConsumerThread` | Catch and swallow; DC session has already disconnected; message is in FileStore | DC-07 |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation Point |
|-------|-----------|---------------------|
| AC-DC-01 | Fill produces `TradeCaptureReport` on firm's DC session | `SessionHandler.processExecReport()` → `TradeCaptureReportBuilder` → `DropCopyDispatcher.fanOut()` → `DropCopyConsumerThread` |
| AC-DC-02 | `NoSides` group with correct fields for both sides | `TradeCaptureReportBuilder.build()` constructs both `NoSides` entries with `Side`, `OrderID`, `ClOrdID`, `Account`, `CumQty`, `LeavesQty`, `OrdStatus` |
| AC-DC-03 | NewOrderSingle (D) on DC session → BusinessMessageReject | `MarketAcceptor.fromApp()` for DC sessions |
| AC-DC-04 | OrderCancelRequest (F) on DC session → BusinessMessageReject | `MarketAcceptor.fromApp()` for DC sessions |
| AC-DC-05 | MarketDataRequest (V) on DC session → BusinessMessageReject | `MarketAcceptor.fromApp()` for DC sessions |
| AC-DC-06 | Reconnect after disconnect → missed reports via ResendRequest | QFJ FileStore + standard QFJ ResendRequest handling; no custom code needed |
| AC-DC-07 | Order-entry session with no `firmId` → no fan-out | `ctx.firmId() == null` guard in `SessionHandler.processExecReport()` |
| AC-DC-08 | Multiple DC sessions for same firm all receive same report | [`DropCopyDispatcher.deliverToFirm`](../../../market-session/src/main/java/com/soliscode/market/session/DropCopyDispatcher.java#L85) iterates the firm's `CopyOnWriteArrayList<DropCopySessionState>` and offers the same `Message` to each |
| AC-DC-09 | Non-fill events do not trigger drop copy | `isFillEvent(event)` guard in `SessionHandler.processExecReport()`; only `ExecType.PARTIAL_FILL` and `ExecType.FILL` pass |
| AC-DC-10 | Drop copy fan-out does not delay primary ExecutionReport | Fan-out uses non-blocking `SpscArrayQueue.offer()`; `ExecutionReport` sent to order-entry client before fan-out begins |
| AC-DC-11 | DC logon rejected when recovery incomplete | `MarketAcceptor.onLogon()` recovery gate, same code path as order-entry sessions |
| AC-DC-12 | Metrics counter increments on each delivered report | `deliveredCounter.increment(dc.firmId())` in `DropCopyConsumerThread` |
| AC-DC-13 | Queue-full counter increments when queue full | `dropCopyQueueFullCounter.increment(dc.sessionId())` in `DropCopyDispatcher.dispatch()` |
| AC-DC-14 | Two-firm trade: both firms' DC sessions receive report | [`DropCopyDispatcher.fanOut`](../../../market-session/src/main/java/com/soliscode/market/session/DropCopyDispatcher.java#L71) calls `deliverToFirm` for the aggressor firm, then again for the passive firm if distinct |
| AC-DC-15 | Same-firm self-trade: firm's DC receives exactly one report | `passiveFirmId != aggressiveFirmId` guard in [`DropCopyDispatcher.fanOut`](../../../market-session/src/main/java/com/soliscode/market/session/DropCopyDispatcher.java#L71) |
| AC-DC-16 | `TradeReportID` unique and monotonically increasing | `TradeReportIdGenerator.next()` returns `AtomicLong.getAndIncrement()`; verified by `TradeCaptureReportBuilderTest.shouldAssignMonotonicTradeReportIdsAcrossSuccessiveBuilds` |
| **AC-DC-22** | **Cross-firm isolation: never deliver to unrelated firm C** | [`DropCopyDispatcher.fanOut`](../../../market-session/src/main/java/com/soliscode/market/session/DropCopyDispatcher.java#L71) restricts delivery to the aggressor and passive firm indices via `firmIndex.get(firmId)` lookup; sessions registered for any other firmId are unreachable from a given fan-out call. Resend hook: `DropCopyConsumerThread.run` ([`DropCopyConsumerThread.java`](../../../market-session/src/main/java/com/soliscode/market/session/DropCopyConsumerThread.java)) catches `SessionNotFound` so QFJ's own `MessageStore`-driven resend is the canonical resend mechanism — there is no application-level resend hook. |

### Phase 8.1 wiring gaps (system-test deferral)

The four `DropCopySystemTest` scenarios planned by Phase 8.1 of `docs/test-coverage-plan.md` are **deferred**. The dispatcher and builder logic are unit-tested by `DropCopyDispatcherFanoutTest` and `TradeCaptureReportBuilderTest`, but the end-to-end FIX-wire path cannot be exercised in topology-A today because of four wiring gaps documented in the Phase 8.1 progress entry:

1. `market.drop-copy.enabled=false` in `application-topology-a.yml`, and `DropCopyConfiguration` is `@ConditionalOnProperty("market.drop-copy.enabled","true")` — `DropCopyDispatcher` and `TradeCaptureReportBuilder` beans are not created in the system-test profile.
2. `SessionRegistryConfiguration.firmConfigLoader` only maps YAML sessions to `SessionType.MARKET_DATA` (when `targetCompId` starts with `MD`) or `SessionType.ORDER_ENTRY` otherwise. There is **no path for a YAML session to register as `DROP_COPY`**, so `CODCLIENT*` are currently registered as plain `ORDER_ENTRY` sessions.
3. `DropCopyConsumerThread` is **never instantiated or started** anywhere in production wiring. Even if a DC session enqueued a TCR onto its `MpscArrayQueue`, no thread would drain it onto the FIX wire.
4. `SessionHandler.processExecReport` performs aggressor/passive pairing using a per-session field `pendingAggressorEvent`. Each `SessionHandler` runs per FIX session and only sees its own outbound events, so a typical cross-session fill (CLIENT1↔CLIENT2) strands the first event indefinitely; only intra-session self-trades pair successfully. This is a regulatory-significant bug — **a fill between two different sessions produces zero TCRs today**.

---

## Concurrency Notes

### Thread ownership additions

| Mutable State | Owner Thread | Access Pattern | Locking |
|--------------|-------------|----------------|---------|
| `DropCopyDispatcher.firmIndex` | QFJ acceptor thread (write via `ConcurrentHashMap` + `CopyOnWriteArrayList`); session threads (T1) iterate via `CopyOnWriteArrayList` snapshot | Multi-writer on mutation, snapshot iteration for reads | `ConcurrentHashMap` + `CopyOnWriteArrayList` |
| `DropCopyDispatcher.allSessions` | QFJ acceptor thread (write); `DropCopyConsumerThread` (iterate) | `CopyOnWriteArrayList` snapshot | `CopyOnWriteArrayList` |
| Per-DC `SpscArrayQueue` | Session thread (T1) produces; `DropCopyConsumerThread` consumes | SPSC | None (SPSC invariant) |
| `TradeReportIdGenerator.counter` | Session thread (T1) | `AtomicLong` | CAS |
| `pendingAggressorEvent` (in `SessionHandler`) | Session thread (T1) | Single-threaded per-session holder | None |

### SPSC invariant for DC queues

Each `DropCopySessionState.queue` is a `SpscArrayQueue` where:
- **Producer:** exactly one session thread (T1) calls `offer()` from `DropCopyDispatcher.dispatch()`.
- **Consumer:** exactly one `DropCopyConsumerThread` calls `poll()`.

The SPSC invariant holds because `DropCopyDispatcher.dispatch()` is called within `SessionHandler.processExecReport()`, which runs on the session thread. A single `DropCopyConsumerThread` drains all queues.

**Cross-session concern:** Multiple session threads (one per order-entry FIX session) may call `DropCopyDispatcher.fanOut()` concurrently if both involved sessions are on different threads. Both threads may attempt to enqueue to the same DC session's queue. This breaks the SPSC invariant if the aggressive session and passive session are on different session threads.

**Resolution:** The SPSC invariant is violated when a trade's two sides belong to sessions running on different threads. For this reason, the DC session queue must use a **`MpscArrayQueue`** instead of `SpscArrayQueue`, treating it as multiple-producer (multiple session threads) / single-consumer (one `DropCopyConsumerThread`). This is the correct type despite higher CAS cost on the producer side, which is acceptable since drop copy is not on the latency-critical path.

The `DropCopySessionState` record is updated accordingly:
```java
public record DropCopySessionState(
    quickfix.SessionID sessionId,
    int firmId,
    MpscArrayQueue<quickfix.Message> queue  // MPSC: multiple session threads produce
) {}
```

### No matching thread involvement

`DropCopyDispatcher` and `TradeCaptureReportBuilder` are never called from the matching thread (T5). The matching thread emits `MatchingEvent` objects to per-session `SpscArrayQueue` instances; all drop copy logic executes on the session thread (T1) when those events are drained. This preserves the matching hot path's allocation-free guarantee.

### `DropCopyConsumerThread` in the thread inventory

A new entry is added to the concurrency.md thread inventory:

| # | Thread Name | Module | Count | Topology | Purpose |
|---|-------------|--------|-------|----------|---------|
| T-DC | `drop-copy-consumer` | market-session | 1 | A, B, C (conditional) | Drains all DC session MPSC queues in round-robin; calls `Session.sendToTarget()` for each report; only created when at least one `DROP_COPY` session is configured. |

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| **001 — CLOB Matching Engine** | Fill events (both aggressive and passive sides) are the trigger for `TradeCaptureReport` generation. Feature 001 Rule 7 guarantees the aggressive-side fill event precedes the passive-side fill event in the event stream — this ordering is required by the two-event pairing protocol in `SessionHandler`. |
| **005 — FIX Session** | `SessionConfig` (used by `MarketAcceptor`) is extended with `sessionType` and `firmId`. The existing port A / port B `SocketAcceptor` pattern is replicated for port C. |
| **002 — Order Lifecycle** | `ExecutionReportBuilder` is invoked for every fill event; drop copy fan-out is triggered after `ExecutionReport` delivery. The `OrderContext` record provides `clOrdId`, `account`, `cumQty`, `leavesQty`, and `ordStatus` used in the `NoSides` group. |
| **008 — Cancel on Disconnect** | CoD-generated `ExecType=Cancelled` events are lifecycle events, not fills; they pass the `isFillEvent()` guard and are silently excluded from drop copy fan-out. No change needed. |
| **009 — Persistence / Recovery** | On restart, drop copy sessions rely on QFJ `FileStore` (port C store) for gap-fill via standard `ResendRequest`. `TradeCaptureReport` messages stored in the FileStore are replayed automatically by QFJ. No separate recovery mechanism is needed for drop copy. `TradeReportIdGenerator` counter is not persisted in v1; uniqueness is per-process-lifetime. |
| **018 — Pre-Trade Risk Limits** | No interaction. Risk limits operate before order entry; drop copy is post-trade. |
| **022 — Trade Bust / Correction** | Trade busts call `TradeCaptureReportBuilder.build()` with `transType=1` (Cancel); corrections with `transType=2` (Replace). Feature 022 is responsible for invoking the builder with the correct `transType`; the builder itself is unchanged. |
