# Feature Implementation Design: 024 — Minimum Quantity Orders

> Source: docs/system-design/features/024-minimum-quantity-orders/
> Status: Requirements complete.

---

## Summary

MinQty (FIX tag 110) is a per-fill quantity constraint on resting and aggressive limit orders. It does not introduce a new order type, a new data store, or a new queue; it is a single `long` field added to three pre-existing structures (`OrderEntry`, `StopEntry`, `MutableMatchingCommand`) and a two-branch skip check inserted at the top of the `ClobMatchingEngine.sweep()` loop. Pre-trade validation gains two new checks after the existing quantity rules. The SBE `MatchingCommand` schema already includes `minQuantity` at offset 57 (confirmed in `serialization.md` §1.2 and `framework-patterns.md` §2); this feature makes the matching engine and session layer use that field rather than ignoring it.

When `market.matching.min-fill-qty.enabled=false` (default), all orders encode `minQuantity=0` and both branches in the skip check are always false — the CPU branch predictor eliminates any performance impact and no behavioural change occurs. The feature is therefore safe to deploy before the toggle is activated.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-matching` | Modified | `ClobMatchingEngine`: skip check in sweep loop; `OrderEntry`: `minQty` field already present (no addition needed); `StopEntry`: add `minQty` field; `MutableMatchingCommand.fromStopEntry()`: propagate `minQty` |
| `market-session` | Modified | `FIXTranslator`: `extractMinQty()` already called in `translateNewOrder()` and `translateCancelReplace()`; gate on feature toggle; `PreTradeValidator`: two new validation steps after Q-3 |
| `market-app` | Modified | `MarketProperties`: add `MinFillQty` nested record; `MarketConfigValidator`: validate toggle-dependent invariants |

No changes to `market-api`, `market-transport`, `market-sequencer`, `market-rfq`, `market-marketdata`, or `market-audit`.

---

## SBE Wire Format Changes

**No schema changes are required.** The `MatchingCommand` SBE schema (`templateId=1`, 72 bytes) already defines:

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 57 | 8 | `minQuantity` | int64 |

This field was included in the consolidated layout defined in `serialization.md` §1.2 and `api-contracts.md §MatchingCommand`. When the feature is disabled, the session layer encodes `minQuantity=0`; the matching layer treats `0` as "no constraint" and the two skip branches are never taken. This strategy (always encode, gate by value) is explicitly endorsed by `design.md §MatchingCommand SBE Schema Addition`.

The `MatchingEvent` schema is unchanged — fills below the MinQty threshold simply do not happen; no new event type or field is needed to communicate a skip.

---

## New Classes

No new classes are required. All changes are additions to existing classes.

---

## Modified Classes

### `ClobMatchingEngine` (`com.soliscode.market.matching`)

**Change:** Insert a two-branch skip check at the start of the resting-order loop body in `sweep()`.

The check is placed after the SMP check (SMP is always evaluated first, per AC-MQ-22 and `design.md §Edge Cases`) and before the fill is computed. The canonical logic:

```java
// Inside sweep() per-resting-order loop, after SMP check:
long fillQty = Math.min(aggressive.leavesQty(), resting.quantity());
if (aggressive.minQty() > 0 && fillQty < aggressive.minQty()) continue;  // MQ-4
if (resting.minQty()    > 0 && fillQty < resting.minQty())    continue;  // MQ-3
// MQ-5 is automatically enforced: both checks must pass
// proceed with fill at fillQty
```

When `minFillQtyEnabled=false`, `ClobMatchingEngine` is constructed with a flag that short-circuits both branches unconditionally so the JIT can eliminate the dead code entirely. Alternatively, since all orders encode `minQuantity=0` when disabled, both `aggressive.minQty() > 0` and `resting.minQty() > 0` are always false with no constructor flag needed — the branch predictor handles this correctly.

**Skipped orders retain position** — a `continue` to the next `resting` iteration leaves the `OrderEntry` untouched in its `ArrayDeque`. No removal, no requeue.

**FOK dry-run (`computeFillableQty()`):** The FOK dry-run traversal must mirror the live sweep exactly (established pattern from Feature 001). Because market and FOK orders with `MinQty > 0` are rejected at pre-trade (Rule MQ-9), the dry-run never encounters an aggressive order with `minQty > 0`. Resting orders with `minQty > 0` may be present, however; the dry-run must skip them using the same `resting.minQty() > 0 && fillQty < resting.minQty()` check so that the fillable quantity estimate is accurate.

**Auction uncrossing (Rule MQ-12):** The auction uncrossing path (Feature 016, via `AuctionUncrosser` or equivalent) invokes its own fill loop that is separate from `ClobMatchingEngine.sweep()`. No MinQty skip check is added to that path. Resting orders with `minQty > 0` participate in uncrossing fills as normal limit orders — their `minQty` field is present but not consulted during the uncrossing phase.

**IOC residual cancellation (Rule MQ-9 / MQ-14):** After the sweep of an IOC order completes, any `leavesQty > 0` is cancelled by the existing IOC residual path in `OrderManager`. The MinQty constraint is irrelevant here: the sweep already skipped ineligible resting orders and filled eligible ones; the residual cancellation logic is unchanged.

### `OrderEntry` (`com.soliscode.market.matching`)

**No field addition required.** The `market-matching.md` §5.9 class design already includes:

```java
private long minQty;  // minimum fill quantity; 0 = not specified
```

**Changes needed:**
- `reset()`: ensure `minQty` is zeroed (it must already be reset to avoid stale values from pool reuse).
- `minQty()` accessor: confirm it exists; add if absent.
- `setMinQty(long v)`: add if absent.
- Population path in `ClobMatchingEngine` when inserting a resting order: set `entry.setMinQty(command.minQuantity())`.
- `CANCEL_REPLACE` in `OrderManager`: when re-inserting the order after a replace, propagate the (potentially updated) `minQty` from the replace command into the new `OrderEntry`. The cancel-replace priority decision (Rule MQ-8) is evaluated in `OrderManager.processCancelReplace()`:

  | Mode | MinQty change | Priority |
  |------|---------------|----------|
  | `RESET_ON_ANY_CHANGE` | Any MinQty change | Re-insert at tail |
  | `PRESERVE_ON_DECREASE_ONLY` | MinQty decreases or unchanged | Preserve queue position (same `entryNanos`) |
  | `PRESERVE_ON_DECREASE_ONLY` | MinQty increases | Re-insert at tail (new `entryNanos`) |

  For the `PRESERVE_ON_DECREASE_ONLY` evaluation, "decrease" means `newMinQty < oldMinQty`. The `oldMinQty` is read from the existing `OrderEntry` before removal. After a MinQty-only replace, if `newMinQty <= oldMinQty`, the order is re-inserted at the **same price level** with the **original `entryNanos`** (position-preserving). If `newMinQty > oldMinQty`, it is re-inserted at the tail with a fresh `entryNanos`.

### `StopEntry` (`com.soliscode.market.matching`)

**Change:** Add `long minQty` field.

```java
// Added field:
private long minQty;  // carried into synthetic MatchingCommand on trigger; 0 = not specified
```

`StopEntry` must carry `minQty` so that when a stop triggers and `MutableMatchingCommand.fromStopEntry()` constructs the synthetic `NEW_ORDER` command, the MinQty constraint is preserved. For stop orders that convert to market orders on trigger (i.e., plain Stop orders, not Stop-Limit), Rule MQ-9 states MinQty is not applicable — `fromStopEntry()` must set `minQuantity=0` when the triggered order type is `MARKET`. For Stop-Limit orders, `fromStopEntry()` sets `minQuantity=entry.minQty()`.

**Population path:** When `StopList.add(StopEntry)` is called for a new stop/stop-limit order, `StopEntry.minQty` is set from `command.minQuantity()`.

**`reset()`:** `minQty` must be zeroed in `StopEntry.reset()`.

### `MutableMatchingCommand` (`com.soliscode.market.matching`)

**Change:** Update `fromStopEntry()` to propagate `minQty` conditionally.

```java
public void fromStopEntry(StopEntry entry) {
    // ... existing fields ...
    if (entry.orderType() == OrderType.STOP.wireValue()) {
        this.orderType   = OrderType.MARKET.wireValue();
        this.price       = 0;
        this.minQuantity = 0;  // market order: MinQty not applicable (Rule MQ-9)
    } else {  // STOP_LIMIT
        this.orderType   = OrderType.LIMIT.wireValue();
        this.price       = entry.limitPrice();
        this.minQuantity = entry.minQty();  // preserved for limit order matching
    }
    this.stopPrice = 0;
}
```

The field `minQuantity` is already declared in `MutableMatchingCommand` per `market-matching.md` §5.12.

### `PreTradeValidator` (`com.soliscode.market.session`)

**Change:** Add two new validation steps after step 19 (Lot-size conformance), forming steps 20 and 21.

The existing validation order in `market-session.md` §5.4 has 19 steps. Steps 20 and 21 are appended:

| Step | Rule | Check | Rejection |
|------|------|-------|-----------|
| 20 | MQ-7a | `minFillQtyEnabled && minQty > orderQty` | `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"` |
| 21 | MQ-7b | `minFillQtyEnabled && minQty != 0 && (orderType == MARKET || orderType == FOK)` | `OrdRejReason=0`, `Text="MinQty not supported for market orders"` or `"MinQty not supported for FOK orders"` |

