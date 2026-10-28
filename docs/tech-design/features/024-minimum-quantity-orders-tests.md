# Test Design: Feature 024 — Minimum Quantity Orders

> Source: docs/system-design/features/024-minimum-quantity-orders/requirements.md,
> docs/system-design/features/024-minimum-quantity-orders/design.md,
> docs/tech-design/features/024-minimum-quantity-orders.md,
> docs/tech-design/reference/build-and-test.md,
> docs/tech-design/reference/java-conventions.md,
> docs/system-design/system/constitution.md
>
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Module | Category | Purpose |
|------------|--------|----------|---------|
| `MinQtyRestingSkipTest` | `market-matching` | Unit | Rules MQ-3, MQ-10, MQ-23 — resting order MinQty skip check in `ClobMatchingEngine.sweep()` |
| `MinQtyAggressiveSkipTest` | `market-matching` | Unit | Rule MQ-4 — aggressive order MinQty skip check |
| `MinQtyBothSidesTest` | `market-matching` | Unit | Rule MQ-5 — both sides have MinQty; combined constraint |
| `MinQtyMultiLevelSweepTest` | `market-matching` | Unit | AC-MQ-09 — multi-level sweep skipping ineligible orders, filling eligible at worse prices |
| `MinQtyPartialFillResidualTest` | `market-matching` | Unit | Rule MQ-6, AC-MQ-10 — leavesQty drops below MinQty; order remains resting |
| `MinQtyIocTest` | `market-matching` | Unit | Rule MQ-9 / AC-MQ-14 — IOC with MinQty: eligible fills produced, ineligible skipped, remainder cancelled |
| `MinQtyCancelReplaceTest` | `market-matching` | Unit | Rule MQ-8, AC-MQ-15, AC-MQ-16, AC-MQ-17 — cancel/replace MinQty priority modes |
| `MinQtySmpInteractionTest` | `market-matching` | Unit | AC-MQ-22 — SMP evaluated before MinQty check |
| `MinQtyOrderEntryTest` | `market-matching` | Unit | AC-MQ-01 — field ignored when feature disabled; AC-MQ-24 — SBE field propagation |
| `MinQtyFokDryRunTest` | `market-matching` | Unit | FOK `computeFillableQty()` mirrors live sweep MinQty skip behaviour |
| `MinQtyOrderEntryPoolResetTest` | `market-matching` | Unit | `OrderEntry.reset()` zeroes `minQty`; `StopEntry.reset()` zeroes `minQty` (pool reuse safety) |
| `MinQtyStopEntryPropagationTest` | `market-matching` | Unit | `StopEntry` carries `minQty`; `MutableMatchingCommand.fromStopEntry()` propagates for Stop-Limit, zeroes for Stop |
| `MinQtyPreTradeValidatorTest` | `market-session` | Unit | Rule MQ-7, AC-MQ-11, AC-MQ-12, AC-MQ-13 — pre-trade rejection paths |
| `MinQtyFIXTranslatorTest` | `market-session` | Unit | `FIXTranslator.extractMinQty()` gate on toggle; AC-MQ-01 disabled path |
| `MinQtyMarketDataTest` | `market-matching` | Unit | AC-MQ-21 — `minQty` not present in depth snapshot output |
| `MinQtyAuctionUncrossingTest` | `market-matching` | Integration | Rules MQ-12, AC-MQ-18, AC-MQ-19 — MinQty ignored during uncrossing; resumes in CONTINUOUS |
| `MinQtyStopLimitIntegrationTest` | `market-matching` | Integration | AC-MQ-20 — stop-limit with MinQty: applied after trigger |
| `MinQtySweepBenchmark` | `market-matching` | JMH | Throughput impact of MinQty skip check on hot path; `minQty=0` baseline vs `minQty>0` skip path |
| `MinQtyOrderSystemTest` (Phase 3 extensions) | `market-system-tests` | System | AC-MQ-25 (`minQty_satisfiedByCumulativeMultipleRestingOrders` — per-fill MQ-4 across multiple resting candidates), AC-MQ-26 (`restingMinQty_skippedByAggressorBelowThreshold` — resting-side MQ-3 enforcement). Built on `TopologyASystemTest` |

---

## Fixtures and Builders

### `OrderEntryFixture`

Builds `OrderEntry` instances for use in `OrderBook` insertion. All fields defaulted to produce a valid resting limit order; callers override only what the test cares about.

```java
// Usage pattern:
OrderEntry resting = OrderEntryFixture.limitBuy()
    .orderId(1L)
    .price(1_000_000_000L) // 1.0 (price × 10⁹)
    .quantity(200L)
    .minQty(100L)
    .sessionId(1)
    .accountId(1)
    .firmId(1)
    .build();
```

Key builder methods:
- `limitBuy()` / `limitSell()` — set side and orderType defaults
- `minQty(long)` — sets the MinQty field (default 0)
- `quantity(long)` — sets resting quantity
- `build()` — claims an entry from a test-local `OrderEntryPool` and populates all fields

### `MutableMatchingCommandFixture`

Produces `MutableMatchingCommand` instances representing aggressive orders sent into `ClobMatchingEngine.submit()`.

