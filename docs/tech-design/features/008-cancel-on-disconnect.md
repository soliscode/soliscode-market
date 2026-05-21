# Feature Implementation Design: 008 — Cancel-on-Disconnect

> Source: docs/system-design/features/008-cancel-on-disconnect/
> Status: Designed (system design complete; Java implementation design complete)

---

## Summary

Cancel-on-Disconnect (CoD) automatically cancels all resting orders (CLOB book and stop list) owned by a FIX session when that session disconnects, whether via a clean `Logout` or an unexpected TCP disconnect. The feature spans three modules: `market-session` (disconnect detection, `CancelAll` dispatch, reconnect gating), `market-matching` (bulk cancellation of all orders for a `sessionId` across all instruments), and `market-audit` (storing `ExecutionReport(ExecType=Cancelled)` messages in the QFJ `MessageStore` for gap-fill replay, and clearing the reconnect gate when all cancels are confirmed).

Key design commitments carried into this Java design:

- `CancelAll` uses `commandType=4` and carries only `sessionId` (a `uint16`). All other fields in the `MatchingCommand` buffer are zero-padded; matching code must not read `instrumentId` or `orderId` for this command type.
- `CancelAll` is broadcast to **all** sequencer shards by `SessionDispatcher` because resting orders for a session may reside on any instrument.
- Per-order `BookChanged` events are suppressed during `CancelAll` processing; one coalesced `BookChanged` per instrument is emitted after all cancels for that instrument complete.
- Reconnect is gated on `PendingCancelAllRegistry` until the audit consumer confirms all terminal events are processed and stored in the QFJ `MessageStore`.
- The `pendingCount` mechanism (count of non-terminal `OrderContext` entries at disconnect time) lives in the session layer; the `PendingCancelAllRegistry` stores it alongside the `sessionId` entry.
- CoD is a per-session configuration flag (`market.sessions[].cancel-on-disconnect`). Sessions with `cancel-on-disconnect: false` have orders that survive disconnects and are cancelled at market close by `TradingScheduler`.

---

## Affected Modules

| Module | Role | Change Type |
|--------|------|-------------|
| `market-session` | Disconnect detection, `CancelAll` dispatch, reconnect gating, `PendingCancelAllRegistry`, `CancelOnDisconnectHandler` | Primarily new classes; modifications to `MarketAcceptor`, `SessionDispatcher` (already designed to support broadcast), `OrderContextStore` (snapshot count), `AuditConsumer` callback path |
| `market-matching` | `OrderManager.CANCEL_ALL` handling, `MdSbeInstrumentRouter` broadcast routing, `BookChanged` coalescing | Modification to `OrderManager` and `InstrumentProcessor`; no new classes |
| `market-audit` | `AuditEventConsumer` stores `ExecType=Cancelled` reports in QFJ `MessageStore`, decrements `pendingCount`, clears `PendingCancelAllRegistry` | Modification to `AuditEventConsumer`; new `CodCompletionNotifier` callback |
| `market-api` | `MatchingCommand.commandType()` value 4 (already defined); no schema changes needed | No change (already in scope) |
| `market-app` | Wiring: `CancelOnDisconnectHandler` → `MarketAcceptor`; `CodCompletionNotifier` injection into `AuditEventConsumer`; TCP keepalive socket option application | Wiring changes only (annotation-driven, confined to `market-app`) |

---

## SBE Wire Format Changes

No new SBE message types are required. `CancelAll` reuses the existing `MatchingCommand` schema (templateId=1, 144 bytes) with `commandType=4`.

**`CancelAll` field usage:**

| Field | Value for CancelAll | Notes |
|-------|--------------------|-|
| `commandType` | `4` | Discriminator; processed before any other field is read |
| `sessionId` | Disconnecting session's `uint16` value | The only payload field that carries meaning for this command type |
| `instrumentId` | `0` (zero-padded) | Not read by matching for this command type |
| `orderId` | `0` (zero-padded) | Not read |
| All other fields | `0` | Not read |

This is already consistent with the existing SBE schema and the `MatchingCommand` interface. No schema version bump is needed.

**Encoding in `CancelOnDisconnectHandler`:**

