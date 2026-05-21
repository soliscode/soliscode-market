# Feature 007 — Stop Order Trigger: Design

## Summary

Stop and stop-limit orders rest in the `StopList` until a fill at or past their trigger price causes conversion and re-entry into the CLOB. The `StopList` is owned by `InstrumentProcessor`, accessed only on the matching thread, and requires no locking. All design decisions here close the open questions in `requirements.md` and address the gaps identified in the design reviews.

## Scope

**In scope:**
- `StopList` data structure and memory allocation strategy
- Precise trigger condition for buy and sell stops
- Trigger check timing, complexity, and cascade handling
- Priority order for simultaneously triggered stops
- Execution-report sequencing for the trigger New report
- Collar and SMP applicability on triggered order re-entry
- Cancel/replace behaviour for resting stop orders
- Stop state machine for Topology B/C primary/standby (F-10..F-15)

**Out of scope:**
- Pre-trade validation of stop price at submission time (→ `features/004`, Rule C-1)
- Session-layer FIX translation of stop order fields (→ `features/005`)
- Cancel-on-disconnect cancellation of resting stop orders (→ `features/008`)

---

## Data Structure

### StopEntry

Each resting stop order in the stop list is a `StopEntry`:

| Field | Description |
|-------|-------------|
| `orderId` | Internal order identity |
| `stopPrice` | Trigger price (fixed-point × 10,000) |
| `orderType` | `STOP` (converts to market on trigger) or `STOP_LIMIT` (converts to limit) |
| `limitPrice` | For `STOP_LIMIT` orders only: the limit price after conversion |
| `side` | Buy or sell |
| `quantity` | Original quantity |
| `account` | Account identifier, carried into the synthetic `MatchingCommand` for SMP evaluation |
| `sessionId` | For routing synthetic events back to the correct session SPSC |
| `state` | `RESTING`, `TRIGGERED_PENDING`, or `REMOVED` (Topology B/C) |
| `entryNanos` | Monotonic nanosecond timestamp when the stop entered the list; tiebreaker within a price level |

### Memory Allocation

`StopEntry` objects are drawn from a **pre-allocated pool** managed by `StopList`. Pool size equals `market.matching.order-pool-size` (the same bound used for `OrderState`). Pool exhaustion cannot occur in normal operation because pre-trade Rule R-2 (max-resting-orders) counts stop orders against the per-session resting-order limit. If pool exhaustion is detected at runtime (a safety guard), the matching thread logs an error at ERROR level and rejects the incoming stop submission — this should be treated as a configuration bug, not a recoverable runtime condition.

`StopEntry` instances are returned to the pool when the entry reaches state `REMOVED`.

### Indexes

```
buyStopsByPrice:  SortedLongKeyMap<ArrayDeque<StopEntry>>   // key = stopPrice ascending
sellStopsByPrice: SortedLongKeyMap<ArrayDeque<StopEntry>>   // key = Long.MAX_VALUE - stopPrice (descending price as ascending key)
stopIndex:        LongHashMap<StopEntry>                  // orderId → StopEntry for O(1) cancel lookup
```

`ArrayDeque<StopEntry>` instances at each price level are allocated when a new price level is first populated and returned to a pool when the level becomes empty. These allocations occur at order-arrival time (one per new price level), not per fill.

`SortedLongKeyMap` is pre-allocated at construction — no heap allocation on insert or remove. See Feature 001 design.md for the data structure description.

---

## Trigger Condition

After every sweep, `StopList.checkTriggers(highPx, lowPx)` is called by `InstrumentProcessor`:

| Side | Trigger condition | Reference price | Index query |
|------|-----------------|-----------------|-------------|
| Buy stop | `highPx >= stopPrice` | `highPx` | `buyStopsByPrice.headMap(highPx + 1)` — all entries with key ≤ highPx |
| Sell stop | `lowPx <= stopPrice` | `lowPx` | `sellStopsByPrice.headMap(Long.MAX_VALUE - lowPx + 1)` — all entries with key ≤ (MAX_VALUE - lowPx), i.e. stopPrice ≥ lowPx |

`InstrumentProcessor` tracks `highPx` and `lowPx` during the sweep (the highest and lowest fill prices across all levels consumed). `checkTriggers(highPx, lowPx)` is called once after the full sweep completes, not once per fill within the sweep.

**Why both prices are needed:** A multi-level buy sweep fills at ascending prices (e.g. 100, 102, 105). Using only the last fill price (105) would miss sell stops between the first and last fill (e.g. a sell stop at `stopPrice=101` should trigger because the market traded at 100 ≤ 101). Using `lowPx=100` for sell stops and `highPx=105` for buy stops ensures all stops that should have triggered during the sweep are captured. This matches CME Globex's sweep high/low approach.

For single-fill results (no multi-level sweep), `highPx == lowPx == fillPx`.

