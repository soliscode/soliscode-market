# Feature Implementation Design: 007 — Stop Order Trigger

> Source: docs/system-design/features/007-stop-order-trigger/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

Stop and stop-limit orders rest in the `StopList` until a fill sweep crosses their trigger price, causing them to be converted and re-submitted as synthetic `MatchingCommand`s on the same matching thread. The feature is implemented entirely within `market-matching`; the matching and session layers already carry all necessary fields (`stopPrice`, `accountId`, `sessionId`, `orderId`). No new SBE message templates are required.

Two trigger execution modes are supported, selected by `market.matching.stop-trigger-mode`:

- **`DEFERRED` (default):** `checkTriggers()` enqueues triggered stop order IDs into a pre-allocated `deferredStopsQueue` ring buffer. The `InstrumentProcessor` main loop drains up to `stop-trigger-batch-size` (default 10) stops from the queue before dequeuing each subsequent inbound command, bounding per-cycle latency to `batch-size × per-stop-cost` (typically ~50 µs at the default). Cascade stops are enqueued and drained iteratively across cycles — there is no recursion and no cascade depth limit.
- **`INLINE` (legacy):** `checkTriggers()` submits triggered stops immediately and recursively on the matching thread, bounded by `stop-cascade-depth-limit` (default 8) and `stop-trigger-fan-out-limit` (default 50). Worst-case burst: `fan-out × depth = 400 submit()` calls, which can exceed the 1 ms p99 latency budget.

The primary design tasks are:

1. Completing `StopList.checkTriggers(highPx, lowPx)` with mode-sensitive trigger protocol — enqueue to `deferredStopsQueue` (`DEFERRED`) or inline recursive submission (`INLINE`) — plus fan-out limit, Topology B/C stop state machine, and optional notional guard.
2. Extending `InstrumentProcessor` main loop to drain the `deferredStopsQueue` between inbound commands (`DEFERRED` mode), and to call `checkTriggers` after every fill sweep.
3. Adding the optional `stop-trigger-max-notional` guard.
4. Extending `StopEntry` with the Topology B/C `state` field (`RESTING` / `TRIGGERED_PENDING` / `REMOVED`).
5. Extending `MarketProperties.Matching` and `MarketConfigValidator` with four new config parameters (`stop-trigger-mode`, `stop-trigger-batch-size`, `stop-cascade-depth-limit`, `stop-trigger-fan-out-limit`).

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-matching` | Modified classes | `StopList`, `StopEntry`, `InstrumentProcessor`, `SnapshotWriter`, `SnapshotLoader` |
| `market-app` | Modified classes | `MarketProperties.Matching`, `MarketConfigValidator`, `TopologyAConfiguration`, `TopologyBCConfiguration` |
| `market-api` | No change | All interface contracts already support stop orders; `MatchingCommand.stopPrice` already exists in the SBE schema |
| `market-transport` | No change | SBE schema already includes `stopPrice` (field id=9, int64, offset=33) |

---

## SBE Wire Format Changes

No new SBE templates are required. The existing `MatchingCommand` (templateId=1, 72 bytes) and `MatchingEvent` (templateId=2, 52 bytes) schemas already carry all fields required by this feature:

| Message | Field | Wire code | Significance for Feature 007 |
|---------|-------|-----------|------------------------------|
| `MatchingCommand` | `orderType` | 4=Stop, 5=StopLimit | Routing in `OrderManager` to `StopList.add()` |
| `MatchingCommand` | `stopPrice` | int64 fixed-point × 10,000, offset=33 | Trigger price stored in `StopEntry.stopPrice` |
| `MatchingCommand` | `price` | int64 fixed-point × 10,000, offset=25 | Limit price for `STOP_LIMIT` orders stored in `StopEntry.limitPrice` |
| `MatchingCommand` | `accountId` | int32, offset=17 | Carried into the synthetic command for SMP evaluation |
| `MatchingCommand` | `firmId` | int32, offset=21 | Carried into the synthetic command for SMP evaluation |
| `MatchingCommand` | `sessionId` | uint16, offset=1 | Used to route the trigger `ExecType=New` report to the correct session SPSC |
| `MatchingEvent` | `execType` | 0=New, 3=Cancelled | Trigger report (`ExecType=New`) and notional-cap cancellation (`ExecType=Cancelled`) |

The synthetic `MatchingCommand` produced at trigger time reuses the same `orderId` as the original stop order; only `orderType` changes (Stop → Market, StopLimit → Limit) and `stopPrice` is zeroed. This means `MutableMatchingCommand.reset()` must zero `stopPrice` when preparing a synthetic command.

---

## New Classes

No entirely new classes are required. `StopEntry` and `StopList` are already declared in Feature 001's affected modules list and are present in `market-matching`. The following additions complete them.

### `StopEntryPool` (`com.soliscode.market.matching`)

Already declared as a class in the Feature 001 design. Completes the pool:

```java
StopEntryPool(int capacity)    // pre-allocates capacity StopEntry objects
StopEntry claim()              // returns null if exhausted
void release(StopEntry entry)  // calls entry.reset(); O(1) stack-style reclaim
int available()
```

Pool is sized by `market.matching.order-state-pool-size` (shared bound with `OrderStatePool` and `OrderEntryPool`). Pre-trade Rule R-2 (max-resting-orders) ensures exhaustion cannot occur in normal operation.

---

## Modified Classes

### `StopEntry` (`com.soliscode.market.matching`)

**Changes:** Add `state` field for the Topology B/C primary/standby state machine (Rules F-10..F-14). In Topology A the field is used transiently and immediately advances to `REMOVED` within the same `checkTriggers` call.

Complete state:

```java
private long orderId;
private long stopPrice;      // trigger price (fixed-point x 10,000)
private int  orderType;      // STOP (4) or STOP_LIMIT (5)
private long limitPrice;     // for StopLimit: limit price after trigger conversion; 0 for Stop
private int  side;           // 0=Buy, 1=Sell
private long quantity;
private int  accountId;      // carried into synthetic command for SMP
private int  firmId;         // carried into synthetic command for SMP
private int  sessionId;      // for routing trigger ExecType=New report and events
private int  state;          // 0=RESTING, 1=TRIGGERED_PENDING, 2=REMOVED
private long entryNanos;     // monotonic nanoseconds; FIFO tiebreaker within a trigger-price level

