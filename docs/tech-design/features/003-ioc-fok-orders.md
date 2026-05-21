# Feature Implementation Design: 003 — IOC and FOK Orders

> Source: docs/system-design/features/003-ioc-fok-orders/
> Status: Design complete (requirements and design.md finalised; implementation pending)

---

## Summary

IOC (Immediate-or-Cancel) and FOK (Fill-or-Kill) are time-in-force qualifiers that modify how an order's residual is handled after a `submit()` call. Both order types are resolved entirely within a single `submit()` call: no residual ever rests in the book. IOC cancels any unfilled residual after the multi-level sweep; FOK performs a read-only dry-run (`computeFillableQty()`) before committing any fills — if the dry-run determines the order cannot fill completely, the order is cancelled without any fills.

This feature adds behaviour to two existing classes (`OrderManager` in `market-matching` and `FIXTranslator` in `market-session`) and introduces one pre-allocated scratch array field on `ClobMatchingEngine`. No new SBE fields, no new modules, and no new configuration keys are required; all configuration governing IOC/FOK behaviour was established in Feature 001.

---

## Affected Modules

| Module | Impact | Description |
|--------|--------|-------------|
| `market-matching` | Modified | `OrderManager.process()` gains IOC residual-cancel and FOK dry-run logic; `ClobMatchingEngine` gains the pre-allocated `fokCancelRestingScratch` array |
| `market-session` | Modified | `FIXTranslator.translateNewOrder()` gains the Stop-IOC / Stop-FOK rejection guard |
| `market-api` | No change | `OrderType` enum already includes `IOC` (wire code 2) and `FOK` (wire code 3); `ExecType` enum already includes `CANCELLED` (3) and `REJECTED` (4) |
| `market-app` | No change | No new wiring, no new config keys, no new validator rules |

---

## SBE Wire Format Changes

No SBE schema changes are required. All fields carried in the existing 72-byte `MatchingCommand` (templateId=1) schema are sufficient:

| Field | Wire Code | Relevance to Feature 003 |
|-------|-----------|--------------------------|
| `orderType` | 2=IOC, 3=FOK | Discriminates the IOC / FOK path in `OrderManager.process()` |
| `accountId` | int32 | SMP detection during FOK dry-run (ACCOUNT key mode) |
| `firmId` | int32 | SMP detection during FOK dry-run (FIRM key mode) |
| `price` | int64 | Limit-price filter applied during FOK `computeFillableQty()` |
| `quantity` | int64 | Target quantity compared against `fillableQty` for FOK pass/fail |

The existing `MatchingEvent` (templateId=2) `execType` field covers all required report types: `NEW` (0), `PARTIAL_FILL` (1), `FILL` (2), `CANCELLED` (3), `REJECTED` (4).

---

## New Classes

No new classes are introduced by this feature. All logic fits within existing classes.

---

## Modified Classes

### `ClobMatchingEngine` (`com.soliscode.market.matching`)

**Changes:**

**New field — `fokCancelRestingScratch`:**

```java
// Pre-allocated scratch array for CANCEL_RESTING + FOK path.
// Sized to market.matching.order-state-pool-size (upper bound on resting orders).
// Index reset to 0 at the start of each computeFillableQty() call.
// Populated with orderId of each same-account resting order encountered during dry-run.
// Consulted by submit() live sweep to cancel those orders before filling from others.
private final long[] fokCancelRestingScratch;
private int          fokCancelRestingScratchLen;
```

This array is allocated once at construction and never reallocated. Its length equals `market.matching.order-state-pool-size`, ensuring it can never overflow regardless of instrument concentration. No heap allocation occurs on the matching thread.

**Modified method — `computeFillableQty(MatchingCommand command)`:**

This method was declared on the `MatchingEngine` interface in Feature 001 but its body was not specified. This feature provides the complete specification:

```java
long computeFillableQty(MatchingCommand command)
```

