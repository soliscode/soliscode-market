# Feature Implementation Design: 023 — Iceberg / Hidden Orders

> Source: docs/system-design/features/023-iceberg-orders/
> Status: Design complete, implementation not started

---

## Summary

Iceberg orders allow a client to submit a large limit or stop-limit order while displaying only a fixed-size clip to the market. The matching engine tracks the hidden reserve in `OrderState`, matches exclusively against the displayed clip, and atomically refills the clip at the back of the price-level queue whenever the clip is fully consumed. Market data continues to aggregate only displayed quantities because `OrderEntry.quantity` already represents only the clip. The feature is self-contained within `market-matching` and `market-session`; no new modules or illegal cross-module dependencies are introduced.

**Quantity invariant (ICE-01):** `totalQty = displayedRemaining + hiddenQty + cumQty`. This holds at all times: after submission, after each partial fill, after each refill, and after cancel/replace. `displayedRemaining` is `OrderEntry.quantity` (the current clip size); `hiddenQty` is `OrderState.hiddenQty`; `cumQty` is `OrderState.cumQty`.

The `MatchingCommand` wire format is already 72 bytes and already includes the `displayQuantity` field (SBE field id=13, offset 49). The `MatchingCommand` interface in `market-api` already declares `displayQuantity()`. `OrderEntry` already has a `displayQty` field. `MutableMatchingCommand` already has `displayQuantity`. Therefore the SBE schema, the `market-api` command interface, and the two POJO fields require **no changes** — this feature activates semantics that the wire layer has already reserved space for.

---

## Affected Modules

| Module | Impact | Nature |
|--------|--------|--------|
| `market-matching` | Modified classes | `OrderState`, `OrderManager`, `ClobMatchingEngine`, `StopEntry`, `StopEntryPool`, `SnapshotWriter`, `SnapshotLoader` |
| `market-matching` | New enum | `IcebergPriorityMode` |
| `market-session` | Modified classes | `FIXTranslator`, `PreTradeValidator`, `ExecutionReportBuilder`, `OrderContext` |
| `market-api` | No change | `MatchingCommand.displayQuantity()` already declared; `OrderEntry.displayQty` already present |
| `market-transport` | No change | SBE `displayQuantity` field already encoded at offset 49 in the 72-byte schema |
| `market-app` | Modified | `MarketProperties.Matching` record gains three new enum-typed fields; `MarketConfigValidator` gains iceberg validation rules; `TopologyAConfiguration` passes new config fields to `ClobMatchingEngine` constructor |

---

## SBE Wire Format Changes

No schema changes are required. The canonical 72-byte `MatchingCommand` schema (defined in `docs/tech-design/serialization.md`) already contains:

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 49 | 8 | `displayQuantity` | int64 |

`0` encodes non-iceberg; a positive value is the display clip size. The `TextCodec` `dispQty` key-value pair (`dispQty=0` for non-iceberg) is already documented in `api-contracts.md` §TextCodec field mapping. No SBE or TextCodec changes are needed.

---

## New Classes

### `IcebergPriorityMode` (`com.soliscode.market.matching`)

**Purpose:** Enum governing whether hidden quantity defers to all displayed orders at the same price level, or is treated as equal-priority to displayed quantity.

```java
public enum IcebergPriorityMode { SAME_PRIORITY, DISPLAY_FIRST }
```

**Module:** `market-matching`. No framework dependency.

**`SAME_PRIORITY` queue model:** each price level holds a single `ArrayDeque<OrderEntry>`. All resting orders — regular and iceberg clips — compete in arrival-time order. A refilled clip is appended to the tail of this single deque with a new timestamp.

**`DISPLAY_FIRST` queue model (ICE-16, ICE-17):** each price level is treated as two logical queues sharing the same price, with an explicit priority ordering:

1. **Primary queue (displayed):** all regular resting orders plus the currently visible iceberg clip. These are stored in the existing `ArrayDeque<OrderEntry>` at the price level.
2. **Secondary queue (hidden reserve):** iceberg orders whose clip has been fully consumed but whose hidden reserve (`hiddenQty > 0`) has not yet been refilled. These are tracked via `OrderState.pendingRefill = true` and `OrderState.pendingRefillEntry` — the `OrderEntry` is removed from the primary deque and held off-book until the primary queue at that price is fully drained.