public static final int RESTING           = 0;
public static final int TRIGGERED_PENDING = 1;
public static final int REMOVED           = 2;
```

**`reset()` must zero all fields** including `state = RESTING`, before the entry is returned to the pool (i.e., after it reaches `REMOVED`).

---

### `StopList` (`com.soliscode.market.matching`)

**Changes:** Complete the `checkTriggers(highPx, lowPx)` method with mode-sensitive trigger protocol (DEFERRED: enqueue to `deferredStopsQueue`; INLINE: recursive inline submission), fan-out limit, Topology B/C state machine, and the optional `stop-trigger-max-notional` guard. Add `getDeferredStopCount()` and `getTriggeredPendingCount()` gauge accessors. Add the pre-allocated `deferredStopsQueue` ring buffer and `drainDeferredStops(int maxBatch)` method used by `InstrumentProcessor`.

#### Constructor

```java
StopList(
    int maxLevels,
    StopEntryPool entryPool,
    ArrayDequePool<StopEntry> dequePool,
    int cascadeDepthLimit,          // market.matching.stop-cascade-depth-limit (default 8)
    int fanOutLimit,                // market.matching.stop-trigger-fan-out-limit (default 50)
    long stopTriggerMaxNotional,    // market.matching.stop-trigger-max-notional (0 = disabled)
    boolean primaryRole             // true = primary (submit synthetic commands); false = standby
)
```

#### Key Methods

```java
void add(StopEntry entry)
// O(log N) insert into buyStopsByPrice or sellStopsByPrice; also puts in stopIndex
// Claims ArrayDeque from dequePool if price level is new

StopEntry remove(long orderId)
// O(1) lookup via stopIndex; removes from price-level deque; returns deque to pool if empty
// Returns null if not found

// Called by InstrumentProcessor after every fill sweep.
// Identifies triggered stops (buy: stopPrice <= highPx; sell: stopPrice >= lowPx).
// For each triggered stop, in price-then-time order:
//   - Evaluates optional notional guard
//   - Emits trigger ExecType=New report to session SPSC
//   - In Topology A: calls engine.submit(syntheticCommand) directly; advances to REMOVED
//   - In Topology B/C primary: advances to TRIGGERED_PENDING; submits to sequencer
//   - In Topology B/C standby: advances to TRIGGERED_PENDING; does NOT submit
//   - Respects cascadeDepthLimit and fanOutLimit; defers excess stops to RESTING
// Returns without intermediate collection; submission is inline.
void checkTriggers(long highPx, long lowPx, int currentDepth,
                   ClobMatchingEngine engine, Transport<?, ?> sequencerTransport,
                   Transport<?, MatchingEvent> sessionTransport,
                   MutableMatchingCommand syntheticCommandTemplate,
                   MutableMatchingEvent triggerEventTemplate,
                   CountersManager countersManager)

// Advances a stop from TRIGGERED_PENDING to REMOVED.
// Called by InstrumentProcessor when the synthetic command's seqNo is applied from the log.
void onSyntheticCommandApplied(long orderId)

// Failover promotion (Rule F-13): called by InstrumentProcessor on lease acquisition.
// Submits all stops currently in TRIGGERED_PENDING state to the sequencer.
void flushTriggeredPending(Transport<?, ?> sequencerTransport,
                           MutableMatchingCommand syntheticCommandTemplate)

// Gauge metrics accessors (called by MetricsReporter thread — volatile-safe Agrona counter reads)
int getDeferredStopCount()      // stops deferred by cascade or fan-out limit
int getTriggeredPendingCount()  // stops in TRIGGERED_PENDING state (Topology B/C)

boolean isEmpty()
int size()
```

#### State

```java
// buy stops: key = stopPrice ascending (lowest trigger price = first reached when market rises)
private final SortedLongKeyMap<ArrayDeque<StopEntry>> buyStopsByPrice;
// sell stops: key = Long.MAX_VALUE - stopPrice (highest trigger price = first reached when market falls)
private final SortedLongKeyMap<ArrayDeque<StopEntry>> sellStopsByPrice;
// O(1) cancel lookup by orderId
private final LongHashMap<StopEntry> stopIndex;
private final StopEntryPool         entryPool;
private final ArrayDequePool<StopEntry> dequePool;

// Configuration
private final int  cascadeDepthLimit;
private final int  fanOutLimit;
private final long stopTriggerMaxNotional;   // 0 = disabled
private final boolean primaryRole;

// Metrics (written on matching thread; read by metrics-reporter via Agrona volatile protocol)
private int deferredStopCount;      // reset when deferred stop is later triggered
private int triggeredPendingCount;  // incremented on RESTING -> TRIGGERED_PENDING
                                    // decremented on TRIGGERED_PENDING -> REMOVED
