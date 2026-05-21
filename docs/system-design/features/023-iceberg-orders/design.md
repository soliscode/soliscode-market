# Feature 023 — Iceberg / Hidden Orders: Design

## Summary

Iceberg orders extend the CLOB matching engine to support orders that display only a portion of their total quantity. The matching engine maintains both a displayed clip (which participates in normal price-time matching) and a hidden reserve (which refills the clip when it is fully consumed). The design adds iceberg state to `OrderState`, modifies the matching sweep to handle mid-sweep refills, and updates `BookChanged` generation to exclude hidden quantities.

## Scope

**In scope:**
- Iceberg order state in `OrderState` and `OrderEntry`
- Refill logic in `ClobMatchingEngine.submit()`
- `DISPLAY_FIRST` priority mode (configurable alternative to `SAME_PRIORITY`)
- Minimum display quantity validation (session layer)
- Cancel/replace behavior for iceberg orders (configurable priority rules)
- Market data: displayed-only aggregation in `BookChanged`
- `MatchingCommand` wire format extension (`displayQty` field)
- Stop-limit iceberg activation
- FIX tag 210 (`MaxFloor`) / tag 1138 (`DisplayQty`) support

**Out of scope:**
- Fully hidden orders (zero display quantity, no refill) — a distinct order type not covered here
- Iceberg with random display quantity variation (some exchanges randomize clip size +/-N% to reduce detectability) — future extension
- Iceberg in auction uncrossing calculation (Feature 016 defines auction behavior; iceberg total qty participates in indicative calculations but the detailed interaction is deferred to Feature 016)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Priority on refill | Reset to back of queue (new timestamp) | Universal exchange convention (CME, NYSE, Eurex, LSE); prevents gaming where large hidden orders hold priority indefinitely |
| Display priority rule | Configurable: `SAME_PRIORITY` (default) or `DISPLAY_FIRST` | CME uses same-priority; NASDAQ uses display-first; both have valid use cases |
| Minimum display qty | Per-instrument absolute minimum | Prevents trivially small display sizes that defeat transparency goals |
| Refill trigger | Full consumption only (display qty hits zero) | Standard (CME, Eurex, NYSE); fewer book operations; fewer market data updates; partial fills just decrement in place |
| Applicability | Limit and stop-limit orders only | Natural fit; market/IOC/FOK are immediate and don't rest; stop-limit becomes limit after trigger |
| Cancel/replace: display qty change | Configurable: `RESET` (default) or `PRESERVE` | CME resets on any change; NYSE preserves on reduce-only; config allows both |
| Cancel/replace: hidden qty change | Independently configurable: `RESET` (default) or `PRESERVE` | Separate from display qty setting; reducing reserve is a common operation that may or may not warrant priority reset |
| Market data | Displayed quantity only in BookChanged | Universal exchange behavior; including hidden qty defeats purpose of iceberg |

## Implementation Approach

### Order State Extension

`OrderState` (in `market-matching`) gains three iceberg-related fields:

| Field | Type | Description |
|-------|------|-------------|
| `displayQty` | long | The configured clip size; 0 for non-iceberg orders |
| `hiddenQty` | long | Current hidden reserve; decremented on each refill |
| `isIceberg` | boolean | Convenience flag: `displayQty > 0 && displayQty < totalQty` |

These fields are set when the order is created from the `MatchingCommand` and updated during matching (refill) and cancel/replace.

`OrderEntry` (the resting record in the price-level `ArrayDeque`) does not change structurally. It continues to hold `orderId`, `price`, `quantity`, and `entryTimestamp`. For iceberg orders, the `quantity` field in `OrderEntry` represents only the **displayed** quantity (the current clip). The hidden reserve is tracked in `OrderState`.

### MatchingCommand Extension

This feature adds the `Display quantity` field (8 bytes, `int64`) to the `MatchingCommand` SBE payload. `0` means non-iceberg (regular order); a positive value is the iceberg display clip size.