The sweep algorithm in `DISPLAY_FIRST` mode:
- Match against the primary queue in time order until it is empty or the aggressive order is filled.
- Only after the primary queue at the price level is exhausted do any `pendingRefill` entries get promoted: each is re-assigned a new `entryNanos`, its `quantity` set to `min(displayQty, hiddenQty)`, `hiddenQty` decremented, appended to the (now-empty) primary queue, and `pendingRefill` cleared.
- If the aggressive order still has `leavesQty` and the price still crosses, the sweep resumes against the newly promoted clips.
- This ensures that at any given price level, hidden reserves of iceberg orders are never matched before any displayed order — regular or iceberg clip — at the same price (Rule ICE-17).

### `IcebergDisplayChangePriority` (`com.soliscode.market.matching`)

**Purpose:** Configures how a cancel/replace that changes the display quantity affects the clip's time-priority.

```java
public enum IcebergDisplayChangePriority { RESET, PRESERVE }
```

### `IcebergHiddenChangePriority` (`com.soliscode.market.matching`)

**Purpose:** Configures how a cancel/replace that changes only the hidden reserve (total qty change with display qty unchanged) affects the clip's time-priority.

```java
public enum IcebergHiddenChangePriority { RESET, PRESERVE }
```

---

## Modified Classes

### `OrderState` (`com.soliscode.market.matching`)

**What changes:** Three iceberg-specific fields are added. All are primitive longs or a boolean, so `OrderState` remains a plain pre-allocated POJO with no new object references.

```java
// New fields added to OrderState
private long displayQty;     // configured clip size; 0 = non-iceberg
private long hiddenQty;      // current hidden reserve; decremented on each refill
private boolean isIceberg;   // true when displayQty > 0 (set on reset())
private boolean pendingRefill; // DISPLAY_FIRST mode only: clip consumed, refill deferred
```

The `reset()` method must be extended to clear these four fields.

**Initialization:** `OrderManager.processNewOrder()` reads `command.displayQuantity()`. If `> 0` and `< command.quantity()`, it sets `state.displayQty = command.displayQuantity()`, `state.hiddenQty = command.quantity() - command.displayQuantity()`, and `state.isIceberg = true`. Otherwise all four fields remain zero/false.

**Pool impact:** The four new fields add approximately 17 bytes (3 × 8-byte long + 1 byte boolean, with JVM alignment rounding to ~24 bytes) to each `OrderState` instance. The `OrderStatePool` footprint note in `java-conventions.md` (120 bytes per instance) should be updated to approximately 144 bytes. No change to pool sizing logic.

### `ClobMatchingEngine` (`com.soliscode.market.matching`)

**What changes:** Three new constructor parameters (`IcebergPriorityMode`, `IcebergDisplayChangePriority`, `IcebergHiddenChangePriority`) and modifications to two methods.

#### Constructor

```java
public ClobMatchingEngine(
    OrderBook bids,
    OrderBook asks,
    OrderManager orderManager,
    CancelReplacePriority cancelReplacePriority,
    IcebergPriorityMode icebergPriorityMode,         // new
    IcebergDisplayChangePriority displayChangePriority, // new
    IcebergHiddenChangePriority hiddenChangePriority,   // new
    SelfMatchPrevention smpMode,
    SelfMatchPreventionKey smpKey,
    MarketOrderNoLiquidity noLiquidityMode,
    MarketOrderPriceProtection priceProtection,
    CollarReference collarReference,
    long collarWidthBps,
    LastTradePriceReference lastTradePriceRef,
    OrderEntryPool orderEntryPool,
    ArrayDequePool<OrderEntry> dequePool) { ... }
```

#### `submit()` — FOK Dry-Run with Resting Icebergs

FOK orders are rejected by `PreTradeValidator` if `displayQty > 0` (Rule ICE-03), so an iceberg order itself can never be a FOK order. However, a regular FOK order may arrive against a book that contains resting iceberg orders.

The FOK dry-run (Feature 003, Rule FOK-6) traverses the resting side to check fillability before committing any fills. **The dry-run counts only the displayed clip (`OrderEntry.quantity`) of each resting iceberg order.** It must not count `OrderState.hiddenQty`, because hidden reserves are not displayed liquidity and do not affect the visible book depth that a FOK order may reasonably rely on.

Consequence: a FOK order whose required quantity exceeds the total visible book depth (sum of all `OrderEntry.quantity` values at eligible price levels) will be rejected by the dry-run even if sequential iceberg refills would eventually cover the quantity through multiple sweeps. This is an accepted design trade-off between dry-run simplicity and allocation-free compliance — the dry-run must remain a single non-allocating pass (Rule FOK-6 from Feature 003).

**Implementation note:** the dry-run already iterates `OrderEntry.quantity` in `ClobMatchingEngine.dryRunFok()`. No code change is needed to enforce this rule — `OrderEntry.quantity` is the clip size, not the total order quantity. The implementation is correct by construction. This note documents the deliberate design choice so it is not accidentally "fixed" to include hidden reserves.