```

#### `checkTriggers` Detailed Logic

```
checkTriggers(highPx, lowPx, currentDepth, ...):
  if currentDepth > cascadeDepthLimit:
    log WARNING with instrumentId, depth, and number of remaining deferred stops
    return

  buyTriggered = buyStopsByPrice.headMap(highPx)   // stopPrice <= highPx
  process each triggered buy stop (ascending price, FIFO within level, up to fanOutLimit):
    if fanOut count exceeds fanOutLimit at this level:
      leave remaining stops in RESTING; deferredStopCount++
      log WARNING with instrumentId, level count, and deferred count
      break

    if stopTriggerMaxNotional > 0:
      estimatedNotional = entry.quantity × highPx
      if estimatedNotional > stopTriggerMaxNotional:
        emit ExecType=Cancelled, OrdRejReason=3, Text="Triggered stop cancelled — notional cap exceeded at trigger time"
        advance to REMOVED; release to pool
        increment matching.stop.trigger.notional.cancelled counter
        continue

    emit trigger ExecType=New (same orderId, same side, OrdType changes to Market or Limit)
      — write to sessionTransport (session SPSC) BEFORE calling engine.submit()

    populate syntheticCommandTemplate:
      commandType = NEW_ORDER
      orderId     = entry.orderId
      instrumentId = (caller passes this)
      side        = entry.side
      orderType   = MARKET (if STOP) or LIMIT (if STOP_LIMIT)
      price       = 0 (if MARKET) or entry.limitPrice (if LIMIT)
      stopPrice   = 0
      quantity    = entry.quantity
      accountId   = entry.accountId
      firmId      = entry.firmId
      sessionId   = entry.sessionId

    Topology A:
      advance to REMOVED; release to pool
      engine.submit(syntheticCommandTemplate)
      recursively call checkTriggers(engine.sweepHighPx(), engine.sweepLowPx(), currentDepth+1, ...)

    Topology B/C primary:
      advance to TRIGGERED_PENDING; triggeredPendingCount++
      submit syntheticCommandTemplate to sequencerTransport
      // stop becomes REMOVED when synthetic command applied from log (onSyntheticCommandApplied)

    Topology B/C standby:
      advance to TRIGGERED_PENDING; triggeredPendingCount++
      // do NOT submit; primary's command will arrive via sequencer log

  repeat analogously for sell stops (sellStopsByPrice.headMap(Long.MAX_VALUE - lowPx))
```

**Important: no intermediate `List<StopEntry>` is allocated.** The triggered stops are submitted inline during the price-level iteration. No heap objects are allocated.

---

### `InstrumentProcessor` (`com.soliscode.market.matching`)

**Changes:** Extend `processCommand()` to invoke `checkTriggers` after each fill sweep, handle cascade depth counting, emit the trigger `ExecType=New` before synthetic submission, and on lease acquisition call `stopList.flushTriggeredPending()`.

#### Changes to `processCommand(long seqNo, MatchingCommand command)`

After calling `OrderManager.process()` and routing all resulting fill/status events to their sessions:

```
if engine.sweepHighPx() != Long.MIN_VALUE or engine.sweepLowPx() != Long.MIN_VALUE:
    stopList.checkTriggers(engine.sweepHighPx(), engine.sweepLowPx(), depth=1, engine, ...)
```

The `depth=1` argument counts the first `checkTriggers` call from the original fill as depth 1. Cascade calls within `checkTriggers` increment this counter.

#### DEFERRED mode main-loop drain phase

In DEFERRED mode, the `InstrumentProcessor` main loop is extended with a drain phase between inbound commands:

```
// Main loop (matching thread)
while running:
    // Phase 1: drain deferred stops (DEFERRED mode only)
    if stopTriggerMode == DEFERRED and stopList.getDeferredStopCount() > 0:
        stopList.drainDeferredStops(stopTriggerBatchSize, engine, sessionTransport, ...)
        // drainDeferredStops: dequeues up to batchSize orderIds from deferredStopsQueue,
        // calls processTriggeredStop(orderId) for each, which submits synthetic command
        // and may enqueue further cascade stops back into the queue

    // Phase 2: process next inbound command
    MatchingCommand command = inboundQueue.poll()
    if command != null:
        processCommand(seqNo, command)
```

This interleaving ensures triggered stops are drained at a bounded rate between inbound commands, preventing queue starvation while maintaining the latency budget.

#### Changes to `processCommand` — synthetic command applied from log (Topology B/C)

When a `MatchingCommand` with `commandType=NEW_ORDER` arrives whose `orderId` matches a stop in `TRIGGERED_PENDING` state, `InstrumentProcessor` must call `stopList.onSyntheticCommandApplied(orderId)` after the command is processed (regardless of whether it was accepted or rejected by `OrderManager`). This advances the stop to `REMOVED` and reclaims the `StopEntry`.

Idempotency: `OrderManager` will either accept the order (it transitions normally through the lifecycle) or reject it because the order is already in `Working` or a later state. In both cases, `onSyntheticCommandApplied()` is called to advance the stop to `REMOVED`.

#### Changes to `processCommand` — lease acquisition (failover, Topology B/C)

When `LeaseHolder.tryAcquire()` succeeds (the matching layer is promoted to primary), `InstrumentProcessor` must call `stopList.flushTriggeredPending(sequencerTransport, syntheticCommandTemplate)` immediately before resuming normal log tailing. This satisfies Rule F-13.

#### Changes to state

```java
// Existing field (already present from Feature 001):
private final MutableMatchingCommand syntheticCommand;

