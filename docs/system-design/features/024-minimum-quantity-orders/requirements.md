# Feature 024 — Minimum Quantity Orders: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Modifies: Feature 001 (CLOB matching engine — sweep logic), Feature 004 (pre-trade checks — validation).

---

## Rules

### Rule MQ-1 — MinQty Field

`MinQty` (FIX tag 110) is an optional field on `NewOrderSingle` and `OrderCancelReplaceRequest`. It specifies the minimum quantity that must be filled in a single execution against this order.

- Valid values: integer >= 1 and <= `OrderQty`
- A `MinQty` of 0 or absent means no minimum fill constraint
- `MinQty` > `OrderQty` is rejected at pre-trade validation (Rule MQ-7)

A minimum quantity order (FIX tag `MinQty`, tag 110) specifies the smallest acceptable fill size per execution. The order rests in the book like a normal limit order, but during matching, contra orders whose available quantity is below the `MinQty` threshold are skipped. This is distinct from:

- **Rule Q-1** (Feature 004) — minimum order size at submission; rejects orders below a configured instrument-level threshold
- **FOK** — requires the entire order to fill or nothing; resolved in a single matching call
- **IOC** — fills what it can immediately, cancels the rest; no per-fill minimum

MinQty is a per-fill constraint that persists for the life of the order.

The feature is configurable: when disabled, `MinQty` on inbound orders is ignored (treated as zero).

### Rule MQ-2 — Feature Toggle

MinQty support is controlled by `market.matching.min-fill-qty.enabled` (default: `false`).

When disabled:
- `MinQty` field on inbound orders is ignored (treated as 0)
- No matching logic changes; the order behaves as a standard limit order
- No `MinQty` field is carried in `MatchingCommand`

When enabled:
- `MinQty` is encoded in `MatchingCommand` and stored in `OrderState`
- Matching logic applies the MinQty constraint per Rule MQ-3

### Rule MQ-3 — Matching Constraint (Resting Order Has MinQty)

When the matching engine sweeps contra orders against a resting order that has `MinQty > 0`:

The resting order is **skipped** (not filled) if the incoming aggressive order's available quantity (`leavesQty`) is less than the resting order's `MinQty`.

```
for each resting order in price-time priority:
    if resting.minQty > 0 and aggressive.leavesQty < resting.minQty:
        skip this resting order (continue to next)
    else:
        fill at min(aggressive.leavesQty, resting.leavesQty)
```

The skipped order remains in the book at its current position. It is not cancelled, not moved — it simply does not participate in this particular match.

### Rule MQ-4 — Matching Constraint (Aggressive Order Has MinQty)

When the incoming aggressive order has `MinQty > 0`:

Each individual fill against a resting order must produce a fill quantity >= the aggressive order's `MinQty`. If a resting order's available quantity (`leavesQty`) is less than the aggressive order's `MinQty`, that resting order is **skipped**.

```
for each resting order in price-time priority:
    fillQty = min(aggressive.leavesQty, resting.leavesQty)
    if aggressive.minQty > 0 and fillQty < aggressive.minQty:
        skip this resting order (continue to next)
    else:
        fill at fillQty
```

### Rule MQ-5 — Both Sides Have MinQty

When both the aggressive and resting orders have `MinQty`, both constraints must be satisfied:

```
fillQty = min(aggressive.leavesQty, resting.leavesQty)
if fillQty < aggressive.minQty or fillQty < resting.minQty:
    skip
```

### Rule MQ-6 — MinQty and Partial Fills

After a partial fill, the order's `leavesQty` decreases. The `MinQty` remains unchanged for the life of the order. This means:

- An order with `OrderQty=1000, MinQty=100` that fills 950 has `leavesQty=50`
- The remaining 50 can still fill, but only against contra orders where the fill would be >= 100 (which requires `contra.leavesQty >= 100`)
- If `leavesQty < MinQty`, the order can only fill if the contra order's quantity is at least `MinQty` AND the contra order does not itself have a `MinQty` that would prevent the fill

In practice, once `leavesQty < MinQty`, the order becomes very difficult to fill. The order is **not** automatically cancelled — it remains resting until explicitly cancelled by the participant, market close, or expiry.

### Rule MQ-7 — Pre-Trade Validation

When `market.matching.min-fill-qty.enabled` is `true`, `PreTradeValidator` adds a new check:

- If `MinQty > OrderQty`: reject with `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"`
- If `MinQty < 1` (when explicitly provided as 0 or negative): reject with `OrdRejReason=0`, `Text="MinQty must be >= 1"`

