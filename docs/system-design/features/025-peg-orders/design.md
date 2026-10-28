# Feature 025 — Peg Orders: Design

> See [requirements.md](requirements.md) for the rules, acceptance criteria, and configuration this design implements.
> See [../../system/domain-model.md](../../system/domain-model.md) for entity definitions.
> See [../001-clob-matching-engine/design.md](../001-clob-matching-engine/design.md) for the base CLOB design this feature extends.
> See [../007-stop-order-trigger/design.md](../007-stop-order-trigger/design.md) for the `StopList` pattern that `DormantPegList` mirrors.

---

## Summary

Peg orders extend the CLOB matching engine with dynamically repriced limit orders whose effective price tracks a reference derived from the current book state. All repricing is synchronous and single-threaded within `InstrumentProcessor`. Two new structures — `DormantPegList` and four per-type peg index arrays — are added to `InstrumentProcessor` alongside the existing `OrderBook` and `StopList`. A 16-byte extension to `MatchingCommand` carries peg parameters from the session layer to the matching layer. The session layer handles FIX encoding, pre-submission validation, and dormancy-mode checks. The matching layer owns all repricing logic; the session layer never reprices.

---

## Scope

**In scope:**
- `DormantPegList` data structure, memory allocation, and lifecycle
- Per-type peg index arrays (`BID_PEG`, `ASK_PEG`, `MID_PEG`, `MARKET_PEG`) and their maintenance
- Reprice algorithm — trigger detection, cascade depth limit, effective price computation, and book repositioning
- Dormant activation logic — when and how dormant orders enter the book
- Market peg crossing-prevention check
- Midpoint rounding implementation
- Price cap application during repricing
- `OrderState` extension for peg metadata
- `MatchingCommand` extension (16 bytes)
- Session-layer pre-trade validation additions for peg orders
- FIX translation of tags 1094, 211, and 1096
- Cancel/replace on peg and dormant peg orders
- Market phase interaction and HOLD_DORMANT / REJECT modes
- Persistence and recovery of peg metadata and dormant orders

**Out of scope:**
- `BestPriceCache` and `LastTradePriceCache` in the session layer (unchanged by this feature)
- `PriceReference` event handling in the session layer's price-band check (unchanged)
- RFQ path — peg orders are CLOB-only
- Auction uncrossing price computation (Feature 016 owns this)

---

## Derivation Notes

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Dormant peg order tracking structure | B: Dedicated `DormantPegList` class owned by `InstrumentProcessor`, mirroring the `StopList` pattern; pre-allocated; type-keyed sublists (one per peg type) for O(k) activation where k = dormant orders of the affected type only | Mirrors an established pattern with known allocation and concurrency properties; type-keyed sublists avoid scanning all dormant orders on every activation check; consistent with InstrumentProcessor single-owner model |
| Peg order index for reprice identification | B: Pre-allocated per-type index lists — four pre-allocated arrays (one per peg type: BID_PEG, ASK_PEG, MID_PEG, MARKET_PEG) tracking order IDs of resting peg orders; updated on entry, reprice, removal; reprice pass iterates only the relevant type list | O(k) reprice pass over only the affected type; no scanning of the full order book; arrays are pre-allocated and index maintenance is O(1) amortised (append on entry, swap-remove on exit) |
| Dormant activation client notification | A: Silent activation — no additional event sent to the session layer; client observes activation indirectly through subsequent fills; dormant is a sub-state of New with no new FIX OrdStatus value | Avoids introducing a new FIX event type not present in FIX 4.4; keeps the session layer's state model simple; consistent with the domain model's treatment of dormancy as an operational sub-state of New |
| Cancel/replace on dormant peg order | A: Matching layer always returns ExecType=Replace (5) for a successful cancel/replace on a dormant order, same as for a resting order; activation under new parameters is silent | Uniform response semantics regardless of resting/dormant state; clients do not need to distinguish the two; activation remains silent per decision A above |

---

## Implementation Approach

### OrderState Extension