The canonical consolidated `MatchingCommand` wire layout — combining all base fields with the `Display quantity` contribution from this feature and the `Minimum quantity` contribution from [Feature 024](../024-minimum-quantity-orders/design.md) — is defined in [api-contracts.md §MatchingCommand](../../../system/api-contracts.md#matchingcommand-session-layer--matching-layer). The combined layout is **72 bytes**. This is the single source of truth for all SBE schema generation; implementors must not derive the schema from individual feature design files.

The `TextCodec` adds `dispQty` to the `NewOrder` and `CancelReplace` field mappings (0 for non-iceberg).

### Matching Engine Changes — Refill During Sweep

The core change is in `ClobMatchingEngine.submit()`. When a resting order is fully consumed (its `OrderEntry.quantity` reaches zero during a fill), the engine checks if the order is an iceberg with remaining hidden quantity:

```
after consuming resting order entry:
    if entry.quantity == 0:
        orderState = orderManager.get(entry.orderId)
        if orderState.isIceberg && orderState.hiddenQty > 0:
            // REFILL
            clipSize = min(orderState.displayQty, orderState.hiddenQty)
            orderState.hiddenQty -= clipSize
            entry.quantity = clipSize
            entry.entryTimestamp = clock.next()  // new timestamp → back of queue

            // Remove from current position and re-insert at tail of price level
            removeFromCurrentPosition(entry)
            appendToTailOfPriceLevel(entry.price, entry)

            // The sweep continues — the refilled clip may be consumed next
            // if the aggressive order still has leavesQty and the price crosses
        else:
            // Regular order fully consumed, or iceberg exhausted
            removeFromBook(entry)
            returnToPool(entry)
```

**Key property:** The refill happens within the same `submit()` call. If the aggressive order has remaining quantity and the price still crosses, the newly refilled clip is the next candidate at that price level (it's at the tail, so other orders at the same price are tried first). Multiple refills can occur in a single sweep.

### Matching Engine Changes — DISPLAY_FIRST Mode

In `DISPLAY_FIRST` mode, each price level conceptually has two queues:

1. **Primary queue** — all displayed orders (regular orders + iceberg displayed clips)
2. **Secondary queue** — iceberg hidden reserves only

During matching, the primary queue is fully exhausted before any secondary queue entry is considered.

**Implementation approach:** Rather than maintaining two physical queues per price level (which doubles `ArrayDeque` pool requirements), the engine uses a **two-pass sweep** within each price level:

- **Pass 1:** iterate the `ArrayDeque` and match only entries where `orderState.isIceberg == false` or the entry is the displayed clip of an iceberg. Skip entries that are hidden-reserve markers.
- **Pass 2:** if leavesQty remains and the price still crosses, iterate again and match hidden-reserve entries.

However, in the current design iceberg hidden reserves are **not** in the `ArrayDeque` at all — they live only in `OrderState.hiddenQty`. So `DISPLAY_FIRST` manifests differently:

When a displayed clip is fully consumed and a refill occurs, the refilled clip goes to the **tail of the price level's primary queue**. In `SAME_PRIORITY` mode, this is standard behavior. In `DISPLAY_FIRST` mode, the additional rule is:

> **Before refilling an iceberg clip, check if any other displayed orders remain at this price level. If yes, defer the refill until those orders are consumed (or the aggressive order moves to the next price level).**

This means in `DISPLAY_FIRST` mode, when a clip is consumed:
1. Do NOT immediately refill
2. Mark the order as "pending refill" in `OrderState`
3. Continue matching other displayed orders at this price level
4. After all displayed orders at this price level are exhausted (or the aggressive order runs out of qty), refill all pending iceberg orders at this level
5. If the aggressive order still has qty and the price crosses, match against the refilled clips

This ensures all displayed liquidity at a price is consumed before any hidden iceberg reserve at that price becomes available.

In `SAME_PRIORITY` mode, the refill is immediate (step 1 above refills immediately; the clip goes to the tail, behind other displayed orders that were already in the queue, which naturally gives displayed orders that arrived earlier their priority).

When an aggressive order moves to a second price level while the first level has pending refills already enqueued, the refill events at the first level are processed before the match at the second level begins — refill ordering is strictly FIFO within the matching thread and is not interrupted by cross-level sweeps.

### Session Layer Changes

#### FIX Translation

`FIXTranslator` extracts iceberg display quantity from inbound `NewOrderSingle`:

1. Check for tag 1138 (`DisplayQty`); if present, use as `displayQty`
2. Else check for tag 210 (`MaxFloor`); if present, use as `displayQty`
3. If neither is present, `displayQty = 0` (non-iceberg)

Validation (in `PreTradeValidator` or `FIXTranslator`):
- If `displayQty > 0` and order type is Market, IOC, or FOK → reject (ICE-03)
- If `displayQty > 0` and `displayQty < min-display-qty` for the instrument → reject (ICE-05)
- If `displayQty >= totalQty` → treat as non-iceberg, set `displayQty = 0` (ICE-06)

#### OrderContext Extension

`OrderContext` gains:
- `displayQty` (long) — for echo on `ExecutionReport` via tag 210
- No other changes; `cumQty`, `leavesQty`, `cumNotional` already track total order progress

#### ExecutionReport

- `MaxFloor` (tag 210) is included on `ExecutionReport` for iceberg orders, echoing the configured display quantity
- `LeavesQty` and `CumQty` reflect the total order (displayed + hidden), not just the clip
- No special execution report is generated for refill events

### Market Data Changes

#### BookChanged Generation

`InstrumentProcessor` currently traverses the order book's bid and ask sides to build `BookChanged` snapshots. The traversal aggregates quantity per price level.

With iceberg orders, the aggregation must sum **only displayed quantities**:

```
for each price level:
    aggregateQty = 0
    for each OrderEntry in the level's queue:
        aggregateQty += entry.quantity  // entry.quantity IS the displayed clip
    // hiddenQty is NOT in the queue — it's in OrderState only
    // So the current aggregation logic is already correct
```

**Key insight:** Because `OrderEntry.quantity` represents only the displayed clip (not the hidden reserve), and hidden reserves are tracked separately in `OrderState`, the existing `BookChanged` aggregation code requires **no changes**. The displayed-only behavior is a natural consequence of the data model.

#### Refill and BookChanged

A refill changes the book (a new clip appears, potentially at a different queue position). This triggers a `BookChanged` event via the existing mechanism (any book-changing operation emits a `BookChanged`). The quantity at the price level may appear unchanged (old clip consumed, new clip same size) but the event is still emitted to reflect the book change.

### Stop-Limit Iceberg

When a stop-limit iceberg order's stop price is triggered:

1. `StopList` removes the order
2. `OrderManager` converts it to a resting limit order
3. The first displayed clip (`min(displayQty, totalQty - cumQty)`) is placed in the order book
4. The remaining quantity goes to `OrderState.hiddenQty`
5. From this point, normal iceberg refill behavior applies

While the order is on the stop list, it is stored with its full `totalQty`. The display/hidden split only matters once the order is on the book.

## Data Flow

```mermaid
sequenceDiagram
    participant AGG as Aggressive Order
    participant ME as MatchingEngine
    participant OB as OrderBook (price level)
    participant OS as OrderState
    participant MD as MarketData

    AGG->>ME: submit(aggressiveOrder)
    ME->>OB: match against displayed clip (entry.quantity)
    OB-->>ME: fill (clip consumed, entry.quantity=0)
    ME->>OS: check isIceberg and hiddenQty > 0
    OS-->>ME: yes, hiddenQty=80
    ME->>OS: hiddenQty -= 10 (new clip)
    ME->>OB: remove entry from current position
    ME->>OB: re-insert entry at tail (new timestamp, quantity=10)
    ME->>MD: BookChanged event
    Note over ME: sweep continues if aggressive has leavesQty
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Iceberg on Market/IOC/FOK order | Rejected at session layer with OrdRejReason=0 | These order types don't rest; iceberg is meaningless |
| displayQty < min-display-qty | Rejected at session layer with OrdRejReason=3 | Prevents trivially small display sizes |
| displayQty >= totalQty | Treated as non-iceberg | Entire quantity is displayed; no hidden reserve |
| Cancel/replace new totalQty < cumQty + displayQty | Rejected with CxlRejReason=0 | Cannot reduce below current displayed clip |

## Open Questions

None

## Interaction with Other Features

| Feature | Interaction |
|---------|-------------|
| **001 — CLOB Matching** | Core matching sweep modified for mid-sweep refill; `OrderEntry.quantity` = displayed clip; `DISPLAY_FIRST` adds deferred-refill logic |
| **002 — Order Lifecycle** | `OrderState` extended with `displayQty`, `hiddenQty`, `isIceberg`; lifecycle unchanged (New → Working → Done) |
| **004 — Pre-Trade Checks** | New validation: `displayQty < min-display-qty` rejection; iceberg rejected for Market/IOC/FOK |
| **005 — FIX Session** | `FIXTranslator` extracts tag 210/1138; `ExecutionReportBuilder` echoes tag 210; `OrderContext` gains `displayQty` |
| **006 — Market Data** | No code change needed — `BookChanged` aggregation already uses `OrderEntry.quantity` which is the displayed clip |
| **007 — Stop Order Trigger** | Stop-limit iceberg: on trigger, first clip placed on book; hidden reserve tracked in `OrderState` |
| **009 — Persistence/Recovery** | `OrderState` snapshot must include `displayQty` and `hiddenQty` for correct recovery of iceberg orders |
| **016 — Market Phases/Auctions** | During auction collection, iceberg total qty participates in indicative uncrossing; detailed interaction deferred |
| **024 — Minimum Quantity** | Minimum quantity (per-fill minimum) and iceberg are independent modifiers; both can be active on the same order |

## Configuration Summary

```yaml
market:
  matching:
    iceberg-priority: SAME_PRIORITY          # or DISPLAY_FIRST
    iceberg-display-change-priority: RESET   # or PRESERVE
    iceberg-hidden-change-priority: RESET    # or PRESERVE
    min-display-qty: 1                       # global default
  instruments:
    - symbol: AAPL
      min-display-qty: 100                   # per-instrument override
```

## Allocation Impact

Iceberg orders do not introduce new per-order allocations on the hot path:

- `OrderState` fields (`displayQty`, `hiddenQty`, `isIceberg`) are added to the pre-allocated pool entries
- `OrderEntry` is unchanged; the `quantity` field already exists
- Refill reuses the same `OrderEntry` instance (remove from current position, re-insert at tail — no new allocation)
- The `MatchingCommand` grows by 8 bytes but remains a fixed-size structure on a pre-allocated buffer

The only additional work per refill is: one remove + one insert in the `ArrayDeque` (O(n) remove in the worst case, but typically fast because the consumed entry is at the head of the queue).
