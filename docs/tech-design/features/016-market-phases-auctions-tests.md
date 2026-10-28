# Test Design: Feature 016 — Market Phases and Auctions

> Source: docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md,
> docs/tech-design/reference/framework-patterns.md,
> docs/system-design/features/016-market-phases-auctions/requirements.md,
> docs/system-design/features/016-market-phases-auctions/design.md,
> docs/tech-design/features/016-market-phases-auctions.md,
> docs/system-design/system/constitution.md
>
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

### market-api

| Test Class | Type | Purpose |
|------------|------|---------|
| `TradingStateTest` | Unit | Enum helpers: `acceptsLimitOrders()`, `matchingActive()`, `bookFrozen()` |
| `AuctionSubPhaseTest` | Unit | Enum values and ordinal stability |

### market-matching

| Test Class | Type | Purpose |
|------------|------|---------|
| `InstrumentStateStoreTest` | Unit | State transitions, legal/illegal transition detection, daily counter reset |
| `MaxVolumeAuctionStrategyTest` | Unit | AU-2: volume maximization, minimum-surplus tie-break, reference-price tie-break, high-price tie-break |
| `MaxVolumeMidpointAuctionStrategyTest` | Unit | AU-3: midpoint tie-breaking; AU-5: no crossing orders |
| `AuctionManagerTest` | Unit | Orchestration: fill production, ClosingPriceStore update, stop trigger return value, no-crossing-orders path |
| `AuctionManagerOpeningAuctionTest` | Unit | AC-MP-08, AC-MP-09: opening-auction uncrossing through `AuctionManager.runAuction(..., isClosingAuction=false)` against the production `MaxVolumeAuctionStrategy` and a real pair of `OrderBook` instances; reference-price tie-break; assertion that the closing-price store is NOT written |
| `AuctionManagerClosingAuctionTest` | Unit | AC-MP-25: closing-auction uncrossing through `AuctionManager.runAuction(..., isClosingAuction=true)`; verifies the `ClosingPriceStore.set` side-effect; covers buy-side and sell-side imbalance cases (matched volume = min(buy, sell)); no-crossing leaves an existing closing price unchanged |
| `CircuitBreakerMonitorTest` | Unit | CB-1: breach detection; CB-2: cooldown; cap reached path; LAST_TRADE vs LAST_AUCTION reference |
| `PostCloseManagerTest` | Unit | TRADE_AT_LAST accept, TRADE_AT_LAST reject, NO_ENTRY reject, cancel passthrough |
| `ClosingPriceStoreTest` | Unit | Set/get per instrument, resetAll, initial value 0 |
| `InstrumentProcessorPhaseTest` | Unit | State guard rejections during frozen states; CB pending transition flag; deferred transition mechanism; POST_CLOSE delegation |
| `InstrumentProcessorStateTransitionTest` | Unit | AC-MP-45/46: matching-layer STATE_TRANSITION command path, NEW-rejection in HALTED, CANCEL pass-through, HALTED → CONTINUOUS resume immediacy, auction-uncrossing deferment |
| `InstrumentProcessorAuctionFlowTest` | Integration | Opening/closing/intraday auction full flow; stop trigger after uncross; collection timer deadline guard |
| `InstrumentProcessorCircuitBreakerTest` | Integration | CB trigger during sweep; remainder cancelled; cap-reached path triggers HALTED |
| `InstrumentProcessorPostCloseTest` | Integration | TRADE_AT_LAST matching; window expiry cancels resting orders; NO_ENTRY rejects all |
| `InstrumentProcessorHaltSuspendTest` | Integration | HALTED order rejection; SUSPENDED order rejection; HALTED → CONTINUOUS; HALTED → INTRADAY_AUCTION; SUSPENDED → HALTED |
| `OrderManagerCancelAllSentinelTest` | Unit | `ALL_SESSIONS_SENTINEL` cancels all resting orders regardless of session |
| `AuctionStrategyBenchmark` | JMH | Uncrossing throughput for MAX_VOLUME and MAX_VOLUME_MIDPOINT |

### market-session

| Test Class | Type | Purpose |
|------------|------|---------|
| `PreTradeValidatorPhaseEnforcementTest` | Unit | Rule PH-11 compatibility table: all 10 states × all order-type categories |

### market-app

| Test Class | Type | Purpose |
|------------|------|---------|
| `MarketConfigValidatorPhaseTest` | Unit | New validation rules: CB threshold, cooldown, post-close-seconds, intraday-collection-seconds, time ordering |
| `TradingSchedulerLifecycleTest` | Integration | Scheduled StateTransition commands dispatched at correct times; collection timer; POST_CLOSE window timer |
| `FullDailyLifecycleTest` | Integration (AC-MP-39) | End-to-end: CLOSED → PRE_OPEN → OPENING_AUCTION → CONTINUOUS → PRE_CLOSE → CLOSING_AUCTION → POST_CLOSE → CLOSED |

### market-system-tests

| Test Class | Type | Purpose |
|------------|------|---------|
| `TradingStateSystemTest` | System | AC-MP-33/35/43/44: end-to-end HALT/SUSPEND/CLOSED rejection at session layer over a real FIX session, per-instrument isolation via `SessionTradingStateCache`, HALT → CONTINUOUS resume |

---

## Fixtures and Builders

### `OrderBookFixture`

Builds a populated `OrderBook` (bids and asks `SortedLongKeyMap<ArrayDeque<OrderEntry>>`) for use in auction strategy tests. Provides factory methods:

```
OrderBookFixture.withBids(long... prices)          // one order per price level, qty=100
OrderBookFixture.withBidsAndQuantities(long[] prices, long[] qtys)
OrderBookFixture.withAsks(long... prices)
OrderBookFixture.withAsksAndQuantities(long[] prices, long[] qtys)
OrderBookFixture.empty()
```

Price values are in fixed-point × 10⁹ (e.g., `100_000_000_000L` = price 100.0).

### `AuctionFillAssert`

AssertJ custom assertion for `AuctionResult`:

```
AuctionFillAssert.assertThat(result)
    .hasCrossing()
    .hasAuctionPrice(long expected)
    .hasFillCount(int n)
    .firstFill().hasRestingOrderId(long id).hasQuantity(long qty)
```

### `MatchingCommandBuilder`

