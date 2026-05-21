# Test Design: Feature 012 — Matching HA

> Source: docs/system-design/features/012-matching-ha/requirements.md, docs/system-design/features/012-matching-ha/design.md, docs/tech-design/features/012-matching-ha.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test class | Module | Category | ACs covered |
|---|---|---|---|
| `InMemoryLeaseManagerTest` | `market-matching` | Unit | AC-HA-01, AC-HA-02 |
| `EtcdLeaseManagerTest` | `market-matching` | Unit | AC-HA-01, AC-HA-02, AC-RU-06 |
| `LeaseHolderTest` | `market-matching` | Unit | AC-HA-01, AC-HA-02, AC-RU-06 |
| `StopListTriggeredPendingTest` | `market-matching` | Unit | AC-HA-03, AC-RU-02, AC-RU-07 |
| `StandbyLagMonitorTest` | `market-matching` | Unit | AC-HA-04 |
| `MatchingHaMetricsTest` | `market-matching` | Unit | AC-HA-04 |
| `InstrumentProcessorStandbyTest` | `market-matching` | Unit | AC-HA-01, AC-HA-02, AC-HA-03 |
| `InstrumentProcessorPromotionTest` | `market-matching` | Unit | AC-HA-03, AC-RU-02, AC-RU-07 |
| `SequencerProcessorFencingTest` | `market-sequencer` | Unit | AC-RU-10 |
| `SequenceNumberStoreTest` | `market-sequencer` | Unit | AC-RU-10 |
| `MarketConfigValidatorHaTest` | `market-app` | Unit | (config validation) |
| `WarmStandbyIntegrationTest` | `market-matching` | Integration | AC-HA-01, AC-HA-02, AC-HA-04 |
| `PlannedHandoffIntegrationTest` | `market-matching` | Integration | AC-RU-01, AC-RU-02, AC-RU-03, AC-RU-04, AC-RU-05 |
| `UnplannedFailoverIntegrationTest` | `market-matching` | Integration | AC-RU-06, AC-RU-07, AC-RU-08, AC-RU-09 |
| `TriggeredPendingIdempotencyIntegrationTest` | `market-matching` | Integration | AC-HA-03, AC-RU-07 |
| `SequencerFailoverIntegrationTest` | `market-sequencer` | Integration | AC-RU-10, AC-RU-11 |
| `SplitBrainFencingIntegrationTest` | `market-matching` | Integration | (split-brain edge case) |
| `StandbyLagAlertIntegrationTest` | `market-matching` | Integration | AC-HA-04 |
| `LeaseAcquireLatencyBenchmark` | `market-matching` | JMH | (N-01 adjacency) |
| `IsHeldVolatileReadBenchmark` | `market-matching` | JMH | N-03 hot-path volatile read cost |
| `MatchingHaFailoverSystemTest` | `market-system-tests` | System | `shouldPreserveOrders_afterLeaseReleaseAndReacquire`, `shouldMatchOrders_afterPromotion`, `shouldHandlePromotion_withNoRestingOrders`, `standbyLagAlertEmittedAboveThreshold` |

---

## Fixtures and Builders

### `FakeLeaseManager`

A controllable `LeaseManager` implementation for unit tests. Wraps an `AtomicBoolean held` and `AtomicLong fencingToken`. Exposes:

- `simulateAcquire(long token)` — sets `held = true`, `fencingToken = token`
- `simulateLoss()` — sets `held = false`
- `acquireCallCount()` — for assertion on number of `tryAcquire()` invocations

```java
// Usage in unit tests
FakeLeaseManager lease = new FakeLeaseManager();
lease.simulateAcquire(42L);
assertThat(lease.isHeld()).isTrue();
assertThat(lease.currentFencingToken()).isEqualTo(42L);
```

### `FakeSequencerLogTransport`

A controllable `SequencerLogTransport` stub. Backed by a pre-populated `long[]` of sequenced commands. Exposes:

- `appendCommand(long seqNo, MatchingCommand cmd)` — adds an entry to the tail
- `tailSequenceNo()` — returns highest appended seqNo
- `poll()` — returns the next unread entry, or `null` if at tail

Used by `StandbyLagMonitorTest`, `InstrumentProcessorStandbyTest`, and integration tests to simulate a sequencer log without a real Chronicle Queue file.

### `NullSpscSink`