```java
MutableMatchingCommand aggressive = MutableMatchingCommandFixture.newOrder()
    .side(Side.BUY)
    .orderType(OrderType.LIMIT)
    .price(1_000_000_000L)
    .quantity(50L)
    .minQty(0L)
    .instrumentId(1)
    .build();
```

Key builder methods:
- `newOrder()` — commandType=NEW_ORDER defaults
- `cancelReplace()` — commandType=CANCEL_REPLACE with `originalOrderId` required
- `minQty(long)` — defaults to 0 (no constraint)

### `MatchingEngineHarness`

Wraps `ClobMatchingEngine` with a per-test `OrderBook`, an `OrderEntryPool`, an `OrderStatePool`, and a pre-allocated `MutableMatchingEvent` list. Manages setup and teardown so individual test methods focus on assertions.

```java
MatchingEngineHarness harness = new MatchingEngineHarness()
    .withMinFillQtyEnabled(true)
    .withSmpMode(SmpMode.NONE)
    .withCancelReplacePriority(CancelReplacePriority.PRESERVE_ON_DECREASE_ONLY)
    .build();

List<MutableMatchingEvent> events = harness.submit(aggressive);
```

Exposes:
- `submit(MutableMatchingCommand)` — calls `ClobMatchingEngine.submit()`, returns event list
- `restingBidCount()` / `restingAskCount()` — current order counts per side
- `restingOrderById(long orderId)` — retrieves a resting `OrderEntry` by id for post-match assertions
- `book()` — direct access to `OrderBook` for position-preservation assertions

### `StopEntryFixture`

Builds `StopEntry` instances for stop/stop-limit tests.

```java
StopEntry stopLimitEntry = StopEntryFixture.stopLimitBuy()
    .stopPrice(9800L)
    .limitPrice(9750L)
    .quantity(500L)
    .minQty(100L)
    .build();
```

### `PreTradeValidatorHarness`

Wraps `PreTradeValidator` with stubbed `InstrumentRegistry`, `LastTradePriceCache`, `BestPriceCache`, and `MarketStateManager`. Toggle `minFillQtyEnabled` per test.

```java
PreTradeValidatorHarness ptv = new PreTradeValidatorHarness()
    .withMinFillQtyEnabled(true)
    .build();

ValidationResult result = ptv.validate(nos);
```

---

## Unit Tests

### `MinQtyRestingSkipTest`

**Class under test:** `ClobMatchingEngine` (with `minFillQtyEnabled=true`)

Each test uses `MatchingEngineHarness` with one resting order pre-inserted.

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `restingMinQty_aggressiveLeavesQtyBelowThreshold_restingSkipped` | AC-MQ-02 | Resting MinQty=100; aggressive leavesQty=50 | Zero fills emitted; resting order still present in book |
| `restingMinQty_aggressiveLeavesQtyEqualsThreshold_fills` | AC-MQ-03 | Resting MinQty=100; aggressive leavesQty=100 | One fill event at qty=100 |
| `restingMinQty_aggressiveLeavesQtyExceedsThreshold_fillsAtRestingQty` | AC-MQ-04 | Resting MinQty=100; aggressive leavesQty=200; resting leavesQty=150 | Fill at qty=150 |
| `restingMinQty_skippedOrderRetainsQueuePosition` | AC-MQ-23 | Two resting orders at same price level; first has MinQty=100; aggressive leavesQty=50 | First order retained at head; second order also not filled (aggressive exhausted by skip logic only); order FIFO position unchanged |
| `restingMinQty_disabled_aggressiveLeavesQtyBelowThreshold_fillsNormally` | AC-MQ-01 | Feature disabled; resting has MinQty=100 in OrderEntry; aggressive leavesQty=50 | Fill at qty=50 (MinQty ignored when disabled) |

**Assertion patterns:**
```java
// No fills
assertThat(events).isEmpty();
// Resting order still present
assertThat(harness.restingBidCount()).isEqualTo(1);
assertThat(harness.restingOrderById(restingId).quantity()).isEqualTo(150L);
```

### `MinQtyAggressiveSkipTest`

**Class under test:** `ClobMatchingEngine` (with `minFillQtyEnabled=true`)

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `aggressiveMinQty_restingQtyBelowThreshold_restingSkipped` | AC-MQ-05 | Aggressive MinQty=100; resting leavesQty=50 | Zero fills; resting order remains in book |
| `aggressiveMinQty_restingQtyEqualsThreshold_fillsAtThreshold` | AC-MQ-06 | Aggressive MinQty=100; resting leavesQty=100; aggressive leavesQty=300 | Fill at qty=100 |
| `aggressiveMinQty_restingQtyExceedsThreshold_fillsAtMin` | AC-MQ-06 | Aggressive MinQty=100; resting leavesQty=200; aggressive leavesQty=150 | Fill at qty=150 (min of both) |

### `MinQtyBothSidesTest`