```java
// CancelAll encodes as a full 72-byte MatchingCommand with commandType=4
// and sessionId in the dedicated uint16 field (field id=2).
// All other fields are zeroed; the SBE encoder zero-fills the buffer
// before wrapping, so no explicit clearing is needed if the buffer is
// freshly allocated per session teardown or reset before reuse.
encoder.wrap(encodeBuffer, 0);
encoder.commandType(4);       // CancelAll
encoder.sessionId(sessionId); // uint16 — the sole payload
// orderId, instrumentId, side, price, etc. remain zero
```

---

## New Classes

### `com.soliscode.market.session.CancelOnDisconnectHandler`

Already specified in `market-session.md §5.21`. Encapsulates the CoD dispatch logic invoked by `MarketAcceptor.onLogout()`.

**Responsibilities:**
1. Checks `ParticipantRegistry` for the `cancel-on-disconnect` flag of the disconnecting session.
2. Counts non-terminal `OrderContext` entries for this `sessionId` in `OrderContextStore` (`pendingCount`).
3. If `pendingCount == 0`: skips CancelAll (no open orders); does not register in `PendingCancelAllRegistry`.
4. Otherwise: constructs a `MatchingCommand` with `commandType=4`, `sessionId` set, broadcasts via `SessionDispatcher`.
5. Registers `(senderCompId, targetCompId, pendingCount)` in `PendingCancelAllRegistry`.
6. Removes this session's SPSC outbound queue reference from `SessionDispatcher`'s routing table (events for this session now route to audit queue only).

**Constructor:**
```java
public CancelOnDisconnectHandler(
    ParticipantRegistry participantRegistry,
    OrderContextStore orderContextStore,
    SessionDispatcher sessionDispatcher,
    PendingCancelAllRegistry pendingCancelAllRegistry
)
```

**Key method:**
```java
/**
 * Invoked by MarketAcceptor.onLogout() for every disconnecting session.
 * No-op if cancel-on-disconnect is disabled for this session.
 */
void onDisconnect(int sessionId, quickfix.SessionID fixSessionId);
```

**Thread safety:** Called only from the QFJ acceptor thread. All injected collaborators are thread-safe by their own contracts.

---

### `com.soliscode.market.session.PendingCancelAllRegistry`

Already specified in `market-session.md §5.19`. Thread-safe registry gating reconnection.

**Extended state to hold `pendingCount` per session:**

```java
public class PendingCancelAllRegistry {

    private record Entry(int pendingCount) {}

    // Key: (senderCompId + ":" + targetCompId)
    private final ConcurrentHashMap<String, AtomicInteger> pending =
        new ConcurrentHashMap<>();

    /** Register a new pending CancelAll with the given initial count. */
    void register(int sessionId, String senderCompId, String targetCompId,
                  int pendingCount);

    /**
     * Decrement the pending count for this session.
     * When count reaches zero, removes the entry (unblocks reconnect).
     */
    void decrementAndClearIfZero(String senderCompId, String targetCompId);

    /** Returns true if this FIX session identity has a pending CancelAll. */
    boolean contains(String senderCompId, String targetCompId);

    /**
     * Returns true if this sessionId integer value is still referenced
     * (present as a live session or pending CancelAll). Used by sessionId
     * wrap-around safety check.
     */
    boolean containsSessionId(int sessionId);
}
```

**Design note:** The registry is keyed on FIX session identity `(senderCompId, targetCompId)` — not on the integer `sessionId` — for the reconnect gate check. It also maintains a secondary set of in-use integer `sessionId` values for wrap-around safety in `MarketAcceptor.allocateSessionId()`.

---

### `com.soliscode.market.session.CodCompletionNotifier` (interface)

A narrow callback interface injected into `AuditEventConsumer` to decouple the audit module from session-layer internals.

```java
/**
 * Callback invoked by AuditEventConsumer when all terminal events
 * for a CoD-cancelled session have been stored in the QFJ MessageStore.
 *
 * Implemented by market-app wiring; the audit module has no compile-time
 * dependency on market-session or PendingCancelAllRegistry.
 */
public interface CodCompletionNotifier {

    /**
     * Called when the audit consumer has confirmed all terminal
     * events for the given FIX session identity.
     *
     * @param senderCompId the FIX SenderCompID of the disconnected session
     * @param targetCompId the FIX TargetCompID of the disconnected session
     */
    void onCodComplete(String senderCompId, String targetCompId);
}
```

