# Feature Implementation Design: 002 — Order Lifecycle

> Source: docs/system-design/features/002-order-lifecycle/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

Feature 002 defines the complete order lifecycle: the valid states an order may occupy, state transitions, the FIX execution reports emitted at each transition, fill-tracking mechanics (`cumQty`, `cumNotional`, `leavesQty`, `avgPx`), cancel and cancel/replace request processing, the `pendingReplace` guard against concurrent modification, and stop order lifecycle (acceptance → resting in stop list → trigger → re-entry as market/limit).

This feature spans two modules: `market-matching` (authoritative state via `OrderState` and `OrderManager`) and `market-session` (FIX translation, session-layer guard logic, `OrderContext`/`OrderContextStore`, `ExecutionReportBuilder`). No new modules are required. All classes that implement this feature were introduced by Feature 001 or are already defined in the module designs; this feature specifies the exact method bodies, state transitions, and invariants they must enforce.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-matching` | Modified | `OrderManager.process()` — lifecycle dispatch; `OrderState` — status field and pool release trigger; `InstrumentProcessor` — event routing and stop re-entry |
| `market-session` | Modified | `FIXTranslator` — cancel/cancel-replace translation with `pendingReplace` guard; `OrderContextStore` — `clOrdId` secondary index lifecycle and `updateClOrdId()`; `ExecutionReportBuilder` — ExecType mapping, `OrdStatus` derivation, fill tracking, `pendingReplace` clearance; `OrderContext` — `pendingReplace` field, `cumNotional` accumulator |
| `market-api` | No change | All required enums (`ExecType`, `OrderType`, `Side`, `TimeInForce`) and message accessor interfaces already defined in Feature 001 |

---

## SBE Wire Format Changes

No new SBE templates are required. The existing `MatchingCommand` (templateId=1, 72 bytes) and `MatchingEvent` (templateId=2, 52 bytes) schemas cover all fields needed by the order lifecycle.

**Fields directly exercised by this feature:**

| Message | Field | Wire Value(s) Used | Notes |
|---------|-------|-------------------|-------|
| `MatchingCommand` | `commandType` | 2=Cancel, 3=CancelReplace | New order path already covered by Feature 001 |
| `MatchingEvent` | `execType` | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired | Full set used by this feature |
| `MatchingEvent` | `fillPrice` | int64 fixed-point × 10⁹ | Non-zero only on PartialFill and Fill events |
| `MatchingEvent` | `fillQuantity` | int64 | Non-zero only on PartialFill and Fill events |
| `MatchingEvent` | `leavesQuantity` | int64 | Present on every event |
| `MatchingEvent` | `cumulativeQuantity` | int64 | Present on every event; updated by matching layer |

**SBE-to-FIX ExecType mapping** (performed by `ExecutionReportBuilder`):

| SBE wireValue | FIX 4.4 ExecType wire value | FIX 4.4 Symbolic | Notes |
|--------------|----------------------------|------------------|-------|
| 0 | `0` | New | |
| 1 | `F` | Trade | `leavesQty > 0` → `OrdStatus=1` |
| 2 | `F` | Trade | `leavesQty = 0` → `OrdStatus=2` |
| 3 | `4` | Cancelled | |
| 4 | `8` | Rejected | |
| 5 | `5` | Replace | `OrdStatus` reflects current fill state |
| 6 | `C` | Expired | |

---

## New Classes

Feature 002 introduces no new classes. All necessary classes were defined in Feature 001 (`OrderState`, `OrderManager`, `OrderEntry`, `InstrumentProcessor`) or are defined in the existing `market-session` module design (`OrderContext`, `OrderContextStore`, `ExecutionReportBuilder`, `FIXTranslator`). This feature specifies the behavioral contracts that those classes must implement.

---

## Modified Classes

### `OrderState` (`com.soliscode.market.matching`)

**Changes:**

Add a `timeInForce` field to track whether an order is Day/GTC/GTD/IOC/FOK, enabling `OrderManager` to distinguish order categories when generating system-initiated cancellations (e.g. market close Day cancellation, IOC residual). The `ExecType.EXPIRED` path requires the matching layer to emit `execType=6` rather than `execType=3` when the trigger is GTD expiry via `GtdExpiryMonitor`.

```java
// Additional field in OrderState
private int timeInForce;   // TimeInForce.wireValue(); used to distinguish EXPIRED vs CANCELLED