// New field: per-instrument cascade depth counter (reset per checkTriggers root call)
// Passed through the call stack rather than stored as state; no new field needed.
// The depth parameter is passed explicitly to avoid reentrancy issues.
```

#### Auction-Uncross Integration (Feature 016 hook)

When `InstrumentProcessor` processes an auction uncross price transition, it calls:

```java
stopList.checkTriggers(auctionPx, auctionPx, depth=1, engine, ...)
```

after all uncross fills are emitted and before the phase transitions to `CONTINUOUS`. Triggered stops at auction uncross are not submitted during the auction phase (see Market Phase Interactions in design.md); in practice this is handled by the `primaryRole` flag and the lease gate — synthetic commands are submitted into the sequencer only after `leaseHolder.isHeld()` is confirmed. The ordering of the phase transition command (via the sequencer) relative to the synthetic trigger commands ensures CONTINUOUS-phase execution.

---

### `OrderManager` (`com.soliscode.market.matching`)

**Changes:**

1. In `process(MatchingCommand command, ...)`: when `orderType == STOP` or `orderType == STOP_LIMIT`, instead of calling `engine.submit()`, populate and add a `StopEntry` to `stopList`. Emit `ExecType=New` (acceptance report) with `OrdType=Stop` or `OrdType=StopLimit`, `LeavesQty=quantity`, `CumQty=0`.

2. In `process()` for `CANCEL` and `CANCEL_REPLACE`: check `stopList` via `stopList.stopIndex` in addition to `orderStates`. If the order is found in `stopList`, cancel or replace it there (see Cancel/Replace rules below). If found in neither, emit `ExecType=Rejected`.

3. The `cancelAll(sessionId, ...)` method must iterate `sessionOrders[sessionId]` and cancel any entries that are resting stop orders from `StopList` (not only from the CLOB book).

**Stop order routing in `process()`:**

```java
if (command.orderType() == OrderType.STOP || command.orderType() == OrderType.STOP_LIMIT) {
    StopEntry entry = stopEntryPool.claim();
    if (entry == null) {
        // Pool exhausted — safety guard (should not occur if R-2 pre-trade check is active)
        log.error("StopEntry pool exhausted — rejecting stop order {}", command.orderId());
        emitRejected(command, OrdRejReason.OTHER);
        return;
    }
    entry.init(command);       // copies orderId, stopPrice, limitPrice, side, qty, accountId, firmId, sessionId
    entry.entryNanos = nanoTime();
    stopList.add(entry);
    sessionOrders.computeIfAbsent(command.sessionId(), ...).add(command.orderId());
    // Track in orderStates as WORKING so Cancel/CancelReplace can find it
    OrderState state = orderStatePool.claim();
    state.reset(command.orderId(), command.sessionId(), command.side(), command.orderType(),
                command.quantity(), 0);
    orderStates.put(command.orderId(), state);
    emitNew(command);           // ExecType=New, OrdType=Stop/StopLimit
    return;
}
```

**Cancel/Replace of resting stop order:** `InstrumentProcessor` dispatches a `CANCEL_REPLACE` to `OrderManager`. If the `OrderState` is `WORKING` and the order is in `stopList`, `OrderManager`:

1. Retrieves the `StopEntry` via `stopList.remove(orderId)`.
2. Applies the priority-reset rules (see design.md Cancel/Replace section):
   - `StopPx` changed → reset `entryNanos` and move to new price bucket.
   - `LimitPx` change (stop-limit only) → depends on `cancelReplacePriority` mode: `RESET_ON_ANY_CHANGE` resets `entryNanos`; `PRESERVE_ON_DECREASE_ONLY` resets only if not a quantity-decrease-only change.
   - Quantity change → depends on mode (same as CLOB).
3. Re-adds the (mutated) `StopEntry` to `stopList` at the (possibly new) price bucket.
4. Emits `ExecType=Replace`.

**Cancel of resting stop order:** `OrderManager.process()` for `CANCEL` calls `stopList.remove(orderId)`, advances `StopEntry` to `REMOVED`, returns it to `stopEntryPool`, sets `OrderState.status=CANCELLED`, emits `ExecType=Cancelled`.

---

### `SnapshotWriter` / `SnapshotLoader` (`com.soliscode.market.matching`)

**Changes:** Include `StopList` state in snapshots. Each `StopEntry` must be serialized with all fields including `state`. On recovery, entries in `TRIGGERED_PENDING` state are restored so that `flushTriggeredPending()` on primary promotion will re-submit them. Entries in `REMOVED` state are not written (they have no on-disk representation).

The snapshot format extension is: after the `OrderBook` section for each instrument, write a `StopList` section with the count of entries followed by each `StopEntry`'s fields in a fixed binary layout.

---

### `MarketProperties.Matching` (`com.soliscode.market.app`)

**Changes:** Add two new fields to the existing nested `Matching` record:

```java
public record Matching(
    // ... existing fields from Feature 001 ...
    int  stopCascadeDepthLimit,     // market.matching.stop-cascade-depth-limit, default 8
    int  stopTriggerFanOutLimit,    // market.matching.stop-trigger-fan-out-limit, default 50
    long stopTriggerMaxNotional     // market.matching.stop-trigger-max-notional, default 0 (disabled)
) { ... }
```

`stopCascadeDepthLimit` was already listed in Feature 001 Modified Classes as a field on `MarketProperties.Matching`. `stopTriggerFanOutLimit` and `stopTriggerMaxNotional` are new additions for this feature.

---

### `MarketConfigValidator` (`com.soliscode.market.app`)

**Changes:** Add the following startup validation rules:

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Cascade depth limit range | `stop-cascade-depth-limit < 1` | `"stop-cascade-depth-limit must be ≥ 1"` |
| Fan-out limit range | `stop-trigger-fan-out-limit < 1` | `"stop-trigger-fan-out-limit must be ≥ 1"` |
| Max notional non-negative | `stop-trigger-max-notional < 0` | `"stop-trigger-max-notional must be ≥ 0 (0 = disabled)"` |
| Worst-case burst advisory | `fan-out-limit × cascade-depth-limit > 400` | Log WARN: `"stop-trigger worst-case burst (fan-out × depth) = N; consider reducing to ≤ 400"` |

---

### `TopologyAConfiguration` / `TopologyBCConfiguration` (`com.soliscode.market.app`)

**Changes:** Pass the three new `MarketProperties.Matching` fields into the `StopList` constructor when constructing `InstrumentProcessor` instances. For `TopologyBCConfiguration`, pass `primaryRole=false` for standby instances and `primaryRole=true` for primary instances (determined by lease status at construction time; runtime role changes are handled by `leaseHolder.isHeld()`).

---

## Data Flow

### Scenario: Stop Buy Order — Accepted (no trigger)

1. `MdSbeInstrumentRouter.route(seqNo, command)` delivers `commandType=NEW_ORDER`, `orderType=STOP`, `side=BUY`, `stopPrice=10200`, `quantity=100`.
2. `InstrumentProcessor.processCommand(seqNo, command)`.
3. `OrderManager.process()`:
   a. Claims `StopEntry` from `StopEntryPool`; initialises fields.
   b. Claims `OrderState` from `OrderStatePool`; initialises `WORKING`.
   c. Emits `ExecType=New, OrdType=Stop, LeavesQty=100, CumQty=0` → session SPSC.
   d. Calls `stopList.add(entry)`.
4. No fill sweep; `engine.sweepHighPx() == Long.MIN_VALUE`; `checkTriggers` not called.
5. No book change (stop orders do not modify the CLOB book); no `BookChanged` event.

### Scenario: Stop Buy Order — Triggered by Aggressive Sell Sweep

1. Aggressive sell limit order arrives and sweeps 3 ask price levels; `engine.sweepHighPx() = 10300`, `engine.sweepLowPx() = 10100`.
2. `InstrumentProcessor` routes fill events from the sweep (6 events for 3 matched pairs).
3. `checkTriggers(highPx=10300, lowPx=10100, depth=1, ...)` called.
4. `buyStopsByPrice.headMap(10300)` returns the entry at `stopPrice=10200` (10200 <= 10300).
5. Notional guard: disabled (`stopTriggerMaxNotional=0`).
6. Trigger `ExecType=New` emitted with `OrdType=Market, LeavesQty=100, CumQty=0` → session SPSC (before engine.submit).
7. `syntheticCommandTemplate` populated: `commandType=NEW_ORDER`, `orderType=MARKET`, `price=0`, `stopPrice=0`, same `orderId/side/quantity/accountId/firmId`.
8. **Topology A:** `StopEntry` advanced to `REMOVED`; returned to pool. `engine.submit(syntheticCommand)` called. If new fills result, `checkTriggers(engine.sweepHighPx(), engine.sweepLowPx(), depth=2, ...)` called (cascade).
9. **Topology B/C primary:** `StopEntry` advanced to `TRIGGERED_PENDING`. Synthetic command submitted to sequencer. When that command's `seqNo` is later read from the sequencer log and applied, `onSyntheticCommandApplied(orderId)` advances the entry to `REMOVED`.
10. **Topology B/C standby:** `StopEntry` advanced to `TRIGGERED_PENDING`. No synthetic command submitted. Primary's synthetic command arrives in the sequencer log and is applied normally; `onSyntheticCommandApplied(orderId)` advances the entry to `REMOVED`.

### Scenario: Stop-Limit Order — Triggered, Rests in Book, Then Cancelled

1. Stop-limit buy with `stopPrice=10200`, `limitPrice=10205` triggers when `highPx >= 10200`.
2. Trigger `ExecType=New` emitted with `OrdType=Limit, Price=10205`.
3. Synthetic command: `orderType=LIMIT`, `price=10205`, `stopPrice=0`.
4. `ClobMatchingEngine.submit()` finds no resting asks at or below 10205 — order rests in bids book as a normal limit order.
5. No cascade.
6. Subsequently, a `CANCEL` command arrives for the same `orderId`. By this point the stop has been promoted to `REMOVED` and the order lives in the bids book as a regular `OrderEntry`. `OrderManager.process()` handles this as a normal CLOB cancel (not a stop-list cancel).

### Scenario: Cascade — Two Levels Deep

1. Original fill sweep: `highPx=105`, `lowPx=100`. `checkTriggers(105, 100, depth=1)` fires stop A at `stopPrice=103` (buy stop → market).
2. Stop A's synthetic command submitted; in Topology A, `engine.submit(syntheticA)` runs immediately. Stop A's sweep produces `highPx=107`, `lowPx=103`.
3. `checkTriggers(107, 103, depth=2)` fires stop B at `stopPrice=106`. Stop B's trigger New emitted; synthetic command submitted.
4. Stop B's sweep produces `highPx=109`, `lowPx=106`. `checkTriggers(109, 106, depth=3)` — no more stops triggered.
5. Execution report order seen by clients: Fills(original sweep) → New(stop A trigger) → Fills(stop A) → New(stop B trigger) → Fills(stop B).

### Scenario: Fan-Out Limit Reached

1. `checkTriggers(highPx=200, lowPx=100, depth=1)`: buy stops at price level `stopPrice=150` contain 60 entries.
2. `fanOutLimit=50`: first 50 entries submitted inline; entries 51–60 left in `RESTING`.
3. WARNING logged: `"Stop fan-out limit reached for instrument X at level 150: 10 stops deferred"`.
4. `deferredStopCount += 10`.
5. On the next qualifying fill at or past `stopPrice=150`, the deferred 10 stops will trigger.

### Scenario: Notional Guard Triggers (optional, `stopTriggerMaxNotional=5_000_000`)

1. Stop buy order: `quantity=10_000`, triggered at `highPx=600` (price × 10,000 = 6_000_000).
2. `estimatedNotional = 10_000 × 600 = 6_000_000 > 5_000_000`.
3. Trigger New is **not** emitted. Instead, emit `ExecType=Cancelled, OrdRejReason=3, Text="Triggered stop cancelled — notional cap exceeded at trigger time"`.
4. `StopEntry` advanced to `REMOVED`; returned to pool.
5. `matching.stop.trigger.notional.cancelled` counter incremented.

---

## Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.matching.stop-trigger-mode` | enum | `DEFERRED` | `DEFERRED` or `INLINE`. DEFERRED: enqueue to ring buffer, drain batch per cycle (bounded latency). INLINE: recursive submission (legacy, unbounded burst). |
| `market.matching.stop-trigger-batch-size` | int ≥ 1 | 10 | DEFERRED mode only. Maximum stops drained per `InstrumentProcessor` main-loop cycle. Bounds per-cycle latency to `batch-size × per-stop-cost` (~50 µs at default). |
| `market.matching.stop-cascade-depth-limit` | int ≥ 1 | 8 | INLINE mode only. Maximum recursive `checkTriggers` depth per original fill event. Stops beyond this depth are deferred to `RESTING` and trigger on the next qualifying fill. |
| `market.matching.stop-trigger-fan-out-limit` | int ≥ 1 | 50 | Both modes. Maximum number of stops submitted per `checkTriggers` call at a single trigger price level. Stops beyond this cap are deferred using the same mechanism as cascade deferral. |
| `market.matching.stop-trigger-max-notional` | long ≥ 0 | 0 (disabled) | Optional matching-layer notional guard. When > 0, each triggered stop's `qty × triggerPrice` is checked before submission. If the estimate exceeds the cap, the stop is cancelled with `ExecType=Cancelled, OrdRejReason=3`. |
| `market.matching.order-state-pool-size` | int | per Feature 001 | Shared pool bound for `OrderState`, `OrderEntry`, and `StopEntry`. |
| `market.matching.cancel-replace-priority` | enum | `RESET_ON_ANY_CHANGE` | Controls priority-reset behaviour for resting stop orders on cancel/replace. Same semantics as CLOB. |

