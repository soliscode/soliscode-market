# Test Design: Feature 023 — Iceberg Orders

> Source: docs/system-design/features/023-iceberg-orders/requirements.md, docs/system-design/features/023-iceberg-orders/design.md, docs/tech-design/features/023-iceberg-orders.md, docs/system-design/system/constitution.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

### `market-matching`

| Class | Location | Category |
|-------|----------|----------|
| `IcebergOrderStateTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergRefillSamePriorityTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergRefillDisplayFirstTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergCancelReplaceTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergStopLimitTriggerTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergFullSweepTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergBookInvariantTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Property-based |
| `IcebergSnapshotRoundTripTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergMatchingBenchmark` | `market-matching/src/test/java/com/soliscode/market/matching/` | JMH |
| `IcebergPriorityModeSamePriorityTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |
| `IcebergFinalClipTest` | `market-matching/src/test/java/com/soliscode/market/matching/` | Unit |

### `market-system-tests`

| Class | Location | Category |
|-------|----------|----------|
| `IcebergOrderSystemTest` (Phase 3 extensions) | `market-system-tests/src/test/java/com/soliscode/market/systemtest/` | System |

### `market-session`

| Class | Location | Category |
|-------|----------|----------|
| `IcebergPreTradeValidatorTest` | `market-session/src/test/java/com/soliscode/market/session/` | Unit |
| `IcebergFIXTranslatorTest` | `market-session/src/test/java/com/soliscode/market/session/` | Unit |
| `IcebergExecutionReportBuilderTest` | `market-session/src/test/java/com/soliscode/market/session/` | Unit |

### `market-app`

| Class | Location | Category |
|-------|----------|----------|
| `IcebergConfigValidatorTest` | `market-app/src/test/java/com/soliscode/market/app/` | Unit |

---

## Fixtures and Builders

### `IcebergCommandBuilder`

Builds `MutableMatchingCommand` instances for iceberg tests. Provides fluent methods covering all relevant fields.

```java
// Usage pattern
MutableMatchingCommand cmd = IcebergCommandBuilder.newIcebergBuy()
    .orderId(1001L)
    .instrumentId(1)
    .price(10000L)          // 1.0000 in fixed-point
    .quantity(100L)
    .displayQuantity(10L)
    .sessionId(1)
    .accountId(42)
    .firmId(7)
    .build();
```

Key factory methods:
- `newIcebergBuy()` — LIMIT BUY with displayQuantity > 0
- `newIcebergSell()` — LIMIT SELL with displayQuantity > 0
- `newRegularBuy()` — LIMIT BUY with displayQuantity = 0
- `newMarketBuy()` — MARKET BUY (for rejection tests)
- `newIocBuy()` — IOC BUY (for rejection tests)
- `newFokBuy()` — FOK BUY (for rejection tests)
- `cancelReplace(long orderId)` — CancelReplace template

### `IcebergMatchingEngineFixture`

Wraps `ClobMatchingEngine` construction with default iceberg configuration. Provides helper methods to submit orders and capture resulting `MatchingEvent` lists and `BookChanged` events.

```java
// Usage pattern
IcebergMatchingEngineFixture f = new IcebergMatchingEngineFixture(
    IcebergPriorityMode.SAME_PRIORITY,
    IcebergDisplayChangePriority.RESET,
    IcebergHiddenChangePriority.RESET
);

f.submitBid(orderId, price, totalQty, displayQty);
List<MatchingEvent> events = f.submitAsk(aggressorId, price, qty);
```

Internally holds:
- Pre-configured `ClobMatchingEngine` instance
- `OrderEntryPool` and `ArrayDequePool` sized for tests (e.g., 256 entries)
- `OrderManager` with a backing `LongHashMap`
- `OrderBook` for bids and asks
- Captured `BookChanged` events from `InstrumentProcessor`-equivalent callback

### `OrderStateAssert`

Custom AssertJ assertion for `OrderState` to enable fluent multi-field assertions.

```java
// Usage pattern
assertThat(state)
    .hasDisplayQty(10L)
    .hasHiddenQty(80L)
    .isIceberg()
    .hasLeavesQty(90L);
```

### `MatchingEventAssert`

Custom AssertJ assertion for `MatchingEvent`.

```java
assertThat(event)
    .hasExecType(ExecType.PARTIAL_FILL)
    .hasCumQty(10L)
    .hasLeavesQty(90L);
```

### `IcebergPreTradeFixture`

Minimal `PreTradeValidator` setup for iceberg-specific tests: provides an `InstrumentConfig` with configurable `minDisplayQty`, and populates `MarketStateManager` to OPEN.