A no-op `Transport<MatchingEvent>` (formerly `NullEventSink`) that records the number of `send()` calls discarded. Used in standby mode assertions to verify that no events are routed to session-layer SPSC queues. Note: in standby mode events are still written to the local event log by `EventLogWriter`; `NullSpscSink` only suppresses the SPSC delivery step.

```java
NullSpscSink sink = new NullSpscSink();
// after processing N commands in standby mode:
assertThat(sink.discardCount()).isEqualTo(0); // no events leaked to session layer via SPSC
```

### `RecordingEventSink`

A `Transport<MatchingEvent>` that records all events received in a `List<MatchingEvent>`. Used in primary-mode assertions to verify that after promotion, events are routed:

```java
RecordingEventSink sink = new RecordingEventSink();
// after promotion and one fill:
assertThat(sink.events()).hasSize(2); // both sides of fill
```

### `StopEntryBuilder`

Fluent builder for `StopEntry` objects pre-populated with valid defaults. Sets `state = RESTING` by default; exposes `triggeredPending()` to build an entry with `state = TRIGGERED_PENDING`:

```java
StopEntry entry = StopEntryBuilder.aBuyStop()
    .orderId(101L)
    .stopPrice(9900L)
    .triggeredPending()
    .build();
```

### `MatchingCommandBuilder`

Fluent builder for `MutableMatchingCommand`. Provides named factory methods `aNewOrder()`, `aCancel()`, `aCancelAll()`, and `aStateTransition()` for quick command construction in tests.

### `AgronaCountersFixture`

Creates an in-process `CountersManager` backed by small `UnsafeBuffer` allocations, pre-claiming all slots named in `MatchingHaMetrics`. Provides `assertCounterEquals(String name, long expected)` convenience assertion. Shared across all unit tests that touch HA metrics.

---

## Unit Tests

### `InMemoryLeaseManagerTest`

**Package:** `com.soliscode.market.matching`

| Method | What it verifies |
|---|---|
| `initialStateIsHeld` | `InMemoryLeaseManager.isHeld()` returns `true` immediately after construction (Topology A always-primary) |
| `fencingTokenIsPositive` | `currentFencingToken()` returns a value `> 0` |
| `tryAcquireReturnsToken` | `tryAcquire()` returns the same token and `isHeld()` remains true |
| `releaseHasNoEffect` | `release(token)` does not change `isHeld()` in single-process mode |
| `heartbeatDoesNotThrow` | `heartbeat(token)` with a valid token completes without exception |

---

### `EtcdLeaseManagerTest`

Tests `EtcdLeaseManager` with a mocked jetcd `Client`. Verifies the plumbing between the jetcd API and the `LeaseManager` contract. Does not require a live etcd cluster.

| Method | What it verifies |
|---|---|
| `isHeldFalseBeforeAcquire` | `isHeld()` returns `false` before `tryAcquire()` is called |
| `isHeldTrueAfterSuccessfulAcquire` | After the mocked `putIfAbsent` txn returns `success=true`, `isHeld()` becomes `true` |
| `fencingTokenIncreasesOnReacquire` | Second `tryAcquire()` (after simulated loss) yields a strictly higher fencing token |
| `isHeldBecomeFalseOnWatcherExpiry` | When the mocked watcher fires a lease-deleted event, `isHeld()` becomes `false` |
| `heartbeatMissCounterIncrements` | When the keep-alive callback receives an error, `matching.ha.heartbeat.miss.total` Agrona counter increments |
| `heartbeatMissDoesNotForceFalse` | A single heartbeat miss does not immediately set `isHeld()` to `false` (TTL provides the window) |
| `concurrentReadAndWriteAreVisiblyConsistent` | A reader thread spinning on `isHeld()` sees the transition `false → true` within a bounded number of iterations after `simulateAcquire` is triggered on another thread (verifies volatile visibility) |

---

### `LeaseHolderTest`

Tests `LeaseHolder` using `FakeLeaseManager`. Focuses on the cross-thread signal (`promotionPending` volatile) and heartbeat scheduling.

| Method | What it verifies |
|---|---|
| `promotionPendingSetOnAcquire` | After `FakeLeaseManager.simulateAcquire()` triggers the acquire loop, `InstrumentProcessor.promotionPending` is set to `true` |
| `promotionPendingNotSetInPrimaryMode` | When `isHeld()` starts `true`, `promotionPending` is never set |
| `heartbeatCalledAtInterval` | Over 3 intervals (with fake clock), `leaseManager.heartbeat()` is called at least 3 times |
| `heartbeatMissMetricIncrementedOnException` | If `heartbeat()` throws, `matching.ha.heartbeat.miss.total` counter increments |
| `releaseLeaseSetsHeldFalse` | `LeaseHolder.releaseLease(token)` calls `leaseManager.release(token)` and `isHeld()` becomes `false` on the next matching-thread check |