`OrderState` (in `market-matching`) gains five peg-related fields added to the existing pre-allocated pool entries. No additional pool is needed; peg metadata is stored inline.

| Field | Type | Description |
|-------|------|-------------|
| `pegType` | `byte` | 0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG |
| `pegOffset` | `int` | Signed tick offset; 0 = no offset |
| `pegLimitPrice` | `long` | Price cap (fixed-point × 10⁹); 0 = no cap |
| `isDormant` | `boolean` | True when the order is in `DormantPegList` rather than the order book |
| `pegIndexSlot` | `int` | Position of this order's ID in its per-type peg index array; -1 when not in any index (dormant or non-peg) |

Non-peg orders carry `pegType=0`, `pegOffset=0`, `pegLimitPrice=0`, `isDormant=false`, `pegIndexSlot=-1`.

### MatchingCommand Extension

The `MatchingCommand` is extended by 16 bytes as specified in Rule PEG-17. The consolidated total size is 88 bytes.

| Field | Type | Size | Notes |
|-------|------|------|-------|
| Peg type | `uint8` | 1 byte | 0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG |
| Padding | — | 3 bytes | Alignment to 4-byte boundary |
| Peg offset | `int32` | 4 bytes | Signed integer ticks; 0 = no offset |
| Peg limit price (cap) | `int64` | 8 bytes | Fixed-point × 10⁹; 0 = no cap |

Cancel commands do not carry peg fields (peg type = 0, offset = 0, cap = 0). A `CancelReplace` command carries the new peg parameters only if the replace request modifies them; if unchanged, they are set to 0 and the matching layer retains the stored values from `OrderState`.

### DormantPegList

`DormantPegList` is owned by `InstrumentProcessor` and lives on the matching thread. It mirrors the `StopList` pattern in structure and allocation philosophy.

#### DormantEntry

Each dormant peg order in the list is a `DormantEntry`:

| Field | Description |
|-------|-------------|
| `orderId` | Internal order identity |
| `pegType` | The peg type (1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG) |
| `side` | Buy or sell |
| `dormancyReason` | `REFERENCE_UNAVAILABLE` or `CROSSING_PREVENTION` or `NON_CONTINUOUS_PHASE` |

`DormantEntry` objects are drawn from the same pre-allocated pool as `OrderState` (one pool, shared, size = `market.matching.order-pool-size`). No separate dormant pool is needed. A `DormantEntry` does not hold a copy of the full order state — all order fields (price cap, offset, quantity, etc.) remain in `OrderState` keyed by `orderId`. `DormantEntry` is a lightweight index record only.

#### Internal Structure

```
dormantByType: DormantEntry[][4]
    index 0 — BID_PEG dormant orders (one pre-allocated long[] of orderIds, integer size counter)
    index 1 — ASK_PEG dormant orders
    index 2 — MID_PEG dormant orders
    index 3 — MARKET_PEG buy dormant orders + MARKET_PEG sell dormant orders (two sub-arrays)
dormantIndex: LongHashMap<DormantEntry>   // orderId -> DormantEntry for O(1) cancel lookup
```

All arrays are pre-allocated at `InstrumentProcessor` startup. Insertion is O(1) append; removal uses swap-remove (the last element is moved to the vacant slot) to maintain O(1) removal without shifting.

### Per-Type Peg Index Arrays

`InstrumentProcessor` owns four `long[]` arrays (one per peg type) tracking the `orderId` of every resting (non-dormant) peg order of that type currently in the order book. For `MARKET_PEG`, two sub-arrays track buy and sell sides independently.

```
pegIndex: long[][4]
    index 0 — BID_PEG resting order IDs (pre-allocated long[], integer size counter)
    index 1 — ASK_PEG resting order IDs
    index 2 — MID_PEG resting order IDs (both sides)
    index 3a — MARKET_PEG buy resting order IDs
    index 3b — MARKET_PEG sell resting order IDs
```