- Resets `fokCancelRestingScratch` index to 0.
- Iterates the opposite-side book in price-time priority order using the same index-based cursor as the live sweep (no `Iterator` allocation).
- For each candidate `OrderEntry`, applies three filters in order:
  1. **Limit-price filter:** skip if `command.orderType() == IOC/FOK-LIMIT` and the candidate price does not cross `command.price()`. Not applied for market orders.
  2. **Price-collar filter:** skip if `priceProtection == COLLAR` and a fill at this price would breach the collar band. Only applicable when `command.orderType()` is a market-variant. The collar reference price is captured once before the loop begins and held constant for both the dry-run and the subsequent live sweep.
  3. **SMP filter** (see table below):

| `smpMode` | Treatment of same-account candidate |
|-----------|--------------------------------------|
| `NONE` | Count normally |
| `CANCEL_AGGRESSIVE` | Return `fillableQty = 0` immediately (early exit); scratch not populated |
| `CANCEL_RESTING` | Record candidate's `orderId` in `fokCancelRestingScratch`; exclude from `fillableQty`; continue |
| `CANCEL_BOTH` | Return `fillableQty = 0` immediately (early exit); scratch not populated |

- Accumulates `fillableQty += min(candidate.leavesQty, incoming.remainingUnfilled)` for each passing candidate.
- Returns when `fillableQty >= command.quantity()` (early exit — sufficient to pass) or the eligible book is exhausted.

The method produces no fills and has no side effects on `OrderBook`, `OrderState`, or `resultList`.

---

### `OrderManager` (`com.soliscode.market.matching`)

**Changes to `process(MatchingCommand command, ClobMatchingEngine engine, StopList stopList)`:**

The existing method gains two new code paths branching on `command.orderType()`.

**IOC path (orderType == 2):**

Before calling `engine.submit(command)`:

1. `REJECT_IF_EMPTY` pre-check: if `noLiquidityMode == REJECT_IF_EMPTY` and the opposite book is completely empty, emit `ExecType=REJECTED` with `OrdRejReason=0` and return without emitting `ExecType=NEW` or calling `submit()`.

After calling `engine.submit(command)` and processing all fill events:

2. If `orderState.leavesQty > 0`, emit `ExecType=CANCELLED` (cumQty = total filled, leavesQty = residual). Set `orderState.status = CANCELLED`. Release `OrderState` back to pool.

If `leavesQty == 0` after the sweep, the order ends normally with `ExecType=FILL` — no `ExecType=CANCELLED` is emitted.

**FOK path (orderType == 3):**

1. `REJECT_IF_EMPTY` pre-check: same check as IOC path above. Emits `ExecType=REJECTED` and returns if the book is completely empty. This check runs before the dry-run.

2. `ExecType=NEW` is emitted (standard pre-submit event) unless the `REJECT_IF_EMPTY` check fired.

3. Call `engine.computeFillableQty(command)`:
   - If `fillableQty >= command.quantity()`: call `engine.submit(command)` with the live sweep. The order fills completely (`leavesQty = 0` guaranteed by the dry-run pass + single-threaded matching invariant). No `ExecType=CANCELLED` is emitted.
   - If `fillableQty < command.quantity()`: do not call `engine.submit(command)`. Emit `ExecType=CANCELLED` with `cumQty=0`, `leavesQty=command.quantity()`. Set `orderState.status = CANCELLED`. Release `OrderState` to pool. No fills are produced.

4. When `smpMode == CANCEL_RESTING` and the dry-run passed, `engine.fokCancelRestingScratch` contains the `orderId`s of same-account resting orders to cancel. The live sweep in `engine.submit()` is responsible for issuing `ExecType=CANCELLED` events for those orders and removing them from the book before filling from other resting orders. No additional action is required in `OrderManager` on this path; the scratch array is consulted internally by `ClobMatchingEngine.submit()`.

**Pseudocode summary:**

