I now have all the information needed to write the full test design document.

---

# Test Design: market-matching

> Source: `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/system-design/components/matching-layer/overview.md`, `docs/tech-design/modules/market-matching.md`, `docs/system-design/system/constitution.md`, `docs/system-design/features/001-clob-matching-engine/requirements.md`, `docs/system-design/features/002-order-lifecycle/requirements.md`, `docs/system-design/features/003-ioc-fok-orders/requirements.md`, `docs/system-design/features/007-stop-order-trigger/requirements.md`, `docs/system-design/features/016-market-phases-auctions/requirements.md`, `docs/system-design/features/023-iceberg-orders/requirements.md`, `docs/system-design/features/024-minimum-quantity-orders/requirements.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|---|---|---|---|---|
| `ClobMatchingEngineTest` | `com.soliscode.market.matching` | unit | ~35 | Price-time priority, fill price, multi-level sweep, SMP, collar |
| `OrderBookTest` | `com.soliscode.market.matching` | unit | ~15 | Insert/remove, bestPrice, depthSnapshot, bid inversion |
| `SortedLongKeyMapTest` | `com.soliscode.market.matching` | unit | ~12 | Allocation-free map: insert, remove, firstKey, lastKey, iteration |
| `OrderManagerTest` | `com.soliscode.market.matching` | unit | ~20 | Order lifecycle dispatch, pool management, cancel-all indexes |
| `OrderStatePoolTest` | `com.soliscode.market.matching` | unit | ~8 | Claim/release cycle, exhaustion policies |
| `StopListTest` | `com.soliscode.market.matching` | unit | ~18 | Resting, trigger conditions, cascade depth, fan-out, state machine |
| `InstrumentProcessorTest` | `com.soliscode.market.matching` | unit | ~25 | Command dispatch flow, seqNo idempotency, event routing, stop cascade, book-changed emission |
| `InstrumentRouterTest` | `com.soliscode.market.matching` | unit | ~10 | Routing table: per-instrument, fan-out broadcast, admin, state transition |
| `IocFokMatchingTest` | `com.soliscode.market.matching` | unit | ~22 | IOC sweep-and-cancel, FOK dry-run, both combined with SMP and collar |
| `IcebergOrderTest` | `com.soliscode.market.matching` | unit | ~20 | Display clip, refill, priority modes, cancel/replace behaviors |
| `MinimumQuantityOrderTest` | `com.soliscode.market.matching` | unit | ~18 | Resting skip, aggressive skip, both sides, multi-level skip |
| `AuctionStrategyTest` | `com.soliscode.market.matching` | unit | ~14 | MaxVolume and MaxVolumeMidpoint price selection, tie-breaking |
| `AuctionManagerTest` | `com.soliscode.market.matching` | unit | ~10 | Uncross invocation, fill synthesis, no-crossing case |
| `CircuitBreakerMonitorTest` | `com.soliscode.market.matching` | unit | ~8 | Band check, cooldown, daily cap |
| `InstrumentStateStoreTest` | `com.soliscode.market.matching` | unit | ~10 | Transition guard, HALTED/SUSPENDED cancel behavior, market-phase order filtering |
| `PostCloseManagerTest` | `com.soliscode.market.matching` | unit | ~6 | TRADE_AT_LAST accept/reject, NO_ENTRY reject |
| `InMemoryLeaseManagerTest` | `com.soliscode.market.matching` | unit | ~6 | tryAcquire, heartbeat, release, fencing token monotonicity |
| `LeaseHolderTest` | `com.soliscode.market.matching` | unit | ~5 | isHeld gate, standby event discard |
| `MutableMatchingCommandTest` | `com.soliscode.market.matching` | unit | ~6 | fromStopEntry population, iceberg propagation |
| `BookChangedBufferPoolTest` | `com.soliscode.market.matching` | unit | ~5 | Pool round-trip, populate/read |
| `CrossedBookFuzzTest` | `com.soliscode.market.matching` | unit/fuzz | ~3 | Property: no crossed book after any command sequence |
| `MatchingLayerIntegrationTest` | `com.soliscode.market.matching` | integration | ~15 | End-to-end command-in / event-out with full InstrumentProcessor stack |
| `MarketPhasesIntegrationTest` | `com.soliscode.market.matching` | integration | ~20 | Full daily lifecycle, circuit breaker, halt/resume flows |
| `SnapshotRecoveryTest` | `com.soliscode.market.matching` | integration | ~8 | Snapshot write/load round-trip; correct seqNo resumption |
| `ClobMatchingEngineBenchmark` | `com.soliscode.market.matching.bench` | perf | 4 | JMH: new-order throughput, cancel throughput, mixed workload, stop-cascade |

---

## Fixtures and Builders

### `MatchingCommandFixtures`

**Purpose:** Builds pre-populated `MutableMatchingCommand` instances for common scenarios without boilerplate.
**Used by:** All test classes that submit commands.
**Key methods:**

```java
// Fluent builders returning MutableMatchingCommand
limitBuy(long orderId, long price, long qty)         // commandType=NEW_ORDER, side=BUY, orderType=LIMIT
limitSell(long orderId, long price, long qty)
marketBuy(long orderId, long qty)
marketSell(long orderId, long qty)
iocBuy(long orderId, long price, long qty)
fokBuy(long orderId, long price, long qty)
stopBuy(long orderId, long stopPrice, long qty)
stopLimitBuy(long orderId, long stopPrice, long limitPrice, long qty)
icebergLimitBuy(long orderId, long price, long qty, long displayQty)
minQtyLimitBuy(long orderId, long price, long qty, long minQty)
cancel(long orderId)
cancelReplace(long orderId, long newPrice, long newQty)
cancelAll(int sessionId)

// Field overrides (allow partial customisation via method chaining on the returned POJO)
// e.g. limitBuy(...).withFirmId(42).withAccountId(7)
```

### `EngineFixtures`

**Purpose:** Constructs a `ClobMatchingEngine` with stock configuration and pre-populated pools for each test method. Ensures test isolation (no shared state between tests).
**Used by:** `ClobMatchingEngineTest`, `IocFokMatchingTest`, `IcebergOrderTest`, `MinimumQuantityOrderTest`, `CrossedBookFuzzTest`, `AuctionManagerTest`.
**Key methods:**

```java
// Default config — cancel-replace=RESET_ON_ANY_CHANGE, SMP=NONE, no collar, no iceberg, no minQty
ClobMatchingEngine defaultEngine()

// Named config variants
ClobMatchingEngine engineWithSmp(SelfMatchPrevention mode, SelfMatchPreventionKey key)
ClobMatchingEngine engineWithCollar(CollarReference ref, int widthBps)
ClobMatchingEngine engineWithCancelReplacePriority(CancelReplacePriority mode)
ClobMatchingEngine engineWithIceberg(IcebergPriorityMode mode,
                                      IcebergDisplayChangePriority displayChange,
                                      IcebergHiddenChangePriority hiddenChange)
ClobMatchingEngine engineWithMinQty()   // min-fill-qty.enabled=true

// Convenience helper to seed the book
void restLimitBid(ClobMatchingEngine e, long orderId, long price, long qty)
void restLimitAsk(ClobMatchingEngine e, long orderId, long price, long qty)
```

### `InstrumentProcessorFixtures`

**Purpose:** Builds a full `InstrumentProcessor` with mock `Transport` sinks, a real `ClobMatchingEngine`, a real `OrderManager`, and a real `StopList`. Isolates all outbound writes to captured mock calls.
**Used by:** `InstrumentProcessorTest`, `MarketPhasesIntegrationTest`.
**Key methods:**

```java
InstrumentProcessor processorWithMockTransports(int instrumentId)
// returns captured events for assertion
List<MutableMatchingEvent> capturedEvents()
List<MutableBookChanged> capturedBookChanged()

