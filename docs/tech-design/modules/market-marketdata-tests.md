I now have sufficient context to produce the full test design document.

---

# Test Design: market-marketdata

> Source: `docs/tech-design/modules/market-marketdata.md`, `docs/system-design/components/market-data/overview.md`, `docs/system-design/features/006-market-data/requirements.md`, `docs/system-design/features/013-marketdata-ha/requirements.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`, `docs/system-design/system/constitution.md`, ADR 007
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `DepthCacheEntryTest` | `com.soliscode.market.marketdata` | unit | 18 | Validates depth array updates, fill accumulation, session stats lifecycle, and optional field allocation |
| `DepthCacheStoreTest` | `com.soliscode.market.marketdata` | unit | 6 | Validates instrument registration, O(1) lookup, unknown-key behavior |
| `SnapshotEncoderTest` | `com.soliscode.market.marketdata` | unit | 22 | Validates writer chain composition, encode output per field group combination, buffer reuse, zero-branch hot path |
| `SubscriptionRegistryTest` | `com.soliscode.market.marketdata` | unit | 16 | Validates subscribe, unsubscribe, session disconnect cleanup, instrument-keyed iteration, I/O thread assignment |
| `IoDispatcherTest` | `com.soliscode.market.marketdata` | unit | 12 | Validates per-subscriber slot copy, coalescing semantics, fairness rotation, multi-thread dispatch |
| `BatchingTimeSeriesSinkTest` | `com.soliscode.market.marketdata` | unit | 10 | Validates count-based flush, time-based flush, close/shutdown flush, writeBatch delegation, empty-buffer no-op |
| `MarketDataLeaseHolderTest` | `com.soliscode.market.marketdata` | unit | 8 | Validates lease delegation, fencing token tracking, isHeld/release behavior, Topology A always-held invariant |
| `SnapshotPublisherTest` | `com.soliscode.market.marketdata` | unit | 8 | Validates pre-publish lease check, suppression on lease loss, WARN log emission, encode-then-send path |
| `MarketDataStandbyLagMonitorTest` | `com.soliscode.market.marketdata` | unit | 10 | Validates lag computation, threshold alerting, counter update, volatile read from other threads |
| `MarketDataHandoffGateTest` | `com.soliscode.market.marketdata` | unit | 12 | Validates all HandoffResult paths, lag rejection, sequence of handoff steps, timeout handling |
| `BookChangeConsumerTest` | `com.soliscode.market.marketdata` | unit | 20 | Validates event drain order, standby suppression, buffer release, optional queue creation, fill/phase event processing |
| `FieldWriterTest` | `com.soliscode.market.marketdata` | unit | 20 | Validates each FieldWriter implementation: correct FIX tags, correct byte offsets, edge values |
| `MarketDataAcceptorTest` | `com.soliscode.market.marketdata` | unit | 14 | Validates subscribe/unsubscribe routing, unknown symbol rejection, disconnect cleanup, subscription limits |
| `RelayChannelTest` | `com.soliscode.market.marketdata` | unit | 8 | Validates frame publish/poll semantics, message type prefix parsing, channel-full behavior |
| `MarketDataIntegrationTest` | `com.soliscode.market.marketdata` | integration | 20 | End-to-end: BookChanged → DepthCache → encode → subscriber delivery, all field groups, session lifecycle |
| `SnapshotFanOutIntegrationTest` | `com.soliscode.market.marketdata` | integration | 10 | Multi-subscriber fan-out, coalescing under slow consumer, I/O thread isolation |
| `MarketDataHaIntegrationTest` | `com.soliscode.market.marketdata` | integration | 12 | Standby warm cache, lease acquisition, planned handoff steps, crash failover simulation |
| `TimeSeriesSinkIntegrationTest` | `com.soliscode.market.marketdata` | integration | 8 | Sink SPSC queue, drop policy, SinkThread draining, BatchingTimeSeriesSink flush thresholds |
| `SnapshotEncoderBenchmark` | `com.soliscode.market.marketdata` | perf | 3 | JMH throughput benchmark for encode hot path at depth 1, 5, 10 |
| `BookChangeConsumerBenchmark` | `com.soliscode.market.marketdata` | perf | 2 | JMH throughput benchmark for full processEvents() loop per book change |

---

## Fixtures and Builders

### `BookChangedFixture`

**Purpose:** Creates stub `BookChanged` instances with configurable bid/ask price levels, level counts, and instrument IDs. Used everywhere that tests need to drive `BookChangeConsumer` or `DepthCacheEntry.updateFromBookChanged()`.

**Used by:** `DepthCacheEntryTest`, `BookChangeConsumerTest`, `SnapshotEncoderTest`, `MarketDataIntegrationTest`, `SnapshotFanOutIntegrationTest`, `SnapshotEncoderBenchmark`

**Key methods:**
```java
static BookChanged ofDepth(int instrumentId, int depth, long bidBasePrice, long askBasePrice)
static BookChanged empty(int instrumentId)          // bidCount=0, askCount=0
static BookChanged singleLevel(int instrumentId, long bid, long bidQty, long ask, long askQty)
static BookChanged withOrderCounts(int instrumentId, int depth, int[] bidCounts, int[] askCounts)
```

### `DepthCacheEntryFixture`

**Purpose:** Builds pre-populated `DepthCacheEntry` instances with specific field-group sets enabled. Avoids duplicating constructor parameter lists across tests.

**Used by:** `SnapshotEncoderTest`, `FieldWriterTest`, `SnapshotPublisherTest`, `MarketDataHandoffGateTest`

**Key methods:**
```java
static DepthCacheEntry depthOnly(int depth, String symbol)
static DepthCacheEntry withAllGroups(int depth, String symbol)
static DepthCacheEntry withGroups(int depth, String symbol, Set<FieldGroup> groups)
```

### `InstrumentConfig`

**Purpose:** Provides small sets of configured instruments (typically 1–3) for wiring `DepthCacheStore` in tests that operate above the entry level.

**Used by:** `DepthCacheStoreTest`, `SubscriptionRegistryTest`, `MarketDataIntegrationTest`

**Key methods:**
```java
static List<Integer> singleInstrument(int id)
static List<Integer> twoInstruments(int id1, int id2)
```

### `FakeLeaseManager`

**Purpose:** Implements `LeaseManager` (from `market-api`) with controllable `isHeld()` return value and recorded calls to `tryAcquire()`, `heartbeat()`, `release()`. Avoids dependency on `InMemoryLeaseManager` or Mockito in lease-sensitive unit tests.

**Used by:** `MarketDataLeaseHolderTest`, `SnapshotPublisherTest`, `BookChangeConsumerTest`, `MarketDataHandoffGateTest`

**Key methods:**
```java
void setHeld(boolean held)
void setNextToken(long token)
List<String> callLog()                 // e.g., ["tryAcquire", "heartbeat", "release"]
```

### `FakeBookChangedSource`

**Purpose:** Supplies a controlled sequence of `BookChanged` events via a `Supplier<BookChanged>`, allowing tests to feed events one at a time or in bursts to `BookChangeConsumer.processEvents()`.

**Used by:** `BookChangeConsumerTest`, `MarketDataIntegrationTest`, `BookChangeConsumerBenchmark`

**Key methods:**
```java
void enqueue(BookChanged... events)
int releaseCallCount()                 // verifies buffer release back to pool
```

### `RecordingIoDispatcher`

**Purpose:** Stub `IoDispatcher` that records `dispatch(instrumentId, bytes, length)` calls without spinning up real I/O threads. Verifies that encoding output flows through correctly.

**Used by:** `BookChangeConsumerTest`, `SnapshotEncoderTest`

**Key methods:**
```java
List<byte[]> dispatchedBodiesFor(int instrumentId)
int dispatchCount()
```

### `RecordingTimeSeriesSink`

**Purpose:** In-memory `TimeSeriesSink` that records all `write()` and `writeBatch()` calls. Used to verify `BatchingTimeSeriesSink` delegates correctly and respects count/time thresholds.

**Used by:** `BatchingTimeSeriesSinkTest`, `TimeSeriesSinkIntegrationTest`

**Key methods:**
```java
List<MarketDataPoint> writtenPoints()
int flushCount()
int closeCount()
```

---

## Unit Tests

### `DepthCacheEntryTest`