---

## Unit Tests

### `IcebergOrderStateTest`

Tests `OrderState` field initialization, reset, and iceberg flag semantics.

| Method | Rule | AC |
|--------|------|----|
| `isIceberg_setTrueWhenDisplayQtyPositiveAndLessThanTotal` | ICE-1 | AC-ICE-01 |
| `isIceberg_falseWhenDisplayQtyEqualsTotal` | ICE-1, ICE-2 | AC-ICE-13 |
| `isIceberg_falseWhenDisplayQtyZero` | ICE-1 | — |
| `reset_clearsAllIcebergFields` | ICE-1 | — |
| `initialHiddenQty_equalsTotalMinusDisplay` | ICE-1 | AC-ICE-01 |

```java
// Example test structure
@Test
void isIceberg_setTrueWhenDisplayQtyPositiveAndLessThanTotal() {
    OrderState state = new OrderState();
    state.reset();
    state.displayQty = 10L;
    state.hiddenQty = 90L;
    state.isIceberg = true;

    assertThat(state.isIceberg).isTrue();
    assertThat(state.displayQty).isEqualTo(10L);
    assertThat(state.hiddenQty).isEqualTo(90L);
}
```

---

### `IcebergRefillSamePriorityTest`

Tests refill behavior in `SAME_PRIORITY` mode. Each test uses `IcebergMatchingEngineFixture` configured with `IcebergPriorityMode.SAME_PRIORITY`.

| Method | Rule | AC |
|--------|------|----|
| `newIcebergOrder_restsWithDisplayedQtyOnly` | ICE-1, ICE-3 | AC-ICE-01 |
| `bookChanged_reportsDisplayedQtyOnly` | ICE-6 | AC-ICE-23 |
| `partialFillOfClip_decrementsClipInPlace_noRefill` | ICE-3 | AC-ICE-02 |
| `fullFillOfClip_triggersRefill_newClipAtTailOfLevel` | ICE-3 | AC-ICE-02 |
| `refill_newTimestamp_losesTimePriorityVsExistingOrders` | ICE-3 | AC-ICE-03 |
| `refill_clipSizeIsMinOfDisplayQtyAndHiddenQty` | ICE-3 | AC-ICE-02 |
| `refill_decrementsHiddenQtyByClipSize` | ICE-3 | AC-ICE-02 |
| `finalStub_clipSmallerThanDisplayQty_noMinDisplayQtyViolation` | ICE-3 | AC-ICE-05 |
| `fullFill_leavesQtyZero_cumQtyEqualsTotalQty` | ICE-3 | AC-ICE-06 |
| `refillDoesNotProduceExecutionReport` | ICE-7 | AC-ICE-08 |
| `refillProducesBookChangedEvent` | ICE-6 | AC-ICE-23 |
| `hiddenQtyZeroAfterLastRefill_noFurtherRefill` | ICE-3 | AC-ICE-06 |
| `executionReport_leavesQtyAndCumQtyBasedOnTotalQty` | ICE-7 | AC-ICE-07 |

```java
// Example: refill places new clip at tail, behind earlier order at same price
@Test
void refill_newTimestamp_losesTimePriorityVsExistingOrders() {
    // Place iceberg at price 100 (displayQty=10, totalQty=100)
    f.submitBid(ORDER_ID_ICE, 100L, 100L, 10L);
    // Place regular order at same price, later timestamp
    f.submitBid(ORDER_ID_REG, 100L, 5L, 0L);
    // Aggressive sell fills the iceberg's displayed clip (10)
    List<MatchingEvent> events = f.submitAsk(ORDER_ID_AGG, 100L, 15L);

    // After 10 consumed: refill goes to tail, behind ORDER_ID_REG
    // Regular order (5) should fill next, then refilled iceberg clip
    assertThat(events).hasSize(2);
    assertThat(events.get(0)).hasFilledQty(10L); // iceberg clip
    assertThat(events.get(1)).hasFilledQty(5L);  // regular order
    // Remaining aggressive qty (0) done; iceberg refill still resting at tail
}
```

---

### `IcebergRefillDisplayFirstTest`

Tests refill behavior in `DISPLAY_FIRST` mode. Uses `IcebergMatchingEngineFixture` configured with `IcebergPriorityMode.DISPLAY_FIRST`.