// Helpers to drive the processor
void submit(InstrumentProcessor p, long seqNo, MutableMatchingCommand cmd)
void transition(InstrumentProcessor p, long seqNo, TradingState target)
```

### `StopListFixtures`

**Purpose:** Builds a `StopList` with a pool and deque pool; provides helpers to add stop/stop-limit entries at specific prices.
**Used by:** `StopListTest`, `InstrumentProcessorTest`.

### `AuctionFixtures`

**Purpose:** Sets up an order book pre-populated with crossing and non-crossing limit orders suitable for auction uncrossing tests.
**Used by:** `AuctionStrategyTest`, `AuctionManagerTest`, `MarketPhasesIntegrationTest`.

---

## Unit Tests

### `ClobMatchingEngineTest`

**Tests:** `ClobMatchingEngine`
**Mocks:** none (uses real `OrderBook`, `OrderEntryPool`, `ArrayDequePool` via `EngineFixtures`)

| Method | Scenario | Validates |
|---|---|---|
| `should_fill_at_restingAskPrice_when_buyLimitCrossesAsk` | Buy limit 101 vs. resting ask 100 | Fill price = 100 (resting price); leavesQty = 0 for both sides (AC-CLOB-01) |
| `should_restBuySide_when_buyLimitBelowBestAsk` | Buy limit 99 vs. resting ask 100 | No fill; buy rests; book non-empty (AC-CLOB-01 complement) |
| `should_partialFill_when_buyQtyLessThanRestingQty` | Buy 10 vs. resting ask 100 qty | leavesQty on resting side = 90; buyer leavesQty = 0; one fill event (AC-CLOB-02) |
| `should_sweepThreePriceLevels_when_buyEnoughQty` | Buy 300 vs. three asks at 100/101/102 qty=100 each | Three fill events at respective resting prices; one per resting order (AC-CLOB-03, AC-CLOB-18) |
| `should_fillFifoAtSamePrice_when_twoBidsAtEqualPrice` | Two bids at 100 submitted in order; sell arrives | Earlier bid fills first; later bid untouched (AC-CLOB-04) |
| `should_cancelRemainder_when_marketBuyEmptyAskBook_CANCEL_mode` | Market buy, empty ask book, CANCEL mode | ExecType=Cancelled, leavesQty=0, no fill (AC-CLOB-05) |
| `should_reject_when_marketBuyEmptyAskBook_REJECT_IF_EMPTY_mode` | Market buy, empty ask book, REJECT_IF_EMPTY mode | ExecType=Rejected (AC-CLOB-06) |
| `should_partialFillThenCancel_when_marketBuyBookExhausted_CANCEL_mode` | Market buy 200, two asks totalling 100 | Fills for 100; remainder cancelled (AC-CLOB-07) |
| `should_preserveQueuePosition_when_cancelReplaceDecreasesQty_PRESERVE_mode` | Two bids at same price; first gets qty decrease via cancel/replace | First bid retains FIFO position; second bid still behind it (AC-CLOB-08) |
| `should_loseQueuePosition_when_cancelReplaceIncreasesQty_PRESERVE_mode` | Bid gets qty increase via cancel/replace | Bid moves to tail of price level (AC-CLOB-09) |
| `should_loseQueuePosition_when_cancelReplacePriceChange_eitherMode` | Bid price change via cancel/replace | Bid moves to tail of new price level (AC-CLOB-10) |
| `should_loseQueuePosition_when_cancelReplaceDecreasesQty_RESET_mode` | Qty decrease in RESET mode | Bid re-inserted at tail even for decrease (AC-CLOB-11) |
| `should_cancelAggressive_when_smpCancelAggressiveDetected` | SMP=CANCEL_AGGRESSIVE; incoming buy same account as resting ask | Incoming cancelled; resting ask untouched (AC-CLOB-12) |
| `should_cancelResting_and_fillNext_when_smpCancelRestingDetected` | SMP=CANCEL_RESTING; same-account ask at best; different-account ask at next level | Resting cancelled; incoming fills at second level (AC-CLOB-13) |
| `should_cancelBoth_when_smpCancelBothDetected` | SMP=CANCEL_BOTH | Both orders cancelled; book empty (AC-CLOB-14) |
| `should_matchNormally_when_smpNoneAndSameAccount` | SMP=NONE; same-account buy and sell | Fill produced (AC-CLOB-15) |
| `should_collarCancelRemainder_when_fillBeyondBand` | COLLAR mode; resting asks within and outside collar band | Fill within band succeeds; fill outside band cancels remainder (AC-CLOB-16) |
| `should_useBackupBestOpposite_when_collarColdStart_noLastTrade` | COLLAR LAST_TRADE mode; no prior trade; non-empty book | BEST_OPPOSITE used as collar reference (AC-CLOB-17) |
| `should_rejectMarketOrder_when_collarColdStart_noReferenceAtAll` | COLLAR mode; no last trade; empty book | ExecType=Rejected, OrdRejReason=0, Text contains "No reference price" (AC-CLOB-22) |
| `should_produceOneFillPerRestingOrder_not_onePerPriceLevel` | 3 resting orders across 3 price levels | 3 fill events total, not 1 (AC-CLOB-18) |
| `should_throwIllegalState_when_crossedBookCreatedManually` | Manually insert bid above best ask | IllegalStateException thrown (AC-CLOB-19) |
| `should_trackCorrectCumQtyAndLeavesQty_acrossMultiLevelSweep` | Buy 300 sweeping 3 levels of 100 each | After each fill, aggressor cumQty increments, leavesQty decrements; final fill has leavesQty=0 (AC-CLOB-24) |
| `should_reject_when_newBidCreatesLevelBeyondCap` | N bid levels at cap; new bid at new price | ExecType=Rejected, OrdRejReason=99; book unchanged (AC-CLOB-25) |
| `should_rejectCancelReplace_when_destinationLevelAtCapAndNew` | Bid tries to move to new price when at cap | Cancel/replace rejected; original order remains (AC-CLOB-26) |
| `should_sweepAggressively_when_cancelReplaceMovesToCrossablePrice` | Bid cancel/replace to price crossing best ask | ExecType=Replace emitted first; fill events follow at consumed resting prices (AC-CLOB-27, Rule 5) |
| `should_sweepFillAtCollarHaltMidSweep_when_partialFillsThenBreach` | Collar active; first resting order within band; second outside | Fills for first; single ExecType=Cancelled for remainder with cumQty from first fill (Rule 9) |
| `should_applyFirmLevelSmp_when_smpKeyIsFirm` | SMP key=FIRM; two orders from same firm, different accounts | SMP fires on firm match |
| `should_holdMarketOrder_when_noLiquidityModeIsHold` | HOLD mode; market buy arrives; ask book empty | Market buy rests as unpriced order |
| `should_fillHeldMarketOrderFirst_when_oppositeAskArrives` | HOLD mode; two held market buys; sell arrives | First held buy fills first (FIFO among held) |
| `should_resultListBeReusedNotAllocated_when_multipleSubmitsCalled` | Call submit() N times; check list identity | Same List instance returned each time (N-03 allocation contract) |

### `OrderBookTest`

**Tests:** `OrderBook`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_returnBestBidDescending_when_multipleBidLevelsInserted` | Insert bids at 100, 102, 101 | bestPrice() = 102 |
| `should_returnBestAskAscending_when_multipleAskLevelsInserted` | Insert asks at 102, 100, 101 | bestPrice() = 100 |
| `should_returnMinLong_when_bookIsEmpty` | Empty book | bestPrice() = Long.MIN_VALUE |
| `should_removePriceLevel_when_lastOrderAtLevelCancelled` | Insert one order at level; remove it | Price level removed; orderCount() = 0; no tombstone |
| `should_depthSnapshotReturnTopNLevels_when_depthNSpecified` | 5 price levels; depth=3 | Only top 3 prices and quantities returned |
| `should_insertOrderAtTailOfLevel_when_samePriceInserted` | Two orders at same price | FIFO: first inserted is at head of deque |
| `should_notAllocate_when_insertAndRemoveCycled` | Cycle insert/remove 1000 times after warm-up | Pool claims/releases balance; no observable pool growth |
| `should_removeCorrectOrder_when_multipleOrdersAtSameLevel` | 3 orders at same price; remove middle by orderId | First and third orders remain; size correct |
| `should_returnCorrectOrderCount_when_insertedAndRemoved` | Mix of inserts and removes | orderCount() matches expected count at each step |

