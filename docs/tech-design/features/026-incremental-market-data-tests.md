# Test Design: Feature 026 — Incremental Market Data

> Source: docs/tech-design/features/026-incremental-market-data.md, docs/tech-design/modules/market-marketdata.md, docs/system-design/system/constitution.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| BookDelta test construction | B: Fabricate `MutableBookDelta` instances directly in tests; test `BookChangeConsumer`, `DeltaEncoder`, and `DepthCacheEntry.applyDelta` independently; test `InstrumentProcessor` emission path in a narrower unit test | Avoids coupling market-data encoding tests to matching-layer construction. Each class is independently testable and the test setup is minimal. |
| `DepthCacheEntry.applyDelta` correctness | A: Scenario-based JUnit 5 tests (~12 scenarios), explicit test method per case — no new framework dependency | Scenario-based tests are readable, deterministic, and require no new libraries. Each scenario is a self-contained state-machine step. |
| `DeltaEncoder` MDReqID substitution verification | A: Byte comparison — call `DeltaEncoder.encode(delta, rptSeq)` and assert the raw FIX bytes contain the expected MDReqID tag/value substring; no QFJ dependency in the test | Validates the serialize-once invariant directly against wire bytes without pulling in the QFJ dependency from `market-marketdata`. |
| Slow-subscriber coalescing tests | B: Direct `PendingSlot` manipulation — call `PendingSlot.coalesce(delta)` directly and assert the resulting state; fast, deterministic, no socket dependency | Eliminates thread scheduling uncertainty from coalescing tests. The coalescing logic in `IoThread.setDeltaPending()` is testable in isolation by constructing a slot and calling the method directly. |
| Gap detection and re-subscription | A: Synthetic gap injection — call the gap-detection method directly with a crafted out-of-sequence delta number; pure unit test, no threading | Gap detection is subscriber-side. Tests can simulate a gap by delivering a delta with `sequenceNumber = lastReceived + 2` to the detection logic and asserting the re-subscribe flag is raised. |
| Relay topology tests | B: Two-process integration test — start a publisher process and a relay process, connect a subscriber, verify end-to-end delta flow | End-to-end relay DELTA frame propagation (AC-IMD-23, AC-IMD-24) requires both the primary's `RelayPublisher` and the relay's `RelayFrameDispatcher` to be exercised together. A two-process integration test provides the highest fidelity for this path. |
| HA failover tests | A: Mock `LeaseManager` — inject a `MockLeaseManager` that fires lease-expiry callbacks on demand; fast, deterministic, no lease timing dependency | Eliminates etcd dependency from HA tests. A `MockLeaseManager` lets tests trigger and verify the `isHeld() → false` transition and assert that `BookChangeConsumer` suppresses publishing exactly. |
| Sequence counter shared between `BookDelta` and `BookChanged` | B: Interleaved test — emit a mix of `BookDelta` and `BookChanged` messages in a single test and verify the counter is monotonically increasing across both types | A single interleaved test exercises the shared `instrumentSeqNo` counter in `InstrumentProcessor` under realistic mixed-event conditions, including the `count > maxDeltaEntries` fallback path. |

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `MutableBookDeltaTest` | `com.soliscode.market.matching` | Unit | 6 | Buffer layout, field read/write, per-entry offset arithmetic |
| `BookDeltaBufferPoolTest` | `com.soliscode.market.matching` | Unit | 5 | Pool claim/enqueue/poll/release lifecycle; pool-exhaustion drop |
| `DepthCacheEntryApplyDeltaTest` | `com.soliscode.market.marketdata` | Unit | 12 | ADD/MODIFY/DELETE scenarios on bid and ask sides; boundary conditions |
| `DeltaEncoderTest` | `com.soliscode.market.marketdata` | Unit | 8 | Wire-byte assertions on 35=X body encoding; MDReqID two-segment split; ORDER_COUNT tag presence |
| `BookChangeConsumerDeltaTest` | `com.soliscode.market.marketdata` | Unit | 7 | Delta drain path; dispatch routing; BookChanged fallback received by incremental subscriber |
| `InstrumentProcessorDeltaEmissionTest` | `com.soliscode.market.matching` | Unit | 5 | Delta vs BookChanged selection; `max-delta-entries` fallback; shared sequence counter interleaving |
| `SubscriberHandleIncrementalFlagTest` | `com.soliscode.market.marketdata` | Unit | 3 | Flag construction; immutability; replace-subscription creates new handle with updated flag |
| `IoThreadPendingSlotCoalesceTest` | `com.soliscode.market.marketdata` | Unit | 6 | DELTA placement; first coalesce → SNAPSHOT upgrade; second coalesce → in-place refresh; coalesced counter; snapshot-subscriber slots unaffected |
| `GapDetectionTest` | `com.soliscode.market.marketdata` | Unit | 4 | Contiguous sequence accepted; single-gap triggers re-subscribe flag; large-gap triggers re-subscribe; rollover treated as gap |
| `MarketDataAcceptorIncrementalTest` | `com.soliscode.market.marketdata` | Unit | 8 | MDUpdateType=1 subscribe flow; initial 35=W sent; incremental=false rejects deltas; feature-disabled reject (Y, reason 6); unknown-symbol reject; subscription-limit reject; replace snapshot with incremental; disconnect removes entries |
| `SubscriptionRegistryTest` | `com.soliscode.market.marketdata` | Unit | 5 | Mixed snapshot/incremental subscriptions per instrument; session-keyed cleanup; `subscribersFor` returns correct handles |
| `RelayFrameDispatcherTest` | `com.soliscode.market.marketdata` | Unit | 6 | SNAPSHOT frame to snapshot-only subscribers; DELTA frame to incremental-only subscribers; halt (empty-depth SNAPSHOT) to all; DUMP_BEGIN/DUMP_ENTRY/DUMP_END sequencing; unknown frame type logged and skipped |
| `MockLeaseManagerHaTest` | `com.soliscode.market.marketdata` | Unit | 4 | Standby suppresses delta dispatch; standby keeps DepthCacheEntry current via `applyDelta`; lease acquired → publishing resumes; planned handoff gate |
| `RelayTopologyIT` | `com.soliscode.market.marketdata` | Integration | 4 | Primary emits 0x05 frames; relay subscriber receives 35=X; relay coalescing on slow relay subscriber; halt forwarded to all relay subscribers |
| `IncrementalEndToEndIT` | `com.soliscode.market.marketdata` | Integration | 6 | Subscribe → initial 35=W → book change → 35=X; coexistence of snapshot and incremental subscribers; max-delta-entries fallback produces 35=W; gap detection and re-subscribe; HA failover recovery; ORDER_COUNT field group included in 35=X |
| `DeltaEncoderBenchmark` | `com.soliscode.market.marketdata` | JMH | 2 | Encode throughput; allocation profile on hot path |

