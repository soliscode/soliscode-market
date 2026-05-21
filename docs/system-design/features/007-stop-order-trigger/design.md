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
- Pre-trade validation of stop price at submission time (-> `features/004`, Rule C-1)
- Session-layer FIX translation of stop order fields (-> `features/005`)
- Cancel-on-disconnect cancellation of resting stop orders (-> `features/008`)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Trigger condition for buy stops | `highPx >= stopPx` | A multi-level buy sweep fills at ascending prices; using `highPx` captures all buy stops triggered at any intermediate price level during the sweep |
| Trigger condition for sell stops | `lowPx <= stopPx` | Using `lowPx` captures all sell stops triggered at any intermediate price level during the sweep |
| Trigger check timing | Once after the full sweep completes, using `highPx`/`lowPx` | Avoids per-fill trigger checks during the sweep; `highPx` and `lowPx` are the highest and lowest fill prices across all levels consumed |
| Priority among triggered stops | Price-then-time per side (buy: ascending stop price, FIFO within level; sell: descending stop price, FIFO within level) | Matches CME Group's stop order trigger priority convention |
| Cascade handling | Recursive `checkTriggers` calls with configurable depth limit (default 8) | Unlimited cascade risks unbounded matching thread hold time; deferral to next fill is safe because the market price has already crossed the deferred stops' trigger levels |
| Collar applicability on triggered stop-market | Exempt from price-protection collar | The stop price is the owner's explicit protection level; applying a collar above the stop price would produce unexpected cancellations; matches CME and NYSE Arca behaviour |
| SMP on stop re-entry | Applies identically to any other aggressive order | No SMP bypass at trigger time; `account` field carried from original `StopEntry` into synthetic `MatchingCommand` |
| SS-2 at trigger time | Bypassed for v1 | SS-2 was applied at original submission time; re-applying at trigger time (when SSR status may differ) is out of scope |
| Memory allocation for StopEntry | Pre-allocated pool shared with `OrderState` | Pool size bounded by `market.matching.order-pool-size`; pre-trade Rule R-2 prevents pool exhaustion in normal operation |
| Topology A TRIGGERED_PENDING | Transient; immediately advances to REMOVED | No sequencer in Topology A; direct call to `ClobMatchingEngine.submit()` |

## Implementation Approach

### Data Structure

#### StopEntry

Each resting stop order in the stop list is a `StopEntry`:

| Field | Description |
|-------|-------------|
| `orderId` | Internal order identity |
| `stopPrice` | Trigger price (fixed-point x 10,000) |
| `orderType` | `STOP` (converts to market on trigger) or `STOP_LIMIT` (converts to limit) |
| `limitPrice` | For `STOP_LIMIT` orders only: the limit price after conversion |
| `side` | Buy or sell |
| `quantity` | Original quantity |
| `account` | Account identifier, carried into the synthetic `MatchingCommand` for SMP evaluation |
| `sessionId` | For routing synthetic events back to the correct session SPSC |
| `state` | `RESTING`, `TRIGGERED_PENDING`, or `REMOVED` (Topology B/C) |
| `entryNanos` | Monotonic nanosecond timestamp when the stop entered the list; tiebreaker within a price level |

#### Memory Allocation

`StopEntry` objects are drawn from a **pre-allocated pool** managed by `StopList`. Pool size equals `market.matching.order-pool-size` (the same bound used for `OrderState`). Pool exhaustion cannot occur in normal operation because pre-trade Rule R-2 (max-resting-orders) counts stop orders against the per-session resting-order limit. If pool exhaustion is detected at runtime (a safety guard), the matching thread logs an error at ERROR level and rejects the incoming stop submission -- this should be treated as a configuration bug, not a recoverable runtime condition.

`StopEntry` instances are returned to the pool when the entry reaches state `REMOVED`.

#### Synthetic Command Buffer

`StopList` owns a single pre-allocated `DirectBuffer` used to compose synthetic `MatchingCommand` entries for triggered stops. For each triggered stop, the buffer is **overwritten (cleared on entry)** with the converted command fields before being passed to `ClobMatchingEngine.submit()`.

`checkTriggers(highPx, lowPx)` does **not** return a collection of triggered stops or `MatchingCommand` objects. Synthetic commands are submitted inline during iteration — one per triggered stop, in priority order — with no intermediate collection. `ClobMatchingEngine.submit()` reads the buffer synchronously and must not retain a reference to it after returning. The buffer is then overwritten for the next triggered stop.