Note: Rule MQ-7 also calls for rejection when `minQty < 1` (explicit 0 or negative provided). However, in the existing design, `extractMinQty()` returns 0 when the tag is absent (treated as "no constraint"), so only an explicitly-provided value of 0 or negative would trigger this path. Step 20 covers `minQty > orderQty`; an additional guard for `minQty < 1` (when the tag is explicitly set to ≤ 0) should be added as a sub-check within step 20:
- If `minFillQtyEnabled && tag 110 is present && minQty < 1`: reject with `OrdRejReason=0`, `Text="MinQty must be >= 1"`.

**Cancel/replace validation (Rule MQ-8):** `PreTradeValidator` also validates `MinQty` on `OrderCancelReplaceRequest`. The same MQ-7 checks apply against the new `OrderQty`. On failure: `OrderCancelReject` with `CxlRejReason=0`. This validation is triggered through the existing `translateCancelReplace()` path in `FIXTranslator`.

**Constructor:** `PreTradeValidator` receives the `minFillQtyEnabled` boolean as a constructor parameter (injected by `market-app`). It does not read config directly (annotation-free constraint).

```java
public PreTradeValidator(
    InstrumentRegistry instrumentRegistry,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    MarketStateManager marketStateManager,
    boolean minFillQtyEnabled          // new parameter
) { ... }
```