### `SortedLongKeyMapTest`

**Tests:** `SortedLongKeyMap` (in `market-api`, exercised via `OrderBook` and standalone)
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_insertInSortedOrder_when_keysInsertedInRandomOrder` | Insert 10 keys out of order | Iteration produces ascending key order |
| `should_findByBinarySearch_when_lookupExistingKey` | Insert 100 entries; lookup middle key | Returns correct value; O(log N) semantics |
| `should_returnNull_when_keyAbsent` | Lookup key not inserted | Returns null |
| `should_shiftEntriesDown_when_keyRemoved` | Insert A/B/C; remove B | A and C remain contiguous |
| `should_returnFirstKey_when_mapNonEmpty` | Insert keys 3, 1, 2 | firstKey() = 1 |
| `should_returnLastKey_when_mapNonEmpty` | Insert keys 3, 1, 2 | lastKey() = 3 |
| `should_notAllocate_when_iteratingWithPrimitiveIndex` | Iterate 500 entries using index cursor | No iterator object allocated; cursor advances correctly |
| `should_rejectInsertion_when_capacityExceeded` | Fill to capacity N; insert N+1th | IllegalStateException or returns false per contract |

### `OrderManagerTest`

**Tests:** `OrderManager`
**Mocks:** `ClobMatchingEngine` (via Mockito; controls returned events)

| Method | Scenario | Validates |
|---|---|---|
| `should_claimPoolEntry_when_newOrderArrives` | NEW_ORDER submitted | Pool claim called; order in sessionOrders index |
| `should_returnPoolEntry_when_orderCancelled` | CANCEL after resting | Pool release called; order removed from all indexes |
| `should_returnPoolEntry_when_orderFilled` | Fill event causes FILLED status | Pool release; removed from indexes |
| `should_rejectWithPoolExhausted_when_REJECT_policy` | Pool at capacity; new order | ExecType=Rejected, OrdRejReason=0, Text="Order pool exhausted" |
| `should_throwPoolExhaustedException_when_THROW_policy` | Pool at capacity; THROW policy | PoolExhaustedException thrown |
| `should_addToStopList_when_stopOrderSubmitted` | STOP order NEW_ORDER | Not submitted to engine; added to StopList; ExecType=New emitted |
| `should_cancelAllOrdersForSession_when_cancelAllSessionIdReceived` | 3 orders for sessionId 5 | All 3 cancelled; ExecType=Cancelled per order; pool entries released |
| `should_cancelAllOrdersForFirm_when_killSwitchFirm` | Orders spread across two sessions, same firm | All cancelled regardless of session (AC-KS coverage) |
| `should_cancelAllOrdersForAccount_when_killSwitchAccount` | Orders for specific accountId | Correct subset cancelled |
| `should_handleIocResidualCancel_when_iocPartialFill` | IOC partial fill; leavesQty > 0 | Residual cancelled; ExecType=Cancelled after fills |
| `should_executeFokWhenDryRunPasses_when_fokSufficientLiquidity` | FOK with sufficient book | computeFillableQty passes; full fill |
| `should_cancelFok_when_dryRunFails` | FOK with insufficient liquidity | ExecType=New then ExecType=Cancelled; no fills |
| `should_populateAllThreeIndexes_when_newOrder` | NEW_ORDER with firmId, accountId, sessionId | All three indexes contain orderId |
| `should_removeFromAllThreeIndexes_when_orderTerminates` | Order filled or cancelled | All three indexes no longer contain orderId |

### `OrderStatePoolTest`

**Tests:** `OrderStatePool`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_returnNotNull_when_poolNonEmpty` | Pool size=10; claim 5 | 5 non-null OrderState instances returned |
| `should_returnNull_when_poolExhausted` | Claim all slots | Next claim() returns null |
| `should_reuseSlot_when_releasedThenClaimed` | Claim one; release; claim again | Same slot reused |
| `should_resetFields_when_claimed` | Claim, modify, release, claim again | All fields reset to defaults |
| `should_supportFullCapacityCycling_when_claimAndRelease` | Claim then release all N slots 100× | No errors; pool remains consistent |

### `StopListTest`