---

### `StopListTriggeredPendingTest`

Tests `StopList` state transitions and `collectTriggeredPending()`.

| Method | What it verifies |
|---|---|
| `triggerInStandbyAdvancesStateToTriggeredPending` | `checkTriggers()` called with `isHeld=false` sets `StopEntry.state = TRIGGERED_PENDING`; entry remains in the price-level index |
| `triggerInStandbyDoesNotReturnEntryForProcessing` | `checkTriggers()` return value is empty when in standby mode |
| `triggerInPrimaryReturnsEntryForProcessing` | `checkTriggers()` returns the triggered entry when `isHeld=true` (normal primary behaviour) |
| `collectTriggeredPendingReturnsBothBuyAndSell` | After two buy stops and one sell stop are advanced to `TRIGGERED_PENDING`, `collectTriggeredPending()` returns all three |
| `collectTriggeredPendingExcludesRestingEntries` | Resting entries are not included in the `collectTriggeredPending()` output |
| `collectTriggeredPendingExcludesRemovedEntries` | Entries with `state = REMOVED` are not included |
| `getTriggeredPendingCountIsAccurate` | After advancing 3 of 5 stops to `TRIGGERED_PENDING`, `getTriggeredPendingCount()` returns 3 |
| `collectTriggeredPendingIsAllocationFree` | Uses `AllocationRecorder` (or Agrona allocation spy) to assert no heap allocation inside `collectTriggeredPending()` |

---

### `StandbyLagMonitorTest`

| Method | What it verifies |
|---|---|
| `zeroLagWhenAtTail` | When `tailSeqNo == lastAppliedSeqNo`, `matching.ha.standby.lag.sequences` counter is 0 and no WARN logged |
| `lagRecordedAccurately` | When tail is 500 ahead of `lastAppliedSeqNo`, counter value equals 500 |
| `alertCounterIncrementedWhenLagExceedsThreshold` | When lag > threshold, `matching.ha.standby.lag.alert.total` increments by 1 per `checkLag()` call |
| `noAlertWhenLagBelowThreshold` | When lag < threshold, alert counter does not increment |
| `multipleProcessorsMaxLagReported` | With 2 `InstrumentProcessor`s at different lags, the higher lag value is used for threshold comparison |

---

### `MatchingHaMetricsTest`

| Method | What it verifies |
|---|---|
| `allCounterNamesAreDefined` | Each constant in `MatchingHaMetrics` maps to a unique, non-null, non-empty string |
| `counterNamesFollowConvention` | All counter names match the pattern `matching.ha.*` (dots as separators, no spaces) |
| `noCounterNameDuplication` | All names in `MatchingHaMetrics` are distinct |

---

### `InstrumentProcessorStandbyTest`

Tests `InstrumentProcessor` in standby mode (`isHeld = false`). Uses `FakeLeaseManager` and `NullSpscSink`.

| Method | What it verifies |
|---|---|
| `routeEventDiscardedWhenNotHeld` | Processing a new-order command in standby mode sends zero events to `RecordingEventSink` |
| `bookChangedNotEmittedWhenNotHeld` | `emitBookChangedIfNeeded()` does not write to the `BookChangedBufferPool` when `isHeld = false` |
| `lastAppliedSeqNoAdvancesInStandby` | Even in standby mode, `lastAppliedSeqNo()` increments after each sequenced command is processed |
| `orderBookStateIsFullyAppliedInStandby` | After processing 5 new-order commands in standby mode, `orderBook.bestBid()` reflects the correct state |
| `stopTriggerAdvancesStateInStandby` | A stop order whose trigger fires while in standby advances to `TRIGGERED_PENDING` and is not submitted |

---

### `InstrumentProcessorPromotionTest`

Tests `InstrumentProcessor.onLeaseAcquired()` triggered via the `promotionPending` volatile flag.

