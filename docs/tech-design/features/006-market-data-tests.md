# Test Design: Feature 006 — Market Data

> Source: docs/system-design/features/006-market-data/requirements.md, docs/system-design/features/006-market-data/design.md, docs/tech-design/features/006-market-data.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

### market-marketdata module

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `DepthCacheEntryTest` | Unit | `DepthCacheEntry` |
| `DepthCacheStoreTest` | Unit | `DepthCacheStore` |
| `SnapshotEncoderTest` | Unit | `SnapshotEncoder`, `DepthWriter`, `OrderCountWriter`, `LastTradeWriter`, `TradingStatusWriter`, `SessionStatsWriter` |
| `FieldGroupCompositionTest` | Unit | `SnapshotEncoder` (field group composition and no-branch hot path) |
| `BookChangeConsumerTest` | Unit | `BookChangeConsumer` |
| `IoDispatcherTest` | Unit | `IoDispatcher`, `IoThread` (slot copy and signal mechanics) |
| `IoThreadCoalescingTest` | Unit | `IoThread` (slot overwrite, coalescing counter, round-robin write order) |
| `SubscriptionRegistryTest` | Unit | `SubscriptionRegistry` |
| `MarketDataAcceptorTest` | Unit | `MarketDataAcceptor` (subscription lifecycle, limits, rejections) |
| `MarketDataFIXAcceptorRequestTest` | Unit | `MarketDataFIXAcceptor.handleMarketDataRequest` — 35=V subscribe (initial snapshot from `DepthCacheStore`), 35=V subscribe to empty book (`NoMDEntries=0`), 35=V unsubscribe (no further send), 35=V unknown symbol → 35=Y `MarketDataRequestReject` (`MDReqRejReason=0`), and per-symbol independent tracking in `activeSubscriptions`. Bypasses `Session.sendToTarget` via a captured-list `send()` override. (AC-MD-01, AC-MD-03, AC-MD-06, AC-MD-58, AC-MD-59) |
| `SnapshotPublisherTest` | Unit | `SnapshotPublisher` (lease guard, on-demand encode) |
| `RelayChannelFramingTest` | Unit | `RelayChannel` (frame type prefix validation, unknown-type rejection) |
| `RelayConsumerReadyStateTest` | Unit | Relay-mode `BookChangeConsumer` / relay consumer (DUMP sequence, pre-ready queue, ready transition) |
| `BatchingTimeSeriesSinkTest` | Unit | `BatchingTimeSeriesSink` |
| `SinkThreadTest` | Unit | `SinkThread` (SPSC queue drain, drop-on-full, no-block guarantee) |
| `BookChangedBufferPoolTest` | Unit | `BookChangedBufferPool` (pool/queue protocol, exhaustion drop) |
| `MarketDataLeaseHolderTest` | Unit | `MarketDataLeaseHolder` (standby suppression) |
| `MarketDataConfigValidatorTest` | Unit | `MarketConfigValidator` (TRADING_STATUS WARN, pool-size min, depth/io-thread validation) |
| `MarketDataAcceptorLimitsTest` | Unit | `MarketDataAcceptor` (max-subscriptions-per-session, max-symbols-per-request) |
| `MarketDataIntegrationTest` | Integration | Full Topology A pipeline: `InstrumentProcessor` → `BookChangedBufferPool` → `BookChangeConsumer` → `IoThread` → FIX subscriber |
| `SubscriptionLifecycleIntegrationTest` | Integration | Subscribe, unsubscribe, disconnect, reconnect flows |
| `SlowConsumerIntegrationTest` | Integration | Slow subscriber does not delay other subscribers; coalescing delivers latest state |
| `FillEventIntegrationTest` | Integration | LAST_TRADE and SESSION_STATS updates triggered by fill events |
| `PhaseChangeIntegrationTest` | Integration | TRADING_STATUS and SESSION_STATS reset triggered by phase-change events |
| `RelayIntegrationTest` | Integration | Primary encodes once, relay receives and fans out (SNAPSHOT and DUMP frames) |

### market-system-tests module

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `MarketDataDepthSystemTest` | System | End-to-end depth snapshot updates after order entry and cancel (existing) |
| `MarketDataAfterFillSystemTest` | System | End-to-end snapshot after a fill removes a level (existing) |
| `MarketDataLifecycleSystemTest` | System | Subscribe / unsubscribe / unknown-symbol-reject / empty-book / multi-symbol routing / same-level aggregation. Methods: `subscribe_receivesInitialSnapshotImmediately` (AC-MD-01), `unsubscribe_stopsFurtherSnapshots` (AC-MD-06), `multipleSymbolsSimultaneous_isolatedStreams` (AC-MD-58), `subscribeUnknownSymbol_marketDataRequestReject` (AC-MD-03), `emptyBookSnapshotPublished` (AC-MD-59), `aggregationAcrossOrdersAtSamePriceLevel` (AC-MD-60). Drives the full Topology A pipeline through `MarketDataFIXAcceptor` and `OrderBook.depthSnapshot`. |

### market-sink-questdb module

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `QuestDbTimeSeriesSinkTest` | Unit (embedded) | `QuestDbTimeSeriesSink` (embedded `CairoEngine`) |

### market-sink-timescaledb module

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `TimescaleDbTimeSeriesSinkTest` | Integration (Testcontainers) | `TimescaleDbTimeSeriesSink` |

### market-sink-influxdb module

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `InfluxDbTimeSeriesSinkTest` | Integration (Testcontainers) | `InfluxDbTimeSeriesSink` |

### market-matching module (BookChanged publish path)

| Test Class | Type | Primary Class(es) Under Test |
|-----------|------|------------------------------|
| `BookChangedPublishTest` | Unit | `InstrumentProcessor` (BookChanged publish path, pool exhaustion, CancelAll coalescing) |
| `OrderCountTrackingTest` | Unit | `ClobMatchingEngine` (per-price-level order count maintenance when ORDER_COUNT is enabled) |

### Performance tests (market-marketdata module)

| Benchmark Class | Concern |
|----------------|---------|
| `SnapshotEncodeBenchmark` | `SnapshotEncoder.encode()` throughput at depth-1, depth-5, depth-10 |
| `IoDispatchBenchmark` | `IoDispatcher.dispatch()` throughput at 10 and 50 subscribers |
| `BookChangedPublishBenchmark` | Buffer-pool claim + write throughput on matching thread |

---

## Fixtures and Builders

### `BookChangedFixture`

Constructs a `BookChanged` (via `MutableBookChanged` backed by a `UnsafeBuffer`) with configurable bid/ask levels. Used in encoder and consumer tests.

```java
// Usage example:
BookChanged bc = BookChangedFixture.builder()
    .instrumentId(1)
    .sequenceNumber(42L)
    .bidLevels(List.of(new PriceLevel(10050L, 100L), new PriceLevel(10040L, 200L)))
    .askLevels(List.of(new PriceLevel(10060L, 150L)))
    .build();
```

`bidLevels` are in descending-price order; `askLevels` in ascending-price order, matching the `SortedLongKeyMap` traversal direction.

### `DepthCacheEntryFixture`

Pre-populates a `DepthCacheEntry` with depth arrays, optional `lastPx`/`lastQty`, `tradingStatus`, and session-stats fields. Used in encoder and publisher tests.

```java
DepthCacheEntry entry = DepthCacheEntryFixture.forInstrument(1, depth, enabledGroups);
entry.setBidLevel(0, 10050L, 100L);
entry.setAskLevel(0, 10060L, 150L);
```