**Tests:** `StopList`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_addBuyStop_when_submitted` | Buy stop at 100 | size() = 1; stopIndex contains orderId |
| `should_triggerBuyStop_when_highPxGteStopPx` | Buy stop at 100; checkTriggers(highPx=100, lowPx=95) | Entry returned in triggered list (AC-ST-01) |
| `should_notTriggerBuyStop_when_highPxLtStopPx` | Buy stop at 102; checkTriggers(highPx=100, lowPx=95) | Empty trigger list (AC-ST-01 complement) |
| `should_triggerSellStop_when_lowPxLteStopPx` | Sell stop at 100; checkTriggers(highPx=105, lowPx=100) | Entry returned (AC-ST-02) |
| `should_returnTriggeredInPricePriorityOrder_when_multipleBuyStops` | Buy stops at 100, 98, 101; checkTriggers(highPx=102) | Returned in ascending stop price order: 98, 100, 101 (AC-ST-08) |
| `should_returnTriggeredInPricePriorityOrder_when_multipleSellStops` | Sell stops at 98, 100, 102; checkTriggers(lowPx=97) | Returned in descending order: 102, 100, 98 (AC-ST-09) |
| `should_returnFifoWithinPriceLevel_when_twoStopsAtSamePrice` | Two buy stops at 100 submitted in order | Older stop returned first (AC-ST-08) |
| `should_deferRemainingStops_when_cascadeDepthLimitReached` | Set cascade depth=2; checkTriggers produces cascade chain depth 3 | Third level stays RESTING; deferredCount > 0 (AC-ST-10) |
| `should_deferExcessStops_when_fanOutLimitReached` | 60 stops at same price; fan-out limit=50 | First 50 returned; remaining 10 deferred (AC-ST-21) |
| `should_removeStop_when_cancelled` | Add stop; remove by orderId | size() = 0; stopIndex does not contain orderId |
| `should_setTriggeredPending_not_removed_when_inStandbyRole` | Standby mode; trigger fires | State = TRIGGERED_PENDING; no synthetic command submitted (AC-ST-13, Rule F-12) |
| `should_advanceToRemoved_when_syntheticCommandApplied` | Topology A: trigger immediately | State = REMOVED immediately; transient TRIGGERED_PENDING (AC-ST-16) |
| `should_cancelStopWithNotional_when_triggerNotionalExceedsCap` | stop-trigger-max-notional set; qty × highPx > cap | ExecType=Cancelled emitted; OrdRejReason=3 (AC-ST-17) |
| `should_preserveEntryNanos_when_cancelReplaceDecreasesQtyOnlyInPreserveMode` | Qty decrease only in PRESERVE mode | entryNanos unchanged after cancel/replace (AC-ST-12) |
| `should_resetEntryNanos_when_cancelReplaceLimitPxChanges` | LimitPx change on stop-limit entry | entryNanos updated to new timestamp (AC-ST-20) |

### `InstrumentProcessorTest`

**Tests:** `InstrumentProcessor`
**Mocks:** `Transport<?, MatchingEvent>` (session), `Transport<?, ?>` (marketdata, audit), `LeaseHolder`

| Method | Scenario | Validates |
|---|---|---|
| `should_skipCommand_when_seqNoAlreadyApplied` | Submit seqNo=5 twice | Second invocation produces no events (idempotency guard) |
| `should_updateLastAppliedSeqNo_when_commandProcessed` | Submit seqNo=7 | lastAppliedSeqNo = 7 after call |
| `should_routeEventToCorrectSession_when_orderIdEncodesSessionId` | Order with sessionId=3 fills | Event routed to transport for sessionId=3 |
| `should_discardEvents_when_leaseNotHeld` | LeaseHolder.isHeld() = false | No events written to session transport |
| `should_emitBookChanged_when_bestBidChanges` | Limit bid order rests; best bid changes | One BookChanged event emitted to marketdata transport |
| `should_notEmitBookChanged_when_bestBidUnchanged` | Fill at non-best level | No BookChanged emitted |
| `should_emitBookChangedAfterRefill_when_icebergClipExhausted` | Iceberg clip consumed; refill occurs | BookChanged emitted after refill (AC-ICE-24) |
| `should_processCancelAll_when_commandType4Received` | CancelAll for sessionId | cancelAllForSession called; Cancelled events per order |
| `should_processKillSwitch_when_commandType6Received` | KillSwitchSession command | cancelAllForSession called; KillSwitchAck emitted |
| `should_rejectNewOrder_when_bookFrozen_during_auctionUncrossing` | State=OPENING_AUCTION (frozen); new order arrives | ExecType=Rejected with OrdRejReason=2 (AC-MP-07) |
| `should_acceptCancel_when_bookFrozen_during_halted` | HALTED state; cancel arrives | Cancel processed normally (Rule PH-9) |
| `should_rejectCancel_when_bookFrozen_during_auction` | OPENING_AUCTION; cancel arrives | ExecType rejected during uncrossing freeze (AC-MP-07) |
| `should_triggerStops_after_fillsOccur` | Limit buy sweeps; buy stop at swept price | Stop triggered; synthetic command processed; fills emitted (AC-ST-01) |
| `should_emitTriggerNewBeforeFillReports_when_stopTriggered` | Stop triggered and immediately fills | ExecType=New for trigger before any fill events (Rule F-04, AC-ST-05) |
| `should_limitCascadeDepth_when_stopCascadesRepeatedly` | Chain of stops; depth exceeds limit | Processing continues; excess stops deferred (AC-ST-10) |
| `should_storeAndApplyPendingTransition_when_stateTransitionDeferredDuringFrozenBook` | StateTransition while book frozen | Transition stored; applied after unfreeze |
| `should_pollSnapshotRequestFlag_when_flagSet` | snapshotRequested = true | SnapshotWriter invoked |
| `should_emitPriceReference_when_bestPriceChanges` | Fill updates last trade price | PriceReference emitted with new best bid/ask (eventType=3) |

### `InstrumentRouterTest`

**Tests:** `MdSbeInstrumentRouter`
**Mocks:** `InstrumentProcessor` (× 2), `AdminCommandProcessor`

| Method | Scenario | Validates |
|---|---|---|
| `should_routeToOwningProcessor_when_newOrderCommand` | instrumentId=4, poolSize=4 | processors[0] receives command (4 % 4 = 0) |
| `should_routeToCorrectShard_when_instrumentIdModPoolSize` | instrumentId=5, poolSize=4 | processors[1] receives command (5 % 4 = 1) |
| `should_fanOutToAllProcessors_when_cancelAll` | CANCEL_ALL command | All InstrumentProcessor instances called |
| `should_fanOutToAllProcessors_when_killSwitchSession` | KILL_SWITCH_SESSION | All processors notified |
| `should_routeToAdminProcessor_when_templateId7` | Frame with SBE templateId=7 | AdminCommandProcessor.process() called |
| `should_routeToSpecificProcessor_when_stateTransitionWithInstrumentId` | StateTransition, instrumentId=2 | Only processors[2 % poolSize] called |
| `should_routeToAllProcessors_when_stateTransitionWithInstrumentIdMinusOne` | StateTransition, instrumentId=-1 | All processors called |

### `IocFokMatchingTest`

**Tests:** `ClobMatchingEngine` IOC/FOK paths via `OrderManager`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_fullyFill_when_iocLimitBuyCrossesEntirebook` | IOC limit buy with sufficient asks | ExecType=New, fill(s), ExecType=Filled; no cancel (AC-IOC-01) |
| `should_partialFillThenCancel_when_iocLimitBuyBooksRunOut` | IOC limit buy; only partial liquidity within limit | Fill(s), then ExecType=Cancelled (AC-IOC-02) |
| `should_cancelImmediately_when_iocLimitBuyNonMarketable` | IOC limit buy below best ask | ExecType=New, ExecType=Cancelled, cumQty=0 (AC-IOC-03) |
| `should_cancel_when_iocMarketBuyEmptyBook_CANCEL_mode` | IOC market buy; empty book | ExecType=New, ExecType=Cancelled, cumQty=0 (AC-IOC-05) |
| `should_reject_not_new_when_iocMarketBuyEmptyBook_REJECT_IF_EMPTY_mode` | IOC market, REJECT_IF_EMPTY | ExecType=Rejected only; no ExecType=New (AC-IOC-06) |
| `should_cancelNotHold_when_iocMarketBuy_HOLD_mode` | IOC market, HOLD mode configured | Residual cancelled, not held (AC-IOC-07) |
| `should_cancelSmpAggressive_when_iocHitsSameAccountFirstResting` | IOC + SMP=CANCEL_AGGRESSIVE; same-account first | IOC cancelled, zero fills (AC-IOC-09) |
| `should_cancelRestingThenContinue_when_iocSmpCancelResting` | IOC + SMP=CANCEL_RESTING; same-account resting; other resting behind | Resting cancelled; IOC fills from next (AC-IOC-10) |
| `should_fullyFill_when_fokLimitBuyExactLiquidity` | FOK exact liquidity | ExecType=New, fills, Filled (AC-FOK-01) |
| `should_cancelFok_when_insufficientLiquidity` | FOK; book qty < order qty | ExecType=New, ExecType=Cancelled, cumQty=0 (AC-FOK-02) |
| `should_cancelFok_when_liquidityBeyondLimitPrice` | FOK limit; enough total qty but beyond limit price | Dry run excludes out-of-range; fails; cancel (AC-FOK-03) |
| `should_reject_when_fokMarketEmptyBook_REJECT_IF_EMPTY_mode` | FOK market, empty book | ExecType=Rejected (AC-FOK-06) |
| `should_cancelFok_when_smpCancelAggressiveDetectedInDryRun` | FOK + SMP=CANCEL_AGGRESSIVE; same-account resting | Dry run fails immediately; cancel (AC-FOK-09) |
| `should_excludeSmpRestingFromDryRun_when_fokSmpCancelResting` | FOK + SMP=CANCEL_RESTING; only SMP target as liquidity | Dry run excludes it; insufficient; cancel (AC-FOK-08) |
| `should_collarGovernsFilableQty_when_fokMarketWithCollar` | FOK + COLLAR; quantity within band sufficient | Dry run counts only within-band qty; passes; all fills within band (AC-FOK-10) |
| `should_cancelFok_when_collarExcludesInsufficientQty` | FOK + COLLAR; within-band qty < order qty | Dry run fails; cancel (AC-FOK-11) |
| `should_useIdenticalCollarReference_in_dryRunAndLiveSweep` | COLLAR LAST_TRADE; captures reference once | Assert same refPx used in dry run and live sweep (Rule FOK-4) |
| `should_cancelResidual_and_notReject_when_fokCancelledAfterZeroFills` | FOK dry-run fails | ExecType=Cancelled not Rejected (Rule FOK-2) |

### `IcebergOrderTest`