All arrays are pre-allocated at startup to `market.matching.order-pool-size`. Maintenance:
- **Order placed in book**: append `orderId` to the relevant sub-array; store slot position in `OrderState.pegIndexSlot`.
- **Order repriced or removed**: swap-remove using `pegIndexSlot`; update `pegIndexSlot` of the element moved into the vacated slot.
- **Order moved to dormant**: swap-remove from the index.
- **Dormant order activated**: append to the index.

### Effective Price Computation

The effective price computation is the same for initial placement and for every subsequent reprice. It runs on the matching thread inside `InstrumentProcessor`. No heap allocation occurs.

```
computeEffectivePrice(orderId, bestBid, bestAsk):
    state = orderManager.get(orderId)
    referencePrice = getReferencePrice(state.pegType, state.side, bestBid, bestAsk)
    if referencePrice == ABSENT:
        return ABSENT
    tickSize = instrument.tick          // always the instrument's tick (ADR 046)
    rawPrice = referencePrice + (state.pegOffset * tickSize)
    if state.pegLimitPrice != 0:
        if state.side == BUY:
            rawPrice = min(rawPrice, state.pegLimitPrice)   // cap is a ceiling for buys
        else:
            rawPrice = max(rawPrice, state.pegLimitPrice)   // cap is a floor for sells
    return rawPrice
```

Reference price lookup per type:

| Peg type | Side | Reference price | ABSENT condition |
|----------|------|-----------------|-----------------|
| BID_PEG | Buy | best bid (excluding self if the only bid) | no best bid |
| ASK_PEG | Sell | best ask (excluding self if the only ask) | no best ask |
| MID_PEG | Buy | `floor((bestBid + bestAsk) / 2 / tickSize) * tickSize` | bestBid or bestAsk absent |
| MID_PEG | Sell | `ceil((bestBid + bestAsk) / 2 / tickSize) * tickSize` | bestBid or bestAsk absent |
| MARKET_PEG | Buy | best ask | no best ask, or crossing prevention fires (Rule PEG-11) |
| MARKET_PEG | Sell | best bid | no best bid, or crossing prevention fires (Rule PEG-11) |

The midpoint rounding uses integer arithmetic on fixed-point values (units of `tickSize`):
```
midpointTicks = (bestBid + bestAsk) / (2 * tickSize)
buyMidpoint  = midpointTicks * tickSize                      // floor — rounds toward zero (passive for buys)
sellMidpoint = ((bestBid + bestAsk + (2 * tickSize - 1)) / (2 * tickSize)) * tickSize  // ceiling
```

### Reprice Algorithm

The reprice algorithm runs synchronously within `InstrumentProcessor` after each book-changing operation, before the next command is processed. It does not allocate heap objects.

#### Trigger Detection

After every call to `ClobMatchingEngine.submit()`, `InstrumentProcessor` compares the best bid and best ask before and after the operation:

```
preBestBid  = book.bestBid before operation
preeBestAsk = book.bestAsk before operation
apply operation (new order / fill / cancel / cancel-replace)
postBestBid  = book.bestBid after operation
postBestAsk  = book.bestAsk after operation

bidChanged = (preBestBid != postBestBid)
askChanged = (preBestAsk != postBestAsk)
```

If neither changed, no peg reprice pass is needed (fast path — no iteration over any peg index).

#### Reprice Pass

When `bidChanged` or `askChanged` is true, `InstrumentProcessor` performs the following passes in order:

1. **BID_PEG pass** (if `bidChanged`): iterate `pegIndex[BID_PEG]`, reprice each order.
2. **MID_PEG pass** (if `bidChanged` or `askChanged`): iterate `pegIndex[MID_PEG]`, reprice each order. If both bid and ask changed, this pass runs once (not twice).
3. **ASK_PEG pass** (if `askChanged`): iterate `pegIndex[ASK_PEG]`, reprice each order.
4. **MARKET_PEG buy pass** (if `askChanged`): iterate `pegIndex[MARKET_PEG_BUY]`; for each order, compute effective price and check crossing prevention; if effective price >= best ask, move order to `DormantPegList` (crossing prevention); otherwise reposition.
5. **MARKET_PEG sell pass** (if `bidChanged`): iterate `pegIndex[MARKET_PEG_SELL]`; for each order, compute effective price and check crossing prevention; if effective price <= best bid, move to `DormantPegList`; otherwise reposition.
6. **Dormant activation**: call `dormantPegList.checkActivations(postBestBid, postBestAsk)`.