Mutable builder wrapping `MutableMatchingCommand` for use in unit tests:

```
MatchingCommandBuilder.newOrder(int instrumentId).buy().limit().price(p).qty(q).sessionId(s).orderId(id)
MatchingCommandBuilder.cancel(int instrumentId).orderId(id).sessionId(s)
MatchingCommandBuilder.stateTransition(int instrumentId, TradingState target, AuctionSubPhase subPhase)
```

### `MatchingEventCaptor`

Pre-allocated `List<MutableMatchingEvent>` sink implementing the `outEvents` list contract. Provides assertion helpers:

```
captor.assertSingleRejection().hasOrdRejReason(2).hasText("Order type not permitted in current market phase")
captor.assertEventCount(n)
captor.assertPhaseChange().hasState(TradingState.CONTINUOUS)
```

### `InstrumentStateStoreFixture`

Creates a pre-configured `InstrumentStateStore` for a given instrument and initial state:

```
InstrumentStateStoreFixture.inState(TradingState.PRE_OPEN)
InstrumentStateStoreFixture.inState(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTION)
```

### `ClosingPriceStoreFixture`

Creates a `ClosingPriceStore` with optional pre-set values:

```
ClosingPriceStoreFixture.empty(int maxInstruments)
ClosingPriceStoreFixture.withClosingPrice(int instrumentId, long price)
```

### `CircuitBreakerMonitorFixture`

Builds a `CircuitBreakerMonitor` with default test values:

```
CircuitBreakerMonitorFixture.enabled(CircuitBreakerReference.LAST_AUCTION, 500, 60, 0)
CircuitBreakerMonitorFixture.withCap(int maxAuctions)
CircuitBreakerMonitorFixture.withCooldownSeconds(int cooldown)
```

---

## Unit Tests

### `TradingStateTest`

| Method | Assertion |
|--------|-----------|
| `acceptsLimitOrders_trueForRestingStates` | `PRE_OPEN`, `PRE_CLOSE`, `CONTINUOUS`, `POST_CLOSE` return `true` from `acceptsLimitOrders()` |
| `acceptsLimitOrders_falseForFrozenAndClosedStates` | `CLOSED`, `OPENING_AUCTION`, `INTRADAY_AUCTION` (UNCROSSING), `CLOSING_AUCTION`, `HALTED`, `SUSPENDED` return `false` |
| `matchingActive_onlyForContinuousAndPostClose` | Only `CONTINUOUS` and `POST_CLOSE` return `true` from `matchingActive()` |
| `bookFrozen_trueForAuctionUncrossingStates` | `OPENING_AUCTION`, `CLOSING_AUCTION` return `true` from `bookFrozen()` |
| `bookFrozen_falseForCollectionAndContinuous` | `PRE_OPEN`, `PRE_CLOSE`, `CONTINUOUS`, `INTRADAY_AUCTION` (COLLECTION sub-phase requires sub-phase context — see InstrumentStateStore tests) return `false` |

### `InstrumentStateStoreTest`

| Method | Assertion |
|--------|-----------|
| `initialState_isAsConfigured` | `getState()` returns constructor-supplied initial state |
| `transition_fromClosedToPreOpen_succeeds` | State transitions; `getState()` returns `PRE_OPEN`; `getSubPhase()` returns `NONE` |
| `transition_fromPreOpenToOpeningAuction_succeeds` | State and sub-phase correctly set |
| `transition_fromOpeningAuctionToContinuous_succeeds` | Sub-phase reset to `NONE` |
| `transition_illegalDirectFromSuspendedToContinuous_isNoOp` | `getState()` remains `SUSPENDED` after invalid transition attempt |
| `incrementIntradayAuctionCount_incrementsEachCall` | Counter increments by 1 per call |
| `resetDailyCounters_zeroisesIntradayCount` | After 3 increments, `resetDailyCounters()` returns count to 0 |
| `transition_toIntradayAuctionCollectionSetsCorrectSubPhase` | `getSubPhase()` returns `COLLECTION` |
| `transition_toIntradayAuctionUncrossingSetsCorrectSubPhase` | `getSubPhase()` returns `UNCROSSING` |

### `MaxVolumeAuctionStrategyTest`

All tests operate on fixed-price-ladder order books built via `OrderBookFixture`.

| Method | Assertion (AC) |
|--------|---------------|
| `noOrders_returnsNoCrossing` | `hasCrossing=false`; fill list empty (AC-MP-14) |
| `singlePriceCross_matchesAtThatPrice` | `auctionPrice` equals the crossing price; fill count matches order count (AC-MP-08) |
| `multiplePriceLevels_selectsMaxVolume` | Price with highest `min(cumBuy, cumSell)` is selected (AC-MP-08) |
| `tiedVolume_minimumSurplusWins` | Among two prices with equal max-volume, the one with smaller `|cumBuy - cumSell|` is chosen (AC-MP-09) |
| `tiedVolumeAndSurplus_referenceProximityWins` | Closest price to `referencePrice` is selected when volume and surplus tied (AC-MP-09) |
| `tiedAll_higherPriceSelected` | When all tie-breakers tied, higher price chosen (buy-side bias) (AC-MP-09) |
| `noReferencePrice_tiedUsesHigherPrice` | `referencePrice=0` falls through to higher-price tie-break without exception |
| `fillsInFifoOrder` | Orders at same price filled in time-priority order (AC-MP-10) |
| `unmatchedOrdersNotInFillList` | Orders at prices away from auction price absent from `AuctionResult.fills` (AC-MP-11) |
| `allFillsAtSingleAuctionPrice` | Every `AuctionFill` record shows the same `auctionPrice` (AC-MP-10) |

### `MaxVolumeMidpointAuctionStrategyTest`

| Method | Assertion (AC) |
|--------|---------------|
| `singleMaxVolumePrice_selectedDirectly` | Matches MAX_VOLUME behavior when no tie |
| `tiedRange_midpointSelected` | When prices P1 and P2 both yield max volume, `auctionPrice = (P1 + P2) / 2` (AC-MP-38) |
| `tiedRangeOddMidpoint_roundsDown` | Integer midpoint of odd-sum range uses floor |
| `noOrders_returnsNoCrossing` | `hasCrossing=false` (AC-MP-14 for this strategy) |
| `perInstrumentOverride_usesThisStrategy` | Confirms strategy can be instantiated and used independently of global default (AC-MP-40) |