**Tests:** `ClobMatchingEngine` + `OrderManager` iceberg paths
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_restOnlyDisplayQty_when_icebergLimitBidInserted` | Iceberg buy: displayQty=10, totalQty=100 | bestPrice reflects; BookChanged shows 10, not 100 (AC-ICE-01) |
| `should_refillClipAtTail_when_displayClipFullyConsumed` | Aggressive sell fills 10; 90 hidden remain | Refill of 10 appears at tail; hiddenQty decreases by 10 (AC-ICE-02) |
| `should_giveRefillNewTimestamp_losing_timePriority` | Regular order submitted after iceberg at same price; iceberg refills | Regular order has earlier timestamp; fills before refilled clip (AC-ICE-03) |
| `should_sweepMultipleRefills_in_singleSubmit` | Large aggressive sell; iceberg needs 3 refills to fill fully | All fill events produced in one submit(); clip/hidden accounting correct (AC-ICE-04) |
| `should_produceFinalStubClip_when_hiddenQtyLessThanDisplayQty` | hiddenQty=5, displayQty=10 | Refill produces clip of 5; no rejection (AC-ICE-05) |
| `should_fullyFillIceberg_when_allClipsConsumed` | Aggressive sweeps all | leavesQty=0, cumQty=totalQty (AC-ICE-06) |
| `should_reportTotalOrderQtyInFills_not_clipQty` | Partial fill through first clip | ExecutionReport LeavesQty = totalQty - cumFilled (AC-ICE-07) |
| `should_notEmitExecReport_when_refillOccurs` | Clip consumed | No separate ExecType=New for refill (AC-ICE-08) |
| `should_displayFirstMode_matchRegularBeforeHiddenReserve` | DISPLAY_FIRST; regular order at same price submitted after iceberg; display clip gone | Regular order fills before hidden reserve (AC-ICE-15) |
| `should_samePriorityMode_matchIcebergClipEqualToOtherOrdersByTime` | SAME_PRIORITY; iceberg vs. regular at same price same time | FIFO order determines fill sequence (AC-ICE-14) |
| `should_resetIceberg_when_cancelReplacePriceChange` | Cancel/replace changes price | Entire iceberg re-inserted at new price level tail; hiddenQty recalculated (AC-ICE-17) |
| `should_resetClipPosition_when_cancelReplaceDisplayQtyChange_RESET_mode` | Display qty change, RESET mode | Clip removed and re-inserted at tail (AC-ICE-18) |
| `should_preserveClipPosition_when_cancelReplaceDisplayQtyChange_PRESERVE_mode` | Display qty change, PRESERVE mode | Clip quantity updated in place; position unchanged (AC-ICE-19) |
| `should_preserveHiddenQty_when_cancelReplaceHiddenChange_PRESERVE_mode` | Total qty change (hidden only), PRESERVE mode | Hidden qty updated; clip position preserved (AC-ICE-21) |
| `should_rejectCancelReplace_when_newTotalQtyBelowCumQtyPlusDisplayQty` | newQty < cumQty + displayQty | CxlRejReason=0 returned (AC-ICE-22) |
| `should_cancelEntireIceberg_when_cancelAllReceived` | CancelAll for session | Displayed + hidden both cancelled (AC-ICE-26) |
| `should_stopLimitIcebergConvertToLimitIceberg_when_triggered` | Stop-limit iceberg triggered | Order enters book as iceberg limit; first clip placed (AC-ICE-24) |

### `MinimumQuantityOrderTest`

**Tests:** `ClobMatchingEngine` MinQty paths
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_ignoreMinQty_when_featureDisabled` | MinQty set; feature disabled | No skip; matches normally (AC-MQ-01) |
| `should_skipRestingOrder_when_aggressiveLeavesQtyBelowRestingMinQty` | Resting minQty=100; aggressive leavesQty=50 | Resting order skipped; engine continues (AC-MQ-02) |
| `should_fillRestingOrder_when_aggressiveLeavesQtyEqualsRestingMinQty` | Resting minQty=100; aggressive leavesQty=100 | Fill occurs (AC-MQ-03) |
| `should_skipRestingOrder_when_aggressiveMinQtyExceedsFillQty` | Aggressive minQty=100; resting leavesQty=50 | Resting order skipped (AC-MQ-05) |
| `should_fillRestingOrder_when_aggressiveMinQtyMetByResting` | Aggressive minQty=100; resting leavesQty=200 | Fill at min(agLeavesQty, 200) (AC-MQ-06) |
| `should_fillWhenBothMinQtySatisfied_when_bothSidesHaveMinQty` | Both sides minQty; fillQty >= both | Fill produced (AC-MQ-07) |
| `should_skipWhenOneMinQtyNotSatisfied_when_bothSidesHaveMinQty` | Both sides minQty; fillQty satisfies one not other | Skip (AC-MQ-08) |
| `should_skipIneligibleLevels_and_fillDeeper_when_multiLevelSweep` | Multiple resting orders; some below minQty | Skipped orders at better prices; fill at worse price level (AC-MQ-09) |
| `should_leaveSkippedOrdersInPlace_not_cancel_when_skipped` | Skipped by MinQty filter | Skipped orders retain queue position; not cancelled (AC-MQ-23) |
| `should_ignoreMinQtyInAuction_when_auctionUncross` | Auction uncross with MinQty orders | All crossing orders fill regardless of MinQty (AC-MQ-18, Rule MQ-12) |
| `should_preserveMinQtyForRestingAfterAuction_when_resumingContinuous` | Post-auction; MinQty orders resume | MinQty constraint re-applies in continuous (AC-MQ-19) |
| `should_evaluateSmpBeforeMinQty_when_smpApplies` | SMP=CANCEL_RESTING + MinQty; same-account resting | SMP cancels resting before MinQty check reached (AC-MQ-22) |

### `AuctionStrategyTest`

**Tests:** `MaxVolumeAuctionStrategy`, `MaxVolumeMidpointAuctionStrategy`
**Mocks:** none (uses `AuctionFixtures`)

| Method | Scenario | Validates |
|---|---|---|
| `should_selectMaxVolumePriceForUncross_when_singleClearingPrice` | Bids and asks with clear volume maximum | Correct uncrossing price returned (AC-MP-08) |
| `should_applyMinimumSurplusTieBreaking_when_twoEqualVolumesPrices` | Two prices with same max vol | Price with minimum surplus selected (AC-MP-09, Rule AU-2) |
| `should_applyReferencePriceTieBreaking_when_sameVolumeAndSameSurplus` | Tie after surplus | Closest to reference price selected (Rule AU-2) |
| `should_applyHighPriceBias_when_allTieBreakingFails` | Prices equidistant from reference | Higher price selected (Rule AU-2) |
| `should_selectMidpointPrice_when_maxVolumeMidpointAndTiedPriceRange` | MAX_VOLUME_MIDPOINT; tied range | Midpoint of price range returned (AC-MP-38, Rule AU-3) |
| `should_returnNoPrice_when_noExecutableVolume` | Book with no crossing orders | Uncrossing price absent; no fills (AC-MP-14, Rule AU-5) |
| `should_fillAllCrossingOrders_at_singlePrice_when_uncross` | Mixed crossing orders | All fills at single price; per-resting-order fill granularity (Rule AU-4) |
| `should_leaveFartherOrders_in_book_when_uncross` | Orders beyond auction price remain | Unmatched orders not in fill set (AC-MP-11) |
| `should_respectFifoWithinPriceLevel_when_uncross` | Two orders at same bid price | Earlier order fills first (Rule AU-4) |

### `AuctionManagerTest`

**Tests:** `AuctionManager`
**Mocks:** `AuctionStrategy` (captures arguments; returns controlled result), `InstrumentProcessor` (event sink via Mockito)

| Method | Scenario | Validates |
|---|---|---|
| `should_invokeStrategyWithCurrentBook_when_runAuction` | AuctionManager.runAuction() | AuctionStrategy.uncross() called with correct OrderBook reference |
| `should_synthesizeFillCommands_when_strategyReturnsFilledOrders` | Strategy returns 3 matched pairs | 3 × 2 fill events emitted (resting and aggressive sides) (AC-MP-10) |
| `should_emitNoFills_when_strategyFindNoCrossing` | Strategy returns empty result | No fill events; no auction price update (AC-MP-14) |
| `should_updateClosingPriceStore_when_closingAuction` | CLOSING_AUCTION uncross | ClosingPriceStore receives auction price (AC-MP-25) |
| `should_triggerStopsAfterUncross_when_stopPriceCrossed` | Auction price crosses a stop | checkTriggers called with auction price (AC-MP-13) |

### `CircuitBreakerMonitorTest`