**Class under test:** `ClobMatchingEngine`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `bothMinQty_fillQtySatisfiesBoth_fills` | AC-MQ-07 | Aggressive MinQty=100; resting MinQty=80; both leavesQty=200 | Fill at qty=200 (fillQty >= both MinQty) |
| `bothMinQty_fillQtyBelowAggressiveMinQty_skip` | AC-MQ-08 | Aggressive MinQty=100; resting MinQty=60; resting leavesQty=70; aggressive leavesQty=500 | fillQty=70 < aggressive.minQty=100; resting skipped |
| `bothMinQty_fillQtyBelowRestingMinQty_skip` | AC-MQ-08 | Aggressive MinQty=60; resting MinQty=100; resting leavesQty=70; aggressive leavesQty=500 | fillQty=70 < resting.minQty=100; resting skipped |
| `bothMinQty_neitherCanFillTheOther_bothRemainResting` | — (edge case) | Aggressive MinQty=500; resting MinQty=500; both leavesQty=300 | fillQty=300 < both MinQty; skip; aggressive IOC → cancelled with no fills |

### `MinQtyMultiLevelSweepTest`

**Class under test:** `ClobMatchingEngine`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `multiLevel_firstLevelBelowMinQty_secondLevelFills` | AC-MQ-09 | Two ask levels: level1 qty=50 (below aggressive MinQty=100); level2 qty=200 | Level1 resting skipped; fill at level2 qty=200 |
| `multiLevel_mixedEligibility_onlyEligibleFill` | AC-MQ-09 | Three resting orders at same price: qty=50 (skip), qty=150 (fill), qty=30 (skip after aggressive fills) | Only middle order fills; first and third remain |
| `multiLevel_aggressiveLeavesQtySatisfiedBeforeReachingEligible_noFillsBeyondFirst` | AC-MQ-09 | Aggressive leavesQty=300; first eligible resting at level1 qty=300; second resting MinQty=400 | Fill at level1 only; second resting not visited |

### `MinQtyPartialFillResidualTest`

**Class under test:** `ClobMatchingEngine` + `OrderManager`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `partialFill_leavesQtyDropsBelowMinQty_orderRemainsResting` | AC-MQ-10 | Resting: OrderQty=1000, MinQty=100, leavesQty=1000. Aggressive leavesQty=950. Fill=950; resting leavesQty=50 | After fill, resting order still in book with leavesQty=50 and minQty=100 unchanged |
| `partialFill_subsequentAggressiveBelowResidualMinQty_restingSkipped` | AC-MQ-10 | Following above: new aggressive leavesQty=60 | Resting skipped (fillQty=50 < minQty=100) |
| `partialFill_subsequentAggressiveAboveResidualMinQty_fills` | AC-MQ-10 | Following above: new aggressive leavesQty=200 | Fill at qty=50 (resting leavesQty=50; fillQty=50 < minQty=100? No: fillQty=50 < 100 — resting still skipped; see edge case below) |

Note: The third scenario validates the documented edge case: once `leavesQty < MinQty`, the order "can only fill if a contra order's quantity is at least MinQty AND the contra order does not itself have a MinQty that prevents the fill." The `resting.minQty` check uses `fillQty = min(aggressive.leavesQty, resting.leavesQty)` — so even with a large aggressive order, `fillQty` is capped at `resting.leavesQty=50`, which is below `resting.minQty=100`, so the resting order is still skipped.

```java
// Assertion: resting still not filled after large aggressive
assertThat(events).isEmpty();
assertThat(harness.restingOrderById(restingId)).isNotNull();
assertThat(harness.restingOrderById(restingId).quantity()).isEqualTo(50L);
```

### `MinQtyIocTest`

**Class under test:** `ClobMatchingEngine` + `OrderManager`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `ioc_minQty_eligibleRestingPresent_fillsThenCancels` | AC-MQ-14 | IOC aggressive MinQty=100; two resting: qty=50 (ineligible), qty=200 (eligible) | Skip first; fill second; residual IOC cancelled |
| `ioc_minQty_noEligibleResting_cancelledImmediately` | AC-MQ-14 | IOC aggressive MinQty=100; all resting qty=50 | Zero fills; IOC cancelled with ExecType=Cancelled |
| `ioc_withRestingMinQty_aggressiveBelowThreshold_skip` | AC-MQ-14 | IOC aggressive leavesQty=50; resting MinQty=100 | Resting skipped; IOC cancelled |
| `ioc_noMinQty_normalBehaviour_unchanged` | — | IOC with no MinQty; standard sweep | Normal fill behaviour unaffected |

### `MinQtyCancelReplaceTest`

**Class under test:** `OrderManager` + `ClobMatchingEngine`

Harness configured with `CancelReplacePriority.PRESERVE_ON_DECREASE_ONLY` unless stated.

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `cancelReplace_decreaseMinQty_preserveOnDecreaseOnly_positionPreserved` | AC-MQ-15 | Resting order at head of queue; cancel/replace decreases MinQty (150→100); `PRESERVE_ON_DECREASE_ONLY` | Order re-inserted with original `entryNanos`; remains at head of queue |
| `cancelReplace_increaseMinQty_preserveOnDecreaseOnly_reinsertedAtTail` | AC-MQ-16 | Two resting orders; first has MinQty=100; replace increases MinQty to 200 | First order moved to tail; now behind second order |
| `cancelReplace_minQtyToZero_orderBecomesNormalLimit` | AC-MQ-17 | Resting MinQty=200; cancel/replace sets MinQty=0 | After replace, aggressive with leavesQty=50 produces fill (MinQty no longer active) |
| `cancelReplace_minQtyChange_resetOnAnyChange_reinsertedAtTail` | AC-MQ-15/16 | Any MinQty change; `RESET_ON_ANY_CHANGE` mode | Order always re-inserted at tail regardless of decrease/increase |
| `cancelReplace_minQtyExceedsNewOrderQty_rejectedAtMatching` | MQ-8 | Cancel/replace sets MinQty=500 on order with new OrderQty=300 | `OrderCancelReject` with `CxlRejReason=0`; resting order unchanged |