This check is added after the quantity validation rules (Q-1, Q-2, Q-3) in the validation order.

### Rule MQ-8 — Cancel/Replace

`OrderCancelReplaceRequest` may modify `MinQty`. The new `MinQty` is validated against the new `OrderQty` per Rule MQ-7. If only `MinQty` changes (no price or quantity change):

| Cancel/Replace Priority Mode | Behaviour |
|------------------------------|-----------|
| `RESET_ON_ANY_CHANGE` | Order is re-inserted at tail of price level (MinQty change counts as a modification) |
| `PRESERVE_ON_DECREASE_ONLY` | If `MinQty` decreases or is unchanged, queue position is preserved. If `MinQty` increases, order is re-inserted at tail. |

### Rule MQ-9 — Applicable Order Types

MinQty is supported on:

| Order Type | MinQty Supported |
|-----------|-----------------|
| Limit | Yes |
| Market | No — market orders sweep immediately; MinQty constraint is incompatible with "fill at any price" semantics |
| IOC | Yes — but only fills meeting MinQty are produced; unfilled remainder is cancelled |
| FOK | No — FOK already requires full fill; MinQty is redundant |
| Stop | Yes — MinQty applies after the stop triggers and the order enters the book as a limit or market order. If the triggered order is a market order, MinQty is ignored (per market order exclusion). |
| Stop-Limit | Yes — MinQty applies after trigger, when the order enters the book as a limit order |

Market orders and FOK orders with `MinQty > 0` are rejected at pre-trade validation: `OrdRejReason=0`, `Text="MinQty not supported for market/FOK orders"`.

### Rule MQ-10 — MinQty in MatchingCommand

When enabled, `MinQty` is encoded in the `MatchingCommand` payload. This requires adding a `minQty` field to the SBE schema:

| Field | Type | Description |
|-------|------|-------------|
| `minQty` | int64 | Minimum fill quantity per execution; 0 = no constraint |

The field uses 8 bytes, increasing the `MatchingCommand` payload. When the feature is disabled, this field is always 0.

### Rule MQ-11 — MinQty in Market Data

`MinQty` is **not** published in market data snapshots. The book depth shows aggregate quantity per price level; individual order attributes (including MinQty) are not visible to subscribers. This is consistent with standard exchange practice — MinQty orders appear as normal resting liquidity in the book.

### Rule MQ-12 — MinQty and Auctions

During auction uncrossing (Feature 016), MinQty constraints are **ignored**. The auction fills all crossing orders at a single price regardless of MinQty. This is standard exchange practice — auction uncrossing maximizes volume; per-order fill constraints would reduce auction efficiency.

After the auction, any remaining resting orders with MinQty resume normal MinQty-constrained matching in CONTINUOUS mode.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-MQ-01 | Feature disabled: order with MinQty field accepted; MinQty ignored in matching | Unit |
| AC-MQ-02 | Feature enabled: resting order with MinQty=100; aggressive leavesQty=50 → resting order skipped | Unit |
| AC-MQ-03 | Feature enabled: resting order with MinQty=100; aggressive leavesQty=100 → fill at 100 | Unit |
| AC-MQ-04 | Feature enabled: resting order with MinQty=100; aggressive leavesQty=200, resting leavesQty=150 → fill at 150 (>= MinQty) | Unit |
| AC-MQ-05 | Aggressive order with MinQty=100; resting leavesQty=50 → resting order skipped | Unit |
| AC-MQ-06 | Aggressive order with MinQty=100; resting leavesQty=200 → fill at min(aggressive.leavesQty, 200) | Unit |
| AC-MQ-07 | Both sides have MinQty; fillQty satisfies both → fill | Unit |
| AC-MQ-08 | Both sides have MinQty; fillQty satisfies one but not the other → skip | Unit |
| AC-MQ-09 | Multi-level sweep: resting orders below MinQty are skipped; eligible orders at worse price levels fill | Unit |
| AC-MQ-10 | Partial fill reduces leavesQty below MinQty; order remains resting | Unit |
| AC-MQ-11 | MinQty > OrderQty → rejected at pre-trade with "MinQty exceeds OrderQty" | Unit |
| AC-MQ-12 | Market order with MinQty → rejected at pre-trade | Unit |
| AC-MQ-13 | FOK order with MinQty → rejected at pre-trade | Unit |
| AC-MQ-14 | IOC with MinQty: eligible fills produced; ineligible skipped; remainder cancelled | Unit |
| AC-MQ-15 | Cancel/replace modifies MinQty only (PRESERVE_ON_DECREASE_ONLY, decrease): queue position preserved | Unit |
| AC-MQ-16 | Cancel/replace modifies MinQty only (PRESERVE_ON_DECREASE_ONLY, increase): order re-inserted at tail | Unit |
| AC-MQ-17 | Cancel/replace reduces MinQty to 0: order becomes normal limit order | Unit |
| AC-MQ-18 | Auction uncrossing: MinQty ignored; all crossing orders fill | Integration |
| AC-MQ-19 | After auction, resting orders with MinQty resume MinQty-constrained matching | Integration |
| AC-MQ-20 | Stop-limit with MinQty: MinQty applied after trigger when order enters book | Integration |
| AC-MQ-21 | MinQty not visible in market data snapshots | Unit |
| AC-MQ-22 | SMP evaluated before MinQty: SMP cancellation prevents MinQty check | Unit |
| AC-MQ-23 | Skipped resting order retains its queue position (not moved, not cancelled) | Unit |
| AC-MQ-24 | MinQty field added to MatchingCommand SBE schema | Unit |
| AC-MQ-25 | Aggressor with MinQty sweeps multiple resting orders at the same price level when each individual cross fillQty satisfies the aggressor's MinQty (per-fill rule MQ-4 evaluated for each resting candidate) | Unit + System[^mq-25] |
| AC-MQ-26 | Resting order carries MinQty (rule MQ-3): an aggressor whose order quantity is below the resting MinQty is skipped at that resting order; the aggressor's residual rests on the book without partial-filling against the MinQty resting order | System[^mq-26] |