**Tests:** `CircuitBreakerMonitor`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_notTrigger_when_fillPriceWithinBand` | Fill at referencePx ± threshold | No trigger (AC-MP-37 complement) |
| `should_setTriggerFlag_when_fillPriceExceedsBand` | Fill outside configured bps band | circuitBreakerTriggered = true (Rule CB-1) |
| `should_respectCooldown_when_recentTriggerOccurred` | Trigger; then fill outside band during cooldown | No re-trigger (AC-MP-37, Rule CB-2) |
| `should_allowTriggerAfterCooldown_when_cooldownExpired` | Cooldown elapsed; fill outside band | Triggers again |
| `should_honorDailyCap_when_maxIntradayAuctionsReached` | Daily cap=2; third trigger | Flag for HALTED transition not INTRADAY_AUCTION (Rule PH-5) |

### `InstrumentStateStoreTest`

**Tests:** `InstrumentStateStore`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_initiallyBe_CLOSED_when_constructed` | New store | State = CLOSED |
| `should_transitionSuccessfully_when_validTransition` | CLOSED → PRE_OPEN → CONTINUOUS | Each transition accepted |
| `should_rejectInvalidTransition_when_fromClosedToContinuous` | CLOSED → CONTINUOUS (not in state machine) | Exception or rejection |
| `should_acceptNewOrderInContinuous_when_limitOrder` | State=CONTINUOUS; limit order | No rejection from state guard (AC-MP-04 complement) |
| `should_rejectNewOrder_when_stateIsHalted` | State=HALTED; new order | Rejection produced (AC-MP-33 complement) |
| `should_acceptCancel_when_stateIsHalted` | State=HALTED; cancel | Not rejected (Rule PH-9) |
| `should_storeAndReturn_tradingStatePerInstrument` | Two instruments at different states | Correct state returned per instrumentId |

### `InMemoryLeaseManagerTest`

**Tests:** `InMemoryLeaseManager`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_acquireLease_when_notCurrentlyHeld` | tryAcquire() on fresh instance | Returns positive token; isHeld() = true |
| `should_failAcquire_when_alreadyHeld` | tryAcquire() twice | Second call returns -1 (or throws) |
| `should_releaseAndReacquire_when_releaseCalled` | Acquire, release, acquire again | Second acquire succeeds |
| `should_incrementFencingToken_when_reacquired` | Acquire twice (with release between) | Second token > first token (monotonic) |
| `should_returnFalse_when_leaseNotHeld` | No acquisition | isHeld() = false |

### `MutableMatchingCommandTest`

**Tests:** `MutableMatchingCommand`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_populateMarketOrder_when_fromStopEntryIsStop` | StopEntry.orderType=STOP | commandType=NEW_ORDER; orderType=MARKET; price=0; displayQty=0 (Rule ICE-03) |
| `should_populateLimitOrder_when_fromStopEntryIsStopLimit` | StopEntry.orderType=STOP_LIMIT | orderType=LIMIT; price=entry.limitPrice() |
| `should_propagateIcebergDisplayQty_when_stopLimitIceberg` | StopEntry.displayQty=20 | MutableMatchingCommand.displayQuantity=20 (Feature 023 iceberg propagation) |
| `should_clearDisplayQty_when_stopMarket` | StopEntry.orderType=STOP, displayQty=20 set | displayQuantity=0 (market orders cannot be iceberg) |

### `BookChangedBufferPoolTest`