**Where it lives:** This interface is defined in `market-api` (or in `market-session` if its scope is limited to session-layer consumers — see Concurrency Notes). In `market-app`, `TopologyAConfiguration` wires the lambda `(s, t) -> pendingCancelAllRegistry.decrementAndClearIfZero(s, t)` and supplies it to `AuditEventConsumer`.

**Alternative considered:** Having `AuditEventConsumer` call `PendingCancelAllRegistry` directly. Rejected because it would create a `market-audit` → `market-session` dependency, violating layer isolation. The callback interface keeps `market-audit` depending only on `market-api`.

---

## Modified Classes

### `com.soliscode.market.session.MarketAcceptor`

**Changes:**
- `onLogout(SessionID)`: delegates to `CancelOnDisconnectHandler.onDisconnect(sessionId, fixSessionId)` instead of inlining the CancelAll logic.
- `onLogon(SessionID)`: add gate check: `if (pendingCancelAllRegistry.contains(senderCompId, targetCompId)) { throw new RejectLogon("CancelAll pending"); }`.
- `allocateSessionId()`: add `pendingCancelAllRegistry.containsSessionId(candidate)` to the skip condition (in addition to the existing `activeSessions` check).
- Socket option: on acceptor socket creation, apply `TCP_KEEPIDLE` using `market.sessions.tcp-keepalive-idle-seconds` config value when > 0. This is done via `java.net.Socket.setOption(ExtendedSocketOptions.TCP_KEEPIDLE, seconds)` (Java 11+) after QFJ accepts each connection. If the platform does not support `TCP_KEEPIDLE`, log a warning and continue.

**No new fields** required; `CancelOnDisconnectHandler` and `PendingCancelAllRegistry` are already constructor-injected.

---

### `com.soliscode.market.session.OrderContextStore`

**New method:**
```java
/**
 * Returns the count of non-terminal OrderContext entries for the given
 * sessionId. Terminal = status is FILLED, CANCELLED, or REJECTED.
 *
 * Called from CancelOnDisconnectHandler.onDisconnect() on the QFJ
 * acceptor thread. OrderContextStore is per-session-thread; this method
 * must only be called from the session's own thread or during session
 * teardown (before any other thread could modify the store).
 */
int countNonTerminal(int sessionId);
```

**Design note:** `OrderContextStore` is a per-session data structure. `countNonTerminal()` is a simple linear scan over the primary `LongObjectHashMap<OrderContext>` filtering by `sessionId` and non-terminal status. It runs once per disconnect and the cost is proportional to open order count (bounded by `max-resting-orders`).

---

### `com.soliscode.market.matching.OrderManager`

**Changes to `process(MatchingCommand, ClobMatchingEngine)`:**

The `CANCEL_ALL` path already exists in the design (`market-matching.md §5.7`). The implementation must:

1. On `commandType == 4` (CANCEL_ALL): read `sessionId` from `command.sessionId()`.
2. Look up `sessionOrders.get(sessionId)` → `LongArrayList` of orderIds.
3. For each `orderId` in the list:
   a. Look up `OrderState` in `orderStates`.
   b. Skip if already terminal (status == FILLED or CANCELLED) — idempotent.
   c. Remove from `OrderBook` (bids or asks, depending on `OrderState.side`) or `StopList`.
   d. Set `status = CANCELLED`, `leavesQty = 0`.
   e. Emit `ExecType=Cancelled` event to the session's SPSC queue (which has already been removed from routing by `CancelOnDisconnectHandler`, so the event goes to the audit queue via the off-path route).
   f. Return `OrderState` to `OrderStatePool`.
4. Remove the `sessionId` entry from `sessionOrders`.

**BookChanged coalescing:** `OrderManager` does not emit `BookChanged` events directly. `InstrumentProcessor` owns `BookChanged` emission. The coalescing flag is set on `InstrumentProcessor` before the `CANCEL_ALL` loop runs (see `InstrumentProcessor` modifications below).

**Idempotency for double CancelAll:** If a second `CancelAll` for the same `sessionId` arrives (CoD + market-close race), `sessionOrders.get(sessionId)` returns `null` (already removed in step 4) or an empty list. Either case produces no events and is handled without error.

---

### `com.soliscode.market.matching.InstrumentProcessor`

**Changes:**