### `InstrumentConfigFixture`

Builds the minimal `MarketProperties.MarketData` configuration objects needed to construct `SnapshotEncoder`, `BookChangeConsumer`, `IoDispatcher`, etc. Avoids duplicating Spring `@ConfigurationProperties` binding logic in unit tests.

### `FakeIoThread`

A test double replacing `IoThread`. Records `setPending()` calls (subscriber index, instrument ID, and body bytes) and `signal()` calls. Lets `IoDispatcherTest` verify that the correct bytes are dispatched to the correct subscriber partition without exercising NIO socket logic.

### `FakeTimeSeriesSink`

A `TimeSeriesSink` test double capturing all `write()` and `writeBatch()` calls in an in-memory list. Used by `BatchingTimeSeriesSinkTest` and `SinkThreadTest`.

### `ControlledClock`

A `java.util.function.LongSupplier` returning a manipulable nanosecond timestamp. Injected into `BatchingTimeSeriesSink` to simulate time-based flush thresholds without wall-clock dependencies.

### `FakeLeaseManager`

An `InMemoryLeaseManager`-compatible test double. Exposes `setHeld(boolean)` to toggle lease state mid-test. Used by `BookChangeConsumerTest`, `SnapshotPublisherTest`, and standby-suppression tests.

### `FakeRelayChannel`

Records all `publish()` calls (type byte, instrument ID, body bytes). Lets relay-path tests verify that the correct frame type and content are emitted without a real Chronicle Queue or TCP connection.

---

## Unit Tests

### `DepthCacheEntryTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `updateFromBookChanged_populatesDepthArrays` | After `updateFromBookChanged()`, bid and ask price/qty arrays match the event's levels | AC-MD-04 |
| `updateFromBookChanged_bidDescending_askAscending` | Bid levels in descending price order; ask levels in ascending price order after update | AC-MD-04 |
| `updateFromBookChanged_fewerLevelsThanDepth` | When event has 1 bid level and depth=5, `bidCount=1`; remaining array slots are ignored | AC-MD-04 |
| `updateFromFill_updatesLastTradeFields` | `updateFromFill(price, qty)` sets `lastPx` and `lastQty` | AC-MD-24 |
| `updateFromFill_updatesSessionStatsHighLow` | First fill sets `openPx`; subsequent higher fill updates `highPx`; lower fill updates `lowPx` | AC-MD-30, AC-MD-32 |
| `updateFromFill_accumulatesTotalVolume` | Two fills accumulate `totalVolume` correctly | AC-MD-30 |
| `updateTradingStatus_setsField` | `updateTradingStatus(status)` stores the value | AC-MD-25 |
| `resetSessionStats_clearsHighLowVolume` | `resetSessionStats()` zeroes `highPx`, `lowPx`, `totalVolume`, `openPx` | AC-MD-31 |
| `resetSessionStats_preservesClosePx` | `closePx` carries over after reset (not zeroed) | AC-MD-33 |
| `setClosePx_setsClosePrice` | `setClosePx()` stores correctly | AC-MD-33 |
| `zeroPrice_entriesOmittedFlag` | Fields with value zero (highPx, lowPx, openPx) produce no output contribution per writer — verified indirectly via `SessionStatsWriter` | AC-MD-34 |

### `SnapshotEncoderTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `depthOnly_encodesBidAskEntries` | With `fields=[DEPTH]`, encoded bytes contain Symbol (55), NoMDEntries (268), MDEntryType (269), MDEntryPx (270), MDEntrySize (271) for each level; no tag 346 or 326 | AC-MD-22 |
| `orderCount_appendsTag346PerLevel` | With `fields=[DEPTH, ORDER_COUNT]`, each depth entry includes tag 346 | AC-MD-23 |
| `lastTrade_appendsTradeEntry` | With `fields=[DEPTH, LAST_TRADE]` and `lastPx > 0`, encoded body includes MDEntryType=2 entry | AC-MD-24 |
| `lastTrade_omittedWhenNoPriorTrade` | With `fields=[DEPTH, LAST_TRADE]` and `lastPx == 0`, no trade entry in encoded body | AC-MD-24 |
| `tradingStatus_appendsTag326` | With `fields=[DEPTH, TRADING_STATUS]`, encoded body includes tag 326 | AC-MD-25 |
| `sessionStats_appendsStatEntries` | With `fields=[DEPTH, SESSION_STATS]` and all stats non-zero, encoded body includes MDEntryType=7,8,4,5,B entries | AC-MD-30 |
| `sessionStats_zeroEntriesOmitted` | With `highPx == 0` (no fills yet), MDEntryType=7 entry absent from encoded body | AC-MD-34 |
| `serializeOnce_sharedBodyBytesIdentical` | Encoding the same `DepthCacheEntry` twice produces byte-identical output — confirming the encode is deterministic | AC-MD-11 |
| `encodedBodyDoesNotContainBeginString` | Encoded bytes do not contain tag 8 (`BeginString`) — confirming framing is excluded from the shared body | AC-MD-06 (design) |
| `fieldGroupChain_noConditionalBranchingAtHotPath` | Reflection-based: `SnapshotEncoder.encode()` is called 10,000 times; asserts no additional `FieldWriter` instances are created during iteration (no conditional construction in hot path) | AC-MD-26 |
| `rptSeq_incrementsPerEncode` | Each `encode()` call increments the RptSeq (tag 83) value in the output | design: per-instrument monotonic counter |

### `FieldGroupCompositionTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `depthAlwaysIncluded_regardlessOfConfig` | `SnapshotEncoder` constructed with `fields=[]` still includes `DepthWriter` | AC-MD-26 |
| `onlyDepth_singleWriterInChain` | Chain length is 1 when only `DEPTH` configured | AC-MD-29 |
| `allGroups_fiveWritersInChain` | Chain length is 5 when all field groups configured | AC-MD-26 |
| `fillQueueNotCreated_whenNoFillGroupEnabled` | When `fields=[DEPTH]`, `BookChangeConsumer` constructor receives `null` fill queue; no `NullPointerException` on draining | AC-MD-29 |
| `phaseQueueNotCreated_whenNoPhaseGroupEnabled` | When `fields=[DEPTH]`, `BookChangeConsumer` constructor receives `null` phase queue; no `NullPointerException` | AC-MD-29 |
| `fillQueueCreated_whenLastTradeEnabled` | Fill queue is non-null when `LAST_TRADE` is in fields | AC-MD-29 |
| `phaseQueueCreated_whenTradingStatusEnabled` | Phase queue is non-null when `TRADING_STATUS` is in fields | AC-MD-29 |
| `sessionStatsSharesFillQueue_withLastTrade` | `SESSION_STATS` and `LAST_TRADE` share the same fill queue object | AC-MD-35 |
| `sessionStatsSharesPhaseQueue_withTradingStatus` | `SESSION_STATS` and `TRADING_STATUS` share the same phase queue object | AC-MD-35 |