| Method | What it verifies |
|---|---|
| `promotionSwitchesRoutingToLiveSink` | After `promotionPending = true` is detected on the next `processCommand()`, subsequent events are routed to `RecordingEventSink` |
| `triggeredPendingStopsSubmittedOnPromotion` | Two `TRIGGERED_PENDING` stops are submitted as synthetic `MatchingCommand`s during `onLeaseAcquired()` |
| `triggeredPendingCounterIncrementedPerStop` | `matching.ha.triggered.pending.submitted.total` increments once per stop submitted |
| `eventRoutingActiveCounterSetToOne` | After promotion, `matching.ha.event.routing.active` Agrona counter equals 1 |
| `eventRoutingActiveCounterZeroInStandby` | Before promotion, `matching.ha.event.routing.active` equals 0 |
| `noStopsSubmittedWhenNonePending` | `onLeaseAcquired()` with an empty stop list submits zero synthetic commands |
| `promotionPendingClearedAfterHandling` | `promotionPending` is `false` on the second call to `processCommand()` after promotion |
| `promotionIsIdempotentIfAlreadyPrimary` | Calling `onLeaseAcquired()` twice does not submit stops twice or set any counter to 2 when no new pending stops exist |

---

### `SequencerProcessorFencingTest`

Tests the fencing-on-write guard added to `SequencerProcessor`. Uses `FakeLeaseManager`.

| Method | What it verifies |
|---|---|
| `appendSucceedsWhenLeaseHeld` | When `isHeld = true`, `SequencerLogWriter.append()` is called exactly once per command |
| `processExitsWhenLeaseNotHeld` | When `leaseCheckOnWrite = true` and `isHeld = false`, `System.exit(1)` is invoked (use `SecurityManager` mock or `assertThrows(SystemExitException.class)`) |
| `fencingCheckSkippedWhenDisabled` | When `leaseCheckOnWrite = false`, append proceeds regardless of `isHeld()` value |

---

### `SequenceNumberStoreTest`

| Method | What it verifies |
|---|---|
| `readReturnsWrittenValue` | After `write(12345L)`, `read()` returns `12345L` |
| `missingFileReturnsZero` | `read()` on a non-existent path returns 0 without throwing |
| `readAfterRestartReturnsPersistedValue` | Write to a temp file, create a new `SequenceNumberStore` instance pointing at the same path, `read()` returns the written value |
| `storeAheadOfLogTailLogsWarnAndUsesLogTail` | Construct a `SequencerProcessor` where `SequenceNumberStore.read()` returns 100 but the Chronicle Queue log tail has seqNo 90; verify a WARN is logged and `nextSequenceNumber` is set to 91 |
| `storeMatchingLogTailUsesLogTailNormally` | `SequenceNumberStore.read() == log tail seqNo` — no WARN, `nextSequenceNumber` set to `logTailSeqNo + 1` |

---

### `MarketConfigValidatorHaTest`

| Method | What it verifies |
|---|---|
| `heartbeatIntervalExceedingHalfTtlFails` | `heartbeat-interval-seconds = 6`, `ttl-seconds = 10` — validator rejects with message `"heartbeat-interval-seconds must be ≤ ttl-seconds / 2"` |
| `heartbeatIntervalEqualToHalfTtlPasses` | `heartbeat-interval-seconds = 5`, `ttl-seconds = 10` — passes |
| `negativeHandoffMaxLagFails` | `handoff-max-lag-sequences = -1` — validator rejects |
| `zeroHandoffMaxLagPasses` | `handoff-max-lag-sequences = 0` — passes (zero means any lag blocks handoff) |
| `negativeLagAlertThresholdFails` | `standby-lag-alert-threshold = -1` — validator rejects |
| `missingEtcdEndpointsInTopologyBFails` | `topology = MULTI_PROCESS_LOCAL`, `etcd.endpoints` absent — validator rejects with appropriate message |
| `missingEtcdEndpointsInTopologyAIgnored` | `topology = SINGLE_PROCESS`, `etcd.endpoints` absent — passes (etcd not required in Topology A) |

---

## Integration Tests

Integration tests run in Topology A configuration (no Chronicle Queue, no etcd) using `InMemoryLeaseManager` and `FakeSequencerLogTransport`. The lease acquisition/release lifecycle is driven directly via `FakeLeaseManager.simulateAcquire()` / `simulateLoss()` to avoid external process dependencies.

### `WarmStandbyIntegrationTest`

Spins up a single `InstrumentProcessor` in standby role (`isHeld = false`). Feeds 100 sequenced commands via `FakeSequencerLogTransport`. Asserts:

| Method | AC | What it verifies |
|---|---|---|
| `standbyMaintainsCompleteOrderBook` | AC-HA-01 | After 100 commands, order book state matches independent reference calculation |
| `standbyProducesNoEventsToSessionLayer` | AC-HA-01 | `NullSpscSink.discardCount()` equals 0 throughout replay (no events sent to session layer via SPSC; event log writes verified separately via `FakeEventLogWriter.writeCount()`) |
| `outboundSpscQueuesPreEstablishedAtStartup` | AC-HA-02 | Per-session `SpscArrayQueue` references are non-null and the queue objects exist before any command is processed |
| `lagMonitorReportsNonZeroLag` | AC-HA-04 | After feeding 50 commands with `tailSeqNo` held at 100, `matching.ha.standby.lag.sequences` counter is 50 |
| `lagAlertThresholdTriggersCrossing` | AC-HA-04 | Configure `threshold = 10`; feed commands such that lag briefly exceeds 10; assert `matching.ha.standby.lag.alert.total` incremented |

---

### `PlannedHandoffIntegrationTest`

Two `InstrumentProcessor` instances: one primary (`isHeld = true`), one standby (`isHeld = false`), sharing a `FakeSequencerLogTransport`.

| Method | AC | What it verifies |
|---|---|---|
| `handoffBlockedWhenLagExceedsMaxBound` | AC-RU-01 | Admin lag check with configured `handoff-max-lag-sequences = 5` and current lag of 6 — handoff rejected |
| `handoffAllowedWhenLagWithinBound` | AC-RU-01 | Lag of 5, threshold 5 — handoff proceeds |
| `primaryResolvesAllTriggeredPendingBeforeRelease` | AC-RU-02 | Primary has 2 `TRIGGERED_PENDING` stops; after handoff initiation, `getTriggeredPendingCount() == 0` before `release()` is called |
| `noDuplicateEventsAcrossHandoff` | AC-RU-03 | All commands before seqNo N produce exactly one event to primary sink; after handoff, commands from N+1 produce exactly one event to standby sink; no seqNo appears in both sinks |
| `noGapInSequenceNumbersAcrossHandoff` | AC-RU-03 | The last event produced by the primary has seqNo N; the first event produced by the standby corresponds to seqNo N+1 |
| `standbyBecomesFullyActiveAfterPromotion` | AC-RU-04 | After `simulateAcquire()`, `RecordingEventSink` starts receiving events; `matching.ha.event.routing.active` counter equals 1 |
| `sessionLayerSpscQueuesUnaffectedDuringHandoff` | AC-RU-05 | Pre-established `SpscArrayQueue` objects are the same instances before and after handoff (no reconnection required) |

---

### `UnplannedFailoverIntegrationTest`

Simulates primary crash by calling `FakeLeaseManager.simulateLoss()` on the primary side, then `FakeLeaseManager.simulateAcquire(newToken)` on the standby side.

| Method | AC | What it verifies |
|---|---|---|
| `standbyAcquiresLeaseWithinOnePollInterval` | AC-RU-06 | After `simulateLoss()`, standby's `tryAcquire()` loop sees the available lease within the configured poll interval (mocked clock); `isHeld()` on standby becomes `true` |
| `commandsAccumulatedDuringTtlWindowAreApplied` | AC-RU-06 | 50 commands fed to `FakeSequencerLogTransport` during the simulated TTL window are all applied by the standby after promotion in sequence order |
| `triggeredPendingStopsSubmittedOnCrashPromotion` | AC-RU-07 | Standby has 3 `TRIGGERED_PENDING` stops from pre-crash replay; after promotion, all 3 synthetic commands are submitted; `matching.ha.triggered.pending.submitted.total` equals 3 |
| `noOrderStateLostAfterFailover` | AC-RU-08 | Order book state on the promoted standby matches the last state seen before the crash (reference calculated from commands applied) |
| `newStandbyCanReplayAndRejoin` | AC-RU-09 | A third `InstrumentProcessor` instance starts, replays the full command log, and enters standby mode with correct order book state; `isHeld()` is `false` |

---

### `TriggeredPendingIdempotencyIntegrationTest`

Focuses specifically on the idempotency invariant.