#### Per-Order Reprice Step

For each peg order encountered during a reprice pass:

```
newPrice = computeEffectivePrice(orderId, currentBestBid, currentBestAsk)

if newPrice == ABSENT:
    // reference disappeared during this reprice; move to dormant
    moveFromBookToDormant(orderId, REFERENCE_UNAVAILABLE)
    return

if newPrice == orderState.currentPrice:
    // price unchanged; no re-queuing (Rule PEG-9)
    return

// reposition in the book
book.remove(orderId)                       // remove from current price level (uses OrderEntry reference in OrderState)
orderEntry.price = newPrice
orderEntry.entryTimestamp = clock.next()   // new timestamp → tail of new level
book.insert(orderEntry)                    // insert at tail of new price level
orderState.currentPrice = newPrice
```

`book.remove()` and `book.insert()` operate on the same `OrderEntry` instance already in the pool — no allocation.

#### Cascade

After the full reprice pass completes, `InstrumentProcessor` checks again whether the best bid or best ask changed as a result of the repositioning. If so, another reprice pass runs. The cascade depth limit (`market.matching.peg.reprice-cascade-depth-limit`, default 8) counts the number of reprice passes triggered by a single book-changing operation.

If the cascade depth limit is reached, any peg orders that would have repriced in the next pass are left at their current price and a WARNING is logged (instrument ID, depth reached, count of orders not yet repriced). They will be repriced on the next book-changing event.

The cascade depth counter resets at the start of each incoming command's processing; it is not shared across commands.

#### Dormant Activation Check

After each book-changing event (including after reprice repositioning), `DormantPegList.checkActivations(bestBid, bestAsk)` is called. For each peg type's dormant sub-array, the check iterates and evaluates whether each order can now rest in the book:

```
for each dormantEntry in dormantByType[pegType]:
    newPrice = computeEffectivePrice(orderId, bestBid, bestAsk)
    if newPrice == ABSENT:
        continue  // still dormant
    if pegType == MARKET_PEG and crossingPrevention(newPrice, side, bestBid, bestAsk):
        continue  // still dormant due to crossing
    // activate
    activateFromDormant(orderId, newPrice)
```

Activation is silent — no event is sent to the session layer. Activation places the order in the book at the tail of its price level with a new timestamp and appends the `orderId` to the relevant peg index array.

After activation, if the activated order changes the best bid or best ask, the cascade counter is incremented and a further reprice pass runs. Activations from `DormantPegList` share the same cascade depth counter as the triggering event's reprice passes.

### DormantPegList Interaction with Market Phases

When `InstrumentProcessor` receives a phase-change command that moves the instrument to a non-continuous phase and `non-continuous-phase-action=HOLD_DORMANT`:

1. All resting peg orders are removed from the book (via `book.remove()`) without generating execution reports.
2. Each removed order is inserted into `DormantPegList` with `dormancyReason=NON_CONTINUOUS_PHASE`.
3. The peg index arrays are cleared.
4. No reprice passes run during non-continuous phases.

When the instrument returns to `CONTINUOUS`, `DormantPegList.checkActivations(bestBid, bestAsk)` is called once. Orders that can activate do so silently per the standard activation path. Orders that remain dormant (reference unavailable, or crossing prevention) stay in `DormantPegList` with updated `dormancyReason` if appropriate.

### Move to/from Dormant — Detailed Steps

#### Book → Dormant

```
book.remove(orderId)                       // remove OrderEntry from book
orderState.isDormant = true
orderState.currentPrice = 0               // price is no longer meaningful
pegIndex[type].swapRemove(pegIndexSlot)   // remove from peg index
orderState.pegIndexSlot = -1
dormantByType[type].append(orderId)
dormantIndex.put(orderId, dormantEntry)
```