```java
// IOC path
if (orderType == IOC) {
    if (noLiquidityMode == REJECT_IF_EMPTY && oppositeBook.isEmpty()) {
        emit(ExecType.REJECTED, OrdRejReason.BROKER_OPTION);
        return resultList;
    }
    emit(ExecType.NEW);
    engine.submit(command);          // fill events appended to resultList by engine
    if (orderState.leavesQty > 0) {
        emit(ExecType.CANCELLED);
        orderState.status = CANCELLED;
        statePool.release(orderState);
    }
}

// FOK path
if (orderType == FOK) {
    if (noLiquidityMode == REJECT_IF_EMPTY && oppositeBook.isEmpty()) {
        emit(ExecType.REJECTED, OrdRejReason.BROKER_OPTION);
        return resultList;
    }
    emit(ExecType.NEW);
    long fillableQty = engine.computeFillableQty(command);
    if (fillableQty >= command.quantity()) {
        engine.submit(command);      // fully filled; no cancel event
    } else {
        emit(ExecType.CANCELLED);   // cumQty=0, leavesQty=original qty
        orderState.status = CANCELLED;
        statePool.release(orderState);
    }
}
```

---

### `FIXTranslator` (`com.soliscode.market.session`)

**Changes to `translateNewOrder(Message nos, int sessionId, long orderId)`:**

One new validation step is inserted between FIX field extraction and `PreTradeValidator` invocation.

**Stop-IOC / Stop-FOK rejection guard:**

```java
int fixOrdType = nos.getInt(OrdType.FIELD);    // 3=Stop, 4=StopLimit
int fixTif     = nos.getInt(TimeInForce.FIELD); // 3=IOC, 4=FOK

if ((fixOrdType == OrdType.STOP || fixOrdType == OrdType.STOP_LIMIT)
    && (fixTif == TimeInForce.IMMEDIATE_OR_CANCEL || fixTif == TimeInForce.FILL_OR_KILL)) {
    // Emit ExecType=Rejected; no MatchingCommand is created
    return buildRejection(nos, sessionId, orderId,
        OrdRejReason.BROKER_OPTION,   // OrdRejReason=0
        "Stop+IOC and Stop+FOK are not supported");
}
```

This guard fires before `PreTradeValidator.validate()` and before `orderContextStore.put()`. No `OrderContext` is stored; no `MatchingCommand` is forwarded to the sequencer.

The rejection is sent as a FIX `ExecutionReport` with `ExecType=8` (Rejected), `OrdStatus=8` (Rejected), `OrdRejReason=0` (Broker/Exchange Option).

**Cancel/replace of terminal IOC/FOK:**

`FIXTranslator.translateCancelReplace()` already handles terminal orders via the `isTerminal(ctx.status())` guard, which returns `OrderCancelReject (CxlRejReason=0, "Too Late to Cancel")`. IOC and FOK orders are resolved within `submit()` and their `OrderState.status` is `CANCELLED` (or `FILLED`) by the time any cancel/replace arrives. No additional code is needed; the existing terminal-state check covers this case.

---

## Data Flow

### IOC Limit Order — Partial Fill

```
FIXTranslator → MatchingCommand (orderType=IOC)
    → SessionDispatcher → [Transport] → InstrumentProcessor
    → OrderManager.process()
        → emit ExecType=NEW
        → ClobMatchingEngine.submit()
            → sweep: 1 resting order filled → emit Fill pair
            → limit price no longer crossable → sweep terminates
            → returns (leavesQty > 0)
        → emit ExecType=CANCELLED (cumQty=filled, leavesQty=residual)
        → OrderState released to pool
    → InstrumentProcessor routes events to per-session SPSC queues
    → emitBookChanged (book changed by fill)
```

### FOK Limit Order — Dry-Run Pass (Full Fill)

```
FIXTranslator → MatchingCommand (orderType=FOK)
    → SessionDispatcher → [Transport] → InstrumentProcessor
    → OrderManager.process()
        → emit ExecType=NEW
        → ClobMatchingEngine.computeFillableQty()
            → iterate opposite book in price-time order
            → apply limit-price + SMP filters
            → fillableQty >= order.quantity → returns fillableQty
        → ClobMatchingEngine.submit()
            → live sweep; all fills produced
            → leavesQty reaches 0 → sweep terminates
        → no CANCELLED event (order fully filled)
        → OrderState released to pool
    → InstrumentProcessor routes events
    → emitBookChanged
```

### FOK Market Order — Dry-Run Fail (Insufficient Liquidity)