**Worst-case matching-thread burst (inline synthetic submissions):**

```
max_inline_submissions = stop-trigger-fan-out-limit × stop-cascade-depth-limit
default worst-case = 50 × 8 = 400 synthetic submit() calls
```

Operators should reduce these limits if worst-case matching-thread stall is a concern. `getDeferredStopCount()` gauge metric provides visibility into deferral activity.

---

## Error Handling

| Condition | Behavior | Response |
|-----------|----------|----------|
| `StopEntryPool` exhausted at add time | Log ERROR; emit `ExecType=Rejected, OrdRejReason=0, Text="Stop entry pool exhausted"`; matching thread continues | Should not occur if R-2 pre-trade check is correctly configured. Treat as configuration bug. |
| Cascade depth limit reached | Defer remaining stops to `RESTING`; log WARNING with `instrumentId`, `depth`, and deferred count | Stops activate on next qualifying fill. `deferredStopCount` gauge incremented. |
| Fan-out limit reached at a price level | Defer excess stops to `RESTING`; log WARNING with `instrumentId`, price level, and deferred count | Same deferral mechanism as cascade. |
| Notional cap exceeded at trigger time | Emit `ExecType=Cancelled, OrdRejReason=3`; advance stop to `REMOVED`; return to pool; increment `matching.stop.trigger.notional.cancelled` | Instrument-level guard; does not replace session-layer N-1. |
| SMP cancels triggered order on re-entry | `ClobMatchingEngine` emits `ExecType=Cancelled` for the aggressive triggered order | Consistent with SMP behaviour for any aggressive order. Order is terminal. |
| Triggered stop-market into empty book (`CANCEL` mode) | `ClobMatchingEngine` cancels the residual; `ExecType=Cancelled` emitted | Trigger `ExecType=New` was already emitted; cancellation (not rejection) is the terminal report. |
| Duplicate synthetic command (Topology B/C) | `OrderManager` rejects: order already in `WORKING` or later state; `onSyntheticCommandApplied()` still called; stop advanced to `REMOVED` | Idempotent handling per Rule F-14. No duplicate fill events. |
| `TRIGGERED_PENDING` stop at failover (Topology B/C) | `InstrumentProcessor` calls `flushTriggeredPending()` on lease acquisition; synthetic commands re-submitted | Ensures exactly-once trigger per Rule F-13. Duplicate idempotency per Rule F-14 handles any overlap. |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) / Mechanism | Notes |
|-------|----------------------|----------------------|-------|
| AC-ST-01 | `StopList`, `InstrumentProcessor` | `checkTriggers(highPx, lowPx)` — buy stop: `stopPrice <= highPx` | Uses `buyStopsByPrice.headMap(highPx)` |
| AC-ST-02 | `StopList`, `InstrumentProcessor` | `checkTriggers(highPx, lowPx)` — sell stop: `stopPrice >= lowPx` | Uses `sellStopsByPrice.headMap(Long.MAX_VALUE - lowPx)` |
| AC-ST-03 | `StopList`, `ClobMatchingEngine` | Synthetic `MatchingCommand` with `orderType=MARKET` submitted to engine | Topology A: direct `engine.submit()`. |
| AC-ST-04 | `StopList`, `ClobMatchingEngine` | Synthetic `MatchingCommand` with `orderType=LIMIT`, `price=limitPrice` | `StopEntry.limitPrice` carries the original limit price |
| AC-ST-05 | `OrderManager`, `StopList` | `emitNew` at acceptance (`OrdType=Stop/StopLimit`); trigger `ExecType=New` at trigger time (`OrdType=Market/Limit`) | Same `orderId`, `ClOrdID` in both reports; `OrdType` change is the FIX 4.4 trigger indicator |
| AC-ST-06 | `ClobMatchingEngine` | Triggered stop-market bypasses collar check | Collar exemption for synthetic commands with `orderType=MARKET` produced by stop trigger; flag set by `InstrumentProcessor` before calling `engine.submit(synthetic)` |
| AC-ST-07 | `ClobMatchingEngine` | SMP check applied to triggered order using `entry.accountId` / `entry.firmId` | `accountId` and `firmId` carried from `StopEntry` into `syntheticCommandTemplate` |
| AC-ST-08 | `StopList` | `buyStopsByPrice` ascending key order → ascending stop price; `ArrayDeque` FIFO within level | `entryNanos` is the FIFO key; the deque maintains insertion order |
| AC-ST-09 | `StopList` | `sellStopsByPrice` key = `Long.MAX_VALUE - stopPrice` → descending stop price; FIFO within level | Analogous to AC-ST-08 |
| AC-ST-10 | `StopList.checkTriggers()` | `currentDepth > cascadeDepthLimit` → defer; log WARNING; increment `deferredStopCount` | Warning includes instrument ID, depth, and deferred count |
| AC-ST-11 | `OrderManager` | `CANCEL_REPLACE` with `StopPx` change: `entryNanos` reset in both modes | `StopEntry` removed from old bucket; re-inserted into new bucket with `entryNanos = nanoTime()` |
| AC-ST-12 | `OrderManager` | `CANCEL_REPLACE` with quantity decrease only, `PRESERVE_ON_DECREASE_ONLY` mode: `entryNanos` preserved | `StopEntry` updated in-place; stays in same bucket |
| AC-ST-13 | `StopList` | `primaryRole=false` (standby): `checkTriggers` advances to `TRIGGERED_PENDING` without calling `sequencerTransport.send()` | Standby role enforced by `primaryRole` flag and `leaseHolder.isHeld()` check |
| AC-ST-14 | `InstrumentProcessor`, `StopList` | On lease acquisition: `stopList.flushTriggeredPending()` called before resuming log tailing | Per Rule F-13 |
| AC-ST-15 | `OrderManager`, `StopList` | Duplicate synthetic command: `OrderManager` rejects (order already `WORKING`); `onSyntheticCommandApplied()` advances stop to `REMOVED` | Idempotent; no duplicate fill events; per Rule F-14 |
| AC-ST-16 | `StopList` | Topology A: `TRIGGERED_PENDING` is immediately advanced to `REMOVED` within `checkTriggers` before calling `engine.submit()` | No sequencer in Topology A; direct call path |
| AC-ST-17 | `StopList.checkTriggers()` | `stopTriggerMaxNotional > 0`; `qty × triggerPrice > cap` → `ExecType=Cancelled, OrdRejReason=3`; counter incremented | `triggerPrice = highPx` for buy, `lowPx` for sell |
| AC-ST-18 | `StopList.checkTriggers()` | `stopTriggerMaxNotional > 0`; `qty × triggerPrice <= cap` → submitted normally | No special path; guard passes |
| AC-ST-19 | `StopList.checkTriggers()` | `stopTriggerMaxNotional = 0` → guard not evaluated; all triggered stops submitted | Default behaviour |
| AC-ST-20 | `OrderManager` | `CANCEL_REPLACE` with `LimitPx` change only (no `StopPx` change, no quantity change): `entryNanos` reset in both `PRESERVE_ON_DECREASE_ONLY` and `RESET_ON_ANY_CHANGE` modes | `LimitPx` change is treated as a price-significant change |
| AC-ST-21 | `StopList.checkTriggers()` | Fan-out limit reached at single price level: first N stops submitted; remainder deferred; WARNING logged | `fanOutLimit` config param; per-level check within `checkTriggers` |
| AC-ST-22 | `StopList.checkTriggers()` | Fan-out and cascade limits are independent: reducing fan-out does not suppress cascade deferral logging | Both limits are evaluated separately; warning conditions are independent |
| AC-ST-23 | `OrderManager`, `ClobMatchingEngine` | `CANCEL_REPLACE` of triggered, partially-filled stop-limit now resting as limit: handled as normal CLOB `CANCEL_REPLACE` | Once the stop's synthetic command is applied, the order lives in the CLOB book; `OrderState.orderType` is `LIMIT`; `StopList` entry is `REMOVED` |
| AC-ST-26 | `InstrumentProcessor`, `StopList` | DEFERRED mode: `checkTriggers` enqueues to `deferredStopsQueue` ring buffer; no inline `engine.submit()` | Ring buffer capacity = `order-state-pool-size`; `long[]` array of orderIds |
| AC-ST-27 | `InstrumentProcessor` | DEFERRED mode: main loop drains up to `stop-trigger-batch-size` stops per cycle via `drainDeferredStops()` before dequeuing next inbound command | Bounds per-cycle latency to `batch-size × per-stop-cost` |
| AC-ST-28 | `StopList`, `InstrumentProcessor` | DEFERRED mode: cascade stops enqueued iteratively; no recursion; no cascade depth limit | Queue naturally bounds work per cycle; `cascadeDepthLimit` ignored in DEFERRED mode |
| AC-ST-29 | `StopList`, `InstrumentProcessor` | DEFERRED mode: client-visible execution report ordering identical to INLINE (trigger `ExecType=New` before fills from triggered order) | `ExecType=New` emitted at enqueue time (before drain); fills emitted during drain |
| AC-ST-30 | `InstrumentProcessor` | DEFERRED mode: `getDeferredStopCount()` sustained > 0 for 30 consecutive `MetricsReporter` cycles → alert threshold | Agrona counter read by `MetricsReporter`; alert rule evaluated externally |
| AC-ST-31 | `MarketConfigValidator` | DEFERRED mode: `stop-trigger-batch-size < 1` rejected at startup | `"stop-trigger-batch-size must be >= 1"` |
| AC-ST-32 | `OrderManager.processNewOrder`, `InstrumentProcessor.processTriggers` | Stop-limit accept path adds to `StopList`; trigger path emits second `New` ack via synthetic command in `processTriggers` | Phase 0 fix: `OrderManager` was missing the `stopList.add(stopEntry)` call entirely; resolved as part of the Phase 0 fix kit |
| AC-ST-33 | `OrderManager.cancelOrderFromBook`, `StopList.remove` | Cancel path checks both order book sides; if not found, falls through to `stopList.remove(orderId)` | Stop-list entries are not in the CLOB book; cancel path branches on `removedFromBook` flag |
| AC-ST-34 | `StopList.clear`, `OrderManager.reset` | `StopList.clear()` releases entries to `StopEntryPool`; `OrderManager.reset` invokes `stopList.clear()` after releasing live OrderStates | Required for test isolation in shared-context system tests |