No execution report is generated. The order retains all fields in `OrderState`.

#### Dormant → Book (Activation)

```
dormantByType[type].swapRemove(slot)
dormantIndex.remove(orderId)
orderState.isDormant = false
effectivePrice = computeEffectivePrice(orderId, bestBid, bestAsk)
orderEntry.price = effectivePrice
orderEntry.entryTimestamp = clock.next()
book.insert(orderEntry)                    // tail of price level
orderState.currentPrice = effectivePrice
pegIndex[type].append(orderId)
orderState.pegIndexSlot = pegIndex[type].size - 1
```

No execution report is generated (silent activation).

### Cancel/Replace on Peg Orders

#### Resting Peg Order

The matching layer receives a `CancelReplace` command with the new peg parameters (if changed, else 0). Processing:

1. Remove the order from the book.
2. Update `OrderState` fields: quantity, display quantity (if iceberg), peg type, offset, cap — using values from the command (retaining stored values for any zeroed fields).
3. Determine whether any peg parameter changed:
   - If peg type, offset, or cap changed: re-insert at tail of new effective price level with a new timestamp (Rule PEG-14).
   - If only quantity decreased and no peg parameter changed: re-insert at same effective price with original timestamp (PRESERVE_ON_DECREASE_ONLY mode), or new timestamp (RESET_ON_ANY_CHANGE mode).
4. Run a reprice pass (the cancel/replace is a book-changing operation).
5. Emit `ExecType=Replace`.

#### Dormant Peg Order

For a `CancelReplace` targeting a dormant order:

1. Update `OrderState` fields with the new parameters from the command.
2. Do not place the order in the book (it remains dormant).
3. Emit `ExecType=Replace`.
4. Activation under the new parameters occurs on the next `checkActivations` call.

This is decision A: the matching layer returns `ExecType=Replace` for both resting and dormant cancel/replace, with no distinction.

### Session Layer Changes

#### FIX Translation (FIXTranslator)

`FIXTranslator` extracts peg fields from `NewOrderSingle` and `OrderCancelReplaceRequest`:

1. Check for tag 1094 (`PegPriceType`); if absent, `pegType = NONE`.
2. Map `PegPriceType` to internal peg type using the side of the order:
   - PegPriceType=5 + Buy → `BID_PEG`
   - PegPriceType=5 + Sell → `ASK_PEG`
   - PegPriceType=2 → `MID_PEG`
   - PegPriceType=4 → `MARKET_PEG`
   - Any other value → reject with `OrdRejReason=11`
3. Check for tag 211 (`PegOffsetValue`); if absent, `pegOffset = 0`.
4. Check for tag 1096 (`PegLimitPrice`); if absent, `pegLimitPrice = 0`.
5. Echo tags 1094, 211 (if non-zero), and 1096 (if non-zero) on all `ExecutionReport` messages for peg orders.

#### Pre-Trade Validation Additions (PreTradeValidator)

Peg-specific validation is inserted at the following steps in the existing pre-trade validation order. All checks occur at the session layer before any `MatchingCommand` is enqueued.

**Step 1a — Master peg toggle:**
If `market.matching.peg.enabled=false` and `pegType != NONE`, reject with `OrdRejReason=11, Text="Peg orders not enabled"`.

**Step 5a — TimeInForce compatibility:**
If `pegType != NONE` and `TimeInForce` is IOC or FOK, reject with `OrdRejReason=0, Text="Peg orders do not support IOC or FOK"`.

**Step 6a — Order type compatibility:**
If `pegType != NONE` and order type is Market, Stop, or Stop-Limit, reject with `OrdRejReason=11, Text="Peg not supported for this order type"`.

**Step 8a — Enabled peg types:**
If `pegType != NONE` and the peg type is not in the configured `enabled-types` set, reject with `OrdRejReason=11, Text="Peg type not supported on this instrument"`.