| Method | AC | What it verifies |
|---|---|---|
| `stopAlreadySubmittedByPrimaryIsSkippedOnPromotion` | AC-HA-03 | Simulate: primary submits synthetic command for stop S; that command appears in the sequencer log; standby has already applied it via log replay (order is in terminal state in `OrderManager`); on promotion, `collectTriggeredPending()` returns empty; no synthetic command submitted again |
| `stopNotSubmittedByPrimaryIsSubmittedOnPromotion` | AC-RU-07 | Simulate: primary advanced stop to `TRIGGERED_PENDING` but crashed before submitting the synthetic command; standby has the stop in `TRIGGERED_PENDING` state; on promotion, exactly one synthetic command is submitted |
| `doubleTriggerProducesOneFillEvent` | AC-HA-03 | Even if `onLeaseAcquired()` is called twice (idempotency regression check), only one fill event per stop order appears in `RecordingEventSink` |
| `orderManagerSkipsTerminalOrderOnResubmission` | AC-HA-03 | Call `OrderManager.processCommand()` with a market command for an order that is already in a terminal state; assert it returns immediately with no event emitted |

---

### `SequencerFailoverIntegrationTest`

Uses a real Chronicle Queue in a temp directory to test the sequencer restart logic.

| Method | AC | What it verifies |
|---|---|---|
| `passiveSequencerResumeFromLogTailPlusOne` | AC-RU-10 | Write 10 `SequencedCommand`s; stop the primary; start a new `SequencerProcessor`; verify `nextSequenceNumber` initialises to 11 |
| `storeAheadOfLogTailUsesLogTailWithWarn` | AC-RU-10 | Write `SequenceNumberStore` with value 15 but only 10 entries in the Chronicle Queue log; new `SequencerProcessor` starts from 11 and emits a WARN |
| `matchingLayerContinuesTailingDuringSequencerGap` | AC-RU-11 | Pause sequencer appending (simulate gap); matching-layer `SequencerLogTransport.poll()` returns `null`; no exception thrown; when appending resumes, matching thread applies the new commands in order |
| `commandsAccumulatedInMpscQueueDuringGapAreDelivered` | AC-RU-11 | Session layer MPSC queue fills with 50 commands during the sequencer gap; after new sequencer resumes, all 50 are assigned sequence numbers and appear in the log in submission order |

---

### `SplitBrainFencingIntegrationTest`

Exercises the fencing token split-brain guard at the `InstrumentProcessor` level.

| Method | What it verifies |
|---|---|
| `staleTokenRouteEventIsDiscarded` | Old primary (`fencingToken = 1`) calls `routeEvent()` after the standby acquired the lease (`token = 2`); `isHeld()` on the old primary returns `false`; event is not enqueued |
| `newPrimaryWithHigherTokenRoutesEvents` | New primary (`fencingToken = 2`) calls `routeEvent()`; events are delivered to `RecordingEventSink` |
| `bothProcessesCannotHaveIsHeldTrue` | After `FakeLeaseManager.simulateLoss()` on the old primary and `simulateAcquire()` on the standby, at most one of the two has `isHeld() == true` at any point |

---

### `StandbyLagAlertIntegrationTest`

End-to-end from lag computation to Agrona counter to alert metric.

| Method | What it verifies |
|---|---|
| `lagAlertCounterIncrementallyGrows` | Each call to `StandbyLagMonitor.checkLag()` while lag > threshold increments the counter; 5 calls produce counter value 5 |
| `lagAlertCounterDoesNotDecrement` | Lag drops below threshold; alert counter does not change on subsequent calls |
| `lagSequencesCounterIsUpdatedOnEveryCall` | Counter `matching.ha.standby.lag.sequences` is updated even when lag is below the alert threshold |

---

## Performance Tests (JMH)

All JMH benchmarks live in `market-matching/src/jmh/java/com/soliscode/market/matching/`. Run via the shaded benchmark JAR after `mvn package`:

```bash
java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10
```

### `IsHeldVolatileReadBenchmark`

**Target:** < 2 ns per call (a single volatile boolean read).

```
@Benchmark
public boolean isHeldThroughput(BenchmarkState state) {
    return state.leaseHolder.isHeld();
}
```

Rationale: `isHeld()` is called on every `routeEvent()` on the hot path (N-03). The baseline cost must be negligible relative to the order processing budget (N-01: ≤ 1 ms round trip). A volatile read on a modern CPU costs ~1–4 ns; this benchmark guards against accidental contention or synchronisation being introduced.

### `LeaseAcquireLatencyBenchmark`

**Target:** `tryAcquire()` polling loop iteration < 1 µs when etcd is not reachable (simulated timeout via mock).