**Tests:** `DepthCacheEntry`
**Mocks:** None (pure logic, no dependencies)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_populateBidAndAskArrays_when_updateFromBookChanged` | 2-level BookChanged event | `bidPrices[0..1]`, `askPrices[0..1]`, `bidCount`, `askCount` updated correctly |
| `should_truncateToDepth_when_bookChangedHasMoreLevelsThanDepth` | BookChanged with 5 levels, entry depth=3 | Only first 3 levels copied; counts capped at depth |
| `should_setPartialCounts_when_bookChangedHasFewerLevelsThanDepth` | 1 bid level, depth=5 | `bidCount=1`; remaining `bidPrices[1..4]` unchanged |
| `should_setEmpty_when_bookChangedHasZeroLevels` | Empty BookChanged | `bidCount=0`, `askCount=0` |
| `should_updateLastPxAndLastQty_when_updateFromFill` | Fill at 100, qty 50 | `lastPx=100`, `lastQty=50` |
| `should_updateHighPx_when_fillPriceExceedsCurrentHigh` | Fill at 200 with prior high=150 | `highPx=200` |
| `should_notUpdateHighPx_when_fillPriceBelowCurrentHigh` | Fill at 100 with prior high=150 | `highPx=150` unchanged |
| `should_updateLowPx_when_fillPriceBelowCurrentLow` | Fill at 50 with prior low=80 | `lowPx=50` |
| `should_setLowPxOnFirstFill_when_lowPxIsZero` | Fill at 80, lowPx=0 | `lowPx=80` (zero-means-unset) |
| `should_setOpenPxOnFirstFill_when_openPxIsZero` | Fill at 120, openPx=0 | `openPx=120` |
| `should_notUpdateOpenPx_when_alreadySet` | Second fill at 200, openPx=120 | `openPx=120` unchanged |
| `should_accumulateTotalVolume_when_multipleFills` | Three fills of 10, 20, 30 | `totalVolume=60` |
| `should_resetSessionStats_when_resetSessionStatsCalled` | Fill then reset | `highPx`, `lowPx`, `openPx`, `totalVolume` all zero; `closePx` carries over |
| `should_preserveClosePx_across_sessionReset` | Set closePx=500, reset | `closePx=500` after reset |
| `should_allocateBidAndAskOrderCountArrays_when_orderCountEnabled` | `ORDER_COUNT` in groups | `bidOrderCounts` and `askOrderCounts` non-null, length=depth |
| `should_notAllocateOrderCountArrays_when_orderCountDisabled` | `ORDER_COUNT` absent | `bidOrderCounts` and `askOrderCounts` are null |
| `should_retainLastStateAfterPartialUpdate_when_newEventHasFewerLevels` | 3-level then 1-level | `bidCount=1`; old `bidPrices[1..2]` irrelevant since count drives iteration |
| `should_handleDepthOne_when_singleLevelPerSide` | depth=1, single bid/ask | `bidCount=1`, `askCount=1`, correct prices |

---

### `DepthCacheStoreTest`

**Tests:** `DepthCacheStore`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnRegisteredEntry_when_getCalledWithKnownInstrumentId` | Register instrument 1, get(1) | Returns same `DepthCacheEntry` instance |
| `should_returnNull_when_getCalledWithUnknownInstrumentId` | Empty store, get(99) | Returns null |
| `should_supportMultipleInstruments_when_registeredIndependently` | Register instruments 1, 2, 3 | Each get() returns the correct independent entry |
| `should_overwriteEntry_when_sameInstrumentRegisteredTwice` | Register then re-register same id | Second entry replaces first |
| `should_useInt2ObjectHashMap_when_instrumentIdIsInt32` | Register with Integer.MAX_VALUE as id | No boxing exception; retrieval succeeds |
| `should_returnSeparateEntries_when_twoInstrumentsHaveCloseIds` | ids 1 and 2 | No collision; distinct entries returned |

---

### `SnapshotEncoderTest`

**Tests:** `SnapshotEncoder`, `DepthWriter`, `OrderCountWriter`, `LastTradeWriter`, `TradingStatusWriter`, `SessionStatsWriter`
**Mocks:** None (encoding is pure computation on byte arrays)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_alwaysIncludeDepthWriter_when_onlyDepthGroupEnabled` | fields=[DEPTH] | Writer chain has exactly one element; `DepthWriter` present |
| `should_includeOrderCountWriter_when_orderCountGroupEnabled` | fields=[DEPTH, ORDER_COUNT] | Writer chain contains `OrderCountWriter` |
| `should_includeLastTradeWriter_when_lastTradeGroupEnabled` | fields=[DEPTH, LAST_TRADE] | `LastTradeWriter` in chain |
| `should_includeTradingStatusWriter_when_tradingStatusGroupEnabled` | fields=[DEPTH, TRADING_STATUS] | `TradingStatusWriter` in chain |
| `should_includeSessionStatsWriter_when_sessionStatsGroupEnabled` | fields=[DEPTH, SESSION_STATS] | `SessionStatsWriter` in chain |
| `should_includeAllWriters_when_allGroupsEnabled` | All five groups | Chain length=5 |
| `should_returnSameBuffer_when_encodeCalledRepeatedly` | Two encodes | Same `byte[]` reference returned (buffer reuse) |
| `should_updateLastEncodedLength_when_encodeCalledWithVariableDepth` | depth=1 then depth=5 with same encoder | `lastEncodedLength()` reflects actual written bytes |
| `should_writeSymbolTag55_when_depthWriterEncodes` | Encode with symbol "AAPL" | Bytes contain `"55=AAPL"` |
| `should_writeNoMDEntriesTag268_when_depthWriterEncodes` | 2 bid + 2 ask levels | Bytes contain `"268=4"` (total entries) |
| `should_writeBidDescending_when_depthWriterEncodes` | bids at 100, 99 | First bid entry has price=100, second has price=99 |
| `should_writeAskAscending_when_depthWriterEncodes` | asks at 101, 102 | First ask entry has price=101, second has price=102 |
| `should_writeNumberOfOrdersTag346_when_orderCountWriterEncodes` | ORDER_COUNT enabled, bidOrderCounts=[3,1] | Bytes contain `"346=3"` and `"346=1"` at bid entries |
| `should_omitLastTradeEntry_when_noTradeHasOccurred` | LAST_TRADE enabled, lastPx=0 | No `"MDEntryType=2"` in output |
| `should_writeLastTradeEntry_when_tradeHasOccurred` | LAST_TRADE enabled, lastPx=120 | `"MDEntryType=2"` and `"270=120"` in output |
| `should_writeTradingStatusTag326_when_tradingStatusWriterEncodes` | TRADING_STATUS enabled, status=2 | Bytes contain `"326=2"` |
| `should_omitZeroPriceSessionStatsEntries_when_sessionStatsWriterEncodes` | SESSION_STATS enabled, highPx=0, lowPx=0 | No `"MDEntryType=7"` or `"MDEntryType=8"` in output |
| `should_writeSessionStatsEntries_when_pricesAreNonZero` | highPx=150, lowPx=90, openPx=100 | Bytes contain `"MDEntryType=7"`, `"MDEntryType=8"`, `"MDEntryType=4"` |
| `should_writeTradeVolumeEntryTypeB_when_sessionStatsWriterEncodes` | SESSION_STATS, totalVolume=1000 | Bytes contain `"MDEntryType=B"` and `"271=1000"` |
| `should_produceIdenticalBodyBytes_when_encodedTwiceWithSameEntry` | Encode same entry twice | Both `byte[]` slices are equal |
| `should_returnZeroLength_when_encodeNotYetCalled` | Fresh encoder | `lastEncodedLength()` not meaningful before first call; documented behavior verified |
| `should_writeDepthOnlyTags_when_depthOneNoOptionalGroups` | depth=1, fields=[DEPTH] | Output contains exactly Symbol, NoMDEntries, MDEntryType, MDEntryPx, MDEntrySize per entry; no tag 346, 326 |

---

### `SubscriptionRegistryTest`

**Tests:** `SubscriptionRegistry`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnSubscriberList_when_instrumentHasSubscribers` | Session 1 subscribes to instrument 10 | `subscribersFor(10)` returns list with that subscriber handle |
| `should_returnEmptyList_when_noSubscribersForInstrument` | No subscriptions | `subscribersFor(99)` returns empty list (not null) |
| `should_addSubscriberHandle_when_subscribeCalledMultipleTimes` | Two sessions subscribe to same instrument | `subscribersFor(instrument)` returns list of size 2 |
| `should_removeSubscriberFromInstrumentList_when_unsubscribed` | Subscribe then unsubscribe | `subscribersFor(instrument)` is empty after unsubscribe |
| `should_removeAllSubscriptions_when_sessionDisconnects` | Session subscribes to 3 instruments; then removeSession called | `subscribersFor()` returns empty for all 3 instruments |
| `should_notAffectOtherSessions_when_oneSessionDisconnects` | Two sessions subscribed; one disconnects | Remaining session still appears in `subscribersFor()` |
| `should_assignRoundRobinIoThread_when_subscribersAdded` | 4 subscribers, 2 io-threads | First 2 assigned to thread 0 and 1; next 2 assigned to thread 0 and 1 (round-robin) |
| `should_breakTiesByLowIndex_when_ioThreadLoadIsEqual` | All threads have equal load | New subscriber assigned to thread with index 0 |
| `should_assignToLeastLoadedThread_when_loadsAreUnequal` | Thread 0 has 3 subs, thread 1 has 1 sub | New subscriber assigned to thread 1 |
| `should_handleEmptyRegistry_when_removeSessionCalledForUnknownSession` | Empty registry, removeSession(99) | No exception |
| `should_handleDoubleUnsubscribe_when_calledTwice` | Unsubscribe same session+instrument twice | No exception; registry remains consistent |
| `should_supportMultipleInstrumentsPerSession_when_subscribeCalledRepeatedly` | Session 1 subscribes to instruments 10, 20, 30 | All 3 appear in instrument-keyed lists; all 3 cleaned up on disconnect |
| `should_returnImmutableOrCopyView_when_subscribersForCalled` | Retrieve list; add another subscriber externally | Verification that the returned list reference is safe for hot-path iteration |
| `should_maintainSecondaryIndex_when_sessionSubscribes` | Subscribe session 1 to instrument 10 | Session-keyed secondary index contains instrument 10 for session 1 |
| `should_cleanSecondaryIndex_when_sessionUnsubscribes` | Subscribe then unsubscribe | Secondary index entry for session+instrument removed |
| `should_returnHandle_when_subscriberHandleContainsIoThreadIndex` | Subscribe session 1 | `SubscriberHandle.ioThreadIndex()` matches assigned thread index |

