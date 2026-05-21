# Feature 023 — Iceberg / Hidden Orders: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §2 for the in-scope statement.
> See [../001-clob-matching-engine/requirements.md](../001-clob-matching-engine/requirements.md) for the base matching engine rules that iceberg orders extend.

---

## Overview

Iceberg orders (also called reserve orders) display only a portion of their total quantity in the order book. When the displayed portion (the "clip") is fully consumed by fills, a new clip is automatically refilled from the hidden reserve and placed at the back of the price-level queue. This allows participants to execute large orders without revealing their full size to the market.

---

## Requirements

### Iceberg Order Structure

| ID | Requirement |
|----|-------------|
| ICE-01 | An iceberg order has three quantity fields: `totalQty` (the full order size), `displayQty` (the size of each displayed clip), and `hiddenQty` (the remaining undisplayed reserve); invariant: `totalQty = displayedRemaining + hiddenQty + cumQty` |
| ICE-02 | `displayQty` is specified by the client on `NewOrderSingle` via FIX tag 1138 (`DisplayQty`) or tag 210 (`MaxFloor`); if neither is present, the order is a regular (non-iceberg) order |
| ICE-03 | Iceberg is a modifier on **limit** and **stop-limit** orders only; market orders, IOC, and FOK orders cannot be iceberg; the session layer rejects such combinations with `OrdRejReason=0, Text="Iceberg not supported for this order type"` |
| ICE-04 | For stop-limit iceberg orders, the iceberg behavior activates only after the stop is triggered and the order converts to a resting limit order; while on the stop list, the full `totalQty` is stored but no display/hidden split applies |

### Minimum Display Quantity

| ID | Requirement |
|----|-------------|
| ICE-05 | Each instrument has a configurable `min-display-qty` (positive integer, default: 1); if `displayQty < min-display-qty`, the session layer rejects the order with `OrdRejReason=3, Text="Display quantity below minimum"` |
| ICE-06 | `displayQty` must be ≤ `totalQty`; if `displayQty > totalQty`, the session layer treats it as a regular (non-iceberg) order (the entire quantity is displayed) |
| ICE-07 | Configuration: `market.instruments[*].min-display-qty` (per-instrument); `market.matching.min-display-qty` (global fallback, default 1) |

### Matching and Refill

| ID | Requirement |
|----|-------------|
| ICE-08 | Only the displayed clip participates in matching; the hidden reserve is not visible to incoming orders and does not compete for price-time priority |
| ICE-09 | When an incoming order partially fills the displayed clip, the clip's quantity is reduced in place; no refill occurs until the displayed quantity reaches zero |
| ICE-10 | When the displayed clip is fully consumed (displayed quantity reaches zero), a **refill** occurs: a new clip of `min(displayQty, hiddenQty)` is placed at the **back of the queue** at the same price level with a new entry timestamp; `hiddenQty` is decremented accordingly |
| ICE-11 | If `hiddenQty` is zero when a refill would occur, no refill happens; the order is either fully filled or the remaining displayed clip was the final stub |
| ICE-12 | The refill is an atomic operation within the same `submit()` call; an incoming order that sweeps through the displayed clip immediately sees the refilled clip as the next candidate at that price level (if it still has leavesQty and the price still crosses) |
| ICE-13 | The final clip (stub) may be smaller than `displayQty` if `hiddenQty < displayQty` at refill time; this is expected and does not violate `min-display-qty` (the minimum applies only at order submission, not at refill) |

### Display Priority Rule (Configurable)

| ID | Requirement |
|----|-------------|
| ICE-14 | The display priority rule determines whether hidden quantity is treated differently from displayed quantity during matching; configured by `market.matching.iceberg-priority` |
| ICE-15 | **`SAME_PRIORITY`** (default): the displayed clip competes on equal terms with regular orders at the same price level; hidden quantity is simply invisible but the displayed clip has the same priority class as any other resting order at that price |
| ICE-16 | **`DISPLAY_FIRST`**: at each price level, all displayed orders (including iceberg clips) are matched before any hidden quantity; hidden quantity only becomes available for matching after all displayed orders at that price are exhausted; this incentivizes displayed liquidity |
| ICE-17 | In `DISPLAY_FIRST` mode, the hidden reserve of an iceberg is conceptually in a secondary queue at the same price; it is only eligible for matching when the primary (displayed) queue at that price is empty |

### Cancel/Replace Behavior

| ID | Requirement |
|----|-------------|
| ICE-18 | A **price change** on a cancel/replace of an iceberg order resets the entire order: the displayed clip is removed and re-inserted at the new price level's tail with a new timestamp; `hiddenQty` is recalculated from the new `totalQty - displayQty` |
| ICE-19 | A **display quantity change** (price and total qty unchanged) is governed by `market.matching.iceberg-display-change-priority`; values: `RESET` (default) — clip removed and re-inserted at tail of price level with new timestamp; `PRESERVE` — clip quantity updated in place, queue position preserved |
| ICE-20 | A **hidden quantity change** (price and display qty unchanged, only total qty changes affecting the reserve) is governed by `market.matching.iceberg-hidden-change-priority`; values: `RESET` (default) — clip removed and re-inserted at tail; `PRESERVE` — hidden qty updated, displayed clip's queue position preserved |
| ICE-21 | On cancel/replace, the new `totalQty` must be ≥ `cumQty + displayQty` (enough room for at least the current displayed clip); if violated, the cancel/replace is rejected with `CxlRejReason=0, Text="New quantity too small for displayed clip"` |
| ICE-22 | On cancel/replace, the new `displayQty` is validated against `min-display-qty` (ICE-05) |