```
@Benchmark
public void acquirePollIteration(BenchmarkState state) {
    state.fakeLeaseManager.failNextAcquire();  // simulates no lease available
    state.leaseHolder.runOneAcquirePollIteration();
}
```

Rationale: The polling loop runs on the background thread (T14), not the matching thread. However, a slow polling implementation could delay lease acquisition after primary crash (RTO sensitive). The benchmark guards against the polling loop becoming blocking or doing unexpected work.

### `PromotionProcessingBenchmark`

**Target:** `onLeaseAcquired()` with 100 `TRIGGERED_PENDING` stops completes in < 500 µs.

```
@Benchmark
public void onLeaseAcquiredWith100Stops(BenchmarkState state) {
    state.instrumentProcessor.onLeaseAcquired();
}
```

State setup: pre-populate `StopList` with 100 `TRIGGERED_PENDING` entries using `StopEntryBuilder`.

Rationale: RTO includes the `TRIGGERED_PENDING` stop submission phase. With `max-resting-orders = 10,000`, up to 10,000 stops could be pending; the benchmark validates at 100 stops as a realistic bound and detects O(N²) regressions in the implementation.

---

## Acceptance Criteria Coverage

| AC ID | Unit tests | Integration tests |
|---|---|---|
| AC-HA-01 | `InstrumentProcessorStandbyTest.routeEventDiscardedWhenNotHeld`, `orderBookStateIsFullyAppliedInStandby` | `WarmStandbyIntegrationTest.standbyMaintainsCompleteOrderBook`, `standbyProducesNoEventsToSessionLayer` |
| AC-HA-02 | `InstrumentProcessorStandbyTest` (pre-established queue refs) | `WarmStandbyIntegrationTest.outboundSpscQueuesPreEstablishedAtStartup`, `PlannedHandoffIntegrationTest.sessionLayerSpscQueuesUnaffectedDuringHandoff` |
| AC-HA-03 | `InstrumentProcessorPromotionTest.triggeredPendingStopsSubmittedOnPromotion`, `StopListTriggeredPendingTest.*` | `TriggeredPendingIdempotencyIntegrationTest.*` |
| AC-HA-04 | `StandbyLagMonitorTest.*` | `WarmStandbyIntegrationTest.lagMonitorReportsNonZeroLag`, `StandbyLagAlertIntegrationTest.*` |
| AC-RU-01 | (lag check is in Admin API — Feature 021 scope) | `PlannedHandoffIntegrationTest.handoffBlockedWhenLagExceedsMaxBound`, `handoffAllowedWhenLagWithinBound` |
| AC-RU-02 | `InstrumentProcessorPromotionTest.noStopsSubmittedWhenNonePending` (inverse) | `PlannedHandoffIntegrationTest.primaryResolvesAllTriggeredPendingBeforeRelease` |
| AC-RU-03 | (seqNo atomicity is a log-level invariant) | `PlannedHandoffIntegrationTest.noDuplicateEventsAcrossHandoff`, `noGapInSequenceNumbersAcrossHandoff` |
| AC-RU-04 | `LeaseHolderTest.releaseLeaseSetsHeldFalse` | `PlannedHandoffIntegrationTest.standbyBecomesFullyActiveAfterPromotion` |
| AC-RU-05 | — | `PlannedHandoffIntegrationTest.sessionLayerSpscQueuesUnaffectedDuringHandoff` |
| AC-RU-06 | `LeaseHolderTest.promotionPendingSetOnAcquire` | `UnplannedFailoverIntegrationTest.standbyAcquiresLeaseWithinOnePollInterval`, `commandsAccumulatedDuringTtlWindowAreApplied` |
| AC-RU-07 | `InstrumentProcessorPromotionTest.triggeredPendingStopsSubmittedOnPromotion` | `UnplannedFailoverIntegrationTest.triggeredPendingStopsSubmittedOnCrashPromotion`, `TriggeredPendingIdempotencyIntegrationTest.stopNotSubmittedByPrimaryIsSubmittedOnPromotion` |
| AC-RU-08 | — | `UnplannedFailoverIntegrationTest.noOrderStateLostAfterFailover` (matching state; session layer reconnect tested in Feature 014 scope) |
| AC-RU-09 | — | `UnplannedFailoverIntegrationTest.newStandbyCanReplayAndRejoin` |
| AC-RU-10 | `SequenceNumberStoreTest.storeAheadOfLogTailLogsWarnAndUsesLogTail` | `SequencerFailoverIntegrationTest.passiveSequencerResumeFromLogTailPlusOne`, `storeAheadOfLogTailUsesLogTailWithWarn` |
| AC-RU-11 | — | `SequencerFailoverIntegrationTest.matchingLayerContinuesTailingDuringSequencerGap`, `commandsAccumulatedInMpscQueueDuringGapAreDelivered` |