### `BookChangeConsumerTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `drainBookChanged_updatesDepthCacheAndDispatches` | Single buffer drained from BookChanged queue → `DepthCacheEntry` updated → `IoDispatcher` called with encoded body | AC-MD-02 |
| `drainBookChanged_releasesBufferToPool` | After processing, the buffer is returned to the pool queue | design |
| `drainFillEvent_updatesLastTradeAndDispatches` | Fill event → `DepthCacheEntry.updateFromFill()` → re-encode → `IoDispatcher` dispatch (when subscribers exist) | AC-MD-27 |
| `drainFillEvent_noDispatchWhenNoSubscribers` | Fill event consumed but no dispatch call made when `SubscriptionRegistry` has no subscribers for the instrument | AC-MD-27 |
| `drainPhaseChange_updatesTradingStatusAndDispatches` | Phase-change event → `updateTradingStatus()` → re-encode → dispatch | AC-MD-28 |
| `drainPhaseChange_resetsSessionStatsOnOpenTransition` | Phase PRE_OPEN → OPENING_AUCTION triggers `resetSessionStats()` | AC-MD-31 |
| `drainPhaseChange_setsClosePxOnClosingAuctionTransition` | Phase CLOSING_AUCTION → POST_CLOSE triggers `setClosePx()` | AC-MD-33 |
| `leaseNotHeld_suppressesAllOutput` | When `leaseHolder.isHeld()` returns `false`, `IoDispatcher.dispatch()` is never called even after a BookChanged event | AC-MD-09 |
| `consecutiveBookChanges_dispatchedSeparately` | Two buffers in the BookChanged queue → two separate `dispatch()` calls (pool model, not single-slot) | AC-MD-10 |
| `sinkQueueOffer_afterEachEncode` | After each successful encode, one `MarketDataPoint` is offered to the sink queue | AC-MD-36 |
| `sinkQueueFull_dropsPoint_incrementsCounter` | When sink SPSC queue is full, offer is dropped and `market.data.sink.dropped` counter is incremented; no exception | AC-MD-37 |
| `sinkDisabled_noQueueOffer` | When `sink.enabled=false`, no sink queue exists; `BookChangeConsumer` does not call any sink method | AC-MD-41 |

### `BookChangedBufferPoolTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `claimAndReturn_cyclesCorrectly` | `pool.poll()` returns a buffer; `pool.offer(buf)` returns it; next `poll()` returns the same buffer | design |
| `poolExhausted_pollReturnsNull` | After all `pool-size` buffers are claimed, `pool.poll()` returns `null` | AC-MD-05 |
| `poolExhausted_counterIncrements` | On exhaustion, `market.data.book_changed.dropped` counter increments by 1 | AC-MD-05, AC-MD-54 |
| `poolExhausted_depthCacheNotUpdated` | After exhaustion and a drop, `DepthCacheEntry` is not modified for the dropped event | AC-MD-54 |
| `poolExhausted_nextSuccessfulEventDeliveredNormally` | After pool is drained and one buffer returned, the next claim succeeds and the event is processed normally | AC-MD-05 |
| `bookChangedQueueFull_returnsBufferToPool` | When `bookChangedQueue.offer()` fails (queue full), the claimed buffer is returned to the pool | design |

### `IoDispatcherTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `dispatch_copiesBytesToAllSubscriberSlots` | `dispatch()` with two subscribers calls `setPending()` on each `IoThread` with identical body bytes | AC-MD-11 |
| `dispatch_onlyAffectedInstrumentSubscribers` | Dispatching for instrument 1 does not call `setPending()` for a subscriber only subscribed to instrument 2 | design |
| `dispatch_signalsIoThreadsAfterAllCopies` | Signal (`AtomicInteger.set()`) is called after all `setPending()` calls are complete (verified via `InOrder` mock ordering) | design (JMM happens-before) |
| `dispatch_noSubscribers_noSignal` | When `SubscriptionRegistry` has no subscribers, no signal is emitted | design |
| `leastLoadedAssignment_assignsToThreadWithFewestSubscribers` | New subscriber assigned to thread with fewest subscribers; ties broken by lowest index | AC-MD-12 |
| `leastLoadedAssignment_tieBreakLowestIndex` | With equal subscriber counts, subscriber assigned to index 0 | AC-MD-12 |
| `subscriberCountDecrementOnUnsubscribe` | After unsubscribe, thread's subscriber count decreases; subsequent assignments may shift | AC-MD-12 |

### `IoThreadCoalescingTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `setPending_writesBodyToSlot` | `setPending()` stores bytes in the correct per-subscriber slot | AC-MD-13 |
| `setPending_overwritesStaleSlot_incrementsCoalescedCounter` | When slot is already dirty, a second `setPending()` overwrites it and increments the `market.data.subscriber.coalesced` counter once | AC-MD-13 |
| `setPending_coalescedCounterIncrements_oncePerOverwrite` | Counter increments once per overwrite event, not once per `EAGAIN` or per write attempt | AC-MD-13 |
| `writeAllPending_sendsLatestBody` | I/O thread writes the most recently set body, not any previously overwritten version | AC-MD-14 |
| `writeAllPending_roundRobinStartOffset_rotates` | After each write cycle, `writeStartOffset` advances so a different subscriber is written first | AC-MD-16 |
| `slowSubscriberDoesNotBlockOthers` | One subscriber slot remaining dirty for multiple cycles does not prevent other subscribers' slots from being written | AC-MD-15 |
| `ioThreadCrash_logsAndIncrementsCounter` | Uncaught exception in `IoThread.run()` results in FATAL log, FIX Logout to partition subscribers, and `market.data.io.thread.crashes` counter increment | AC-MD-57 |
| `ioThreadCrash_remainingThreadsUnaffected` | After one I/O thread crashes, other I/O threads continue writing their subscriber partitions | AC-MD-57 |

### `SubscriptionRegistryTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `subscribe_addsToInstrumentIndex` | After `subscribe(sessionId, instrumentId, handle)`, `subscribersFor(instrumentId)` contains the handle | AC-MD-01 |
| `subscribe_addsToSessionIndex` | After subscribe, `instrumentsFor(sessionId)` contains the instrument ID | AC-MD-07 |
| `unsubscribe_removesFromBothIndexes` | After `unsubscribe(sessionId, instrumentId)`, handle absent from both indexes | AC-MD-06 |
| `removeSession_removesAllEntriesForSession` | `removeSession(sessionId)` removes all subscriptions for that session from both indexes | AC-MD-07 |
| `removeSession_doesNotAffectOtherSessions` | After removing session A, session B's subscriptions are intact | AC-MD-07 |
| `multipleInstruments_sameSession` | Session subscribed to two instruments appears in `subscribersFor()` for both | design |

### `MarketDataAcceptorTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `subscribe_knownSymbol_sendsImmediateSnapshot` | `MarketDataRequest` (V) with `SubscriptionRequestType=1` for a known symbol → `SnapshotPublisher.publishSnapshot()` called immediately | AC-MD-01 |
| `subscribe_unknownSymbol_sendsReject` | `MarketDataRequest` for an unknown symbol → `MarketDataRequestReject` (Y), `MDReqRejReason=0` | AC-MD-03 |
| `unsubscribe_stopsSnapshots` | `MarketDataRequest` with `SubscriptionRequestType=2` → `SubscriptionRegistry.unsubscribe()` called; no further dispatches | AC-MD-06 |
| `onLogout_removesAllSessionSubscriptions` | `onLogout()` calls `SubscriptionRegistry.removeSession()` | AC-MD-07 |
| `haltedInstrument_subscriptionAccepted` | Subscription to an instrument with `HALTED` trading status is accepted and immediate snapshot sent | AC-MD-52 |
| `haltedInstrument_withTradingStatus_snapshotIncludesStatus` | With `TRADING_STATUS` in fields, snapshot for halted instrument includes tag 326 reflecting halted state | AC-MD-53 |
| `relayNotReady_queuesRequest` | When relay is not yet in ready state, `MarketDataRequest` is queued (not rejected or processed immediately) | AC-MD-19 |
| `relayNotReady_queueFull_sendsReject` | When pre-ready queue is full, `MarketDataRequest` → `MarketDataRequestReject` (Y), `MDReqRejReason=2`, Text contains "Relay not ready" | design (requirements.md) |

### `MarketDataAcceptorLimitsTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `maxSubscriptionsPerSession_exceeded_sendsReject` | When session has reached limit and requests another subscription → `MarketDataRequestReject` (Y), `MDReqRejReason=2`, Text contains "Subscription limit" | AC-MD-50 |
| `maxSubscriptionsPerSession_existingSubscriptionsUnaffected` | Rejection of a new subscription does not remove existing active subscriptions | AC-MD-50 |
| `maxSymbolsPerRequest_exceeded_sendsReject_noSubscriptionsCreated` | Request with more symbols than limit → `MarketDataRequestReject` (Y), `MDReqRejReason=2`, Text contains "Too many symbols"; no subscriptions from that request | AC-MD-51 |
| `maxSubscriptionsPerSession_notConfigured_noLimit` | When `max-subscriptions-per-session` is absent from config, requests beyond any implicit count are accepted | AC-MD-50 |
| `maxSymbolsPerRequest_notConfigured_noLimit` | When `max-symbols-per-request` is absent from config, large requests are accepted | AC-MD-51 |

### `SnapshotPublisherTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `publishSnapshot_leaseHeld_sendsMessage` | When `isHeld()` is true, `publishSnapshot()` calls the QFJ session to send a `MarketDataSnapshotFullRefresh` | AC-MD-01 |
| `publishSnapshot_leaseNotHeld_suppressesSend` | When `isHeld()` returns false, `publishSnapshot()` returns without invoking QFJ session | AC-MD-09 |
| `publishSnapshot_encodesFromDepthCacheEntry` | Output message contains the correct instrument symbol and depth levels from the provided `DepthCacheEntry` | AC-MD-01 |

### `MarketDataLeaseHolderTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `topologyA_alwaysHeld` | `MarketDataLeaseHolder` wrapping `InMemoryLeaseManager` returns `isHeld() == true` | AC-MD-09 |
| `standbyRole_isHeldFalse_suppressesDispatch` | With `FakeLeaseManager.setHeld(false)`, `BookChangeConsumer` skips encoding and dispatch | AC-MD-09 |
| `leaseAcquired_resumesDispatch` | After `FakeLeaseManager.setHeld(true)`, subsequent BookChanged events are encoded and dispatched | AC-MD-09 |

### `RelayChannelFramingTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `snapshotFrame_typeByte_0x01` | `RelayPublisher` writes frames with type byte `0x01` for SNAPSHOT | AC-MD-49 |
| `dumpBegin_typeByte_0x02` | `DumpBroadcaster` writes `DUMP_BEGIN` frame with type byte `0x02` | AC-MD-49 |
| `dumpEntry_typeByte_0x03` | `DumpBroadcaster` writes `DUMP_ENTRY` frames with type byte `0x03` | AC-MD-49 |
| `dumpEnd_typeByte_0x04` | `DumpBroadcaster` writes `DUMP_END` frame with type byte `0x04` | AC-MD-49 |
| `unknownTypeByte_loggedAndSkipped` | `RelayConsumer` receiving a frame with type byte `0xFF` logs WARN and skips without exception | AC-MD-49 |
| `relayDoesNotMaintainDepthCache_forSnapshotFrames` | `RelayConsumer` processes `SNAPSHOT` frame by dispatching to IoThread pending slots, not by updating any local DepthCacheStore | AC-MD-18 |
| `relayUpdatesLocalCache_forDumpEntryFrames` | `RelayConsumer` processes `DUMP_ENTRY` frame by updating the local DepthCache copy | AC-MD-48 |
| `relayEnabled_false_noBeanCreated` | When `relay.enabled=false`, `RelayChannel`, `RelayPublisher`, and `DumpBroadcaster` are not instantiated | AC-MD-21 |

### `RelayConsumerReadyStateTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `waitForDumpEnd_beforeReadyState` | Relay consumer does not serve subscriber snapshots before receiving `DUMP_END` | AC-MD-19 |
| `dumpEndTransition_populatesLocalDepthCache` | After `DUMP_END`, relay's local DepthCache contains all `DUMP_ENTRY` instruments | AC-MD-47 |
| `dumpEndTransition_drainsPrerReadyQueue` | After `DUMP_END`, queued `MarketDataRequest` messages are served from local DepthCache | AC-MD-19 |
| `dumpBroadcast_coversAllInstruments` | `DumpBroadcaster.broadcast()` emits one `DUMP_ENTRY` per instrument in `DepthCacheStore` | AC-MD-47 |
| `snapshotFrame_updatesRelayLocalDepthCache` | Each `SNAPSHOT` frame received updates the relay's local DepthCache entry for that instrument | AC-MD-48 |

### `BatchingTimeSeriesSinkTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `flushOnBatchSizeThreshold` | After `batch-size` writes, `TimeSeriesSink.writeBatch()` is called | AC-MD-39 |
| `flushOnTimeThreshold` | When `flush-interval-ms` elapses without reaching batch size, `writeBatch()` is called | AC-MD-40 |
| `noFlushBeforeEitherThreshold` | Before either threshold is reached, `writeBatch()` is not called | AC-MD-39 |
| `flushDelegatesAllAccumulatedPoints` | Flushed batch contains exactly the data points added since the last flush | AC-MD-38 |
| `timeFlushUsesControlledClock` | Test injects `ControlledClock` to simulate elapsed time without wall-clock dependency | AC-MD-40 |
| `closeDelegatesClose` | `BatchingTimeSeriesSink.close()` calls `flush()` then `delegate.close()` | design |

### `SinkThreadTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `drainsQueueAndDelegatesToBatchingSink` | Points offered to SPSC queue are consumed by `SinkThread` and passed to `BatchingTimeSeriesSink.write()` | AC-MD-38 |
| `queueFull_dropsPoint_incrementsCounter` | When SPSC queue is full, offer is dropped and `market.data.sink.dropped` increments; market-data thread does not block | AC-MD-37 |
| `sinkDisabled_noQueueCreated_noThreadCreated` | With `sink.enabled=false`, no SPSC queue or `SinkThread` is created | AC-MD-41 |
| `sinkWriteFailure_logsError_continuesRunning` | Exception in `TimeSeriesSink.writeBatch()` is caught, logged as ERROR; `SinkThread` continues draining | design |

### `BookChangedPublishTest` (market-matching module)

| Method | What it verifies | AC |
|--------|----------------|----|
| `newLimitOrder_triggersBookChanged` | After a new resting limit order, `bookChangedBufferPool.bookChangedQueue()` contains one buffer | AC-MD-02 |
| `cancel_triggersBookChanged` | After a cancel, BookChanged queue contains a buffer | AC-MD-02 |
| `partialFill_triggersBookChanged` | Partial fill triggers BookChanged | AC-MD-02 |
| `cancelAll_coalesces_singleBookChangedPerInstrument` | During `CancelAll`, N individual cancels produce exactly one BookChanged event per instrument | design (requirements D-02) |
| `smpCancelAggressive_noBookChanged` | SMP `CANCEL_AGGRESSIVE` does not trigger BookChanged (resting book unchanged) | design |
| `smpCancelResting_triggersBookChanged` | SMP `CANCEL_RESTING` triggers BookChanged | design |
| `poolExhausted_dropEvent_incrementCounter_noException` | When all pool buffers are claimed, book-changing operation drops the event, increments counter, and does not throw | AC-MD-05 |
| `bufferContainsCorrectDepthLevels` | Buffer written by `InstrumentProcessor` contains correct bid and ask prices/quantities at the configured depth | design |

