# Test Design: Feature 001 — CLOB Matching Engine

> Source: `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/tech-design/features/001-clob-matching-engine.md`, `docs/system-design/system/constitution.md`, `docs/system-design/system/decisions/002-matching-concurrency.md`, `docs/system-design/system/decisions/003-matching-engine-design.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `SortedLongKeyMapTest` | `com.soliscode.market.api` | unit | 22 | Validates sorted map correctness, boundary conditions, iteration contract |
| `OrderBookTest` | `com.soliscode.market.matching` | unit | 18 | Validates bid/ask insertion, removal, FIFO ordering, depth snapshot, pool lifecycle |
| `OrderEntryPoolTest` | `com.soliscode.market.matching` | unit | 8 | Validates claim/release cycle, exhaustion behaviour, reset on release |
| `ArrayDequePoolTest` | `com.soliscode.market.matching` | unit | 6 | Validates claim/release cycle, clear-on-release, exhaustion |
| `OrderStatePoolTest` | `com.soliscode.market.matching` | unit | 8 | Validates claim/release, stack semantics, reset on release, exhaustion |
| `ClobMatchingEngineTest` | `com.soliscode.market.matching` | unit | 62 | Core matching logic: fills, price-time priority, SMP, cancel/replace, market orders, collar, FOK dry-run, pool exhaustion, price-level cap, crossed-book guard |
| `CollarPriceProtectionTest` | `com.soliscode.market.matching` | unit | 12 | Market-order COLLAR price protection: stop-sweep on band breach, NONE sweeps everything, boundary calculations, BEST_OPPOSITE reference, REJECT mode, zero-width, last-trade fallback |
| `ClobMatchingEngineCollarReferenceFallbackTest` | `com.soliscode.market.matching` | unit | 5 | Phase 5.2: LAST_TRADE → BEST_OPPOSITE → REJECT decision branches inside `priceMatches`/`resolveCollarReference`/`resolveBestOpposite` |
| `FatFingerSystemTest` | `com.soliscode.market.systemtest` | system | 4 | Phase 5.2: end-to-end collar via FIX wire — outside-band reject, within-band fill, BEST_OPPOSITE fallback, no-reference cancel. Runs against `CollarTopologyASystemTest` (collar profile override). |
| `StopListTest` | `com.soliscode.market.matching` | unit | 16 | Stop insertion, removal, trigger logic (buy/sell), cascade depth, FIFO within trigger price |
| `OrderManagerTest` | `com.soliscode.market.matching` | unit | 20 | Order lifecycle orchestration, IOC/FOK residual cancellation, CancelAll, pool exhaustion policy dispatch |
| `InstrumentProcessorTest` | `com.soliscode.market.matching` | unit | 14 | Idempotency guard, event routing, stop trigger invocation, BookChanged emission, seqNo tracking |
| `InstrumentRouterTest` | `com.soliscode.market.matching` | unit | 8 | Command routing by instrumentId, CancelAll broadcast, sequence header stripping |
| `MarketConfigValidatorMatchingTest` | `com.soliscode.market.app` | unit | 10 | Startup validation rules for collar width-bps, pool-size vs max-resting, price-level-cap |
| `ClobMatchingEngineIntegrationTest` | `com.soliscode.market.matching` | integration | 18 | Full stack in-process: order book + stop list + engine wired together through InstrumentProcessor |
| `CancelOnDisconnectMatchingTest` | `com.soliscode.market.matching` | integration | 6 | CancelAll command clears all resting orders for a session; BookChanged emitted once after sweep |
| `ClobMatchingEngineBenchmark` | `com.soliscode.market.matching` | perf | 4 | JMH throughput and latency benchmarks against N-02 and N-03 targets |

---

## Fixtures and Builders

### `MatchingCommandFixture`

**Purpose:** Builds `MutableMatchingCommand` instances for all order types and command types used in tests.
**Used by:** `ClobMatchingEngineTest`, `OrderManagerTest`, `InstrumentProcessorTest`, `InstrumentRouterTest`, `ClobMatchingEngineIntegrationTest`

**Key methods:**

```java
// Fluent builder methods
MatchingCommandFixture newLimitBuy(long orderId, long price, long qty)
MatchingCommandFixture newLimitSell(long orderId, long price, long qty)
MatchingCommandFixture newMarketBuy(long orderId, long qty)
MatchingCommandFixture newMarketSell(long orderId, long qty)
MatchingCommandFixture newIocBuy(long orderId, long price, long qty)
MatchingCommandFixture newFokBuy(long orderId, long price, long qty)
MatchingCommandFixture newStop(long orderId, Side side, long stopPrice, long qty)
MatchingCommandFixture newStopLimit(long orderId, Side side, long stopPrice, long limitPrice, long qty)
MatchingCommandFixture cancel(long orderId, long price, Side side)
MatchingCommandFixture cancelReplace(long orderId, long newPrice, long newQty, Side side)
MatchingCommandFixture cancelAll(int sessionId)

// Modifier methods for edge-case testing
MatchingCommandFixture withSessionId(int sessionId)
MatchingCommandFixture withAccountId(int accountId)
MatchingCommandFixture withFirmId(int firmId)
MatchingCommandFixture withDisplayQty(long displayQty)   // iceberg
MatchingCommandFixture withMinQty(long minQty)

MutableMatchingCommand build()
```

### `ClobEngineFactory`

**Purpose:** Constructs fully wired `ClobMatchingEngine` instances with configurable policies and pre-allocated pools at controlled sizes for unit tests.
**Used by:** `ClobMatchingEngineTest`, `OrderManagerTest`, `InstrumentProcessorTest`, `ClobMatchingEngineIntegrationTest`

**Key methods:**

```java
// Creates a default engine with NONE SMP, RESET_ON_ANY_CHANGE cancel-replace, CANCEL no-liquidity, NONE collar
static ClobMatchingEngine defaultEngine(int maxLevels, int poolSize)

// Creates an engine with specified SMP mode and key
static ClobMatchingEngine withSmp(SelfMatchPrevention smp, SelfMatchPreventionKey key, int maxLevels, int poolSize)

// Creates an engine with collar protection active
static ClobMatchingEngine withCollar(int collarWidthBps, CollarReference ref, int maxLevels, int poolSize)

// Creates an engine with PRESERVE_ON_DECREASE_ONLY cancel-replace priority
static ClobMatchingEngine withPreservePriority(int maxLevels, int poolSize)

// Creates an engine with configurable no-liquidity mode
static ClobMatchingEngine withNoLiquidity(MarketOrderNoLiquidity mode, int maxLevels, int poolSize)