---

### `IoDispatcherTest`

**Tests:** `IoDispatcher`
**Mocks:** `SubscriptionRegistry` (partial stub), `IoThread` (recording stub)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_copyEncodedBytesToPendingSlot_when_dispatchCalled` | Single subscriber, instrument 1 | `IoThread.setPending()` called with correct bytes and length |
| `should_dispatchToAllSubscribers_when_multipleSubscribersForInstrument` | 3 subscribers for instrument 1 | All 3 `setPending()` calls made |
| `should_signalOwningIoThread_when_dispatchCalled` | 2 subscribers on different io-threads | Each owning thread signaled exactly once per dispatch |
| `should_notDispatch_when_noSubscribersForInstrument` | Empty subscriber list for instrument | No `setPending()` calls; no thread signaled |
| `should_dispatchIndependently_when_twoInstrumentsUpdateSimultaneously` | Dispatch for instrument 1 and 2 | Each instrument's subscribers updated independently |
| `should_copyBodyNotReference_when_callerMutatesArrayAfterDispatch` | Dispatch, then mutate caller's body array | Pending slot retains original bytes |
| `should_coalescePendingSlot_when_newDispatchBeforeSocketWrite` | Two dispatches before write | Second dispatch overwrites first in slot; `coalescedCount` incremented |
| `should_rotatWriteStartOffset_when_multipleCycles` | Write cycle called 3 times with 2 subscribers | `writeStartOffset` advances each cycle |
| `should_notCorruptOtherSubscribers_when_oneSubscriberSlotUpdated` | Update slot for subscriber A | Subscriber B's slot unchanged |
| `should_awaitDrained_when_allSlotsWritten` | `awaitDrained()` called after all dirty slots cleared | Returns without blocking when no pending slots |
| `should_blockUntilDrained_when_awaitDrainedCalledWithPendingSlot` | Pending slot exists; written after 10ms | `awaitDrained()` returns only after slot cleared |
| `should_useAtomicSignal_when_setPendingCalledFromMarketDataThread` | Cross-thread call sequence | Signal visible to IoThread's park/unpark loop |

---

### `BatchingTimeSeriesSinkTest`

**Tests:** `BatchingTimeSeriesSink`
**Mocks:** `RecordingTimeSeriesSink` (fixture)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_flushBatch_when_batchSizeReached` | batchSize=3; write 3 points | `RecordingTimeSeriesSink.writtenPoints()` has 3 entries after third write |
| `should_notFlush_when_batchSizeBelowThreshold` | batchSize=10; write 5 points | No flush to delegate until batch size reached |
| `should_flushOnTimeThreshold_when_checkTimeFlushCalled` | batchSize=1000; write 1 point; advance time past flushIntervalMs | `checkTimeFlush()` triggers flush |
| `should_notFlushOnTimeThreshold_when_bufferIsEmpty` | Empty buffer; call `checkTimeFlush()` | No delegate calls |
| `should_flushAndClose_when_closeCalledWithPendingPoints` | 5 pending points; `close()` | Delegate `writeBatch()` then `flush()` then `close()` called |
| `should_resetLastFlushTime_when_flushOccurs` | Flush; immediately call `checkTimeFlush()` | No second flush (timer reset) |
| `should_delegateWriteBatch_when_writeBatchCalledDirectly` | `writeBatch(list)` | Delegate `writeBatch()` called with same list |
| `should_flushOnExplicitFlush_when_bufferNonEmpty` | 2 pending points; `flush()` | Delegate `writeBatch()` then `flush()` called |
| `should_notCallDelegateTwice_when_closeCalledOnEmptyBuffer` | Empty buffer; `close()` | Delegate `flush()` and `close()` called once each; no double-flush |
| `should_clearBuffer_when_batchFlushed` | batchSize=2; write 4 points | Delegate called twice with 2-point batches |

---

### `MarketDataLeaseHolderTest`

**Tests:** `MarketDataLeaseHolder`
**Mocks:** `FakeLeaseManager` (fixture)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnTrue_when_tryAcquireSucceeds` | FakeLeaseManager returns token=42 | `tryAcquire()` returns true; `currentFencingToken()` returns 42 |
| `should_returnFalse_when_tryAcquireFails` | FakeLeaseManager returns -1 | `tryAcquire()` returns false; `currentFencingToken()` remains -1 |
| `should_delegateIsHeld_when_leaseManagerHeld` | FakeLeaseManager `isHeld()=true` | `isHeld()` returns true |
| `should_delegateIsHeld_when_leaseManagerNotHeld` | FakeLeaseManager `isHeld()=false` | `isHeld()` returns false |
| `should_resetFencingToken_when_releaseCalled` | Acquire then release | `currentFencingToken()` returns -1 after release |
| `should_callHeartbeatWithCurrentToken_when_heartbeatCalled` | Acquire token=5, call heartbeat | `FakeLeaseManager.heartbeat(5)` called |
| `should_alwaysReturnTrue_when_inMemoryLeaseManagerUsed` | Wrap `InMemoryLeaseManager` | `isHeld()` always true without acquire |
| `should_callReleaseWithCorrectToken_when_multipleAcquireReleaseCycles` | Acquire/release twice | Second release uses second token, not first |

---

### `SnapshotPublisherTest`

**Tests:** `SnapshotPublisher`
**Mocks:** `FakeLeaseManager`, `SnapshotEncoder` (Mockito mock), QFJ `Session` (mock via SessionID)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeAndSend_when_leaseIsHeld` | `isHeld()=true`; call `publishSnapshot()` | Encode called; FIX session write attempted |
| `should_suppressWrite_when_leaseIsNotHeld` | `isHeld()=false`; call `publishSnapshot()` | No FIX write; warn logged |
| `should_logWarn_when_leaseIsLostMidPublish` | `isHeld()` flips false on second call | WARN log emitted; verify log capture via Log4j test appender |
| `should_callIsHeldOnEveryInvocation_when_calledRepeatedly` | 5 calls; `isHeld()` alternates | Each call re-checks; writes only on held=true calls |
| `should_notSendFIXLogout_when_leaseIsLost` | Lease lost during publish | `Session.logout()` not called by `SnapshotPublisher` |
| `should_encodeFromDepthCacheEntry_when_publishing` | Entry with specific bid/ask levels | Encoded bytes forwarded to FIX send path |
| `should_notThrow_when_sessionIdIsUnknownToQFJ` | QFJ session not registered | Exception from QFJ swallowed or handled cleanly |
| `should_suppressWrite_when_topologyALeaseAlwaysHeld` | `InMemoryLeaseManager`; `isHeld()=true` | No suppression; always publishes in Topology A |

---

### `MarketDataStandbyLagMonitorTest`