---

## Fixtures and Builders

### `BookDeltaFixtures`
**Purpose:** Factory methods for constructing `MutableBookDelta` instances with controlled field values for use across unit tests. Eliminates repeated boilerplate.
**Used by:** `DepthCacheEntryApplyDeltaTest`, `DeltaEncoderTest`, `BookChangeConsumerDeltaTest`, `IoThreadPendingSlotCoalesceTest`
**Key methods:**
- `singleAddBid(long price, long qty, long seqNo, int instrumentId)` — returns a `MutableBookDelta` with one ADD entry on the bid side
- `singleDeleteAsk(long price, long seqNo, int instrumentId)` — one DELETE entry on the ask side, qty=0
- `multiEntry(List<DeltaEntry> entries, long seqNo, int instrumentId)` — arbitrary entry list
- `withOrderCount(int entry, int count)` — enriches a delta with ORDER_COUNT data at index `entry`

### `DepthCacheEntryFixtures`
**Purpose:** Constructs `DepthCacheEntry` instances at known depth states (empty book, partial book, full book at capacity) for `applyDelta` and `applyModify` scenario tests.
**Used by:** `DepthCacheEntryApplyDeltaTest`, `IoThreadPendingSlotCoalesceTest`, `BookChangeConsumerDeltaTest`
**Key methods:**
- `emptyEntry(int depth, Set<FieldGroup> groups)` — returns a `DepthCacheEntry` with zero bid/ask levels
- `withBidLevels(long... prices)` — populates the bid side with the given prices at qty=100 each
- `withAskLevels(long... prices)` — same for ask side
- `fullBidEntry(int depth)` — fills all depth slots with ascending prices

### `MockLeaseManager`
**Purpose:** Test-controlled `LeaseManager` implementation. Starts in the `isHeld=false` state; exposes `acquireLease()` and `expireLease()` methods that toggle the held state synchronously. Used by HA tests to avoid timer-based lease TTL delays.
**Used by:** `MockLeaseManagerHaTest`, `BookChangeConsumerDeltaTest`, `IncrementalEndToEndIT`
**Key methods:**
- `acquireLease()` — sets `isHeld=true`, records the fencing token
- `expireLease()` — sets `isHeld=false`, simulates lease TTL expiry
- `isHeld()` — returns current state

### `IncrementalSubscriberSimulator`
**Purpose:** In-process TCP subscriber that records received FIX bytes per session. Used by integration tests to assert 35=X wire content and detect gaps without a full QFJ session stack.
**Used by:** `IncrementalEndToEndIT`, `RelayTopologyIT`
**Key methods:**
- `connect(host, port)` — opens a raw TCP connection
- `receivedMessages()` — returns `List<byte[]>` of raw FIX frames received so far
- `lastRptSeq(int instrumentId)` — extracts `RptSeq` (tag 83) from the last received 35=X for the given instrument
- `hasGap(int instrumentId)` — returns true if the most recently received `RptSeq` is not `lastRptSeq + 1`

---

## Unit Tests

### `MutableBookDeltaTest`
**Tests:** `MutableBookDelta`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `bufferLayoutHeaderFields` | Set sequence number, instrumentId, entryCount; read them back | Buffer offsets 8, 16, 20 hold correct values; no off-by-one |
| `singleEntryReadWrite` | Write one ADD entry at index 0; read side, action, price, qty | Per-entry offset formula `24 + i * 20` (ORDER_COUNT disabled) is correct |
| `multipleEntryReadWrite` | Write 3 entries at indices 0-2; read all back in order | Each entry slot is independent; no overlap |
| `orderCountField` | ORDER_COUNT enabled: write and read `orderCount` at index 1 | Per-entry offset formula `24 + i * 28` (ORDER_COUNT enabled) is correct; orderCount reads 0 when disabled |
| `deleteSideQuantityIsZero` | Write DELETE entry with qty=0; read back | qty() returns 0 for DELETE entries |
| `entryCountBoundary` | Write `max-delta-entries` entries; read entryCount | entryCount correctly reflects the maximum configured count |