// Returns associated pools for pool-level assertions
OrderEntryPool entryPool()
ArrayDequePool<OrderEntry> dequePool()
```

### `MatchingEventAssert`

**Purpose:** Custom AssertJ assertion extension for `MatchingEvent` / `MutableMatchingEvent` to produce clear failure messages for fill assertions.
**Used by:** All test classes producing or consuming `MatchingEvent` lists.

**Key methods:**

```java
MatchingEventAssert hasExecType(ExecType type)
MatchingEventAssert hasOrderId(long orderId)
MatchingEventAssert hasFillPrice(long price)
MatchingEventAssert hasFillQty(long qty)
MatchingEventAssert hasCumQty(long cumQty)
MatchingEventAssert hasLeavesQty(long leavesQty)
MatchingEventAssert isFor(long orderId, ExecType type)
```

### `OrderBookStateAssert`

**Purpose:** Custom AssertJ assertion for structural `OrderBook` state (level count, best price, total resting quantity).
**Used by:** `OrderBookTest`, `ClobMatchingEngineTest`, `ClobMatchingEngineIntegrationTest`

**Key methods:**

```java
OrderBookStateAssert hasBestPrice(long price)
OrderBookStateAssert hasLevelCount(int count)
OrderBookStateAssert isEmpty()
OrderBookStateAssert hasRestingQtyAtPrice(long price, long qty)
```

---

## Unit Tests

### `SortedLongKeyMapTest`

**Tests:** `SortedLongKeyMap<V>` (`com.soliscode.market.api`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnEmptyState_when_constructed` | New map with capacity 10 | `size()==0`, `isEmpty()==true`, `isFull()==false` |
| `should_insertSingleEntry_when_putCalled` | Put one key-value pair | `size()==1`, `get(key)` returns value |
| `should_maintainAscendingOrder_when_multipleKeysInserted` | Insert keys 30, 10, 20 in that order | `keyAt(0)==10`, `keyAt(1)==20`, `keyAt(2)==30` |
| `should_returnFirstKey_when_multipleEntriesPresent` | Keys 5, 15, 25 | `firstKey()==5` |
| `should_returnLastKey_when_multipleEntriesPresent` | Keys 5, 15, 25 | `lastKey()==25` |
| `should_returnNull_when_getCalledOnAbsentKey` | Map with key 10; get(20) | Returns `null` |
| `should_removeAndShiftEntries_when_middleKeyRemoved` | Keys 10, 20, 30; remove 20 | `size()==2`, `keyAt(0)==10`, `keyAt(1)==30` |
| `should_removeAndReturnValue_when_keyPresent` | Insert and then remove same key | Returns previously stored value; `size()==0` |
| `should_returnNull_when_removeCalledOnAbsentKey` | Remove key not in map | Returns `null`; size unchanged |
| `should_reflectFull_when_capacityReached` | Insert exactly `capacity` entries | `isFull()==true`, `size()==capacity` |
| `should_supportIteration_withoutAllocation_when_traversingAllEntries` | Insert 5 entries; iterate via index 0..size-1 | All keys and values accessible in sorted order; no `Iterator` object needed |
| `should_handleInvertedKeyPattern_when_usedForBidSide` | Keys stored as `Long.MAX_VALUE - price`; insert prices 100, 101, 99 | Iteration produces inverted keys in ascending order; highest bid accessible via `firstKey()` |
| `should_replaceExistingValue_when_samePutKeyInserted` | Put key 10 twice with different values | `get(10)` returns second value; `size()==1` |
| `should_handleMinimumCapacity_when_capacityIsOne` | Capacity=1; insert one entry | Works correctly; `isFull()==true` after insert |
| `should_clearAllEntries_when_keySequentiallyRemoved` | Insert 3 entries; remove all | `isEmpty()==true` after last removal |
| `should_preserveSortOrderAfterRemoval_when_firstKeyRemoved` | Keys 10, 20, 30; remove 10 | `firstKey()==20` |
| `should_preserveSortOrderAfterRemoval_when_lastKeyRemoved` | Keys 10, 20, 30; remove 30 | `lastKey()==20` |
| `should_returnCorrectBinarySearchPosition_when_duplicateKeyRangeProvided` | Keys 10, 20, 40; call `get(30)` | Returns `null` (absent); no off-by-one |
| `should_supportLargeKeyRange_when_longMaxValueEdgeUsed` | Keys `Long.MAX_VALUE - 1`, `Long.MAX_VALUE` | No overflow in comparisons; correct sort order |
| `should_storeArbitraryValueTypes_when_genericParameterUsed` | `SortedLongKeyMap<ArrayDeque<String>>`; put and get | Returns correct `ArrayDeque` instance |
| `should_returnSizeZero_when_singleEntryRemovedAfterInsert` | Insert 1 entry, remove it | `size()==0`, `isEmpty()==true` |
| `should_reportIsFull_after_insertAtCapacity_andNotAfterRemoval` | Fill to capacity, then remove one | `isFull()` transitions from `true` to `false` |

---

### `OrderBookTest`

**Tests:** `OrderBook` (`com.soliscode.market.matching`)
**Mocks:** None (real `ArrayDequePool` with controlled capacity)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnEmptyBook_when_constructed` | New `OrderBook` | `isEmpty()==true`, `levelCount()==0`, `bestPrice()` returns sentinel |
| `should_insertOrderAtNewLevel_when_priceNotPresent` | Insert one `OrderEntry` at price 100 | `levelCount()==1`, `bestPrice()==100` |
| `should_maintainFifoOrder_when_multipleOrdersAtSamePrice` | Insert orders A, B, C at price 100 | `pollBest()` returns A, then B, then C |
| `should_insertAtCorrectLevel_when_multipleDistinctPrices` | Insert prices 101, 99, 100 (ask side) | `bestPrice()==99`; `levelAt(0)` contains price-99 order |
| `should_removeExistingOrder_when_removeCalledWithCorrectId` | Insert then remove by orderId+price | Returned `OrderEntry` matches; level removed if empty; deque returned to pool |
| `should_returnNull_when_removeCalledForAbsentOrderId` | Remove orderId not in book | Returns `null`; book state unchanged |
| `should_returnDequeToPool_when_priceLevelBecomesEmpty` | Insert single order at price 100, remove it | `ArrayDequePool.available()` increases by 1 |
| `should_drainLevelOnPollBest_when_multipleOrdersAtBestPrice` | 3 orders at best price; poll all | Level removed after 3rd poll; `isEmpty()==true` |
| `should_produceBidPriorityOrder_when_invertedKeyModeUsed` | Bid book; insert prices 99, 101, 100 | `bestPrice()==101` (highest bid first) |
| `should_produceAskPriorityOrder_when_naturalKeyModeUsed` | Ask book; insert prices 101, 99, 100 | `bestPrice()==99` (lowest ask first) |
| `should_snapshotEmptyBook_when_depthSnapshotCalledOnEmptyBook` | `depthSnapshot(5, ...)` on empty book | Output arrays contain zeros; no exception |
| `should_snapshotExactlyN_when_moreThanNLevelsPresent` | 6 distinct price levels; depth=3 | Output arrays contain exactly 3 prices in priority order |
| `should_snapshotAllLevels_when_fewerThanNLevelsPresent` | 2 distinct price levels; depth=5 | Output arrays contain 2 filled entries; remainder zero |
| `should_aggregateQuantityPerLevel_when_multipleOrdersAtSamePrice` | 3 orders at price 100 with qty 10, 20, 30 | Snapshot shows price=100, qty=60, count=3 |
| `should_returnLevelCount_when_levelsAddedAndRemoved` | Insert 5 levels, remove 2 | `levelCount()==3` |
| `should_reuseLevelAfterRemoval_when_samepriceReinserted` | Insert at 100, drain level, insert again at 100 | `levelCount()==1`; FIFO intact for new insertion |
| `should_preservePartialLevel_when_onlyOneOrderOfManyRemoved` | 3 orders at price 100; remove middle order by id | Level still present; `levelCount()==1`; remaining orders intact |
| `should_returnSentinelBestPrice_when_bookIsEmpty` | Empty book `bestPrice()` | Returns `Long.MIN_VALUE` |

---

### `OrderEntryPoolTest`

**Tests:** `OrderEntryPool` (`com.soliscode.market.matching`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claimEntry_when_poolHasCapacity` | Pool size 10; claim one | Returns non-null `OrderEntry`; `available()==9` |
| `should_returnNull_when_poolExhausted` | Claim all 10; claim one more | Returns `null` |
| `should_releaseToPool_when_entryReturned` | Claim and release | `available()` returns to initial value |
| `should_resetEntry_when_released` | Claim, mutate fields, release, reclaim | Reclaimed entry has clean state after `reset()` |
| `should_reuseEntry_when_claimedAfterRelease` | Release and reclaim same entry | Returns the same or equivalent clean object |
| `should_trackAvailableCount_when_multipleClaimsAndReleases` | Claim 3, release 2, available? | `available()==capacity-1` |
| `should_initEntry_when_initCalledAfterClaim` | Claim and call `init(...)` with specific values | All fields reflect the passed arguments |
| `should_handlePoolSize1_when_minimalPool` | Pool size 1; claim; verify exhausted; release; reclaim | Works correctly through full cycle |

