# Feature 023 — Iceberg / Hidden Orders: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for the in-scope statement.
> See [../001-clob-matching-engine/requirements.md](../001-clob-matching-engine/requirements.md) for the base matching engine rules that iceberg orders extend.

---

## Rules

### Rule ICE-1 — Iceberg Order Structure

An iceberg order has three quantity fields: `totalQty` (the full order size), `displayQty` (the size of each displayed clip), and `hiddenQty` (the remaining undisplayed reserve). Invariant: `totalQty = displayedRemaining + hiddenQty + cumQty` (ICE-01).

`displayQty` is specified by the client on `NewOrderSingle` via FIX tag 1138 (`DisplayQty`) or tag 210 (`MaxFloor`). If neither is present, the order is a regular (non-iceberg) order (ICE-02).

Iceberg is a modifier on **limit** and **stop-limit** orders only. Market orders, IOC, and FOK orders cannot be iceberg. The session layer rejects such combinations with `OrdRejReason=0, Text="Iceberg not supported for this order type"` (ICE-03).

For stop-limit iceberg orders, the iceberg behavior activates only after the stop is triggered and the order converts to a resting limit order. While on the stop list, the full `totalQty` is stored but no display/hidden split applies (ICE-04).

### Rule ICE-2 — Minimum Display Quantity

Each instrument has a configurable `min-display-qty` (positive integer, default: 1). If `displayQty < min-display-qty`, the session layer rejects the order with `OrdRejReason=3, Text="Display quantity below minimum"` (ICE-05).

`displayQty` must be <= `totalQty`. If `displayQty > totalQty`, the session layer treats it as a regular (non-iceberg) order (the entire quantity is displayed) (ICE-06).

Configuration: `market.instruments[*].min-display-qty` (per-instrument); `market.matching.min-display-qty` (global fallback, default 1) (ICE-07).

### Rule ICE-3 — Matching and Refill

Only the displayed clip participates in matching. The hidden reserve is not visible to incoming orders and does not compete for price-time priority (ICE-08).

When an incoming order partially fills the displayed clip, the clip's quantity is reduced in place. No refill occurs until the displayed quantity reaches zero (ICE-09).

When the displayed clip is fully consumed (displayed quantity reaches zero), a **refill** occurs: a new clip of `min(displayQty, hiddenQty)` is placed at the **back of the queue** at the same price level with a new entry timestamp. `hiddenQty` is decremented accordingly (ICE-10).

If `hiddenQty` is zero when a refill would occur, no refill happens. The order is either fully filled or the remaining displayed clip was the final stub (ICE-11).

The refill is an atomic operation within the same `submit()` call. An incoming order that sweeps through the displayed clip immediately sees the refilled clip as the next candidate at that price level (if it still has leavesQty and the price still crosses) (ICE-12).

The final clip (stub) may be smaller than `displayQty` if `hiddenQty < displayQty` at refill time. This is expected and does not violate `min-display-qty` (the minimum applies only at order submission, not at refill) (ICE-13).

### Rule ICE-4 — Display Priority Rule (Configurable)

The display priority rule determines whether hidden quantity is treated differently from displayed quantity during matching. Configured by `market.matching.iceberg-priority` (ICE-14).

**`SAME_PRIORITY`** (default): the displayed clip competes on equal terms with regular orders at the same price level. Hidden quantity is simply invisible but the displayed clip has the same priority class as any other resting order at that price (ICE-15).

**`DISPLAY_FIRST`**: at each price level, all displayed orders (including iceberg clips) are matched before any hidden quantity. Hidden quantity only becomes available for matching after all displayed orders at that price are exhausted. This incentivizes displayed liquidity (ICE-16).

In `DISPLAY_FIRST` mode, the hidden reserve of an iceberg is conceptually in a secondary queue at the same price. It is only eligible for matching when the primary (displayed) queue at that price is empty (ICE-17).

### Rule ICE-5 — Cancel/Replace Behavior

A **price change** on a cancel/replace of an iceberg order resets the entire order: the displayed clip is removed and re-inserted at the new price level's tail with a new timestamp. `hiddenQty` is recalculated from the new `totalQty - displayQty` (ICE-18).