### `OrderCountTrackingTest` (market-matching module)

| Method | What it verifies | AC |
|--------|----------------|----|
| `orderCountEnabled_tracksPriceLevelCount` | With `ORDER_COUNT` enabled, `PriceLevelEntry.orderCount` increments on order add | AC-MD-23 |
| `orderCountEnabled_decrementsOnFillOrCancel` | `orderCount` decrements on fill or cancel at the price level | AC-MD-23 |
| `orderCountWrittenToBookChangedBuffer` | Order count values are written into the `BookChanged` buffer by `InstrumentProcessor` | AC-MD-23 |

### `MarketDataConfigValidatorTest`

| Method | What it verifies | AC |
|--------|----------------|----|
| `tradingStatusAbsent_emitsWarn_notFatal` | Config without `TRADING_STATUS` in fields emits WARN log at startup; no `FailedToLoadApplicationContext` | AC-MD-55 |
| `tradingStatusPresent_noWarn` | Config with `TRADING_STATUS` emits no WARN for this constraint | AC-MD-56 |
| `poolSizeLessThan2_failsStartup` | `market.market-data.pool-size=1` causes startup failure with descriptive error | design |
| `depthLessThan1_failsStartup` | `market.market-data.depth=0` causes startup failure | design |
| `ioThreadsLessThan1_failsStartup` | `market.market-data.io-threads=0` causes startup failure | design |
| `relayEnabledWithoutRole_failsStartup` | `relay.enabled=true` without `relay.role` causes startup failure | design |

---

## Integration Tests

Integration tests run in Topology A (single process, `InProcessTransport`). No warm-up is required; N-01 does not apply.

### `MarketDataIntegrationTest`

Tests the end-to-end path from a book-changing command through to a FIX subscriber.

| Scenario | Steps | AC |
|----------|-------|----|
| `subscribe_receivesImmediateSnapshot` | 1. Place a resting limit order. 2. Subscribe via `MarketDataRequest` (V). 3. Assert `MarketDataSnapshotFullRefresh` (W) received with correct bid price/qty. | AC-MD-01 |
| `bookChange_subscribedSession_receivesSnapshot` | 1. Subscribe. 2. Place another resting limit order at a new price. 3. Assert snapshot with updated depth received. | AC-MD-02 |
| `twoConsecutiveBookChanges_produceTwoSnapshots` | 1. Subscribe. 2. Place two resting orders. 3. Assert two distinct `MarketDataSnapshotFullRefresh` messages with different content. | AC-MD-10 |
| `bodyBytesIdenticalAcrossSubscribers` | 1. Two subscribers subscribe to the same instrument. 2. One book change. 3. Extract body bytes from both received messages (stripping session framing). 4. Assert byte arrays are identical. | AC-MD-11 |
| `separatePort_orderEntryPortRejectsMarketDataMessage` | Send `MarketDataRequest` to order-entry port → `BusinessMessageReject` (j). | D-01 (requirements) |
| `depthLevels_bidsDescending_asksAscending` | Place bids at 100, 99, 98 and asks at 101, 102. Subscribe. Assert snapshot bid levels descend (100, 99, 98) and ask levels ascend (101, 102). | AC-MD-04 |
| `depthLimit_publishesUpToConfiguredLevels` | With `depth=2` and 5 resting bids, snapshot contains exactly 2 bid levels. | AC-MD-04 |

### `SubscriptionLifecycleIntegrationTest`

| Scenario | Steps | AC |
|----------|-------|----|
| `unsubscribe_stopsSubsequentSnapshots` | 1. Subscribe. 2. Receive first snapshot. 3. Unsubscribe (`SubscriptionRequestType=2`). 4. Book change. 5. Assert no further snapshot received. | AC-MD-06 |
| `disconnect_removesSubscription` | 1. Subscribe. 2. Disconnect (simulate `onLogout`). 3. Book change. 4. Assert no snapshot delivery attempted (mock IoThread records no call). | AC-MD-07 |
| `reconnect_resubscribe_receivesCurrentDepthCache` | 1. Subscribe, then disconnect. 2. Book changes occur while disconnected. 3. Reconnect and re-subscribe. 4. Assert first snapshot reflects most recent book state. | AC-MD-08 |

### `SlowConsumerIntegrationTest`

| Scenario | Steps | AC |
|----------|-------|----|
| `slowConsumer_doesNotDelayFastConsumer` | Attach two subscribers; block one subscriber's pending slot manually (simulate EAGAIN by not clearing slot). Produce 10 book changes. Assert fast subscriber received all 10 snapshots; slow subscriber received only the latest. | AC-MD-14, AC-MD-15 |
| `slowConsumer_receivesLatestOnDrain` | After slow subscriber's socket drains, it receives the latest book state (most recently coalesced snapshot), not any intermediate state. | AC-MD-14 |
| `coalescing_incrementsCounterOnce` | Two rapid book changes with EAGAIN between them → `market.data.subscriber.coalesced` counter increments exactly once (one slot overwrite). | AC-MD-13 |

### `FillEventIntegrationTest`

| Scenario | Steps | AC |
|----------|-------|----|
| `fill_updatesLastTradeInSnapshot` | With `fields=[DEPTH, LAST_TRADE]`: 1. Place matching limit orders causing a fill. 2. Subscribe. 3. Assert snapshot includes MDEntryType=2 with correct last trade price and quantity. | AC-MD-27 |
| `fill_withNoBookChange_stillTriggersSnapshot` | RFQ trade print (no CLOB book change): inject `FillEvent` directly into fill queue. Assert snapshot re-encode and dispatch triggered. | AC-MD-27 |
| `sessionStats_highLowVolume_updatedAfterFills` | With `fields=[DEPTH, SESSION_STATS]`: 3 fills at prices 100, 110, 95. Assert `highPx=110`, `lowPx=95`, `totalVolume` = sum of fill quantities. | AC-MD-30 |
| `sessionStats_openPx_firstFillOnly` | Two fills: first sets `openPx`; second does not change it. | AC-MD-32 |

### `PhaseChangeIntegrationTest`

| Scenario | Steps | AC |
|----------|-------|----|
| `phaseChange_withTradingStatus_updatesSnapshot` | With `fields=[DEPTH, TRADING_STATUS]`: 1. Inject `PhaseChangeEvent` (PRE_OPEN → OPENING_AUCTION). 2. Subscribe. 3. Assert snapshot includes tag 326 with `OpeningAuction` status. | AC-MD-28 |
| `phaseChange_withNoBookChange_triggersSnapshot` | Phase transition with no book change triggers snapshot re-encode and dispatch to subscribers. | AC-MD-28 |
| `sessionStats_resetOnSessionOpen` | With `fields=[DEPTH, SESSION_STATS]`: fill, then inject PRE_OPEN → CONTINUOUS transition. Assert `highPx`, `lowPx`, `totalVolume` reset to zero; `openPx` reset. | AC-MD-31 |
| `sessionStats_closePx_setOnClosingAuctionEnd` | Inject CLOSING_AUCTION → POST_CLOSE transition. Assert `closePx` set in next snapshot. | AC-MD-33 |

### `RelayIntegrationTest`