[^mq-25]: Verified by `MinQtyMultiLevelTest` (matching unit, multiple existing methods) and `MinQtyOrderSystemTest.minQty_satisfiedByCumulativeMultipleRestingOrders` (system).
[^mq-26]: Verified by `MinQtyOrderSystemTest.restingMinQty_skippedByAggressorBelowThreshold`.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.matching.min-fill-qty.enabled` | boolean | `false` | Enable MinQty support |

## Edge Cases

- MinQty order rests in book; all contra orders are below MinQty: Order remains resting; no fills; not cancelled.
- Aggressive order with MinQty sweeps multiple levels; some resting orders below MinQty: Those resting orders are skipped; sweep continues to next eligible resting order at the same or worse price.
- MinQty order's leavesQty drops below MinQty after partial fill: Order remains resting; can only fill if a contra order provides >= MinQty in a single fill.
- Cancel/replace reduces MinQty to 0: Order becomes a normal limit order with no minimum fill constraint.
- Cancel/replace increases MinQty above current leavesQty: Rejected by MQ-7 (MinQty > OrderQty where OrderQty is the new quantity).
- IOC with MinQty: no resting orders meet MinQty: No fills produced; order cancelled immediately (standard IOC behaviour).
- IOC with MinQty: some resting orders meet MinQty, others don't: Eligible orders fill; ineligible are skipped; remainder cancelled.
- MinQty on a stop-limit order: MinQty is stored but not evaluated until the stop triggers and the order enters the book as a limit order.
- Auction uncrossing with MinQty orders: MinQty ignored during uncrossing; all crossing fills proceed normally (Rule MQ-12).
- Feature disabled; order submitted with MinQty field: MinQty field is ignored; order behaves as standard limit order.
- Feature enabled; order submitted without MinQty field: MinQty defaults to 0 (no constraint).
- Self-match prevention and MinQty on same order: SMP is evaluated first; if SMP cancels the aggressive or resting order, MinQty check is never reached.
- Two MinQty orders on opposite sides, both with MinQty=500, both leavesQty=300: Neither can fill the other (300 < 500 on both sides); both remain resting.
- MinQty=1: Equivalent to no constraint (every fill is >= 1); accepted but has no practical effect.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 — CLOB Matching Engine](../001-clob-matching-engine/requirements.md) | Sweep logic modified to skip resting orders below MinQty |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | New validation: MinQty > OrderQty rejection; MinQty not supported for market/FOK |
| [016 — Market Phases/Auctions](../016-market-phases-auctions/requirements.md) | MinQty constraints are bypassed during auction uncrossing (Rule MQ-12). Feature 016's uncrossing algorithm fills all crossing orders at the auction price without applying per-order fill constraints; minimum quantity orders are not enforced during this phase. Normal MinQty-constrained matching resumes when the instrument returns to CONTINUOUS. |
| [023 — Iceberg Orders](../023-iceberg-orders/requirements.md) | MinQty and iceberg are independent modifiers; both can be active on the same order |
