# Feature 001 — CLOB Matching Engine: Requirements

> See [design.md](design.md) for summary, scope, and derivation notes.
> See [../../system/constitution.md](../../system/constitution.md) §6 for related system-level success criteria: #3, #5, #6, #8, #10.

---

## Rules

### Rule 1 — Data Structure

The engine maintains two sorted structures per instrument:

- **Bids:** sorted by price descending; within each price level, orders are in FIFO order (earliest entry first)
- **Asks:** sorted by price ascending; within each price level, orders are in FIFO order

Each order entry holds: order identity, price (fixed-point), quantity, and entry timestamp (monotonic; set when the order enters the book, not when it was received by the session layer).

When a price level's queue becomes empty, its entry is removed. No empty-level tombstones.

### Rule 2 — Price-Time Priority

1. The best price on a side is matched first: highest bid, lowest ask.
2. At equal prices, orders are matched in the order they entered the book (FIFO — earliest timestamp first).
3. The "time" component is set when the order enters the book, not when the original order was received by the session layer.
4. Re-entry after a cancel/replace may reset the timestamp depending on the configured cancel/replace priority mode (see Rule 5).

### Rule 3 — Fill Price

The fill price is always the **resting order's limit price**, regardless of the incoming order's price.

Examples:
- Resting ask at 100.50, incoming buy (market or limit ≤ 100.50) → fills at **100.50**
- Resting bid at 99.75, incoming sell limit at 99.00 → fills at **99.75**
- Resting bid at 99.75, incoming sell market → fills at **99.75**

### Rule 4 — Multi-Level Sweep

A single `submit()` call attempts to fill the incoming order against **all** available price levels, not just the best level. The engine continues matching until one of the following is true:

- The incoming order's `leavesQty` reaches zero (fully filled)
- The book on the opposite side is exhausted
- The incoming order's price (for limit orders) no longer crosses the best resting price

Each resting order is consumed in price-time priority order until its quantity is exhausted or the incoming order is satisfied. If a resting order is partially consumed, its remaining quantity stays in the book at its original position.

### Rule 5 — Cancel/Replace Time Priority (Configurable)

Configured by `market.matching.cancel-replace-priority`.

**`RESET_ON_ANY_CHANGE`** (default):
- Any modification — price change, quantity increase, or quantity decrease — removes the order from its current queue position and re-inserts it at the tail of its (possibly new) price level with a new entry timestamp.
- Time priority is fully reset; the order competes as if newly submitted.

**`PRESERVE_ON_DECREASE_ONLY`** (CME, NYSE convention):
- **Quantity decrease only** (no price change, no quantity increase): the order's quantity is updated in-place; its queue position and entry timestamp are preserved.
- **Any other modification** (price change or quantity increase): the order is removed and re-inserted at the tail of its (possibly new) price level with a new timestamp.

### Rule 6 — Self-Match Prevention (Configurable)

Configured by `market.matching.self-match-prevention`.

Self-match detection key is configured by `market.matching.self-match-prevention-key`:

| Key mode | Detection field | Use case |
|----------|----------------|----------|
| `ACCOUNT` (default) | `account` | Standard SMP — prevents self-matching within a single account |
| `FIRM` | `firmId` | Firm-level SMP — prevents cross-account wash trades within the same firm, matching the granularity of pre-trade WT-1 |

Two orders are a potential self-match when the incoming order's detection-key field equals the resting order's detection-key field.

Detection happens per candidate resting order, immediately before a fill would be produced.

| Mode | Behaviour on detected self-match |
|------|----------------------------------|
| `NONE` (default) | No detection; orders from the same account may match |
| `CANCEL_AGGRESSIVE` | The incoming order is cancelled; matching stops for this `submit()` call; resting order is untouched |
| `CANCEL_RESTING` | The resting order is cancelled; the incoming order advances to the next eligible resting order |
| `CANCEL_BOTH` | Both orders cancelled; matching stops for this `submit()` call |

### Rule 7 — Fill Event Granularity

**One fill event is produced per resting order consumed**, not per price level. A sweep consuming three resting orders produces three fill events.

Each fill event carries:
- Identity of the resting order
- Fill price (resting order's price)
- Fill quantity (quantity matched in this event)
- Resting order's leaves quantity after this fill
- Resting order's cumulative quantity

A separate fill event is also produced for the aggressive order for each fill, with the same price and quantity and the aggressive order's updated leaves/cumulative quantities.

### Rule 8 — Market Order: No-Liquidity Behaviour (Configurable)

Configured by `market.matching.market-order-no-liquidity`.

Applies when a market order arrives and the opposite side is empty at entry, or becomes empty mid-sweep.

| Mode | Behaviour |
|------|-----------|
| `CANCEL` (default) | The unfilled remainder is immediately cancelled |
| `HOLD` | The unfilled remainder rests in the book as an unpriced market order; fills at the next arriving opposite-side resting order's price (i.e. the resting order's limit price determines the fill price). When `COLLAR` mode is also active, the collar reference is re-evaluated at match time using the current reference price, not the original submission-time reference |
| `REJECT_IF_EMPTY` | If the opposite book is **completely empty at submission**, the order is rejected before entry; if the book empties during a partial sweep, the remainder is cancelled (same as `CANCEL`) |