A **display quantity change** (price and total qty unchanged) is governed by `market.matching.iceberg-display-change-priority`. Values: `RESET` (default) — clip removed and re-inserted at tail of price level with new timestamp; `PRESERVE` — clip quantity updated in place, queue position preserved (ICE-19).

A **hidden quantity change** (price and display qty unchanged, only total qty changes affecting the reserve) is governed by `market.matching.iceberg-hidden-change-priority`. Values: `RESET` (default) — clip removed and re-inserted at tail; `PRESERVE` — hidden qty updated, displayed clip's queue position preserved (ICE-20).

On cancel/replace, the new `totalQty` must be >= `cumQty + displayQty` (enough room for at least the current displayed clip). If violated, the cancel/replace is rejected with `CxlRejReason=0, Text="New quantity too small for displayed clip"` (ICE-21).

On cancel/replace, the new `displayQty` is validated against `min-display-qty` (ICE-05) (ICE-22).

### Rule ICE-6 — Market Data

`BookChanged` events report **displayed quantity only** per price level. Hidden reserve quantities are excluded from the aggregate (ICE-23).

When a refill occurs, a new `BookChanged` event is emitted (the book has changed — a new clip appeared at the price level) (ICE-24).

The order count per price level (if `ORDER_COUNT` field group is enabled in Feature 006) counts each iceberg's displayed clip as one order. The hidden reserve is not counted separately (ICE-25). **ORDER_COUNT correctness across refills:** the `BookChanged` event for a refill is emitted after the refill completes atomically (clip removed and new clip inserted within the same `submit()` call). The ORDER_COUNT field in that `BookChanged` therefore reflects the new clip as one order — the mid-refill transient state (zero orders at the level between clip removal and new clip insertion) is never observable by subscribers.

### Rule ICE-7 — Execution Reports

`ExecutionReport` for an iceberg order's fill events reports `CumQty` and `LeavesQty` based on the **total** order quantity (not just the displayed portion). The client sees progress against their full order (ICE-26).

`ExecutionReport` for `ExecType=New` (order accepted) reports `OrderQty` as the total quantity. `LeavesQty` equals `totalQty` (ICE-27).

Refill events do not generate separate `ExecutionReport` messages. The client only sees fill reports and status changes. Refill is an internal book operation (ICE-28).

### Rule ICE-8 — FIX Protocol

Inbound: `NewOrderSingle` carries `MaxFloor` (tag 210) or `DisplayQty` (tag 1138) to specify the display quantity. If both are present, tag 1138 takes precedence (ICE-29).

Outbound: `ExecutionReport` includes `MaxFloor` (tag 210) echoing the display quantity for iceberg orders. Omitted for regular orders (ICE-30).

### Rule ICE-9 — MatchingCommand Extension

`MatchingCommand` is extended with a `displayQty` field (signed 64-bit integer, 8 bytes). `0` means non-iceberg (regular order); `> 0` means iceberg with that display size (ICE-31).