| Method | Rule | AC |
|--------|------|----|
| `displayFirst_regularOrderAtSamePrice_fillsBeforeHiddenReserve` | ICE-4 | AC-ICE-15 |
| `displayFirst_icebergDisplayedClip_fillsBeforeHiddenReserve` | ICE-4 | AC-ICE-16 |
| `displayFirst_refillDeferred_untilAllDisplayedOrdersConsumed` | ICE-4 | AC-ICE-15 |
| `displayFirst_afterAllDisplayedConsumed_hiddenBecomeEligible` | ICE-4 | AC-ICE-15, AC-ICE-16 |
| `displayFirst_multipleIcebergsAtSameLevel_allDeferSimultaneously` | ICE-4 | AC-ICE-15 |
| `displayFirst_onlyIcebergHiddenRemainsAtLevel_becomesEligible` | ICE-4 | AC-ICE-15 |
| `samePriority_icebergClipCompetesEquallyWithRegularOrders` | ICE-4 | AC-ICE-14 |

```java
// Example: DISPLAY_FIRST defers refill
@Test
void displayFirst_regularOrderAtSamePrice_fillsBeforeHiddenReserve() {
    // Iceberg at price 100 (displayQty=10, totalQty=100)
    f.submitBid(ORDER_ID_ICE, 100L, 100L, 10L);
    // Regular order at same price, later timestamp
    f.submitBid(ORDER_ID_REG, 100L, 5L, 0L);

    // Aggressive sell of 20: fills iceberg clip (10), then regular (5),
    // then triggers deferred refill, then fills refilled iceberg clip (5)
    List<MatchingEvent> events = f.submitAsk(ORDER_ID_AGG, 100L, 20L);

    // Fill order: iceberg clip (10) -> regular (5) -> refilled iceberg (5)
    assertThat(events).extracting(MatchingEvent::cumulativeQty)
        .containsExactlyInAnyOrder(/* totals as expected */);
}
```

---

### `IcebergFullSweepTest`

Tests aggressive orders that produce multiple refills in a single `submit()` call.

| Method | Rule | AC |
|--------|------|----|
| `largeAggressor_sweepsThroughMultipleRefills_inOneSweep` | ICE-3 | AC-ICE-04 |
| `largeAggressor_correctFillEventsEachClip` | ICE-7 | AC-ICE-04, AC-ICE-07 |
| `sweepExhaustsAllClips_iceberg_fullyFilled` | ICE-3 | AC-ICE-06 |
| `sweepPartiallyFillsLastClip_icebergRemaindsOnBook` | ICE-3 | — |
| `smpCheck_appliedToRefillClip_ifSameAccountAsAggressor` | ICE-3 | — |
| `crossLevelSweep_firstLevelPendingRefillsProcessedBeforeSecondLevel` | ICE-4 | — |

---

### `IcebergCancelReplaceTest`

Tests all cancel/replace variants on iceberg orders.

| Method | Rule | AC |
|--------|------|----|
| `cancelReplace_priceChange_resetsEntireIceberg` | ICE-5 | AC-ICE-17 |
| `cancelReplace_priceChange_newHiddenQtyRecalculated` | ICE-5 | AC-ICE-17 |
| `cancelReplace_displayQtyChange_resetMode_clipMovedToTail` | ICE-5 | AC-ICE-18 |
| `cancelReplace_displayQtyChange_preserveMode_clipUpdatedInPlace` | ICE-5 | AC-ICE-19 |
| `cancelReplace_hiddenQtyChange_resetMode_clipMovedToTail` | ICE-5 | AC-ICE-20 |
| `cancelReplace_hiddenQtyChange_preserveMode_hiddenUpdated_clipUnchanged` | ICE-5 | AC-ICE-21 |
| `cancelReplace_newTotalQtyTooSmall_rejected` | ICE-5 | AC-ICE-22 |
| `cancelReplace_newDisplayQtyBelowMinDisplayQty_rejected` | ICE-5 | — |
| `cancelReplace_nonIcebergOrder_usesStandardCancelReplaceLogic` | ICE-5 | — |
| `cancelReplace_priceChange_emitsReplaceEvent` | ICE-5 | AC-ICE-17 |

```java
// Example: price change always resets regardless of change-priority config
@Test
void cancelReplace_priceChange_resetsEntireIceberg() {
    f.submitBid(ORDER_ID_ICE, 100L, 100L, 10L);

    // Cancel/replace to new price
    MutableMatchingCommand crCmd = IcebergCommandBuilder.cancelReplace(ORDER_ID_ICE)
        .price(101L).quantity(100L).displayQuantity(10L).build();
    List<MatchingEvent> events = f.submit(crCmd);

    // Expect Replace event; order now at 101 tail
    assertThat(events).anySatisfy(e -> assertThat(e.execType()).isEqualTo(ExecType.REPLACE));
    assertThat(f.bestBidPrice()).isEqualTo(101L);
}
```