`InstrumentProcessor.process(command)` routes `commandType == 4` (CANCEL_ALL) to all owned instruments, not just one. The existing `MdSbeInstrumentRouter` broadcasts `CancelAll` to all `InstrumentProcessor` instances; each processor then applies it to all instruments it owns.

**BookChanged coalescing protocol:**

```java
// Before processing the CANCEL_ALL command for this processor's instruments:
void processCancelAll(MatchingCommand cmd) {
    int sessionId = cmd.sessionId();
    // 1. Set a coalescing flag: suppress per-cancel BookChanged emission
    this.coalescing = true;
    // Track which instruments were affected
    Set<Integer> affectedInstruments = new HashSet<>();  // small; off hot path

    for (int instrumentId : ownedInstruments) {
        OrderBook book = orderBooks.get(instrumentId);
        StopList stopList = stopLists.get(instrumentId);
        int cancelledCount = orderManager.processCancelAll(sessionId, instrumentId,
                                                           book, stopList, eventEmitter);
        if (cancelledCount > 0) {
            affectedInstruments.add(instrumentId);
        }
    }

    // 2. After all cancels: emit one BookChanged per affected instrument
    this.coalescing = false;
    for (int instrumentId : affectedInstruments) {
        emitBookChanged(instrumentId);
    }
}
```

**Note:** `coalescing` is a boolean field on `InstrumentProcessor`. When `true`, `emitBookChanged()` is a no-op. This field is only accessed from the single matching thread that owns the `InstrumentProcessor`; no synchronization is needed.

---

### `com.soliscode.market.matching.MdSbeInstrumentRouter`

**Existing behavior (from `market-matching.md §5.6`):** already designed to broadcast `CancelAll` to all `InstrumentProcessor` instances:

```java
// MdSbeInstrumentRouter already routes CancelAll to all processors
if (commandType == CommandType.CANCEL_ALL.wireValue()) {
    for (InstrumentProcessor processor : allProcessors) {
        processor.enqueue(command);
    }
    return;
}
```

No implementation change required; this routing rule is already specified. The design document is confirming that no new routing logic is needed.

---

### `com.soliscode.market.audit.AuditEventConsumer`

**Changes:**

The existing `AuditEventConsumer` processes only fill events (PARTIAL_FILL, FILL). For CoD, it must also process `ExecType=Cancelled` events for sessions with a pending `CancelAll`.

**Modified `processEvent(MatchingEvent)` logic:**

```java
private void processEvent(MatchingEvent event) {
    int execType = event.execType();

    // Existing: write trade records for fills
    if (execType == ExecType.PARTIAL_FILL.code()
            || execType == ExecType.FILL.code()) {
        writeTradeRecord(event);
    }

    // New: for Cancelled events, check if this is a CoD-triggered cancel
    // and if so, store the ExecutionReport in QFJ MessageStore and
    // decrement the PendingCancelAll count via the notifier callback.
    if (execType == ExecType.CANCELLED.code()) {
        processCancelledEvent(event);
    }
}

private void processCancelledEvent(MatchingEvent event) {
    // Look up the OrderContext (session-layer data) by orderId.
    // OrderContext is available to AuditEventConsumer via the
    // OrderContextStore reference injected at construction.
    long orderId = event.orderId();
    OrderContext ctx = orderContextStore.get(orderId);
    if (ctx == null) {
        // Already cleaned up or unknown — skip.
        return;
    }

    // Store the Cancelled ExecutionReport in QFJ MessageStore.
    // This enables gap-fill replay via ResendRequest after reconnect.
    Message execReport = executionReportBuilder.buildCancelled(event, ctx);
    qfjSessionStore.store(ctx.senderCompId(), ctx.targetCompId(), execReport);

    // Notify the registry that one more cancel has been confirmed.
    // When all pending cancels for the session are confirmed,
    // the notifier clears the PendingCancelAllRegistry entry.
    if (codCompletionNotifier != null) {
        codCompletionNotifier.onCodComplete(
            ctx.senderCompId(), ctx.targetCompId());
    }
}
```

**New constructor parameters:**
```java
public AuditEventConsumer(
    Supplier<MatchingEvent> eventSource,
    TradeRecordWriter tradeRecordWriter,
    AuditEventLogWatermark watermark,
    AuditMetrics metrics,
    int batchSize,
    OrderContextStore orderContextStore,          // NEW
    ExecutionReportBuilder executionReportBuilder, // NEW (shared ref, read-only calls)
    QfjMessageStoreWriter qfjMessageStoreWriter,   // NEW
    CodCompletionNotifier codCompletionNotifier    // NEW (may be null if CoD disabled)
)
```

