# Feature 001 — CLOB Matching Engine: Requirements

> See [design.md](design.md) for design decisions and approach.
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

**Exception — held market order released:** A market order that was held (via `market-order-no-liquidity=HOLD`) and later released fills at the prevailing best price at the time of release, not at the price at the time of original submission. Because a held market order has no limit price, the fill price is determined by the arriving opposite-side order's limit price when that order crosses the held market order.

**Exception — held market order as resting side:** When a held market order (submitted during `HOLD` mode with no limit price, resting in the book waiting for mode change) is the resting order, the fill price is the arriving aggressive order's limit price — not the held market order's price (which is undefined). This exception applies only to the resting-held-market-order case; in all other scenarios the resting order's limit price determines the fill price.

### Rule 4 — Multi-Level Sweep

A single `submit()` call attempts to fill the incoming order against **all** available price levels, not just the best level. The engine continues matching until one of the following is true:

- The incoming order's `leavesQty` reaches zero (fully filled)
- The book on the opposite side is exhausted
- The incoming order's price (for limit orders) no longer crosses the best resting price
- SMP fires with `CANCEL_AGGRESSIVE` or `CANCEL_BOTH` mode, cancelling the incoming order (see Rule 6)
- The price-protection collar is active and a fill would breach the band; the sweep halts and the unfilled remainder is cancelled (see Rule 9)

Each resting order is consumed in price-time priority order until its quantity is exhausted or the incoming order is satisfied. If a resting order is partially consumed, its remaining quantity stays in the book at its original position.

### Rule 5 — Cancel/Replace Time Priority (Configurable)

Configured by `market.matching.cancel-replace-priority`.

**`RESET_ON_ANY_CHANGE`** (default):
- Any modification — price change, quantity increase, or quantity decrease — removes the order from its current queue position and re-inserts it at the tail of its (possibly new) price level with a new entry timestamp.
- Time priority is fully reset; the order competes as if newly submitted.
- **No-change cancel/replace** (identical price and quantity): treated as a change under this mode; the order is re-inserted at the tail with a new timestamp. The FIX session layer rejects a cancel/replace where no field has changed before it reaches the matching layer (see Feature 005 validation rule 4), so this case applies only if rounding or internal normalization causes the submitted values to differ.

**`PRESERVE_ON_DECREASE_ONLY`** (CME, NYSE convention):
- **Quantity decrease only** (no price change, no quantity increase): the order's quantity is updated in-place; its queue position and entry timestamp are preserved.
- **Any other modification** (price change or quantity increase): the order is removed and re-inserted at the tail of its (possibly new) price level with a new timestamp.
- **No-change cancel/replace** (identical price and quantity): does not satisfy the "decrease only" preservation condition; treated identically to any other non-preserving modification — the order is re-inserted at the tail. This is consistent with `RESET_ON_ANY_CHANGE` for the no-change case.
- **Preservation scope:** Preservation applies only to quantity decreases; any change to a price field (`LimitPx`, `StopPx`) resets the entry priority regardless of whether `PRESERVE_ON_DECREASE_ONLY` is active.

**Report ordering guarantee:** The `ExecType=Replace` confirmation event is written to the session outbound queue **before** any fill events produced by the post-replace sweep. A cancel/replace that re-inserts an order at a price that crosses the opposite best will produce a sweep (see AC-CLOB-27); the Replace confirmation always precedes the resulting fill reports in the session layer's outbound queue.

**Cancel/replace of resting stop orders:** A resting stop order (status `PENDING_TRIGGER` in the StopList) may be modified via cancel/replace. The replacement inherits the new `triggerPrice`, `limitPrice`, and `qty`; the StopList entry is updated in place. If the replacement reduces qty below any already-reserved `displayQty`, the change is applied immediately. The order retains its original StopList entry timestamp (time priority in the stop list is preserved).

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
| `CANCEL_RESTING` | The resting order is cancelled; the incoming order advances to the next eligible resting order. The resting order is cancelled using the standard `orderId → OrderContext` lookup path; the resulting `ExecType=Cancelled` ExecutionReport is routed to the resting order's session via the same path as any other cancellation. |
| `CANCEL_BOTH` | Both orders cancelled; matching stops for this `submit()` call |