**Step 9a — Non-continuous phase check (REJECT mode only):**
If `market.matching.peg.non-continuous-phase-action=REJECT` and the instrument is in a non-continuous phase and `pegType != NONE`, reject with `OrdRejReason=2, Text="Peg orders not permitted in current market phase"`.

**Step 9b — Reference unavailability check (REJECT mode only):**
If `market.matching.peg.unavailable-reference-action=REJECT` and the reference price for the peg type is absent in `BestPriceCache`, reject with `OrdRejReason=2, Text="Reference price unavailable for peg order"`.

**Step 10a — Offset mode check:**
If `pegType != NONE`:
- `NO_OFFSET` mode and `pegOffset != 0`: reject with `OrdRejReason=11, Text="Peg offset not permitted in NO_OFFSET mode"`.
- `POSITIVE_ONLY` mode and `pegOffset < 0`: reject with `OrdRejReason=11, Text="Negative peg offset not permitted in POSITIVE_ONLY mode"`.
- Offset is not a whole-tick multiple: reject with `OrdRejReason=0, Text="Peg offset must be a whole number of ticks"`.

**Step 11a — Price cap validation:**
If `pegType != NONE` and `pegLimitPrice != 0`, validate the price cap using the same tick-size conformance and absolute price bound rules as a regular limit price. Apply the price band check (Feature 004 Rule P-3) to the cap: if the cap falls outside the price band, reject with `OrdRejReason=3`.

**Step 14a — Cancel/replace peg validation (OrderCancelReplaceRequest only):**
Validate the new peg type, offset mode, and price cap under the same rules as new order submission.

#### REJECT Mode Reference Check

In `REJECT` mode, the reference price check uses the `BestPriceCache` already maintained in the session layer (populated from `PriceReference` events from the matching layer). This is a best-effort check: the matching layer may have a more current book state. If the reference is unavailable at session-layer check time but becomes available before the matching layer processes the command, the order activates normally. The reverse (available at session-layer check, absent at matching layer) causes the matching layer to silently place the order in the dormant state as a safe fallback — this is documented in Rule PEG-10.

### Persistence and Recovery

`OrderState` snapshots must include all peg metadata fields: `pegType`, `pegOffset`, `pegLimitPrice`, `isDormant`, and `currentPrice`. `DormantEntry` records are reconstructed from `OrderState.isDormant` during snapshot load — no separate dormant-entry serialization is needed.

On recovery from a snapshot plus command log replay:

1. The order book and all `OrderState` entries are restored.
2. After the book is fully reconstructed, `InstrumentProcessor` runs a full reprice pass over all peg orders to ensure their effective prices are consistent with the recovered book state.
3. Any peg order whose computed effective price differs from its stored `currentPrice` is repositioned (new timestamp, tail of new level). No execution reports are generated for these repricing adjustments.
4. Dormant orders whose reference is now available are activated silently.

---

## Data Flow

### New Peg Order Submission and Initial Placement

```mermaid
sequenceDiagram
    participant SL as Session Layer
    participant IP as InstrumentProcessor
    participant OM as OrderManager
    participant OB as OrderBook
    participant DPL as DormantPegList

    SL->>IP: MatchingCommand (NewOrder, pegType=BID_PEG, pegOffset, pegLimitPrice)
    IP->>OM: createOrder(command) — allocate OrderState from pool, set peg fields
    IP->>IP: computeEffectivePrice(orderId, bestBid, bestAsk)
    alt Reference price available and no crossing violation
        IP->>OB: insert(orderEntry at effectivePrice)
        IP->>IP: append orderId to pegIndex[BID_PEG]
        IP->>IP: reprice pass (bidChanged check)
        IP->>SL: ExecType=New
    else Reference unavailable or crossing prevention
        IP->>DPL: addDormant(orderId, pegType, dormancyReason)
        IP->>SL: ExecType=New (silent — order is dormant sub-state of New)
    end
```

### Reprice Pass After Book-Changing Operation