```
FIXTranslator → MatchingCommand (orderType=FOK)
    → SessionDispatcher → [Transport] → InstrumentProcessor
    → OrderManager.process()
        → emit ExecType=NEW
        → ClobMatchingEngine.computeFillableQty()
            → book exhausted; fillableQty < order.quantity
            → returns fillableQty
        → fillableQty < order.quantity:
            → emit ExecType=CANCELLED (cumQty=0, leavesQty=original qty)
            → OrderState released to pool
        → submit() is NOT called; no fills produced
    → InstrumentProcessor routes CANCELLED event
    → book unchanged; no BookChanged event
```

### FOK + SMP=CANCEL_RESTING

```
OrderManager.process()
    → emit ExecType=NEW
    → ClobMatchingEngine.computeFillableQty()
        → encounters same-account resting order → appends orderId to fokCancelRestingScratch
        → excludes from fillableQty; continues to next candidate
        → other liquidity sufficient → fillableQty >= order.quantity → dry-run passes
    → ClobMatchingEngine.submit()
        → live sweep begins
        → encounters same-account orders in fokCancelRestingScratch → cancels each
          (removes from book; emits ExecType=CANCELLED for each)
        → fills from other eligible resting orders
        → leavesQty reaches 0 → Filled
```

### Stop-IOC Rejection (Session Layer)

```
FIX NewOrderSingle (OrdType=3/Stop, TIF=3/IOC)
    → FIXTranslator.translateNewOrder()
        → Stop-IOC guard fires
        → emits ExecType=Rejected (OrdRejReason=0)
        → returns null command (no MatchingCommand created)
    → SessionHandler sends ExecutionReport to participant
    → NO MatchingCommand sent to sequencer
```

---

## Configuration

Feature 003 introduces no new configuration keys. All configuration keys governing IOC/FOK matching behaviour were established in Feature 001.

| Key | Source | Effect on IOC/FOK |
|-----|--------|-------------------|
| `market.matching.market-order-no-liquidity` | Feature 001 | `REJECT_IF_EMPTY` triggers pre-sweep rejection for IOC/FOK market orders with empty opposite books; `HOLD` is overridden by IOC/FOK semantics (residual always cancelled, never held) |
| `market.matching.self-match-prevention` | Feature 001 | Controls SMP exclusion in FOK dry-run (`computeFillableQty()`) and IOC live sweep |
| `market.matching.self-match-prevention-key` | Feature 001 | `ACCOUNT` or `FIRM`; determines which field is compared for SMP |
| `market.matching.market-order-price-protection` | Feature 001 | `COLLAR` mode: collar band applied to market IOC/FOK fills; only fills within the band count as fillable quantity during FOK dry-run |
| `market.matching.market-order-collar.reference` | Feature 001 | `LAST_TRADE` or `BEST_OPPOSITE`; collar reference captured once at start of `computeFillableQty()` |
| `market.matching.market-order-collar.width-bps` | Feature 001 | Collar half-width in basis points |
| `market.matching.order-state-pool-size` | Feature 001 | Determines the length of `fokCancelRestingScratch` on `ClobMatchingEngine` |

---

## Error Handling