This follows the same flyweight pattern as the `MatchingEvent` return list in `ClobMatchingEngine.submit()` (pre-allocated, cleared on entry, caller must not retain). No heap allocation occurs: one `DirectBuffer` per `StopList`, pre-allocated at `InstrumentProcessor` startup, reused for every trigger event.

**Ownership:** `StopList` owns the buffer exclusively. `InstrumentProcessor` never retains a reference to it across `checkTriggers` calls. No other component holds a reference to this buffer.

#### Indexes

```
buyStopsByPrice:  SortedLongKeyMap<ArrayDeque<StopEntry>>   // key = stopPrice ascending
sellStopsByPrice: SortedLongKeyMap<ArrayDeque<StopEntry>>   // key = Long.MAX_VALUE - stopPrice (descending price as ascending key)
stopIndex:        LongHashMap<StopEntry>                  // orderId -> StopEntry for O(1) cancel lookup
```

`ArrayDeque<StopEntry>` instances at each price level are allocated when a new price level is first populated and returned to a pool when the level becomes empty. These allocations occur at order-arrival time (one per new price level), not per fill.

`SortedLongKeyMap` is pre-allocated at construction -- no heap allocation on insert or remove. See Feature 001 design.md for the data structure description.

### Trigger Condition

After every sweep, `StopList.checkTriggers(highPx, lowPx)` is called by `InstrumentProcessor`:

| Side | Trigger condition | Reference price | Index query |
|------|-----------------|-----------------|-------------|
| Buy stop | `highPx >= stopPrice` | `highPx` | `buyStopsByPrice.headMap(highPx + 1)` -- all entries with key <= highPx |
| Sell stop | `lowPx <= stopPrice` | `lowPx` | `sellStopsByPrice.headMap(Long.MAX_VALUE - lowPx + 1)` -- all entries with key <= (MAX_VALUE - lowPx), i.e. stopPrice >= lowPx |

`InstrumentProcessor` tracks `highPx` and `lowPx` during the sweep (the highest and lowest fill prices across all levels consumed). `checkTriggers(highPx, lowPx)` is called once after the full sweep completes, not once per fill within the sweep.

**Why both prices are needed:** A multi-level buy sweep fills at ascending prices (e.g. 100, 102, 105). Using only the last fill price (105) would miss sell stops between the first and last fill (e.g. a sell stop at `stopPrice=101` should trigger because the market traded at 100 <= 101). Using `lowPx=100` for sell stops and `highPx=105` for buy stops ensures all stops that should have triggered during the sweep are captured. This matches CME Globex's sweep high/low approach.

For single-fill results (no multi-level sweep), `highPx == lowPx == fillPx`.

**Complexity:** O(k) where k is the number of triggered stops. k is bounded by the total number of resting stops for the instrument, which is bounded by the per-session R-2 limit x connected session count. The R-2 pre-trade check is the operational bound; this relationship must be documented in operator runbooks.

### Priority Order for Simultaneously Triggered Stops

When multiple stops trigger from a single fill, re-submission order determines book-entry time and therefore FIFO priority. The rule is **price-then-time** for each side:

| Side | Re-submission order | Rationale |
|------|--------------------|-----------|
| Buy stops | Ascending stop price (lowest first); FIFO `entryNanos` order within each price level | Lowest stop price was the first threshold reached as the market rose |
| Sell stops | Descending stop price (highest first); FIFO `entryNanos` order within each price level | Highest stop price was the first threshold reached as the market fell |

This matches CME Group's stop order trigger priority convention.

### Cascade Handling

A triggered stop order is re-submitted through `MatchingEngine.submit()` on the same matching thread (direct call, no queue enqueue). If that submission produces fills, `checkTriggers(newHighPx, newLowPx)` is called again with the sweep's high/low prices, potentially triggering further stops.

**Cascade execution report ordering:** All fill reports from the original aggressive sweep are emitted before any `ExecType=New` trigger report or fill report for cascade stop orders. `checkTriggers` is called by `InstrumentProcessor` only after `submit()` returns, so no cascade report can precede any fill report from the sweep that caused the trigger.