### `AuctionManagerTest`

Uses Mockito mocks for `AuctionStrategy` and `ClosingPriceStore`.

| Method | Assertion (AC) |
|--------|---------------|
| `runAuction_opening_producesOneFillEventPerRestingOrder` | Each `AuctionFill` in strategy result produces one fill `MatchingEvent` (AC-MP-10) |
| `runAuction_closing_setsClosingPriceStore` | `ClosingPriceStore.setClosingPrice(instrumentId, auctionPrice)` called exactly once (AC-MP-25) |
| `runAuction_opening_doesNotSetClosingPrice` | `setClosingPrice` not called for `AuctionType.OPENING` (confirms OPENING vs CLOSING distinction) |
| `runAuction_noCrossing_noFillsProduced` | When `AuctionResult.hasCrossing=false`: zero fill events, returns 0 (AC-MP-14) |
| `runAuction_noCrossing_closingAuction_doesNotUpdateClosingPrice` | `setClosingPrice` not called when no crossing (AU-5) |
| `runAuction_returnsAuctionPriceForStopTriggerEvaluation` | Return value equals `auctionResult.auctionPrice()` |
| `runAuction_exceptionInStrategy_transitionsToHalted` | Uncaught exception from strategy causes HALTED PhaseChange event |

### `CircuitBreakerMonitorTest`

| Method | Assertion (AC) |
|--------|---------------|
| `fillWithinBand_returnsFalse` | Fill at reference price returns false (AC-MP-37) |
| `fillAboveBand_returnsTrue` | Fill at `referencePrice * (1 + thresholdBps/10000.0)` triggers circuit breaker (AC-MP-15) |
| `fillBelowBand_returnsTrue` | Fill at lower bound also triggers |
| `fillExactlyAtBandEdge_returnsFalse` | Boundary fill at exactly `threshold` distance does not trigger (inclusive edge) |
| `cooldownActive_doesNotTrigger` | After `onAuctionCompleted()`, fill within `cooldownNanos` returns false (AC-MP-37) |
| `cooldownExpired_triggersAgain` | After cooldown period passes, circuit breaker can trigger again |
| `isCapReached_belowCap_returnsFalse` | `isCapReached(count < max)` returns false |
| `isCapReached_atCap_returnsTrue` | `isCapReached(count >= max)` returns true (AC-MP-21) |
| `isCapReached_unlimitedCap_neverReturnsTrue` | `maxIntradayAuctions=0` means `isCapReached()` always returns false |
| `referenceLastTrade_updatesOnEachFill` | `updateReferencePrice()` causes subsequent band evaluations to use the new price |
| `referenceLastAuction_ignoresFillUpdates` | When `referenceType=LAST_AUCTION`, only `onAuctionCompleted()` changes reference |

### `PostCloseManagerTest`

Uses `ClosingPriceStoreFixture`.

| Method | Assertion (AC) |
|--------|---------------|
| `tradeAtLast_orderAtClosingPrice_returnsTrue` | `validateOrder()` returns true; no event produced (AC-MP-27) |
| `tradeAtLast_orderAboveClosingPrice_returnsFalse` | Returns false; rejection event in `outEvents` with `OrdRejReason=2`, `Text="POST_CLOSE: only closing price accepted"` (AC-MP-28) |
| `tradeAtLast_orderBelowClosingPrice_returnsFalse` | Same rejection (AC-MP-28) |
| `tradeAtLast_marketOrder_returnsFalse` | Market order rejected (AC-MP-29) |
| `tradeAtLast_iocOrder_returnsFalse` | IOC rejected (AC-MP-29) |
| `tradeAtLast_stopOrder_returnsFalse` | Stop rejected (AC-MP-29) |
| `noEntry_anyLimitOrder_returnsFalse` | `POST_CLOSE NO_ENTRY` rejects all new orders (AC-MP-31) |
| `noEntry_cancelAccepted_notRoutedThroughManager` | `PostCloseManager` is only invoked for `NEW_ORDER` commands; cancel flow does not pass through it |

### `ClosingPriceStoreTest`

| Method | Assertion |
|--------|-----------|
| `getClosingPrice_initiallyZero` | All instruments return 0 before any auction |
| `setAndGetClosingPrice_roundTrips` | `setClosingPrice(id, px)` followed by `getClosingPrice(id)` returns `px` |
| `setClosingPrice_differentInstruments_isolated` | Setting instrument 1 does not affect instrument 2 |
| `resetAll_zeroisesAllPrices` | After setting multiple instruments, `resetAll()` returns 0 for each |
| `getClosingPrice_afterReset_isZero` | Confirmed post-reset |

### `InstrumentProcessorPhaseTest`

Uses a constructed `InstrumentProcessor` with a stub `OrderManager` (Mockito) and real `InstrumentStateStore`. Commands built via `MatchingCommandBuilder`.

| Method | Assertion (AC) |
|--------|---------------|
| `newOrder_whileOpeningAuctionUncrossing_isRejected` | `processCommand(NEW_ORDER)` while state=OPENING_AUCTION produces rejection event with `Text="Instrument in auction uncrossing"` (AC-MP-07) |
| `cancel_whileOpeningAuctionUncrossing_isRejected` | Cancel rejected during uncrossing (AC-MP-07, Rule PH-3) |
| `cancelReplace_whileClosingAuctionUncrossing_isRejected` | Cancel/replace rejected during CLOSING_AUCTION uncrossing (AC-MP-41) |
| `cancelReplace_duringPostCloseTradeAtLast_isRejected` | Cancel/replace rejected in POST_CLOSE (AC-MP-42) |
| `cancel_duringPostCloseTradeAtLast_isAccepted` | Cancel is always accepted; `OrderManager.cancel()` invoked (AC-MP-32) |
| `newOrder_whileHalted_isRejected` | State guard rejects new order in HALTED; cancel proceeds (Rule PH-9) |
| `newOrder_whileSuspended_isRejected` | State guard rejects new order in SUSPENDED |
| `deferredTransition_haltCommandDuringUncrossing_appliedAfterUncross` | `pendingStateTransition` stored; HALTED applied after uncross completes |
| `circuitBreakerPendingFlag_setDuringSweep_clearedAfterTransition` | Flag is false before and after sweep; true transiently while `submit()` active |
| `collectionTimerDeadline_exceeded_triggersUncross` | When `nanoTime >= collectionTimerDeadlineNanos`, processor transitions to UNCROSSING sub-phase |