#### `submit()` — Refill Logic

After consuming a resting `OrderEntry` (its `quantity` reaches zero during a fill), the engine consults `OrderState`:

```
if (restingEntry.quantity == 0) {
    OrderState restingState = orderManager.get(restingEntry.orderId);
    if (restingState.isIceberg && restingState.hiddenQty > 0) {
        if (icebergPriorityMode == SAME_PRIORITY) {
            // Immediate refill: re-insert at tail of price level
            long clipSize = min(restingState.displayQty, restingState.hiddenQty);
            restingState.hiddenQty -= clipSize;
            restingEntry.quantity = clipSize;
            restingEntry.entryNanos = clock.nextNanos();   // new timestamp
            orderBook.removeEntry(restingEntry);
            orderBook.appendToTailOfLevel(restingEntry.price, restingEntry);
            // entry NOT returned to pool — it is still resting
            emitBookChanged();
        } else { // DISPLAY_FIRST
            restingState.pendingRefill = true;
            orderBook.removeEntry(restingEntry);
            // entry is logically off the book until refill fires
            // do NOT return to pool yet
        }
    } else {
        // Non-iceberg or iceberg exhausted: normal removal and pool return
        orderBook.removeEntry(restingEntry);
        orderEntryPool.release(restingEntry);
        orderManager.releaseToPool(restingState);
    }
}
```

In `DISPLAY_FIRST` mode, after the sweep at a price level completes (i.e., the queue at that level is empty of non-pending-refill entries, or the aggressive order exhausted at this level), all `pendingRefill` orders are refilled and re-inserted at the tail of the level. If the aggressive order still has `leavesQty` and the price still crosses, the sweep continues against the newly refilled clips.

The `OrderEntry` object must not be returned to the pool during a pending-refill window; it must be held in `OrderState` (via a reference field, see below) so it can be re-inserted without a new pool claim.

**`OrderEntry` reference in `OrderState` (DISPLAY_FIRST only):** To hold the `OrderEntry` during the pending-refill window without allocation, `OrderState` carries a nullable `OrderEntry pendingRefillEntry` reference (set when `pendingRefill = true`, cleared on refill or cancel). This adds one object reference (8 bytes on a 64-bit JVM) to `OrderState` but does not allocate a new `OrderEntry`.

#### `processCancelReplace()` — Iceberg Cancel/Replace

When `ClobMatchingEngine` processes a `CancelReplace` command on an iceberg order:

1. Look up `OrderState` for the order. If `isIceberg == false`, proceed with normal cancel/replace logic.
2. Validate: `newTotalQty >= state.cumQty + state.displayQty`. If violated, emit a rejected event with `execType=Rejected`.
3. Determine which change categories apply:
   - `priceChanged = (newPrice != restingEntry.price)`
   - `displayQtyChanged = (newDisplayQty != state.displayQty)`
   - `hiddenQtyChanged = (!priceChanged && !displayQtyChanged && newTotalQty != (state.cumQty + state.displayQty + state.hiddenQty))`
4. Determine whether to **RESET** (remove clip from current position, re-insert at tail with new timestamp) or **PRESERVE** (update quantities in place, queue position unchanged):
   - If `priceChanged` → always RESET at the new price level.
   - If `displayQtyChanged` → apply `displayChangePriority`.
   - If `hiddenQtyChanged` only → apply `hiddenChangePriority`.
5. On RESET: remove `OrderEntry` from book, update `entry.quantity = newDisplayQty`, `entry.price = newPrice`, `entry.entryNanos = clock.nextNanos()`, update `state.hiddenQty = newTotalQty - state.cumQty - newDisplayQty`, insert at tail of new price level. Emit `ExecType=Replace`.
6. On PRESERVE: the clip's position in the price-level queue is not disturbed. The specific in-place update depends on which change category triggered PRESERVE:
   - **Display qty change (`displayChangePriority == PRESERVE`):** set `entry.quantity = newDisplayQty` directly on the `OrderEntry` in its current queue position. Recalculate `state.hiddenQty = newTotalQty - state.cumQty - newDisplayQty`. `entry.entryNanos` is unchanged. The clip retains its time priority relative to other orders at the same price level.
   - **Hidden qty change only (`hiddenChangePriority == PRESERVE`):** `entry.quantity` is not changed (the displayed clip size is unchanged). Set `state.hiddenQty = newTotalQty - state.cumQty - state.displayQty`. `entry.entryNanos` is unchanged. The clip's queue position and displayed quantity are both preserved; only the hidden reserve is adjusted.
   - In both PRESERVE cases, emit `ExecType=Replace`. The invariant `totalQty = displayedRemaining + hiddenQty + cumQty` must hold after the update.