| Condition | Where Detected | Response |
|-----------|----------------|----------|
| IOC market order, empty opposite book, `REJECT_IF_EMPTY` | `OrderManager.process()` before `emit(NEW)` | `ExecType=REJECTED, OrdRejReason=0`; no `ExecType=NEW` emitted |
| IOC limit order, limit price non-marketable (zero fills) | Standard sweep terminates; `leavesQty > 0` | `ExecType=NEW` then `ExecType=CANCELLED` (cumQty=0, leavesQty=original qty) |
| IOC market order, `HOLD` mode configured | `OrderManager` unconditionally cancels residual post-sweep | IOC semantics override `HOLD`; same result as `CANCEL` mode |
| IOC + SMP=`CANCEL_AGGRESSIVE`, same-account resting first | SMP fires during sweep; IOC order cancelled with zero prior fills | `ExecType=NEW` then `ExecType=CANCELLED` |
| IOC + SMP=`CANCEL_AGGRESSIVE`, after non-SMP fills | SMP fires mid-sweep; prior fills retained | `ExecType=NEW`, fill(s), `ExecType=CANCELLED` |
| IOC + collar: fill breaches collar band mid-sweep | Sweep halts; residual cancelled | Single `ExecType=CANCELLED` with cumQty and leavesQty; collar halt and IOC residual cancel are combined |
| FOK market order, empty opposite book, `REJECT_IF_EMPTY` | `OrderManager.process()` before dry-run | `ExecType=REJECTED, OrdRejReason=0`; no `ExecType=NEW`; dry-run not reached |
| FOK dry-run fails: `fillableQty < order.quantity` | `OrderManager.process()` after `computeFillableQty()` | `ExecType=NEW` then `ExecType=CANCELLED` (cumQty=0); no fills produced |
| FOK + SMP=`CANCEL_AGGRESSIVE` or `CANCEL_BOTH`, same-account order found | `computeFillableQty()` returns 0 immediately | Dry-run fails; `ExecType=NEW` then `ExecType=CANCELLED` |
| FOK + collar, fillable qty within band insufficient | `computeFillableQty()` returns < order.quantity | Dry-run fails; `ExecType=NEW` then `ExecType=CANCELLED` |
| Stop-IOC or Stop-FOK combination | `FIXTranslator.translateNewOrder()` | `ExecType=REJECTED, OrdRejReason=0` (Broker/Exchange Option); no `MatchingCommand` created |
| Cancel/replace of terminal IOC or FOK | `FIXTranslator.translateCancelReplace()`: `isTerminal(ctx.status())` guard | `OrderCancelReject (CxlRejReason=0, "Too Late to Cancel")` |

---

## Acceptance Criteria Mapping

| AC ID | Implementing Class(es) | Method(s) | Notes |
|-------|----------------------|-----------|-------|
| AC-IOC-01 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` → standard fill sequence | Full fill; no CANCELLED report |
| AC-IOC-02 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` → residual cancel | Partial fill; `ExecType=CANCELLED` after fills |
| AC-IOC-03 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` with non-marketable limit | Zero fills; `ExecType=NEW` then `ExecType=CANCELLED` |
| AC-IOC-04 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` with market order | Full fill; no CANCELLED |
| AC-IOC-05 | `OrderManager` | `process()` CANCEL mode; empty book | `ExecType=NEW` then `ExecType=CANCELLED` |
| AC-IOC-06 | `OrderManager` | `process()` REJECT_IF_EMPTY; empty book | `ExecType=REJECTED` only; no `ExecType=NEW` |
| AC-IOC-07 | `OrderManager` | `process()` HOLD mode; IOC overrides | Same outcome as CANCEL mode |
| AC-IOC-08 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` → book exhausted mid-sweep | Fills then CANCELLED |
| AC-IOC-09 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` with SMP=CANCEL_AGGRESSIVE; SMP fires first | `ExecType=NEW` then `ExecType=CANCELLED` (zero fills) |
| AC-IOC-10 | `OrderManager`, `ClobMatchingEngine` | `process()` → `submit()` with SMP=CANCEL_AGGRESSIVE; SMP fires after a fill | `ExecType=NEW`, Fill, `ExecType=CANCELLED` |
| AC-FOK-01 | `OrderManager`, `ClobMatchingEngine` | `computeFillableQty()` passes; `submit()` fills completely | `ExecType=NEW`, fill(s), `ExecType=FILL` |
| AC-FOK-02 | `OrderManager`, `ClobMatchingEngine` | `computeFillableQty()` fails; insufficient total qty | `ExecType=NEW`, `ExecType=CANCELLED` (cumQty=0) |
| AC-FOK-03 | `OrderManager`, `ClobMatchingEngine` | `computeFillableQty()` limit-price filter excludes out-of-range levels; fails | `ExecType=CANCELLED` |
| AC-FOK-04 | `OrderManager`, `ClobMatchingEngine` | `computeFillableQty()` passes; market order; sufficient liquidity | Filled |
| AC-FOK-05 | `OrderManager`, `ClobMatchingEngine` | `computeFillableQty()` fails; market order; insufficient liquidity | `ExecType=CANCELLED` |
| AC-FOK-06 | `OrderManager` | `process()` REJECT_IF_EMPTY; empty book; no dry-run | `ExecType=REJECTED`; no `ExecType=NEW` |
| AC-FOK-07 | `ClobMatchingEngine`, `OrderManager` | `computeFillableQty()` CANCEL_RESTING: scratch populated; passes; `submit()` cancels same-account orders; fills from others | Filled |
| AC-FOK-08 | `ClobMatchingEngine`, `OrderManager` | `computeFillableQty()` CANCEL_RESTING: same-account order only liquidity; excluded; fails | `ExecType=CANCELLED` |
| AC-FOK-09 | `ClobMatchingEngine`, `OrderManager` | `computeFillableQty()` CANCEL_AGGRESSIVE: early exit; fails | `ExecType=CANCELLED` |
| AC-FOK-10 | `ClobMatchingEngine`, `OrderManager` | `computeFillableQty()` COLLAR: fillable within band >= qty; passes; all fills within band | Filled |
| AC-FOK-11 | `ClobMatchingEngine`, `OrderManager` | `computeFillableQty()` COLLAR: fillable within band < qty; fails | `ExecType=CANCELLED` |
| AC-FOK-12 | `FIXTranslator` | `translateNewOrder()` Stop-IOC guard | `ExecType=REJECTED, OrdRejReason=0`; no command sent |
| AC-FOK-13 | `FIXTranslator` | `translateNewOrder()` Stop-FOK guard | Same as AC-FOK-12 |
| AC-FOK-14 | `FIXTranslator` | `translateCancelReplace()` terminal-state guard | `OrderCancelReject (CxlRejReason=0)` |
| AC-FOK-15 | `OrderManager`, `ClobMatchingEngine` | `process()` REJECT_IF_EMPTY with non-empty book; dry-run fails | `ExecType=NEW`, `ExecType=CANCELLED`; REJECT_IF_EMPTY does not apply |