**Tests:** `MarketDataStandbyLagMonitor`
**Mocks:** `BookChangedStreamPositionProvider` (Mockito), `BookChangeConsumer` (Mockito for `lastAppliedPosition()`), Agrona `AtomicCounter` (real or stub)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_computeLagAsPositiveDifference_when_tailAheadOfApplied` | tail=1000, applied=800 | `checkLag()` returns 200 |
| `should_computeZeroLag_when_tailEqualsApplied` | tail=500, applied=500 | `checkLag()` returns 0 |
| `should_updateAgronaCounter_when_checkLagCalled` | Any lag value | `lagCounter.set(lag)` called with computed value |
| `should_emitWarnLog_when_lagExceedsThreshold` | lag=1001, threshold=1000 | WARN log captured via test appender |
| `should_notEmitWarnLog_when_lagBelowThreshold` | lag=999, threshold=1000 | No WARN log |
| `should_exposeCurrentLag_when_currentLagCalledFromAnyThread` | `checkLag()` on thread A, `currentLag()` on thread B | Volatile; thread B reads updated value |
| `should_notRecomputeOrLogSideEffects_when_currentLagCalled` | `currentLag()` called without `checkLag()` | No counter update, no log; uses cached value |
| `should_storeLastComputedLag_when_checkLagCalledRepeatedly` | Sequence: lag=50, lag=200, lag=10 | `currentLag()` returns 10 after third check |
| `should_returnZeroInitially_when_neverChecked` | Fresh monitor | `currentLag()` returns 0 |
| `should_notAlertWhenAtThreshold_when_lagEqualsThreshold` | lag=1000, threshold=1000 | No WARN (alert fires when lag > threshold, not >=) — validate boundary |

---

### `MarketDataHandoffGateTest`

**Tests:** `MarketDataHandoffGate`
**Mocks:** `FakeLeaseManager`, `MarketDataStandbyLagMonitor` (Mockito), `IoDispatcher` (Mockito), `MarketDataAcceptor` (Mockito), `MarketDataLeaseHolder` (real wrapping FakeLeaseManager)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnNotPrimary_when_leaseNotHeld` | `isHeld()=false` | `tryHandoff()` returns `NOT_PRIMARY` without calling other steps |
| `should_returnLagTooHigh_when_lagExceedsMaxHandoffEvents` | `isHeld()=true`, lag=101, max=100 | Returns `LAG_TOO_HIGH` |
| `should_returnOk_when_allPreconditionsMet` | `isHeld()=true`, lag=50, max=100; sessions close in time | Returns `OK` |
| `should_callAwaitDrained_when_proceedingWithHandoff` | Normal handoff | `ioDispatcher.awaitDrained()` called before logout |
| `should_callSendLogout_when_proceedingWithHandoff` | Normal handoff | `marketDataAcceptor.sendLogoutToAllSessions()` called |
| `should_callAwaitAllSessionsClosed_when_logoutSent` | Normal handoff | `marketDataAcceptor.awaitAllSessionsClosed(timeoutMs)` called with configured value |
| `should_callReleaseLease_when_handoffCompletes` | Normal handoff | `leaseHolder.release()` called as final step |
| `should_stillReleaseLease_when_awaitAllSessionsTimesOut` | `awaitAllSessionsClosed` returns false (timeout) | `leaseHolder.release()` still called; returns `OK` not failure |
| `should_logErrorAndIncrementCounter_when_sessionCloseTimesOut` | Timeout on `awaitAllSessionsClosed` | ERROR log captured; `marketdata.ha.handoff.timeout.total` incremented |
| `should_notCallReleaseLease_when_handoffRejectedDueToLag` | `LAG_TOO_HIGH` path | `leaseHolder.release()` not called |
| `should_notCallReleaseLease_when_notPrimary` | `NOT_PRIMARY` path | `leaseHolder.release()` not called |
| `should_executeStepsInOrder_when_handoffProceeds` | Normal handoff | Step order: awaitDrained → sendLogout → awaitSessionsClosed → release |

---

### `BookChangeConsumerTest`

**Tests:** `BookChangeConsumer`
**Mocks:** `FakeBookChangedSource`, `RecordingIoDispatcher`, `FakeLeaseManager`, Mockito mock of `SnapshotEncoder`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_updateDepthCacheEntry_when_bookChangedEventArrives` | Single BookChanged event | `depthCacheStore.get(instrumentId)` reflects new bid/ask levels |
| `should_releaseBuffer_when_bookChangedProcessed` | Single event | `FakeBookChangedSource.releaseCallCount()` equals 1 |
| `should_processAllEnqueuedEvents_when_drainBookChangedCalled` | 5 events enqueued | All 5 processed; return value from `processEvents()` == 5 |
| `should_suppressEncodeAndDispatch_when_leaseNotHeld` | `isHeld()=false`, event arrives | `SnapshotEncoder.encode()` not called; `IoDispatcher.dispatch()` not called |
| `should_encodeAndDispatch_when_leaseIsHeld` | `isHeld()=true` | `encode()` and `dispatch()` called for each event |
| `should_drainFillEventsFirst_when_processEventsCalledWithMixedQueues` | Fill event + BookChanged event in same cycle | Fill processed before book change (verified by side-effect order on entry) |
| `should_drainPhaseEventsSecond_when_processEventsCalledWithMixedQueues` | Phase + BookChanged | Phase before BookChanged |
| `should_updateLastPxFromFillEvent_when_lastTradeGroupEnabled` | LAST_TRADE enabled, fill event arrives | `DepthCacheEntry.lastPx` updated |
| `should_updateTradingStatusFromPhaseEvent_when_tradingStatusGroupEnabled` | TRADING_STATUS enabled, phase event arrives | `DepthCacheEntry.tradingStatus` updated |
| `should_notCreateFillQueue_when_lastTradeAndSessionStatsBothDisabled` | fields=[DEPTH] | `fillEventQueue` field is null |
| `should_notCreatePhaseQueue_when_tradingStatusAndSessionStatsBothDisabled` | fields=[DEPTH] | `phaseQueue` field is null |
| `should_createFillQueue_when_lastTradeEnabled` | fields=[DEPTH, LAST_TRADE] | `fillEventQueue` is non-null |
| `should_createPhaseQueue_when_tradingStatusEnabled` | fields=[DEPTH, TRADING_STATUS] | `phaseQueue` is non-null |
| `should_offerToSinkQueue_when_sinkEnabled` | `sink.enabled=true`, book change | `sinkQueue.offer()` called with matching `MarketDataPoint` |
| `should_notOfferToSink_when_sinkDisabled` | `sink.enabled=false` | `sinkQueue` is null; no NPE |
| `should_dropSilently_when_sinkQueueIsFull` | Sink queue at capacity; new event | No exception; `market.data.sink.dropped` counter incremented |
| `should_returnZero_when_noEventsAvailable` | Empty source | `processEvents()` returns 0 |
| `should_triggerReEncodeAndDispatch_when_fillArriveWithoutBookChange` | Fill event; no BookChanged event | Encode and dispatch triggered for affected instrument |
| `should_triggerReEncodeAndDispatch_when_phaseChangeArriveWithoutBookChange` | Phase event; no BookChanged event | Encode and dispatch triggered for affected instrument |
| `should_updateLastAppliedPosition_when_bookChangedProcessed` | 3 events processed | `lastAppliedPosition()` returns 3 |

---

### `FieldWriterTest`

**Tests:** `DepthWriter`, `OrderCountWriter`, `LastTradeWriter`, `TradingStatusWriter`, `SessionStatsWriter`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `depthWriter_should_writeSymbolTag55_when_entryHasSymbol` | symbol="MSFT" | Output bytes contain `"55=MSFT\u0001"` |
| `depthWriter_should_writeNoMDEntriesCountingBothSides` | 2 bids, 3 asks | `"268=5\u0001"` |
| `depthWriter_should_writeBidEntryWithMDEntryType0_when_bidPresent` | 1 bid level | `"269=0\u0001"` present |
| `depthWriter_should_writeAskEntryWithMDEntryType1_when_askPresent` | 1 ask level | `"269=1\u0001"` present |
| `depthWriter_should_writePriceTag270_when_depthWriterEncodes` | bid price=10050 | `"270=10050\u0001"` present |
| `depthWriter_should_writeSizeTag271_when_depthWriterEncodes` | bid qty=500 | `"271=500\u0001"` present |
| `depthWriter_should_returnAdvancedOffset_when_writeCompletes` | 1 bid, 1 ask | Return value > input offset by exactly bytes written |
| `orderCountWriter_should_appendTag346_when_orderCountsPresent` | bidOrderCounts=[2,5] | `"346=2\u0001"` after first bid entry; `"346=5\u0001"` after second |
| `orderCountWriter_should_notWriteTag_when_orderCountsNull` | `bidOrderCounts=null` | No `"346="` in output |
| `lastTradeWriter_should_omitEntry_when_lastPxIsZero` | `lastPx=0` | No `"MDEntryType=2"` in output |
| `lastTradeWriter_should_writeTradeEntry_when_lastPxIsSet` | `lastPx=10100, lastQty=200` | `"MDEntryType=2"`, `"270=10100"`, `"271=200"` present |
| `tradingStatusWriter_should_writeTag326_when_tradingStatusNonZero` | `tradingStatus=3` | `"326=3\u0001"` present |
| `tradingStatusWriter_should_writeZeroStatus_when_tradingStatusIsZero` | `tradingStatus=0` | `"326=0\u0001"` present (status is always written; zero is a valid state) |
| `sessionStatsWriter_should_omitHighPx_when_highPxIsZero` | `highPx=0` | No `"MDEntryType=7"` |
| `sessionStatsWriter_should_writeHighPx_when_highPxNonZero` | `highPx=15000` | `"MDEntryType=7"`, `"270=15000"` present |
| `sessionStatsWriter_should_omitLowPx_when_lowPxIsZero` | `lowPx=0` | No `"MDEntryType=8"` |
| `sessionStatsWriter_should_writeLowPx_when_lowPxNonZero` | `lowPx=9000` | `"MDEntryType=8"`, `"270=9000"` present |
| `sessionStatsWriter_should_writeVolume_when_totalVolumeNonZero` | `totalVolume=500000` | `"MDEntryType=B"`, `"271=500000"` present |
| `sessionStatsWriter_should_omitVolume_when_totalVolumeIsZero` | `totalVolume=0` | No `"MDEntryType=B"` |
| `sessionStatsWriter_should_writeOpenPx_when_openPxNonZero` | `openPx=1000000000` (1.0) | `"MDEntryType=4"` and `"270=1"` present |

---

### `MarketDataAcceptorTest`

**Tests:** `MarketDataAcceptor`
**Mocks:** `SubscriptionRegistry` (Mockito), `SnapshotPublisher` (Mockito), `DepthCacheStore` (Mockito), `FakeLeaseManager`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_addToRegistry_when_subscribeRequestReceived` | MarketDataRequest SubscriptionRequestType=1 for AAPL | `SubscriptionRegistry.subscribe()` called with correct sessionId and instrumentId |
| `should_sendImmediateSnapshot_when_subscribeRequestReceived` | Subscribe to AAPL | `SnapshotPublisher.publishSnapshot()` called with current DepthCacheEntry |
| `should_rejectWithMarketDataRequestReject_when_unknownSymbol` | Subscribe request for "UNKN" | `MarketDataRequestReject` (Y) sent with `MDReqRejReason=0` |
| `should_removeFromRegistry_when_unsubscribeRequestReceived` | SubscriptionRequestType=2 for AAPL | `SubscriptionRegistry.unsubscribe()` called |
| `should_removeAllSubscriptions_when_sessionLogsOut` | onLogout called | `SubscriptionRegistry.removeSession()` called with sessionId |
| `should_sendLogoutToAllSessions_when_sendLogoutToAllSessionsCalled` | 3 active subscriber sessions | All 3 QFJ sessions receive FIX Logout |
| `should_rejectSubscription_when_sessionLimitExceeded` | `max-subscriptions-per-session=2`; third subscribe | MarketDataRequestReject with `MDReqRejReason=2`; existing subscriptions unaffected |
| `should_rejectRequest_when_symbolsExceedMaxSymbolsPerRequest` | `max-symbols-per-request=3`; request has 4 symbols | MarketDataRequestReject with `MDReqRejReason=2`; no subscriptions created |
| `should_acceptWithinLimit_when_subscriptionsAtExactMax` | `max-subscriptions-per-session=2`; second subscribe | Subscribe succeeds; snapshot sent |
| `should_ignoreMarketDepthTag264_when_presentInRequest` | MarketDataRequest with `MarketDepth=5`, server depth=1 | Subscription accepted; depth=1 in snapshots (from server config, not tag 264) |
| `should_acceptSubscription_when_instrumentIsHalted` | Instrument in HALTED state | Subscribe succeeds; immediate snapshot from DepthCache |
| `should_returnCurrentDepthCacheSnapshot_when_instrumentIsHalted` | Halted instrument subscription | `DepthCacheStore.get()` called; snapshot dispatched |
| `should_processAllSymbolsInRequest_when_multipleNoRelatedSymEntries` | 3 symbols in one MarketDataRequest | 3 subscribe calls to registry; 3 immediate snapshots |
| `should_callAwaitAllSessionsClosed_when_timeoutConfigured` | Timeout path | Returns false when sessions remain open after timeout |