**Queue position assertion pattern:**
```java
// Two orders resting at same price; compare entryNanos after replace
OrderEntry first  = harness.restingOrderById(orderId1);
OrderEntry second = harness.restingOrderById(orderId2);
assertThat(first.entryNanos()).isLessThan(second.entryNanos());  // first has earlier timestamp → head
```

### `MinQtySmpInteractionTest`

**Class under test:** `ClobMatchingEngine`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `smpCancelsAggressive_minQtyCheckNeverReached` | AC-MQ-22 | SMP=CANCEL_AGGRESSIVE; aggressive and resting same firmId; resting MinQty=100; aggressive leavesQty=200 | SMP cancels aggressive before MinQty check; no fill; aggressive cancelled event emitted |
| `smpCancelsResting_minQtyCheckNeverReached` | AC-MQ-22 | SMP=CANCEL_RESTING; same firmId; resting MinQty=100 | SMP removes resting before MinQty check; no fill; resting cancelled |
| `smpNone_differentFirms_minQtyApplied` | AC-MQ-22 | SMP=NONE; different firmIds; resting MinQty=100; aggressive leavesQty=50 | SMP not triggered; MinQty skip applied; resting remains |

### `MinQtyOrderEntryTest`

**Class under test:** `ClobMatchingEngine`, `FIXTranslator`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `featureDisabled_orderWithMinQtyField_minQtyTreatedAsZero` | AC-MQ-01 | `minFillQtyEnabled=false`; `MatchingCommand.minQuantity=100`; aggressive leavesQty=50 | Fill produced (minQty treated as 0; skip check never active) |
| `featureEnabled_orderWithNoMinQtyField_treatedAsNoConstraint` | — | `minFillQtyEnabled=true`; `minQuantity=0`; aggressive leavesQty=50 | Normal fill; no skip |
| `featureDisabled_fixTranslator_extractMinQty_returnsZero` | AC-MQ-01 | `FIXTranslator.extractMinQty()` called with tag 110 present; feature disabled | Returns 0 regardless of tag value |
| `featureEnabled_fixTranslator_extractMinQty_returnsTagValue` | — | `FIXTranslator.extractMinQty()` called with tag 110=200; feature enabled | Returns 200 |
| `featureEnabled_fixTranslator_extractMinQty_tagAbsent_returnsZero` | — | Tag 110 absent; feature enabled | Returns 0 |

### `MinQtyFokDryRunTest`

**Class under test:** `ClobMatchingEngine.computeFillableQty()`

| Method | Scenario | Expected |
|--------|----------|---------|
| `fokDryRun_restingMinQty_aggressiveLeavesQtyBelowThreshold_excludesFromFillableQty` | FOK dry-run; resting MinQty=100; aggressive leavesQty=50 | `computeFillableQty()` returns 0 (resting excluded); FOK rejected with no fills |
| `fokDryRun_restingMinQty_aggressiveLeavesQtyAboveThreshold_includesInFillableQty` | FOK dry-run; resting MinQty=100; two resting qty=150 each; aggressive qty=300 | `computeFillableQty()` returns 300; FOK fills both resting orders |
| `fokDryRun_mixedResting_onlyEligibleCounted` | FOK dry-run; three resting: qty=50 (skip), qty=200 (include), qty=30 (skip); aggressive MinQty=0; resting MinQty=100 | `computeFillableQty()` returns 200; FOK fills only middle |

### `MinQtyOrderEntryPoolResetTest`

**Class under test:** `OrderEntry`, `StopEntry`

| Method | Scenario | Expected |
|--------|----------|---------|
| `orderEntry_reset_zeroesMInQty` | Claim `OrderEntry`; set `minQty=500`; call `reset()` | `minQty()` returns 0 after reset |
| `orderEntry_reuseFromPool_staleMinQtyNotCarried` | Claim entry; set `minQty=500`; release to pool; claim again; populate with `minQty=0` | `minQty()` returns 0 on second use |
| `stopEntry_reset_zeroesMinQty` | Claim `StopEntry`; set `minQty=300`; call `reset()` | `minQty()` returns 0 after reset |
| `stopEntry_reuseFromPool_staleMinQtyNotCarried` | Same pool-cycle pattern as above for `StopEntry` | `minQty()` returns 0 on second use |

### `MinQtyStopEntryPropagationTest`

**Class under test:** `StopEntry`, `MutableMatchingCommand.fromStopEntry()`

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `stopLimit_fromStopEntry_minQtyPreserved` | AC-MQ-20 | `StopEntry` orderType=STOP_LIMIT; `minQty=200` | `fromStopEntry()` sets `minQuantity=200`; orderType=LIMIT |
| `stop_fromStopEntry_minQtyZeroed` | MQ-9 | `StopEntry` orderType=STOP; `minQty=200` | `fromStopEntry()` sets `minQuantity=0`; orderType=MARKET |
| `stopList_add_propagatesMinQtyFromCommand` | AC-MQ-20 | `MatchingCommand.minQuantity=150`; `StopList.add()` called | `StopEntry.minQty()` returns 150 |