### `FIXTranslator` (`com.soliscode.market.session`)

**Change:** Gate `extractMinQty()` on the feature toggle.

Per `market-session.md` §5.3, `FIXTranslator.translateNewOrder()` already calls `.minQuantity(extractMinQty(nos))`. When `minFillQtyEnabled=false`, `extractMinQty()` must return `0` regardless of whether FIX tag 110 is present in the message. This ensures the field is always encoded as 0 in `MatchingCommand` when the feature is disabled.

Similarly, `translateCancelReplace()` must call `extractMinQty()` gated by the same flag when populating the replace command. The extracted value is also passed to `PreTradeValidator` for the cancel/replace MinQty validation.

`FIXTranslator` receives `minFillQtyEnabled` as a constructor parameter.

### `MarketProperties` (`com.soliscode.market.app`)

**Change:** Add `MinFillQty` nested record.

```java
@ConfigurationProperties(prefix = "market")
public record MarketProperties(
    // ... existing fields ...
    MinFillQty minFillQty
) {
    public record MinFillQty(boolean enabled) {
        public MinFillQty { /* default: enabled=false */ }
    }
}
```

Config key: `market.matching.min-fill-qty.enabled` (boolean, default `false`).

### `MarketConfigValidator` (`com.soliscode.market.app`)