---

## Concurrency Notes

All state modified by this feature is owned exclusively by the `matching-{N}` thread (T5).

| Mutable State | Owner Thread | Notes |
|--------------|-------------|-------|
| `fokCancelRestingScratch` (field on `ClobMatchingEngine`) | `matching-{N}` | Reset at start of each `computeFillableQty()` call; never accessed from another thread |
| `fokCancelRestingScratchLen` (index into scratch array) | `matching-{N}` | Incremented during dry-run; read during subsequent `submit()` on the same thread |
| `OrderState.status` / `OrderState.leavesQty` | `matching-{N}` | Set to `CANCELLED` by `OrderManager` post-sweep or post-dry-run-fail; no cross-thread access |

Because matching is single-threaded per instrument, the book state guaranteed to be identical between the FOK dry-run and the live sweep. No synchronisation is needed. The scratch array cannot overflow because it is sized to `order-state-pool-size`, which is the hard upper bound on concurrent resting orders.

The `FIXTranslator` changes (Stop-IOC/FOK rejection guard) execute on the session thread (T1). This is entirely in the session layer and does not touch any state shared with the matching thread.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 001 — CLOB Matching Engine | `computeFillableQty()` is declared on the `MatchingEngine` interface; `ClobMatchingEngine` provides the implementation with the same collar and SMP filter logic as the live sweep; the `fokCancelRestingScratch` is a new field added to `ClobMatchingEngine`; multi-level sweep mechanics (Rules 3–4 of Feature 001) are reused unchanged for the IOC and FOK live sweeps |
| Feature 002 — Order Lifecycle | `OrderManager.process()` uses the standard order state machine and fill tracking; IOC/FOK post-sweep cancel events follow the same `ExecType=CANCELLED` path as any other cancellation; `OrderState` pool claim/release protocol is unchanged |
| Feature 005 — FIX Session | Stop-IOC/FOK rejection is implemented in `FIXTranslator` (session layer); `FIXTranslator.deriveOrderType()` maps `OrdType + TimeInForce` combinations to SBE `orderType` wire codes 2 (IOC) and 3 (FOK); the session layer's `OrderContext` requires no changes — IOC/FOK do not affect context fields |
| Feature 007 — Stop Order Trigger | Stop + IOC/FOK combinations are rejected in `FIXTranslator` before any `MatchingCommand` is created; the stop list and trigger path are unaffected |