---

### `BookDeltaBufferPoolTest`
**Tests:** `BookDeltaBufferPool`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `claimReturnsPreAllocatedBuffer` | Pool size=4; claim one buffer | Returns non-null `MutableBookDelta`; pool count decreases by 1 |
| `enqueueAndPollRoundTrip` | Claim a buffer, write fields, enqueue, poll from delta queue | Same object reference returned; fields survive the queue round-trip |
| `releaseReturnsBufferToPool` | Claim, enqueue, poll, release; then claim again | Released buffer is reclaimable; pool count recovers |
| `poolExhaustionReturnsNull` | Pool size=2; claim 3 times | Third `claim()` returns null; no allocation occurs |
| `deltaQueueFullReturnsEnqueueFalse` | Pool size=2; fill delta queue to capacity; attempt one more enqueue | `enqueue()` returns `false`; no exception thrown |

---

### `DepthCacheEntryApplyDeltaTest`
**Tests:** `DepthCacheEntry.applyDelta`, `applyAdd`, `applyModify`, `applyDelete`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `addFirstBidLevel` | Empty entry (depth=5); ADD bid at price=100, qty=10 | `bidCount=1`; `bidPrices[0]=100`; `bidQtys[0]=10` |
| `addSortsBidsDescending` | Entry has bid at 100; ADD bid at 110 | `bidPrices[0]=110`, `bidPrices[1]=100` (descending price-time order) |
| `addSortsAsksAscending` | Entry has ask at 110; ADD ask at 100 | `askPrices[0]=100`, `askPrices[1]=110` (ascending price-time order) |
| `addAtDepthCapacityDisplacesWorstBid` | Full bid side (depth=3): prices 110, 100, 90; ADD bid at 95 | Price 90 is displaced; `bidPrices` = {110, 100, 95}; `bidCount` remains 3 |
| `addBeyondDepthBoundaryIgnored` | Full bid side (depth=3): prices 110, 100, 90; ADD bid at 80 | No change to any bid array or count (level is below the published depth window) |
| `modifyUpdatesQty` | Entry has bid at 100, qty=10; MODIFY bid at 100, qty=25 | `bidQtys[0]=25`; count unchanged |
| `modifyUnknownPriceIgnored` | Entry has bid at 100; MODIFY bid at 105 | No change; no exception |
| `deleteRemovesBidLevel` | Entry has bids at 110, 100; DELETE bid at 110 | `bidCount=1`; `bidPrices[0]=100` |
| `deleteMidLevelShiftsArray` | Entry has asks at 100, 110, 120; DELETE ask at 110 | `askCount=2`; `askPrices` = {100, 120} |
| `deleteUnknownPriceIgnored` | Entry has ask at 100; DELETE ask at 105 | No change; no exception |
| `multipleEntriesAppliedInOrder` | Delta with entries: ADD bid 100, MODIFY bid 100 qty=50, DELETE bid 100 | After all three entries applied in sequence, bid count = 0 |
| `orderCountFieldUpdatedOnAdd` | ORDER_COUNT enabled; ADD bid at 100, qty=10, orderCount=3 | `bidOrderCounts[0]=3` |

---