**Change:** No new constraint checks are strictly required for the toggle alone. However, a documentation note: if `min-fill-qty.enabled=true`, the validator should log a startup info message confirming the feature is active. No fail-fast condition is needed for the boolean toggle itself.

---

## Data Flow

### New Order (Feature Enabled)

```
FIX NewOrderSingle (tag 110 present)
  |
  v
FIXTranslator.translateNewOrder()
  extractMinQty(nos)          -- reads tag 110; returns 0 if absent
  PreTradeValidator.validate()
    step 20: minQty <= orderQty check
    step 21: no Market/FOK order type check
  commandBuilder.minQuantity(minQty)
  MatchingCommand.minQuantity = N   (or 0 if feature disabled)
  |
  v
[sequencer -- unchanged]
  |
  v
InstrumentProcessor.processCommand()
  OrderManager.process(NEW_ORDER)
    OrderState.claim() from pool
    OrderEntry.claim() from pool
    entry.setMinQty(command.minQuantity())   -- set on pool checkout
    ClobMatchingEngine.submit()
      sweep():
        for each resting OrderEntry:
          fillQty = min(aggressive.leavesQty, resting.quantity)
          if aggressive.minQty > 0 && fillQty < aggressive.minQty: continue [skip]
          if resting.minQty   > 0 && fillQty < resting.minQty:   continue [skip]
          fill at fillQty
          emit ExecType=PartialFill or Fill for both sides
      if aggressive.leavesQty > 0: rest in book (Limit) or cancel residual (IOC)
```

### Stop-Limit Order with MinQty

```
NEW_ORDER (Stop-Limit, minQty=N)
  |
  StopList.add(StopEntry)
    stopEntry.setMinQty(N)              -- preserved in stop list
  emit ExecType=New
  |
  [later, on fill: checkTriggers()]
  StopEntry triggered
  MutableMatchingCommand.fromStopEntry(entry)
    minQuantity = entry.minQty()        -- STOP_LIMIT: carry minQty
  ClobMatchingEngine.submit(syntheticCmd)
    -- MinQty constraint applied normally in sweep()
```

### Cancel/Replace with MinQty Change

```
FIX OrderCancelReplaceRequest (tag 110 present)
  |
  FIXTranslator.translateCancelReplace()
    extractMinQty(ocr)
    PreTradeValidator.validate() -- MQ-7 checks against new OrderQty
  MatchingCommand (CANCEL_REPLACE, minQuantity=newMinQty)
  |
  OrderManager.processCancelReplace()
    oldMinQty = existingEntry.minQty()
    remove old OrderEntry from book
    if PRESERVE_ON_DECREASE_ONLY && newMinQty <= oldMinQty:
      re-insert with original entryNanos  (position preserved)
    else:
      re-insert with System.nanoTime()    (tail of queue)
    emit ExecType=Replace
```

---