---

### `IcebergStopLimitTriggerTest`

Tests iceberg behavior for stop-limit orders: storage on stop list and activation on trigger.

| Method | Rule | AC |
|--------|------|----|
| `stopLimitIceberg_restsOnStopList_fullQtyStored` | ICE-1 | AC-ICE-24 |
| `stopLimitIceberg_noDisplayHiddenSplitOnStopList` | ICE-1 | AC-ICE-24 |
| `stopTrigger_convertsToLimitIceberg_firstClipPlacedAtLevel` | ICE-3 | AC-ICE-24 |
| `stopTrigger_hiddenReservePopulatedCorrectly` | ICE-3 | AC-ICE-24 |
| `stopTrigger_icebergBehaviorNormalAfterActivation` | ICE-3 | AC-ICE-24 |
| `stopLimitIceberg_displayQtyStoredInStopEntry` | ICE-1 | AC-ICE-24 |

---

### `IcebergPreTradeValidatorTest`

Tests session-layer rejection rules for iceberg orders. Uses `IcebergPreTradeFixture`.

| Method | Rule | AC |
|--------|------|----|
| `marketOrder_withDisplayQty_rejected_ordRejReason0` | ICE-1 | AC-ICE-09 |
| `iocOrder_withDisplayQty_rejected` | ICE-1 | AC-ICE-10 |
| `fokOrder_withDisplayQty_rejected` | ICE-1 | AC-ICE-11 |
| `displayQtyBelowMinDisplayQty_rejected_ordRejReason3` | ICE-2 | AC-ICE-12 |
| `displayQtyGreaterThanTotalQty_treatedAsRegularOrder` | ICE-2 | AC-ICE-13 |
| `displayQtyEqualToTotalQty_treatedAsRegularOrder` | ICE-2 | AC-ICE-13 |
| `displayQtyZero_treatedAsRegularOrder` | ICE-1 | — |
| `limitOrder_withValidDisplayQty_accepted` | ICE-2 | AC-ICE-01 |
| `stopLimitOrder_withValidDisplayQty_accepted` | ICE-1 | — |
| `perInstrumentMinDisplayQty_overridesGlobalFallback` | ICE-2 | AC-ICE-12 |
| `globalMinDisplayQtyFallback_usedWhenPerInstrumentAbsent` | ICE-2 | AC-ICE-12 |

```java
// Example: IOC + iceberg rejected at session layer
@Test
void iocOrder_withDisplayQty_rejected() {
    FIXMessage newOrder = FIXBuilder.newOrderSingle()
        .orderType(OrdType.LIMIT)
        .timeInForce(TimeInForce.IMMEDIATE_OR_CANCEL)
        .displayQty(10)
        .quantity(100)
        .build();

    PreTradeResult result = validator.validate(newOrder, sessionContext);

    assertThat(result.isRejected()).isTrue();
    assertThat(result.ordRejReason()).isEqualTo(0);
    assertThat(result.text()).isEqualTo("Iceberg not supported for this order type");
}
```

---

### `IcebergFIXTranslatorTest`

Tests FIX tag extraction for iceberg display quantity in `FIXTranslator`.

| Method | Rule | AC |
|--------|------|----|
| `tag1138_present_usedAsDisplayQty` | ICE-8 | — |
| `tag210_present_usedAsDisplayQty` | ICE-8 | — |
| `tag1138_and_tag210_present_tag1138_takePrecedence` | ICE-8 | — |
| `neitherTag_present_displayQtyIsZero` | ICE-8 | — |
| `cancelReplace_extractsNewDisplayQtyFromMessage` | ICE-8 | — |
| `displayQtyGreaterThanTotalQty_setToZeroBeforeCommandEncoding` | ICE-2 | AC-ICE-13 |

```java
// Example: tag 1138 takes precedence over tag 210
@Test
void tag1138_and_tag210_present_tag1138_takePrecedence() {
    FIXMessage msg = new FIXMessage();
    msg.setField(new StringField(1138, "15"));
    msg.setField(new StringField(210,  "20"));

    MatchingCommand cmd = translator.translate(msg, sessionContext);

    assertThat(cmd.displayQuantity()).isEqualTo(15L);
}
```

---

### `IcebergExecutionReportBuilderTest`

Tests that `ExecutionReportBuilder` includes and omits FIX tag 210 correctly.