Within a cascade, execution reports are produced in depth-first order — not breadth-first. For each triggered stop processed inline, the following sequence is completed in full before the next stop at the same depth is processed: (1) `ExecType=New` trigger report for the stop, (2) fill reports from the triggered order's sweep (if any), (3) fill reports and `ExecType=New` trigger reports from any next-level cascade stops triggered by those fills. Stop B's `ExecType=New` trigger report is never emitted before stop A's fill reports. Example: if stop A triggers, sweeps, and triggers stop B, the client sees: New(A) → Fills(A) → New(B) → Fills(B).

**Cascade depth limit:** `market.matching.stop-cascade-depth-limit` (default `8`). This counts the number of recursive `checkTriggers` calls initiated by triggered stops from a single original fill event, not the total number of stops submitted.

If the cascade depth limit is reached, stops that would have triggered from the final cascade level are **not submitted inline**. They remain in `RESTING` state and will trigger naturally on the next fill that crosses their price level. The matching thread logs a WARNING with instrument ID, depth reached, and number of deferred stops. This warning signals an unusual market condition (e.g., a large market order sweeping through multiple stop price levels); it is not an error condition.

**Rationale for deferral over unlimited inline processing:** unlimited inline cascade risks holding the matching thread for an unbounded duration. Deferral to the next fill is safe because the market price has already crossed the deferred stops' trigger levels -- they will trigger on the next fill at or past the same price.

**Stale deferred stops:** If the market moves away from the deferred stops' trigger levels before the next fill (e.g. the book is replenished at prices above a deferred sell stop's trigger), those stops will remain in `RESTING` state indefinitely until the market trades at or past their trigger level again. This is an accepted edge case -- it is the same behaviour a stop would exhibit if it had been submitted after the cascade rather than before. To give operators visibility, `StopList` exposes a `getDeferredStopCount()` gauge metric (Micrometer) that tracks the number of stops deferred by the cascade depth limit and not yet re-triggered. A non-zero value sustained over time warrants operator review of the cascade depth limit configuration.

**Operational risk — cascade fill prices:** The cascade depth limit bounds the number of recursive trigger levels processed inline per fill event, but it does **not** bound the fill prices of the triggered orders. In a thin or one-sided book, a triggered stop-market may sweep to extreme prices. Each fill updates `LastTradePriceCache`, potentially triggering the next level of stops. Under a cascade, fills may occur at prices far beyond the original stop's trigger level. This is intentional by design (stops are exempt from the price collar) and matches CME and NYSE Arca behavior, but the operational risk is real. Operators should:
- Monitor `matching.stop.cascade.depth` and `matching.stop.cascade.deferred` counters; any sustained non-zero cascade depth warrants review of stop density on the affected instrument.
- Consider enabling `market.matching.market-order-price-protection=COLLAR` globally; while this collar does not apply to triggered stop-markets (exempt by Rule), it does apply to any submitted market orders that might interact with a cascade.
- Consider enabling `market.matching.stop-trigger-max-notional` to cancel triggered stops whose estimated notional (qty × triggerPrice) exceeds a configurable cap, providing a last-resort per-order bound.

### Trigger-Time Notional Guard (Optional)

When `market.matching.stop-trigger-max-notional` is set to a positive value, `StopList.checkTriggers()` evaluates each triggered stop before submitting the synthetic command:

```
estimatedNotional = stopEntry.quantity × triggerPrice
```

where `triggerPrice` is `highPx` for buy stops and `lowPx` for sell stops — the actual fill price that caused the trigger. If `estimatedNotional > stopTriggerMaxNotional`, the stop is **cancelled** rather than submitted:

- `ExecType=Cancelled`, `OrdRejReason=3`, `Text="Triggered stop cancelled — notional cap exceeded at trigger time"`
- The cancellation report is enqueued to the session SPSC (same path as any other cancellation)
- The `StopEntry` is advanced to `REMOVED` and returned to the pool
- `matching.stop.trigger.notional.cancelled` counter is incremented (one per cancelled stop)

**Scope and intent:** This is an instrument-level guard computed entirely within the matching thread. It does not require a session-level context lookup and does not replace the session-layer N-1 rule. Its purpose is to provide a coarse bound against runaway notional from stop-markets filling at extreme prices in thin books. It is disabled by default (`0`) because most deployments manage this risk through position limits and clearing-level controls; enabling it adds a multiply-and-compare per triggered stop on the hot path.

**Stop-limit orders:** For triggered stop-limit orders, `triggerPrice` is still `highPx`/`lowPx` (the sweep price that caused the trigger), not the limit price. The limit price caps the actual fill price, so using the trigger price is a conservative upper bound on notional.