public static final int EXPIRED = 3;  // third terminal status code (alongside FILLED=1, CANCELLED=2)
```

Pool release trigger: `OrderState` is returned to `OrderStatePool` when the matching layer sets `status` to `FILLED`, `CANCELLED`, or `EXPIRED` — i.e., when `leavesQty` reaches zero via a fill, when a cancel command is applied, or when a GTD expiry cancel command is applied with the `EXPIRED` flag set.

---

### `OrderManager` (`com.soliscode.market.matching`)

**Changes:** Implement the full lifecycle dispatch logic in `process()`, add `cancelOne()` helper for individual order cancellation, add `expireOne()` for GTD expiry, and enforce correct `ExecType` on each path.

#### `process()` dispatch

```java
List<MatchingEvent> process(MatchingCommand command, ClobMatchingEngine engine, StopList stopList) {
    switch (command.commandType()) {
        case NEW_ORDER  -> processNewOrder(command, engine, stopList);
        case CANCEL     -> processCancel(command, engine, stopList);
        case CANCEL_REPLACE -> processCancelReplace(command, engine, stopList);
        case CANCEL_ALL -> cancelAll(command.sessionId(), engine, stopList, resultList);
    }
    return resultList;
}
```

#### `processNewOrder()`

1. Claim `OrderState` from pool; set `status=WORKING`, `leavesQty=quantity`, `cumQty=0`, `timeInForce=command.timeInForce()`.
2. Register in `sessionOrders[sessionId]`.
3. Emit `MutableMatchingEvent` with `execType=NEW`, `leavesQty=quantity`, `cumQty=0`, `fillPrice=0`, `fillQty=0`. Route to session SPSC.
4. If `orderType` is `STOP` or `STOP_LIMIT`: add to `StopList` (no CLOB submit); return.
5. Otherwise: call `engine.submit(command)`; route each fill event from `resultList`; update `OrderState` from each fill event.
6. After `engine.submit()` returns: if `leavesQty=0`, release `OrderState` to pool.

#### `processCancel()`

1. Lookup `OrderState` by `orderId`; if not found or already terminal, emit `ExecType=Rejected` (session layer maps to `OrderCancelReject`).
2. If order is in stop list: call `stopList.remove(orderId)`; else call `engine.submit(cancelCommand)`.
3. Set `OrderState.status=CANCELLED`.
4. Emit `MutableMatchingEvent` with `execType=CANCELLED`, current `leavesQty`, current `cumQty`.
5. Remove from `sessionOrders[sessionId]`. Release `OrderState` to pool.

#### GTD Expiry (`GtdExpiryMonitor` path)

The `GtdExpiryMonitor` synthesizes a `Cancel` command with a special marker distinguishing expiry from a user-initiated cancel. `OrderManager` detects this marker and emits `execType=EXPIRED` instead of `execType=CANCELLED`. The `OrderState.status` is set to `EXPIRED` (treated identically to `CANCELLED` for pool release and `sessionOrders` cleanup).

```java
// GTD expiry synthetic command carries commandType=CANCEL with a reserved side value (e.g. side=2)
// acting as the expiry marker. InstrumentProcessor sets execType=EXPIRED on the produced event.
// Alternative: add a boolean `isExpiry` field to MutableMatchingCommand.
```

The preferred design is a dedicated boolean field `isExpiry` on `MutableMatchingCommand` (the mutable POJO used for synthetic commands). This avoids overloading existing fields. The `GtdExpiryMonitor` sets `isExpiry=true` on the synthesized cancel command. `OrderManager.processCancel()` checks `command.isExpiry()` to choose `execType=EXPIRED` vs `execType=CANCELLED`.

#### `processCancelReplace()`

1. Lookup `OrderState`; if not found or terminal, emit `ExecType=Rejected`.
2. Emit `ExecType=Replace` event **before** submitting to the engine (Rule 7 — Replace report precedes any fill reports).
3. Update `OrderState.leavesQty` to `command.quantity() - OrderState.cumQty` (new leaves quantity after replace).
4. Call `engine.submit(cancelReplaceCommand)`; route any fill events.
5. After submission: update `OrderState` from fill events if any; if fully filled, release to pool.

The `ExecType=Replace` event carries:
- `execType=REPLACE` (SBE 5)
- `leavesQty` = new leaves quantity (new quantity minus cumQty)
- `cumQty` = current cumQty (unchanged by the replace itself)
- `fillPrice=0`, `fillQty=0`

---

### `InstrumentProcessor` (`com.soliscode.market.matching`)

**Changes:** Add stop re-entry report emission before synthetic command submission.

When `StopList.checkTriggers()` returns triggered stop entries, `InstrumentProcessor` must:

1. For each triggered `StopEntry`:
   a. Emit `ExecType=New, OrdStatus=New` with the **converted** `OrdType` (Market if Stop; Limit if StopLimit). This is the "trigger report" — emitted before matching.
   b. Populate `MutableMatchingCommand` (the pre-allocated synthetic command) with the converted order parameters.
   c. Call `OrderManager.process(syntheticCommand, engine, stopList)` — the `OrderState` already exists (was claimed at original acceptance); it continues through the normal matching path.

The `MutableMatchingEvent` for the trigger report uses `execType=NEW` and sets the `orderType` field to the converted value (Market or Limit) to signal the trigger to the session layer.

**Note:** The trigger `ExecType=New` report is unconditionally emitted even if the triggered order immediately fills completely. This ensures the client always receives explicit trigger notification before fill reports.

---

### `OrderContext` (`com.soliscode.market.api`)

**Changes:** Add fields required to support Feature 002 lifecycle semantics.

```java
public final class OrderContext {
    // Existing fields (from Feature 001 and market-session design)
    private long   orderId;
    private String clOrdId;
    private int    side;           // FIX tag 54 wire value
    private int    ordType;        // FIX tag 40 wire value (original, for trigger report)
    private int    timeInForce;    // FIX tag 59 wire value
    private String symbol;
    private String account;
    private int    instrumentId;
    private int    sessionId;
    private String senderCompId;
    private String targetCompId;
    private long   leavesQty;
    private int    firmId;