| Method | Rule | AC |
|--------|------|----|
| `icebergOrder_executionReport_includesMaxFloor_tag210` | ICE-8 | AC-ICE-25 |
| `icebergOrder_tag210_echoesOriginalDisplayQty` | ICE-8 | AC-ICE-25 |
| `regularOrder_executionReport_omitsTag210` | ICE-8 | — |
| `icebergFill_leavesQtyReflectsTotalRemaining_notClipOnly` | ICE-7 | AC-ICE-07 |
| `icebergFill_cumQtyReflectsTotalFilled` | ICE-7 | AC-ICE-07 |
| `icebergNew_executionReport_orderQtyEqualsTotalQty` | ICE-7 | — |

```java
// Example: MaxFloor tag included for iceberg, omitted for regular
@Test
void icebergOrder_executionReport_includesMaxFloor_tag210() {
    OrderContext ctx = new OrderContext();
    ctx.setDisplayQty(10L);
    // ... populate other required fields

    Message report = builder.build(fillEvent, ctx);

    assertThat(report.isSetField(210)).isTrue();
    assertThat(report.getString(210)).isEqualTo("10");
}

@Test
void regularOrder_executionReport_omitsTag210() {
    OrderContext ctx = new OrderContext();
    ctx.setDisplayQty(0L);

    Message report = builder.build(fillEvent, ctx);

    assertThat(report.isSetField(210)).isFalse();
}
```

---

### `IcebergSnapshotRoundTripTest`

Tests that `SnapshotWriter` and `SnapshotLoader` correctly persist and recover iceberg state.

| Method | Rule | AC |
|--------|------|----|
| `snapshot_icebergOrder_persists_displayQty_hiddenQty` | Dep 009 | — |
| `snapshot_load_reconstructs_isIcebergFlag` | Dep 009 | — |
| `snapshot_load_icebergOrderResumesRefillBehaviorCorrectly` | Dep 009 | — |
| `snapshot_regularOrder_displayQtyAndHiddenQtyAreZero` | Dep 009 | — |
| `snapshot_stopListEntry_displayQtyPersisted` | Dep 009 | AC-ICE-24 |
| `snapshot_load_oldFormatVersion_absenceOfIcebergFieldsTreatedAsZero` | Dep 009 | — |
| `snapshot_partiallyFilledIceberg_hiddenQtyReflectsConsumedRefills` | Dep 009 | — |

---

### `IcebergConfigValidatorTest`

Tests `MarketConfigValidator` iceberg-related constraints.

| Method | Rule | AC |
|--------|------|----|
| `globalMinDisplayQtyLessThan1_failsValidation` | ICE-2 | — |
| `globalMinDisplayQtyEquals1_passes` | ICE-2 | — |
| `perInstrumentMinDisplayQtyLessThan1_failsValidation` | ICE-2 | — |
| `perInstrumentMinDisplayQtyAbsent_noValidationError` | ICE-2 | — |
| `validIcebergPriorityEnum_passes` | ICE-4 | — |
| `validDisplayChangePriorityEnum_passes` | ICE-5 | — |
| `validHiddenChangePriorityEnum_passes` | ICE-5 | — |

---

### `IcebergBookInvariantTest`

Property-based tests validating no-crossed-book invariant (AC-ICE-27, constitution NFR N-05). These tests use a random sequence generator to submit mixes of iceberg and regular orders, cancels, and cancel/replaces, then assert the book invariant after each operation.

| Method | Rule | AC |
|--------|------|----|
| `noCrossedBook_afterRandomIcebergSubmitsAndCancels` | N-05 | AC-ICE-27 |
| `noCrossedBook_afterMixedIcebergAndRegularOrders` | N-05 | AC-ICE-27 |
| `noCrossedBook_afterIcebergCancelReplaceSequences` | N-05 | AC-ICE-27 |
| `noCrossedBook_samePriorityMode_afterSweepWithRefills` | N-05 | AC-ICE-27 |
| `noCrossedBook_displayFirstMode_afterSweepWithDeferredRefills` | N-05 | AC-ICE-27 |

```java
// Example: invariant check helper
private void assertNoCrossedBook(IcebergMatchingEngineFixture f) {
    Long bestBid = f.bestBidPrice();
    Long bestAsk = f.bestAskPrice();
    if (bestBid != null && bestAsk != null) {
        assertThat(bestBid).isLessThan(bestAsk);
    }
}
```

---

## Integration Tests

### End-to-End Flow Tests (within `market-matching` using `InstrumentProcessor` directly)

These tests wire `ClobMatchingEngine`, `OrderManager`, `OrderBook`, `StopList`, and `InstrumentProcessor` together without Spring, exercising the full matching-thread execution path.