## Configuration

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.matching.min-fill-qty.enabled` | boolean | `false` | Enable MinQty support. When false, tag 110 is silently ignored and minQuantity=0 in all commands. |

This property is read by `MarketProperties.MinFillQty` and injected into `FIXTranslator` and `PreTradeValidator` at construction by `market-app`.

---

## Error Handling

All rejections use existing FIX message paths — no new FIX message types are required.

| Condition | Rule | FIX Response |
|-----------|------|-------------|
| `MinQty > OrderQty` | MQ-7 | `ExecutionReport` `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"` |
| `MinQty` explicitly provided as `<= 0` | MQ-7 | `ExecutionReport` `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty must be >= 1"` |
| Market order with `MinQty > 0` | MQ-9 | `ExecutionReport` `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty not supported for market orders"` |
| FOK order with `MinQty > 0` | MQ-9 | `ExecutionReport` `ExecType=Rejected`, `OrdRejReason=0`, `Text="MinQty not supported for FOK orders"` |
| Cancel/replace sets `MinQty > new OrderQty` | MQ-8 | `OrderCancelReject` `CxlRejReason=0` |
| Feature disabled; order has tag 110 | MQ-2 | Silently ignored; order accepted as standard limit order |
| Resting/aggressive order skipped due to MinQty | MQ-3/4 | No event; sweep continues to next eligible resting order |

**No new `OrdRejReason` values are introduced.** All rejections use the existing `OrdRejReason=0` (Other) with a descriptive `Text` field, consistent with the pattern established in `design.md §Error Handling`.

---

## Acceptance Criteria Mapping

| AC | Criterion | Implementation Path |
|----|-----------|---------------------|
| AC-MQ-01 | Feature disabled: MinQty ignored | `extractMinQty()` returns 0 when disabled; `minQuantity=0` in command; both skip branches false |
| AC-MQ-02 | Resting MinQty=100; aggressive leavesQty=50 → skip | `fillQty=50 < resting.minQty=100` → `continue` |
| AC-MQ-03 | Resting MinQty=100; aggressive leavesQty=100 → fill 100 | `fillQty=100 >= 100` → fill |
| AC-MQ-04 | Resting MinQty=100; aggressive leavesQty=200, resting leavesQty=150 → fill 150 | `fillQty=150 >= 100` → fill |
| AC-MQ-05 | Aggressive MinQty=100; resting leavesQty=50 → skip | `fillQty=50 < aggressive.minQty=100` → `continue` |
| AC-MQ-06 | Aggressive MinQty=100; resting leavesQty=200 → fill at min(aggressive.leavesQty, 200) | `fillQty >= 100` → fill |
| AC-MQ-07 | Both MinQty; fillQty satisfies both → fill | Both `continue` conditions false → fill |
| AC-MQ-08 | Both MinQty; fillQty satisfies one but not other → skip | Either `continue` condition true → skip |
| AC-MQ-09 | Multi-level sweep: resting orders below MinQty skipped; eligible orders at worse prices fill | `continue` advances loop to next `OrderEntry` in FIFO, or next price level via `forEachLevel` |
| AC-MQ-10 | Partial fill reduces leavesQty below MinQty; order remains resting | Existing IOC/Limit residual handling unchanged; no auto-cancel for MinQty constraint |
| AC-MQ-11 | MinQty > OrderQty → rejected | `PreTradeValidator` step 20 |
| AC-MQ-12 | Market order with MinQty → rejected | `PreTradeValidator` step 21 |
| AC-MQ-13 | FOK order with MinQty → rejected | `PreTradeValidator` step 21 |
| AC-MQ-14 | IOC with MinQty: eligible fills produced; ineligible skipped; remainder cancelled | Skip check in sweep; existing IOC residual cancel unchanged |
| AC-MQ-15 | Cancel/replace reduces MinQty (`PRESERVE_ON_DECREASE_ONLY`): position preserved | `newMinQty <= oldMinQty` path uses original `entryNanos` |
| AC-MQ-16 | Cancel/replace increases MinQty (`PRESERVE_ON_DECREASE_ONLY`): re-inserted at tail | `newMinQty > oldMinQty` path uses fresh `entryNanos` |
| AC-MQ-17 | Cancel/replace reduces MinQty to 0: order becomes normal limit order | `newMinQty=0` → both skip branches always false; effectively no constraint |
| AC-MQ-18 | Auction uncrossing: MinQty ignored | Uncrossing path does not call `ClobMatchingEngine.sweep()`; no skip check applied |
| AC-MQ-19 | After auction, resting orders with MinQty resume MinQty-constrained matching | `OrderEntry.minQty` field retained; `sweep()` re-applies checks when CONTINUOUS resumes |
| AC-MQ-20 | Stop-limit with MinQty: applied after trigger | `StopEntry.minQty` → `MutableMatchingCommand.minQuantity` → `sweep()` applies check |
| AC-MQ-21 | MinQty not visible in market data | `BookChanged` carries price+quantity aggregates only; `OrderEntry.minQty` is never read in `depthSnapshot()` |
| AC-MQ-22 | SMP evaluated before MinQty | SMP check precedes MinQty check in `sweep()` loop body |
| AC-MQ-23 | Skipped resting order retains queue position | `continue` skips fill logic; no removal or requeue of resting `OrderEntry` |
| AC-MQ-24 | MinQty field added to MatchingCommand SBE schema | Already present at offset 57 in `serialization.md` §1.2; confirmed by `market-session.md` §5.3 |
| AC-MQ-25 | `ClobMatchingEngine.sweepOppositeBook` (MQ-4 branch) | The aggressive-side check is per-fill (not per-order); the inner sweep loop continues to the next resting candidate at the same price level, and each candidate's `min(remaining, restingQty)` is independently compared against the aggressor's `minQuantity()` |
| AC-MQ-26 | `ClobMatchingEngine.sweepOppositeBook` (MQ-3 branch) | `if (resting.minQty() > 0 && fillQty < resting.minQty()) continue;` skips that candidate; the aggressor's residual returns from `sweepOppositeBook` and is rested via `restOrder` |