    // Feature 002 additions
    private long   cumQty;         // accumulated filled quantity
    private long   cumNotionalHi;  // accumulated (fillPrice × fillQty) as a 128-bit sum (WideSum, T-0290)
    private long   cumNotionalLo;  //   high and low words; used to compute avgPx
    private boolean pendingReplace; // true when a CancelReplaceRequest is in-flight

    // For stop trigger report: OrdType to emit in the trigger ExecType=New
    // Set by ExecutionReportBuilder when it processes the trigger event from the matching layer
    private int    triggeredOrdType;  // 1=Market or 2=Limit; 0 if not a triggered stop
}
```

`cumNotional` is the sum of `fillPrice × fillQty` in price units (× 10⁹) × quantity, held as a signed 128-bit value in two `long`s (`WideSum`, ADR 046): at 10⁹ a `long` would overflow once the quantity passes about 9 × 10⁷ at a price of 100. `avgPx` is computed on demand as `cumNotional / cumQty` rounded half up to the price scale (`WideSum.divideRoundHalfUp`) and sent on FIX at full precision without trailing zeros. It never crosses a process.

---

### `OrderContextStore` (`com.soliscode.market.session`)

**Changes:** Add `updateClOrdId()` and strengthen `clOrdId` retention semantics per Feature 002 Rule 4.

```java
// Update clOrdId secondary index on cancel/replace confirmation
void updateClOrdId(long orderId, String oldClOrdId, String newClOrdId) {
    byClOrdId.remove(oldClOrdId);
    byClOrdId.put(newClOrdId, orderId);
    OrderContext ctx = byOrderId.get(orderId);
    ctx.setClOrdId(newClOrdId);
    // In Topology B/C: append update record to Chronicle Queue log
}

