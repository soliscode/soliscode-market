# Feature 024 — Minimum Quantity Orders: Design

## Summary

MinQty is a per-fill quantity constraint that modifies the matching behaviour of resting and aggressive limit orders without affecting the order's price-time priority or lifecycle. It is implemented as a single additional field carried from the session layer through the `MatchingCommand` SBE payload to the matching engine's `OrderState`. No new order type, price level structure, or separate data store is introduced.

## Scope

**In scope:**
- `MinQty` (FIX tag 110) on `NewOrderSingle` and `OrderCancelReplaceRequest`
- Pre-trade validation (MQ-7): MinQty > OrderQty rejection; MinQty not supported for Market/FOK
- Matching logic: per-fill skip check for resting MinQty (MQ-3), aggressive MinQty (MQ-4), and both (MQ-5)
- MinQty ignored during auction uncrossing (MQ-12)
- SBE schema addition: `minQty` field on `MatchingCommand`

**Out of scope:**
- MinQty visibility in market data (MinQty is never published to depth subscribers)
- MinQty in `OrderCancelReject` responses (no new reject reasons; MinQty validation reuses `OrdRejReason=0`)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| MinQty check: per-fill or at submission only? | Per-fill (each match iteration checks the constraint) | MinQty is a fill-size constraint, not a total-fill constraint. Checking only at submission would fail to enforce the constraint as `leavesQty` decreases across partial fills |
| Auto-cancel when leavesQty < MinQty? | No — order remains resting | Standard exchange practice (Nasdaq, Euronext): the order stays in the book and can only fill if a sufficiently large contra order arrives. Operators wishing to cancel must do so explicitly |
| Auction uncrossing interaction | MinQty ignored during uncrossing | Auction volume maximization takes precedence; applying MinQty during uncrossing would reduce auction efficiency and deviate from standard exchange practice |
| Iceberg interaction | Independent modifiers; both active on the same order | Iceberg controls display quantity (replenishment logic); MinQty controls minimum fill size. They are orthogonal constraints on the same `OrderState`. No interaction: the per-fill MinQty check applies to the full `leavesQty` of the order (including the non-displayed reserve), not the displayed quantity |
| Market order + MinQty | Rejected at pre-trade | Market orders sweep at any available price with no resting; a per-fill minimum is semantically undefined for an order that must fill or cancel immediately |
| FOK + MinQty | Rejected at pre-trade | FOK already requires a full fill; MinQty is redundant and potentially contradictory if MinQty > FOK quantity |
| SBE field size | int64, 8 bytes | Consistent with `OrderQty` and `leavesQty` field sizes; allows the MinQty check (`aggressive.leavesQty < resting.minQty`) to be a direct 64-bit integer comparison with no type conversion |

## Implementation Approach

### MatchingCommand SBE Schema Addition

This feature adds the `Minimum quantity` field (8 bytes, `int64`) to the `MatchingCommand` SBE payload. When the feature is disabled, the session layer always encodes `minQty=0`; the matching engine treats `0` as no constraint (no behavioural change, no allocation impact). Always encoding the field is preferred to avoid two schema variants.

The canonical consolidated `MatchingCommand` wire layout — combining all base fields with the `Minimum quantity` contribution from this feature and the `Display quantity` contribution from [Feature 023](../023-iceberg-orders/design.md) — is defined in [api-contracts.md §MatchingCommand](../../../system/api-contracts.md#matchingcommand-session-layer--matching-layer). The combined layout is **72 bytes**. This is the single source of truth for all SBE schema generation; implementors must not derive the schema from individual feature design files.

### OrderState Addition

Add `long minQty` to `OrderState`. This field is set on pool checkout from the `MatchingCommand` and never changes except on cancel/replace (MQ-8). It adds 8 bytes to the `OrderState` footprint; no alignment concern.

### Matching Loop Integration (ClobMatchingEngine)

The skip check is a single branch inserted at the top of the per-resting-order loop body in `ClobMatchingEngine.sweep()`:

```
for each resting order in price-time priority:
    fillQty = min(aggressive.leavesQty, resting.leavesQty)
    if (aggressive.minQty > 0 && fillQty < aggressive.minQty) continue
    if (resting.minQty > 0 && fillQty < resting.minQty) continue
    // proceed with fill
```

This is a branch-predict-friendly fast path: when the feature is disabled (`minQty=0` for all orders), both conditions are false on every iteration and the CPU branch predictor converges immediately. No allocation occurs; no data structure beyond `OrderState.minQty` is touched.

### Iceberg × MinQty Interaction Detail

An iceberg order has `displayQty` (visible) and `reserveQty` (hidden), with `leavesQty = displayQty + reserveQty`. The MinQty check uses the full `leavesQty`, not `displayQty`. This means:

- An iceberg order with `displayQty=100`, `reserveQty=900`, `MinQty=200` can match against a contra order with `leavesQty >= 200` — the full reserve is counted toward the MinQty eligibility check.
- After a fill reduces `leavesQty` below `MinQty`, the replenishment logic (Feature 023) still runs normally; the replenished `displayQty` does not change the MinQty constraint.

### Pre-Trade Validation Order

MinQty validation (Rule MQ-7) is inserted after the existing quantity checks (Q-1, Q-2, Q-3) in `PreTradeValidator`:

1. Q-1 — minimum order size
2. Q-2 — maximum order size
3. Q-3 — lot size
4. **MQ-7** — MinQty > OrderQty; MinQty not supported for Market/FOK (new)

### Allocation Impact

**Zero additional allocations on the matching thread.** `minQty` is a primitive `long` field on the pre-allocated `OrderState`. The skip check is a comparison of two `long` values already in registers. No objects are allocated per order.

**Session thread:** `MinQty` is parsed from the FIX `NewOrderSingle` by the existing QFJ parser (no additional allocation beyond the `Message` object already created). The value is copied into the `MatchingCommand` SBE buffer via the existing `OrderEntryHandler` path.

## Error Handling

| Condition | Response |
|-----------|----------|
| `MinQty > OrderQty` | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"` |
| `MinQty < 1` (explicit 0 or negative) | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty must be >= 1"` |
| Market order with `MinQty > 0` | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty not supported for market orders"` |
| FOK order with `MinQty > 0` | `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty not supported for FOK orders"` |
| Cancel/replace sets `MinQty > new OrderQty` | `OrderCancelReject` with `CxlRejReason=0` |
| Feature disabled; order submitted with `MinQty` | `MinQty` silently ignored; order accepted as standard limit order |