**Pre-trade N-1 relationship:** The session-layer N-1 cap (per-order notional at submission) uses a different reference price (last trade or collar reference at submission time) and a different threshold. The two checks are independent; both may be configured simultaneously. See Feature 004 Known Limitations for a full account of which checks are bypassed at trigger time.

### Execution Report Sequencing

Two `ExecType=New` reports are emitted for each stop order:

| Report | When | ExecType | OrdStatus | OrdType | LeavesQty | CumQty |
|--------|------|----------|-----------|---------|-----------|--------|
| Acceptance | Stop placed in stop list | New (0) | New (0) | Stop (3) or StopLimit (4) | originalQty | 0 |
| Trigger | Immediately before converted order sweeps the book | New (0) | New (0) | Market (1) for Stop; Limit (2) for StopLimit | originalQty | 0 |

Both reports carry the **same** `OrderID`, `ClOrdID`, `Side`, and `Symbol` as the original submission. The trigger New report is enqueued to the session SPSC **before** the matching sweep begins, guaranteeing the client sees New before any fill reports for the triggered order.

The trigger New report is generated by `InstrumentProcessor` from the `StopEntry` fields and the `OrderContext` retrieved from `OrderContextStore` via `sessionId`. It is not generated by `ClobMatchingEngine` -- the engine sees only the converted synthetic `MatchingCommand` (market or limit) and produces fill events as normal.

FIX clients that see two `ExecType=New` reports for the same `ClOrdID` / `OrderID` should handle this as the standard stop trigger notification pattern. The `OrdType` field changing from Stop/StopLimit to Market/Limit is the indicator that the second report is the trigger notification.

**Note on FIX 4.4 protocol compliance:** FIX 4.4 sessions do not support ExecType=W (Triggered); that value was introduced in FIX 5.0. The `OrdType` field change from Stop/StopLimit to Market/Limit in the second `ExecType=New` report is the protocol-compliant trigger signal in FIX 4.4.

**Immediate-fill guarantee:** The `ExecType=New` trigger report is always emitted, even if the triggered order immediately fills completely (`leavesQty=0` after the first fill). There is no "skip New on immediate fill" path for triggered stops. Clients always receive the trigger New before any fill reports for the converted order.

### Collar Applicability

Triggered stop orders that convert to **market orders** are **exempt from the price-protection collar** at trigger time.

Rationale: the stop price is the owner's explicit protection level. Applying a collar above the stop price would produce unexpected cancellations. This matches CME and NYSE Arca behaviour. A stop buy at 100 with a collar-width of 50 bps should execute near 100, not be cancelled because the prevailing ask is 100.5.

Triggered **stop-limit** orders convert to limit orders. Limit orders are not subject to the collar regardless.

### SMP on Stop Re-entry

SMP applies to triggered stop orders **identically to any other aggressive order**. When a stop order is re-submitted as a synthetic `MatchingCommand`, the `account` field from the original `StopEntry` is carried into the command. The `ClobMatchingEngine` evaluates the configured SMP mode against candidate resting orders using this `account` value, per Rule R6 in `features/001`.

No SMP bypass or override applies at trigger time. If the SMP mode is `CANCEL_AGGRESSIVE`, the triggered order may be cancelled immediately upon re-entry if same-account resting orders exist on the opposite side. An `ExecType=Cancelled` report is produced and the order is terminal.

### Short Sale Price Test (SS-2) at Trigger Time

Triggered stop-sell-short orders bypass SS-2 (the SSR uptick rule) at trigger time. The SS-2 check was applied at original submission time. Re-applying SS-2 at trigger time (when the SSR status may differ from submission time) is out of scope for v1.

Accepted limitation: a stop-sell-short order placed before SSR activation may execute during SSR without the uptick check. Documented in `features/004` Risk 4.

### Cancel/Replace of a Resting Stop Order

`OrderCancelReplaceRequest` may modify the `StopPx`, `OrderQty`, or `Price` (for stop-limit) of a resting stop order:

The stop list follows the same `market.matching.cancel-replace-priority` mode as the CLOB book:

**`StopPx` changes (both modes):** Remove from current price bucket; insert into new price bucket; **`entryNanos` reset**. A stop-price change always resets priority -- this is universal convention (analogous to a limit-price change in the CLOB, which resets priority in both modes).