### `PreTradeValidatorPhaseEnforcementTest`

Uses a real `PreTradeValidator` with a stub `MarketStateStore` (Mockito). Tests cover all 10 trading states × all 6 order-type categories.

| Method | Assertion (AC) |
|--------|---------------|
| `preOpen_limitOrder_accepted` | No rejection produced (AC-MP-01) |
| `preOpen_marketOrder_rejected` | `OrdRejReason=2` (AC-MP-02) |
| `preOpen_iocOrder_rejected` | Rejection (AC-MP-03) |
| `preOpen_fokOrder_rejected` | Rejection (AC-MP-03) |
| `preOpen_stopOrder_rejected` | Rejection (AC-MP-03) |
| `preOpen_cancel_accepted` | Cancel passes phase enforcement (AC-MP-04) |
| `preOpen_cancelReplace_accepted` | Cancel/replace passes (AC-MP-04) |
| `openingAuction_allOrderTypes_rejected` | All new orders and cancel/replace rejected (AC-MP-07) |
| `openingAuction_cancel_rejected` | Cancel rejected during uncrossing (Rule PH-3) |
| `continuous_allOrderTypes_accepted` | LIMIT, MARKET, IOC, FOK, STOP, CANCEL, CANCEL_REPLACE all pass (Rule PH-4) |
| `intradayAuction_collection_limitAccepted` | Limit orders pass (AC-MP-18) |
| `intradayAuction_collection_marketRejected` | Market order rejected (AC-MP-18) |
| `intradayAuction_collection_cancelAccepted` | Cancel accepted (AC-MP-19) |
| `intradayAuction_uncrossing_allRejected` | Book frozen; same as OPENING_AUCTION |
| `preClose_limitAccepted` | Limit passes (AC-MP-23) |
| `preClose_marketRejected` | Market rejected (AC-MP-23) |
| `closingAuction_allRejected` | All rejected (Rule PH-7) |
| `postClose_tradeAtLast_limitAccepted` | Limit passes phase table (price check is downstream in PostCloseManager) |
| `postClose_tradeAtLast_cancelRejectAccepted` | Cancel accepted (Rule PH-8) |
| `postClose_tradeAtLast_cancelReplaceRejected` | Cancel/replace rejected (AC-MP-42) |
| `postClose_noEntry_allRejected_exceptCancel` | All rejected except cancel (AC-MP-31, AC-MP-32) |
| `halted_newOrderRejected` | (AC-MP from Rule PH-9) |
| `halted_cancelAccepted` | Cancel accepted in HALTED |
| `suspended_newOrderRejected` | (Rule PH-10) |
| `suspended_cancelAccepted` | Cancel accepted in SUSPENDED |
| `closed_allRejectedExceptCancel` | Cancel accepted even in CLOSED (Rule PH-1) |

### `MarketConfigValidatorPhaseTest`

| Method | Assertion |
|--------|-----------|
| `cbEnabled_thresholdBpsZero_failsValidation` | Error: `"circuit-breaker.threshold-bps must be ≥ 1 when circuit breaker is enabled"` |
| `cbEnabled_thresholdBpsNegative_failsValidation` | Same error |
| `cbDisabled_thresholdBpsMissing_noError` | CB disabled: threshold not required |
| `cbEnabled_cooldownNegative_failsValidation` | Error: `"circuit-breaker.cooldown-seconds must be ≥ 0"` |
| `postCloseSecondsNegative_failsValidation` | Error: `"post-close-seconds must be ≥ 0"` |
| `intradayCollectionSecondsZero_failsValidation` | Error: `"intraday-collection-seconds must be ≥ 1"` |
| `openTimeBeforePreOpenTime_failsValidation` | Time-ordering error reported with conflicting pair |
| `closeTimeBeforePreCloseTime_failsValidation` | Time-ordering error |
| `intradayAuctionTimeAfterPreCloseTime_failsValidation` | Out-of-range intraday time reported |
| `maxIntradayAuctionsNegative_failsValidation` | Per-instrument negative cap error |
| `allConstraintsSatisfied_noError` | No validation failure for valid config |
| `multipleErrors_allReportedTogether` | Batch error report contains all failures simultaneously |

### `OrderManagerCancelAllSentinelTest`

| Method | Assertion |
|--------|-----------|
| `cancelAllSentinel_cancelsOrdersFromMultipleSessions` | Three orders from sessions 1, 2, 3 all cancelled when `ALL_SESSIONS_SENTINEL=-1` passed |
| `cancelAllSentinel_emitsOneCancelEventPerOrder` | Cancel events count equals resting order count |
| `cancelAllSpecificSession_doesNotCancelOtherSessions` | Specific `sessionId` only cancels that session's orders (existing behavior preserved) |

---

## Integration Tests

### `InstrumentProcessorAuctionFlowTest`

Uses a full `InstrumentProcessor` wired with real `AuctionManager`, real `MaxVolumeAuctionStrategy`, real `ClobMatchingEngine`, real `OrderBook`, and a stub market data transport. No Spring context.