The `MatchingCommand` size increased from 48 bytes (pre-Feature 023) to 56 bytes (Feature 023), then to 64 bytes (Feature 024), then to 144 bytes (Feature 028); current canonical size is 144 bytes — see `api-contracts.md` (ICE-32).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-ICE-01 | Limit order with `displayQty=10, totalQty=100` rests with 10 visible; `BookChanged` shows 10 at that price level | Unit |
| AC-ICE-02 | Incoming order fills the displayed clip (10); a refill of 10 appears at the tail of the price level; hidden qty decreases by 10 | Unit |
| AC-ICE-03 | Refilled clip has a new timestamp and loses time priority relative to orders that were already at that price level | Unit |
| AC-ICE-04 | Large aggressive order sweeps through displayed clip and multiple refills in one `submit()` call; correct fill events produced for each | Unit |
| AC-ICE-05 | Final stub: `hiddenQty=5, displayQty=10` → refill produces a clip of 5; no `min-display-qty` violation | Unit |
| AC-ICE-06 | Iceberg fully filled: all clips consumed, `LeavesQty=0, CumQty=totalQty` | Unit |
| AC-ICE-07 | `ExecutionReport` reports `LeavesQty` and `CumQty` based on total order quantity, not just displayed portion | Unit |
| AC-ICE-08 | Refill does not produce a separate `ExecutionReport`; client sees only fill reports | Unit |
| AC-ICE-09 | Market order with `displayQty` set → rejected with `OrdRejReason=0` | Unit |
| AC-ICE-10 | IOC order with `displayQty` set → rejected | Unit |
| AC-ICE-11 | FOK order with `displayQty` set → rejected | Unit |
| AC-ICE-12 | `displayQty < min-display-qty` → rejected with `OrdRejReason=3` | Unit |
| AC-ICE-13 | `displayQty > totalQty` → treated as regular order (no iceberg behavior) | Unit |
| AC-ICE-14 | `SAME_PRIORITY` mode: iceberg clip competes equally with regular orders at the same price | Unit |
| AC-ICE-15 | `DISPLAY_FIRST` mode: regular order at same price and later timestamp fills before iceberg's hidden reserve | Unit |
| AC-ICE-16 | `DISPLAY_FIRST` mode: iceberg's displayed clip fills before any hidden reserve at same price | Unit |
| AC-ICE-17 | Cancel/replace price change: entire iceberg resets at new price level tail | Unit |
| AC-ICE-18 | Cancel/replace display qty change (`RESET` mode): clip reset to tail of price level | Unit |
| AC-ICE-19 | Cancel/replace display qty change (`PRESERVE` mode): clip updated in place, queue position preserved | Unit |
| AC-ICE-20 | Cancel/replace hidden qty change (`RESET` mode): clip reset to tail | Unit |
| AC-ICE-21 | Cancel/replace hidden qty change (`PRESERVE` mode): hidden qty updated, clip position preserved | Unit |
| AC-ICE-22 | Cancel/replace new `totalQty < cumQty + displayQty` → rejected | Unit |
| AC-ICE-23 | `BookChanged` reports only displayed quantity in aggregate; hidden qty excluded | Unit |
| AC-ICE-24 | Stop-limit iceberg: stop triggers, order converts to limit with iceberg; first clip placed at price level | Unit |
| AC-ICE-25 | `ExecutionReport` for iceberg includes `MaxFloor` (tag 210) | Unit |
| AC-ICE-26 | `CancelAll` cancels entire iceberg (displayed + hidden) | Unit |
| AC-ICE-27 | No crossed book after any sequence of iceberg submits, refills, cancels, and cancel/replaces | Property-based / fuzz |
| AC-ICE-28 | `SAME_PRIORITY` mode end-to-end: an aggressor that fully consumes the displayed iceberg entry triggers a refill from the hidden reserve via `ClobMatchingEngine.sweepOppositeBook`; the refilled clip's `quantity = min(displayQty, hiddenQty)` and `hiddenQty` is decremented accordingly | Unit + System[^ice-28] |
| AC-ICE-29 | Final stub: when `hiddenQty < displayQty` at refill time, the refilled clip is sized to the remaining `hiddenQty` (no `min-display-qty` violation) | Unit + System[^ice-29] |
| AC-ICE-30 | Iceberg submitted into a crossing book partial-fills against the resting opposite side and the residual rests as an iceberg with `LeavesQty = totalQty - swept` reported to the iceberg client | System[^ice-30] |