---

## Concurrency Notes

All stop-list state is owned exclusively by the `matching-{N}` thread (T5). No locks, no CAS, no volatile reads are required on the hot path.

| Mutable State | Owner Thread | Sharing |
|--------------|-------------|---------|
| `StopList.buyStopsByPrice`, `sellStopsByPrice` | `matching-{N}` (T5) | None |
| `StopList.stopIndex` (`LongHashMap<StopEntry>`) | `matching-{N}` (T5) | None |
| `StopEntry` fields (including `state`) | `matching-{N}` (T5) | None |
| `StopEntryPool` | `matching-{N}` (T5) | None |
| `StopList.deferredStopCount` | `matching-{N}` (T5) writes | `metrics-reporter` (T9) reads via Agrona counter volatile protocol |
| `StopList.triggeredPendingCount` | `matching-{N}` (T5) writes | `metrics-reporter` (T9) reads via Agrona counter volatile protocol |

**Cascade re-entrancy:** `checkTriggers` is called recursively on the same matching thread in Topology A. The depth counter is passed on the call stack (not stored as instance state), so re-entrancy is safe. In Topology B/C, the cascade is not recursive on the matching thread — the synthetic command is submitted to the sequencer and the matching thread continues; the cascade is effectively serialized through the sequencer log.