| Scenario | Steps | AC |
|----------|-------|----|
| `primary_writesOneSnapshotFrame_perBookChange` | Primary process: two book changes → `FakeRelayChannel` receives exactly two `SNAPSHOT` frames (`0x01`). | AC-MD-17 |
| `relay_receivesDumpSequence_populatesLocalCache` | `DumpBroadcaster` emits `DUMP_BEGIN`, N × `DUMP_ENTRY`, `DUMP_END` → relay consumer's local DepthCache populated for all N instruments. | AC-MD-47 |
| `relay_snapshotFrame_updatesLocalCache` | Single `SNAPSHOT` frame consumed by relay → relay local DepthCache entry updated for that instrument. | AC-MD-48 |
| `relay_subscriberConnectsAfterDump_receivesSnapshot` | After `DUMP_END`, relay serves subscriber's `MarketDataRequest` with immediate snapshot from local cache. | AC-MD-19 |

### `QuestDbTimeSeriesSinkTest` (market-sink-questdb)

| Scenario | Steps | AC |
|----------|-------|----|
| `write_andQuery_roundTrip` | Write 5 `MarketDataPoint`s to `QuestDbTimeSeriesSink` backed by embedded `CairoEngine`. Query via `CairoEngine` SQL. Assert 5 rows returned with correct instrument IDs and prices. | AC-MD-42 |
| `fieldMapping_allFieldGroups` | Write a point with all optional fields set. Query and assert all columns populated correctly. | AC-MD-46 |
| `onlySinkModuleOnClasspath_instantiated` | Only `QuestDbSinkAutoConfiguration` is on the classpath; assert no Timescale or InfluxDB bean is created. | AC-MD-45 |

### `TimescaleDbTimeSeriesSinkTest` (market-sink-timescaledb, Testcontainers)

| Scenario | Steps | AC |
|----------|-------|----|
| `flyway_createsHypertable` | Testcontainers `timescaledb:latest-pg16` starts; `TimescaleDbTimeSeriesSink` initialises; assert `market_data` hypertable exists. | AC-MD-43 |
| `batchInsert_andQuery_roundTrip` | Write 100 `MarketDataPoint`s in one batch. Query `SELECT count(*) FROM market_data`. Assert 100 rows. | AC-MD-43 |

### `InfluxDbTimeSeriesSinkTest` (market-sink-influxdb, Testcontainers)

| Scenario | Steps | AC |
|----------|-------|----|
| `write_andFlux_roundTrip` | Testcontainers `influxdb:2.7` starts; write 5 points; query via Flux. Assert results match written data. | AC-MD-44 |
| `lineProtocol_tagAndFieldMapping` | Verify instrument ID appears as a tag (not a field) in InfluxDB; price levels appear as fields. | AC-MD-44 |

---

## Performance Tests (JMH)

All benchmarks run from the `market-matching` and `market-marketdata` modules after `mvn package`. Baseline target: matching-thread publish path must not add more than ~1 µs p99 overhead per book change at depth-5.

### `SnapshotEncodeBenchmark`

**Class:** `com.soliscode.market.marketdata.SnapshotEncodeBenchmark`
**Mode:** Throughput and AverageTime

| Benchmark method | Setup | Target |
|-----------------|-------|--------|
| `encodeDepth1` | `SnapshotEncoder` with `fields=[DEPTH]`, depth=1, pre-populated `DepthCacheEntry` | Baseline |
| `encodeDepth5` | Same with depth=5 | ≤ 5× baseline (linear in depth) |
| `encodeDepth10` | Same with depth=10 | ≤ 10× baseline |
| `encodeAllFieldGroups_depth5` | All field groups enabled, depth=5 | < 2 µs avg on reference hardware |
| `encodeColdBuffer` | Fresh `DepthCacheEntry` with no prior encode (JIT cold path) | For comparison only; no target |

**Purpose:** Verify that the composed `FieldWriter` chain adds negligible per-invocation overhead compared to a hypothetical hardcoded encoder. Each benchmark invocation must not allocate on the heap (verified post-run via `-prof gc`).

### `IoDispatchBenchmark`

**Class:** `com.soliscode.market.marketdata.IoDispatchBenchmark`
**Mode:** Throughput

| Benchmark method | Setup | Target |
|-----------------|-------|--------|
| `dispatch10Subscribers` | 10 `FakeIoThread` stubs, 1 instrument, depth-5 encoded body (640 bytes) | > 500,000 dispatches/s |
| `dispatch50Subscribers` | 50 stubs | > 100,000 dispatches/s |

**Purpose:** Confirm that `System.arraycopy` fan-out cost is negligible for typical subscriber counts. The benchmark excludes socket I/O.

### `BookChangedPublishBenchmark`

**Class:** `com.soliscode.market.matching.BookChangedPublishBenchmark`
**Mode:** Throughput

| Benchmark method | Setup | Target |
|-----------------|-------|--------|
| `publishDepth1` | `InstrumentProcessor` with `BookChangedBufferPool` (pool-size=4), depth=1 `SortedLongKeyMap` | > 1,000,000 publishes/s |
| `publishDepth5` | depth=5 | > 500,000 publishes/s |
| `publishDepth10` | depth=10 | > 200,000 publishes/s |

**Purpose:** Quantify the matching-thread overhead added by the `BookChanged` publish path (pool claim + buffer write + queue offer). This overhead must not compromise the N-01 (≤ 1 ms round-trip) or N-02 (≥ 10,000 matched orders/second) NFRs.

---

## Acceptance Criteria Coverage