// Check if a clOrdId was ever used in this session (including terminal orders)
// Prevents reuse per Rule D-1 (Feature 004)
boolean isClOrdIdUsed(String clOrdId) {
    return byClOrdId.containsKey(clOrdId);
}
```

**Retention invariant:** `clOrdId → orderId` entries for terminal orders are **not** removed from `byClOrdId` during the session's lifetime. They are removed only on session teardown (`onLogout`). This prevents accidental `clOrdId` reuse for a recently terminal order. The secondary index `byOrderId` retains terminal `OrderContext` entries as well, pruned only on session teardown.

---

### `FIXTranslator` (`com.soliscode.market.session`)

**Changes:** Add cancel-request and cancel/replace-request translation with full `pendingReplace` guard and session-layer validation (Rules 6 and 7).

#### `translateCancel()` logic

```java
MatchingCommand translateCancel(Message ocr, int sessionId) {
    // Rule 6.1: origClOrdId must be present
    if (!ocr.isSetField(OrigClOrdID.FIELD)) return sendCancelReject(ocr, UNKNOWN_ORDER, 1);

    String origClOrdId = ocr.getString(OrigClOrdID.FIELD);
    // Rule 6.2: must resolve to a known order
    Long orderId = orderContextStore.lookupByClOrdId(origClOrdId);
    if (orderId == null) return sendCancelReject(ocr, UNKNOWN_ORDER, 1);

    OrderContext ctx = orderContextStore.get(orderId);
    // Rule 6.3: must not be terminal
    if (isTerminal(ctx)) return sendCancelReject(ocr, TOO_LATE_TO_CANCEL, 1);
    // pendingReplace guard (Rule 6 via domain model)
    if (ctx.isPendingReplace()) return sendCancelReject(ocr, ORDER_ALREADY_PENDING, 1);
    // Rule 6.4: symbol must match
    if (!ocr.getString(Symbol.FIELD).equals(ctx.symbol())) return sendCancelReject(ocr, UNKNOWN_ORDER, 1);

    return commandBuilder.cancel(orderId, instrumentRegistry.lookup(ctx.symbol()));
}
```

#### `translateCancelReplace()` logic

```java
MatchingCommand translateCancelReplace(Message ocr, int sessionId) {
    // Rule 7.1: origClOrdId must resolve to a non-terminal order
    String origClOrdId = ocr.getString(OrigClOrdID.FIELD);
    Long orderId = orderContextStore.lookupByClOrdId(origClOrdId);
    if (orderId == null) return sendCancelReject(ocr, UNKNOWN_ORDER, 2);

    OrderContext ctx = orderContextStore.get(orderId);
    if (isTerminal(ctx)) return sendCancelReject(ocr, TOO_LATE_TO_CANCEL, 2);

    // Rule 7.6: pendingReplace guard — checked before all other field validations
    if (ctx.isPendingReplace()) return sendCancelReject(ocr, ORDER_ALREADY_PENDING, 2);

    String newClOrdId = ocr.getString(ClOrdID.FIELD);
    // Rule 7.2: new clOrdId must not already be in use for an active order
    if (orderContextStore.isClOrdIdUsed(newClOrdId)) return sendCancelReject(ocr, DUPLICATE_CLORDID, 2);
    // Rule 7.3: symbol match
    if (!ocr.getString(Symbol.FIELD).equals(ctx.symbol())) return sendCancelReject(ocr, UNKNOWN_ORDER, 2);

    long newQty = ocr.getLong(OrderQty.FIELD);
    // Rule 7.5: new qty must be >= cumQty
    if (newQty < ctx.cumQty()) return sendCancelReject(ocr, INVALID_QUANTITY, 2);
    // Rule 7.4: at least one of price or qty must differ
    long newPrice = toFixedPoint(ocr, Price.FIELD);
    if (newPrice == ctx.price() && newQty == ctx.leavesQty() + ctx.cumQty())
        return sendCancelReject(ocr, NO_CHANGE, 2);

    // Set pendingReplace flag before sending command to queue
    ctx.setPendingReplace(true);

    return commandBuilder.cancelReplace(orderId, instrumentRegistry.lookup(ctx.symbol()),
        ctx.side(), newPrice, newQty);
}
```

The `pendingReplace` flag is set on `OrderContext` **before** the `CancelReplace` command is written to the matching queue. This is critical: if the flag were set after `send()`, a fill event could arrive at the session thread (via `SessionHandler.drainEvents()`) between the `send()` call and the flag set, and that fill event would be processed without `pendingReplace` being set, creating an inconsistent state.

---

### `ExecutionReportBuilder` (`com.soliscode.market.session`)

**Changes:** Implement the complete SBE-to-FIX translation logic with fill tracking, `pendingReplace` clearance, and stop-trigger report handling.

#### Fill tracking

```java
Message build(MatchingEvent event, OrderContext ctx) {
    // Update fill tracking on fill events
    if (event.fillQuantity() > 0) {
        ctx.setCumQty(ctx.cumQty() + event.fillQuantity());
        ctx.setCumNotional(ctx.cumNotional()
            + event.fillPrice() * event.fillQuantity());  // fixed-point accumulation
        ctx.setLeavesQty(event.leavesQuantity());
    }

    // ... build FIX ExecutionReport message (see market-session.md §5.5 for full detail)
}
```

#### `pendingReplace` clearance

The flag is cleared when **any resolution event** arrives for the order:

```java
private boolean isResolutionEvent(int sbeExecType) {
    return sbeExecType == ExecType.REPLACE.wireValue()     // 5
        || sbeExecType == ExecType.FILL.wireValue()        // 2
        || sbeExecType == ExecType.CANCELLED.wireValue()   // 3
        || sbeExecType == ExecType.REJECTED.wireValue()    // 4
        || sbeExecType == ExecType.EXPIRED.wireValue();    // 6
}
// ExecType.PARTIAL_FILL (1) does NOT clear the flag.
```

#### `OrdStatus` derivation

```java
char deriveOrdStatus(MatchingEvent event) {
    int sbeType = event.execType();
    if (sbeType == ExecType.PARTIAL_FILL.wireValue()) return '1';  // Partially Filled
    if (sbeType == ExecType.FILL.wireValue())         return '2';  // Filled
    if (sbeType == ExecType.CANCELLED.wireValue())    return '4';  // Cancelled
    if (sbeType == ExecType.REJECTED.wireValue())     return '8';  // Rejected
    if (sbeType == ExecType.EXPIRED.wireValue())      return 'C';  // Expired
    if (sbeType == ExecType.REPLACE.wireValue()) {
        // Reflect current fill state
        if (ctx.cumQty() > 0 && ctx.leavesQty() > 0) return '1';
        if (ctx.cumQty() > 0 && ctx.leavesQty() == 0) return '2';
        return '0';
    }
    return '0';  // New
}
```

#### `clOrdId` update on ExecType=Replace

> **Superseded (T-0219, T-0387).** `pendingNewClOrdId` was never built. The session layer renames the order to the request's `ClOrdID` when it accepts a cancel or cancel/replace (`orderContextStore.updateClOrdId`) and records what it changed in `MutableOrderContext.PendingRequest`. Until the request is confirmed, `ArtioExecutionReportBuilder` reports the order under `MutableOrderContext.lastAcceptedClOrdId()`, the request's `priorClOrdId`; only the request's confirmation carries the request's `ClOrdID`. The design below is kept as it was written.

When `execType=REPLACE` is received, `ExecutionReportBuilder` calls `orderContextStore.updateClOrdId()` to apply the new `clOrdId` that was stored on the `OrderContext` by `FIXTranslator` at the time of the `CancelReplaceRequest`:

```java
if (sbeExecType == ExecType.REPLACE.wireValue()) {
    orderContextStore.updateClOrdId(ctx.orderId(), ctx.clOrdId(), ctx.pendingNewClOrdId());
    ctx.setPendingNewClOrdId(null);
    ctx.setPendingReplace(false);
}
```

`pendingNewClOrdId` is a transient field on `OrderContext` set by `FIXTranslator` when it accepts a `CancelReplaceRequest`. It is cleared immediately after `updateClOrdId()` is called.

#### Stop trigger report (`execType=NEW` with converted `OrdType`)

The matching layer emits a `MatchingEvent` with `execType=NEW` for the stop trigger. The event carries the converted `OrdType` in the reserved `orderType` field of `MutableMatchingEvent` (added specifically for this purpose — see Modified Classes note below). `ExecutionReportBuilder` detects the trigger report by checking whether the incoming `OrdType` differs from the `OrderContext.ordType`:

```java
// Stop trigger detection: execType=NEW and ordType changed
boolean isStopTriggerReport = (event.execType() == ExecType.NEW.wireValue())
    && (event.orderType() != 0)
    && (event.orderType() != ctx.ordType());