#### `processCancel()` — Iceberg Cancel

No structural change. The standard cancel path removes the `OrderEntry` from the book and returns it to the pool. `OrderState` is released to the pool with `leavesQty` reflecting the total remaining (displayed + hidden). The `ExecutionReport` sent by the session layer reports `LeavesQty=0` and `CumQty=totalQty - leavesQtyAtCancel`.

### `OrderManager` (`com.soliscode.market.matching`)

**What changes:**

- `processNewOrder()`: after claiming `OrderState` from the pool, reads `command.displayQuantity()`. If `> 0` and the command quantity is greater than the display quantity (the two conditions that make it a true iceberg per ICE-06), populates `state.displayQty`, `state.hiddenQty`, and `state.isIceberg = true`. The `OrderEntry` passed to `ClobMatchingEngine` must have `entry.quantity` set to `state.displayQty` (not `command.quantity()`), and `entry.displayQty` set to `state.displayQty`.
- `processNewStopLimitOrder()`: stores the full `command.quantity()` in `StopEntry.quantity` and the `command.displayQuantity()` in `StopEntry.displayQty` (see `StopEntry` changes below). Iceberg semantics do not apply while the order rests in the stop list.
- `triggerStop()`: when a stop-limit iceberg triggers, creates a synthetic `MatchingCommand` with `quantity = stopEntry.quantity`, `displayQuantity = stopEntry.displayQty`. This synthetic command is submitted through the normal matching path, which then initializes `OrderState` iceberg fields as described above.

### `StopEntry` (`com.soliscode.market.matching`)

**What changes:** One new field is added.

```java
private long displayQty;     // iceberg display clip; 0 = non-iceberg stop-limit
```

`reset()` must clear this field. `fromMatchingCommand()` (or the equivalent initialization method) must read `command.displayQuantity()` and store it. This value is carried forward to the synthetic `MatchingCommand` emitted when the stop triggers (Rule ICE-04: iceberg behavior activates only after stop triggers).

### `SnapshotWriter` (`com.soliscode.market.matching`)

**What changes:** The snapshot file format must be extended to persist iceberg state so that iceberg orders recover correctly after a crash (Rule from feature 009 dependency).

The order-book serialization section currently writes `[orderId, price, qty, entryNanos]` per resting order. It must be extended to include iceberg fields:

```
Order book section (per resting OrderEntry):
  orderId      (8 bytes, int64)
  price        (8 bytes, int64)
  qty          (8 bytes, int64)   -- displayed clip
  entryNanos   (8 bytes, int64)
  displayQty   (8 bytes, int64)   -- 0 for non-iceberg
  hiddenQty    (8 bytes, int64)   -- from OrderState; 0 for non-iceberg
  accountId    (4 bytes, int32)
  firmId       (4 bytes, int32)
  minQty       (8 bytes, int64)   -- for feature 024 compatibility
```

The stop-list serialization section must be extended:

```
Stop list section (per StopEntry):
  orderId      (8 bytes)
  stopPrice    (8 bytes)
  orderType    (4 bytes)
  limitPrice   (8 bytes)
  side         (4 bytes)
  quantity     (8 bytes)   -- full total quantity
  entryNanos   (8 bytes)
  accountId    (4 bytes)
  firmId       (4 bytes)
  sessionId    (4 bytes)
  displayQty   (8 bytes)   -- new: 0 for non-iceberg
```

**Note:** The snapshot format version number must be bumped. `SnapshotLoader` must check the version field in the snapshot header and handle both old (pre-iceberg) and new (post-iceberg) snapshot formats during the rollout period, treating absent iceberg fields as zero (non-iceberg).

### `SnapshotLoader` (`com.soliscode.market.matching`)

**What changes:** Reads the extended snapshot format. On load, for each resting order entry with `displayQty > 0`, the loader re-populates `OrderState.displayQty`, `OrderState.hiddenQty`, and `OrderState.isIceberg = true`. This ensures recovered iceberg orders resume their refill behavior correctly.

### `FIXTranslator` (`com.soliscode.market.session`)

**What changes:** Iceberg display quantity extraction from inbound `NewOrderSingle`:

1. Check for tag 1138 (`DisplayQty`); if present and parseable as a positive integer, use as `displayQty`.
2. Else check for tag 210 (`MaxFloor`); if present and parseable as a positive integer, use as `displayQty`.
3. If neither is present, `displayQty = 0` (non-iceberg).
4. If `displayQty >= totalQty` or `displayQty == 0`, set `displayQty = 0` (treat as non-iceberg per ICE-06).