### `MinQtyPreTradeValidatorTest`

**Class under test:** `PreTradeValidator`

Harness: `PreTradeValidatorHarness` with `minFillQtyEnabled=true` unless noted.

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `minQtyExceedsOrderQty_rejected` | AC-MQ-11 | MinQty=500; OrderQty=300 | Rejection: `OrdRejReason=0`, `Text="MinQty exceeds OrderQty"` |
| `minQtyExplicitZero_rejected` | MQ-7 | MinQty=0 explicitly provided (tag 110 present with value 0) | Rejection: `OrdRejReason=0`, `Text="MinQty must be >= 1"` |
| `minQtyNegative_rejected` | MQ-7 | MinQty=-1 | Rejection: `OrdRejReason=0`, `Text="MinQty must be >= 1"` |
| `marketOrderWithMinQty_rejected` | AC-MQ-12 | OrderType=MARKET; MinQty=100 | Rejection: `OrdRejReason=0`, `Text="MinQty not supported for market orders"` |
| `fokOrderWithMinQty_rejected` | AC-MQ-13 | OrderType=FOK; MinQty=100 | Rejection: `OrdRejReason=0`, `Text="MinQty not supported for FOK orders"` |
| `limitOrderWithValidMinQty_accepted` | MQ-7 | OrderType=LIMIT; MinQty=100; OrderQty=500 | Validation passes |
| `iocOrderWithValidMinQty_accepted` | MQ-9 | OrderType=IOC; MinQty=100; OrderQty=500 | Validation passes |
| `stopLimitWithMinQty_accepted` | MQ-9 | OrderType=STOP_LIMIT; MinQty=100; OrderQty=500 | Validation passes |
| `minQtyEqualsOrderQty_accepted` | MQ-7 | MinQty=500; OrderQty=500 | Validation passes (boundary: equal is valid) |
| `featureDisabled_marketOrderWithMinQty_accepted` | AC-MQ-01 | `minFillQtyEnabled=false`; MARKET order; tag 110=100 | Validation passes; MinQty check skipped |
| `cancelReplace_minQtyExceedsNewOrderQty_rejected` | MQ-8 | Cancel/replace; new OrderQty=300; MinQty=500 | `OrderCancelReject` `CxlRejReason=0` |

### `MinQtyFIXTranslatorTest`

**Class under test:** `FIXTranslator`

| Method | Scenario | Expected |
|--------|----------|---------|
| `featureDisabled_tag110Present_extractMinQtyReturnsZero` | `minFillQtyEnabled=false`; tag 110=200 present | `extractMinQty()` returns 0 |
| `featureEnabled_tag110Present_extractMinQtyReturnsValue` | `minFillQtyEnabled=true`; tag 110=200 | Returns 200 |
| `featureEnabled_tag110Absent_extractMinQtyReturnsZero` | Tag 110 absent | Returns 0 |
| `translateNewOrder_featureEnabled_commandMinQuantitySet` | Full `translateNewOrder()` path; tag 110=150; feature enabled | `MatchingCommand.minQuantity()=150` |
| `translateNewOrder_featureDisabled_commandMinQuantityZero` | Full `translateNewOrder()` path; tag 110=150; feature disabled | `MatchingCommand.minQuantity()=0` |
| `translateCancelReplace_featureEnabled_commandMinQuantitySet` | Full `translateCancelReplace()` path; tag 110=200; feature enabled | `MatchingCommand.minQuantity()=200` |

### `MinQtyMarketDataTest`

**Class under test:** `ClobMatchingEngine` depth snapshot output / `BookChanged` event

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `depthSnapshot_minQtyOrder_minQtyNotInBookChanged` | AC-MQ-21 | Resting order with MinQty=100; book change triggers `depthSnapshot()` | `BookChanged` event carries only price and aggregate quantity; no `minQty` field present in output |
| `depthSnapshot_aggregateQtyIncludesMinQtyOrder` | AC-MQ-21 | Two resting orders at same price: one with MinQty=100, one without; depth snapshot | Aggregate quantity = sum of both; no individual order attribute visible |

---

## Integration Tests

### `MinQtyAuctionUncrossingTest`

**Class under test:** `InstrumentProcessor` + `AuctionManager` + `ClobMatchingEngine`

**Purpose:** Verify that MinQty constraints are bypassed during auction uncrossing (Rule MQ-12) and resume when the instrument returns to CONTINUOUS (AC-MQ-18, AC-MQ-19).