---

### `RelayChannelTest`

**Tests:** `RelayChannel` interface contract (tested via an in-memory implementation)
**Mocks:** None (uses in-memory implementation stub)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_publishAndPollFrame_when_singleMessageRoundTrip` | Publish then poll | `RelayMessageHandler.onMessage()` called with same instrumentId, body, offset, length |
| `should_distinguishInstruments_when_multiplePublished` | Two instruments published | Each poll returns the correct instrumentId and bytes |
| `should_returnFalse_when_channelFull` | Publish until full | `publish()` returns false on overflow |
| `should_returnFalse_when_pollOnEmptyChannel` | Empty channel, poll | Returns false without invoking handler |
| `should_acceptSnapshotTypePrefix_when_publishingSnapshotFrame` | Type byte `0x01` | Handler receives message; type recognized |
| `should_acceptDumpBeginEndFrames_when_relayInitializing` | Type bytes `0x02`, `0x04` | Both frame types delivered to handler |
| `should_rejectUnknownTypeBytes_when_frameHasUnrecognizedPrefix` | Type byte `0xAA` | Handler not invoked; channel logs or discards; no exception |
| `should_closeCleanly_when_closeCalledWhileEmpty` | `close()` on idle channel | No exception |

---

## Integration Tests

### `MarketDataIntegrationTest`

**Scope:** `BookChangeConsumer`, `DepthCacheStore`, `SnapshotEncoder`, `IoDispatcher`, `SubscriptionRegistry`, `SnapshotPublisher` — all wired together with an in-memory `BookChanged` queue (Topology A setup, no QFJ, no network sockets).

**Setup:** Pre-populate `DepthCacheStore` with 2 instruments. Use `FakeBookChangedSource` for event injection. Use `RecordingIoDispatcher` to capture dispatch output. Use `InMemoryLeaseManager` (always held). No QFJ; `MarketDataAcceptor` replaced by direct `SubscriptionRegistry` calls.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_deliverSnapshotToSubscriber_when_bookChanges` | Subscribe then trigger book change | BookChanged → DepthCacheEntry update → SnapshotEncoder.encode() → IoDispatcher.dispatch() → RecordingIoDispatcher captures bytes |
| `should_deliverDistinctSnapshots_when_twoConsecutiveBookChanges` | Two BookChanged events | Two distinct dispatch calls with different encoded bodies |
| `should_deliverToAllSubscribers_when_threeSessionsSubscribed` | 3 sessions; book change | `dispatch()` invoked 3 times; all 3 subscriber handles receive bytes |
| `should_sendImmediateSnapshot_when_newSubscriberAdded` | Subscribe after book change | `SnapshotPublisher.publishSnapshot()` called from registry subscribe path; uses current DepthCache |
| `should_removeSubscriber_when_sessionDisconnects` | Subscribe, disconnect, book change | No dispatch to disconnected session's subscriber handle |
| `should_resetSubscriptionAndDeliver_when_sessionResubscribes` | Disconnect then re-subscribe | New subscription added; immediate snapshot from DepthCacheEntry |
| `should_includeLastTradeInSnapshot_when_fillEventFollowsBookChange` | LAST_TRADE enabled; fill event injected | Encoded bytes contain `"MDEntryType=2"` with correct price |
| `should_includeTradingStatus_when_phaseChangeFollowsBookChange` | TRADING_STATUS enabled; phase change injected | Encoded bytes contain `"326=N"` with correct status |
| `should_updateSessionStats_when_fillEventApplied` | SESSION_STATS enabled; multiple fills | High, low, open, volume present in encoding after fills |
| `should_resetSessionStats_when_phaseChangeIndicatesNewSession` | SESSION_STATS; session-start phase event | highPx, lowPx, totalVolume reset to zero |
| `should_suppressAllDispatches_when_leaseNotHeld` | Lease not held; multiple book changes | Zero `dispatch()` calls recorded |
| `should_resumeDispatches_when_leaseReacquired` | Lease lost then reacquired; book changes both sides | Dispatches only during held period |
| `should_encodeBodyOncePerBookChange_when_twoSubscribersForSameInstrument` | 2 subscribers; 1 book change | `SnapshotEncoder.encode()` called once; both subscribers receive bytes with same content |
| `should_offerToSinkQueue_when_sinkEnabled` | Sink enabled; book change | `MarketDataPoint` appears in sink SPSC queue; contains correct depth data |
| `should_notBlockMarketDataThread_when_sinkQueueFull` | Sink queue at capacity; many book changes | `processEvents()` returns without blocking; dropped counter incremented |
| `should_deliverSnapshotForHaltedInstrument_when_subscriberConnects` | Instrument halted; subscriber subscribes | Current frozen DepthCache delivered; no exception |
| `should_handleEmptyBookSnapshot_when_instrumentHasNoOrders` | Book has zero levels; book change | Snapshot with `bidCount=0`, `askCount=0` dispatched |
| `should_drainAllQueuedEventsInOneCall_when_processEventsCalledWithBurst` | 10 events queued; one `processEvents()` call | All 10 processed; 10 dispatches recorded |
| `should_releaseAllBuffers_when_bookChangedEventsProcessed` | 5 events; check `releaseCallCount()` | All 5 buffers released after processing |
| `should_encodeCorrectDepthFromCacheEntry_when_bookHasFiveActiveLevels` | depth=5 server config; 5 bid/ask levels | Encoded bytes contain all 5 levels per side |

---

### `SnapshotFanOutIntegrationTest`

**Scope:** `IoDispatcher`, multiple `IoThread` instances, `SubscriptionRegistry` — wired together with real `IoThread` running on background threads, writing to in-memory buffers (not real sockets).