---

## Test Configuration

### Topology A (default for all tests)

All unit and integration tests in `market-matching` and `market-sequencer` use Topology A settings. No etcd, no Chronicle Queue (except `SequencerFailoverIntegrationTest`), no Spring context.

```yaml
# test application.yml (market-matching test resources)
market:
  topology: SINGLE_PROCESS
  persistence:
    enabled: false
  lease:
    type: IN_MEMORY   # activates InMemoryLeaseManager
  matching:
    ha:
      standby-lag-alert-threshold: 100
      handoff-max-lag-sequences: 10
    order-state-pool-size: 1024
```

### JUnit 5 Tags

| Tag | Tests included |
|---|---|
| `@Tag("unit")` | All test classes in `*Test` except integration |
| `@Tag("integration")` | `*IntegrationTest` classes |
| `@Tag("benchmark")` | JMH benchmark classes (excluded from `mvn test`; run manually) |

Maven Surefire configuration in `market-matching/pom.xml` excludes `@Tag("integration")` from the default `mvn test` run. Integration tests run under `mvn verify`.

### `SequencerFailoverIntegrationTest` — Chronicle Queue temp directory

```java
@TempDir Path chronicleDir;

@BeforeEach
void setUp() {
    chronicle = ChronicleQueue.single(chronicleDir.toString());
}

@AfterEach
void tearDown() {
    chronicle.close();
}
```

### Allocation-free assertions (`StopListTriggeredPendingTest`)

Use an `AllocationSpy` JVM agent or Agrona's `AllocationRecorder` to instrument the JVM during `collectTriggeredPendingIsAllocationFree`. This test is tagged `@Tag("alloc-free")` and runs only when the allocation-recording agent is on the classpath. It is excluded from CI by default; enabled locally with `-Pcheck-alloc`.

---

## Gaps and Risks

| Gap / Risk | Severity | Notes |
|---|---|---|
| Live etcd cluster absent from tests | Medium | `EtcdLeaseManagerTest` uses mocked jetcd; the real `putIfAbsent` CAS semantics and watch latency are not tested. A separate `@Tag("etcd")` test that spins up a single-node etcd via Testcontainers is deferred to a follow-on spike. |
| FIX client reconnect after crash (AC-RU-08, FIX layer) | Medium | The matching-layer half of AC-RU-08 (order state preserved) is covered. The session-layer half (QFJ `ResendRequest`/`SequenceReset` exchange after client TCP reconnect) is tested in Feature 014 scope, not here. |
| Cascade depth with `TRIGGERED_PENDING` | Low | The interaction between stop cascade depth limiting and deferred `TRIGGERED_PENDING` submission on promotion is not explicitly tested. `TriggeredPendingIdempotencyIntegrationTest` covers basic idempotency; a dedicated test for cascading stops that trigger further stops after promotion would reduce risk. |
| Clock-dependent heartbeat interval assertions | Low | `LeaseHolderTest.heartbeatCalledAtInterval` uses a fake clock. Real-time heartbeat timing is not tested; JVM scheduling jitter would make wall-clock assertions flaky. |
| JMH benchmark environment sensitivity | Low | `IsHeldVolatileReadBenchmark` and `PromotionProcessingBenchmark` results depend on CPU cache state and JIT compilation level. Baselines should be established in CI on a dedicated benchmark runner, not in the shared CI environment, to avoid noisy comparisons. |
| Two simultaneous standbys (RU-09 edge case) | Low | `UnplannedFailoverIntegrationTest.newStandbyCanReplayAndRejoin` verifies a third processor can catch up; it does not verify two standbys simultaneously tailing the same `FakeSequencerLogTransport` do not interfere with each other. A dedicated concurrency test for this scenario is not yet designed. |
| `TRIGGERED_PENDING` pool exhaustion on promotion | Low | If the pool is exhausted during `onLeaseAcquired()` synthetic command submission, the `REJECT` policy fires. This path is not currently in the test inventory. Add a test that sets `order-state-pool-size = N` and pre-creates `N + 1` `TRIGGERED_PENDING` stops to verify rejection is graceful (counter incremented, no NPE or infinite loop). |