| Method | Assertion (AC) |
|--------|---------------|
| `openingAuction_crossingOrders_fillsAndTransitionsToContinuous` | After `StateTransition(OPENING_AUCTION, UNCROSSING)`: fill events produced; state transitions to CONTINUOUS; `BookChanged` event emitted (AC-MP-05, AC-MP-10) |
| `openingAuction_noCrossingOrders_proceedsToContinuous` | No fills; state is CONTINUOUS; no auction price emitted (AC-MP-14) |
| `openingAuction_unmatchedOrdersRemainInBook` | Orders at non-crossing price are still resting after uncross (AC-MP-11) |
| `openingAuction_stopOrderTriggeredByAuctionPrice` | Stop with `stopPrice <= auctionPrice` fires; enters book in CONTINUOUS; produces fill (AC-MP-13) |
| `openingAuction_auctionPriceUpdatesLastTradePriceCache` | `PhaseChange` event carries auction price; `LastTradePriceCache` updated (AC-MP-12) |
| `intradayAuction_collectionPhase_limitOrdersRest` | Orders submitted during COLLECTION are in book; no matching occurs (AC-MP-18) |
| `intradayAuction_collectionTimerExpiry_triggersUncross` | After timer `StateTransition(INTRADAY_AUCTION, UNCROSSING)`: uncross runs; state → CONTINUOUS (AC-MP-20) |
| `intradayAuction_haltedOrders_participateAfterResume` | Orders from before halt participate in intraday auction collection and uncross (AC-MP-34) |
| `closingAuction_recordsOfficialClosingPrice` | `ClosingPriceStore.getClosingPrice(id)` non-zero after `AuctionType.CLOSING` (AC-MP-25) |
| `closingAuction_phaseChangeCarriesClosingPrice` | `PhaseChange` event `fillPrice` field equals closing price (AC-MP-26 precondition) |
| `auctionOpenDisabled_preOpenToContiniuous` | `StateTransition(CONTINUOUS)` at open-time: no auction runs; state is CONTINUOUS immediately (AC-MP-06) |

### `InstrumentProcessorCircuitBreakerTest`

| Method | Assertion (AC) |
|--------|---------------|
| `cbTrigger_duringMultiLevelSweep_sweepCompletes_remainderCancelled` | All fills in the sweep complete; aggressor remainder cancelled; then transition to INTRADAY_AUCTION (AC-MP-36) |
| `cbTrigger_capNotReached_transitionsToIntradayAuction` | `intradayAuctionCount < max`: INTRADAY_AUCTION entered (AC-MP-15) |
| `cbTrigger_capReached_transitionsToHalted` | `intradayAuctionCount >= max`: HALTED instead of INTRADAY_AUCTION (AC-MP-21) |
| `cbCooldown_noRetriggerDuringCooldown` | Fill within cooldown window after last auction: CB returns false (AC-MP-37) |
| `cbCooldown_retriggersAfterCooldown` | Fill after cooldown expires triggers CB again |
| `operatorTriggeredAuction_bypassesDailyCap` | Even when cap reached, operator `triggerTransition()` creates INTRADAY_AUCTION (AC-MP-22) |

### `InstrumentProcessorPostCloseTest`

| Method | Assertion (AC) |
|--------|---------------|
| `tradeAtLast_limitAtClosingPrice_matchesAgainstResting` | Incoming limit at closing price matches resting order; fill event produced (AC-MP-27) |
| `tradeAtLast_limitAtNonClosingPrice_rejected` | `OrdRejReason=2` rejection; no resting order created (AC-MP-28) |
| `tradeAtLast_limitAtClosingPriceNoResting_restsInBook` | Order rests; book non-empty (edge case from requirements) |
| `postClose_windowExpiry_allRestingOrdersCancelled` | `StateTransition(CLOSED)` cancels all resting orders; instrument state is CLOSED (AC-MP-30) |
| `noEntry_noNewOrdersAccepted` | All `NEW_ORDER` commands rejected in POST_CLOSE NO_ENTRY mode (AC-MP-31) |
| `noEntry_cancelOfRestingOrder_accepted` | Cancel succeeds in NO_ENTRY mode (AC-MP-32) |

### `InstrumentProcessorHaltSuspendTest`

| Method | Assertion (AC) |
|--------|---------------|
| `halted_newOrderRejected_cancelAccepted` | New order rejected; cancel of pre-halt resting order succeeds (Rule PH-9) |
| `suspended_newOrderRejected_cancelAccepted` | Same for SUSPENDED (Rule PH-10) |
| `halted_restingOrdersRetained` | Book is non-empty immediately after HALTED transition (Rule PH-9) |
| `haltedToContinuous_ordersMatchNormally` | After `StateTransition(CONTINUOUS)`, new order matches pre-halt resting order (AC-MP-33) |
| `haltedToIntradayAuction_preHaltOrdersParticipate` | Pre-halt orders are in book; after collection and uncross, they participate in fills (AC-MP-34) |
| `suspendedToHalted_requiresExplicitHaltedResume` | `StateTransition(SUSPENDED → CONTINUOUS)` is illegal; must go via HALTED (AC-MP-35) |
| `suspendedToHaltedToContinuous_fullResumePathWorks` | Two-step resume: SUSPENDED → HALTED → CONTINUOUS; orders accepted after final step (AC-MP-35) |

### `TradingSchedulerLifecycleTest`

Replaces the Spring scheduler with a `TestScheduledTaskRegistrar` that captures registered tasks and fires them on demand. Stubs `SessionDispatcher` to capture emitted `StateTransition` commands.

| Method | Assertion (AC) |
|--------|---------------|
| `preOpenTimeFires_stateTransitionSubmitted` | Cron task at `pre-open-time` submits `StateTransition(PRE_OPEN)` to dispatcher |
| `openTimeWithAuctionOpen_submitsOpeningAuction` | When `auction-open=true`, `StateTransition(OPENING_AUCTION, UNCROSSING)` submitted (AC-MP-05) |
| `openTimeWithoutAuctionOpen_submitsContinuous` | When `auction-open=false`, `StateTransition(CONTINUOUS)` submitted (AC-MP-06) |
| `intradayAuctionTime_submitsIntradayAuctionCollection` | Scheduled intraday time fires `StateTransition(INTRADAY_AUCTION, COLLECTION)` (AC-MP-16) |
| `collectionTimerExpiry_submitsUncrossingTransition` | One-shot delay fires `StateTransition(INTRADAY_AUCTION, UNCROSSING)` after `intraday-collection-seconds` |
| `preCloseTimeFires_stateTransitionSubmitted` | `StateTransition(PRE_CLOSE)` submitted (AC-MP-24 precondition) |
| `closeTimeFires_closingAuctionSubmitted` | `StateTransition(CLOSING_AUCTION, UNCROSSING)` submitted (AC-MP-24) |
| `postCloseWindowExpiry_submitsClosedTransition` | One-shot delay fires `StateTransition(CLOSED)` after `post-close-seconds` (AC-MP-30) |
| `triggerTransition_operatorCall_submitsCommand` | `triggerTransition(id, HALTED)` submits `StateTransition(HALTED)` (AC-MP-17, AC-MP-33) |

### `FullDailyLifecycleTest`