**Non-`StopPx` changes (`OrderQty`, `LimitPx` for stop-limit orders):**

| Mode | Behaviour |
|------|-----------|
| `PRESERVE_ON_DECREASE_ONLY` | Quantity decrease only (no `StopPx` change): `entryNanos` preserved, entry stays in same bucket. Any other modification (quantity increase, `LimitPx` change): `entryNanos` reset. |
| `RESET_ON_ANY_CHANGE` | Any modification resets `entryNanos`, even a quantity decrease. Entry stays in same bucket (unless `StopPx` also changed). |

This ensures operators get consistent priority-reset behaviour across the CLOB book and the stop list from a single config knob.

### Topology B/C: Stop State Machine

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
| Primary | `checkTriggers(highPx, lowPx)` identifies a triggered stop | `RESTING -> TRIGGERED_PENDING`; primary submits synthetic `MatchingCommand` to sequencer |
| Primary | Synthetic command's `seqNo` applied from sequencer log | `TRIGGERED_PENDING -> REMOVED` |
| Standby | `checkTriggers(highPx, lowPx)` identifies the same triggered stop | `RESTING -> TRIGGERED_PENDING`; standby does **not** submit a synthetic command |
| Standby | Primary's synthetic command arrives via the sequencer log | `TRIGGERED_PENDING -> REMOVED` (applied as normal log replay) |
| New primary (failover) | Lease acquired; `TRIGGERED_PENDING` stops found | Submit synthetic commands immediately before processing further log entries (F-13) |
| Any role | Synthetic command arrives but `OrderManager` rejects it (order already Working or later) | `TRIGGERED_PENDING -> REMOVED` -- idempotent; handles duplicate from crashed primary (F-14) |

The `StopEntry.state` field stores the current state. `StopList` exposes a `getTriggeredPendingCount()` counter for diagnostic metrics.

In **Topology A** (single process, no sequencer), the `TRIGGERED_PENDING` state is transient and immediately advances to `REMOVED` within the same `checkTriggers` call. The standby and failover paths are never reached.

- `StopList` is a field of `InstrumentProcessor`; no external references
- Pool is allocated at `InstrumentProcessor` startup from `market.matching.order-pool-size`
- `LongHashMap<StopEntry>` (`stopIndex`) provides O(1) cancel lookup; no allocation after warmup
- `SortedLongKeyMap` price-level buckets use the same empty-level cleanup as the CLOB order book: when an `ArrayDeque` is emptied, its entry is removed immediately
- The synthetic `MatchingCommand` for a triggered stop reuses the same `orderId`; command type changes to `MARKET` or `LIMIT` as appropriate
- In Topology A, the synthetic command is passed directly to `ClobMatchingEngine.submit()` on the matching thread -- no queue enqueue
- In Topology B/C, the synthetic command is submitted to the sequencer, advancing the stop to `TRIGGERED_PENDING` before submission

## Data Flow

```mermaid
sequenceDiagram
    participant ME as ClobMatchingEngine
    participant IP as InstrumentProcessor
    participant SL as StopList
    participant OM as OrderManager

    ME->>IP: fill event (highPx, lowPx)
    IP->>SL: checkTriggers(highPx, lowPx)
    SL->>SL: identify triggered stops (price-then-time order)
    loop Each triggered stop
        SL->>OM: emit ExecType=New (trigger report)
        SL->>ME: submit(synthetic MatchingCommand)
        ME-->>IP: fill events from triggered order
    end
```

## Market Phase Interactions

Stop order behavior is shaped by the market phase of the instrument. This section is the authoritative specification of the interaction between `StopList` / `InstrumentProcessor` and the phase lifecycle defined in [Feature 016](../016-market-phases-auctions/).

### Stop Order Acceptance by Phase

Stop orders (NOS and C/R) are only accepted in `CONTINUOUS` and `HALTED` phases for cancel-only. During all other phases they are rejected at the pre-trade layer (Rule I-2). Specifically:

| Phase | New stop accepted? | Resting stops retained? |
|-------|--------------------|------------------------|
| `CONTINUOUS` | Yes | Yes |
| `PRE_OPEN` | No | Yes |
| `OPENING_AUCTION` | No | Yes |
| `INTRADAY_AUCTION` (collection or uncrossing) | No | Yes |
| `PRE_CLOSE` | No | Yes |
| `CLOSING_AUCTION` | No | Yes |
| `POST_CLOSE` | No | Yes |
| `HALTED` | No (new orders rejected; cancels accepted) | Yes — explicitly retained |
| `SUSPENDED` | No | Yes |