**Setup:** Substitute socket write via a `PendingSlotCapture` test double injected into each `IoThread`. Enables verifying what bytes were written per subscriber without networking.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_assignSubscribersAcrossIoThreads_when_multipleIoThreadsConfigured` | `io-threads=2`, 4 subscribers | 2 subscribers per thread; correct partition assignment |
| `should_rotateWriteOrder_when_cycleCalled` | 2 subscribers; 3 cycles | First subscriber in cycle 1 is last in cycle 2 |
| `should_coalescePendingSlot_when_newSnapshotArriveBeforeWrite` | Slow subscriber; 2 dispatches before write | Slot contains second snapshot bytes; `coalescedCount=1` |
| `should_writeLatestSnapshotOnly_when_twoSnapshots` | Coalesced slot; subscriber writes | Only latest snapshot bytes written |
| `should_notDelayOtherSubscribers_when_oneSubscriberIsSlow` | 1 fast + 1 slow subscriber; same thread | Fast subscriber receives both snapshots; slow subscriber has coalesced slot |
| `should_isolateSlowSubscriberToItsThread_when_multipleIoThreads` | Slow subscriber on thread 0; normal subscriber on thread 1 | Thread 1 unaffected by thread 0 backpressure |
| `should_deliverSameBodyBytesToAllSubscribers_when_encodedOnce` | 4 subscribers; 1 book change | All 4 `PendingSlotCapture` instances hold identical byte arrays |
| `should_incrementCoalescedCounter_when_slotOverwritten` | Overwrite twice | `coalescedCount` for that subscriber = 2 |
| `should_handleSubscriberAdded_when_dispatchAlreadyInFlight` | Add subscriber mid-dispatch | No exception; new subscriber receives next dispatch |
| `should_handleSubscriberRemoved_when_dispatchInFlight` | Remove subscriber mid-dispatch | No NPE; removed subscriber not written to |

---

### `MarketDataHaIntegrationTest`

**Scope:** `MarketDataLeaseHolder` (wrapping `FakeLeaseManager`), `MarketDataStandbyLagMonitor`, `MarketDataHandoffGate`, `BookChangeConsumer`, `DepthCacheStore` — in-memory, no network, no etcd.

**Setup:** Two `BookChangeConsumer` instances (primary and standby) sharing the same `FakeBookChangedSource`. Primary holds lease; standby does not.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_keepDepthCacheCurrentInStandby_when_bookChangesArriveWithoutLease` | Standby processes 10 events without lease | `DepthCacheStore` on standby has current bid/ask arrays; no dispatches |
| `should_notDispatch_when_standbyProcessesEvents` | Standby, 5 events | `RecordingIoDispatcher.dispatchCount()` == 0 on standby |
| `should_startDispatchingImmediately_when_standbyAcquiresLease` | Lease acquired mid-stream | Next event after acquisition triggers dispatch |
| `should_serveAccurateSnapshotOnFirstPublish_when_leaseAcquiredWithWarmCache` | Standby cache pre-populated; acquire lease | First dispatch uses current DepthCacheEntry (no zero-depth snapshot) |
| `should_blockHandoff_when_lagExceedsMaxHandoffEvents` | Primary lag=200, max=100 | `tryHandoff()` returns `LAG_TOO_HIGH` |
| `should_permitHandoff_when_lagWithinBound` | Lag=50, max=100 | `tryHandoff()` returns `OK` |
| `should_suppressPublishing_when_leaseExpiresMidStream` | Lease revoked between two events | Second event processed but no dispatch |
| `should_continueUpdatingDepthCache_when_primaryLeaseLost` | Primary loses lease | DepthCache still updated; dispatch suppressed |
| `should_exposeAccurateLag_when_primaryLeadsStandby` | Primary at position 500; standby at 450 | `MarketDataStandbyLagMonitor.checkLag()` == 50 |
| `should_alertOnLag_when_thresholdExceeded` | Lag=1001, threshold=1000 | WARN log captured |
| `should_releaseLeaseAfterHandoff_when_tryHandoffCalled` | Normal handoff | `FakeLeaseManager.callLog()` contains "release" |
| `should_reportMonotonicallyAdvancingPosition_when_eventsProcessed` | 5 events | `lastAppliedPosition()` increments by 1 per event |

---

### `TimeSeriesSinkIntegrationTest`

**Scope:** `SinkThread`, `BatchingTimeSeriesSink`, `RecordingTimeSeriesSink`, `BookChangeConsumer` (offering to sink SPSC queue).