**Complexity:** O(k) where k is the number of triggered stops. k is bounded by the total number of resting stops for the instrument, which is bounded by the per-session R-2 limit × connected session count. The R-2 pre-trade check is the operational bound; this relationship must be documented in operator runbooks.

---

## Priority Order for Simultaneously Triggered Stops

When multiple stops trigger from a single fill, re-submission order determines book-entry time and therefore FIFO priority. The rule is **price-then-time** for each side:

| Side | Re-submission order | Rationale |
|------|--------------------|-----------|
| Buy stops | Ascending stop price (lowest first); FIFO `entryNanos` order within each price level | Lowest stop price was the first threshold reached as the market rose |
| Sell stops | Descending stop price (highest first); FIFO `entryNanos` order within each price level | Highest stop price was the first threshold reached as the market fell |

This matches CME Group's stop order trigger priority convention.

---

## Cascade Handling

A triggered stop order is re-submitted through `MatchingEngine.submit()` on the same matching thread (direct call, no queue enqueue). If that submission produces fills, `checkTriggers(newHighPx, newLowPx)` is called again with the sweep's high/low prices, potentially triggering further stops.

**Cascade depth limit:** `market.matching.stop-cascade-depth-limit` (default `8`). This counts the number of recursive `checkTriggers` calls initiated by triggered stops from a single original fill event, not the total number of stops submitted.

If the cascade depth limit is reached, stops that would have triggered from the final cascade level are **not submitted inline**. They remain in `RESTING` state and will trigger naturally on the next fill that crosses their price level. The matching thread logs a WARNING with instrument ID, depth reached, and number of deferred stops. This warning signals an unusual market condition (e.g., a large market order sweeping through multiple stop price levels); it is not an error condition.

**Rationale for deferral over unlimited inline processing:** unlimited inline cascade risks holding the matching thread for an unbounded duration. Deferral to the next fill is safe because the market price has already crossed the deferred stops' trigger levels — they will trigger on the next fill at or past the same price.

**Stale deferred stops:** If the market moves away from the deferred stops' trigger levels before the next fill (e.g. the book is replenished at prices above a deferred sell stop's trigger), those stops will remain in `RESTING` state indefinitely until the market trades at or past their trigger level again. This is an accepted edge case — it is the same behaviour a stop would exhibit if it had been submitted after the cascade rather than before. To give operators visibility, `StopList` exposes a `getDeferredStopCount()` gauge metric (Micrometer) that tracks the number of stops deferred by the cascade depth limit and not yet re-triggered. A non-zero value sustained over time warrants operator review of the cascade depth limit configuration.

---

## Execution Report Sequencing

Two `ExecType=New` reports are emitted for each stop order:

| Report | When | ExecType | OrdStatus | OrdType |
|--------|------|----------|-----------|---------|
| Acceptance | Stop placed in stop list | New (0) | New (0) | Stop (3) or StopLimit (4) |
| Trigger | Immediately before converted order sweeps the book | New (0) | New (0) | Market (1) for Stop; Limit (2) for StopLimit |

Both reports carry the **same** `OrderID`, `ClOrdID`, `Side`, and `Symbol` as the original submission. The trigger New report is enqueued to the session SPSC **before** the matching sweep begins, guaranteeing the client sees New before any fill reports for the triggered order.

The trigger New report is generated by `InstrumentProcessor` from the `StopEntry` fields and the `OrderContext` retrieved from `OrderContextStore` via `sessionId`. It is not generated by `ClobMatchingEngine` — the engine sees only the converted synthetic `MatchingCommand` (market or limit) and produces fill events as normal.

FIX clients that see two `ExecType=New` reports for the same `ClOrdID` / `OrderID` should handle this as the standard stop trigger notification pattern. The `OrdType` field changing from Stop/StopLimit to Market/Limit is the indicator that the second report is the trigger notification.

---

## Collar Applicability

Triggered stop orders that convert to **market orders** are **exempt from the price-protection collar** at trigger time.

Rationale: the stop price is the owner's explicit protection level. Applying a collar above the stop price would produce unexpected cancellations. This matches CME and NYSE Arca behaviour. A stop buy at 100 with a collar-width of 50 bps should execute near 100, not be cancelled because the prevailing ask is 100.5.

Triggered **stop-limit** orders convert to limit orders. Limit orders are not subject to the collar regardless.

---

## SMP on Stop Re-entry

SMP applies to triggered stop orders **identically to any other aggressive order**. When a stop order is re-submitted as a synthetic `MatchingCommand`, the `account` field from the original `StopEntry` is carried into the command. The `ClobMatchingEngine` evaluates the configured SMP mode against candidate resting orders using this `account` value, per Rule R6 in `features/001`.

No SMP bypass or override applies at trigger time. If the SMP mode is `CANCEL_AGGRESSIVE`, the triggered order may be cancelled immediately upon re-entry if same-account resting orders exist on the opposite side. An `ExecType=Cancelled` report is produced and the order is terminal.