| Class | Method | AC |
|-------|--------|----|
| `IcebergEndToEndTest` | `icebergOrder_accepted_newExecReport_followedByBookChanged` | AC-ICE-01, AC-ICE-23 |
| `IcebergEndToEndTest` | `aggressorSweep_multipleRefills_correctFillSequence` | AC-ICE-04 |
| `IcebergEndToEndTest` | `cancelAll_cancelsEntireIceberg_displayedAndHidden` | AC-ICE-26 |
| `IcebergEndToEndTest` | `cancelOnDisconnect_cancelAllForSession_icebergCancelled` | AC-ICE-26 |
| `IcebergEndToEndTest` | `stopLimitIceberg_fullLifecycle_trigger_refill_fill` | AC-ICE-24 |
| `IcebergEndToEndTest` | `icebergInBookChanged_displayedQtyOnly_hiddenNotIncluded` | AC-ICE-23 |

---

## Performance Tests (JMH)

### `IcebergMatchingBenchmark`

Located in `market-matching/src/test/java/com/soliscode/market/matching/IcebergMatchingBenchmark.java`. Run after `mvn package` with:

```bash
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10
```

| Benchmark method | Scenario | Target |
|------------------|----------|--------|
| `submitIcebergNewOrder` | Single iceberg LIMIT order submission (no match) | p99 ≤ 1 µs |
| `submitIcebergWithOneRefill` | Aggressive order consuming one iceberg clip and triggering one refill | p99 ≤ 2 µs |
| `submitIcebergWithTenRefills` | Aggressive order consuming 10 sequential clips from the same iceberg | p99 ≤ 10 µs |
| `submitMixedIcebergAndRegular` | 50% iceberg / 50% regular order mix, price-time priority SAME_PRIORITY | p99 ≤ 1 µs |
| `submitDisplayFirstModeRefill` | DISPLAY_FIRST deferred-refill path: full level exhaustion, then refill | p99 ≤ 2 µs |

Benchmark setup notes:
- Use `@State(Scope.Thread)` per-thread state with pre-allocated command arrays (no allocation in benchmark body)
- Book pre-populated in `@Setup(Level.Iteration)` so JIT is warmed before measurement begins
- Verify zero allocation in hot path with `-prof gc` or `jvm.gc.allocationRate` assertion

---

## Acceptance Criteria Coverage