**Design note on `OrderContextStore` access from the audit thread:** `OrderContextStore` is documented as a per-session thread data structure (`market-session.md §8.1`). Accessing it from the audit thread would normally violate the single-owner invariant. However, at the time the audit consumer processes a `Cancelled` event for a disconnected session, the session thread has already been torn down (its SPSC queue was removed). The `OrderContext` entries for the disconnected session are effectively immutable: no session thread is writing to them. A read-only access from the audit thread is therefore safe in practice.

To make this safe by design without introducing synchronization on the hot path, the wiring in `market-app` must ensure that:
1. `CancelOnDisconnectHandler.onDisconnect()` tears down the SPSC queue *before* returning (preventing the session thread from further modifying `OrderContextStore` entries).
2. The audit consumer only reads — never writes — `OrderContext` entries for disconnected sessions.

This is an acceptable violation of the pure single-owner model, similar to how `EventLogCatchUpReader` reads `OrderContextStore` at startup before any session threads run. Document this access pattern in a code comment.

An alternative is to snapshot the relevant `OrderContext` fields (senderCompId, targetCompId, clOrdId) into the `MatchingEvent` during `CancelAll` processing in the matching layer. This would eliminate the cross-thread read but requires extending the `MatchingEvent` SBE schema. This approach is deferred to a future version; the cross-thread read at session teardown is acceptable for v1.

---

## Data Flow

### Disconnect → CancelAll → Reconnect

```
FIX Client (TCP disconnect or Logout)
    |
    v
MarketAcceptor.onLogout(SessionID)
    |
    +--> CancelOnDisconnectHandler.onDisconnect(sessionId, fixSessionId)
         |
         +--> ParticipantRegistry.isCodEnabled(fixSessionId)  [check config]
         |    [if false: skip all steps; teardown SPSC; return]
         |
         +--> OrderContextStore.countNonTerminal(sessionId)   [snapshot pendingCount]
         |    [if 0: skip CancelAll; return]
         |
         +--> SessionDispatcher.removeSpsc(sessionId)         [discard routing]
         |
         +--> [encode CancelAll: commandType=4, sessionId=N, all other fields zero]
         +--> SessionDispatcher.dispatch(cancelAllCmd)         [broadcast to all shards]
         |
         +--> PendingCancelAllRegistry.register(sessionId,
                  senderCompId, targetCompId, pendingCount)
    |
    v
MPSC Inbound Queue (one per shard)
    |
    v
[matching thread T5 — MdSbeInstrumentRouter]
    |
    +--> broadcast CancelAll to all InstrumentProcessor instances
    |
    v
InstrumentProcessor.processCancelAll(cmd)
    |
    +--> set coalescing=true
    +--> [for each owned instrument]:
    |       OrderManager.processCancelAll(sessionId, instrumentId, book, stopList)
    |           --> cancel each order (book + stop list)
    |           --> emit ExecType=Cancelled per order
    |               --> route to audit queue (SPSC removed, events go off-path only)
    +--> set coalescing=false
    +--> [for each affected instrument]: emitBookChanged(instrumentId)
    |
    v
Audit Queue / Chronicle Queue (Topology B/C)
    |
    v
AuditEventConsumer (audit thread T7)
    |
    +--> processEvent(ExecType=Cancelled)
    |       --> look up OrderContext by orderId
    |       --> build Cancelled ExecutionReport
    |       --> store in QFJ MessageStore (for gap-fill)
    |       --> CodCompletionNotifier.onCodComplete(senderCompId, targetCompId)
    |               --> PendingCancelAllRegistry.decrementAndClearIfZero(...)
    |               [when pendingCount reaches 0: entry removed]
    |
    v
[later: client reconnects]
    |
    v
MarketAcceptor.onLogon(SessionID)
    +--> PendingCancelAllRegistry.contains(senderCompId, targetCompId)
         [if present: RejectLogon -- client must retry]
         [if absent: proceed with fresh sessionId assignment]
    |
    v
Client establishes new session (fresh sessionId)
    |
    +--> ResendRequest from client (for missed sequence range)
    +--> QFJ replays Cancelled ExecutionReports from MessageStore
```