if (isStopTriggerReport) {
    ctx.setTriggeredOrdType(event.orderType());
    // OrdType in ExecutionReport uses ctx.triggeredOrdType() for the second ExecType=New
}
```

---

### `MutableMatchingEvent` (`com.soliscode.market.matching`)

**Changes:** Add an `orderType` field to carry the converted order type in stop-trigger `ExecType=New` reports.

```java
private int orderType;   // 0 = not a stop trigger report; non-zero = converted OrdType value
                         // 1=Market (triggered Stop), 2=Limit (triggered StopLimit)
```

This field is set by `InstrumentProcessor` when emitting the trigger report, and read by `ExecutionReportBuilder` in the session layer to detect and annotate the trigger `ExecType=New`.

---

## Data Flow

### New Limit Order — Accepted, Partially Filled, Then Cancelled

```
FIX Client                 Session Layer                  Matching Layer
    |                           |                               |
    |-- NewOrderSingle -------->|                               |
    |                           | FIXTranslator:                |
    |                           |  validate, assign orderId,    |
    |                           |  create OrderContext,         |
    |                           |  build MatchingCommand        |
    |                           |-- MatchingCommand(New) ------>|
    |                           |                               | OrderManager:
    |                           |                               |  claim OrderState
    |                           |                               |  emit ExecType=New
    |                           |<-- MatchingEvent(New) --------|
    |<-- ExecutionReport(New) --|                               |
    |                           |<-- MatchingEvent(PartialFill)-|
    |                           | ExecutionReportBuilder:       |
    |                           |  cumQty += fillQty            |
    |                           |  cumNotional += px*qty        |
    |<-- ExecutionReport(Fill) -|                               |
    |                           |                               |
    |-- OrderCancelRequest ---->|                               |
    |                           | FIXTranslator:                |
    |                           |  lookup orderId via clOrdId   |
    |                           |  check not terminal,          |
    |                           |  check not pendingReplace     |
    |                           |-- MatchingCommand(Cancel) --->|
    |                           |                               | OrderManager:
    |                           |                               |  emit ExecType=Cancelled
    |                           |                               |  release OrderState
    |                           |<-- MatchingEvent(Cancelled) --|
    |<-- ExecutionReport(Canc) -|                               |
```

### Cancel/Replace with pendingReplace Guard

```
FIX Client                 Session Layer                  Matching Layer
    |                           |                               |
    |-- CancelReplaceRequest -->|                               |
    |                           | FIXTranslator:                |
    |                           |  set ctx.pendingReplace=true  |
    |                           |  set ctx.pendingNewClOrdId    |
    |                           |-- MatchingCommand(Replace) -->|
    |                           |                               |
    |-- CancelReplaceRequest -->|  (second one, in-flight)      |
    |                           | FIXTranslator:                |
    |                           |  pendingReplace=true          |
    |<-- OrderCancelReject(3) --|  → reject immediately         |
    |                           |                               |
    |                           |<-- MatchingEvent(PartialFill)-|
    |                           | ExecutionReportBuilder:       |
    |                           |  fill processed normally      |
    |                           |  pendingReplace stays true    |
    |<-- ExecutionReport(Fill) -|                               |
    |                           |<-- MatchingEvent(Replace) ----|
    |                           | ExecutionReportBuilder:       |
    |                           |  updateClOrdId(old, new)      |
    |                           |  pendingReplace = false       |
    |<-- ExecutionReport(Repl) -|                               |
```

### Stop Order: Acceptance → Trigger → Fill

```
FIX Client                 Session Layer                  Matching Layer
    |                           |                               |
    |-- NewOrderSingle(Stop) -->|                               |
    |                           |-- MatchingCommand(Stop) ----->|
    |                           |                               | OrderManager:
    |                           |                               |  claim OrderState
    |                           |                               |  emit ExecType=New (OrdType=Stop)
    |                           |                               |  add to StopList
    |                           |<-- MatchingEvent(New,Stop) ---|
    |<-- ExecReport(New,Stop) --|                               |
    |                           |  [later: fill on another order triggers stop]
    |                           |                               | StopList.checkTriggers():
    |                           |                               |  emit ExecType=New (OrdType=Market)
    |                           |                               |  submit synthetic command
    |                           |<-- MatchingEvent(New,Market) -|
    |<-- ExecReport(New,Mkt) ---|  (trigger report)             |
    |                           |<-- MatchingEvent(Fill) -------|
    |<-- ExecReport(Fill) ------|                               |