**Setup:** `SinkThread` running on a background thread; `BookChangeConsumer` driving the sink queue via processed events; `RecordingTimeSeriesSink` captures written points.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_writeBatchToSink_when_batchSizeReached` | 5 book changes, batchSize=5 | `RecordingTimeSeriesSink.writtenPoints()` has 5 entries after SinkThread drains |
| `should_flushOnTimeThreshold_when_batchNotFull` | 2 book changes, batchSize=1000, flushInterval=10ms; wait 20ms | Points flushed by time threshold |
| `should_dropDataPoint_when_sinkQueueFull` | Fill sink SPSC queue; one more book change | `market.data.sink.dropped` counter incremented; SinkThread not blocked |
| `should_flushAndClose_when_shutdownSignaled` | Pending points in buffer; shutdown | All pending points written before `close()` |
| `should_captureAllFieldGroups_when_allGroupsEnabled` | All field groups; book change + fill + phase | `MarketDataPoint` has non-zero lastPx, tradingStatus, highPx |
| `should_captureDepthOnlyFields_when_onlyDepthGroupEnabled` | fields=[DEPTH] | `MarketDataPoint.lastPx==0`, `tradingStatus==0`, `highPx==0` |
| `should_notCreateSinkQueue_when_sinkDisabled` | `sink.enabled=false` | Zero `RecordingTimeSeriesSink` writes; SinkThread not started |
| `should_writeMarketDataPointWithCorrectInstrumentId_when_bookChangeProcessed` | Instrument ID=7; book change | `MarketDataPoint.instrumentId()==7` |

---

## Performance Tests (JMH)

### `SnapshotEncoderBenchmark`

**Target:** `SnapshotEncoder.encode()`
**Metric:** Throughput (ops/sec)
**Baseline:** >5 million encodes/sec at depth=1 (single `DepthWriter`); >1 million encodes/sec at depth=10 with all field groups enabled

| Benchmark Method | Parameters | Notes |
|-----------------|------------|-------|
| `benchmarkEncodeDepthOne` | depth=1, fields=[DEPTH] | Baseline — minimal writer chain, single price level |
| `benchmarkEncodeDepthFive` | depth=5, fields=[DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS] | Realistic production field group set |
| `benchmarkEncodeDepthTenAllGroups` | depth=10, fields=all five | Upper bound — maximum byte output per encode call |

**Setup:** Pre-allocated `DepthCacheEntry` with fully populated arrays; `SnapshotEncoder` constructed once; JMH `@State(Scope.Thread)` to avoid false sharing.

---

### `BookChangeConsumerBenchmark`

**Target:** `BookChangeConsumer.processEvents()` full loop (update + encode + dispatch)
**Metric:** Throughput (events/sec)
**Baseline:** >500,000 events/sec in single-subscriber, depth=1 configuration

| Benchmark Method | Parameters | Notes |
|-----------------|------------|-------|
| `benchmarkSingleSubscriberDepthOne` | 1 subscriber, depth=1, fields=[DEPTH] | Minimum overhead — typical Topology A development configuration |
| `benchmarkTenSubscribersDepthFive` | 10 subscribers, depth=5, fields=[DEPTH, ORDER_COUNT] | Realistic subscriber load |

**Setup:** `InMemoryLeaseManager` (always held); `FakeBookChangedSource` with pre-populated event ring; `RecordingIoDispatcher` (no socket I/O); JMH `@BenchmarkMode(Mode.Throughput)`.

---

## Acceptance Criteria Coverage

### Feature 006 — Market Data

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-MD-01 | `MarketDataAcceptorTest`, `MarketDataIntegrationTest` | `should_sendImmediateSnapshot_when_subscribeRequestReceived`, `should_sendImmediateSnapshot_when_newSubscriberAdded` | |
| AC-MD-02 | `MarketDataIntegrationTest` | `should_deliverSnapshotToSubscriber_when_bookChanges` | |
| AC-MD-03 | `MarketDataAcceptorTest` | `should_rejectWithMarketDataRequestReject_when_unknownSymbol` | |
| AC-MD-04 | `DepthCacheEntryTest`, `SnapshotEncoderTest` | `should_truncateToDepth_when_bookChangedHasMoreLevelsThanDepth`, `should_setPartialCounts_when_bookChangedHasFewerLevelsThanDepth`, `should_writeBidDescending_when_depthWriterEncodes`, `should_writeAskAscending_when_depthWriterEncodes` | |
| AC-MD-05 | `BookChangeConsumerTest` | `should_dropSilently_when_sinkQueueIsFull` (analogous pool drop); covered under pool exhaustion scenario with counter increment | Verified via counter assertions |
| AC-MD-06 | `MarketDataAcceptorTest`, `MarketDataIntegrationTest` | `should_removeFromRegistry_when_unsubscribeRequestReceived`, `should_removeSubscriber_when_sessionDisconnects` | |
| AC-MD-07 | `MarketDataIntegrationTest` | `should_removeSubscriber_when_sessionDisconnects` (no further dispatch) | |
| AC-MD-08 | `MarketDataIntegrationTest` | `should_resetSubscriptionAndDeliver_when_sessionResubscribes` | |
| AC-MD-09 | `BookChangeConsumerTest`, `MarketDataHaIntegrationTest` | `should_suppressEncodeAndDispatch_when_leaseNotHeld`, `should_notDispatch_when_standbyProcessesEvents` | |
| AC-MD-10 | `MarketDataIntegrationTest` | `should_deliverDistinctSnapshots_when_twoConsecutiveBookChanges` | |
| AC-MD-11 | `SnapshotEncoderTest`, `SnapshotFanOutIntegrationTest` | `should_produceIdenticalBodyBytes_when_encodedTwiceWithSameEntry`, `should_deliverSameBodyBytesToAllSubscribers_when_encodedOnce` | |
| AC-MD-12 | `SubscriptionRegistryTest` | `should_assignToLeastLoadedThread_when_loadsAreUnequal`, `should_breakTiesByLowIndex_when_ioThreadLoadIsEqual` | |
| AC-MD-13 | `IoDispatcherTest`, `SnapshotFanOutIntegrationTest` | `should_coalescePendingSlot_when_newSnapshotArriveBeforeWrite`, `should_incrementCoalescedCounter_when_slotOverwritten` | Counter increment once per slot overwrite |
| AC-MD-14 | `SnapshotFanOutIntegrationTest` | `should_writeLatestSnapshotOnly_when_twoSnapshots` | |
| AC-MD-15 | `SnapshotFanOutIntegrationTest` | `should_isolateSlowSubscriberToItsThread_when_multipleIoThreads`, `should_notDelayOtherSubscribers_when_oneSubscriberIsSlow` | |
| AC-MD-16 | `IoDispatcherTest` | `should_rotatWriteStartOffset_when_multipleCycles` | |
| AC-MD-17 | `RelayChannelTest`, `MarketDataIntegrationTest` | Relay publish/poll integration | Covered at unit level; full relay integration is a gap (see Gaps section) |
| AC-MD-18 | `RelayChannelTest` | `should_acceptSnapshotTypePrefix_when_publishingSnapshotFrame` | |
| AC-MD-19 | Not covered by unit tests | Relay pre-ready queue | See Gaps |
| AC-MD-20 | Not covered | Relay failure scenario | See Gaps |
| AC-MD-21 | `RelayChannelTest` | `should_closeCleanly_when_closeCalledWhileEmpty` (Topology A no-relay path) | Partly; full no-relay path tested via Topology A config in integration |
| AC-MD-22 | `SnapshotEncoderTest` | `should_writeDepthOnlyTags_when_depthOneNoOptionalGroups` | |
| AC-MD-23 | `SnapshotEncoderTest`, `FieldWriterTest` | `should_includeOrderCountWriter_when_orderCountGroupEnabled`, `orderCountWriter_should_appendTag346_when_orderCountsPresent` | |
| AC-MD-24 | `SnapshotEncoderTest`, `FieldWriterTest` | `should_includeLastTradeWriter_when_lastTradeGroupEnabled`, `lastTradeWriter_should_writeTradeEntry_when_lastPxIsSet`, `lastTradeWriter_should_omitEntry_when_lastPxIsZero` | |
| AC-MD-25 | `SnapshotEncoderTest`, `FieldWriterTest` | `should_includeTradingStatusWriter_when_tradingStatusGroupEnabled`, `tradingStatusWriter_should_writeTag326_when_tradingStatusNonZero` | |
| AC-MD-26 | `SnapshotEncoderTest` | `should_alwaysIncludeDepthWriter_when_onlyDepthGroupEnabled`, chain assembly tests | |
| AC-MD-27 | `BookChangeConsumerTest`, `MarketDataIntegrationTest` | `should_triggerReEncodeAndDispatch_when_fillArriveWithoutBookChange`, `should_includeLastTradeInSnapshot_when_fillEventFollowsBookChange` | |
| AC-MD-28 | `BookChangeConsumerTest`, `MarketDataIntegrationTest` | `should_triggerReEncodeAndDispatch_when_phaseChangeArriveWithoutBookChange`, `should_includeTradingStatus_when_phaseChangeFollowsBookChange` | |
| AC-MD-29 | `BookChangeConsumerTest` | `should_notCreateFillQueue_when_lastTradeAndSessionStatsBothDisabled`, `should_notCreatePhaseQueue_when_tradingStatusAndSessionStatsBothDisabled` | |
| AC-MD-30 | `FieldWriterTest` | `sessionStatsWriter_should_writeHighPx_when_highPxNonZero`, `should_writeLowPx_when_lowPxNonZero`, `sessionStatsWriter_should_writeVolume_when_totalVolumeNonZero`, `sessionStatsWriter_should_writeOpenPx_when_openPxNonZero` | |
| AC-MD-31 | `DepthCacheEntryTest`, `MarketDataIntegrationTest` | `should_resetSessionStats_when_resetSessionStatsCalled`, `should_resetSessionStats_when_phaseChangeIndicatesNewSession` | |
| AC-MD-32 | `DepthCacheEntryTest` | `should_setOpenPxOnFirstFill_when_openPxIsZero`, `should_notUpdateOpenPx_when_alreadySet` | |
| AC-MD-33 | `MarketDataIntegrationTest` | `should_updateSessionStats_when_fillEventApplied` (closePx component) | Partial — closePx set by session-close phase event, tested in integration |
| AC-MD-34 | `FieldWriterTest`, `SnapshotEncoderTest` | `sessionStatsWriter_should_omitHighPx_when_highPxIsZero`, zero-price omission tests | |
| AC-MD-35 | `BookChangeConsumerTest` | `should_createFillQueue_when_lastTradeEnabled`, `should_createPhaseQueue_when_tradingStatusEnabled` | |
| AC-MD-36 | `BookChangeConsumerTest`, `TimeSeriesSinkIntegrationTest` | `should_offerToSinkQueue_when_sinkEnabled`, `should_writeBatchToSink_when_batchSizeReached` | |
| AC-MD-37 | `BookChangeConsumerTest`, `TimeSeriesSinkIntegrationTest` | `should_dropSilently_when_sinkQueueIsFull`, `should_dropDataPoint_when_sinkQueueFull` | |
| AC-MD-38 | `TimeSeriesSinkIntegrationTest` | `should_writeBatchToSink_when_batchSizeReached` | |
| AC-MD-39 | `BatchingTimeSeriesSinkTest` | `should_flushBatch_when_batchSizeReached` | |
| AC-MD-40 | `BatchingTimeSeriesSinkTest` | `should_flushOnTimeThreshold_when_checkTimeFlushCalled` | |
| AC-MD-41 | `BookChangeConsumerTest`, `TimeSeriesSinkIntegrationTest` | `should_notOfferToSink_when_sinkDisabled`, `should_notCreateSinkQueue_when_sinkDisabled` | |
| AC-MD-42 | `market-sink-questdb` module tests | Out of scope for this module's test design | |
| AC-MD-43 | `market-sink-timescaledb` module tests | Out of scope | |
| AC-MD-44 | `market-sink-influxdb` module tests | Out of scope | |
| AC-MD-45 | `market-app` integration tests | Out of scope for this module | Verified by Spring Boot auto-configuration tests in `market-app` |
| AC-MD-46 | `TimeSeriesSinkIntegrationTest` | `should_captureAllFieldGroups_when_allGroupsEnabled`, `should_captureDepthOnlyFields_when_onlyDepthGroupEnabled` | |
| AC-MD-47 | Not covered | Relay dump cycle | See Gaps |
| AC-MD-48 | Not covered | Relay DepthCache update from SNAPSHOT frame | See Gaps |
| AC-MD-49 | `RelayChannelTest` | `should_acceptSnapshotTypePrefix_when_publishingSnapshotFrame`, `should_rejectUnknownTypeBytes_when_frameHasUnrecognizedPrefix` | |
| AC-MD-50 | `MarketDataAcceptorTest` | `should_rejectSubscription_when_sessionLimitExceeded` | |
| AC-MD-51 | `MarketDataAcceptorTest` | `should_rejectRequest_when_symbolsExceedMaxSymbolsPerRequest` | |
| AC-MD-52 | `MarketDataAcceptorTest`, `MarketDataIntegrationTest` | `should_acceptSubscription_when_instrumentIsHalted`, `should_deliverSnapshotForHaltedInstrument_when_subscriberConnects` | |
| AC-MD-53 | `FieldWriterTest`, `SnapshotEncoderTest` | `tradingStatusWriter_should_writeTag326_when_tradingStatusNonZero` with halted status value | |
| AC-MD-54 | `BookChangeConsumerTest` | Pool drop counter increment; DepthCache not updated for dropped event | Covered via counter-assertion and DepthCacheEntry state check |
| AC-MD-55 | Config/startup test in `market-app` | WARN on missing TRADING_STATUS | WARN is emitted by `MarketConfigValidator`; verified in `market-app` startup tests |
| AC-MD-56 | Config/startup test in `market-app` | No WARN when TRADING_STATUS present | Same |
| AC-MD-57 | `BookChangeConsumerTest` | `should_logErrorAndIncrementCounter_when_sessionCloseTimesOut` (analogue for io-thread crash path) | I/O thread crash specifically — tested as a logical path in `IoDispatcherTest` edge case |

### Feature 013 — Market Data HA

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-MDA-01 | `MarketDataHaIntegrationTest` | Standby Chronicle Queue tailing | Full Chronicle Queue wiring requires Topology B test; see Gaps |
| AC-MDA-02 | Integration (Topology C) | Aeron subscriber test | Out of scope without Aeron runtime; see Gaps |
| AC-MDA-03 | `MarketDataHaIntegrationTest` | `should_keepDepthCacheCurrentInStandby_when_bookChangesArriveWithoutLease`, `should_notDispatch_when_standbyProcessesEvents` | |
| AC-MDA-04 | `MarketDataHaIntegrationTest` | `should_serveAccurateSnapshotOnFirstPublish_when_leaseAcquiredWithWarmCache` | |
| AC-MDA-05 | `MarketDataIntegrationTest` | `should_resetSubscriptionAndDeliver_when_sessionResubscribes` (subscriber reconnects organically) | |
| AC-MDA-06 | `MarketDataStandbyLagMonitorTest`, `MarketDataHaIntegrationTest` | `should_exposeAccurateLag_when_primaryLeadsStandby`, `should_alertOnLag_when_thresholdExceeded` | |
| AC-MDA-07 | `MarketDataHandoffGateTest`, `MarketDataHaIntegrationTest` | `should_returnLagTooHigh_when_lagExceedsMaxHandoffEvents`, `should_blockHandoff_when_lagExceedsMaxHandoffEvents` | |
| AC-MDA-08 | `MarketDataHandoffGateTest` | `should_callSendLogout_when_proceedingWithHandoff`, `should_callAwaitDrained_when_proceedingWithHandoff` | |
| AC-MDA-09 | `MarketDataHandoffGateTest` | `should_callReleaseLease_when_handoffCompletes` | |
| AC-MDA-10 | `MarketDataHaIntegrationTest` | `should_startDispatchingImmediately_when_standbyAcquiresLease` | |
| AC-MDA-11 | Integration (FIX subscriber) | Logout/Logon cycle | Requires QFJ integration; see Gaps |
| AC-MDA-12 | Integration lifecycle | Post-handoff standby startup | Full process lifecycle; see Gaps |
| AC-MDA-13 | `MarketDataHaIntegrationTest` | `should_keepDepthCacheCurrentInStandby_when_bookChangesArriveWithoutLease` (during simulated TTL window) | |
| AC-MDA-14 | `MarketDataHaIntegrationTest` | `should_startDispatchingImmediately_when_standbyAcquiresLease` | |
| AC-MDA-15 | `MarketDataIntegrationTest` | `should_sendImmediateSnapshot_when_newSubscriberAdded` (post-failover re-subscribe) | |
| AC-MDA-16 | End-to-end scenario | New standby deployment | Out of scope for unit/integration tests; operator runbook |
| AC-MDA-17 | `MarketDataHaIntegrationTest` | `should_reportMonotonicallyAdvancingPosition_when_eventsProcessed` | |
| AC-MDA-18 | `SnapshotPublisherTest` | `should_suppressWrite_when_leaseIsNotHeld`, `should_logWarn_when_leaseIsLostMidPublish`, `should_notSendFIXLogout_when_leaseIsLost` | |
| AC-MDA-19 | `MarketDataHaIntegrationTest` | `should_suppressPublishing_when_leaseExpiresMidStream` | Timing-sensitive; see Gaps |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  market-data:
    port: 19877          # high ephemeral port for tests; avoids conflicts
    depth: 5
    pool-size: 4
    queue-capacity: 16
    io-threads: 2
    fields: [DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS]
    sink:
      enabled: false
    ha:
      standby-lag-alert-threshold: 1000
      handoff-max-lag-events: 100
      handoff-session-close-timeout-ms: 500   # shorter for tests
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
```