**Setup:** Harness starts instrument in `OPENING_AUCTION` phase. Orders submitted with MinQty. Trigger uncrossing. Verify fills ignore MinQty. Transition to CONTINUOUS. Submit new aggressive order. Verify MinQty constraint re-applied.

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `auctionUncrossing_minQtyOrdersPresent_allCrossingFill` | AC-MQ-18 | Bid: 300@100 MinQty=200; Ask: 300@100 MinQty=200; auction price=100 | Both fill for qty=300 despite MinQty=200 (fillQty=300 >= MinQty in a normal sense but the point is: uncrossing applies even if cross-check would normally be needed) — uncrossing path does not apply skip check |
| `auctionUncrossing_aggressiveBelowRestingMinQty_fillsAnyway` | AC-MQ-18 | Bid: qty=50 MinQty=100; Ask: qty=50 MinQty=100; auction price matches | Fill proceeds for qty=50 during uncrossing (MinQty=100 would normally prevent this) |
| `afterAuction_continuousMode_minQtyConstraintReapplied` | AC-MQ-19 | After uncrossing: remaining resting order with MinQty=100 in CONTINUOUS; aggressive leavesQty=50 | Resting skipped (MinQty active again) |
| `afterAuction_continuousMode_eligibleAggressive_fills` | AC-MQ-19 | After uncrossing: resting MinQty=100 in CONTINUOUS; aggressive leavesQty=200 | Fill at 100 (or resting qty) |

**Assertion focus:**
```java
// During uncrossing: fill events emitted regardless of MinQty
assertThat(uncrossingEvents).anyMatch(e -> e.execType() == ExecType.FILL);

// In CONTINUOUS after auction: MinQty actively checked
harness.transition(CONTINUOUS);
List<MatchingEvent> events = harness.submit(aggressiveBelow);
assertThat(events).isEmpty();
```

### `MinQtyStopLimitIntegrationTest`

**Class under test:** `InstrumentProcessor` + `StopList` + `ClobMatchingEngine`

**Purpose:** Verify end-to-end flow: stop-limit with MinQty → stored in StopList → triggered → synthetic command → MinQty applied in sweep (AC-MQ-20).

| Method | AC | Scenario | Expected |
|--------|----|----------|---------|
| `stopLimit_minQty_triggeredByFill_minQtyAppliedInBook` | AC-MQ-20 | Stop-limit buy: stopPrice=100; limitPrice=100; OrderQty=500; MinQty=200. Market trades at 100 triggering stop. Resting ask qty=150 already in book | Stop triggers; synthetic limit command with MinQty=200 enters sweep; resting ask qty=150 < MinQty=200 → skipped; order rests in book with MinQty=200 |
| `stopLimit_minQty_triggeredByFill_eligibleContraFills` | AC-MQ-20 | Same setup; resting ask qty=300 | Stop triggers; fill at qty=300 (>= MinQty=200); stop-limit filled |
| `stop_plain_minQtyPresent_minQtyZeroedOnTrigger` | MQ-9 | Plain stop (not stop-limit); original order submitted with MinQty=200; stop triggers | Synthetic MARKET command has minQuantity=0; fills regardless of contra qty |

---

## Performance Tests (JMH)

### `MinQtySweepBenchmark`

**Module:** `market-matching`

**Purpose:** Quantify the throughput impact of the MinQty skip check in `ClobMatchingEngine.sweep()` when the feature is enabled but no orders have MinQty set (all `minQty=0`) vs. the pre-feature baseline.

**Run command (after `mvn package`):**
```bash
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10 MinQtySweepBenchmark
```

#### Benchmark State Setup

```java
@State(Scope.Thread)
public static class SweepState {
    ClobMatchingEngine engine;
    MutableMatchingCommand aggressive;

    @Setup(Level.Iteration)
    public void setUp() {
        // Pre-populate book with N resting orders
        // Scenario A: all minQty=0 (feature enabled, no orders use it)
        // Scenario B: all resting minQty=100; aggressive leavesQty=200 (always eligible)
        // Scenario C: all resting minQty=100; aggressive leavesQty=50 (always skip)
    }
}
```

#### Benchmark Methods

| Benchmark | Scenario | Pass Target |
|-----------|----------|-------------|
| `sweepNoMinQty_featureEnabled` | `minFillQtyEnabled=true`; all `minQty=0` | Throughput ≥ 10,000 matched orders/s; regression vs. baseline ≤ 2% |
| `sweepMinQtyEnabled_allEligible` | All resting `minQty=100`; aggressive `leavesQty=200` (all fill) | Throughput ≥ 10,000/s |
| `sweepMinQtyEnabled_allSkipped` | All resting `minQty=100`; aggressive `leavesQty=50` (all skipped) | Latency per sweep iteration recorded; documents skip overhead |
| `sweepBaselineNoFeature` | `minFillQtyEnabled=false`; feature flag short-circuits all checks | Baseline reference |

**JMH annotations:**
```java
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
@Fork(1)
```

**Rationale:** NFR N-02 requires ≥ 10,000 matched orders/second per instrument. The MinQty check adds two conditional branches per resting order per sweep iteration. When `minQty=0` for all orders (disabled-equivalent), both branches are always false and the CPU branch predictor should eliminate the overhead. The benchmark validates this expectation. A >2% throughput regression in the `sweepNoMinQty_featureEnabled` scenario relative to `sweepBaselineNoFeature` indicates the branch predictor is not converging as expected and should trigger investigation.

---

## Acceptance Criteria Coverage