```

---

## Configuration

Feature 002 introduces no new configuration keys. The state machine transitions and FIX message mappings are FIX 4.4 protocol-prescribed.

The following existing configuration keys govern lifecycle-related behaviour:

| Key | Module | Effect on lifecycle |
|-----|--------|---------------------|
| `market.session.clordid-dedup-window-hours` | Feature 009 | Retention period for terminal `OrderContext` entries in `OrderContextStore`; controls `clOrdId` duplicate detection window |
| `market.session.order-context.snapshot-interval-seconds` | Feature 009 | `OrderContextStore` Chronicle Queue compaction trigger |
| `market.pre-trade.max-resting-orders` | Feature 004 | Per-session cap on concurrent resting orders; bounds `OrderStatePool` required size |
| `market.matching.cancel-replace-priority` | Feature 001 | `PRESERVE_ON_DECREASE_ONLY` vs `RESET_ON_ANY_CHANGE`; controls whether queue position is preserved on a quantity-decrease cancel/replace |
| `market.matching.pool-exhaustion-policy` | Feature 001 | `REJECT` (emits `ExecType=Rejected`) vs `THROW` (halts instrument) when `OrderStatePool` is exhausted |

---

## Error Handling

### Session-Layer Errors (produce `OrderCancelReject` or `ExecutionReport(Rejected)`)

| Condition | Session Layer Response | FIX Message |
|-----------|----------------------|-------------|
| Cancel of unknown `clOrdId` | `CxlRejReason=1 (Unknown Order)` | `OrderCancelReject (9), CxlRejResponseTo=1` |
| Cancel of terminal order | `CxlRejReason=0 (Too Late to Cancel)` | `OrderCancelReject (9), CxlRejResponseTo=1` |
| Cancel while `pendingReplace=true` | `CxlRejReason=3 (Order Already in Pending Status)` | `OrderCancelReject (9), CxlRejResponseTo=1` |
| Symbol mismatch on cancel | `CxlRejReason=1 (Unknown Order)` | `OrderCancelReject (9), CxlRejResponseTo=1` |
| Cancel/replace of unknown `origClOrdId` | `CxlRejReason=1` | `OrderCancelReject (9), CxlRejResponseTo=2` |
| Cancel/replace of terminal order | `CxlRejReason=0` | `OrderCancelReject (9), CxlRejResponseTo=2` |
| Second cancel/replace while `pendingReplace=true` | `CxlRejReason=3` | `OrderCancelReject (9), CxlRejResponseTo=2` |
| Duplicate new `clOrdId` on cancel/replace | `CxlRejReason=1` | `OrderCancelReject (9), CxlRejResponseTo=2` |
| New `OrderQty < cumQty` on cancel/replace | Reject | `OrderCancelReject (9), CxlRejResponseTo=2` |
| Symbol mismatch on cancel/replace | `CxlRejReason=1` | `OrderCancelReject (9), CxlRejResponseTo=2` |

**None of these produce a command to the matching queue.** They are resolved entirely in the session layer by `FIXTranslator`.

### Matching-Layer Errors (produce `MatchingEvent(Rejected)`)

| Condition | Matching Layer Response | Session Layer Action |
|-----------|------------------------|---------------------|
| Cancel of `orderId` not in `OrderManager` | `ExecType=Rejected` | Session layer maps to `OrderCancelReject` (order already terminal) |
| Cancel/replace of terminal `OrderState` | `ExecType=Rejected` | Session layer maps to `OrderCancelReject` |
| Full fill arriving before cancel/replace is processed | Order filled; replace returns `ExecType=Rejected` | `pendingReplace` cleared; no `ExecType=Replace` emitted; `ExecType=Fill` was already sent on the fill event |
| `OrderStatePool` exhaustion | `ExecType=Rejected, OrdRejReason=0, Text="Order pool exhausted"` | Normal `ExecutionReport(Rejected)` emitted |

### Race: Cancel Arrives Simultaneously with Last Fill

The matching queue is FIFO per instrument. The cancel command is processed after the fill in FIFO order:

1. Fill event arrives at matching layer; `leavesQty` reaches 0; order moves to FILLED; `OrderState` released to pool.
2. Cancel command is processed next; `orderId` is no longer in `orderStates` (or `OrderState.status=FILLED`); `OrderManager` emits `ExecType=Rejected`.
3. Session layer receives `ExecType=Fill` (sent first) followed by `ExecType=Rejected` (from the cancel attempt on the now-terminal order). It maps the Rejected event to `OrderCancelReject (CxlRejReason=0)`.

The client sees: `ExecutionReport(ExecType=F, OrdStatus=Filled)` followed by `OrderCancelReject(CxlRejReason=0 "Too Late to Cancel")`. This is the correct FIX 4.4 sequence.

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-OL-01 | `OrderManager`, `InstrumentProcessor`, `ExecutionReportBuilder` | `processNewOrder()` emits ExecType=New before engine.submit(); `ExecutionReportBuilder.build()` maps SBE 0 to FIX `0` | ExecType=New sent before matching attempt |
| AC-OL-02 | `OrderManager`, `ExecutionReportBuilder` | Fill event from engine; `cumQty += fillQty`, `cumNotional += px*qty`, `leavesQty` from event; AvgPx = cumNotional/cumQty | Correct fill tracking on partial fill |
| AC-OL-03 | `OrderManager`, `ExecutionReportBuilder` | `engine.submit()` returns `execType=FILL` (SBE 2); `leavesQty=0` | Final fill: `OrdStatus=Filled`, `leavesQty=0` |
| AC-OL-04 | `FIXTranslator`, `OrderManager`, `ExecutionReportBuilder` | `translateCancel()` passes validation; `processCancel()` emits ExecType=Cancelled | Cancel of resting order |
| AC-OL-05 | `OrderManager`, `ExecutionReportBuilder` | `processCancel()` emits ExecType=Cancelled with current `cumQty` from `OrderState` | Correct cumQty retained on cancel of partial fill |
| AC-OL-06 | `FIXTranslator` | `isTerminal(ctx)` check → `OrderCancelReject (CxlRejReason=0)` | Cancel of fully filled order |
| AC-OL-07 | `FIXTranslator` | `lookupByClOrdId()` returns null → `OrderCancelReject (CxlRejReason=1)` | Cancel of unknown clOrdId |
| AC-OL-08 | `FIXTranslator`, `OrderManager`, `ExecutionReportBuilder` | `processCancelReplace()` emits ExecType=Replace; OrdStatus reflects fill state | Cancel/replace changing price |
| AC-OL-09 | `FIXTranslator` | `isClOrdIdUsed(newClOrdId)` → `OrderCancelReject` | Duplicate new clOrdId on cancel/replace |
| AC-OL-10 | `FIXTranslator` | `newQty < ctx.cumQty()` → `OrderCancelReject` | New qty < cumQty on cancel/replace |
| AC-OL-11 | `OrderManager`, `InstrumentProcessor`, `ExecutionReportBuilder` | Stop accepted → ExecType=New(Stop); trigger → `MutableMatchingEvent` with `orderType=Market/Limit`, `execType=New`; fill reports follow | Stop trigger sequence |
| AC-OL-12 | `FIXTranslator`, `OrderManager`, `StopList` | Cancel of stop order in stop list: `processCancel()` calls `stopList.remove()`; emits ExecType=Cancelled | Stop cancel before trigger |
| AC-OL-13 | `ExecutionReportBuilder` | AvgPx = cumNotional / cumQty, rounded half up to 10⁻⁹; cumNotional (128-bit) accumulated as `fillPrice × fillQty` (fixed-point) | AvgPx correctness across multiple fills |
| AC-OL-14 | `OrderManager` | Each state-transition path emits exactly one `MutableMatchingEvent`; no path emits two events for the same state change | One report per event |
| AC-OL-15 | `FIXTranslator` (via `PreTradeValidator`) | Unknown symbol → `ExecType=Rejected` via `rejectUnknownSymbol()`; no further reports | Rejected order produces no additional reports |
| AC-OL-16 | `FIXTranslator`, `ExecutionReportBuilder` | Second cancel/replace while `pendingReplace=true` → `OrderCancelReject(3)` immediately; original replace proceeds; `ExecType=Replace` emitted on confirmation | pendingReplace guard AC |
| AC-OL-17 | `FIXTranslator` | Cancel while `pendingReplace=true` → `OrderCancelReject(3, CxlRejResponseTo=1)` | Cancel blocked while replace in-flight |
| AC-OL-18 | `ExecutionReportBuilder` | PartialFill arrives while `pendingReplace=true` → ExecType=PartialFill on current `clOrdId`; `pendingReplace` stays set | Partial fill while replace in-flight |
| AC-OL-19 | `ExecutionReportBuilder`, `FIXTranslator` | Full fill arrives before replace processed → ExecType=Fill; `pendingReplace` cleared; matching layer returns Rejected for the replace; no ExecType=Replace emitted | Full fill pre-empts replace |
| AC-OL-22 | `GtdExpiryMonitor`, `OrderManager`, `ExecutionReportBuilder` | Monitor thread `run()` loop polls clock, drains expired entries, dispatches Cancel; matching layer emits `ExecType=Cancelled` (mapped to `Expired` for GTD when reason carried in tag 58 — currently emitted as Cancelled for v1) | GTD online expiry path |
| AC-OL-23 | `GtdExpiryMonitor`, `SessionConfiguration` | `GtdCancelCommandFactory` lambda in `SessionConfiguration.gtdExpiryMonitor()` builds `commandType=2 (CANCEL)` with `(sessionId, instrumentId, orderId)` from the registered `GtdEntry` | Per-order Cancel, not CancelAll |
| AC-OL-24 | `GtdExpiryMonitor` | `PriorityQueue<GtdEntry>` ordered by `expireAt` ASC; `dispatchExpiry()` polls in priority order | Expiry-time ordering |
| AC-OL-25 | `GtdExpiryMonitor.unregister(orderId)` | `expiryQueue.removeIf` linear scan; called from session layer on cancel/fill of GTD orders before expiry | Pending entry removal |
| AC-OL-26 | `GtdExpiryMonitor.run()` | Negative `sleepNanos` skipped; entries with `expireAt <= clock.getAsLong()` drained immediately | Past-expiry registration |
| AC-OL-27 | `PreTradeValidator` step 8 | `if (ctx.gtdExpireAt() <= nowMs) return "GTD expiry is in the past";` | Submission-time GTD past-expiry check |
| AC-OL-28 | `OrderManager.processCancelReplace`, `ClobMatchingEngine.processCancelReplace` | Removes the old book entry at `state.price()`, re-submits via engine; engine sweeps the opposite side and emits intermediate FILL events plus a final REPLACE event whose `cumQty = priorCumQty + (initialRemaining - postSweepRemaining)` | Cancel/replace upward through the spread |
| AC-OL-29 | `FIXTranslator.translateCancelReplace` | After resolving `domainSide(fixSide)`, compare against `origCtx.side()`; reject via `RejectionCallback.rejectCancel` if changed | Side flip rejection |
| AC-OL-30 | `OrderManager.cancelOrderFromBook` (stop-list branch) | After failing the book remove probe, fall through to `stopList.remove(orderId)` and emit `ExecType=Cancelled` | Cancel of stop order in stop list |

---

## Concurrency Notes

All mutable order lifecycle state is owned by a single thread; no locking is required on any hot-path operation:

| State | Owner Thread | Access |
|-------|-------------|--------|
| `OrderState` (matching layer) | `matching-{N}` (T5) | Sole writer and reader on matching thread |
| `OrderManager.orderStates` `LongHashMap` | `matching-{N}` (T5) | No sharing |
| `OrderManager.sessionOrders` index | `matching-{N}` (T5) | No sharing |
| `OrderContext` (session layer) | `session-oe-{N}` (T1) | Per-session thread only; `OrderContextStore` is not shared across sessions |
| `OrderContextStore.byOrderId` | `session-oe-{N}` (T1) | Per-session thread only |
| `OrderContextStore.byClOrdId` | `session-oe-{N}` (T1) | Per-session thread only |
| `OrderContext.pendingReplace` | `session-oe-{N}` (T1) | Set before `send()`; cleared by inbound event on same thread; no cross-thread access |

**`pendingReplace` set-before-send ordering guarantee:** `FIXTranslator` sets `ctx.pendingReplace=true` before calling `SessionDispatcher.dispatch()` (which calls `Transport.send()`). The matching thread processes the `CancelReplace` command and may produce a `MatchingEvent` response, which is placed into the per-session outbound `SpscArrayQueue`. The session thread drains this queue in `SessionHandler.drainEvents()`. Because the session thread both sets `pendingReplace` and later drains events from its outbound SPSC queue, all reads and writes of `pendingReplace` happen on the single session thread. There is no cross-thread race on this field.

**Fill while replace in-flight:** A fill produced by the matching thread for the same order is placed into the same per-session SPSC outbound queue. The session thread processes both the fill event and the replace result in arrival order. Since `pendingReplace` is only read and written by the session thread, the correct sequence is always:

1. Session thread: sets `pendingReplace=true`, dispatches `CancelReplace` command.
2. Matching thread: processes any in-flight fill → places `MatchingEvent(PartialFill or Fill)` in SPSC.
3. Matching thread: processes `CancelReplace` command → places `MatchingEvent(Replace or Rejected)` in SPSC.
4. Session thread: drains SPSC; processes fill event (pendingReplace still true, fill reported normally); then processes replace event (pendingReplace cleared).

This ordering is guaranteed by the FIFO nature of the SPSC queue and the FIFO processing of the matching command queue per instrument.

**Multiple matching threads per session:** A session may have orders on instruments owned by different matching threads. Each such matching thread has its own `SpscArrayQueue` to that session thread (one SPSC per matching-thread / session pair, as defined in `concurrency.md §4.2`). Events from different matching threads may interleave at the session layer but are always per-instrument sequences. `pendingReplace` is keyed on `orderId` / `OrderContext`; since each order belongs to exactly one instrument (and thus one matching thread), the guarantee holds per-order.

---

## Dependencies on Other Features

| Feature | Relationship | Direction |
|---------|-------------|-----------|
| Feature 001 — CLOB Matching Engine | Fill events (`ExecType=PartialFill`, `ExecType=Fill`) produced by `ClobMatchingEngine` drive the lifecycle state transitions defined here; `OrderManager.process()` wraps `ClobMatchingEngine.submit()` | Depends on 001 |
| Feature 003 — IOC and FOK Orders | IOC residual cancellation and FOK dry-run happen inside `OrderManager.process()`; the `ExecType=Cancelled` path for residual IOC/FOK is the same path defined here | 003 extends this feature |
| Feature 004 — Pre-Trade Checks | Pre-trade validation produces `ExecType=Rejected` before `OrderState` is claimed or `OrderContext` is created; the rejected order never enters the lifecycle | 004 gates entry |
| Feature 005 — FIX Session | `FIXTranslator`, `ExecutionReportBuilder`, `OrderContextStore`, `SessionHandler` are defined in Feature 005; Feature 002 specifies the behavioral contracts for the lifecycle-relevant parts of those classes | 005 provides the session infrastructure; 002 specifies lifecycle behavior |
| Feature 007 — Stop Order Trigger | `StopList.checkTriggers()` produces triggered `StopEntry` objects; `InstrumentProcessor` converts them to synthetic commands and emits the trigger `ExecType=New` report defined here | 007 delivers triggers to this feature's trigger-report path |
| Feature 008 — Cancel-on-Disconnect | `OrderManager.cancelAll(sessionId)` is the `CancelAll` command path; it uses the same `processCancel()` logic defined here, iterating all orders for the session | 008 uses the cancel path defined here |
| Feature 009 — Persistence | `OrderContextStore` Chronicle Queue log (Topology B/C) ensures `OrderContext` (including `pendingReplace`, `cumQty`, `cumNotional`, `clOrdId` secondary index) survives session-layer restarts | 009 makes this feature's state durable |