```java
// JUnit 5 tag annotations for selective execution
@Tag("unit")
@Tag("integration")
@Tag("perf")

// Execution example (unit tests only, no slow integration):
// mvn test -Dgroups=unit
// mvn test -Dgroups=unit,integration
// mvn test -Dgroups=perf  (after mvn package)
```

---

## Gaps and Risks

| Gap | AC IDs | Mitigation |
|-----|--------|-----------|
| **Relay integration**: The relay fan-out tree (primary → relay processes) requires a multi-process setup or an in-process substitute with two `RelayChannel` endpoints. AC-MD-17/19/20/47/48 are not covered by the test classes above because `RelayPublisher` and relay-side `BookChangeConsumer` require a functioning `RelayChannel` with two independent readers. | AC-MD-17, AC-MD-19, AC-MD-20, AC-MD-47, AC-MD-48 | Define a `InMemoryRelayChannel` test double that implements both ends of `RelayChannel` in a single JVM. Write a dedicated `RelayIntegrationTest` wiring a primary-role and relay-role `BookChangeConsumer` against the in-memory channel. |
| **Chronicle Queue (Topology B) integration**: `BookChangedLogTransport` using Chronicle Queue requires the Chronicle Queue library at runtime. Unit tests using `FakeBookChangedSource` cannot exercise the tailer path. AC-MDA-01/AC-MDA-03 are tested only at the mock level above. | AC-MDA-01, AC-MDA-03 | Create a `@Tag("topology-b")` integration test that instantiates a real `ChronicleQueue` in a temp directory, writes `BookChanged` frames, and exercises `BookChangedLogTransport` end-to-end. Run only in CI pipelines with `--topology-b` enabled. |
| **Aeron (Topology C)**: Aeron subscriber integration requires a running Aeron media driver. AC-MDA-02 cannot be tested without it. | AC-MDA-02 | Tag as `@Tag("topology-c")`. Provide a docker-compose fixture for CI. Exclude from standard `mvn test` run; separate CI stage. |
| **QFJ FIX session lifecycle**: Tests for AC-MDA-11 (Logout/Logon cycle) and AC-MD-06 (unsubscribe via FIX) require a live QuickFIX/J acceptor+initiator pair. `MarketDataAcceptorTest` mocks QFJ callbacks; the actual FIX framing and session state machine are not exercised. | AC-MDA-11, AC-MD-06 | Add a `@Tag("fix-integration")` test that starts a real QFJ initiator connecting to `MarketDataAcceptor` in-process (loopback). This is the same pattern as other FIX session integration tests in `market-session`. |
| **AC-MDA-19 (split-brain timing)**: Verifying that a stale primary stops publishing within one etcd keepalive interval requires controlling real clock time or a precisely timed `FakeLeaseManager` that simulates the race window. Pure unit tests cannot guarantee the residual GC-pause race. | AC-MDA-19 | Accept the residual risk documented in Feature 013 Rule 4. Add a unit-level test verifying that `isHeld()` is checked on every `publishSnapshot()` call (covered by `SnapshotPublisherTest`). Document the timing gap as a production concern mitigated by ZGC. |
| **AC-MD-57 (I/O thread crash)**: Inducing an uncaught exception inside a running `IoThread` in a test is possible but requires careful thread lifecycle management to avoid flaky tests. | AC-MD-57 | Use a `RecordingIoThread` that simulates the crash path without actually running threads: inject a "crash signal" flag; verify that the crash handler calls `Session.logout()`, logs FATAL, and increments the counter. |
| **Sink module acceptance criteria (AC-MD-42/43/44)**: These criteria belong to the `market-sink-questdb`, `market-sink-timescaledb`, and `market-sink-influxdb` modules. The `TimeSeriesSink` interface and `BatchingTimeSeriesSink` are fully tested in this module; the database-specific implementations are out of scope here. | AC-MD-42, AC-MD-43, AC-MD-44 | Covered by each respective sink module's own test design document. |
| **`market-app` startup validation tests (AC-MD-55/56)**: The `TRADING_STATUS` WARN and absence of WARN are emitted by `MarketConfigValidator` in `market-app`, not by any class in `market-marketdata`. | AC-MD-55, AC-MD-56 | Verify in `market-app` `MarketConfigValidatorTest`. Reference: `docs/tech-design/modules/market-app.md`. |