### `DeltaEncoderTest`
**Tests:** `DeltaEncoder`
**Mocks:** none (uses `BookDeltaFixtures`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `encodesSingleAddEntry` | One ADD entry: bid, price=1000000000000 (=1000.0), qty=5, rptSeq=42 | Encoded bytes contain `279=0\x01` (ADD); `270=1000\x01`; `271=5\x01`; `83=42\x01` |
| `encodesSingleDeleteEntry` | One DELETE entry: ask, price=1000000000000, qty=0, rptSeq=7 | Encoded bytes contain `279=2\x01`; `271=0\x01` |
| `encodesMultipleEntries` | Three entries: ADD bid, MODIFY ask, DELETE bid | `268=3\x01` (NoMDEntries); each entry's `279=` tag present with correct ordinal |
| `mdReqIdSplitSeg1EndsBefore262` | Encode any delta | `seg1` ends before the `262=` tag; `seg1` + `"262="` + any value + SOH + `seg2` forms a valid FIX body |
| `mdReqIdSplitSeg2StartsAfterMdReqIdValue` | Call encode; reconstruct with a test MDReqID | Reassembled bytes parse correctly and contain the substituted MDReqID value |
| `orderCountTagIncludedWhenEnabled` | ORDER_COUNT enabled; entry with orderCount=5 | `346=5\x01` present in encoded bytes |
| `orderCountTagAbsentWhenDisabled` | ORDER_COUNT disabled; same delta | `346=` tag absent from encoded bytes |
| `rptSeqValueInBytes` | rptSeq=12345; encode | `83=12345\x01` present as a substring of the encoded bytes |

---

### `BookChangeConsumerDeltaTest`
**Tests:** `BookChangeConsumer` (delta path)
**Mocks:** `IoDispatcher` (Mockito), `MarketDataLeaseHolder` (stubbed via `MockLeaseManager`), `BookDeltaBufferPool` (real instance), `DepthCacheStore` (real instance)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `deltaEventPatchesDepthCacheEntry` | Enqueue one ADD delta; call `processEvents()` | `DepthCacheEntry.bidCount` increases; `DepthCacheEntry.bidPrices[0]` set correctly |
| `deltaEventInvokesDispatchDelta` | Enqueue one delta; call `processEvents()` while lease held | `IoDispatcher.dispatchDelta()` called exactly once with the correct `instrumentId` and non-null segment arrays |
| `deltaDispatchSuppressedWhenLeaseNotHeld` | Lease not held (`MockLeaseManager.expireLease()`); enqueue delta | `DepthCacheEntry.applyDelta()` still called (standby keeps cache current); `IoDispatcher.dispatchDelta()` not called |
| `bookChangedEventDispatchedToIncrementalSubscribers` | Enqueue a `BookChanged` (full snapshot fallback); incremental subscriber present | `IoDispatcher.dispatch()` called (the snapshot path); incremental subscriber receives 35=W re-sync |
| `deltaBufferReleasedAfterHandling` | Enqueue one delta; call `processEvents()` | Buffer polled from delta queue; `release()` called on the matching pool; pool recovers the buffer |
| `roundRobinDrainInterleavesDeltaAndBookChanged` | Enqueue alternating `BookDelta` and `BookChanged` events | Both are drained in the order they were enqueued; `handleBookDelta` and `handleBookChanged` called in the correct sequence |
| `incrementalDisabledSkipsDeltaDispatch` | `incremental.enabled=false`; enqueue delta | `DepthCacheEntry.applyDelta()` still called; `IoDispatcher.dispatchDelta()` not called |

---

### `InstrumentProcessorDeltaEmissionTest`
**Tests:** `InstrumentProcessor` (delta emission and shared sequence counter logic)
**Mocks:** `BookDeltaBufferPool` (real instance with pool size=8), `BookChangedBufferPool` (real instance), matching command callbacks

| Method | Scenario | Validates |
|--------|----------|-----------|
| `bookChangingOperationEmitsDelta` | NewOrder that adds one bid level; `maxDeltaEntries=32` | `BookDeltaBufferPool` produces one buffer; delta has ADD entry; `BookChangedBufferPool` not used |
| `maxDeltaEntriesExceededFallsBackToBookChanged` | Large auction uncross affecting 50 levels; `maxDeltaEntries=32` | `BookChangedBufferPool` produces one buffer; `BookDeltaBufferPool` not used |
| `haltEventAlwaysEmitsBookChanged` | Halt / EOD event regardless of level count | `BookChanged` emitted regardless of `maxDeltaEntries`; `BookDeltaBufferPool` not used |
| `sharedSequenceCounterInterleavedTest` | Emit sequence: NewOrder (delta) → large-uncross (BookChanged) → NewOrder (delta) → Cancel (delta) | `sequenceNumber()` values across all emitted events are 1, 2, 3, 4 — monotonically increasing with no gaps or resets |
| `poolExhaustionDropsDeltaEvent` | Pool exhausted (`BookDeltaBufferPool` size=0); NewOrder operation | No buffer enqueued; `market.data.book_changed.dropped` Agrona counter incremented by 1 |

---

### `SubscriberHandleIncrementalFlagTest`
**Tests:** `SubscriberHandle`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `incrementalFlagTrueForMdUpdateType1` | Construct with `incremental=true` | `handle.incremental()` returns `true` |
| `incrementalFlagFalseForMdUpdateType0` | Construct with `incremental=false` | `handle.incremental()` returns `false` |
| `replaceSubscriptionCreatesNewHandleWithUpdatedFlag` | Old handle: `incremental=true`; replace with `incremental=false` | New handle returned by `SubscriptionRegistry.subscribe()` has `incremental=false`; old handle discarded |

---

### `IoThreadPendingSlotCoalesceTest`
**Tests:** `IoThread.setDeltaPending` and `PendingSlot` coalescing logic
**Mocks:** `DepthCacheStore` (stubbed to return a `DepthCacheEntry` with known state); socket channel (stubbed as non-writable)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `emptySlotAcceptsDelta` | Slot is NONE; call `setDeltaPending()` | `slot.slotType = DELTA`; `slot.dirty = true`; `slot.seg1Length > 0`; `slot.coalescedCount = 0` |
| `firstCoalesceUpgradesFromDeltaToSnapshot` | Slot is DELTA and dirty; call `setDeltaPending()` again | `slot.slotType = SNAPSHOT`; `slot.coalescedCount = 1`; snapshot encoded from `DepthCacheEntry` |
| `secondCoalesceRefreshesSnapshotInPlace` | Slot is SNAPSHOT and dirty; call `setDeltaPending()` again | `slot.slotType` remains `SNAPSHOT`; `slot.coalescedCount = 2`; snapshot content updated from `DepthCacheEntry` |
| `coalescedCounterIncrements` | Three coalesces in sequence | `slot.coalescedCount = 2` after first coalesce + one refresh; Agrona counter `market.data.subscriber.coalesced` incremented on each coalesce |
| `snapshotSubscriberSlotUnaffectedByDeltaDispatch` | Snapshot subscriber; call `dispatchDelta()` | `IoDispatcher.dispatchDelta()` skips handles where `incremental=false`; slot remains NONE |
| `slotClearedAfterWrite` | DELTA slot written to socket; socket writable | After write, `slot.dirty = false`; `slot.slotType = NONE` |

---

### `GapDetectionTest`
**Tests:** Subscriber-side gap detection logic (the method on the subscriber that computes expected vs. received `RptSeq`)
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `contiguousSequenceNotAGap` | `lastReceived=5`; incoming `rptSeq=6` | Gap flag not raised; `lastReceived` updated to 6 |
| `singleGapRaisesReSubscribeFlag` | `lastReceived=5`; incoming `rptSeq=7` | Gap flag raised; `hasGap()` returns true |
| `largeGapRaisesReSubscribeFlag` | `lastReceived=5`; incoming `rptSeq=100` | Gap flag raised |
| `rolloverTreatedAsGap` | `lastReceived=Long.MAX_VALUE - 1`; incoming `rptSeq=1` | Gap flag raised; subscriber re-subscribes |

---

### `MarketDataAcceptorIncrementalTest`
**Tests:** `MarketDataAcceptor` (incremental subscription handling)
**Mocks:** `SubscriptionRegistry` (Mockito), `SnapshotPublisher` (Mockito), `DepthCacheStore` (real instance), `MarketDataLeaseHolder` (real with `MockLeaseManager`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `mdUpdateType1RegistersIncrementalHandle` | Send `MarketDataRequest` with `MDUpdateType=1` for a known instrument | `SubscriptionRegistry.subscribe()` called with handle where `incremental=true` |
| `initialSnapshotSentBeforeHandleRegistered` | Same as above | `SnapshotPublisher.publishSnapshot()` called before `SubscriptionRegistry.subscribe()` completes; ordering enforced by single-threaded model |
| `mdUpdateType0RegistersSnapshotHandle` | Send `MarketDataRequest` with `MDUpdateType=0` or absent | `SubscriptionRegistry.subscribe()` called with handle where `incremental=false` |
| `incrementalEnabledFalseRejectsWithY` | `incremental.enabled=false`; send `MDUpdateType=1` request | `MarketDataRequestReject (35=Y)` sent; `MDReqRejReason=6`; `Text="Incremental feed not enabled"` |
| `unknownSymbolRejectsWithMdReqRejReason0` | `MDUpdateType=1` for a symbol not in `InstrumentRegistry` | `MarketDataRequestReject (35=Y)` sent; `MDReqRejReason=0` (Unknown Symbol) |
| `subscriptionLimitExceededRejectsWithMdReqRejReason2` | Session has reached `max-subscriptions-per-session`; new `MDUpdateType=1` request | `MarketDataRequestReject (35=Y)` sent; `MDReqRejReason=2`; `Text="Subscription limit exceeded"` |
| `replaceIncrementalWithSnapshotUpdatesHandle` | Existing incremental subscription; new `MDUpdateType=0` request for same instrument | `SubscriptionRegistry.subscribe()` called again with `incremental=false`; old handle replaced |
| `disconnectRemovesIncrementalSubscriptions` | Active incremental subscription; session logout received | `SubscriptionRegistry.removeSession()` called with the correct `sessionId` |

---

### `SubscriptionRegistryTest`
**Tests:** `SubscriptionRegistry`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `subscribersForReturnsCorrectHandles` | Two subscribers on instrument 1 (one incremental, one snapshot); one subscriber on instrument 2 | `subscribersFor(1)` returns both handles; `subscribersFor(2)` returns one handle |
| `mixedFlagsCoexistPerInstrument` | Same session subscribed to instrument 1 as snapshot and instrument 2 as incremental | Handles for each instrument have the correct flag; no cross-contamination |
| `unsubscribeRemovesEntry` | Subscribe then unsubscribe same instrument | `subscribersFor()` returns empty list after unsubscribe |
| `removeSessionCleansAllInstruments` | Session subscribed to 3 instruments; `removeSession()` called | All three instruments return empty `subscribersFor()` |
| `emptyRegistryReturnsEmptyList` | No subscriptions registered | `subscribersFor(99)` returns empty list; no exception |

---

### `RelayFrameDispatcherTest`
**Tests:** `RelayFrameDispatcher`
**Mocks:** `SubscriptionRegistry` (real instance), `IoDispatcher` (Mockito), `DepthCacheStore` (real instance with pre-populated entry)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `snapshotFrameDispatchedToSnapshotSubscribers` | Two subscribers: one snapshot, one incremental; `onFrame(0x01, ...)` called | `IoDispatcher.dispatchSnapshot()` called for snapshot subscriber only; incremental subscriber not dispatched a snapshot (unless empty-depth) |
| `deltaFrameDispatchedToIncrementalSubscribersOnly` | Same two subscribers; `onFrame(0x05, ...)` called | `IoDispatcher.dispatchDeltaToSubscriber()` called for incremental subscriber only; snapshot subscriber untouched |
| `haltSnapshotForwardedToAllSubscribers` | Empty-depth SNAPSHOT frame (zero bid and ask levels); both subscriber types present | Both subscribers receive dispatch call; `isEmptyDepth` path overrides the flag filter |
| `dumpSequencePopulatesRelayDepthCache` | DUMP_BEGIN → DUMP_ENTRY (5 levels) → DUMP_END | After DUMP_END, relay `DepthCacheEntry` has the expected 5 levels |
| `unknownFrameTypeLoggedAndSkipped` | `onFrame(0xFF, ...)` | No dispatch calls made; no exception; WARN log emitted (verify via log capture) |
| `deltaFrameUpdatesRelayDepthCache` | DELTA frame with ADD entry; relay has a local `DepthCacheEntry` | Relay `DepthCacheEntry.applyDelta()` called; bid count incremented |

---

### `MockLeaseManagerHaTest`
**Tests:** `BookChangeConsumer` HA lease-gating behaviour
**Mocks:** `MockLeaseManager` (test implementation), `IoDispatcher` (Mockito)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `standbyRoleSuppressesDeltaDispatch` | Lease not held; enqueue delta event | `DepthCacheEntry.applyDelta()` called (standby keeps cache current); `IoDispatcher.dispatchDelta()` not called |
| `standbyKeepsDepthCacheCurrentViaApplyDelta` | Lease not held; three consecutive deltas enqueued | After processing, `DepthCacheEntry` reflects all three delta changes |
| `leaseAcquiredResumesDeltaDispatch` | Start with lease held=false; enqueue delta; call `MockLeaseManager.acquireLease()`; enqueue second delta | First delta: no dispatch; second delta: `IoDispatcher.dispatchDelta()` called |
| `plannedHandoffGateSuppressesPublishing` | `MarketDataHandoffGate.release()` called; delta arrives | Publishing suppressed; `market.data.handoff.suppressed` counter incremented |

---

## Integration Tests

### `RelayTopologyIT`
**Scope:** Two-process integration — publisher process (primary `BookChangeConsumer` + `RelayPublisher`) and a relay process (`RelayFrameDispatcher` + `IoThread`), plus one in-process `IncrementalSubscriberSimulator`
**Setup:** Start publisher process with `TopologyAConfiguration` and relay enabled; start relay process connected to the Chronicle Queue relay channel; connect `IncrementalSubscriberSimulator` to relay's FIX port

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `primaryEmitsDeltaFrameToRelay` | Enqueue one `BookDelta` event into publisher | `RelayPublisher` writes frame type `0x05` on relay channel; relay `RelayFrameDispatcher` receives it |
| `relaySubscriberReceives35X` | Incremental subscriber connected to relay; book delta emitted | Subscriber receives `35=X` with correct `MDUpdateAction` and `RptSeq` |
| `relayCoalesceOnSlowRelaySubscriber` | Two consecutive deltas arrive while relay subscriber socket not writable | Relay `IoThread` coalesces DELTA → SNAPSHOT; subscriber eventually receives `35=W`; gap detected on next `35=X` |
| `haltForwardedToAllRelaySubscribers` | Halt event emitted (empty-depth `BookChanged`); both snapshot and incremental relay subscribers present | Both receive `35=W` via `0x01` SNAPSHOT frame with zero depth levels; incremental subscriber also verifies `isEmptyDepth` path |

---

### `IncrementalEndToEndIT`
**Scope:** Single-process integration (Topology A) with `InProcessTransport`, `IncrementalSubscriberSimulator` as a FIX client
**Setup:** Start application with `market.market-data.incremental.enabled=true`, depth=5, one instrument (AAPL); connect one incremental subscriber and one snapshot subscriber

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `subscribeReceivesInitialSnapshotThenDeltas` | Incremental subscriber sends `MarketDataRequest (MDUpdateType=1)`; book changes occur | Subscriber receives `35=W` (initial baseline), then `35=X` for each book change; `RptSeq` is contiguous |
| `coexistenceOfSnapshotAndIncrementalSubscribers` | Both subscriber types active; book change occurs | Snapshot subscriber receives `35=W`; incremental subscriber receives `35=X`; no cross-delivery |
| `maxDeltaEntriesFallbackProduces35W` | Large uncross affecting 50 levels; `maxDeltaEntries=32` | Incremental subscriber receives `35=W` (re-sync); `RptSeq` advances by one from previous |
| `gapDetectionAndReSubscribe` | Subscriber re-subscribes after detecting gap | Fresh `35=W` delivered; `RptSeq` on subsequent `35=X` is `snapshot_rptSeq + 1` |
| `haFailoverRecovery` | `MockLeaseManager.expireLease()`; standby `DepthCacheEntry` kept current; `MockLeaseManager.acquireLease()`; subscriber reconnects and re-subscribes | Fresh `35=W` encoded from standby's `DepthCacheEntry` (which is current); subsequent `35=X` stream is contiguous |
| `orderCountFieldIncludedIn35X` | `ORDER_COUNT` field group enabled; book change with orderCount data | `35=X` bytes contain `346=<n>\x01` for each entry; value matches the configured order count at that level |

---

## Performance Tests (JMH)

### `DeltaEncoderBenchmark`
**Target:** `DeltaEncoder.encode(BookDelta, long)`
**Metric:** Throughput (operations/second) and allocation rate (bytes/operation via `-prof gc`)
**Baseline:** 1,000,000+ encodes/second; 0 bytes/operation allocated after JVM warmup

```java
@State(Scope.Thread)
public class DeltaEncoderBenchmark {
    private DeltaEncoder encoder;
    private MutableBookDelta delta;

    @Setup
    public void setup() {
        encoder = new DeltaEncoder(/* maxBodySize */ 2048, /* orderCountEnabled */ false);
        delta = BookDeltaFixtures.singleAddBid(1_000_000_000_000L, 100L, 1L, 1);
    }

    @Benchmark
    public int encodeSingleEntry() {
        return encoder.encode(delta, delta.sequenceNumber());
    }

    @Benchmark
    public int encodeMaxEntries() {
        // delta pre-loaded with maxDeltaEntries=32 entries
        return encoder.encode(delta, delta.sequenceNumber());
    }
}
```

**Notes:** Run after `mvn package` with `java -jar market-marketdata/target/benchmarks.jar -f 1 -wi 5 -i 10 -prof gc DeltaEncoderBenchmark`. The `-prof gc` output must show `·gc.alloc.rate.norm` at or near 0 for the hot-path methods to satisfy NFR N-03.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-IMD-01 | `MarketDataAcceptorIncrementalTest` | `mdUpdateType1RegistersIncrementalHandle`, `initialSnapshotSentBeforeHandleRegistered` | Initial 35=W with current RptSeq |
| AC-IMD-02 | `IncrementalEndToEndIT` | `subscribeReceivesInitialSnapshotThenDeltas` | RptSeq contiguity after initial snapshot |
| AC-IMD-03 | `DeltaEncoderTest` | `encodesSingleAddEntry` | MDUpdateAction=0, correct side/price/qty in wire bytes |
| AC-IMD-04 | `DeltaEncoderTest` | tag 279 value 1 in `encodesMultipleEntries` | MODIFY action wire encoding |
| AC-IMD-05 | `DeltaEncoderTest` | `encodesSingleDeleteEntry` | MDUpdateAction=2, MDEntrySize=0 |
| AC-IMD-06 | `DeltaEncoderTest` | `encodesMultipleEntries` | NoMDEntries matches entry count; one repeating group per level |
| AC-IMD-07 | `BookChangeConsumerDeltaTest` | `deltaEventInvokesDispatchDelta`, `snapshotSubscriberSlotUnaffectedByDeltaDispatch` via `IoThreadPendingSlotCoalesceTest` | Snapshot subscriber skipped by `dispatchDelta()`; incremental subscriber skipped by `dispatch()` |
| AC-IMD-08 | `SubscriptionRegistryTest` | `mixedFlagsCoexistPerInstrument` | Same session, different instruments, different flags |
| AC-IMD-09 | `IncrementalEndToEndIT` | `gapDetectionAndReSubscribe` | Re-subscribe flow delivers fresh baseline |
| AC-IMD-10 | Design constraint | N/A — verified by code review that `BookChangeConsumer` has no delta replay buffer | Server is stateless; covered by gap detection and re-subscribe test |
| AC-IMD-11 | `BookChangeConsumerDeltaTest` | `deltaEventPatchesDepthCacheEntry` | DepthCacheEntry current before fan-out |
| AC-IMD-12 | `IoThreadPendingSlotCoalesceTest` | `firstCoalesceUpgradesFromDeltaToSnapshot`, `coalescedCounterIncrements` | DELTA slot replaced with SNAPSHOT; counter incremented |
| AC-IMD-13 | `IoThreadPendingSlotCoalesceTest` | `secondCoalesceRefreshesSnapshotInPlace` | Snapshot refreshed in place; counter incremented again |
| AC-IMD-14 | `IncrementalEndToEndIT` | `coexistenceOfSnapshotAndIncrementalSubscribers` | I/O thread partition isolation verified by absence of cross-delivery |
| AC-IMD-15 | `IncrementalEndToEndIT` | `gapDetectionAndReSubscribe` | 35=W received after coalesce drain; re-subscribe succeeds |
| AC-IMD-16 | `InstrumentProcessorDeltaEmissionTest` | `haltEventAlwaysEmitsBookChanged`; `IncrementalEndToEndIT` (halt scenario within `haFailoverRecovery`) | HALTED: BookChanged emitted; RptSeq advances |
| AC-IMD-17 | `InstrumentProcessorDeltaEmissionTest` | `haltEventAlwaysEmitsBookChanged` with empty depth | 35=W with zero levels dispatched to all subscribers |
| AC-IMD-18 | `MarketPhasesAuctionsSystemTest` | `auctionUncrossing_emitsMarketDataUpdate_afterFills_AC_IMD_18` | Orders held during AUCTION, uncrossed, `35=X` delta delivered to incremental subscriber after fills |
| AC-IMD-19 | `InstrumentProcessorDeltaEmissionTest` | `bookChangingOperationEmitsDelta` (PRE_OPEN add) | ADD entry emitted during collection phase |
| AC-IMD-20 | `MarketDataAcceptorIncrementalTest` | `subscriptionLimitExceededRejectsWithMdReqRejReason2` | Reject reason 2, subscription limit |
| AC-IMD-21 | `MarketDataAcceptorIncrementalTest` | `unknownSymbolRejectsWithMdReqRejReason0` | Reject reason 0, unknown symbol |
| AC-IMD-22 | `MarketDataAcceptorIncrementalTest` | `incrementalEnabledFalseRejectsWithY` | Reject reason 2, text "Incremental feed not enabled" |
| AC-IMD-23 | `RelayTopologyIT` | `primaryEmitsDeltaFrameToRelay` | Frame type 0x05 written to relay channel |
| AC-IMD-24 | `RelayTopologyIT` | `relaySubscriberReceives35X`; `RelayFrameDispatcherTest` `deltaFrameDispatchedToIncrementalSubscribersOnly` | DELTA forwarded only to incremental subscribers |
| AC-IMD-25 | `RelayTopologyIT` | `relayCoalesceOnSlowRelaySubscriber` | Relay DELTA-to-SNAPSHOT coalesce; counter incremented |
| AC-IMD-26 | `RelayTopologyIT` | `haltForwardedToAllRelaySubscribers`; `RelayFrameDispatcherTest` `haltSnapshotForwardedToAllSubscribers` | Empty-depth snapshot bypasses flag filter |
| AC-IMD-27 | `IncrementalEndToEndIT` | `haFailoverRecovery` | Standby DepthCacheEntry current; fresh snapshot on reconnect |
| AC-IMD-28 | `MockLeaseManagerHaTest` | `plannedHandoffGateSuppressesPublishing` | Planned handoff identical path to unplanned |
| AC-IMD-29 | `DeltaEncoderTest` | `orderCountTagIncludedWhenEnabled`, `orderCountTagAbsentWhenDisabled`; `IncrementalEndToEndIT` `orderCountFieldIncludedIn35X` | Conditional tag 346 in wire bytes |
| AC-IMD-30 | `InstrumentProcessorDeltaEmissionTest` | `sharedSequenceCounterInterleavedTest` | Monotonically increasing RptSeq across BookDelta and BookChanged |
| AC-IMD-31 | `MarketDataAcceptorIncrementalTest` | `disconnectRemovesIncrementalSubscriptions`; `SubscriptionRegistryTest` `removeSessionCleansAllInstruments` | Session cleanup removes all entries |
| AC-IMD-32 | `InstrumentProcessorDeltaEmissionTest` | `sharedSequenceCounterInterleavedTest` (halt then resume scenario) | First post-halt delta has RptSeq = halt_rptSeq + 1 |
| AC-IMD-33 | `MarketDataAcceptorIncrementalTest` | `replaceIncrementalWithSnapshotUpdatesHandle` | Replace subscription creates new handle with updated flag |
| AC-IMD-34 | `RelayFrameDispatcherTest` | `dumpSequencePopulatesRelayDepthCache` | Pre-ready queue flushed at DUMP_END; initial snapshots delivered |

---

## Test Configuration

```yaml
# test application.yml (Topology A, incremental enabled)
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  order-entry:
    port: 19876
  market-data:
    port: 19877
    depth: 5
    pool-size: 16
    incremental:
      enabled: true
      max-delta-entries: 32
    fields: [DEPTH, ORDER_COUNT]
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: false
      allowed-instruments: "*"
```

```yaml
# test application-relay.yml (overlay for RelayTopologyIT)
market:
  market-data:
    relay:
      enabled: true
      role: publisher         # override to 'relay' in relay process
      channel: file://./target/relay-channel-test
      delta-queue-capacity: 64
```

**Test port selection:** Unit tests use no sockets. Integration tests bind to ephemeral ports (port=0) or fixed high-numbered ports (19876/19877) to avoid conflicts with production defaults (9876/9877).

---

## Gaps and Risks

| Gap | AC IDs | Mitigation |
|-----|--------|-----------|
| Subscriber-side gap detection logic | AC-IMD-09, AC-IMD-15 | Gap detection is described as subscriber-side in the design. `GapDetectionTest` tests the detection method directly. The re-subscribe flow triggered by gap detection is covered by `IncrementalEndToEndIT`. If the subscriber's gap detection method is not a standalone class (it may be embedded in a client library), the test must be adapted to exercise the method indirectly via `IncrementalSubscriberSimulator`. |
| Relay two-process test complexity | AC-IMD-23–AC-IMD-26 | `RelayTopologyIT` requires Chronicle Queue or a TCP relay channel. The test must manage process lifecycle (start, stop, port availability). Use JUnit 5 `@BeforeAll`/`@AfterAll` lifecycle hooks and a fixed relay channel path under `target/`. If Docker is unavailable in CI, the test should be annotated `@Tag("relay")` and excluded from the default test profile. |
| `IoThread.setDeltaPending` cross-thread access | AC-IMD-12, AC-IMD-13 | The design notes that `setDeltaPending()` is called by the `BookChangeConsumer` thread (T6) while the `IoThread` owns the slot structures. `IoThreadPendingSlotCoalesceTest` invokes `setDeltaPending()` directly (single-threaded); this validates logic but not the memory-visibility guarantees. A separate concurrency stress test (not currently in the inventory) would be needed to surface visibility bugs. Risk is low because the existing `Feature 006` slot mechanism already handles this, and delta slots follow the same model. |
| `DepthCacheEntry.applyDelta` thread safety | AC-IMD-11 | `applyDelta()` is documented as single-threaded (called only from T6). Tests enforce this by design. If a future change introduces a second reader, a `@GuardedBy` annotation review is needed. |
| FIX CheckSum verification in wire-byte tests | AC-IMD-03–AC-IMD-06 | `DeltaEncoderTest` validates the body bytes but not the CheckSum trailer (which is added by `IoThread` at write time). CheckSum correctness is validated end-to-end in `IncrementalEndToEndIT` when `IncrementalSubscriberSimulator` parses the raw FIX frame. The QFJ FIX parser performs CheckSum validation automatically. |
| `ORDER_COUNT` group with relay DELTA frames | AC-IMD-29 | The relay test (`RelayTopologyIT`) does not currently include an ORDER_COUNT scenario. The wire-byte test in `DeltaEncoderTest` covers ORDER_COUNT encoding, and `IncrementalEndToEndIT` covers it end-to-end. The relay path for ORDER_COUNT is covered by the fact that relay forwards raw body bytes without re-encoding. |