| AC | Test(s) | Type |
|----|---------|------|
| AC-MD-01 | `MarketDataAcceptorTest.subscribe_knownSymbol_sendsImmediateSnapshot`, `MarketDataIntegrationTest.subscribe_receivesImmediateSnapshot`, `SnapshotPublisherTest.publishSnapshot_leaseHeld_sendsMessage` | Unit + Integration |
| AC-MD-02 | `BookChangeConsumerTest.drainBookChanged_updatesDepthCacheAndDispatches`, `MarketDataIntegrationTest.bookChange_subscribedSession_receivesSnapshot`, `BookChangedPublishTest.newLimitOrder_triggersBookChanged` | Unit + Integration |
| AC-MD-03 | `MarketDataAcceptorTest.subscribe_unknownSymbol_sendsReject` | Unit |
| AC-MD-04 | `DepthCacheEntryTest.updateFromBookChanged_bidDescending_askAscending`, `DepthCacheEntryTest.updateFromBookChanged_fewerLevelsThanDepth`, `MarketDataIntegrationTest.depthLevels_bidsDescending_asksAscending`, `MarketDataIntegrationTest.depthLimit_publishesUpToConfiguredLevels` | Unit + Integration |
| AC-MD-05 | `BookChangedBufferPoolTest.poolExhausted_pollReturnsNull`, `BookChangedBufferPoolTest.poolExhausted_counterIncrements`, `BookChangedBufferPoolTest.poolExhausted_nextSuccessfulEventDeliveredNormally`, `BookChangedPublishTest.poolExhausted_dropEvent_incrementCounter_noException` | Unit |
| AC-MD-06 | `MarketDataAcceptorTest.unsubscribe_stopsSnapshots`, `SubscriptionLifecycleIntegrationTest.unsubscribe_stopsSubsequentSnapshots` | Unit + Integration |
| AC-MD-07 | `SubscriptionRegistryTest.removeSession_removesAllEntriesForSession`, `MarketDataAcceptorTest.onLogout_removesAllSessionSubscriptions`, `SubscriptionLifecycleIntegrationTest.disconnect_removesSubscription` | Unit + Integration |
| AC-MD-08 | `SubscriptionLifecycleIntegrationTest.reconnect_resubscribe_receivesCurrentDepthCache` | Integration |
| AC-MD-09 | `MarketDataLeaseHolderTest.standbyRole_isHeldFalse_suppressesDispatch`, `BookChangeConsumerTest.leaseNotHeld_suppressesAllOutput`, `SnapshotPublisherTest.publishSnapshot_leaseNotHeld_suppressesSend` | Unit |
| AC-MD-10 | `BookChangeConsumerTest.consecutiveBookChanges_dispatchedSeparately`, `MarketDataIntegrationTest.twoConsecutiveBookChanges_produceTwoSnapshots` | Unit + Integration |
| AC-MD-11 | `SnapshotEncoderTest.serializeOnce_sharedBodyBytesIdentical`, `IoDispatcherTest.dispatch_copiesBytesToAllSubscriberSlots`, `MarketDataIntegrationTest.bodyBytesIdenticalAcrossSubscribers` | Unit + Integration |
| AC-MD-12 | `IoDispatcherTest.leastLoadedAssignment_assignsToThreadWithFewestSubscribers`, `IoDispatcherTest.leastLoadedAssignment_tieBreakLowestIndex` | Unit |
| AC-MD-13 | `IoThreadCoalescingTest.setPending_overwritesStaleSlot_incrementsCoalescedCounter`, `IoThreadCoalescingTest.setPending_coalescedCounterIncrements_oncePerOverwrite`, `SlowConsumerIntegrationTest.coalescing_incrementsCounterOnce` | Unit + Integration |
| AC-MD-14 | `IoThreadCoalescingTest.writeAllPending_sendsLatestBody`, `SlowConsumerIntegrationTest.slowConsumer_receivesLatestOnDrain` | Unit + Integration |
| AC-MD-15 | `IoThreadCoalescingTest.slowSubscriberDoesNotBlockOthers`, `SlowConsumerIntegrationTest.slowConsumer_doesNotDelayFastConsumer` | Unit + Integration |
| AC-MD-16 | `IoThreadCoalescingTest.writeAllPending_roundRobinStartOffset_rotates` | Unit |
| AC-MD-17 | `RelayIntegrationTest.primary_writesOneSnapshotFrame_perBookChange` | Integration |
| AC-MD-18 | `RelayChannelFramingTest.relayDoesNotMaintainDepthCache_forSnapshotFrames` | Unit |
| AC-MD-19 | `RelayConsumerReadyStateTest.waitForDumpEnd_beforeReadyState`, `RelayConsumerReadyStateTest.dumpEndTransition_drainsPrerReadyQueue`, `RelayIntegrationTest.relay_subscriberConnectsAfterDump_receivesSnapshot`, `MarketDataAcceptorTest.relayNotReady_queuesRequest`, `MarketDataAcceptorTest.relayNotReady_queueFull_sendsReject` | Unit + Integration |
| AC-MD-21 | `RelayChannelFramingTest.relayEnabled_false_noBeanCreated` | Unit |
| AC-MD-22 | `SnapshotEncoderTest.depthOnly_encodesBidAskEntries` | Unit |
| AC-MD-23 | `SnapshotEncoderTest.orderCount_appendsTag346PerLevel`, `OrderCountTrackingTest.*` | Unit |
| AC-MD-24 | `SnapshotEncoderTest.lastTrade_appendsTradeEntry`, `SnapshotEncoderTest.lastTrade_omittedWhenNoPriorTrade`, `FillEventIntegrationTest.fill_updatesLastTradeInSnapshot` | Unit + Integration |
| AC-MD-25 | `SnapshotEncoderTest.tradingStatus_appendsTag326` | Unit |
| AC-MD-26 | `FieldGroupCompositionTest.fieldGroupChain_noConditionalBranchingAtHotPath`, `SnapshotEncoderTest.fieldGroupChain_noConditionalBranchingAtHotPath` | Unit |
| AC-MD-27 | `BookChangeConsumerTest.drainFillEvent_updatesLastTradeAndDispatches`, `FillEventIntegrationTest.fill_withNoBookChange_stillTriggersSnapshot` | Unit + Integration |
| AC-MD-28 | `BookChangeConsumerTest.drainPhaseChange_updatesTradingStatusAndDispatches`, `PhaseChangeIntegrationTest.phaseChange_withNoBookChange_triggersSnapshot` | Unit + Integration |
| AC-MD-29 | `FieldGroupCompositionTest.fillQueueNotCreated_whenNoFillGroupEnabled`, `FieldGroupCompositionTest.phaseQueueNotCreated_whenNoPhaseGroupEnabled` | Unit |
| AC-MD-30 | `SnapshotEncoderTest.sessionStats_appendsStatEntries`, `FillEventIntegrationTest.sessionStats_highLowVolume_updatedAfterFills` | Unit + Integration |
| AC-MD-31 | `BookChangeConsumerTest.drainPhaseChange_resetsSessionStatsOnOpenTransition`, `PhaseChangeIntegrationTest.sessionStats_resetOnSessionOpen` | Unit + Integration |
| AC-MD-32 | `DepthCacheEntryTest.updateFromFill_updatesSessionStatsHighLow`, `FillEventIntegrationTest.sessionStats_openPx_firstFillOnly` | Unit + Integration |
| AC-MD-33 | `BookChangeConsumerTest.drainPhaseChange_setsClosePxOnClosingAuctionTransition`, `PhaseChangeIntegrationTest.sessionStats_closePx_setOnClosingAuctionEnd` | Unit + Integration |
| AC-MD-34 | `SnapshotEncoderTest.sessionStats_zeroEntriesOmitted`, `DepthCacheEntryTest.zeroPrice_entriesOmittedFlag` | Unit |
| AC-MD-35 | `FieldGroupCompositionTest.sessionStatsSharesFillQueue_withLastTrade`, `FieldGroupCompositionTest.sessionStatsSharesPhaseQueue_withTradingStatus` | Unit |
| AC-MD-36 | `BookChangeConsumerTest.sinkQueueOffer_afterEachEncode` | Unit |
| AC-MD-37 | `BookChangeConsumerTest.sinkQueueFull_dropsPoint_incrementsCounter`, `SinkThreadTest.queueFull_dropsPoint_incrementsCounter` | Unit |
| AC-MD-38 | `SinkThreadTest.drainsQueueAndDelegatesToBatchingSink` | Unit |
| AC-MD-39 | `BatchingTimeSeriesSinkTest.flushOnBatchSizeThreshold` | Unit |
| AC-MD-40 | `BatchingTimeSeriesSinkTest.flushOnTimeThreshold` | Unit |
| AC-MD-41 | `BookChangeConsumerTest.sinkDisabled_noQueueOffer`, `SinkThreadTest.sinkDisabled_noQueueCreated_noThreadCreated` | Unit |
| AC-MD-42 | `QuestDbTimeSeriesSinkTest.write_andQuery_roundTrip` | Unit (embedded) |
| AC-MD-43 | `TimescaleDbTimeSeriesSinkTest.*` | Integration (Testcontainers) |
| AC-MD-44 | `InfluxDbTimeSeriesSinkTest.*` | Integration (Testcontainers) |
| AC-MD-45 | `QuestDbTimeSeriesSinkTest.onlySinkModuleOnClasspath_instantiated` | Unit |
| AC-MD-46 | `QuestDbTimeSeriesSinkTest.fieldMapping_allFieldGroups` | Unit (embedded) |
| AC-MD-47 | `RelayConsumerReadyStateTest.dumpBroadcast_coversAllInstruments`, `RelayIntegrationTest.relay_receivesDumpSequence_populatesLocalCache` | Unit + Integration |
| AC-MD-48 | `RelayChannelFramingTest.relayUpdatesLocalCache_forDumpEntryFrames`, `RelayIntegrationTest.relay_snapshotFrame_updatesLocalCache` | Unit + Integration |
| AC-MD-49 | `RelayChannelFramingTest.*` | Unit |
| AC-MD-50 | `MarketDataAcceptorLimitsTest.maxSubscriptionsPerSession_exceeded_sendsReject`, `MarketDataAcceptorLimitsTest.maxSubscriptionsPerSession_existingSubscriptionsUnaffected` | Unit |
| AC-MD-51 | `MarketDataAcceptorLimitsTest.maxSymbolsPerRequest_exceeded_sendsReject_noSubscriptionsCreated` | Unit |
| AC-MD-52 | `MarketDataAcceptorTest.haltedInstrument_subscriptionAccepted` | Unit |
| AC-MD-53 | `MarketDataAcceptorTest.haltedInstrument_withTradingStatus_snapshotIncludesStatus` | Unit |
| AC-MD-54 | `BookChangedBufferPoolTest.poolExhausted_depthCacheNotUpdated` | Unit |
| AC-MD-55 | `MarketDataConfigValidatorTest.tradingStatusAbsent_emitsWarn_notFatal` | Unit |
| AC-MD-56 | `MarketDataConfigValidatorTest.tradingStatusPresent_noWarn` | Unit |
| AC-MD-57 | `IoThreadCoalescingTest.ioThreadCrash_logsAndIncrementsCounter`, `IoThreadCoalescingTest.ioThreadCrash_remainingThreadsUnaffected` | Unit |