---

## Short Sale Price Test (SS-2) at Trigger Time

Triggered stop-sell-short orders bypass SS-2 (the SSR uptick rule) at trigger time. The SS-2 check was applied at original submission time. Re-applying SS-2 at trigger time (when the SSR status may differ from submission time) is out of scope for v1.

Accepted limitation: a stop-sell-short order placed before SSR activation may execute during SSR without the uptick check. Documented in `features/004` Risk 4.

---

## Cancel/Replace of a Resting Stop Order

`OrderCancelReplaceRequest` may modify the `StopPx`, `OrderQty`, or `Price` (for stop-limit) of a resting stop order:

The stop list follows the same `market.matching.cancel-replace-priority` mode as the CLOB book:

**`StopPx` changes (both modes):** Remove from current price bucket; insert into new price bucket; **`entryNanos` reset**. A stop-price change always resets priority — this is universal convention (analogous to a limit-price change in the CLOB, which resets priority in both modes).

**Non-`StopPx` changes (`OrderQty`, `Price`/limitPrice):**

| Mode | Behaviour |
|------|-----------|
| `PRESERVE_ON_DECREASE_ONLY` | Quantity decrease only (no `StopPx` change): `entryNanos` preserved, entry stays in same bucket. Any other modification (quantity increase, `Price` change): `entryNanos` reset. |
| `RESET_ON_ANY_CHANGE` | Any modification resets `entryNanos`, even a quantity decrease. Entry stays in same bucket (unless `StopPx` also changed). |

This ensures operators get consistent priority-reset behaviour across the CLOB book and the stop list from a single config knob.

---

## Topology B/C: Stop State Machine

In multi-process deployments, stop orders use the three-state machine defined in requirements F-10..F-15 to ensure exactly-once trigger semantics across primary and standby:

```mermaid
stateDiagram-v2
    [*] --> RESTING
    RESTING --> TRIGGERED_PENDING : "primary submits synthetic command"
    TRIGGERED_PENDING --> REMOVED : "synthetic command applied from log"
    REMOVED --> [*]
```

**State transitions on the matching thread:**

| Role | Event | Transition |
|------|-------|-----------|
| Primary | `checkTriggers(highPx, lowPx)` identifies a triggered stop | `RESTING → TRIGGERED_PENDING`; primary submits synthetic `MatchingCommand` to sequencer |
| Primary | Synthetic command's `seqNo` applied from sequencer log | `TRIGGERED_PENDING → REMOVED` |
| Standby | `checkTriggers(highPx, lowPx)` identifies the same triggered stop | `RESTING → TRIGGERED_PENDING`; standby does **not** submit a synthetic command |
| Standby | Primary's synthetic command arrives via the sequencer log | `TRIGGERED_PENDING → REMOVED` (applied as normal log replay) |
| New primary (failover) | Lease acquired; `TRIGGERED_PENDING` stops found | Submit synthetic commands immediately before processing further log entries (F-13) |
| Any role | Synthetic command arrives but `OrderManager` rejects it (order already Working or later) | `TRIGGERED_PENDING → REMOVED` — idempotent; handles duplicate from crashed primary (F-14) |

The `StopEntry.state` field stores the current state. `StopList` exposes a `getTriggeredPendingCount()` counter for diagnostic metrics.

In **Topology A** (single process, no sequencer), the `TRIGGERED_PENDING` state is transient and immediately advances to `REMOVED` within the same `checkTriggers` call. The standby and failover paths are never reached.

---

## Implementation Approach

- `StopList` is a field of `InstrumentProcessor`; no external references
- Pool is allocated at `InstrumentProcessor` startup from `market.matching.order-pool-size`
- `LongHashMap<StopEntry>` (`stopIndex`) provides O(1) cancel lookup; no allocation after warmup
- `TreeMap` price-level buckets use the same empty-level cleanup as the CLOB order book: when an `ArrayDeque` is emptied, its `TreeMap` entry is removed immediately
- The synthetic `MatchingCommand` for a triggered stop reuses the same `orderId`; command type changes to `MARKET` or `LIMIT` as appropriate
- In Topology A, the synthetic command is passed directly to `ClobMatchingEngine.submit()` on the matching thread — no queue enqueue
- In Topology B/C, the synthetic command is submitted to the sequencer, advancing the stop to `TRIGGERED_PENDING` before submission

---

## Configuration Keys

| Key | Default | Description |
|-----|---------|-------------|
| `market.matching.stop-cascade-depth-limit` | `8` | Maximum recursive `checkTriggers` depth per fill event before deferring remaining stops |
| `market.matching.order-pool-size` | (required) | Shared pre-allocation pool for `OrderState` and `StopEntry`; size to `max-sessions × R-2-limit + margin` |