**SMP on triggered stop re-entry:** When a triggered stop order re-enters the book after conversion (see Feature 007), SMP rules apply as they would for any new submission — if the triggered order would match the submitting participant's own resting order, the SMP action configured for the participant (`CANCEL_RESTING`, `CANCEL_AGGRESSIVE`, or `CANCEL_BOTH`) fires.

### Rule 7 — Fill Event Granularity

**One fill event is produced per resting order consumed**, not per price level. A sweep consuming three resting orders produces three fill events.

Each fill event carries:
- Identity of the resting order
- Fill price (resting order's price)
- Fill quantity (quantity matched in this event)
- Resting order's leaves quantity after this fill
- Resting order's cumulative quantity

A separate fill event is also produced for the aggressive order for each fill, with the same price and quantity and the aggressive order's updated leaves/cumulative quantities.

**Aggressive-side fill event field table:**

| Field | Value |
|-------|-------|
| ClOrdID | Aggressive order's client order ID |
| OrdStatus | `PARTIALLY_FILLED` if leavesQty > 0; `FILLED` if leavesQty = 0 |
| ExecType | `F` (Trade) |
| LastPx | Fill price (resting order's limit price per Rule 3) |
| LastQty | Quantity matched in this fill event |
| CumQty | Running total quantity filled across all fills for this order |
| LeavesQty | Original OrderQty − CumQty |
| AvgPx | Volume-weighted average fill price across all fills to date |
| Side | Side of the aggressive order (`BUY` or `SELL`) |

### Rule 8 — Market Order: No-Liquidity Behaviour (Configurable)

Configured by `market.matching.market-order-no-liquidity`.

Applies when a market order arrives and the opposite side is empty at entry, or becomes empty mid-sweep.

| Mode | Behaviour |
|------|-----------|
| `CANCEL` (default) | The unfilled remainder is immediately cancelled |
| `HOLD` | The unfilled remainder rests in the book as an unpriced market order; fills at the next arriving opposite-side resting order's price (i.e. the resting order's limit price determines the fill price). When `COLLAR` mode is also active, the collar reference is re-evaluated at match time using the current reference price, not the original submission-time reference. **Priority of held market orders:** A held market order has implicit priority over all resting limit orders on the same side — it is treated as if priced better than any limit. When an opposite-side order arrives and crosses the held market order's side, the held market order fills first (before any resting limit orders at the same or worse price). Among multiple held market orders, FIFO order applies (earliest entry timestamp first). The collar does not apply to held (resting) market orders; it applies only at the moment an aggressive market order is submitted. When `COLLAR` mode is also active and an arriving **limit** order crosses the held market order, no collar evaluation applies to the arriving limit order — the collar applies only to incoming market orders. The fill occurs at the arriving limit order's limit price per Rule R3. |
| `REJECT_IF_EMPTY` | If the opposite book is **completely empty at submission**, the order is rejected before entry; if the book empties during a partial sweep, the remainder is cancelled (same as `CANCEL`). A book that is non-empty but where the collar reference check excludes all resting orders produces `ExecType=Cancelled` via Rule R9 (collar cancel), not REJECT_IF_EMPTY — REJECT_IF_EMPTY fires only when the order book contains zero resting orders before the collar check is applied. |

**Evaluation order:** `REJECT_IF_EMPTY` is evaluated before the collar reference price check. A cold-start with no reference price and an empty opposite book fires `REJECT_IF_EMPTY` first; the collar reference lookup is never reached.

**Edge case — held market orders on both sides:** If both the bid side and ask side have resting market orders (e.g., accumulated during `PRE_OPEN`), they match against each other at the reference price (or last trade price if available). If no reference price exists, the first market order to arrive takes precedence by time priority and the crossing is resolved at that order's implied price.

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

| `reference` setting | Condition | Result |
|---------------------|-----------|--------|
| `LAST_TRADE` | Last trade price available | Use last trade price as collar centre |
| `LAST_TRADE` | No last trade; opposite book non-empty | Fall back to `BEST_OPPOSITE` (best opposing price) |
| `LAST_TRADE` | No last trade; opposite book empty | **REJECT** — no reference price available |
| `BEST_OPPOSITE` | Opposite book non-empty | Use best opposing price as collar centre |
| `BEST_OPPOSITE` | Opposite book empty | **REJECT** — no reference price available; this case is not covered by `LAST_TRADE` fallback when `reference=BEST_OPPOSITE` is configured |
| Either | Reference available; fill would breach band | Sweep halts at the breaching fill; unfilled remainder cancelled with a single `ExecType=Cancelled` |

When `REJECT` fires, the market order is rejected with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=0, Text="No reference price for collar"`.

**Zero-fills collar cancellation:** If the very first resting order is outside the collar band (zero fills occur before the breach), the sweep halts immediately with `leavesQty` equal to the original order quantity. A single `ExecType=Cancelled, OrdStatus=Cancelled` report is emitted for the full remainder — not `ExecType=Rejected`. The order was already accepted and acknowledged with `ExecType=New` at submission; collar breach at sweep time always produces a cancellation, not a rejection.

**Cancellation report field values (partial-fill case):** When the collar halts a sweep that has already produced one or more fills, the `ExecType=Cancelled` report carries: `CumQty` = total filled quantity across all fills in the sweep to date; `LeavesQty` = original `OrderQty` − `CumQty`; `OrdStatus=Cancelled`. The `LastPx` and `LastQty` fields are zero (no fill in this event). This applies regardless of whether the breach occurs mid-sweep or at the first resting order.

In practice, the session layer's pre-trade checks reject market orders with no reference price before they reach the matching layer (see Feature 004, Rules P-3 and N-1). The matching-layer REJECT is defense-in-depth. See [ADR 012](../../system/decisions/012-reference-price-persistence.md).

**`HOLD` mode interaction:** The collar evaluates an incoming market order at `submit()` time. If no fills are produced (book is empty), the order rests as a held market order; the collar is not re-applied when an opposite-side limit order later crosses the held market order. See Rule R8.

The collar is evaluated per fill, not per order. **Reference capture:** The reference price (`LAST_TRADE` or `BEST_OPPOSITE`) is read once at the start of `submit()` and held constant for all fill checks within that call. `LastTradePriceCache` is updated by `InstrumentProcessor` after `submit()` returns (see architecture §3.4); it is never updated mid-sweep. This guarantees the collar is consistent across all fills in the same sweep and ensures the FOK dry-run and live sweep evaluate identical collar conditions (see Feature 003, Rule FOK-4).

> **Cross-reference — IOC interaction:** See also Rule IOC-3 (Feature 003) — when a collar is active and an IOC order cannot fill at all, a single CancelledEvent is emitted; partial collar-capped fill followed by cancel is two events.

### Rule 10 — Crossed-Book Invariant

While matching is on (`CONTINUOUS`, `POST_CLOSE`), the book is never left crossed: after every `submit()` call the best bid is at or below the best ask, or a side is empty. A locked book (bid equal to ask) is allowed; MinQty, self-match prevention and iceberg priority can each leave one. Market-on-open and market-on-close orders, which rest at price 0 (Feature 035 Rule OT-3), are ignored by the check.

**While matching is off, a crossed book is expected.** In an auction call, in `PRE_OPEN`, and in a halt or suspension taken during either, limit orders rest without matching, so orders that cross accumulate; they are what the next uncross trades. The check does not run in these states. Matching is never switched on over a crossed book: a transition into a matching state uncrosses the book first (Feature 016 Rule PH-13).

**A breach while matching is on is resolved, not thrown (T-0213, ADR-039).** It can only come from an implementation fault. The command that reveals it is already in the command log, so an exception would leave the book changed and the participant unanswered, and would be thrown again by every replay of the log, stopping the venue from starting. Instead:

1. What the command's order left resting is removed from the book and reported `Cancelled` with refusal reason `BOOK_INVARIANT` (10). Fills the order already made stand.
2. If the book is still crossed (the cross was there before the command), the instrument is halted. Resuming it uncrosses the book first (Rule PH-13).
3. The breach is logged at ERROR with the command, the best bid and the best ask.

Each step depends only on the command and the book, so a replay of the command log does the same and reaches the same state.

### Rule 11 — OrderState Pool Management

`OrderManager` maintains a pre-allocated pool of `OrderState` and `StopEntry` objects sized to cover the maximum number of concurrently resting orders across all sessions. Pool entries are claimed on order submission and returned on fill, cancel, or expiry — no heap allocation occurs on the matching thread during normal operation.

**Pool scope:** the pool is **per matching shard**, shared across all instruments assigned to that shard and all sessions. It is not per-instrument and not per-session. `market.matching.order-pool-size` is a deprecated alias accepted for backward compatibility; `market.matching.order-state-pool-size` is the canonical key.

**Pool size** is configured by `market.matching.order-state-pool-size`. The correct sizing formula is:

```
order-state-pool-size = (N × R) + S + margin

  N      = length(market.sessions)                     — number of configured sessions
  R      = market.pre-trade.max-resting-orders         — per-session resting order limit (Rule R-2)
  S      = estimated max concurrent stop orders        — a conservative estimate is N × per-session stop allowance;
                                                          stop orders occupy pool slots while resting in the stop list
  margin = 10–20% of (N × R + S)                       — absorbs in-flight orders at the trigger/fill boundary

Example: 20 sessions, max-resting-orders=200, 5 stop orders per session estimated:
  pool-size = (20 × 200) + (20 × 5) + 10% ≈ 4,510 → round up to 5,000
```

**Default:** `length(market.sessions) × market.pre-trade.max-resting-orders`; falls back to `max(10,000, length(market.sessions) × max-resting-orders)` if `max-resting-orders` is not configured. Operators should add a 10–20% margin for stop orders and in-flight burst.

**Startup validation:** `MarketConfigValidator` emits a **WARN** at startup if `pool-size < length(market.sessions) × market.pre-trade.max-resting-orders`:

> `"order-state-pool-size ({pool-size}) is below the estimated aggregate maximum ({N}×{R}={estimate}). Under full load, {N} sessions each holding {R} resting orders will exhaust the pool, causing order rejections with OrdRejReason=0. Recommended minimum: {estimate} + 20% margin = {recommended}."`

WARN rather than FATAL: operators may intentionally undersize when sessions will not simultaneously approach their per-session maximum. The warning surfaces the risk without blocking startup.

**Pool exhaustion behaviour** is configured by `market.matching.pool-exhaustion-policy`:

| Policy | Behaviour |
|--------|-----------|
| `REJECT` (default) | Reject the incoming order with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=0, Text="Order pool exhausted"`; the matching thread continues processing subsequent commands normally |
| `THROW` | Throw `PoolExhaustedException`; `InstrumentProcessor` logs the error at `FATAL` level and propagates; the instrument halts until operator intervention |

`REJECT` is the recommended default: it keeps the matching thread running and gives the session layer (and client) a clean rejection rather than a silent crash. `THROW` is appropriate when the operator must be forced to intervene immediately (e.g. regulatory environments where silent rejection is not acceptable).

### Rule 12 — Price-Level Cap

Each `SortedLongKeyMap` (bids and asks independently) is bounded by `market.matching.max-price-levels-per-instrument` (default: 500). This cap is enforced per side.

> **As implemented (noted under T-0222):** the limit is one pool of `max-price-levels-per-instrument` levels **shared by both sides** of the instrument's book, not that many per side. A book can therefore hold fewer levels on one side than this rule states when the other side is deep.

A new limit order that would create a new price level when the cap has been reached is rejected with `ExecType=Rejected, OrdStatus=Rejected, OrdRejReason=99, Text="Price level limit reached for this instrument"`.

How the rule applies to each way an order can come to rest (T-0222; before it, a new order beyond the cap threw on the matching thread, and the participant got no reply):

| Path | When the book cannot create the level |
|------|----------------------------------------|
| New order that cannot trade on entry | Rejected as above, before anything is created for it. |
| New order that trades on entry | Goes ahead: its fills may free a level. If they do not, the fills stand and the remainder is cancelled (`ExecType=Canceled`, `Text="Remainder cancelled: price level limit reached for this instrument"`). |
| Order that trades completely on entry; market, IOC and FOK orders; All-Or-None orders | Unaffected: they never rest in the book. |
| Stop order entered at a stop price the stop list has no room for | Rejected in the same way. |
| Triggered stop-limit order | Treated as a new order that was already acknowledged: cancelled with the reason, not rejected. |
| Staged auction order moved into the book at the phase change | Expired. |
| Pegged order whose new pegged price needs a level | Taken out of the book and held dormant; tried again on each reprice pass and returned to the book when there is room. |
| Cancel/replace | Refused before the order leaves the book (below). |
| Iceberg replenishment; the remainder after an auction fill | Cannot occur: the order returns to the level it just left. |
| Snapshot restore at boot | A snapshot whose book has more levels than the configured limit stops the boot with a message naming the setting: the limit was lowered below what the saved book needs. |

The same handling applies when the venue has no free order slot for the book (order capacity, sized by the order pool): `Text="Order capacity reached for this instrument"`.

Orders that rest at an **existing** price level are never rejected by this rule (they do not create a new level). Market orders are never rejected by this rule (they do not create price levels).

A cancel/replace that moves an order to a new price level when the destination side has already reached the cap is also rejected. The original order remains in the book at its current price and quantity — no partial modification occurs. If the destination price of a cancel/replace request is a price level that already exists in the book, no new level is created and the price-level cap check passes trivially.

The cap is pre-allocated at startup; `SortedLongKeyMap` is sized to exactly `max-price-levels-per-instrument` entries at construction time — no dynamic growth occurs.

### Rule 13 — Single MatchingEngine Implementation Constraint

Only one `MatchingEngine` implementation may be loaded per `InstrumentProcessor` JVM. Mixing implementations (e.g., different `MatchingEngine` subclasses for different instruments on the same JVM) is not supported. JVM monomorphism optimizations in the hot dispatch path assume a single concrete type is observed per call site; multiple implementations defeat this optimization and may silently degrade throughput.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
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
| AC-CLOB-16 | Price collar (COLLAR mode): fill within band succeeds; fill outside band causes remainder to be cancelled | Unit + System[^clob-collar-system] |
| AC-CLOB-17 | Price collar cold start: no last trade recorded → BEST_OPPOSITE used as reference automatically | Unit[^clob-collar-fallback] + System[^clob-collar-system] |
| AC-CLOB-FF-1 | Market buy with collar: ask outside band → no fill, residual cancelled by terminal Cancelled event from `processMarketOrder` | System[^clob-collar-system] |
| AC-CLOB-FF-2 | Market buy with collar: ask within band → fill at the resting price | System[^clob-collar-system] |
| AC-CLOB-FF-3 | Cold-start collar fallback chain (LAST_TRADE → BEST_OPPOSITE) reachable via configuration | Unit[^clob-collar-fallback] + System[^clob-collar-system] |
| AC-CLOB-FF-4 | Collar enabled with no reference price and no opposite liquidity: market order is cancelled by the no-liquidity handler (collar `REJECT` branch is unreachable through production config; documented behaviour) | System[^clob-collar-system] |

[^clob-collar-fallback]: `ClobMatchingEngineCollarReferenceFallbackTest` (Phase 5.2) — verifies the LAST_TRADE → BEST_OPPOSITE → REJECT decision branches inside `priceMatches`/`resolveCollarReference`.
[^clob-collar-system]: `FatFingerSystemTest` (Phase 5.2) — `marketBuyRejectedWhenAskOutsideCollar`, `marketBuyAllowedWithinCollar`, `collarFallback_lastTradeUnavailable_usesBestOpposite`, `collarReject_whenNoReferencePriceAvailable`. Runs against `CollarTopologyASystemTest`, which flips `market.matching.market-order-price-protection` to `COLLAR` with a 100 bps width and `LAST_TRADE` reference via `@DynamicPropertySource`.
| AC-CLOB-18 | Multi-level sweep produces one fill event per resting order, not one per price level | Unit |
| AC-CLOB-19 | Crossed-book guard: manually create a crossed state with matching on; the next order is cancelled with reason `BOOK_INVARIANT`, nothing is thrown, and the instrument halts. With matching off a crossing order rests and nothing is cancelled | Unit (`ClobMatchingEngineTest`, `CrossedBookGuardTest`) |
| AC-CLOB-20 | No crossed book after any sequence of submits, cancels, and cancel/replaces | Property-based / fuzz |
| AC-CLOB-21 | Throughput ≥ 10,000 matched orders/second on a single thread | Benchmark |
| AC-CLOB-22 | Price collar cold start with no reference: market order with collar active, no `LAST_TRADE`, no `BEST_OPPOSITE` → `ExecType=Rejected, OrdRejReason=0, Text` contains "No reference price" | Unit |
| AC-CLOB-23 | Config validation: `COLLAR` mode with `width-bps=0` → process fails to start with descriptive error | Unit |
| AC-CLOB-24 | Multi-level sweep: aggressive order sweeps 3 price levels; each fill event carries correct aggressive-side `cumQty` (running total) and `leavesQty` (order qty minus cumQty); final fill has `leavesQty=0` | Unit |
| AC-CLOB-25 | Limit buy that would create the (N+1)th bid level when N=`max-price-levels-per-instrument`: rejected with `ExecType=Rejected, OrdRejReason=99`; existing book unchanged | Unit |
| AC-CLOB-26 | Cancel/replace that moves an order to a new price level when the destination side is at the cap: rejected; original order remains in book at original price and quantity | Unit |
| AC-CLOB-27 | Cancel/replace that moves a limit order to a price that crosses the opposite best: the order is re-inserted at the tail of its new price level then sweeps aggressively; fills produced at each consumed resting order's price; partial-fill residual rests at the new price level; if fully filled, no residual rests; outcome is equivalent to a cancel followed by a new-order submission at the modified price | Unit |
| AC-CLOB-28 | `order-state-pool-size` configured below `N × max-resting-orders`: WARN logged at startup with the aggregate estimate and recommended minimum; process starts normally | Unit |
| AC-CLOB-29 | `order-state-pool-size` configured at or above `N × max-resting-orders`: no pool-sizing WARN emitted at startup | Unit |
| AC-CLOB-30 | N sessions each holding their `max-resting-orders` limit simultaneously: all orders accepted without pool exhaustion when pool is sized to `N × max-resting-orders + margin` | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.cancel-replace-priority` | `RESET_ON_ANY_CHANGE`, `PRESERVE_ON_DECREASE_ONLY` | `RESET_ON_ANY_CHANGE` | Controls whether cancel/replace preserves or resets queue position |
| `market.matching.self-match-prevention` | `NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH` | `NONE` | Self-match prevention mode |
| `market.matching.self-match-prevention-key` | `ACCOUNT`, `FIRM` | `ACCOUNT` | Detection field for self-match prevention |
| `market.matching.market-order-no-liquidity` | `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` | `CANCEL` | Behaviour when a market order has no opposite-side liquidity |
| `market.matching.market-order-price-protection` | `NONE`, `COLLAR` | `NONE` | Market order price protection mode |
| `market.matching.market-order-collar.reference` | `LAST_TRADE`, `BEST_OPPOSITE` | `LAST_TRADE` | Reference price for collar band |
| `market.matching.market-order-collar.width-bps` | integer ≥ 1 | required (when COLLAR active) | Collar band width in basis points |
| `market.matching.order-state-pool-size` | integer | `length(market.sessions) × max-resting-orders` (fallback `max(10,000, N×R)`) | Pre-allocated pool for `OrderState` and `StopEntry` objects, shared across all sessions and all instruments on this shard. Must be sized to the aggregate maximum: `N × R + S + margin` (see Rule 11). `market.matching.order-pool-size` is a deprecated alias. `MarketConfigValidator` emits WARN if below `N × R`. |
| `market.matching.pool-exhaustion-policy` | `REJECT`, `THROW` | `REJECT` | Behaviour on pool exhaustion |
| `market.matching.max-price-levels-per-instrument` | integer ≥ 1 | `500` | Maximum active price levels per side per instrument; hard cap on `SortedLongKeyMap` capacity; orders that would create a new level beyond this limit are rejected with `OrdRejReason=99` |
| `market.matching.default-peg-offset` | integer (price units) | `0` | Default offset applied to MARKET_PEG orders; `0` = NO_OFFSET |
| `market.matching.peg-type` | `MARKET_PEG` | — | Pegging strategy for peg orders |

> **Configuration note:** A `MARKET_PEG` order with `offset=0` (`NO_OFFSET`) is valid but may enter permanent dormancy if the instrument trades at a tight spread. Operators should configure a non-zero offset or accept this behavior. The `MarketConfigValidator` emits a WARN at startup if any instrument has `default-peg-offset=0` with `peg-type=MARKET_PEG`.

## Edge Cases

- Incoming limit order price equals best resting price on the **same** side (R2): No match; order rests at that level
- Incoming limit order is marketable but sits between two resting price levels (R4): Fills at best available resting price(s); residual rests at the limit price
- Multi-level sweep exhausts entire book (R4, R8): Limit: remainder rests. Market: per no-liquidity config
- SMP detected at multiple levels (CANCEL_RESTING mode, R6): After cancelling the resting order, engine continues to next eligible resting order; SMP re-evaluated at each candidate
- Cancel/replace changes price into immediately marketable territory (R5): The original order is removed from the book. The modified order is re-inserted at the tail of its new price level with a new entry timestamp. The engine then checks whether the new price crosses the opposite best — if it does, the order sweeps as an aggressive order from its new resting position. If the order partially fills during this sweep, the residual remains resting at the new price level. If the order fully fills, no residual rests. This is equivalent to a cancel followed by a new order submission at the modified price/quantity
- HOLD mode: held market order interleaved with a new limit order at the same notional level (R8): The held market order entered first; it has FIFO priority at the virtual "market" level, treated as better than any limit price
- HOLD mode: multiple held market orders on the same side (R2, R8): Held market orders are served in FIFO order (earliest entry timestamp first). When an opposite-side order arrives, the oldest held market order fills first; each fills at the resting order's limit price per Rule 3. When two held market orders are waiting and an arriving limit order has insufficient quantity to fill both, FIFO ring-buffer ordering governs which fills first — the held market order with the earliest entry timestamp is fully or partially filled before the later one is considered.
- Cancel/replace with no actual change (same price, same qty, R5): Treated as `RESET_ON_ANY_CHANGE` in both modes: order is re-inserted
- Account field absent from command (R6): If SMP ≠ NONE and account is empty/null, no self-match can be detected; the potential match proceeds normally
- HOLD mode + COLLAR active (R8, R9): The collar applies only to aggressive market orders. A held (resting) market order is not subject to collar checks. When a limit order arrives that crosses the held market order, the fill occurs at the limit order's price. The arriving limit order is not subject to the collar because the collar applies only to market orders. Symmetrically, when a resting held-market order matches an arriving limit order in HOLD mode, the fill price is the arriving limit order's limit price; no collar check applies to that fill (this is the reverse of Rule R3, which covers the standard case where the resting order has a limit price).
- HOLD mode: aggressive market order encounters a held resting market order on the opposite side (R3, R8): A fill price cannot be determined — Rule R3 requires the fill price to be the resting order's limit price, but a held market order has no limit price. The engine never matches two unpriced orders against each other. The aggressive market order skips the held market order and continues sweeping resting limit orders. If no limit orders are available, the aggressive market order is handled per the `market-order-no-liquidity` config (HOLD: it rests behind the existing held order in FIFO order; CANCEL: it is cancelled)
- Price-level cap on cancel/replace (R12): the cap check uses the destination side's current level count after the order would be removed from its old level. If the old level becomes empty on removal but the new price is at a new level that pushes the count to N+1, the replace is rejected and the order is restored at its original level.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [002 — Order Lifecycle](../002-order-lifecycle/) | CLOB engine produces fill events consumed by the order lifecycle state machine |
| [003 — IOC and FOK Orders](../003-ioc-fok-orders/) | IOC/FOK residual handling wraps the CLOB sweep |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/) | Pre-trade validation gates orders before they reach the CLOB engine |
| [005 — FIX Session](../005-fix-session/) | FIX message translation produces MatchingCommands consumed by the CLOB engine |
| [007 — Stop Order Trigger](../007-stop-order-trigger/) | Stop triggers re-submit orders into the CLOB engine |