### Rule 9 — Market Order: Price Protection Collar (Configurable)

Configured by `market.matching.market-order-price-protection`.

| Mode | Behaviour |
|------|-----------|
| `NONE` (default) | Market orders fill at any price the book offers |
| `COLLAR` | A protection band is applied; if a fill would occur outside the band, that fill is refused and the remainder is cancelled |

When `COLLAR` is active:

| Property | Values | Default |
|----------|--------|---------|
| `market.matching.market-order-collar.reference` | `LAST_TRADE` \| `BEST_OPPOSITE` | `LAST_TRADE` |
| `market.matching.market-order-collar.width-bps` | integer basis points ≥ 1 (e.g. `200` = ±2%) | required |

A `width-bps` value of `0` is not permitted — it would restrict fills to exactly the reference price, making the market order functionally equivalent to a limit order and defeating its purpose. The process fails to start if `width-bps < 1` when `COLLAR` mode is active.

Collar reference fallback chain:

1. `LAST_TRADE` — most recent fill price for this instrument known to the matching layer (including prices loaded from `ReferencePriceStore` at startup via the session layer's event-log catch-up)
2. `BEST_OPPOSITE` — best opposing price currently in the book
3. **REJECT** — if neither reference is available, the market order is rejected with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=0, Text="No reference price for collar"`

In practice, the session layer's pre-trade checks reject market orders with no reference price before they reach the matching layer (see Feature 004, Rules P-3 and N-1). The matching-layer REJECT is defense-in-depth. See [ADR 012](../../system/decisions/012-reference-price-persistence.md).

The collar is evaluated per fill, not per order.

### Rule 10 — Crossed-Book Invariant

After every `submit()` call completes, the engine verifies that the book is not crossed: `bestBidPrice < bestAskPrice` (or either side is empty). If violated, `submit()` throws immediately.

This is a fail-fast guard for implementation bugs; it must never trigger in correct operation.

### Rule 11 — OrderState Pool Management

`OrderManager` maintains a pre-allocated pool of `OrderState` objects sized to cover the maximum number of concurrently resting orders. Pool entries are claimed on order submission and returned on fill, cancel, or expiry — no heap allocation occurs on the matching thread during normal operation.

**Pool size** is configured by `market.matching.order-state-pool-size` (default: equal to `market.pre-trade.max-resting-orders`; falls back to 10,000 if `max-resting-orders` is not configured). At startup, `InstrumentProcessor` validates that `pool-size ≥ max-resting-orders`; the process fails to start if this constraint is violated.

**Pool exhaustion behaviour** is configured by `market.matching.pool-exhaustion-policy`:

| Policy | Behaviour |
|--------|-----------|
| `REJECT` (default) | Reject the incoming order with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=0, Text="Order pool exhausted"`; the matching thread continues processing subsequent commands normally |
| `THROW` | Throw `PoolExhaustedException`; `InstrumentProcessor` logs the error at `FATAL` level and propagates; the instrument halts until operator intervention |

`REJECT` is the recommended default: it keeps the matching thread running and gives the session layer (and client) a clean rejection rather than a silent crash. `THROW` is appropriate when the operator must be forced to intervene immediately (e.g. regulatory environments where silent rejection is not acceptable).

---

## Edge Cases

| Case | Applicable Rule | Resolution |
|------|----------------|------------|
| Incoming limit order price equals best resting price on the **same** side | R2 | No match; order rests at that level |
| Incoming limit order is marketable but sits between two resting price levels | R4 | Fills at best available resting price(s); residual rests at the limit price |
| Multi-level sweep exhausts entire book | R4, R8 | Limit: remainder rests. Market: per no-liquidity config |
| SMP detected at multiple levels (CANCEL_RESTING mode) | R6 | After cancelling the resting order, engine continues to next eligible resting order; SMP re-evaluated at each candidate |
| Cancel/replace changes price into immediately marketable territory | R5 | The original order is removed from the book. The modified order is re-inserted at the tail of its new price level with a new entry timestamp. The engine then checks whether the new price crosses the opposite best — if it does, the order sweeps as an aggressive order from its new resting position. If the order partially fills during this sweep, the residual remains resting at the new price level. If the order fully fills, no residual rests. This is equivalent to a cancel followed by a new order submission at the modified price/quantity |
| HOLD mode: held market order interleaved with a new limit order at the same notional level | R8 | The held market order entered first; it has FIFO priority at the virtual "market" level, treated as better than any limit price |
| HOLD mode: multiple held market orders on the same side | R2, R8 | Held market orders are served in FIFO order (earliest entry timestamp first). When an opposite-side order arrives, the oldest held market order fills first; each fills at the resting order's limit price per Rule 3 |
| Cancel/replace with no actual change (same price, same qty) | R5 | Treated as `RESET_ON_ANY_CHANGE` in both modes: order is re-inserted |
| Account field absent from command | R6 | If SMP ≠ NONE and account is empty/null, no self-match can be detected; the potential match proceeds normally |
| HOLD mode + COLLAR active | R8, R9 | The collar applies only to aggressive market orders. A held (resting) market order is not subject to collar checks. When a limit order arrives that crosses the held market order, the fill occurs at the limit order's price. The arriving limit order is not subject to the collar because the collar applies only to market orders |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-CLOB-01 | Buy limit order crosses a single resting sell: one fill event at the resting ask price, buyer's leavesQty = 0, seller's leavesQty = 0 | Unit |
| AC-CLOB-02 | Buy limit order partially fills against a resting sell: correct lastQty, leavesQty on both sides; remainder rests in book | Unit |
| AC-CLOB-03 | Sell limit order sweeps three resting buys at three different price levels: three fill events in FIFO order; all at respective resting bid prices | Unit |
| AC-CLOB-04 | Two resting orders at the same price: earlier order fills first (FIFO); later order's quantity untouched | Unit |
| AC-CLOB-05 | Market buy with empty ask book (CANCEL mode): remainder cancelled, OrdStatus=Cancelled | Unit |
| AC-CLOB-06 | Market buy with empty ask book (REJECT_IF_EMPTY mode): order rejected, OrdStatus=Rejected | Unit |
| AC-CLOB-07 | Market buy partially fills then book exhausted (CANCEL mode): fills produced for consumed levels, remainder cancelled | Unit |
| AC-CLOB-08 | Cancel/replace quantity decrease (PRESERVE_ON_DECREASE_ONLY): order stays at same FIFO queue position; a later order at the same price still fills after it | Unit |
| AC-CLOB-09 | Cancel/replace quantity increase (PRESERVE_ON_DECREASE_ONLY): order loses FIFO position, goes to tail of its price level | Unit |
| AC-CLOB-10 | Cancel/replace price change (either mode): order goes to tail of new price level | Unit |
| AC-CLOB-11 | Cancel/replace any change (RESET_ON_ANY_CHANGE, including quantity decrease): order goes to tail of its price level | Unit |
| AC-CLOB-12 | SMP CANCEL_AGGRESSIVE: incoming same-account order cancelled; resting order remains in book with unchanged quantity | Unit |
| AC-CLOB-13 | SMP CANCEL_RESTING: resting same-account order cancelled; incoming order advances to next level and fills | Unit |
| AC-CLOB-14 | SMP CANCEL_BOTH: both orders cancelled; book is unmodified after the call | Unit |
| AC-CLOB-15 | SMP NONE: same-account orders match normally | Unit |
| AC-CLOB-16 | Price collar (COLLAR mode): fill within band succeeds; fill outside band causes remainder to be cancelled | Unit |
| AC-CLOB-17 | Price collar cold start: no last trade recorded → BEST_OPPOSITE used as reference automatically | Unit |
| AC-CLOB-18 | Multi-level sweep produces one fill event per resting order, not one per price level | Unit |
| AC-CLOB-19 | Crossed-book guard: manually create a crossed state and verify exception is thrown | Unit |
| AC-CLOB-20 | No crossed book after any sequence of submits, cancels, and cancel/replaces | Property-based / fuzz |
| AC-CLOB-21 | Throughput ≥ 10,000 matched orders/second on a single thread | Benchmark |
| AC-CLOB-22 | Price collar cold start with no reference: market order with collar active, no `LAST_TRADE`, no `BEST_OPPOSITE` → `ExecType=Rejected, OrdRejReason=0, Text` contains "No reference price" | Unit |
| AC-CLOB-23 | Config validation: `COLLAR` mode with `width-bps=0` → process fails to start with descriptive error | Unit |
| AC-CLOB-24 | Multi-level sweep: aggressive order sweeps 3 price levels; each fill event carries correct aggressive-side `cumQty` (running total) and `leavesQty` (order qty minus cumQty); final fill has `leavesQty=0` | Unit |