---

## Test Configuration

### Topology A configuration for all tests

All unit and integration tests use Topology A (`SINGLE_PROCESS`, `InProcessTransport`, no Chronicle Queue, no persistence). No Docker required except for `market-sink-timescaledb` and `market-sink-influxdb` test modules.

```yaml
# test application.yml (market-marketdata test resources)
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  market-data:
    port: 0          # OS-assigned; prevents port conflicts between tests
    depth: 5
    pool-size: 4
    queue-capacity: 16
    io-threads: 2
    fields: [DEPTH, ORDER_COUNT, LAST_TRADE, TRADING_STATUS, SESSION_STATS]
    sink:
      enabled: false
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: MD_CLIENT1
      cancel-on-disconnect: false
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: MD_CLIENT2
      cancel-on-disconnect: false
      allowed-instruments: "*"
```

### JMH configuration

Benchmarks run from `market-matching` and `market-marketdata` after `mvn package`:

```bash
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10 \
  -rff results.json -rf json
java -jar market-marketdata/target/benchmarks.jar -f 1 -wi 5 -i 10 \
  -rff results-md.json -rf json
```

Allocation profiling during benchmark development:

```bash
java -jar market-marketdata/target/benchmarks.jar \
  SnapshotEncodeBenchmark -prof gc -f 1 -wi 3 -i 5
```

### Test tagging

Tests are tagged using JUnit 5 `@Tag`:

| Tag | Meaning |
|-----|---------|
| `@Tag("unit")` | No external process or I/O; runs in every build |
| `@Tag("integration")` | Topology A in-process; no Docker; runs in every build |
| `@Tag("docker")` | Requires Docker daemon; applies to `TimescaleDbTimeSeriesSinkTest` and `InfluxDbTimeSeriesSinkTest` |
| `@Tag("relay")` | Relay-topology scenarios; may be excluded from minimal CI profiles |

Maven Surefire exclusion example for non-Docker CI:

```xml
<configuration>
  <excludedGroups>docker</excludedGroups>
</configuration>
```

---

## Gaps and Risks

| Gap / Risk | Severity | Notes |
|-----------|----------|-------|
| **RFQ fill event queue type selection** (`SpscArrayQueue` vs `MpscArrayQueue`): the queue type changes depending on whether `market.rfq.enabled` is true. The test configuration above uses `sink.enabled=false` and no RFQ. A separate test configuration variant with `rfq.enabled=true` is needed to cover the `MpscArrayQueue` path and verify the `LAST_TRADE`/`SESSION_STATS` integration with RFQ trade prints. | Medium | Requires Feature 011 (RFQ engine) to be implemented; tests blocked until then |
| **Relay channel implementations** (`ChronicleRelayChannel`, `TcpRelayChannel`) are not unit-tested above. `FakeRelayChannel` is used as a test double for all relay producer/consumer tests. Chronicle Queue and TCP integration tests for the relay channel are a Feature 009 (Persistence) and Topology B/C concern beyond Topology A scope here. | Medium | Relay channel integration tests should be added when Topology B/C relay is implemented |
| **JMM happens-before: `IoDispatcher` → `IoThread` volatile signal chain** is partially validated by `IoDispatcherTest.dispatch_signalsIoThreadsAfterAllCopies` (via Mockito `InOrder`), but true memory ordering correctness can only be verified by a concurrency stress test (e.g., jcstress). A jcstress test for the slot-write → signal → slot-read chain is recommended before production deployment. | High | Add jcstress harness as a separate CI job; not part of regular JUnit test suite |
| **Pool exhaustion under concurrent matching threads**: `BookChangedBufferPool` is SPSC; there is exactly one matching thread per instrument. Tests use single-threaded scenarios. If the threading model ever changes (e.g., a pool shared between two processors), the pool protocol tests would need revisiting. | Low | Document assumption in test comments; add an assertion that `BookChangedBufferPool` is single-threaded per instrument |
| **Sink retention-days enforcement** (AC not present, but `sink.retention-days` config exists): QuestDB TTL, TimescaleDB retention policy, and InfluxDB bucket retention are not covered by any test above. These are database-specific behaviours and likely require long-running time simulation. | Low | Deferred; annotate as a known gap in `QuestDbTimeSeriesSinkTest` |
| **Relay pre-ready queue size enforcement**: `relay.pre-ready-queue-capacity` default is 64; the test `MarketDataAcceptorTest.relayNotReady_queueFull_sendsReject` must configure a capacity of 2 to make the test deterministic without flooding the queue. Document this in the fixture configuration. | Low | Test-configuration note; no implementation gap |
| **`RptSeq` gap detection by subscribers**: Requirements state that RptSeq discontinuity signals dropped events. There is no test verifying that the per-instrument sequence number actually increments monotonically in the encoded body across multiple book changes and is not reset on re-encode. `SnapshotEncoderTest.rptSeq_incrementsPerEncode` covers single-encoder state; a multi-event integration test is needed to verify monotonicity across the full publish path. | Low | Add to `MarketDataIntegrationTest` as `rptSeq_monotonicallyIncreasing_acrossBookChanges` |
| **`market.data.io.thread.crashes` counter availability in tests**: `IoThreadCoalescingTest.ioThreadCrash_logsAndIncrementsCounter` requires an Agrona `CountersManager` to be pre-allocated and injected. Tests must construct `CountersManager` with sufficient buffer size for all counter slots; otherwise the counter allocation in `MetricsConfiguration` will fail silently. Use `MarketDataConfigFixture` to provide a correctly sized `CountersManager` in affected tests. | Low | Fix during test implementation |