```mermaid
sequenceDiagram
    participant IP as InstrumentProcessor
    participant ME as ClobMatchingEngine
    participant OB as OrderBook
    participant DPL as DormantPegList

    IP->>ME: submit(command)
    ME-->>IP: fill events
    IP->>IP: compare bestBid/bestAsk before and after
    alt Best bid or ask changed
        loop Each affected peg type index (BID_PEG / MID_PEG / ASK_PEG / MARKET_PEG)
            loop Each resting peg orderId in index
                IP->>IP: computeEffectivePrice(orderId, bestBid, bestAsk)
                alt Price unchanged
                    Note over IP: no action (Rule PEG-9)
                else Reference absent
                    IP->>OB: remove(orderId)
                    IP->>DPL: addDormant(orderId, REFERENCE_UNAVAILABLE)
                else MARKET_PEG crossing violation
                    IP->>OB: remove(orderId)
                    IP->>DPL: addDormant(orderId, CROSSING_PREVENTION)
                else Price changed
                    IP->>OB: remove(orderId) then insert at new price with new timestamp
                end
            end
        end
        IP->>DPL: checkActivations(bestBid, bestAsk)
        DPL-->>IP: activate eligible dormant orders (silent)
        IP->>IP: check if bestBid/bestAsk changed again — cascade if within depth limit
    end
    IP->>IP: emit BookChanged and PriceReference events
```

### Dormant Order Activation

```mermaid
sequenceDiagram
    participant IP as InstrumentProcessor
    participant DPL as DormantPegList
    participant OB as OrderBook

    IP->>DPL: checkActivations(bestBid, bestAsk)
    loop Each dormant peg type sub-array
        loop Each dormant orderId
            DPL->>IP: computeEffectivePrice(orderId, bestBid, bestAsk)
            alt Effective price available and no crossing violation
                DPL->>OB: insert(orderEntry at effectivePrice — tail of level)
                DPL->>IP: update pegIndex[type] — append orderId
                Note over DPL: no event to session layer (silent activation)
            else Still dormant
                Note over DPL: remain in DormantPegList
            end
        end
    end
```

---

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Cascade depth limit reached | Leave remaining peg orders at current price; log WARNING (instrument ID, depth, count deferred) | Mirrors stop-cascade depth limit semantics; deferred orders reprice on the next book-changing event |
| DormantPegList activation finds crossing after spread changed mid-pass | Order remains dormant; checked again on next book-changing event | Defensive: the spread may narrow again within the same cascade pass; one-pass evaluation is sufficient |
| `computeEffectivePrice` returns a negative price (extreme negative offset) | Reject the reprice step; move order to dormant; log WARNING | Prevents insertion of invalid price into the book; the operator should reduce the offset |
| Pool exhaustion (peg order arrives but no `OrderState` slot available) | Reject with `ExecType=Rejected, OrdRejReason=0` per Feature 001 pool-exhaustion policy | Consistent with base CLOB pool-exhaustion policy; peg orders compete for the same pool |
| `pegIndex` array full (more resting peg orders of one type than pool size) | This cannot occur: the peg index arrays are sized to `order-pool-size` and pool exhaustion fires first | No special case needed |
| Cancel/replace on dormant order — new peg type not in enabled set | Reject with `OrderCancelReject, CxlRejReason=0` at session layer (step 14a validation) | Same validation applies to replace as to new order submission |
| Recovery: peg order's stored price inconsistent with recovered book | Silent reprice to new effective price, no execution report | Recovery is deterministic; the repriced position reflects the true book state at recovery time |

---

## Interaction with Other Features