**Tests:** `BookChangedBufferPool`, `BookChangedBuffer`
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_returnPreAllocatedBuffer_when_claimed` | Claim from pool | Non-null BookChangedBuffer; no new allocation |
| `should_returnBufferToPool_when_released` | Claim, release, claim again | Same buffer reused |
| `should_readCorrectPricesAndQtys_when_populated` | populate() with known values | bidPrice/askPrice/bidQty/askQty return expected values at each level |

### `CrossedBookFuzzTest`

**Tests:** `ClobMatchingEngine` no-crossed-book property (AC-CLOB-20, AC-ICE-27, NFR N-05)
**Mocks:** none

| Method | Scenario | Validates |
|---|---|---|
| `should_neverCrossBook_when_randomBuySellLimitOrders` | 1000 random limit orders (random price/qty/side) with random cancels and cancel/replaces | After every submit(), bestBid < bestAsk or either side empty |
| `should_neverCrossBook_when_marketOrdersInterleaved` | Same sequence with market and IOC orders mixed | Same invariant; property held throughout |
| `should_neverCrossBook_when_icebergOrdersMixed` | Iceberg orders in random sequence | Same invariant |

---

## Integration Tests

### `MatchingLayerIntegrationTest`

**Scope:** Full `InstrumentProcessor` stack — real `ClobMatchingEngine`, real `OrderManager`, real `StopList`, in-process `MutableMatchingCommand` / `MutableMatchingEvent`, no Spring context.
**Setup:** Construct `InstrumentProcessor` with a single instrument (instrumentId=1) and a test-scoped `Transport` that captures all emitted events. No persistence; no Chronicle Queue.

| Method | Scenario | End-to-End Flow |
|---|---|---|
| `should_produceNewAndFillEvents_when_crossingLimitOrdersSubmitted` | Two opposing limit orders | Command-in → `OrderManager` → `ClobMatchingEngine.submit()` → events captured in transport (AC-CLOB-30 multi-order path) |
| `should_triggerStopAndFill_when_sweepCrossesStopPrice` | Resting stop + limit orders; aggressive sweep crosses stop | Fill events → `StopList.checkTriggers()` → synthetic command → further fills |
| `should_maintainOrderStateAcrossMultipleSequencedCommands` | 10 sequential commands (new, partial fills, cancel) | leavesQty, cumQty, pool state all consistent at end |
| `should_cancelAllOrdersForSession_when_cancelAllCommandArrives` | 5 resting orders for sessionId=2; CancelAll for sessionId=2 | All 5 produce ExecType=Cancelled; pool fully released |
| `should_emitKillSwitchAck_when_killSwitchCommandProcessed` | KillSwitchSession command | All session orders cancelled; KillSwitchAck event with correct scope/targetId |
| `should_idempotentlyHandleDuplicateSeqNo_when_replayDetected` | Same seqNo submitted twice | Second invocation produces no events; lastAppliedSeqNo unchanged |
| `should_correctlyPoolBalance_when_highVolumeOrderFlow` | 1000 orders submitted and all eventually cancelled or filled | Pool free count returns to initial value at end |
| `should_handleCancelOnDisconnect_when_cancelAllForSessionWithRealOrders` | 20 orders spread across 2 price levels; cancelAll | All 20 cancelled events produced; book empty (Feature 008) |
| `should_passAcClob30_when_NSessionsAtMaxRestingOrders` | Pool sized to N × max-resting-orders; all sessions fill their quota | All accepted; no pool exhaustion rejections (AC-CLOB-30) |

### `MarketPhasesIntegrationTest`

**Scope:** `InstrumentProcessor` + `InstrumentStateStore` + `AuctionManager` + `CircuitBreakerMonitor` — testing the full market phase state machine through sequenced StateTransition commands.
**Setup:** Construct `InstrumentProcessor` with auction enabled; inject `MaxVolumeAuctionStrategy`; capture all events.

| Method | Scenario | End-to-End Flow |
|---|---|---|
| `should_accumulateOrdersWithoutMatching_when_inPreOpen` | Submit limit orders in PRE_OPEN state | Orders rest in book; no fill events produced (AC-MP-01) |
| `should_rejectMarketOrders_when_inPreOpen` | Market order in PRE_OPEN | ExecType=Rejected with OrdRejReason=2 (AC-MP-02) |
| `should_runOpeningAuctionAndTransitionToContinuous` | PRE_OPEN → OPENING_AUCTION; crossing orders in book | Auction uncrosses; fill events produced; state becomes CONTINUOUS (AC-MP-05) |
| `should_transitionDirectlyToContinuous_when_auctionOpenDisabled` | PRE_OPEN → CONTINUOUS without auction | No fills from transition; continuous matching begins (AC-MP-06) |
| `should_haltAndRetainOrders_when_haltCommandReceived` | CONTINUOUS → HALTED | New orders rejected; resting orders retained (AC-MP-33 precondition) |
| `should_resumeToContinuous_when_resumeCommandReceivedAfterHalt` | HALTED → CONTINUOUS | Orders accepted again; retained orders participate (AC-MP-33) |
| `should_triggerIntradayAuction_when_circuitBreakerFires` | Fill outside band in CONTINUOUS | State transitions to INTRADAY_AUCTION; collection begins (AC-MP-15) |
| `should_haltInsteadOfAuction_when_dailyCapReached` | Max intraday auctions reached; CB fires again | HALTED, not INTRADAY_AUCTION (AC-MP-21) |
| `should_recordClosingPrice_when_closingAuctionCompletes` | CLOSING_AUCTION uncross | `ClosingPriceStore` updated; POST_CLOSE mode accepts only at closing price (AC-MP-25, AC-MP-27) |
| `should_rejectNonClosingPrice_in_postClose_TRADE_AT_LAST_mode` | POST_CLOSE; order at non-closing price | ExecType=Rejected with OrdRejReason=2 (AC-MP-28) |
| `should_runFullDailyLifecycle` | CLOSED→PRE_OPEN→OPENING_AUCTION→CONTINUOUS→PRE_CLOSE→CLOSING_AUCTION→POST_CLOSE→CLOSED | State transitions in sequence; fills and events correct at each phase (AC-MP-39) |
| `should_triggerStopsAfterAuctionUncross` | Stop orders with trigger price at auction price | Stops triggered after uncross in CONTINUOUS (AC-MP-13) |

### `SnapshotRecoveryTest`

**Scope:** `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore` — persisting and restoring order book state. File I/O in a temp directory. No Spring context.
**Setup:** Temp directory per test method; fresh pool instances; use `@TempDir` JUnit 5 annotation.

| Method | Scenario | End-to-End Flow |
|---|---|---|
| `should_restoreOrderBook_when_snapshotWrittenAndLoaded` | Populate book; write snapshot; load into fresh engine | All price levels and orders restored; bestPrice correct |
| `should_restoreStopList_when_snapshotContainsStops` | Add stop orders; snapshot; reload | Stop entries restored with correct state |
| `should_skipCommandsBelowSnapshotSeqNo_when_replaying` | Snapshot at seqNo=50; replay log from seqNo=1 | Commands seqNo <= 50 skipped; only seqNo > 50 applied (Rule from SnapshotLoader/SequencerLogReplayer) |
| `should_writeAndReadWatermark_when_persistedAndReloaded` | Write watermark=999; reload | WatermarkStore returns 999 after reload |
| `should_handleEmptySnapshotFile_when_noSnapshotExists` | No snapshot file present | SnapshotLoader produces empty order book; engine starts from seqNo=0 |

---

## Performance Tests (JMH)

### `ClobMatchingEngineBenchmark`

**Target:** `ClobMatchingEngine.submit()` on the matching hot path
**Package:** `com.soliscode.market.matching.bench`

| Benchmark Method | Workload | Metric | Baseline |
|---|---|---|---|
| `newOrderThroughput` | 50% limit buys, 50% limit sells, always crossing (immediate fill each call); pre-seeded book with 20 price levels per side; pool pre-warmed | Throughput (ops/s) | ≥ 10,000 matched orders/s per instrument (NFR N-02, AC-CLOB-21) |
| `cancelThroughput` | Alternate new-order and cancel for the same orderId; pool claim/release cycle | Throughput (ops/s) | ≥ 500,000 cancel/s (no matching) |
| `mixedWorkloadLatency` | Realistic mix: 70% new limit orders (30% of which match immediately), 20% cancels, 10% cancel/replaces | p50, p99, p99.9 latency (µs) | p99 ≤ 10 µs per submit() call |
| `stopCascadeBurst` | Sweep fills that trigger 8 stops each triggering the next (cascade depth=8); fan-out=1 per level | Throughput (ops/s), worst-case burst duration | Completes cascade chain < 100 µs; no pauses from allocation |

**JMH setup notes:**
- Warm-up: 5 iterations × 10 s each
- Measurement: 10 iterations × 10 s each
- Forks: 1
- JVM arg: `-XX:+UseZGC -XX:+ZGenerational -Xms512m -Xmx512m` (matches pool-resident hot-path)
- Verification of allocation-free hot path: run with JMH GC profiler (`-prof gc`); assert `gc.alloc.rate.norm` ≤ 0 bytes/op after warm-up for the `newOrderThroughput` benchmark

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|---|---|---|---|
| AC-CLOB-01 | `ClobMatchingEngineTest` | `should_fill_at_restingAskPrice_when_buyLimitCrossesAsk` | |
| AC-CLOB-02 | `ClobMatchingEngineTest` | `should_partialFill_when_buyQtyLessThanRestingQty` | |
| AC-CLOB-03 | `ClobMatchingEngineTest` | `should_sweepThreePriceLevels_when_buyEnoughQty` | |
| AC-CLOB-04 | `ClobMatchingEngineTest` | `should_fillFifoAtSamePrice_when_twoBidsAtEqualPrice` | |
| AC-CLOB-05 | `ClobMatchingEngineTest` | `should_cancelRemainder_when_marketBuyEmptyAskBook_CANCEL_mode` | |
| AC-CLOB-06 | `ClobMatchingEngineTest` | `should_reject_when_marketBuyEmptyAskBook_REJECT_IF_EMPTY_mode` | |
| AC-CLOB-07 | `ClobMatchingEngineTest` | `should_partialFillThenCancel_when_marketBuyBookExhausted_CANCEL_mode` | |
| AC-CLOB-08 | `ClobMatchingEngineTest` | `should_preserveQueuePosition_when_cancelReplaceDecreasesQty_PRESERVE_mode` | |
| AC-CLOB-09 | `ClobMatchingEngineTest` | `should_loseQueuePosition_when_cancelReplaceIncreasesQty_PRESERVE_mode` | |
| AC-CLOB-10 | `ClobMatchingEngineTest` | `should_loseQueuePosition_when_cancelReplacePriceChange_eitherMode` | |
| AC-CLOB-11 | `ClobMatchingEngineTest` | `should_loseQueuePosition_when_cancelReplaceDecreasesQty_RESET_mode` | |
| AC-CLOB-12 | `ClobMatchingEngineTest` | `should_cancelAggressive_when_smpCancelAggressiveDetected` | |
| AC-CLOB-13 | `ClobMatchingEngineTest` | `should_cancelResting_and_fillNext_when_smpCancelRestingDetected` | |
| AC-CLOB-14 | `ClobMatchingEngineTest` | `should_cancelBoth_when_smpCancelBothDetected` | |
| AC-CLOB-15 | `ClobMatchingEngineTest` | `should_matchNormally_when_smpNoneAndSameAccount` | |
| AC-CLOB-16 | `ClobMatchingEngineTest` | `should_collarCancelRemainder_when_fillBeyondBand` | |
| AC-CLOB-17 | `ClobMatchingEngineTest` | `should_useBackupBestOpposite_when_collarColdStart_noLastTrade` | |
| AC-CLOB-18 | `ClobMatchingEngineTest` | `should_sweepThreePriceLevels_when_buyEnoughQty`, `should_produceOneFillPerRestingOrder_not_onePerPriceLevel` | |
| AC-CLOB-19 | `ClobMatchingEngineTest` | `should_throwIllegalState_when_crossedBookCreatedManually` | |
| AC-CLOB-20 | `CrossedBookFuzzTest` | `should_neverCrossBook_when_randomBuySellLimitOrders` | |
| AC-CLOB-21 | `ClobMatchingEngineBenchmark` | `newOrderThroughput` | JMH |
| AC-CLOB-22 | `ClobMatchingEngineTest` | `should_rejectMarketOrder_when_collarColdStart_noReferenceAtAll` | |
| AC-CLOB-23 | `ClobMatchingEngineTest` (config validation path) | Validated via `EngineFixtures` constructor guard | `width-bps=0` must throw at engine construction |
| AC-CLOB-24 | `ClobMatchingEngineTest` | `should_trackCorrectCumQtyAndLeavesQty_acrossMultiLevelSweep` | |
| AC-CLOB-25 | `ClobMatchingEngineTest` | `should_reject_when_newBidCreatesLevelBeyondCap` | |
| AC-CLOB-26 | `ClobMatchingEngineTest` | `should_rejectCancelReplace_when_destinationLevelAtCapAndNew` | |
| AC-CLOB-27 | `ClobMatchingEngineTest` | `should_sweepAggressively_when_cancelReplaceMovesToCrossablePrice` | |
| AC-CLOB-28 | `OrderStatePoolTest` (via `OrderManagerTest`) | `should_warnAtStartup_when_poolSizedBelowNTimesMaxRestingOrders` | See Gaps section |
| AC-CLOB-29 | `OrderManagerTest` | Complement of AC-CLOB-28 | |
| AC-CLOB-30 | `MatchingLayerIntegrationTest` | `should_passAcClob30_when_NSessionsAtMaxRestingOrders` | |
| AC-OL-01 | `InstrumentProcessorTest` | `should_emitNewEventBeforeAnyMatch_when_limitOrderSubmitted` | |
| AC-OL-02 | `InstrumentProcessorTest` | `should_produceNewAndFillEvents_when_crossingLimitOrdersSubmitted` | |
| AC-OL-11 | `InstrumentProcessorTest` | `should_triggerStops_after_fillsOccur`, `should_emitTriggerNewBeforeFillReports_when_stopTriggered` | |
| AC-IOC-01 – AC-IOC-10 | `IocFokMatchingTest` | One method per AC | |
| AC-FOK-01 – AC-FOK-15 | `IocFokMatchingTest` | One method per AC | |
| AC-ST-01 | `StopListTest` | `should_triggerBuyStop_when_highPxGteStopPx` | |
| AC-ST-02 | `StopListTest` | `should_triggerSellStop_when_lowPxLteStopPx` | |
| AC-ST-03 | `InstrumentProcessorTest` | `should_triggerStops_after_fillsOccur` | |
| AC-ST-04 | `InstrumentProcessorTest` | Stop-limit conversion path | |
| AC-ST-05 | `InstrumentProcessorTest` | `should_emitTriggerNewBeforeFillReports_when_stopTriggered` | |
| AC-ST-08, AC-ST-09 | `StopListTest` | `should_returnTriggeredInPricePriorityOrder_*` | |
| AC-ST-10 | `StopListTest`, `InstrumentProcessorTest` | `should_deferRemainingStops_when_cascadeDepthLimitReached`, `should_limitCascadeDepth_*` | |
| AC-ST-12 | `StopListTest` | `should_preserveEntryNanos_when_cancelReplaceDecreasesQtyOnlyInPreserveMode` | |
| AC-ST-13, AC-ST-14 | `StopListTest`, `MatchingLayerIntegrationTest` | Standby/failover paths | Integration required |
| AC-ST-16 | `StopListTest` | `should_advanceToRemoved_when_syntheticCommandApplied` | |
| AC-ST-17 – AC-ST-19 | `StopListTest` | Stop notional cap tests | |
| AC-ST-21 | `StopListTest` | `should_deferExcessStops_when_fanOutLimitReached` | |
| AC-ICE-01 – AC-ICE-27 | `IcebergOrderTest` | One method per AC | AC-ICE-27 also in `CrossedBookFuzzTest` |
| AC-MQ-01 – AC-MQ-24 | `MinimumQuantityOrderTest` | One method per AC; MQ-18/19/20 in `MarketPhasesIntegrationTest` | |
| AC-MP-01 – AC-MP-42 | `MarketPhasesIntegrationTest`, `AuctionStrategyTest`, `AuctionManagerTest`, `InstrumentStateStoreTest`, `CircuitBreakerMonitorTest` | Distributed across test classes | |

---

## Test Configuration

```yaml
# src/test/resources/test-matching.yml
# Minimal configuration used by EngineFixtures and InstrumentProcessorFixtures
# No Spring context; values used as constructor arguments directly.