### Racing Fill

If a `Fill` event arrives in the SPSC queue before the `CancelAll` command is processed by the matching layer:

- The fill arrives on the audit path (SPSC already removed; event goes to audit queue only).
- `AuditEventConsumer.processEvent(ExecType=Fill)` writes the trade record and calls `codCompletionNotifier.onCodComplete(...)` (since the fill resolves the order, it counts toward `pendingCount` resolution).
- When the subsequent `CancelAll` reaches the matching layer, `OrderManager` finds the order already in terminal state and skips it (idempotent).

---

## Configuration

The following configuration parameters are directly used by this feature. All parameters are already catalogued in `market-session.md §6` and `docs/system-design/features/008-cancel-on-disconnect/requirements.md`.

| Parameter | Type | Default | Owner | Purpose |
|-----------|------|---------|-------|---------|
| `market.sessions[].cancel-on-disconnect` | boolean | `true` | `ParticipantRegistry` (loaded from `SessionConfig`) | Guards `CancelOnDisconnectHandler.onDisconnect()` |
| `market.sessions.tcp-keepalive-idle-seconds` | int | `10` | `MarketAcceptor` (socket creation) | Sets `TCP_KEEPIDLE`; enables `SO_KEEPALIVE` when > 0; bounds unexpected-disconnect CoD latency |

**YAML example:**

```yaml
market:
  sessions:
    tcp-keepalive-idle-seconds: 10
    - server-comp-id: MARKET
      client-comp-id: CLIENT1
      heartbeat-interval: 30
      cancel-on-disconnect: true
    - server-comp-id: MARKET
      client-comp-id: CLIENT2
      heartbeat-interval: 10
      cancel-on-disconnect: false   # GTC orders survive disconnect; cancelled at market close
```

**JDBC:** The `cancel_on_disconnect` column in `market_sessions` (from `V1__init_config_tables.sql`) already carries this flag. No schema migration is needed.

**Validation at startup (`MarketConfigValidator`):** No new constraints. The existing `min-heartbeat-interval` validation covers `HeartBtInt` lower bounds. `tcp-keepalive-idle-seconds` accepts any non-negative integer; 0 disables the feature.

---

## Error Handling

| Condition | Detection Point | Behavior |
|-----------|----------------|---------|
| Reconnect during pending CancelAll | `MarketAcceptor.onLogon()` checks `PendingCancelAllRegistry` | `RejectLogon` thrown; client receives FIX `Logout`; QFJ reconnect timer retries |
| Racing fill before CancelAll processed | `AuditEventConsumer` receives `ExecType=Fill` for a session in `PendingCancelAllRegistry` | Fill processed normally; `codCompletionNotifier.onCodComplete()` called; counts toward `pendingCount` resolution |
| Double CancelAll (CoD + market close) | `OrderManager.processCancelAll()` finds empty `sessionOrders` on second call | No events emitted; no error; `pendingCount` already resolved by first CancelAll's events |
| `SessionDispatcher.dispatch(cancelAll)` returns `false` (queue full) | `CancelOnDisconnectHandler.onDisconnect()` | Log ERROR with sessionId; still register in `PendingCancelAllRegistry` (gate blocks reconnect indefinitely until operators investigate); increment `queue.inbound.overflow` counter |
| `OrderContextStore.countNonTerminal()` returns 0 | `CancelOnDisconnectHandler.onDisconnect()` | Skip CancelAll; skip registry entry; proceed to teardown immediately |
| `OrderContext` not found in audit consumer | `AuditEventConsumer.processCancelledEvent()` | Log WARN with orderId; skip `onCodComplete` call; this could leave `pendingCount` stuck if it happens for every cancel. To avoid this, `pendingCount` could instead be decremented for every `ExecType=Cancelled` event regardless of OrderContext presence. The simpler approach: always call `onCodComplete` for every `Cancelled` event that arrives for a session in the registry, treating the event itself as the unit of completion (not the OrderContext lookup). |
| SessionId wrap-around (65,535 Logons) | `MarketAcceptor.allocateSessionId()` | Skips any `sessionId` present in `activeSessions` or `PendingCancelAllRegistry.containsSessionId()` |
| `TCP_KEEPIDLE` not supported by JVM/OS | `MarketAcceptor` socket setup | Log WARN once at startup; proceed without the keepalive option; CoD detection falls back to `HeartBtInt`-based timeout |