| AC | Criterion | Test class(es) | Method(s) |
|----|-----------|----------------|-----------|
| AC-ICE-01 | Limit order displayQty=10 rests with 10 visible; BookChanged shows 10 | `IcebergRefillSamePriorityTest`, `IcebergEndToEndTest` | `newIcebergOrder_restsWithDisplayedQtyOnly`, `bookChanged_reportsDisplayedQtyOnly` |
| AC-ICE-02 | Fill clip triggers refill at tail; hiddenQty decremented | `IcebergRefillSamePriorityTest` | `fullFillOfClip_triggersRefill_newClipAtTailOfLevel`, `refill_decrementsHiddenQtyByClipSize` |
| AC-ICE-03 | Refilled clip has new timestamp, loses time priority | `IcebergRefillSamePriorityTest` | `refill_newTimestamp_losesTimePriorityVsExistingOrders` |
| AC-ICE-04 | Large aggressor sweeps multiple refills in one submit() | `IcebergFullSweepTest` | `largeAggressor_sweepsThroughMultipleRefills_inOneSweep` |
| AC-ICE-05 | Final stub smaller than displayQty; no min-display-qty violation | `IcebergRefillSamePriorityTest` | `finalStub_clipSmallerThanDisplayQty_noMinDisplayQtyViolation` |
| AC-ICE-06 | Fully filled iceberg: LeavesQty=0, CumQty=totalQty | `IcebergRefillSamePriorityTest`, `IcebergFullSweepTest` | `fullFill_leavesQtyZero_cumQtyEqualsTotalQty`, `sweepExhaustsAllClips_iceberg_fullyFilled` |
| AC-ICE-07 | ExecutionReport LeavesQty/CumQty based on total qty | `IcebergRefillSamePriorityTest`, `IcebergExecutionReportBuilderTest` | `executionReport_leavesQtyAndCumQtyBasedOnTotalQty`, `icebergFill_leavesQtyReflectsTotalRemaining_notClipOnly` |
| AC-ICE-08 | Refill does not produce ExecutionReport | `IcebergRefillSamePriorityTest` | `refillDoesNotProduceExecutionReport` |
| AC-ICE-09 | Market order + displayQty → rejected OrdRejReason=0 | `IcebergPreTradeValidatorTest` | `marketOrder_withDisplayQty_rejected_ordRejReason0` |
| AC-ICE-10 | IOC + displayQty → rejected | `IcebergPreTradeValidatorTest` | `iocOrder_withDisplayQty_rejected` |
| AC-ICE-11 | FOK + displayQty → rejected | `IcebergPreTradeValidatorTest` | `fokOrder_withDisplayQty_rejected` |
| AC-ICE-12 | displayQty < min-display-qty → rejected OrdRejReason=3 | `IcebergPreTradeValidatorTest` | `displayQtyBelowMinDisplayQty_rejected_ordRejReason3` |
| AC-ICE-13 | displayQty > totalQty → treated as regular order | `IcebergPreTradeValidatorTest`, `IcebergFIXTranslatorTest` | `displayQtyGreaterThanTotalQty_treatedAsRegularOrder`, `displayQtyGreaterThanTotalQty_setToZeroBeforeCommandEncoding` |
| AC-ICE-14 | SAME_PRIORITY: iceberg clip competes equally with regular orders | `IcebergRefillDisplayFirstTest` | `samePriority_icebergClipCompetesEquallyWithRegularOrders` |
| AC-ICE-15 | DISPLAY_FIRST: regular order at same price fills before hidden reserve | `IcebergRefillDisplayFirstTest` | `displayFirst_regularOrderAtSamePrice_fillsBeforeHiddenReserve` |
| AC-ICE-16 | DISPLAY_FIRST: iceberg displayed clip fills before hidden reserve | `IcebergRefillDisplayFirstTest` | `displayFirst_icebergDisplayedClip_fillsBeforeHiddenReserve` |
| AC-ICE-17 | Cancel/replace price change resets entire iceberg | `IcebergCancelReplaceTest` | `cancelReplace_priceChange_resetsEntireIceberg` |
| AC-ICE-18 | Cancel/replace display qty change, RESET mode: clip moved to tail | `IcebergCancelReplaceTest` | `cancelReplace_displayQtyChange_resetMode_clipMovedToTail` |
| AC-ICE-19 | Cancel/replace display qty change, PRESERVE mode: clip updated in place | `IcebergCancelReplaceTest` | `cancelReplace_displayQtyChange_preserveMode_clipUpdatedInPlace` |
| AC-ICE-20 | Cancel/replace hidden qty change, RESET mode: clip moved to tail | `IcebergCancelReplaceTest` | `cancelReplace_hiddenQtyChange_resetMode_clipMovedToTail` |
| AC-ICE-21 | Cancel/replace hidden qty change, PRESERVE mode: hidden updated, clip unchanged | `IcebergCancelReplaceTest` | `cancelReplace_hiddenQtyChange_preserveMode_hiddenUpdated_clipUnchanged` |
| AC-ICE-22 | Cancel/replace new totalQty < cumQty + displayQty → rejected | `IcebergCancelReplaceTest` | `cancelReplace_newTotalQtyTooSmall_rejected` |
| AC-ICE-23 | BookChanged reports only displayed quantity | `IcebergRefillSamePriorityTest`, `IcebergEndToEndTest` | `bookChanged_reportsDisplayedQtyOnly`, `icebergInBookChanged_displayedQtyOnly_hiddenNotIncluded` |
| AC-ICE-24 | Stop-limit iceberg: stop triggers, first clip placed on book | `IcebergStopLimitTriggerTest`, `IcebergEndToEndTest` | `stopTrigger_convertsToLimitIceberg_firstClipPlacedAtLevel`, `stopLimitIceberg_fullLifecycle_trigger_refill_fill` |
| AC-ICE-25 | ExecutionReport includes MaxFloor (tag 210) | `IcebergExecutionReportBuilderTest` | `icebergOrder_executionReport_includesMaxFloor_tag210` |
| AC-ICE-26 | CancelAll cancels entire iceberg (displayed + hidden) | `IcebergEndToEndTest` | `cancelAll_cancelsEntireIceberg_displayedAndHidden` |
| AC-ICE-27 | No crossed book after any sequence of iceberg operations | `IcebergBookInvariantTest` | all invariant methods |

---

## Test Configuration

### Module placement

All matching-layer tests (`IcebergOrderStateTest`, `IcebergRefillSamePriorityTest`, `IcebergRefillDisplayFirstTest`, `IcebergCancelReplaceTest`, `IcebergStopLimitTriggerTest`, `IcebergFullSweepTest`, `IcebergBookInvariantTest`, `IcebergSnapshotRoundTripTest`, `IcebergEndToEndTest`) live in `market-matching`.

All session-layer tests (`IcebergPreTradeValidatorTest`, `IcebergFIXTranslatorTest`, `IcebergExecutionReportBuilderTest`) live in `market-session`.