| Feature | Interaction |
|---------|-------------|
| **001 — CLOB Matching Engine** | `ClobMatchingEngine.submit()` is unchanged. Repositioning during reprice uses `book.remove()` and `book.insert()` — the same operations used by cancel/replace. The crossed-book guard fires if a reprice error creates a crossed state; this is a fatal programming error |
| **002 — Order Lifecycle** | Dormant is an operational sub-state of New; no new `OrdStatus` value is introduced. Peg orders follow the standard lifecycle (New → PartiallyFilled → Filled / Cancelled) |
| **004 — Pre-Trade Checks** | Six new validation steps (1a, 5a, 6a, 8a, 9a–9b, 10a, 11a, 14a) inserted into the existing validation order as described above |
| **005 — FIX Session** | `FIXTranslator` extracts tags 1094, 211, 1096. `ExecutionReportBuilder` echoes these tags. `OrderContext` gains `pegType`, `pegOffset`, `pegLimitPrice` for report construction |
| **006 — Market Data** | Peg orders appear in `BookChanged` at their current effective price, indistinguishable from regular limit orders. No change to the `BookChanged` aggregation path |
| **007 — Stop Order Trigger** | No interaction: stop orders are incompatible with peg orders (Rule PEG-5). The `StopList.checkTriggers()` call in `InstrumentProcessor` runs before the peg reprice pass; the two passes are independent |
| **008 — Cancel-on-Disconnect** | `CancelAll` iterates `OrderManager` and cancels all orders, including those in `DormantPegList`. Dormant peg orders are cancelled with `ExecType=Cancelled, LeavesQty=0` |
| **009 — Persistence/Recovery** | `OrderState` snapshot must include `pegType`, `pegOffset`, `pegLimitPrice`, `isDormant`, `currentPrice`. Recovery performs a silent full-reprice pass after book reconstruction |
| **016 — Market Phases/Auctions** | Phase transitions invoke the HOLD_DORMANT or REJECT path in `InstrumentProcessor` as described above. During auction uncrossing, resting peg orders participate at their current effective price; no repricing occurs during the frozen phase |
| **023 — Iceberg Orders** | A peg-iceberg order's displayed clip is repositioned on reprice; the hidden reserve follows. On reprice, `OrderEntry.quantity` (displayed clip) is updated if needed; `OrderState.hiddenQty` is unchanged. The `BookChanged` aggregation continues to use `OrderEntry.quantity` only, unchanged |
| **024 — Minimum Quantity Orders** | A peg order may carry a `MinQty` constraint. `MinQty` is stored in `OrderState` and evaluated at match time per Feature 024 rules; repricing does not affect `MinQty` evaluation |

---

## Allocation Impact

All peg-related structures on the hot path are pre-allocated:

- `OrderState` peg fields (`pegType`, `pegOffset`, `pegLimitPrice`, `isDormant`, `pegIndexSlot`, `currentPrice`) are added inline to the existing `OrderState` pool entries. No new pool.
- `DormantEntry` is drawn from the same pool as `OrderState`.
- Peg index arrays (`long[][]`, fixed size = `order-pool-size`) are allocated once at `InstrumentProcessor` startup.
- `DormantPegList` internal arrays are allocated once at startup.
- `computeEffectivePrice` operates on stack-allocated primitives only.
- Reprice repositioning reuses the existing `OrderEntry` instance: `book.remove()` then `book.insert()` — same as cancel/replace, no new `OrderEntry` allocated.

The reprice pass and activation check are O(k) where k is the number of resting (or dormant) peg orders of the affected type. In typical deployments k is small (tens to low hundreds); no O(N-book) scan is ever needed.

---

## Configuration Summary

```yaml
market:
  matching:
    peg:
      enabled: false
      enabled-types: BID_PEG,ASK_PEG,MID_PEG,MARKET_PEG
      offset-mode: NO_OFFSET                  # NO_OFFSET | POSITIVE_ONLY | ANY_OFFSET
      unavailable-reference-action: ACCEPT_AND_HOLD   # ACCEPT_AND_HOLD | REJECT
      non-continuous-phase-action: HOLD_DORMANT        # HOLD_DORMANT | REJECT
      reprice-cascade-depth-limit: 8
  instruments:
    - symbol: AAPL
      peg:
        enabled-types: BID_PEG,ASK_PEG        # per-instrument override
```

---

## Open Questions

None