---

## Concurrency Notes

No concurrency concerns are introduced by this feature. The following applies:

- **Matching thread (T5):** All MinQty checks occur inside `ClobMatchingEngine.sweep()`, which runs exclusively on the matching thread that owns the instrument. `OrderEntry.minQty` and `StopEntry.minQty` are written once on pool checkout and read during sweep — both operations on the same thread. No synchronization is needed.

- **Session thread (T1):** `extractMinQty()` and `PreTradeValidator` steps 20–21 execute on the session thread. `FIXTranslator` and `PreTradeValidator` are per-session (not shared across sessions). The `minFillQtyEnabled` boolean is read-only after construction. No synchronization is needed.

- **`OrderEntry` pool reuse:** `OrderEntry.reset()` must zero `minQty`. This is the same pattern already followed by `displayQty` and all other fields. A missed reset would carry stale `minQty` values across pool-reuse cycles, producing incorrect skip behaviour. This is the primary correctness risk of this feature.

- **`StopEntry` pool reuse:** Same pattern — `StopEntry.reset()` must zero `minQty`.

- **Allocation impact:** Zero additional allocations on the matching thread. `minQty` is a primitive `long` field on already-pooled `OrderEntry` and `StopEntry`. The skip check is a comparison of two `long` values. No objects are created per order.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 001 — CLOB Matching Engine | `ClobMatchingEngine.sweep()` is the primary modification site. The FOK dry-run (`computeFillableQty()`) must also mirror the MinQty skip check to preserve the FOK correctness guarantee (dry-run agrees with live sweep). |
| 004 — Pre-Trade Checks | `PreTradeValidator` gains steps 20–21. The existing step ordering (Q-1 through Q-3 for quantity checks, steps 17–19) is preserved; MinQty steps follow lot-size conformance. |
| 016 — Market Phases/Auctions | The auction uncrossing path must NOT apply the MinQty skip check (Rule MQ-12). This is enforced by the fact that auction uncrossing does not use `ClobMatchingEngine.sweep()`. |
| 023 — Iceberg Orders | Both features store independent fields in `OrderEntry` (`displayQty` and `minQty`). The MinQty check uses the full `leavesQty` (not `displayQty`), per `design.md §Iceberg × MinQty Interaction Detail`. No interaction in the sweep loop: iceberg replenishment runs after a fill is committed; MinQty check runs before the fill is committed. |