[^ice-28]: Verified by `IcebergPriorityModeSamePriorityTest.icebergEntryFullyConsumed_engineRefillsFromHidden` (matching unit) and `IcebergOrderSystemTest.icebergRefill_samePriority_multiClipSweep` (system).
[^ice-29]: Verified by `IcebergFinalClipTest.refillClipSize_isMinOfDisplayAndHidden_when_hiddenLessThanDisplay` (matching unit) and `IcebergOrderSystemTest.icebergFinalClip_smallerThanDisplay` (system).
[^ice-30]: Verified by `IcebergOrderSystemTest.icebergCrossingOnEntry_partialFillsResidualRestsAsIceberg`.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.iceberg-priority` | `SAME_PRIORITY`, `DISPLAY_FIRST` | `SAME_PRIORITY` | Display priority rule for matching |
| `market.matching.iceberg-display-change-priority` | `RESET`, `PRESERVE` | `RESET` | Priority behavior on cancel/replace that changes display qty |
| `market.matching.iceberg-hidden-change-priority` | `RESET`, `PRESERVE` | `RESET` | Priority behavior on cancel/replace that changes hidden qty (total qty change) |
| `market.matching.min-display-qty` | integer >= 1 | `1` | Global minimum display quantity |
| `market.instruments[*].min-display-qty` | integer >= 1 | (global fallback) | Per-instrument minimum display quantity |

## Edge Cases

- `displayQty == totalQty`: Not an iceberg; treated as a regular limit order (ICE-06).
- `displayQty > totalQty`: Not an iceberg; treated as a regular limit order (ICE-06).
- `displayQty == 0`: Not an iceberg; treated as a regular limit order (no hidden portion).
- Incoming order sweeps displayed clip and refill in one `submit()`: Refill occurs atomically mid-sweep; new clip is immediately eligible for matching if price still crosses (ICE-12).
- Multiple refills in a single `submit()` call: Possible if an aggressive order is large enough to consume the displayed clip, trigger a refill, consume the refilled clip, trigger another refill, etc. Each refill places the new clip at the tail of the price level.
- Final stub smaller than `min-display-qty`: Allowed; `min-display-qty` is enforced only at submission (ICE-13).
- Iceberg order fully filled (displayed + hidden all consumed): Standard fill handling; order reaches terminal state; `LeavesQty=0`.
- Iceberg market order: Rejected at session layer (ICE-03).
- Iceberg IOC order: Rejected at session layer (ICE-03).
- Iceberg FOK order: Rejected at session layer (ICE-03).
- Stop-limit iceberg: stop triggers: Order converts to resting limit with iceberg behavior; first clip placed at the price level; hidden reserve held separately (ICE-04).
- Cancel/replace reduces total qty below current `cumQty + displayQty`: Rejected (ICE-21).
- Cancel/replace changes display qty below `min-display-qty`: Rejected (ICE-22).
- Cancel-on-disconnect for session with iceberg orders: `CancelAll` cancels the entire iceberg (displayed + hidden); standard handling.
- `BookChanged` with iceberg at best price: Aggregate quantity includes only displayed clip; hidden reserve invisible (ICE-23).
- `DISPLAY_FIRST` mode: only iceberg hidden qty remains at a price level, no displayed orders: Hidden qty becomes eligible for matching; it is the only liquidity at that price.
- Self-match prevention on iceberg refill: SMP is checked per candidate resting order; if the refilled clip is from the same account as the aggressor, SMP applies normally.
- Iceberg in auction (Feature 016): During auction collection, iceberg's total quantity participates in the indicative uncrossing calculation; during continuous trading, only displayed clip participates in matching.
- FOK order sweeping against a resting iceberg: A FOK dry-run counts only the iceberg's currently displayed clip. The hidden reserve does not contribute to the FOK fillability check. A FOK order whose required quantity exceeds the total visible book liquidity (even if iceberg hidden reserves would cover it through sequential refills) will be rejected by the dry-run. This is an accepted trade-off between dry-run simplicity and allocation-free compliance. See Feature 003 Rule FOK-6 and AC-FOK-16.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching](../001-clob-matching-engine/requirements.md) | Core matching sweep modified for mid-sweep refill |
| [002 — Order Lifecycle](../002-order-lifecycle/requirements.md) | OrderState extended with displayQty, hiddenQty, isIceberg |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | New validation: displayQty < min-display-qty rejection; iceberg rejected for Market/IOC/FOK |
| [005 — FIX Session](../005-fix-session/requirements.md) | FIXTranslator extracts tag 210/1138; ExecutionReportBuilder echoes tag 210 |
| [006 — Market Data](../006-market-data/requirements.md) | BookChanged aggregation uses displayed quantity only. The market data layer must publish `displayQty` (the visible clip) per price level rather than total order quantity for iceberg orders; hidden reserve is not included in depth snapshots (Rule ICE-23). |
| [007 — Stop Order Trigger](../007-stop-order-trigger/requirements.md) | Stop-limit iceberg: on trigger, first clip placed on book |
| [009 — Persistence/Recovery](../009-persistence/requirements.md) | OrderState snapshot must include displayQty and hiddenQty |
| [016 — Market Phases/Auctions](../016-market-phases-auctions/requirements.md) | During auction collection, iceberg total qty participates in indicative uncrossing |
| [024 — Minimum Quantity](../024-minimum-quantity-orders/requirements.md) | MinQty and iceberg are independent modifiers; both can be active on the same order |