---

### `ArrayDequePoolTest`

**Tests:** `ArrayDequePool<OrderEntry>` (`com.soliscode.market.matching`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claimDeque_when_poolHasCapacity` | Pool size 5; claim one | Returns non-null `ArrayDeque`; `available()` decrements |
| `should_returnNull_when_poolExhausted` | Claim all; claim one more | Returns `null` |
| `should_clearDequeOnRelease_when_dequeContainsEntries` | Claim, add elements, release | Released deque is empty (`deque.isEmpty()==true`) |
| `should_returnToPool_when_released` | Claim and release | `available()` returns to initial value |
| `should_constructWithInitialCapacity_when_dequeInitialCapacitySet` | `new ArrayDequePool(5, 64)` | Deques are pre-sized to initial capacity (no resizing on typical usage) |
| `should_recycleDequeForReuse_when_claimedAfterRelease` | Release and reclaim | Returns a clear deque |

---

### `OrderStatePoolTest`

**Tests:** `OrderStatePool` (`com.soliscode.market.matching`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claimState_when_poolHasCapacity` | Pool size 8; claim one | Returns non-null `OrderState`; `available()==7` |
| `should_returnNull_when_poolExhausted` | Claim all 8; claim one more | Returns `null` |
| `should_releaseToPool_when_stateReturned` | Claim and release | `available()` returns to initial value |
| `should_resetStateOnRelease_when_fieldsPopulated` | Claim, set `leavesQty=100`, release, reclaim | `leavesQty==0` after reset |
| `should_exhibitStackSemantics_when_claimAndReleaseMixed` | Claim 3, release 1, claim 1 | `available()` stays consistent; no double-free |
| `should_handleSingleCapacity_when_poolSizeIsOne` | Pool size 1; full claim/release cycle | Works correctly |
| `should_setStatusToWorking_when_claimedAndInitialised` | Claim and initialise | `status==OrderState.WORKING` |
| `should_trackAvailableAccurately_when_multipleReleases` | Claim 4, release 4 | `available()==capacity` after all releases |

---

### `ClobMatchingEngineTest`

**Tests:** `ClobMatchingEngine` (`com.soliscode.market.matching`)
**Mocks:** None (real `OrderEntryPool`, `ArrayDequePool` at controlled size; no transport)

#### Subgroup: Basic Fills

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_produceFillEvents_when_aggressiveBuyMatchesRestingSell` | Sell rests at 100; buy arrives at 100 | Two `MatchingEvent`s: one for each side; fill price == resting ask price (AC-CLOB-01) |
| `should_decrementRestingQty_when_partialFill` | Resting sell qty=100; buy qty=40 | Resting `OrderEntry.quantity==60`; resting event `leavesQty==60` (AC-CLOB-02) |
| `should_removeRestingOrder_when_fullyFilled` | Resting sell qty=50; buy qty=50 | Book empty after fill; `OrderEntry` released to pool |
| `should_sweepMultipleLevels_when_aggressiveOrderCrossesThreeLevels` | 3 resting asks at 100, 101, 102; buy at 102 | 6 `MatchingEvent`s; 3 resting fills + 3 aggressive partial fills (AC-CLOB-03) |
| `should_fillAtRestingPrice_when_aggressivePriceDiffersFromResting` | Resting sell at 100; aggressive buy at 105 | Fill price == 100, not 105 (Rule 3 / AC-CLOB-01) |
| `should_accumulateCumQty_when_multipleRestingOrdersConsumed` | 3 resting sells qty=10 each; buy qty=30 | Aggressive `cumQty` increments: 10, 20, 30; final `leavesQty==0` (AC-CLOB-24) |
| `should_emitOneEventPerRestingOrder_when_sweepingMultipleOrders` | 3 resting orders at same price; aggressive fill | 6 events (2 per resting order), not 2 (AC-CLOB-18) |

#### Subgroup: Price-Time Priority (FIFO)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_fillEarliestOrderFirst_when_multipleOrdersAtSamePrice` | Orders A (t=1), B (t=2), C (t=3) resting at same price | A filled first, then B, then C (AC-CLOB-04) |
| `should_prioritiseLowerAskPrice_when_multipleAskLevels` | Asks at 101 and 100; buy at 101 | Fills against 100-level first (AC-CLOB-04) |

#### Subgroup: Market Orders

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_fillAndCancelResidue_when_marketOrderExhaustsBook_cancelMode` | 2 resting sells; buy market qty exceeds available | Fills against both; `ExecType=Cancelled` for residual (AC-CLOB-05, AC-CLOB-07) |
| `should_rejectMarketOrder_when_oppositeBookEmpty_rejectIfEmptyMode` | Empty ask side; buy market | `ExecType=Rejected`; book unchanged (AC-CLOB-06) |
| `should_partialFillThenCancelResidue_when_marketOrderPartiallyFills` | 1 resting sell qty=20; buy market qty=50 | Fill qty=20 for resting side; fill qty=20 for aggressive side; cancel for residual qty=30 (AC-CLOB-07) |
| `should_notRejectMarketOrder_when_oppositeBookNonEmpty_rejectIfEmptyMode` | One resting ask; `REJECT_IF_EMPTY` mode; buy market | Order proceeds; fills if marketable |

#### Subgroup: Cancel/Replace Priority

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_preserveTimePosition_when_quantityDecreasedInPreserveMode` | Orders A, B at same price; decrease A quantity in `PRESERVE_ON_DECREASE_ONLY` mode | A remains ahead of B; fill order: A then B (AC-CLOB-08) |
| `should_resetTimePosition_when_quantityIncreasedInPreserveMode` | Orders A, B at same price; increase A quantity | A loses priority; B fills first (AC-CLOB-09) |
| `should_resetTimePosition_when_priceChangedInPreserveMode` | Cancel/replace A to new price | A re-inserted at new price level at tail (AC-CLOB-10) |
| `should_alwaysResetTimePosition_when_anyChangeInResetMode` | Orders A, B; decrease A quantity in `RESET_ON_ANY_CHANGE` | A loses priority to B (AC-CLOB-11) |
| `should_emitReplaceBeforeFill_when_cancelReplaceMovesToMarketablePrice` | Cancel/replace moves to price crossing opposite best | `resultList.get(0)` is `ExecType=Replace`; fill events follow (AC-CLOB-27) |
| `should_restoreOriginalOrder_when_cancelReplaceToFullLevel` | New price level already at capacity | `ExecType=Rejected, OrdRejReason=99`; original order still in book at original price (AC-CLOB-26) |

#### Subgroup: Self-Match Prevention

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_cancelAggressiveOrder_when_smpCancelAggressiveAndAccountMatch` | Same `accountId`; `CANCEL_AGGRESSIVE` | Aggressive order cancelled; resting untouched; no fill (AC-CLOB-12) |
| `should_cancelRestingOrder_when_smpCancelRestingAndAccountMatch` | Same `accountId`; `CANCEL_RESTING` | Resting cancelled (`ExecType=Cancelled`); sweep continues with next eligible order (AC-CLOB-13) |
| `should_cancelBothOrders_when_smpCancelBothAndAccountMatch` | Same `accountId`; `CANCEL_BOTH` | Both cancelled; book unchanged for that pair (AC-CLOB-14) |
| `should_fillWithoutSmpCheck_when_smpNone` | Same `accountId`; `NONE` mode | Normal fill; no SMP action (AC-CLOB-15) |
| `should_applySmpByFirmId_when_firmKeyConfigured` | Same `firmId`; `CANCEL_AGGRESSIVE` with `smpKey=FIRM` | Aggressive cancelled; firm-level match used |
| `should_notApplySmp_when_differentAccountAndFirmKeyIsAccount` | Different `accountId`; `CANCEL_AGGRESSIVE`, `smpKey=ACCOUNT` | Normal fill |
| `should_skipSmpedRestingAndContinue_when_cancelRestingLeavesMoreResting` | Two resting orders from same account, one from different; aggressive buy; `CANCEL_RESTING` | Same-account resting cancelled; different-account resting fills |

#### Subgroup: Market Order Collar

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_fillWithinBand_when_collarActivePriceInsideBand` | Collar 100 bps; `lastTradePx=10000`; fill at 10099 | Fill succeeds (AC-CLOB-16) |
| `should_cancelResidual_when_collarBreachedMidSweep` | Collar 100 bps; `lastTradePx=10000`; sweep produces fill at 10099 (ok), next resting at 10101 (breaches band) | Partial fill emitted; residual cancelled with `leavesQty > 0` (AC-CLOB-16) |
| `should_rejectMarketOrder_when_noReferencePrice_lastTradeMode` | `collarReference=LAST_TRADE`; `lastTradePx=0`; empty opposite side | `ExecType=Rejected, Text` contains "No reference price" (AC-CLOB-22) |
| `should_fallBackToBestOpposite_when_lastTradePxZero_bestOppositeMode` | `collarReference=LAST_TRADE`; `lastTradePx=0`; resting ask at 10100 | Uses best ask as collar centre; proceeds if fill within band of 10100 (AC-CLOB-17) |
| `should_useLastTradePxAsCollarCentre_when_lastTradePxSet` | `collarReference=LAST_TRADE`; `lastTradePx=10000` set; fill attempt | Collar computed from `lastTradePx` |

#### Subgroup: Price-Level Cap

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rejectNewOrder_when_priceLevelCapReached` | `maxPriceLevels=3`; 3 distinct bid levels present; new buy at new price | `ExecType=Rejected, OrdRejReason=99`; `levelCount()` unchanged (AC-CLOB-25) |
| `should_acceptNewOrder_when_priceMatchesExistingLevel` | `maxPriceLevels=3`; 3 levels; new order at existing price | Accepted and inserted (does not create new level) |
| `should_acceptNewOrder_when_levelCountBelowCap` | `maxPriceLevels=3`; 2 levels; new order at new price | Accepted; `levelCount()==3` |

#### Subgroup: FOK Dry-Run

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnFillableQty_when_computeFillableQtyCalled` | 3 resting asks totaling qty=150; FOK buy qty=100 | Returns 100 (fully fillable); book state unchanged |
| `should_returnPartialFillable_when_insufficientLiquidity` | Resting asks total qty=60; FOK buy qty=100 | Returns 60 (less than requested) |
| `should_notModifyBook_when_computeFillableQtyCalled` | Call `computeFillableQty()` on non-empty book | Book state identical before and after |
| `should_respectCollarInDryRun_when_collarActive` | Collar active; first resting order within band, second breaches band | Returns qty fillable only within collar band |

#### Subgroup: Sweep Price Tracking

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnSentinelSweepPrices_when_noFillsOccurred` | New order rests; no match | `sweepHighPx()==Long.MIN_VALUE`, `sweepLowPx()==Long.MIN_VALUE` |
| `should_trackSweepHighAndLow_when_multiLevelSweep` | Sweep fills at prices 100, 101, 102 | `sweepHighPx()==102`, `sweepLowPx()==100` |
| `should_updateLastTradePx_when_fillOccurs` | Fill at price 10050 | `lastTradePx()==10050` |

#### Subgroup: Crossed-Book Guard

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_throwIllegalStateException_when_bookBecomesoCrossed` | Programmatically inject crossed state via test subclass hook | `assertThatThrownBy(...).isInstanceOf(IllegalStateException.class)` (AC-CLOB-19) |

#### Subgroup: Pool Return

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnOrderEntryToPool_when_orderFullyFilled` | Resting order fully filled | `OrderEntryPool.available()` increases by 1 after fill |
| `should_returnDequeToPool_when_priceLevelDrained` | Single resting order at price; aggressive fill | `ArrayDequePool.available()` increases by 1 after level drained |
| `should_notReturnOrderEntry_when_partialFill` | Partial fill; order remains resting | Pool `available()` unchanged (partial only decrements quantity) |

---

### `StopListTest`

**Tests:** `StopList` (`com.soliscode.market.matching`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_addBuyStop_when_stopOrderAdded` | Add buy stop with `stopPrice=100` | `size()==1`; retrievable via `stopIndex` |
| `should_addSellStop_when_stopOrderAdded` | Add sell stop with `stopPrice=100` | `size()==1` |
| `should_removeBuyStop_when_cancelCalled` | Add then remove buy stop | `size()==0`; returned `StopEntry` matches |
| `should_returnNull_when_removeCalledForAbsentId` | Remove orderId not in stop list | Returns `null` |
| `should_triggerBuyStop_when_highPxExceedsTrigger` | Buy stop at `stopPrice=100`; `checkTriggers(highPx=100, lowPx=99)` | Returns list with one `StopEntry` |
| `should_notTriggerBuyStop_when_highPxBelowTrigger` | Buy stop at `stopPrice=101`; `checkTriggers(highPx=100, lowPx=99)` | Returns empty list |
| `should_triggerSellStop_when_lowPxBelowTrigger` | Sell stop at `stopPrice=100`; `checkTriggers(highPx=105, lowPx=100)` | Returns list with one `StopEntry` |
| `should_notTriggerSellStop_when_lowPxAboveTrigger` | Sell stop at `stopPrice=99`; `checkTriggers(highPx=105, lowPx=100)` | Returns empty list |
| `should_triggerMultipleBuyStops_when_highPxCrossesMultipleLevels` | Buy stops at 100, 101, 102; `checkTriggers(highPx=105, lowPx=99)` | All three returned |
| `should_maintainFifoWithinTriggerLevel_when_multipleStopsAtSamePrice` | Two buy stops at `stopPrice=100`, added at different times | First-added returned first |
| `should_respectCascadeDepthLimit_when_manyStopsCascade` | 20 buy stops; cascade limit=8; trigger all | Only 8 stops returned per `checkTriggers()` invocation |
| `should_returnEmptyList_when_noStopsPresent` | `checkTriggers(highPx=200, lowPx=1)` on empty stop list | Returns empty list; no exception |
| `should_returnStopEntryToPool_when_triggered` | Add and trigger one buy stop | `StopEntryPool.available()` increases by 1 after trigger |
| `should_returnDequeToPool_when_triggerLevelDrained` | Add one stop; trigger it; price level emptied | `ArrayDequePool.available()` increases by 1 |
| `should_trackSize_when_stopsAddedAndRemoved` | Add 3, remove 1, trigger 1 | `size()==1` |
| `should_ignoreAlreadyTriggeredStop_when_removedBeforeTrigger` | Add stop, cancel it (`remove`), then call `checkTriggers` | Not returned by `checkTriggers` |

---

### `OrderManagerTest`

**Tests:** `OrderManager` (`com.soliscode.market.matching`)
**Mocks:** `ClobMatchingEngine` (Mockito spy or partial stub for controlled event return); `StopList` (Mockito mock)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claimOrderState_when_newOrderProcessed` | Process `NEW_ORDER` command | `OrderStatePool.available()` decrements; state added to `orderStates` |
| `should_emitExecTypeNew_when_newOrderProcessed` | Process `NEW_ORDER` | Result list contains `ExecType=New` as first event |
| `should_routeStopToStopList_when_stopOrderReceived` | Process `NEW_ORDER` with `orderType=STOP` | `StopList.add()` called; engine not submitted (stop rests) |
| `should_rejectOrder_when_poolExhausted_rejectPolicy` | `OrderStatePool` exhausted; `policy=REJECT` | Returns list with `ExecType=Rejected`; pool level unchanged |
| `should_throwException_when_poolExhausted_throwPolicy` | `OrderStatePool` exhausted; `policy=THROW` | `PoolExhaustedException` thrown |
| `should_removeOrderStateFromMap_when_cancelProcessed` | New order then cancel | `orderStates` does not contain `orderId`; state released to pool |
| `should_emitExecTypeCancelled_when_cancelProcessed` | Process `CANCEL` | Result contains `ExecType=Cancelled` |
| `should_rejectCancel_when_orderIdNotFound` | Cancel for non-existent orderId | `ExecType=Rejected` (session will map to `OrderCancelReject`) |
| `should_updateOrderState_when_partialFillOccurs` | Engine returns partial fill event | `OrderState.leavesQty` decremented; `cumQty` incremented; status stays `WORKING` |
| `should_releaseOrderState_when_fullyFilled` | Engine returns full fill event | `orderStates` does not contain `orderId`; state returned to pool |
| `should_cancelIocResidue_when_iotNotFullyFilled` | IOC order; partial fill; residual `leavesQty>0` | `ExecType=Cancelled` appended for residual |
| `should_cancelEntireFok_when_fokNotFullyFillable` | FOK order; `computeFillableQty < qty` | No engine `submit()`; `ExecType=Cancelled` emitted |
| `should_cancelAllOrdersForSession_when_cancelAllCalled` | Session 1 has 3 resting orders; `cancelAll(1, ...)` | All three cancelled; pool entries released; `sessionOrders[1]` cleared |
| `should_notCancelOtherSessionOrders_when_cancelAllForOneSession` | Sessions 1 and 2 both have orders; `cancelAll(1, ...)` | Session-2 orders unaffected |
| `should_emitReplaceEvent_when_cancelReplaceProcessed` | Cancel/replace for existing working order | `ExecType=Replace` in result list |
| `should_rejectCancelReplace_when_orderNotWorking` | Cancel/replace for cancelled order | `ExecType=Rejected` |
| `should_updateSessionOrdersIndex_when_orderAdded` | Add order for session 3 | `sessionOrders.get(3)` contains the new `orderId` |
| `should_removeFromSessionOrdersIndex_when_orderCancelled` | Add then cancel order for session 3 | `sessionOrders.get(3)` is empty or absent |
| `should_maintainFirmIndex_when_orderAdded` | Add order with `firmId=42` | Firm-to-orders index contains the order |
| `should_cancelAllForFirm_when_firmKillSwitchIssued` | Two sessions with `firmId=5`; kill switch by firm | All firm orders cancelled across both sessions |

---

### `InstrumentProcessorTest`

**Tests:** `InstrumentProcessor` (`com.soliscode.market.matching`)
**Mocks:** `OrderManager` (Mockito mock), `ClobMatchingEngine` (Mockito mock), `StopList` (Mockito mock), outbound `Transport` instances (Mockito mock), `LeaseHolder` (Mockito stub returning `isHeld=true`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_processCommand_when_seqNoExceedsLastApplied` | `seqNo=5`; `lastAppliedSeqNo=4` | `OrderManager.process()` called |
| `should_skipDuplicateCommand_when_seqNoLeIsLastApplied` | `seqNo=5` processed twice | `OrderManager.process()` called only once |
| `should_updateLastAppliedSeqNo_when_commandProcessed` | Process `seqNo=7` | `lastAppliedSeqNo==7` after call |
| `should_routeEventToCorrectSession_when_fillOccurs` | Fill event for orderId with upper-16-bits = session 2 | `sessionTransport.send()` called with event for session 2 |
| `should_invokeClobCheckTriggers_when_fillsOccurred` | `sweepHighPx` non-sentinel; `sweepLowPx` non-sentinel | `StopList.checkTriggers(sweepHighPx, sweepLowPx)` called |
| `should_notInvokeCheckTriggers_when_noFillsOccurred` | `sweepHighPx==Long.MIN_VALUE` (sentinel) | `StopList.checkTriggers()` not called |
| `should_processTriggeredStops_when_checkTriggersReturnsStops` | Mock stop list returns two `StopEntry`s | `OrderManager.process()` called twice more (once per triggered stop) |
| `should_emitBookChanged_when_bestBidChanges` | Best bid changes after order inserted | `marketDataTransport.send()` called with `BookChanged` |
| `should_emitBookChanged_when_bestAskChanges` | Best ask changes after fill | `marketDataTransport.send()` called |
| `should_notEmitBookChanged_when_bestPricesUnchanged` | Order inserted at non-best price; prices unchanged | `marketDataTransport.send()` not called |
| `should_emitPriceReference_when_fillOccurs` | Fill at price 10050 | `sessionTransport.send()` called with `PriceReference` event (eventType=3) |
| `should_dropEventAndIncrementCounter_when_outboundQueueFull` | `sessionTransport.send()` returns `false` (queue full) | `matchingOutboundDrops` Agrona counter incremented |
| `should_skipEventRouting_when_leaseNotHeld` | `LeaseHolder.isHeld()==false` | `sessionTransport.send()` not called |
| `should_updatePreviousBestPriceTracking_when_bookChanges` | Successive commands; track best bid/ask transitions | `previousBestBid` / `previousBestAsk` updated correctly for next `emitBookChangedIfNeeded()` call |

---

### `InstrumentRouterTest`

**Tests:** `MdSbeInstrumentRouter` (`com.soliscode.market.matching`)
**Mocks:** `InstrumentProcessor[]` (Mockito mocks)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_routeToCorrectProcessor_when_instrumentIdModPoolSize` | 3 processors; `instrumentId=5`; `poolSize=3` | `processors[5 % 3 == 2].processCommand()` called |
| `should_broadcastCancelAll_when_commandTypeIsCancelAll` | `commandType=CANCEL_ALL` (no instrumentId); 3 processors | All 3 processors receive the command |
| `should_stripSequenceHeader_when_routingCommand` | Sequence header + payload in buffer | `processCommand` receives stripped payload at correct offset |
| `should_routeAdminCommand_when_templateIdIs7` | Admin command frame (`templateId=7`) | Routed to `AdminCommandProcessor` (or processor 0 by convention) |
| `should_handleSingleProcessor_when_poolSizeIsOne` | 1 processor; any `instrumentId` | Always routes to `processors[0]` |
| `should_routeKillSwitchToAllProcessors_when_commandTypeIsKillSwitchFirm` | `commandType=KILL_SWITCH_FIRM` | All processors receive command |
| `should_routeToProcessorZero_when_cancelAllCommandReceived` | `commandType=CANCEL_ALL` with no specific instrument | All processors notified |
| `should_notModifyCommand_when_routing` | Route command and verify fields | `seqNo` and all command fields unchanged after routing |

---

### `MarketConfigValidatorMatchingTest`

**Tests:** `MarketConfigValidator` (`com.soliscode.market.app`) — matching-specific validations
**Mocks:** Spring `ApplicationContext` (lightweight, no full context start)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_failStartup_when_collarWidthBpsIsZero` | `COLLAR` mode active; `width-bps=0` | `ApplicationContext` refresh throws; message contains "Collar width-bps must be ≥ 1" (AC-CLOB-23) |
| `should_failStartup_when_collarWidthBpsIsNegative` | `width-bps=-5` | Same failure |
| `should_passStartup_when_collarWidthBpsIsOne` | `width-bps=1` | No exception |
| `should_failStartup_when_poolSizeLessThanMaxRestingOrders` | `pool-size=50`; `max-resting-orders=100` | Startup fails; message contains "order-state-pool-size must be ≥ max-resting-orders" |
| `should_warnNotFail_when_poolSizeLessThanNTimesMaxResting` | `pool-size=90`; 2 sessions; `max-resting=50` → `N×R=100`; `pool-size<100` | Startup succeeds; WARN logged (AC-CLOB-28) |
| `should_notWarn_when_poolSizeSufficientForAllSessions` | `pool-size=110`; 2 sessions; `max-resting=50` | No WARN (AC-CLOB-29) |
| `should_failStartup_when_maxPriceLevelsIsZero` | `max-price-levels-per-instrument=0` | Startup fails with descriptive error |
| `should_failStartup_when_collarActiveAndCollarWidthBpsAbsent` | `COLLAR` mode; `width-bps` property missing | Startup fails |
| `should_passStartup_when_noCollarModeAndWidthBpsAbsent` | `NONE` mode; `width-bps` absent | No exception (collar config not required) |
| `should_reportAllFailuresTogether_when_multipleConfigViolations` | Zero `width-bps` AND `pool-size < max-resting` simultaneously | Exception message lists both errors |

---

## Integration Tests

### `ClobMatchingEngineIntegrationTest`

**Scope:** `ClobMatchingEngine` + `OrderBook` + `StopList` + `OrderManager` + `InstrumentProcessor` wired together; no Spring context; no transport; events captured via a test `Transport` stub.
**Setup:** Pre-allocated pools (size=512), a single `InstrumentProcessor` with two instruments, a mock market-data transport that captures all `BookChanged` emissions, a mock session transport that captures all `MatchingEvent`s.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_fillBothSidesAndEmitExecReports_when_opposingLimitOrdersMatch` | Submit sell limit, then buy limit at same price | Both orders flow through `InstrumentProcessor` → `OrderManager` → `ClobMatchingEngine`; two fill `MatchingEvent`s captured; book empty (AC-CLOB-01, SC-2) |
| `should_leaveResidualInBook_when_partialFillOccurs` | Sell qty=100; buy qty=40 | 40 units filled; 60 remains in ask side; book shows correct resting qty (AC-CLOB-02, SC-3) |
| `should_sweepThreeLevels_when_aggressiveBuyCoversMultipleAsks` | 3 resting asks at distinct prices; buy covers all three | 6 fill events; ask book empty after sweep (AC-CLOB-03) |
| `should_triggerStopOrder_when_fillCrossesStopPrice` | Stop buy order at `stopPrice=100`; fill on the book pushes `sweepHighPx >= 100` | `StopList.checkTriggers()` fires; triggered stop submitted as synthetic command; stop order fills |
| `should_emitBookChanged_after_eachSubmit_when_bestPriceChanges` | Submit buy then sell at different prices | `marketDataTransport` receives two `BookChanged` events with correct depth arrays |
| `should_cancelAllOrdersForSession_when_cancelAllCommandReceived` | Session 1: 3 resting orders; submit `CANCEL_ALL` commandType | All 3 orders cancelled; 3 `ExecType=Cancelled` events; book empty |
| `should_notCrossBook_when_fuzzRandomOrderOperations` | 1,000 random new/cancel/cancel-replace operations on one instrument | `OrderBook.bestBid() < OrderBook.bestAsk()` asserted after every submit (AC-CLOB-20, SC-8) |
| `should_rejectDuplicateSequenceNumber_when_sameSeqNoResubmitted` | Submit command with `seqNo=10` twice | Second submission triggers idempotency guard; `OrderManager.process()` called only once |
| `should_returnPoolEntries_after_fullCancelAll` | Session with max resting orders (N); submit `CANCEL_ALL` | Pool `available()` returns to pre-test level after all cancels |
| `should_emitPriceReference_when_fillOccursBetweenSessions` | Orders from two distinct sessions | Both `sessionId` SPSCs receive their respective fill events; `PriceReference` event routed correctly |
| `should_cascadeStopTriggers_when_stopFillTriggersAnotherStop` | Stop A triggers, fills, causing `sweepHighPx` to cross stop B's price | Both stops triggered in one `processCommand` cycle; two synthetic commands submitted |
| `should_limitCascade_when_stopCascadeDepthLimitReached` | 20 chained stop orders; `cascadeDepthLimit=8` | At most 8 depths of cascading per `checkTriggers` invocation |
| `should_maintainCorrectBook_after_multipleReplaceOperations` | 5 cancel/replace operations on one resting order | Book reflects final replaced price and quantity; no leaked `OrderEntry` instances |
| `should_rejectOrder_when_poolExhaustedAndPolicyIsReject` | Pool size=5; submit 6 orders | First 5 accepted; 6th emits `ExecType=Rejected, Text="Order pool exhausted"` (AC-CLOB-30 boundary) |
| `should_produceCorrectFillsForMultipleInstruments_when_routedByInstrumentId` | Instruments 1 and 2 both have resting orders; crossing orders submitted for each | Fills on instrument 1 do not affect instrument 2 book; events routed to correct `InstrumentProcessor` |
| `should_verifyPoolLevelReturn_after_threeSessionLoadTest` | 3 sessions × 100 orders each; cancel all via CancelAll | Pool returns to initial level; no pool leak |
| `should_produceFokCancellation_when_fokNotFullyFillable` | FOK buy qty=100; only 60 resting on ask | No fills; `ExecType=Cancelled` emitted; book unchanged |
| `should_produceFokFills_when_fokFullyFillable` | FOK buy qty=60; exactly 60 resting | Full fill; `ExecType=Fill`; book empty |

---

### `CancelOnDisconnectMatchingTest`

**Scope:** `OrderManager` + `ClobMatchingEngine` + `InstrumentProcessor` wired together; tests the `CANCEL_ALL` command type path end-to-end.
**Setup:** Same as `ClobMatchingEngineIntegrationTest`; 2 sessions each with 5 resting orders.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_cancelAllRestingOrders_when_cancelAllForSessionSubmitted` | Session 1 cancel-all command | 5 `ExecType=Cancelled` events for session 1; ask/bid book cleared of session-1 orders |
| `should_preserveOtherSessionOrders_when_cancelAllForOneSession` | Cancel-all for session 1 only | Session-2 orders remain on book; session-2 events not emitted |
| `should_emitCoalescedBookChanged_after_cancelAll` | Cancel 5 orders across 3 price levels via cancel-all | `marketDataTransport` receives one `BookChanged` per direction (not five) |
| `should_returnAllPoolEntries_after_cancelAll` | 10 resting orders; cancel-all | Pool `available()` matches pre-test level |
| `should_handleEmptyBook_when_cancelAllForSessionWithNoOrders` | Session with no resting orders; cancel-all | No events; no exception |
| `should_cancelStopOrders_when_cancelAllIncludesStopListEntries` | Session has resting limit + stop orders; cancel-all | Both limit and stop entries cancelled; stop list cleared for that session |

---

## Performance Tests (JMH)

### `ClobMatchingEngineBenchmark`

**Target:** `ClobMatchingEngine.submit()` via `InstrumentProcessor.processCommand()` hot path
**Location:** `market-matching/src/jmh/java/com/soliscode/market/matching/`
**Run:** `java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10`

| Benchmark Method | Target | Metric | Baseline |
|-----------------|--------|--------|---------|
| `benchmarkLimitOrderNoMatch` | `submit()` — resting limit order; no fill | Throughput (ops/s) | ≥ 1,000,000 ops/s |
| `benchmarkLimitOrderSingleFill` | `submit()` — one fill per invocation | Throughput (ops/s) | ≥ 500,000 ops/s; p99 latency ≤ 1 µs (AC-CLOB-21, N-02) |
| `benchmarkLimitOrderMultiLevelSweep` | `submit()` — 3-level sweep per invocation | Throughput (ops/s) | ≥ 10,000 matched orders/s (success criterion SC-10) |
| `benchmarkCancelReplaceRoundtrip` | `submit()` — cancel-replace followed by re-rest | Throughput (ops/s) | ≥ 500,000 ops/s |

**Benchmark setup notes:**

- Warm-up: 5 iterations × 3 seconds each before measurement; JIT is at steady state before recording.
- State setup: pre-populated order book with 50 resting orders at 10 price levels per side; pools sized to 10,000.
- All pools pre-warmed (all entries claimed and released once) before benchmark iterations start.
- The benchmark thread drives `InstrumentProcessor.processCommand()` directly (no queue; single-threaded, matching the single-owner contract).
- JMH `@State(Scope.Thread)` used to isolate pool and book state per benchmark thread.
- Measure both `@BenchmarkMode(Mode.Throughput)` and `@BenchmarkMode(Mode.SampleTime)` to capture p99 latency distribution.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-CLOB-01 | `ClobMatchingEngineTest` | `should_produceFillEvents_when_aggressiveBuyMatchesRestingSell`, `should_fillAtRestingPrice_when_aggressivePriceDiffersFromResting` | Fill price = resting ask price |
| AC-CLOB-02 | `ClobMatchingEngineTest`, `ClobMatchingEngineIntegrationTest` | `should_decrementRestingQty_when_partialFill`, `should_leaveResidualInBook_when_partialFillOccurs` | Residual `OrderEntry` in book with decremented quantity |
| AC-CLOB-03 | `ClobMatchingEngineTest`, `ClobMatchingEngineIntegrationTest` | `should_sweepMultipleLevels_when_aggressiveOrderCrossesThreeLevels`, `should_sweepThreeLevels_when_aggressiveBuyCoversMultipleAsks` | One event per resting order per level |
| AC-CLOB-04 | `ClobMatchingEngineTest`, `OrderBookTest` | `should_fillEarliestOrderFirst_when_multipleOrdersAtSamePrice`, `should_maintainFifoOrder_when_multipleOrdersAtSamePrice` | FIFO by `entryNanos` |
| AC-CLOB-05 | `ClobMatchingEngineTest` | `should_fillAndCancelResidue_when_marketOrderExhaustsBook_cancelMode` | `noLiquidityMode=CANCEL` |
| AC-CLOB-06 | `ClobMatchingEngineTest` | `should_rejectMarketOrder_when_oppositeBookEmpty_rejectIfEmptyMode` | `noLiquidityMode=REJECT_IF_EMPTY` |
| AC-CLOB-07 | `ClobMatchingEngineTest` | `should_partialFillThenCancelResidue_when_marketOrderPartiallyFills` | Mid-sweep exhaustion |
| AC-CLOB-08 | `ClobMatchingEngineTest` | `should_preserveTimePosition_when_quantityDecreasedInPreserveMode` | `PRESERVE_ON_DECREASE_ONLY` + quantity decrease |
| AC-CLOB-09 | `ClobMatchingEngineTest` | `should_resetTimePosition_when_quantityIncreasedInPreserveMode` | `PRESERVE_ON_DECREASE_ONLY` + quantity increase |
| AC-CLOB-10 | `ClobMatchingEngineTest` | `should_resetTimePosition_when_priceChangedInPreserveMode` | Price change always resets |
| AC-CLOB-11 | `ClobMatchingEngineTest` | `should_alwaysResetTimePosition_when_anyChangeInResetMode` | `RESET_ON_ANY_CHANGE` |
| AC-CLOB-12 | `ClobMatchingEngineTest` | `should_cancelAggressiveOrder_when_smpCancelAggressiveAndAccountMatch` | SMP CANCEL_AGGRESSIVE |
| AC-CLOB-13 | `ClobMatchingEngineTest` | `should_cancelRestingOrder_when_smpCancelRestingAndAccountMatch` | SMP CANCEL_RESTING; sweep continues |
| AC-CLOB-14 | `ClobMatchingEngineTest` | `should_cancelBothOrders_when_smpCancelBothAndAccountMatch` | SMP CANCEL_BOTH |
| AC-CLOB-15 | `ClobMatchingEngineTest` | `should_fillWithoutSmpCheck_when_smpNone` | SMP NONE |
| AC-CLOB-16 | `ClobMatchingEngineTest` | `should_fillWithinBand_when_collarActivePriceInsideBand`, `should_cancelResidual_when_collarBreachedMidSweep` | Collar fill and breach |
| AC-CLOB-17 | `ClobMatchingEngineTest` | `should_fallBackToBestOpposite_when_lastTradePxZero_bestOppositeMode` | Cold-start collar fallback |
| AC-CLOB-18 | `ClobMatchingEngineTest` | `should_emitOneEventPerRestingOrder_when_sweepingMultipleOrders` | Event count = orders, not levels |
| AC-CLOB-19 | `ClobMatchingEngineTest` | `should_throwIllegalStateException_when_bookBecomesoCrossed` | Crossed-book guard |
| AC-CLOB-20 | `ClobMatchingEngineIntegrationTest` | `should_notCrossBook_when_fuzzRandomOrderOperations` | Property-based invariant check |
| AC-CLOB-21 | `ClobMatchingEngineBenchmark` | `benchmarkLimitOrderMultiLevelSweep` | ≥ 10,000 matched orders/s (JMH) |
| AC-CLOB-22 | `ClobMatchingEngineTest` | `should_rejectMarketOrder_when_noReferencePrice_lastTradeMode` | No reference price rejection |
| AC-CLOB-23 | `MarketConfigValidatorMatchingTest` | `should_failStartup_when_collarWidthBpsIsZero` | Startup validation |
| AC-CLOB-24 | `ClobMatchingEngineTest` | `should_accumulateCumQty_when_multipleRestingOrdersConsumed` | cumQty / leavesQty tracking |
| AC-CLOB-25 | `ClobMatchingEngineTest` | `should_rejectNewOrder_when_priceLevelCapReached` | Price-level cap rejection |
| AC-CLOB-26 | `ClobMatchingEngineTest` | `should_restoreOriginalOrder_when_cancelReplaceToFullLevel` | Cancel/replace to capped level |
| AC-CLOB-27 | `ClobMatchingEngineTest`, `ClobMatchingEngineIntegrationTest` | `should_emitReplaceBeforeFill_when_cancelReplaceMovesToMarketablePrice` | Replace event ordering |
| AC-CLOB-28 | `MarketConfigValidatorMatchingTest` | `should_warnNotFail_when_poolSizeLessThanNTimesMaxResting` | Pool sizing WARN |
| AC-CLOB-29 | `MarketConfigValidatorMatchingTest` | `should_notWarn_when_poolSizeSufficientForAllSessions` | No spurious WARN |
| AC-CLOB-30 | `ClobMatchingEngineIntegrationTest`, `OrderManagerTest` | `should_rejectOrder_when_poolExhaustedAndPolicyIsReject`, `should_rejectOrder_when_poolExhausted_rejectPolicy` | N sessions × max-resting without exhaustion |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
    inbound-queue-capacity: 128
    outbound-queue-capacity: 64
  persistence:
    enabled: false
  metrics:
    enabled: false
  matching:
    cancel-replace-priority: RESET_ON_ANY_CHANGE
    self-match-prevention: NONE
    self-match-prevention-key: ACCOUNT
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
    order-state-pool-size: 1024
    pool-exhaustion-policy: REJECT
    max-price-levels-per-instrument: 500
    stop-cascade-depth-limit: 8
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

### JUnit 5 Tag Configuration

Tests use the following tags for selective execution:

| Tag | Applied to | Purpose |
|-----|-----------|---------|
| `@Tag("unit")` | All test classes in `*Test` without Spring context | Fast feedback; run always |
| `@Tag("integration")` | `*IntegrationTest` classes | Heavier wiring; run in CI |
| `@Tag("perf")` | JMH benchmarks | Run separately; not in normal CI pass |

Example Maven invocation for unit tests only:
```bash
mvn test -Dgroups=unit
```

Example Maven invocation for integration tests:
```bash
mvn test -Dgroups="unit,integration"
```

---

## Gaps and Risks

| Gap / Risk | AC Coverage | Mitigation |
|-----------|-------------|------------|
| **Fuzz / property-based testing for crossed-book (AC-CLOB-20)** requires a deterministic random seed and a complete sequence of operations including concurrent SMP cancels and cancel/replace. A fixed JUnit-driven loop (1,000 iterations) is a reasonable first pass but cannot exhaustively cover all interleavings. | AC-CLOB-20 | Use a fixed `Random` seed in the integration test; log the failing seed on assertion failure so it is reproducible. A full property-based framework (e.g. jqwik) can replace the loop in a future iteration. |
| **Cascade stop depth limit (AC-CLOB-20 adjacent)** is difficult to test without a live `ClobMatchingEngine` + `StopList` wired together. The `StopListTest` unit test for cascade limits exercises `StopList.checkTriggers()` in isolation. The end-to-end cascade test in `ClobMatchingEngineIntegrationTest` validates the full cycle. | Indirect | Integration test `should_limitCascade_when_stopCascadeDepthLimitReached` covers the full path; unit test covers the `StopList` boundary. |
| **AC-CLOB-21 performance target (≥ 10,000 matched orders/s)** is a JMH benchmark that cannot be enforced as a pass/fail JUnit gate in standard CI without a dedicated performance environment. Benchmark numbers vary by hardware. | AC-CLOB-21 | Run JMH benchmarks on a dedicated benchmark machine or CI runner with fixed CPU affinity; capture results as a time-series metric rather than a hard CI gate. Document baseline hardware spec with the benchmark. |
| **Pool exhaustion under concurrent sessions (AC-CLOB-30)** requires knowing the exact pool size and session count from config. The integration test is parameterised with a pool sized to `N × R + 10` margin to verify the "no exhaustion" case; the "exactly at capacity" boundary is also tested. | AC-CLOB-30 | Integration test uses controlled pool size; deterministic. |
| **`HOLD` mode for market orders** (market order no-liquidity = `HOLD`) is listed as a valid config value but is not covered by any AC in the requirements document. | None | Note as a known gap; consider adding `should_holdMarketOrder_when_noLiquidityModeIsHold` to `ClobMatchingEngineTest` in a follow-up once requirements for `HOLD` mode are specified. |
| **Collar cold-start with non-empty opposite book (AC-CLOB-17 boundary)** requires the test to inject a controlled `lastTradePx=0` state and a non-empty ask side. The `ClobMatchingEngine` must expose a `setLastTradePx(0)` method (already in the interface) for test reset. | AC-CLOB-17 | `setLastTradePx(0)` called in `@BeforeEach` for collar tests; verified this method is on the `MatchingEngine` interface. |
| **`MarketConfigValidator` tests** require a lightweight Spring application context refresh to trigger `@EventListener(ContextRefreshedEvent.class)` or equivalent. Using `SpringApplication.run()` with a minimal test config is heavier than desired for unit tests. | AC-CLOB-23, AC-CLOB-28, AC-CLOB-29 | Use `@SpringBootTest(classes = {MarketConfigValidator.class, MarketProperties.class})` with `@TestPropertySource` overrides rather than a full application context. This keeps startup fast while exercising the validator in its real execution environment. |