**Resolution of OrderContext-missing edge case:** The simpler and safer approach is to count the `Cancelled` events directly:

- `PendingCancelAllRegistry` stores `AtomicInteger pendingCount` per session.
- `AuditEventConsumer` calls `codCompletionNotifier.onCodComplete(senderCompId, targetCompId)` for every `ExecType=Cancelled` event whose `orderId`'s upper-16-bits match a session in the registry, **regardless** of whether `OrderContext` is found.
- The `OrderContext` lookup is used only for building the `ExecutionReport` to store in `MessageStore`. If it fails, the report is skipped but the count is still decremented. This prevents a stuck gate.

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation Path |
|-------|-----------|-------------------|
| AC-COD-01 | Clean Logout triggers CancelAll for all open orders when CoD=true | `MarketAcceptor.onLogout()` → `CancelOnDisconnectHandler.onDisconnect()` → `SessionDispatcher.dispatch(CancelAll)` |
| AC-COD-02a | TCP FIN/ACK disconnect triggers CancelAll when CoD=true | QFJ detects socket close in its heartbeat loop, fires `onLogout()`. Same path as AC-COD-01. |
| AC-COD-02b | Heartbeat timeout triggers CancelAll; cancellation fires after QFJ detection cycle | QFJ sends `TestRequest` after `HeartBtInt` without response; fires `onLogout()` after second interval. `tcp-keepalive-idle-seconds` bounds this to `min(2×HeartBtInt, tcp-keepalive-idle-seconds + ~5 s)` when configured. |
| AC-COD-03 | No CancelAll sent when CoD=false | `CancelOnDisconnectHandler` checks `ParticipantRegistry.isCodEnabled()`; returns no-op. |
| AC-COD-04 | Reconnect attempt during pending CancelAll receives Logout | `MarketAcceptor.onLogon()` checks `PendingCancelAllRegistry.contains(senderCompId, targetCompId)`; throws `RejectLogon`. |
| AC-COD-05 | Reconnect succeeds after all CoD Cancelled events processed by audit consumer | `AuditEventConsumer` decrements `pendingCount` per event via `codCompletionNotifier`; when 0, registry entry removed; `onLogon()` check passes. |
| AC-COD-06 | Reconnecting client receives ExecType=Cancelled via ResendRequest | `AuditEventConsumer.processCancelledEvent()` stores `ExecutionReport` in QFJ `MessageStore`; QFJ gap-fill replays on `ResendRequest`. |
| AC-COD-07 | Racing fill resolves correctly; `pendingCount` decremented | `AuditEventConsumer.processEvent(ExecType=Fill)` calls `onCodComplete()` for sessions in registry; count decremented. |
| AC-COD-08 | New session assigned fresh sessionId; old orders not affected | `MarketAcceptor.allocateSessionId()` always increments counter; new sessionId never matches old `CancelAll` target. |
| AC-COD-09 | Double CancelAll idempotent; no duplicate reports | `OrderManager.processCancelAll()` skips already-terminal orders; second call on empty `sessionOrders` produces no events. |
| AC-COD-10 | CoD=false sessions have GTC orders cancelled at market close | `TradingScheduler.marketClose()` iterates all active `sessionId`s and dispatches `CancelAll` per session regardless of CoD flag. |
| AC-COD-13 | Reconnect blocked until pendingCount reaches zero | `PendingCancelAllRegistry.decrementAndClearIfZero` removes the entry only when the per-shard counter hits zero; `MarketAcceptor.onLogon` reads `contains(senderCompId, targetCompId)` to gate reconnection. |
| AC-COD-14 | sessionId-based decrement honors the same semantics | `PendingCancelAllRegistry.decrementBySessionId` resolves the secondary index then delegates to the same compound-key counter. |
| AC-COD-15 | Independent CompID pairs are isolated | `PendingCancelAllRegistry.pendingByCompId` keys on `senderCompId:targetCompId` so unrelated pairs never collide. |

---

## Concurrency Notes

### Thread ownership for new classes