matching:
  order-state-pool-size: 10000
  max-price-levels-per-instrument: 500
  cancel-replace-priority: RESET_ON_ANY_CHANGE
  self-match-prevention: NONE
  self-match-prevention-key: ACCOUNT
  market-order-no-liquidity: CANCEL
  market-order-price-protection: NONE
  pool-exhaustion-policy: REJECT
  stop-cascade-depth-limit: 8
  stop-trigger-fan-out-limit: 50
  iceberg-priority: SAME_PRIORITY
  iceberg-display-change-priority: RESET
  iceberg-hidden-change-priority: RESET
  min-fill-qty.enabled: false
```

**JUnit 5 tags for selective execution:**

```java
@Tag("unit")           // All unit tests; no file I/O, no network, no Spring
@Tag("integration")    // Integration tests; file I/O allowed via @TempDir
@Tag("perf")           // JMH benchmarks (run separately via benchmark JAR)
@Tag("fuzz")           // Property-based / randomized tests; may be slower
```

Maven profile selection:
```
mvn test -Dgroups="unit"          # unit tests only
mvn test -Dgroups="unit,integration"  # unit + integration
mvn package && java -jar target/benchmarks.jar -f 1 -wi 5 -i 10  # perf
```

---

## Gaps and Risks

| AC ID / Area | Gap | Mitigation |
|---|---|---|
| AC-CLOB-20, AC-ICE-27 (property-based) | JUnit 5 does not natively support property-based testing; random seeds can make failures non-reproducible | Use a fixed seed for deterministic fuzz runs; log the seed so any failing case can be replayed exactly. Consider integrating jqwik (a JUnit 5-native property library) for structured shrinkage. |
| AC-ST-13, AC-ST-14 (Topology B/C standby/failover) | Full standby/failover requires two running `InstrumentProcessor` instances sharing the same sequencer log — outside the scope of a pure unit test | Tag these `@integration`. Use two in-process `InstrumentProcessor` instances sharing a mocked `SequencerLogTransport` replay; one instance acts as primary, the other as standby. Document that Chronicle Queue is not used in this test; the transport is a synthetic in-memory log. |
| AC-CLOB-28 (pool-size WARN at startup) | The WARN is emitted by `MarketConfigValidator` in `market-app`, not by `market-matching` classes | Test in `market-matching` by asserting the `OrderStatePool` constructor parameters against the sizing formula. The `MarketConfigValidator` WARN itself is tested in a `market-app` test. Cross-reference noted in both test docs. |
| AC-MP-12, AC-MP-26 (market data assertions from auction) | Assertions require verifying events published on the marketdata transport (BookChanged, PriceReference, closing price MDEntryType=5) | Use a mock or captured-event transport in `MarketPhasesIntegrationTest`; assert on events captured by the mock, not on actual FIX wire messages. |
| AC-MQ-18 / AC-MQ-19 (MinQty ignored in auction, resumes after) | Requires full auction lifecycle plus MinQty orders | Covered in `MarketPhasesIntegrationTest` — more setup than a unit test but avoids requiring Spring context. |
| `EtcdLeaseManager` (Topology B/C lease) | Full etcd integration requires a running etcd cluster | Not tested in `market-matching` unit/integration tier. An etcd Testcontainer test belongs in a separate `market-app` integration test suite. `InMemoryLeaseManager` serves as the substitute for all matching-layer tests. |
| `SnapshotWriter` / `SequencerLogReplayer` with Chronicle Queue | Chronicle Queue is a runtime-only dependency (not compile scope) in Topology A | `SnapshotRecoveryTest` uses `@TempDir` and plain file I/O paths only. The Chronicle Queue tailer (`SequencerLogReplayer`) is exercised with a mock that replays from a pre-built list of `MutableMatchingCommand` objects. Actual Chronicle Queue round-trip is tested in `market-app` topology tests. |
| NFR N-03 (allocation-free hot path) | Proving zero allocation requires bytecode-level inspection or a specialized profiler; JMH alone does not guarantee this | JMH `gc` profiler (`-prof gc`) reports `gc.alloc.rate.norm` bytes per operation. Assert this equals 0 bytes/op in the `newOrderThroughput` benchmark after warm-up. Document the assertion as a manual check until a CI-compatible allocation-assertion library (e.g., `io.github.jbellis.allocation-instrumenter`) is adopted. |