End-to-end in-process test without Spring. Constructs all matching-layer components directly. Advances time via `StateTransition` commands rather than real clock. Verifies state machine walks the full lifecycle.

| Method | Assertion (AC) |
|--------|---------------|
| `fullDailyLifecycle_closedToClosedWithAuctions` | CLOSED → PRE_OPEN → OPENING_AUCTION (fills) → CONTINUOUS (fills) → PRE_CLOSE → CLOSING_AUCTION (fills, closing price set) → POST_CLOSE → CLOSED (resting orders cancelled) (AC-MP-39) |
| `fullDailyLifecycle_dailyCounterResetAtClosedToPreOpen` | `InstrumentStateStore.getIntradayAuctionCount()` returns 0 after CLOSED → PRE_OPEN transition |
| `perInstrumentAuctionStrategyOverride_usedForThatInstrument` | Instrument 1 uses `MAX_VOLUME_MIDPOINT` while global is `MAX_VOLUME`; tie-broken by midpoint (AC-MP-40) |

---

## Performance Tests (JMH)

All benchmarks live in `market-matching` module. Run after `mvn package`:

```
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10
```

### `AuctionStrategyBenchmark`

```
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
public class AuctionStrategyBenchmark {
    // Setup: OrderBook with 100 bid levels, 100 ask levels, 10 orders per level (2,000 orders)
    // Benchmark: MaxVolumeAuctionStrategy.uncross() and MaxVolumeMidpointAuctionStrategy.uncross()
}
```

| Benchmark | Target | Metric |
|-----------|--------|--------|
| `maxVolume_uncross_100x100_levels` | ≤ 200 µs per uncross | Throughput (ops/µs) |
| `maxVolumeMidpoint_uncross_100x100_levels` | ≤ 200 µs per uncross | Throughput (ops/µs) |
| `maxVolume_uncross_1000_orders_concentrated` | ≤ 100 µs per uncross | Throughput at one price level |
| `auctionManager_runAuction_e2e` | ≤ 500 µs including fill emission | Throughput |

**Rationale for targets:** Auctions are rare events (at most a few per day per instrument). The 200 µs target leaves comfortable headroom within a 1 ms session-layer timeout budget and does not apply to the continuous matching hot path. The hot path is unaffected by this feature (all new logic is in `handleStateTransition`, which only executes on state transitions, not on normal `submit()` calls).

### `PhaseTransitionBenchmark`

```
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class PhaseTransitionBenchmark {
    // Measures cost of InstrumentProcessor.handleStateTransition() for non-auction transitions
    // (PRE_OPEN, HALTED, CONTINUOUS) — should be nearly free
}
```