Configuration validator tests (`IcebergConfigValidatorTest`) live in `market-app`.

JMH benchmarks (`IcebergMatchingBenchmark`) live in `market-matching` under `src/test/java` and are activated by the `benchmarks` Maven profile.

### No Spring context

All matching-layer and session-layer unit tests are plain JUnit 5 tests with no `@SpringBootTest` or Spring context. `ClobMatchingEngine`, `OrderManager`, `PreTradeValidator`, `FIXTranslator`, and `ExecutionReportBuilder` are annotation-free (`market-matching` and `market-session` have no framework imports); they are instantiated directly in test constructors or `@BeforeEach`.

`IcebergConfigValidatorTest` in `market-app` may use a minimal Spring `ApplicationContext` or instantiate `MarketConfigValidator` directly with a `MarketProperties` object.

### Iceberg configuration defaults under test

Unless a test explicitly verifies a specific mode, use these defaults to minimize test setup noise:

| Setting | Test default |
|---------|-------------|
| `IcebergPriorityMode` | `SAME_PRIORITY` |
| `IcebergDisplayChangePriority` | `RESET` |
| `IcebergHiddenChangePriority` | `RESET` |
| `minDisplayQty` (global) | `1` |

Tests that exercise `DISPLAY_FIRST`, `PRESERVE`, or non-default `minDisplayQty` instantiate a dedicated `IcebergMatchingEngineFixture` or `IcebergPreTradeFixture` with explicit configuration.

### Pool sizing for tests

Tests use small pool sizes (e.g., `orderStatePoolSize=256`, `orderEntryPoolSize=256`, `stopEntryPoolSize=64`) to catch pool-exhaustion edge cases without requiring large memory allocation in CI.

### Deterministic timestamps

`ClobMatchingEngine` must accept an injectable `Clock` (or `LongSupplier` for `nextNanos()`) to enable deterministic ordering assertions in refill timestamp tests. Tests inject a monotonically incrementing stub clock.

---

## Gaps and Risks

| Gap / Risk | Severity | Notes |
|------------|----------|-------|
| `DISPLAY_FIRST` deferred-refill path complexity | High | The multi-pass sweep across a price level with deferred pending-refill orders is the most complex new code path. Tests for this mode should cover: single iceberg, multiple icebergs, mixed iceberg/regular at same level, and the edge case where only hidden reserve remains at a level. |
| Pool exhaustion during pending-refill window | Medium | In `DISPLAY_FIRST` mode, a `pendingRefillEntry` reference held in `OrderState` keeps the `OrderEntry` off the pool. If pool exhaustion occurs while entries are in this pending state, the rejection policy and pool accounting must be verified. A dedicated test case is needed. |
| Interaction with SMP on refilled clip | Medium | Self-match prevention is applied per candidate resting order. After a refill, the same order (same `accountId`/`firmId`) reappears with a new entry timestamp. If the aggressor is from the same account, SMP must trigger on the refilled clip. This interaction is noted in `IcebergFullSweepTest.smpCheck_appliedToRefillClip_ifSameAccountAsAggressor` but requires `SelfMatchPrevention` to be configured in the fixture. |
| Snapshot format version migration | Medium | `IcebergSnapshotRoundTripTest.snapshot_load_oldFormatVersion_absenceOfIcebergFieldsTreatedAsZero` covers backward compatibility but requires an actual old-format snapshot binary fixture file, which must be created and committed before the test can be written. |
| `DISPLAY_FIRST` with cross-level sweep ordering | Medium | The design states: "when an aggressive order moves to a second price level while the first level has pending refills already enqueued, the refill events at the first level are processed before the match at the second level begins." A test for this cross-level ordering is listed in `IcebergFullSweepTest` but is architecturally subtle and may expose issues in the `submit()` loop structure. |
| Iceberg in auction uncrossing | Out of scope | Feature 016 owns the detailed interaction between iceberg total qty and auction indicative calculations. No tests for auction-phase iceberg behavior belong in this feature's test suite. |
| Concurrency: `pendingRefillEntry` reference visibility | Low | All iceberg state is single-threaded per instrument; no cross-thread sharing. No concurrency tests needed for iceberg state itself. Standard matching-thread isolation tests in Feature 001 cover the threading model. |
| Property-based test coverage depth | Medium | `IcebergBookInvariantTest` uses a random sequence generator. The generator must produce realistic sequences (iceberg orders with varying displayQty/totalQty ratios, cancel/replaces that change price/displayQty/hiddenQty, sweeps that cross multiple levels). A weak generator reduces the value of these tests. Consider using a seeded random and recording seeds of failing sequences for reproducibility. |