### Market Data

| ID | Requirement |
|----|-------------|
| ICE-23 | `BookChanged` events report **displayed quantity only** per price level; hidden reserve quantities are excluded from the aggregate |
| ICE-24 | When a refill occurs, a new `BookChanged` event is emitted (the book has changed — a new clip appeared at the price level) |
| ICE-25 | The order count per price level (if `ORDER_COUNT` field group is enabled in Feature 006) counts each iceberg's displayed clip as one order; the hidden reserve is not counted separately |

### Execution Reports

| ID | Requirement |
|----|-------------|
| ICE-26 | `ExecutionReport` for an iceberg order's fill events reports `CumQty` and `LeavesQty` based on the **total** order quantity (not just the displayed portion); the client sees progress against their full order |
| ICE-27 | `ExecutionReport` for `ExecType=New` (order accepted) reports `OrderQty` as the total quantity; `LeavesQty` equals `totalQty` |
| ICE-28 | Refill events do not generate separate `ExecutionReport` messages; the client only sees fill reports and status changes; refill is an internal book operation |

### FIX Protocol

| ID | Requirement |
|----|-------------|
| ICE-29 | Inbound: `NewOrderSingle` carries `MaxFloor` (tag 210) or `DisplayQty` (tag 1138) to specify the display quantity; if both are present, tag 1138 takes precedence |
| ICE-30 | Outbound: `ExecutionReport` includes `MaxFloor` (tag 210) echoing the display quantity for iceberg orders; omitted for regular orders |

### MatchingCommand Extension

| ID | Requirement |
|----|-------------|
| ICE-31 | `MatchingCommand` is extended with a `displayQty` field (signed 64-bit integer, 8 bytes); `0` means non-iceberg (regular order); `> 0` means iceberg with that display size |
| ICE-32 | The `MatchingCommand` size increases from 48 bytes to 56 bytes to accommodate the `displayQty` field |

---

## Configuration

| Config key | Type | Default | Description |
|------------|------|---------|-------------|
| `market.matching.iceberg-priority` | enum | `SAME_PRIORITY` | `SAME_PRIORITY` or `DISPLAY_FIRST` |
| `market.matching.iceberg-display-change-priority` | enum | `RESET` | `RESET` or `PRESERVE` — priority behavior on cancel/replace that changes display qty |
| `market.matching.iceberg-hidden-change-priority` | enum | `RESET` | `RESET` or `PRESERVE` — priority behavior on cancel/replace that changes hidden qty (total qty change) |
| `market.matching.min-display-qty` | integer | 1 | Global minimum display quantity; per-instrument override available |
| `market.instruments[*].min-display-qty` | integer | (global fallback) | Per-instrument minimum display quantity |

---

## Edge Cases

| Case | Resolution |
|------|------------|
| `displayQty == totalQty` | Not an iceberg; treated as a regular limit order (ICE-06) |
| `displayQty > totalQty` | Not an iceberg; treated as a regular limit order (ICE-06) |
| `displayQty == 0` | Not an iceberg; treated as a regular limit order (no hidden portion) |
| Incoming order sweeps displayed clip and refill in one `submit()` | Refill occurs atomically mid-sweep; new clip is immediately eligible for matching if price still crosses (ICE-12) |
| Multiple refills in a single `submit()` call | Possible: if an aggressive order is large enough to consume the displayed clip, trigger a refill, consume the refilled clip, trigger another refill, etc. Each refill places the new clip at the tail of the price level |
| Final stub smaller than `min-display-qty` | Allowed; `min-display-qty` is enforced only at submission (ICE-13) |
| Iceberg order fully filled (displayed + hidden all consumed) | Standard fill handling; order reaches terminal state; `LeavesQty=0` |
| Iceberg market order | Rejected at session layer (ICE-03) |
| Iceberg IOC order | Rejected at session layer (ICE-03) |
| Iceberg FOK order | Rejected at session layer (ICE-03) |
| Stop-limit iceberg: stop triggers | Order converts to resting limit with iceberg behavior; first clip placed at the price level; hidden reserve held separately (ICE-04) |
| Cancel/replace reduces total qty below current `cumQty + displayQty` | Rejected (ICE-21) |
| Cancel/replace changes display qty below `min-display-qty` | Rejected (ICE-22) |
| Cancel-on-disconnect for session with iceberg orders | `CancelAll` cancels the entire iceberg (displayed + hidden); standard handling |
| `BookChanged` with iceberg at best price | Aggregate quantity includes only displayed clip; hidden reserve invisible (ICE-23) |
| `DISPLAY_FIRST` mode: only iceberg hidden qty remains at a price level, no displayed orders | Hidden qty becomes eligible for matching; it is the only liquidity at that price |
| Self-match prevention on iceberg refill | SMP is checked per candidate resting order; if the refilled clip is from the same account as the aggressor, SMP applies normally |
| Iceberg in auction (Feature 016) | During auction collection, iceberg's total quantity participates in the indicative uncrossing calculation; during continuous trading, only displayed clip participates in matching |

---

## Acceptance Criteria

| ID | Description | Type |
|----|-------------|------|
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