| Benchmark | Target |
|-----------|--------|
| `handleStateTransition_noAuction` | ≤ 500 ns per transition (state store update + phase change event write) |

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Type |
|-------|-----------|----------------|------|
| AC-MP-01 | `PreTradeValidatorPhaseEnforcementTest` | `preOpen_limitOrder_accepted` | Unit |
| AC-MP-02 | `PreTradeValidatorPhaseEnforcementTest` | `preOpen_marketOrder_rejected` | Unit |
| AC-MP-03 | `PreTradeValidatorPhaseEnforcementTest` | `preOpen_iocOrder_rejected`, `preOpen_fokOrder_rejected`, `preOpen_stopOrder_rejected` | Unit |
| AC-MP-04 | `PreTradeValidatorPhaseEnforcementTest` | `preOpen_cancel_accepted`, `preOpen_cancelReplace_accepted` | Unit |
| AC-MP-05 | `TradingSchedulerLifecycleTest`, `InstrumentProcessorAuctionFlowTest` | `openTimeWithAuctionOpen_submitsOpeningAuction`, `openingAuction_crossingOrders_fillsAndTransitionsToContinuous` | Integration |
| AC-MP-06 | `TradingSchedulerLifecycleTest`, `InstrumentProcessorAuctionFlowTest` | `openTimeWithoutAuctionOpen_submitsContinuous`, `auctionOpenDisabled_preOpenToContiniuous` | Integration |
| AC-MP-07 | `InstrumentProcessorPhaseTest` | `newOrder_whileOpeningAuctionUncrossing_isRejected`, `cancel_whileOpeningAuctionUncrossing_isRejected` | Unit |
| AC-MP-08 | `MaxVolumeAuctionStrategyTest` | `singlePriceCross_matchesAtThatPrice`, `multiplePriceLevels_selectsMaxVolume` | Unit |
| AC-MP-09 | `MaxVolumeAuctionStrategyTest` | `tiedVolume_minimumSurplusWins`, `tiedVolumeAndSurplus_referenceProximityWins`, `tiedAll_higherPriceSelected` | Unit |
| AC-MP-10 | `MaxVolumeAuctionStrategyTest`, `AuctionManagerTest` | `fillsInFifoOrder`, `allFillsAtSingleAuctionPrice`, `runAuction_opening_producesOneFillEventPerRestingOrder` | Unit |
| AC-MP-11 | `MaxVolumeAuctionStrategyTest`, `InstrumentProcessorAuctionFlowTest` | `unmatchedOrdersNotInFillList`, `openingAuction_unmatchedOrdersRemainInBook` | Unit/Integration |
| AC-MP-12 | `InstrumentProcessorAuctionFlowTest` | `openingAuction_auctionPriceUpdatesLastTradePriceCache` | Integration |
| AC-MP-13 | `InstrumentProcessorAuctionFlowTest` | `openingAuction_stopOrderTriggeredByAuctionPrice` | Integration |
| AC-MP-14 | `MaxVolumeAuctionStrategyTest`, `MaxVolumeMidpointAuctionStrategyTest`, `AuctionManagerTest`, `InstrumentProcessorAuctionFlowTest` | `noOrders_returnsNoCrossing`, `runAuction_noCrossing_noFillsProduced`, `openingAuction_noCrossingOrders_proceedsToContinuous` | Unit/Integration |
| AC-MP-15 | `InstrumentProcessorCircuitBreakerTest` | `cbTrigger_capNotReached_transitionsToIntradayAuction` | Integration |
| AC-MP-16 | `TradingSchedulerLifecycleTest` | `intradayAuctionTime_submitsIntradayAuctionCollection` | Integration |
| AC-MP-17 | `TradingSchedulerLifecycleTest` | `triggerTransition_operatorCall_submitsCommand` | Integration |
| AC-MP-18 | `PreTradeValidatorPhaseEnforcementTest`, `InstrumentProcessorAuctionFlowTest` | `intradayAuction_collection_limitAccepted`, `intradayAuction_collection_marketRejected`, `intradayAuction_collectionPhase_limitOrdersRest` | Unit/Integration |
| AC-MP-19 | `PreTradeValidatorPhaseEnforcementTest` | `intradayAuction_collection_cancelAccepted` | Unit |
| AC-MP-20 | `TradingSchedulerLifecycleTest`, `InstrumentProcessorAuctionFlowTest` | `collectionTimerExpiry_submitsUncrossingTransition`, `intradayAuction_collectionTimerExpiry_triggersUncross` | Integration |
| AC-MP-21 | `CircuitBreakerMonitorTest`, `InstrumentProcessorCircuitBreakerTest` | `isCapReached_atCap_returnsTrue`, `cbTrigger_capReached_transitionsToHalted` | Unit/Integration |
| AC-MP-22 | `InstrumentProcessorCircuitBreakerTest` | `operatorTriggeredAuction_bypassesDailyCap` | Unit |
| AC-MP-23 | `PreTradeValidatorPhaseEnforcementTest` | `preClose_limitAccepted`, `preClose_marketRejected` | Unit |
| AC-MP-24 | `TradingSchedulerLifecycleTest` | `preCloseTimeFires_stateTransitionSubmitted`, `closeTimeFires_closingAuctionSubmitted` | Integration |
| AC-MP-25 | `AuctionManagerTest`, `InstrumentProcessorAuctionFlowTest` | `runAuction_closing_setsClosingPriceStore`, `closingAuction_recordsOfficialClosingPrice` | Unit/Integration |
| AC-MP-26 | `InstrumentProcessorAuctionFlowTest` | `closingAuction_phaseChangeCarriesClosingPrice` | Integration |
| AC-MP-27 | `PostCloseManagerTest`, `InstrumentProcessorPostCloseTest` | `tradeAtLast_orderAtClosingPrice_returnsTrue`, `tradeAtLast_limitAtClosingPrice_matchesAgainstResting` | Unit/Integration |
| AC-MP-28 | `PostCloseManagerTest`, `InstrumentProcessorPostCloseTest` | `tradeAtLast_orderAboveClosingPrice_returnsFalse`, `tradeAtLast_limitAtNonClosingPrice_rejected` | Unit/Integration |
| AC-MP-29 | `PostCloseManagerTest`, `PreTradeValidatorPhaseEnforcementTest` | `tradeAtLast_marketOrder_returnsFalse`, `tradeAtLast_iocOrder_returnsFalse`, `tradeAtLast_stopOrder_returnsFalse` | Unit |
| AC-MP-30 | `TradingSchedulerLifecycleTest`, `InstrumentProcessorPostCloseTest` | `postCloseWindowExpiry_submitsClosedTransition`, `postClose_windowExpiry_allRestingOrdersCancelled` | Integration |
| AC-MP-31 | `PostCloseManagerTest`, `InstrumentProcessorPostCloseTest` | `noEntry_anyLimitOrder_returnsFalse`, `noEntry_noNewOrdersAccepted` | Unit/Integration |
| AC-MP-32 | `InstrumentProcessorPostCloseTest`, `PreTradeValidatorPhaseEnforcementTest` | `noEntry_cancelOfRestingOrder_accepted`, `postClose_tradeAtLast_cancelRejectAccepted` | Unit/Integration |
| AC-MP-33 | `InstrumentProcessorHaltSuspendTest`, `TradingSchedulerLifecycleTest` | `haltedToContinuous_ordersMatchNormally`, `triggerTransition_operatorCall_submitsCommand` | Integration |
| AC-MP-34 | `InstrumentProcessorHaltSuspendTest`, `InstrumentProcessorAuctionFlowTest` | `haltedToIntradayAuction_preHaltOrdersParticipate`, `intradayAuction_haltedOrders_participateAfterResume` | Integration |
| AC-MP-35 | `InstrumentProcessorHaltSuspendTest` | `suspendedToHalted_requiresExplicitHaltedResume`, `suspendedToHaltedToContinuous_fullResumePathWorks` | Integration |
| AC-MP-36 | `InstrumentProcessorCircuitBreakerTest` | `cbTrigger_duringMultiLevelSweep_sweepCompletes_remainderCancelled` | Integration |
| AC-MP-37 | `CircuitBreakerMonitorTest` | `cooldownActive_doesNotTrigger`, `fillExactlyAtBandEdge_returnsFalse` | Unit |
| AC-MP-38 | `MaxVolumeMidpointAuctionStrategyTest` | `tiedRange_midpointSelected` | Unit |
| AC-MP-39 | `FullDailyLifecycleTest` | `fullDailyLifecycle_closedToClosedWithAuctions` | Integration |
| AC-MP-40 | `MaxVolumeMidpointAuctionStrategyTest`, `FullDailyLifecycleTest` | `perInstrumentOverride_usesThisStrategy`, `perInstrumentAuctionStrategyOverride_usedForThatInstrument` | Unit/Integration |
| AC-MP-41 | `InstrumentProcessorPhaseTest` | `cancelReplace_whileClosingAuctionUncrossing_isRejected`, `newOrder_whileOpeningAuctionUncrossing_isRejected` | Unit |
| AC-MP-42 | `InstrumentProcessorPhaseTest` | `cancelReplace_duringPostCloseTradeAtLast_isRejected` | Unit |

---

## Test Configuration

### Topology

All tests run in Topology A (single-process, in-memory). No Chronicle Queue, no Spring Boot context (except `TradingSchedulerLifecycleTest` and config validator tests which use a minimal Spring context).

### H2 / Database

Not required for this feature. All tests use in-memory data structures only.

### Fixed-Point Price Encoding

All prices use fixed-point × 10⁹. Example constants for use across test fixtures:

```
// Defined in a shared test utility class AuctionTestPrices (market-matching test sources)
static final long P100 = 100 * PriceScale.UNIT;  // price 100.0
static final long P101 = 101 * PriceScale.UNIT;
static final long P99  =  99 * PriceScale.UNIT;
static final long P50  =  50 * PriceScale.UNIT;
```