| State | Owner Thread | Mechanism |
|-------|-------------|-----------|
| `PendingCancelAllRegistry.pending` | Multiple writers (session/acceptor threads), multiple readers (session threads at Logon) | `ConcurrentHashMap` with `AtomicInteger` values |
| `CancelOnDisconnectHandler` (stateless) | QFJ acceptor thread (T1) | No shared state beyond injected dependencies |
| `InstrumentProcessor.coalescing` flag | `matching-{N}` thread (T5) | Single-threaded; no synchronization needed |
| `AuditEventConsumer` additions | `audit-consumer` thread (T7) | Single-threaded; no synchronization needed |

### SPSC removal ordering

`CancelOnDisconnectHandler.onDisconnect()` removes the session's SPSC routing **before** enqueuing the `CancelAll` command:

1. `SessionDispatcher.removeSpsc(sessionId)` — atomic write to routing table.
2. `SessionDispatcher.dispatch(cancelAllCmd)` — enqueue to MPSC.

This ordering guarantees that any `ExecType=Cancelled` events produced by the `CancelAll` processing are never routed to the dead SPSC. Events produced after step 1 go only to the audit path.

If the SPSC were removed after the CancelAll enqueue, a timing window would exist where a `Cancelled` event could be routed to a SPSC that is being torn down concurrently. The chosen ordering eliminates this race.

### `PendingCancelAllRegistry` concurrency model

- `register()` is called once per disconnect from the QFJ acceptor thread.
- `decrementAndClearIfZero()` is called from the audit consumer thread (T7) for each `Cancelled` event.
- `contains()` is called from QFJ acceptor threads (T1) at Logon time.

All three operations are non-blocking and lock-free via `ConcurrentHashMap` + `AtomicInteger.decrementAndGet()`. No synchronization or locking is needed.

### `OrderContextStore` cross-thread read

As discussed in the Modified Classes section, `AuditEventConsumer` reads (but does not write) `OrderContext` entries for disconnected sessions. This is safe because:
1. The session thread has been torn down before the audit consumer processes the events.
2. `OrderContext` entries for the disconnected session are immutable from the session thread's perspective at that point.

This must be documented in code comments at both the `AuditEventConsumer.processCancelledEvent()` call site and in `OrderContextStore` class-level Javadoc.

### `CodCompletionNotifier` — placement in module graph

`CodCompletionNotifier` is an interface whose implementation calls `PendingCancelAllRegistry` (in `market-session`). If `CodCompletionNotifier` is defined in `market-api`, `market-audit` can depend on it without a `market-session` dependency. The implementation (a lambda or anonymous class) lives in `market-app` wiring, which may depend on both. This preserves layer isolation.

If `CodCompletionNotifier` is defined in `market-session`, `market-audit` would need a compile-time dependency on `market-session`, which is a violation. Therefore `CodCompletionNotifier` must live in `market-api`.

### `TradingScheduler` CancelAll for CoD=false sessions (AC-COD-10)

`TradingScheduler` (in `market-app`) already dispatches `CancelAll` per active `sessionId` at market close. CoD=false sessions are included: `cancel-on-disconnect: false` exempts only disconnect-triggered cancellation. Market-close CancelAll always fires for all sessions. No special logic is needed in `CancelOnDisconnectHandler` for this case.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 005 — FIX Session | `MarketAcceptor.onLogout()` is the dispatch point. QFJ `onLogout` fires for both clean Logout and unexpected TCP disconnect. |
| 004 — Pre-Trade Checks | `TradingScheduler` (market-close CancelAll) reuses the same `SessionDispatcher.dispatch(CancelAll)` path and the same `OrderManager.processCancelAll()` logic. |
| 006 — Market Data | `BookChanged` coalescing during `CancelAll` reduces event volume from O(N orders) to O(instruments); implemented in `InstrumentProcessor`. `SnapshotPublisher` receives one snapshot per instrument after each CancelAll, not one per cancelled order. |
| 009 — Persistence | CoD `Cancelled` ExecutionReports are stored in QFJ `FileStore` (not Chronicle Queue) by `AuditEventConsumer`. Gap-fill replay via `ResendRequest` uses standard QFJ `MessageStore` API. In Topology B/C, the `EventLogCatchUpReader` also processes any `Cancelled` events from the matching-layer event log on session-layer restart, providing a second path for recovery (idempotent, deduplicated by `DuplicateEventFilter`). |
| 014 — Session HA | After matching-layer failover, replayed `Cancelled` events for CoD sessions must be deduplicated by `DuplicateEventFilter` in `SessionHandler`. The filter is already specified for this purpose. |