| AC | Criterion | Test Class | Test Method(s) |
|----|-----------|------------|----------------|
| AC-MQ-01 | Feature disabled: MinQty ignored | `MinQtyRestingSkipTest`, `MinQtyOrderEntryTest`, `MinQtyPreTradeValidatorTest` | `restingMinQty_disabled_...`, `featureDisabled_orderWithMinQtyField_...`, `featureDisabled_marketOrderWithMinQty_accepted` |
| AC-MQ-02 | Resting MinQty=100; aggressive leavesQty=50 → skip | `MinQtyRestingSkipTest` | `restingMinQty_aggressiveLeavesQtyBelowThreshold_restingSkipped` |
| AC-MQ-03 | Resting MinQty=100; aggressive leavesQty=100 → fill | `MinQtyRestingSkipTest` | `restingMinQty_aggressiveLeavesQtyEqualsThreshold_fills` |
| AC-MQ-04 | Resting MinQty=100; aggressive leavesQty=200; resting 150 → fill 150 | `MinQtyRestingSkipTest` | `restingMinQty_aggressiveLeavesQtyExceedsThreshold_fillsAtRestingQty` |
| AC-MQ-05 | Aggressive MinQty=100; resting leavesQty=50 → skip | `MinQtyAggressiveSkipTest` | `aggressiveMinQty_restingQtyBelowThreshold_restingSkipped` |
| AC-MQ-06 | Aggressive MinQty=100; resting leavesQty=200 → fill | `MinQtyAggressiveSkipTest` | `aggressiveMinQty_restingQtyExceedsThreshold_fillsAtMin` |
| AC-MQ-07 | Both MinQty; fillQty satisfies both → fill | `MinQtyBothSidesTest` | `bothMinQty_fillQtySatisfiesBoth_fills` |
| AC-MQ-08 | Both MinQty; fillQty satisfies one but not other → skip | `MinQtyBothSidesTest` | `bothMinQty_fillQtyBelowAggressiveMinQty_skip`, `bothMinQty_fillQtyBelowRestingMinQty_skip` |
| AC-MQ-09 | Multi-level sweep: ineligible skipped; eligible at worse price fills | `MinQtyMultiLevelSweepTest` | All three methods |
| AC-MQ-10 | Partial fill reduces leavesQty below MinQty; order remains resting | `MinQtyPartialFillResidualTest` | `partialFill_leavesQtyDropsBelowMinQty_orderRemainsResting` |
| AC-MQ-11 | MinQty > OrderQty → rejected | `MinQtyPreTradeValidatorTest` | `minQtyExceedsOrderQty_rejected` |
| AC-MQ-12 | Market order with MinQty → rejected | `MinQtyPreTradeValidatorTest` | `marketOrderWithMinQty_rejected` |
| AC-MQ-13 | FOK order with MinQty → rejected | `MinQtyPreTradeValidatorTest` | `fokOrderWithMinQty_rejected` |
| AC-MQ-14 | IOC with MinQty: eligible fills; ineligible skipped; remainder cancelled | `MinQtyIocTest` | `ioc_minQty_eligibleRestingPresent_fillsThenCancels`, `ioc_minQty_noEligibleResting_cancelledImmediately` |
| AC-MQ-15 | Cancel/replace decreases MinQty (PRESERVE_ON_DECREASE_ONLY): position preserved | `MinQtyCancelReplaceTest` | `cancelReplace_decreaseMinQty_preserveOnDecreaseOnly_positionPreserved` |
| AC-MQ-16 | Cancel/replace increases MinQty (PRESERVE_ON_DECREASE_ONLY): tail insertion | `MinQtyCancelReplaceTest` | `cancelReplace_increaseMinQty_preserveOnDecreaseOnly_reinsertedAtTail` |
| AC-MQ-17 | Cancel/replace reduces MinQty to 0: becomes normal limit order | `MinQtyCancelReplaceTest` | `cancelReplace_minQtyToZero_orderBecomesNormalLimit` |
| AC-MQ-18 | Auction uncrossing: MinQty ignored | `MinQtyAuctionUncrossingTest` | `auctionUncrossing_minQtyOrdersPresent_allCrossingFill`, `auctionUncrossing_aggressiveBelowRestingMinQty_fillsAnyway` |
| AC-MQ-19 | After auction, MinQty-constrained matching resumes | `MinQtyAuctionUncrossingTest` | `afterAuction_continuousMode_minQtyConstraintReapplied` |
| AC-MQ-20 | Stop-limit with MinQty: applied after trigger | `MinQtyStopLimitIntegrationTest`, `MinQtyStopEntryPropagationTest` | `stopLimit_minQty_triggeredByFill_minQtyAppliedInBook`, `stopLimit_fromStopEntry_minQtyPreserved` |
| AC-MQ-21 | MinQty not visible in market data | `MinQtyMarketDataTest` | `depthSnapshot_minQtyOrder_minQtyNotInBookChanged` |
| AC-MQ-22 | SMP evaluated before MinQty | `MinQtySmpInteractionTest` | `smpCancelsAggressive_minQtyCheckNeverReached` |
| AC-MQ-23 | Skipped resting order retains queue position | `MinQtyRestingSkipTest` | `restingMinQty_skippedOrderRetainsQueuePosition` |
| AC-MQ-24 | MinQty field in MatchingCommand SBE schema | `MinQtyOrderEntryTest` | `translateNewOrder_featureEnabled_commandMinQuantitySet` |

---

## Test Configuration

### JUnit 5 Tags

All test classes are annotated with a JUnit 5 tag to allow selective CI execution:

| Tag | Applied To |
|-----|-----------|
| `@Tag("unit")` | All unit test classes |
| `@Tag("integration")` | `MinQtyAuctionUncrossingTest`, `MinQtyStopLimitIntegrationTest` |
| `@Tag("minqty")` | All classes in this feature |