### Time Representation

`CircuitBreakerMonitor` tests that involve cooldown use a injected `LongSupplier clock` (instead of calling `System.nanoTime()` directly) so tests can advance time deterministically without sleeping. Production code uses `System::nanoTime`; tests inject a `FakeClock` that starts at 0 and can be advanced via `fakeClock.advance(long nanos)`.

This requires that `CircuitBreakerMonitor` accepts a `LongSupplier nanoClock` constructor parameter (test-only path; production passes `System::nanoTime`).

Similarly, `InstrumentProcessor.collectionTimerDeadlineNanos` comparisons use the same injected clock to avoid `Thread.sleep` in collection-timer deadline tests.

### JUnit 5 Tags

| Tag | Meaning |
|-----|---------|
| `@Tag("unit")` | All unit tests (fast, no I/O) |
| `@Tag("integration")` | Integration tests (in-process, still fast) |
| `@Tag("benchmark")` | JMH benchmarks (excluded from `mvn test`; run separately) |

Run only unit tests:

```
mvn test -Dgroups=unit
```

Run all non-benchmark tests:

```
mvn test
```

### Test Package Structure

```
market-matching/src/test/java/com/soliscode/market/matching/
  auction/
    MaxVolumeAuctionStrategyTest.java
    MaxVolumeMidpointAuctionStrategyTest.java
    AuctionManagerTest.java
    AuctionStrategyBenchmark.java
    PhaseTransitionBenchmark.java
  phase/
    InstrumentStateStoreTest.java
    InstrumentProcessorPhaseTest.java
    InstrumentProcessorAuctionFlowTest.java
    InstrumentProcessorCircuitBreakerTest.java
    InstrumentProcessorPostCloseTest.java
    InstrumentProcessorHaltSuspendTest.java
    CircuitBreakerMonitorTest.java
    PostCloseManagerTest.java
    ClosingPriceStoreTest.java
    OrderManagerCancelAllSentinelTest.java
  lifecycle/
    FullDailyLifecycleTest.java
  fixtures/
    OrderBookFixture.java
    MatchingCommandBuilder.java
    MatchingEventCaptor.java
    AuctionFillAssert.java
    InstrumentStateStoreFixture.java
    ClosingPriceStoreFixture.java
    CircuitBreakerMonitorFixture.java
    AuctionTestPrices.java
    FakeClock.java

market-api/src/test/java/com/soliscode/market/api/
  TradingStateTest.java
  AuctionSubPhaseTest.java

market-session/src/test/java/com/soliscode/market/session/
  PreTradeValidatorPhaseEnforcementTest.java

market-app/src/test/java/com/soliscode/market/app/
  MarketConfigValidatorPhaseTest.java
  TradingSchedulerLifecycleTest.java
```

---

## Gaps and Risks

### Gaps

| Gap | Description | Mitigation |
|-----|-------------|-----------|
| CoD during uncrossing | Feature 016 design specifies a `pendingCancelAll` queue (capacity 4) for CoD commands that arrive during auction book-freeze. No test class covers this interaction. | Add `InstrumentProcessorCancelOnDisconnectTest` covering: CoD during OPENING_AUCTION; CancelAll applied after uncross completes; fill events from uncross appear before CoD cancel events. |
| Market data path for `PhaseChange` events | AC-MP-12 and AC-MP-26 require `PhaseChange` events to reach `BookChangeConsumer` and update `DepthCacheEntry`. This crosses into `market-marketdata`. No integration test covers the full path to `MDEntryType=5` publication. | Scope this to a `market-marketdata` integration test in the Feature 006/016 intersection; out of scope here. Document as a known gap. |
| Operator Admin API (Feature 021) path | AC-MP-17 (`triggerTransition` from operator) and AC-MP-22 (operator bypasses cap) rely on `TradingScheduler.triggerTransition()`. Feature 021 is not yet designed. Tests call `triggerTransition()` directly; full operator API integration is deferred. | No action needed now; the internal method is the correct test target until Feature 021 is implemented. |
| `AuctionResult` allocation in hot path | `AuctionResult` is allocated per-auction by the strategy. This is documented as acceptable for v1 (auctions are infrequent). No benchmark currently measures GC pressure from this allocation. | If production data shows GC impact during auctions, add a pre-allocated result holder to `AuctionManager` and add a JMH GC benchmark. |
| Deferred transition slot overflow | `InstrumentProcessor` has a single `pendingStateTransition` field, not a queue. If two transition commands arrive while the book is frozen (e.g., HALT and SUSPEND), only the last is applied. | Add `InstrumentProcessorPhaseTest.deferredTransition_multipleCommandsDuringUncrossing_lastApplied` to document and pin this behavior. Flag as a known limitation for Feature 021 operator error handling. |

### Risks

| Risk | Likelihood | Impact | Mitigation |
|------|-----------|--------|-----------|
| `MaxVolumeAuctionStrategy` price ladder iteration allocates unexpectedly | Medium | Violates N-03 if strategy is called during CONTINUOUS (it is not — auctions are off the hot path) | Run `AuctionStrategyBenchmark` with GC allocation profiling (`-prof gc`) to confirm zero allocations from ladder traversal itself |
| `SharedMarketStateStore` visibility lag causes session-layer bypass of phase enforcement | Low | Matching-layer secondary guard mitigates; rare window only | `PreTradeValidatorPhaseEnforcementTest` covers the enforcement table; concurrency correctness requires a VarHandle memory-ordering review, not a behavioral test |
| `TradingScheduler` cron expression construction from `MarketProperties` contains off-by-one timezone errors | Medium | Transitions fire at wrong wall-clock time | `TradingSchedulerLifecycleTest` captures cron expressions and asserts their format directly; add a `TradingSchedulerCronExpressionTest` if parsing logic is non-trivial |
| `ClosingPriceStore.resetAll()` not called on day start | Low | Stale closing price used for POST_CLOSE validation next day | `FullDailyLifecycleTest` drives two consecutive day cycles and verifies the closing price is 0 at the start of day 2 |
| Intraday auction cap not reset at `resetDailyCounters()` | Low | Cap accumulates across days | `InstrumentStateStoreTest.resetDailyCounters_zeroisesIntradayCount` covers this directly |