The extracted `displayQty` is stored in `OrderContext.displayQty` (for echo on execution reports) and set on the `MatchingCommand` via the `MutableMatchingCommand.displayQuantity` field (Topology A) or the SBE encoder's `displayQuantity()` setter (Topology B/C).

For `CancelReplace` (`OrderCancelReplaceRequest`, MsgType=G): extract the new `DisplayQty` or `MaxFloor` from the inbound message by the same logic and encode it in the `MatchingCommand`.

### `PreTradeValidator` (`com.soliscode.market.session`)

**What changes:** Two new validation rules inserted after the existing order-type validations, before the quantity bounds check.

**Rule ICE-V-1 (order type compatibility):** If `displayQty > 0` and the resolved `OrderType` is `MARKET`, `IOC`, or `FOK`, reject with `OrdRejReason=0`, `Text="Iceberg not supported for this order type"`.

**Rule ICE-V-2 (minimum display quantity):** If `displayQty > 0` and `displayQty < instrumentConfig.minDisplayQty`, reject with `OrdRejReason=3`, `Text="Display quantity below minimum"`. The effective `minDisplayQty` is `instrumentConfig.minDisplayQty` if configured, otherwise the global `market.matching.min-display-qty`.

`PreTradeValidator` receives instrument-level iceberg config via the existing `InstrumentConfig` injection. A new `minDisplayQty` field is added to `InstrumentConfig` (in `market-app`'s `MarketProperties.InstrumentConfig` record); it defaults to the global fallback when absent.

### `ExecutionReportBuilder` (`com.soliscode.market.session`)

**What changes:**

- `build(MatchingEvent event, OrderContext ctx)`: when `ctx.displayQty > 0`, include FIX tag 210 (`MaxFloor`) in the `ExecutionReport` echoing the original display quantity (Rule ICE-30).
- `LeavesQty` and `CumQty` on the `ExecutionReport` already use `OrderContext.leavesQty` and `OrderContext.cumQty`, which track the total order progress. No change is needed here — the session layer never sees separate clip-level fill events; `MatchingEvent` always carries totals.

### `OrderContext` (`com.soliscode.market.api`)

**What changes:** One new field.

```java
private long displayQty;    // iceberg display clip; 0 for non-iceberg
```

`FIXTranslator` sets this from the extracted `DisplayQty`/`MaxFloor` when constructing the `OrderContext`. `ExecutionReportBuilder` reads it to determine whether to include tag 210. This field is serialized in the `OrderContextStore` Chronicle Queue log (Topology B/C) so it is available on session-layer restart.

---

## Data Flow

### New Iceberg Order (Topology A — matching thread)

```
FIXTranslator (session thread):
  extract displayQty from tag 1138 or tag 210
  validate: PreTradeValidator rules ICE-V-1, ICE-V-2
  set OrderContext.displayQty = displayQty
  encode MatchingCommand with displayQuantity = displayQty
  → MPSC inbound queue

InstrumentProcessor (matching thread):
  OrderManager.processNewOrder(command):
    claim OrderState from pool
    if command.displayQuantity() > 0 && command.displayQuantity() < command.quantity():
      state.displayQty = command.displayQuantity()
      state.hiddenQty  = command.quantity() - command.displayQuantity()
      state.isIceberg  = true
    claim OrderEntry from pool
    entry.quantity = state.isIceberg ? state.displayQty : command.quantity()
    entry.displayQty = state.displayQty
    insert entry into OrderBook at price level tail
  ClobMatchingEngine.submit():
    match entry against aggressor
    if entry.quantity == 0 and state.isIceberg and state.hiddenQty > 0:
      → refill (see Refill Flow)
    emit MatchingEvent with leavesQty = state.leavesQty (= total remaining)

ExecutionReportBuilder (session thread):
  build ExecutionReport from MatchingEvent + OrderContext
  if ctx.displayQty > 0: include MaxFloor (tag 210)
```

### Refill Flow (matching thread, within `submit()`)

```
clip consumed (entry.quantity == 0):
  state = orderManager.get(entry.orderId)
  if state.isIceberg && state.hiddenQty > 0:
    if SAME_PRIORITY:
      clipSize = min(state.displayQty, state.hiddenQty)
      state.hiddenQty -= clipSize
      state.leavesQty unchanged until fill events adjust it
      entry.quantity = clipSize
      entry.entryNanos = clock.nextNanos()        // new timestamp → tail of queue
      orderBook.removeFromCurrentPosition(entry)
      orderBook.appendToTail(entry.price, entry)  // re-use same OrderEntry object
      emitBookChanged()
    if DISPLAY_FIRST:
      state.pendingRefill = true
      state.pendingRefillEntry = entry
      orderBook.removeFromCurrentPosition(entry)
      // continue sweep against remaining displayed orders at this price level
      // after level exhausted: fire all pendingRefill orders (re-insert at tail)
  else:
    // Non-iceberg fully consumed, or iceberg's last clip exhausted
    orderBook.removeFromCurrentPosition(entry)
    orderEntryPool.release(entry)
    orderManager.releaseToPool(state)
```

### Stop-Limit Iceberg Trigger Flow

```
StopList.checkTriggers():
  stopEntry triggered (orderType == STOP_LIMIT, displayQty > 0)
  MutableMatchingCommand synthetic:
    commandType  = NEW_ORDER
    orderType    = LIMIT
    price        = stopEntry.limitPrice
    quantity     = stopEntry.quantity      // full remaining quantity
    displayQuantity = stopEntry.displayQty // carried from StopEntry
  ClobMatchingEngine.submit(synthetic):
    // OrderManager initializes iceberg fields as in New Order flow above
    // First clip placed at limitPrice level tail
```

---

## Configuration

### New config keys

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.matching.iceberg-priority` | `IcebergPriorityMode` | `SAME_PRIORITY` | Display priority rule for matching |
| `market.matching.iceberg-display-change-priority` | `IcebergDisplayChangePriority` | `RESET` | Priority behavior on cancel/replace that changes display qty |
| `market.matching.iceberg-hidden-change-priority` | `IcebergHiddenChangePriority` | `RESET` | Priority behavior on cancel/replace that changes total qty (hidden qty affected) |
| `market.matching.min-display-qty` | int (>= 1) | `1` | Global minimum display quantity |
| `market.instruments[*].min-display-qty` | int (>= 1) | (global fallback) | Per-instrument minimum display quantity override |

### New enum bindings in `framework-patterns.md` §8 table

| Config key | Valid values |
|------------|-------------|
| `market.matching.iceberg-priority` | `SAME_PRIORITY`, `DISPLAY_FIRST` |
| `market.matching.iceberg-display-change-priority` | `RESET`, `PRESERVE` |
| `market.matching.iceberg-hidden-change-priority` | `RESET`, `PRESERVE` |

### Changes to `MarketProperties` (`market-app`)

`MarketProperties.Matching` record gains:

```java
IcebergPriorityMode icebergPriority,                          // default SAME_PRIORITY
IcebergDisplayChangePriority icebergDisplayChangePriority,    // default RESET
IcebergHiddenChangePriority icebergHiddenChangePriority,      // default RESET
int minDisplayQty                                             // default 1
```

`MarketProperties.InstrumentConfig` record gains:

```java
OptionalInt minDisplayQty   // per-instrument override; empty = use global
```

### Changes to `MarketConfigValidator` (`market-app`)

New validation rule:

| Constraint | Condition | Error |
|------------|-----------|-------|
| Minimum display qty range | `market.matching.min-display-qty < 1` | `"min-display-qty must be >= 1"` |
| Per-instrument min-display-qty | `instruments[i].minDisplayQty < 1` (when present) | `"Instrument {symbol}: min-display-qty must be >= 1"` |

### Changes to `TopologyAConfiguration` (`market-app`)

`ClobMatchingEngine` is constructed with three new arguments sourced from `MarketProperties.Matching`:
- `icebergPriority`
- `icebergDisplayChangePriority`
- `icebergHiddenChangePriority`

---

## Error Handling

| Condition | Detected by | Response | Rule |
|-----------|------------|----------|------|
| Iceberg on Market/IOC/FOK order | `PreTradeValidator` (session thread) | `ExecutionReport(ExecType=Rejected, OrdRejReason=0, Text="Iceberg not supported for this order type")` | ICE-03 |
| `displayQty < min-display-qty` | `PreTradeValidator` (session thread) | `ExecutionReport(ExecType=Rejected, OrdRejReason=3, Text="Display quantity below minimum")` | ICE-05 |
| `displayQty >= totalQty` | `FIXTranslator` (session thread) | Silently treats as non-iceberg (sets `displayQty=0`); no rejection | ICE-06 |
| Cancel/replace new `totalQty < cumQty + displayQty` | `ClobMatchingEngine.processCancelReplace()` (matching thread) | `MatchingEvent(ExecType=Rejected)`; session layer produces `OrderCancelReject(CxlRejReason=0, Text="New quantity too small for displayed clip")` | ICE-21 |
| Cancel/replace new `displayQty < min-display-qty` | `ClobMatchingEngine.processCancelReplace()` (matching thread) | `MatchingEvent(ExecType=Rejected)`; session layer produces `OrderCancelReject(CxlRejReason=0, Text="Display quantity below minimum")` | ICE-22 |
| `OrderState` pool exhaustion with pending iceberg refill | `OrderManager` (matching thread) — same policy as all other orders | Reject per `pool-exhaustion-policy`; no special iceberg handling needed since iceberg orders hold their pool slot until fully exhausted | — |

**Note on cancel/replace validation location:** `displayQty >= min-display-qty` for cancel/replace is validated inside `ClobMatchingEngine` (matching thread) rather than `PreTradeValidator` (session thread) because the current `displayQty` for the order is matching-layer state not visible to the session layer. The session layer does not duplicate this check; it forwards the command and acts on the rejection event.

---

## Acceptance Criteria Mapping

| AC | Criterion | Implementation anchor |
|----|-----------|----------------------|
| AC-ICE-01 | Limit order displayQty=10, totalQty=100 rests with 10 visible; BookChanged shows 10 | `OrderManager.processNewOrder()` sets `entry.quantity = displayQty`; `BookChangedBuffer.populate()` traverses `OrderEntry.quantity` (already displayed only) |
| AC-ICE-02 | Incoming order fills clip (10); refill of 10 at tail; hiddenQty decreases by 10 | Refill logic in `ClobMatchingEngine.submit()` (SAME_PRIORITY path) |
| AC-ICE-03 | Refilled clip has new timestamp, loses time priority vs. orders already at that level | `entry.entryNanos = clock.nextNanos()` before re-insert at tail |
| AC-ICE-04 | Large aggressor sweeps multiple refills in one `submit()` | Refill is within the same `submit()` call; immediately eligible; loop continues |
| AC-ICE-05 | Final stub: hiddenQty=5, displayQty=10 → clip of 5; no min-display-qty violation | `clipSize = min(state.displayQty, state.hiddenQty)`; min-display-qty enforced only at submission (ICE-13) |
| AC-ICE-06 | Iceberg fully filled: LeavesQty=0, CumQty=totalQty | Standard fill tracking in `OrderState`; when `hiddenQty == 0` and clip consumed, order reaches terminal state |
| AC-ICE-07 | ExecutionReport LeavesQty and CumQty based on total qty | `MatchingEvent.leavesQty/cumulativeQty` are from `OrderState` which tracks total; session layer does not see partial clip fills separately |
| AC-ICE-08 | Refill does not produce a separate ExecutionReport | Refill emits only `BookChanged`; no `ExecReport` event emitted |
| AC-ICE-09, 10, 11 | Market/IOC/FOK + displayQty → rejected with OrdRejReason=0 | `PreTradeValidator` rule ICE-V-1 |
| AC-ICE-12 | displayQty < min-display-qty → rejected with OrdRejReason=3 | `PreTradeValidator` rule ICE-V-2 |
| AC-ICE-13 | displayQty > totalQty → treated as regular order | `FIXTranslator` sets `displayQty=0` before constructing command |
| AC-ICE-14 | SAME_PRIORITY: iceberg clip competes equally with regular orders | Refill goes to tail of same `ArrayDeque`; no special skip logic |
| AC-ICE-15 | DISPLAY_FIRST: regular order at same price, later timestamp fills before hidden reserve | `pendingRefill = true` defers refill until all other displayed entries at the level are consumed |
| AC-ICE-16 | DISPLAY_FIRST: iceberg displayed clip fills before hidden reserve | Clip is in the displayed `ArrayDeque`; hidden reserve is not; clip fills first by construction |
| AC-ICE-17 | Cancel/replace price change: entire iceberg resets at new price level tail | `processCancelReplace()` RESET branch moves entry to new price level |
| AC-ICE-18 | Cancel/replace display qty change (RESET mode): clip reset to tail | `displayChangePriority == RESET` → remove and re-insert at tail |
| AC-ICE-19 | Cancel/replace display qty change (PRESERVE mode): clip updated in place | `displayChangePriority == PRESERVE` → update `entry.quantity` in place |
| AC-ICE-20 | Cancel/replace hidden qty change (RESET mode): clip reset to tail | `hiddenChangePriority == RESET` → remove and re-insert at tail |
| AC-ICE-21 | Cancel/replace hidden qty change (PRESERVE mode): hidden qty updated, clip unchanged | `hiddenChangePriority == PRESERVE` → update `state.hiddenQty` in place |
| AC-ICE-22 | Cancel/replace new totalQty < cumQty + displayQty → rejected | Validation in `ClobMatchingEngine.processCancelReplace()` |
| AC-ICE-23 | BookChanged reports only displayed quantity in aggregate | No change needed; `BookChangedBuffer.populate()` already sums `OrderEntry.quantity` which IS the clip |
| AC-ICE-24 | Stop-limit iceberg: stop triggers, first clip placed on book | `triggerStop()` creates synthetic command with `displayQuantity = stopEntry.displayQty` |
| AC-ICE-25 | ExecutionReport includes MaxFloor (tag 210) | `ExecutionReportBuilder` includes tag 210 when `ctx.displayQty > 0` |
| AC-ICE-26 | CancelAll cancels entire iceberg (displayed + hidden) | `OrderManager.processCancelAll()` iterates `sessionOrderIndex`, cancels all orders; returns `OrderEntry` and `OrderState` to pools; `leavesQty` in the event reflects total remaining (standard behavior) |
| AC-ICE-27 | No crossed book after any iceberg sequence | Invariant maintained by single-threaded design; refill appends to tail, does not inject at head; existing no-cross invariant is sufficient |
| AC-ICE-28 | `ClobMatchingEngine.sweepOppositeBook` (refill branch) | When `newRestingQty == 0` and `restingState.isIceberg() && restingState.hiddenQty() > 0`, compute `clipSize = min(displayQty, hiddenQty)`, decrement `hiddenQty`, set `entry.quantity(clipSize)`, refresh `entryNanos`, and `passiveSide.insert(entry)` |
| AC-ICE-29 | `ClobMatchingEngine.sweepOppositeBook` (refill branch) | `Math.min(restingState.displayQty(), restingState.hiddenQty())` produces the final stub when `hiddenQty < displayQty` |
| AC-ICE-30 | `ClobMatchingEngine.processLimitOrder` → `restOrder` | Aggressive iceberg crosses opposite side via `sweepOppositeBook`; residual rests via `restOrder` carrying `displayQty` and `minQty` from the command |

---

## Concurrency Notes

All iceberg state (`OrderState.displayQty`, `hiddenQty`, `isIceberg`, `pendingRefill`, `pendingRefillEntry`) is owned exclusively by the matching thread (T5) for the instrument's partition. This follows the existing single-threaded-per-instrument ownership model documented in `concurrency.md` §3. No locks, CAS, or memory barriers are introduced on the hot path.

The `pendingRefillEntry` reference in `OrderState` is a same-thread reference — the `OrderEntry` object is removed from the `OrderBook`'s `ArrayDeque` (so it is not visible to any depth traversal) but remains referenced by `OrderState` until the refill fires. This is safe because all book operations occur on the same matching thread.

The `ExecutionReport`'s `LeavesQty` and `CumQty` reflect the total order size (not just the displayed clip). This is the only piece of iceberg state that crosses the matching-to-session boundary; it crosses via the existing `MatchingEvent` on the `SpscArrayQueue<MatchingEvent>` (per-session outbound queue). No new cross-thread state sharing is introduced.

`OrderContext.displayQty` is written once by `FIXTranslator` (session thread) when the order is created and read by `ExecutionReportBuilder` (same session thread). No cross-thread access.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| **001 — CLOB Matching Engine** | Core `submit()` sweep loop is modified; `OrderEntry`, `OrderState`, `ClobMatchingEngine` constructor, and `OrderManager.processNewOrder()` are all extended |
| **002 — Order Lifecycle** | `OrderState` gains `displayQty`, `hiddenQty`, `isIceberg`, `pendingRefill`, `pendingRefillEntry`; lifecycle transitions are unchanged |
| **004 — Pre-Trade Checks** | `PreTradeValidator` gains two new rules (ICE-V-1, ICE-V-2); `InstrumentConfig` gains `minDisplayQty` |
| **005 — FIX Session** | `FIXTranslator` extracts tag 1138/210; `ExecutionReportBuilder` echoes tag 210; `OrderContext` gains `displayQty` |
| **006 — Market Data** | No code change; `BookChanged` aggregation already uses `OrderEntry.quantity` = displayed clip |
| **007 — Stop Order Trigger** | `StopEntry` gains `displayQty`; `triggerStop()` propagates display quantity to synthetic command |
| **009 — Persistence/Recovery** | `SnapshotWriter`/`SnapshotLoader` extended for iceberg fields; snapshot format versioned |
| **016 — Market Phases/Auctions** | Iceberg total quantity for indicative uncrossing is deferred to Feature 016 |
| **024 — Minimum Quantity Orders** | Independent modifier; `OrderEntry.minQty` and iceberg fields coexist without interaction; both can be set on the same order |