### Maven Surefire Configuration

Integration tests are excluded from the default `mvn test` pass and run separately:

```xml
<!-- market-matching/pom.xml surefire plugin -->
<configuration>
  <excludedGroups>integration</excludedGroups>
</configuration>

<!-- Separate Maven execution for integration tests -->
<execution>
  <id>integration-tests</id>
  <phase>integration-test</phase>
  <configuration>
    <groups>integration</groups>
  </configuration>
</execution>
```

### Feature Toggle in Tests

Each test class requiring a specific toggle state constructs the engine or harness with an explicit `minFillQtyEnabled` parameter. Tests must not rely on default config values for toggle-sensitive behaviour. Toggle state is set in `@BeforeEach` via the harness builder.

```java
@BeforeEach
void setUp() {
    harness = new MatchingEngineHarness()
        .withMinFillQtyEnabled(true)   // explicit; never implicit
        .build();
}
```

### No-Allocation Assertion (Selected Tests)

For `MinQtySweepBenchmark` and the primary matching path tests, the `OrderEntryPool` and `OrderStatePool` are pre-populated at harness setup. Tests assert that pool exhaustion does not occur (no `PoolExhaustedException` thrown) and that no `OrderEntry` objects are allocated during the sweep. Allocation tracking uses a GC-event counter via `java.lang.management.GarbageCollectorMXBean` where needed, or relies on the pool size being configured significantly larger than the number of orders submitted per test iteration.

---

## Gaps and Risks

### Gaps

| ID | Description |
|----|-------------|
| G-1 | **Iceberg × MinQty interaction tests:** AC coverage does not include an explicit test for an iceberg order where `displayQty < MinQty` but `leavesQty >= MinQty`. The design states that the full `leavesQty` is used for the MinQty check (not `displayQty`). A dedicated test class `MinQtyIcebergInteractionTest` should be created when Feature 023 iceberg test infrastructure is available. |
| G-2 | **Cancel/replace: MinQty unchanged, price/qty change:** `MinQtyCancelReplaceTest` covers MinQty-only changes. A test covering price change + MinQty unchanged (priority reset due to price change, not MinQty) should be added to confirm MinQty is preserved in the re-inserted entry. |
| G-3 | **MinQty=1 edge case:** The requirements note that `MinQty=1` is equivalent to no constraint. No test explicitly verifies this is accepted at pre-trade validation (step 20: `minQty > orderQty` is false; step 20 sub-check: `minQty < 1` is false when `minQty=1`). Should be added as a boundary test in `MinQtyPreTradeValidatorTest`. |
| G-4 | **Property-based / fuzz test:** No randomised property-based test is specified. A fuzz test generating random MinQty values across both sides (including both `minQty=0` and `minQty > 0`) could strengthen confidence in Rule MQ-5. This is a recommendation for future enhancement, not a blocking gap. |

### Risks

| ID | Risk | Mitigation |
|----|------|-----------|
| R-1 | **Pool reset omission:** If `OrderEntry.reset()` or `StopEntry.reset()` does not zero `minQty`, stale values from previous pool cycles will cause incorrect skip decisions. This is identified as the primary correctness risk in `024-minimum-quantity-orders.md §Concurrency Notes`. `MinQtyOrderEntryPoolResetTest` directly targets this risk with explicit pool-cycle tests. |
| R-2 | **FOK dry-run divergence:** `computeFillableQty()` must mirror the live `sweep()` MinQty skip logic exactly. If the dry-run skips orders that the live sweep would fill (or vice versa), FOK orders will be incorrectly accepted or rejected. `MinQtyFokDryRunTest` covers known cases but a divergence introduced by future sweep refactoring would not be automatically caught. Consider adding a shared helper method or an assertion that dry-run and live-sweep skip counts match for the same inputs. |
| R-3 | **Auction uncrossing path isolation:** The test `MinQtyAuctionUncrossingTest` relies on the `AuctionManager` not calling `ClobMatchingEngine.sweep()`. If a refactoring of the auction path inadvertently routes fills through `sweep()`, MinQty constraints would be applied during uncrossing (violating MQ-12). The integration test provides detection but not prevention; the architectural note in `024-minimum-quantity-orders.md §ClobMatchingEngine` should be preserved as a comment in the uncrossing code path. |
| R-4 | **SBE `minQuantity` field at offset 57:** The implementation relies on the `MatchingCommand` SBE schema already having `minQuantity` at offset 57. If a schema version change reorders fields or changes the offset, the session layer and matching layer will silently read wrong field values. AC-MQ-24 (SBE field test) mitigates this by asserting the round-trip value, but no schema-offset-specific test is designed. A dedicated SBE round-trip test for the full `MatchingCommand` layout would reduce this risk. |
| R-5 | **`PRESERVE_ON_DECREASE_ONLY` boundary at equality:** Rule MQ-8 states "If MinQty decreases or is unchanged, queue position is preserved." Tests cover decrease and increase; the equality case (`newMinQty == oldMinQty`) is not explicitly covered in `MinQtyCancelReplaceTest`. Should be added as a boundary test to confirm equality does not inadvertently trigger a tail re-insert. |
