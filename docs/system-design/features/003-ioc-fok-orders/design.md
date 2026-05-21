# Feature 003 — IOC and FOK Orders: Design

## Summary

IOC (Immediate-or-Cancel) and FOK (Fill-or-Kill) are time-in-force qualifiers that control residual handling for aggressive orders. Both must be resolved completely within a single `submit()` call: no part of the order ever rests in the book or stop list. IOC cancels any unfilled residual after the sweep; FOK cancels the entire order if it cannot fill completely.

IOC and FOK may be combined with `Limit` and `Market` order types. Combining either with `Stop` or `StopLimit` is not permitted.

## Scope

**In scope:**
- IOC residual cancellation after sweep
- FOK dry-run availability check and conditional execution
- Interaction with the price-protection collar (configurable)
- Interaction with self-match prevention (configurable)
- FIX execution report sequences for all outcome paths
- Rejection of Stop-IOC and Stop-FOK at entry

**Out of scope:**
- Multi-level sweep mechanics and fill price rules (covered by [../001-clob-matching-engine/](../001-clob-matching-engine/), Rules 3–4)
- Order state machine, ExecType/OrdStatus mappings, and fill tracking (covered by [../002-order-lifecycle/](../002-order-lifecycle/))
- FIX field validation for `NewOrderSingle` (see [../005-fix-session/](../005-fix-session/))
- Stop order trigger and lifecycle (see [../007-stop-order-trigger/](../007-stop-order-trigger/))

## Derivation Notes

<!-- Key decisions made during design, captured as a table. -->

| Question | Answer | Rationale |
|----------|--------|-----------|
| FOK availability check | Dry-run then execute | Rollback of fills is complex, error-prone, and non-standard; dry-run is the universal industry approach (NYSE, CME, NASDAQ); single-threaded matching guarantees the book cannot change between dry run and live sweep |
| ExecType=New for IOC/FOK | Sent for all paths except REJECT_IF_EMPTY | Every accepted order emits ExecType=New before any matching attempt. REJECT_IF_EMPTY rejects the order before matching entry — the book is checked first and, if empty, ExecType=Rejected is emitted with no preceding ExecType=New |
| SMP + FOK | SMP-blocked quantity counts as unfillable | Consistent with FOK semantics: the order must fill completely; any constraint (price, collar, SMP) that reduces effective liquidity below the required quantity triggers a FOK cancel |
| Stop + IOC/FOK | Reject at entry | Stop orders rest in the stop list until triggered; IOC/FOK are incompatible with resting; combining them would require special-casing the trigger conversion path with no practical benefit |
| IOC + HOLD mode | IOC overrides HOLD | HOLD creates a resting unpriced order; IOC explicitly prohibits resting; IOC semantics must take precedence |

## Definitions

| Term | Definition |
|------|------------|
| **Sweep** | The matching loop in `submit()` that consumes resting orders at successive price levels until the incoming order's `leavesQty` reaches zero, the book on the opposite side is exhausted, or the limit price is no longer crossable |
| **Residual** | The quantity remaining in `leavesQty` after the sweep completes |
| **Fillable quantity** | The quantity that could be matched in a live sweep, subject to limit price, price-protection collar, and SMP constraints |
| **Dry run** | A read-only traversal of the opposite book used by FOK to compute fillable quantity before committing any fills |

## Implementation Approach

- `submit()` inspects the order type (IOC or FOK) before the sweep loop
- **REJECT_IF_EMPTY pre-check (IOC and FOK market orders):** Before emitting `ExecType=New`, `OrderManager` checks whether `market-order-no-liquidity=REJECT_IF_EMPTY` and the opposite book is completely empty. If so, it emits `ExecType=Rejected` (OrdRejReason=0) and returns without entering the sweep or dry-run. No `ExecType=New` is emitted on this path.
- **FOK:** call `computeFillableQty()` (a separate private method that mirrors the sweep traversal but produces no fills or side effects). If `fillableQty ≥ order.quantity`, run the normal sweep. Otherwise, emit `ExecType=Cancelled` and return
- **IOC:** run the normal sweep unchanged. After the sweep loop exits, if `leavesQty > 0`, emit `ExecType=Cancelled` before returning
- `computeFillableQty()` must apply the same limit-price, collar, and SMP filters as the live sweep to guarantee consistency. Since matching is single-threaded per instrument, no synchronisation is required between the two passes.
- **`CANCEL_RESTING` scratch array (allocation-free compliance):** When `SMP=CANCEL_RESTING`, the dry-run must record which same-account resting orders it identified, so the live sweep can cancel them without re-traversing or re-checking. `ClobMatchingEngine` maintains a pre-allocated `long[]` scratch array (`fokCancelRestingScratch`) for this purpose. The array is cleared (index reset to zero) at the start of each FOK dry-run and populated with the `orderId` of each same-account resting order encountered. The live sweep consults this array to issue `ExecType=Cancelled` for those orders before filling from others. The scratch array is sized to `market.matching.order-state-pool-size` (the upper bound on resting orders across all instruments), ensuring it can never overflow regardless of instrument concentration. No heap allocation occurs on the matching thread.
- SMP mode `CANCEL_AGGRESSIVE` and `CANCEL_BOTH` during dry-run: if the incoming order's account matches any eligible resting order's account, return `fillableQty = 0` immediately (early exit); the scratch array is not populated on these paths.
- The `ExecType=New` event is produced by `OrderManager` before calling `submit()` — unchanged from the standard flow except for the REJECT_IF_EMPTY pre-check above
- Stop-IOC and Stop-FOK rejection occurs in `FIXTranslator` (session layer) before encoding a `MatchingCommand`; checks FIX tag 40 (OrdType) against tag 59 (TimeInForce); uses `OrdRejReason=0` (Broker/Exchange Option)

## Data Flow

```mermaid
sequenceDiagram
    participant OM as OrderManager
    participant ME as ClobMatchingEngine

    Note over OM: IOC path
    OM->>ME: submit(IOC order)
    ME->>ME: sweep (standard)
    ME-->>OM: fill events
    OM->>OM: if leavesQty > 0, emit Cancelled

    Note over OM: FOK path
    OM->>ME: computeFillableQty(FOK order)
    ME-->>OM: fillableQty
    alt fillableQty >= order.quantity
        OM->>ME: submit(FOK order)
        ME-->>OM: fill events (fully filled)
    else fillableQty < order.quantity
        OM->>OM: emit Cancelled (no fills)
    end
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| IOC market order, empty book, REJECT_IF_EMPTY | ExecType=Rejected (no preceding New) | Order rejected before matching entry; book is checked first |
| FOK dry-run fails | ExecType=Cancelled (cumQty=0) | Order cannot fill completely; no partial fills allowed |
| Stop-IOC or Stop-FOK combination | ExecType=Rejected at session layer | Stop orders rest; IOC/FOK prohibit resting; incompatible combination |
| Cancel/replace of terminal IOC/FOK | OrderCancelReject (CxlRejReason=0) | Order resolved within submit(); already terminal by the time cancel arrives |

## Open Questions

None