Resting stop orders are never cancelled automatically by a phase transition. Participants wishing to withdraw stops during a halt or auction must issue explicit `OrderCancelRequest` messages.

### Auction Uncross Trigger (Opening, Closing, Intraday)

At each auction uncross, the auction price is treated as a fill price for stop trigger purposes. `InstrumentProcessor` calls `checkTriggers(auctionPx, auctionPx)` after processing all uncross fills (using the single auction price as both `highPx` and `lowPx`). The uncross-triggered stops are **not** submitted into the CLOB during the auction phase. They are processed in the following order:

1. Uncross fills are processed; fill events are emitted; `LastTradePriceCache` is updated to `auctionPx`.
2. `checkTriggers(auctionPx, auctionPx)` is called; triggered stops advance to `TRIGGERED_PENDING` (Topology B/C) or are queued for inline submission (Topology A).
3. The phase transition command (`OPENING_AUCTION → CONTINUOUS`, or equivalent) is processed by `InstrumentProcessor`; the instrument enters `CONTINUOUS`.
4. Synthetic `MatchingCommand` entries for the triggered stops are submitted into the CLOB in price-then-time order (same priority rules as continuous-trading triggers — see Priority Order section above). Cascade from these re-submissions runs normally under the `stop-cascade-depth-limit`.

This sequencing guarantees that no triggered stop executes against the CLOB while the instrument is still in an auction phase, and that the cascade depth counter starts fresh for the CONTINUOUS pass (it is not shared with the uncross processing).

### Halt/Suspend Resumption Without an Intervening Auction

When a halt or suspension is lifted and the instrument transitions directly back to `CONTINUOUS` (no opening auction), stops do **not** trigger on the halt price or the resumption price. Only the next qualifying fill after re-entry to `CONTINUOUS` triggers stops via the normal `checkTriggers(highPx, lowPx)` call.

**Operational implication:** If the market price moved significantly during a halt (e.g. to a level that crosses many resting stop prices), those stops will not trigger until an actual fill occurs at or past their trigger level. This is intentional — matching happens only on fills — but operators and participants should be aware of the asymmetry with the auction-uncross path (which does trigger on the auction price). Instruments subject to large gap-up/gap-down events should be configured with an intraday auction on resumption if stop trigger on the resumption price is required.

### TRIGGERED_PENDING Stops at Halt Time (Topology B/C)

If a halt command arrives while one or more stops are in `TRIGGERED_PENDING` state, the synthetic commands for those stops remain queued in the sequencer. `InstrumentProcessor` processes the halt command in sequencer-log order; when trading resumes, the pending synthetic commands are applied from the log before new order commands are processed. This is handled identically to the failover promotion path (Rule F-13) — the same duplicate-idempotency guarantee (Rule F-14) ensures correctness if any synthetic command was already applied before the halt.

### Cascade from Auction-Triggered Stops

Cascade from stops triggered at auction uncross follows the same `market.matching.stop-cascade-depth-limit` and deferral rules as continuous-trading cascades (see Cascade Handling section above). The cascade depth counter resets at the start of each `checkTriggers` invocation — the uncross pass and the first CONTINUOUS cascade pass are counted independently.

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Pool exhaustion at runtime | Log ERROR, reject incoming stop submission | Safety guard; pre-trade Rule R-2 should prevent this; treated as configuration bug |
| Cascade depth limit reached | Defer remaining stops to `RESTING`; log WARNING with instrument ID, depth, and deferred count | Prevents unbounded matching thread hold time; deferred stops trigger naturally on next qualifying fill |
| Trigger-time notional cap exceeded (`stop-trigger-max-notional` enabled) | `ExecType=Cancelled`, `OrdRejReason=3`; counter incremented; stop advanced to REMOVED | Matching-layer guard against runaway notional from stop-markets in thin books; see Trigger-Time Notional Guard section |
| SMP cancels triggered stop on re-entry | `ExecType=Cancelled` produced; order is terminal | Consistent with SMP behaviour for any aggressive order |
| Duplicate synthetic command (Topology B/C) | `OrderManager` rejects; stop advanced to `REMOVED` | Idempotent handling; order already in Working or later state |

## Open Questions

None