**Synthetic command buffer:** `InstrumentProcessor` owns a single pre-allocated `MutableMatchingCommand` (the `syntheticCommand` field established in Feature 001). `StopList.checkTriggers()` receives this template as a parameter, populates it per triggered stop, and passes it to `engine.submit()` (Topology A) or `sequencerTransport.send()` (Topology B/C). `ClobMatchingEngine.submit()` and the sequencer transport must both consume the buffer before returning. Neither retains a reference to it after returning. This is the same flyweight pattern used everywhere on the hot path.

**Queue crossing points introduced by this feature:**

- Trigger `ExecType=New` and the optional notional-cap `ExecType=Cancelled` are written to the session SPSC queue (`SpscArrayQueue<MatchingEvent>`) on the matching thread, exactly as all other `MatchingEvent` writes. If the SPSC is full, the event is dropped and `matchingOutboundDrops` is incremented per the existing policy (the matching thread never blocks).
- In Topology B/C primary, the synthetic `MatchingCommand` is written to the sequencer transport. This is an outbound write from the matching thread to the sequencer's inbound MPSC queue. The matching thread must not block on this write; if the queue is full, the stop remains in `TRIGGERED_PENDING` and the operator must investigate queue sizing.

**Lease gating (Topology B/C):**

`LeaseHolder.isHeld()` is checked in `InstrumentProcessor` before routing events to live sessions and before calling `flushTriggeredPending()`. Stop trigger logic in `checkTriggers` uses the `primaryRole` flag (set at construction from the lease state) to gate synthetic command submission. The role is not changed mid-flight on the matching thread; role transitions happen only at lease acquisition (promotion), which is serialized through the `InstrumentProcessor` lifecycle.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 001 — CLOB Matching Engine | `StopList` is constructed and owned by `InstrumentProcessor`; uses the same `SortedLongKeyMap`, `ArrayDequePool`, and pool sizing as the CLOB book. `MutableMatchingCommand` (syntheticCommand) pre-allocated by Feature 001 design. `ClobMatchingEngine.sweepHighPx()` / `sweepLowPx()` sentinels used to gate `checkTriggers` calls. |
| Feature 002 — Order Lifecycle | Stop order acceptance emits `ExecType=New` per the order lifecycle state machine. Trigger emits a second `ExecType=New`. `OrderState` used to track stop-order lifecycle. Cancel/Replace rules for resting stops follow the same priority-mode logic as the CLOB. |
| Feature 003 — IOC and FOK Orders | Stop orders with `TimeInForce=IOC` or `TimeInForce=FOK` are rejected by the session layer (Feature 005 Rule SP-3) before reaching the matching layer. No IOC/FOK handling is needed in `StopList` or `InstrumentProcessor`. |
| Feature 004 — Pre-Trade Checks | Pre-trade validation (price bounds, tick size, stop price sanity check C-1, session authorization) is applied at original submission time. At trigger time, pre-trade validation is bypassed entirely — only the matching-layer `stop-trigger-max-notional` guard applies. |
| Feature 005 — FIX Session | `FIXTranslator` translates `OrdType=3` (Stop) and `OrdType=4` (StopLimit) to `orderType=4` and `orderType=5` in the `MatchingCommand`. `ExecutionReportBuilder` translates the trigger `ExecType=New` to FIX with updated `OrdType`. The two `ExecType=New` reports (acceptance and trigger) for the same `ClOrdID` are the standard FIX 4.4 stop trigger pattern; clients should handle them. |
| Feature 008 — Cancel-on-Disconnect | `OrderManager.cancelAll(sessionId)` must cancel resting stop orders in addition to CLOB book orders. `StopList.stopIndex` provides O(1) lookup; the session-to-order index (`sessionOrders`) covers both stop orders and book orders. |
| Feature 009 — Persistence | `SnapshotWriter` and `SnapshotLoader` must include `StopList` state. Entries in `TRIGGERED_PENDING` state are persisted so failover promotion can re-submit them. |
| Feature 012 — Matching HA | The three-state stop machine (`RESTING`, `TRIGGERED_PENDING`, `REMOVED`) defined in requirements F-10..F-15 is implemented by this feature. `LeaseHolder`, `flushTriggeredPending()`, and `onSyntheticCommandApplied()` are the integration points with Feature 012. |
| Feature 016 — Market Phases and Auctions | At auction uncross, `InstrumentProcessor` calls `checkTriggers(auctionPx, auctionPx, depth=1, ...)` after all uncross fills and before the phase transition to `CONTINUOUS`. Stop orders are not accepted during non-`CONTINUOUS` phases (enforced at the pre-trade layer). Resting stops are retained across all phase transitions including halt and suspension. |
