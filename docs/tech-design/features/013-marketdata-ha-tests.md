# Test Design: Feature 013 — Market Data HA

> Source: docs/system-design/features/013-marketdata-ha/requirements.md, docs/system-design/features/013-marketdata-ha/design.md, docs/tech-design/features/013-marketdata-ha.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

All test classes live in `market-marketdata` unless noted. The module depends only on `market-api`; Spring is not present. Tests use plain JUnit 5 with AssertJ and Mockito.

| Test Class | Category | Primary Focus |
|-----------|----------|--------------|
| `SnapshotPublisherLeaseCheckTest` | Unit | AC-MDA-18: `isHeld()` guard before each FIX write |
| `MarketDataStandbyLagMonitorTest` | Unit | AC-MDA-06: lag computation, alert threshold, metric emission |
| `MarketDataHandoffGateTest` | Unit | AC-MDA-07, AC-MDA-08, AC-MDA-09: handoff gate preconditions and execution |
| `BookChangeConsumerLeaseTransitionTest` | Unit | AC-MDA-03, AC-MDA-04: standby suppression and lease-acquisition transition |
| `BookChangeConsumerPositionTrackingTest` | Unit | AC-MDA-17: monotonic `lastAppliedPosition` accounting |
| `MarketDataLeaseHolderTest` | Unit | AC-MDA-19: volatile `isHeld()` state, heartbeat miss handling, standby polling |
| `MarketDataAcceptorHandoffTest` | Unit | AC-MDA-08, AC-MDA-11: `sendLogoutToAllSessions()`, `awaitAllSessionsClosed()` |
| `DepthCacheStoreFreshnessTest` | Unit | AC-MDA-04, AC-MDA-10, AC-MDA-15: `DepthCacheStore` state at promotion |
| `MarketDataConfigValidatorTest` | Unit | Config validation rules for HA keys |
| `StandbyWarmupIntegrationTest` | Integration | AC-MDA-03, AC-MDA-06: standby tails stream continuously, DepthCache updated |
| `PlannedHandoffIntegrationTest` | Integration | AC-MDA-07–12: full planned handoff lifecycle |
| `UnplannedFailoverIntegrationTest` | Integration | AC-MDA-13–16: primary crash, lease TTL expiry, standby promotion |
| `StreamPositionMonotonicIntegrationTest` | Integration | AC-MDA-17: no event duplication or skip on mid-stream join |
| `DualLeaseHolderPartitionTest` | Integration | AC-MDA-19: brief dual-lease window; stale primary suppressed |
| `SnapshotPublisherThroughputBenchmark` | JMH | Throughput of `publishSnapshot()` path with `isHeld()` check enabled |
| `LagMonitorCheckLagBenchmark` | JMH | Overhead of `checkLag()` in the `BookChangeConsumer` event loop |
| `MarketDataHaFailoverSystemTest` | System | `marketDataPrimaryFailover_continuesSnapshotStream` |

---

## Fixtures and Builders

### `FakeLeaseManager`

A controlled `LeaseManager` stub that allows tests to set the lease state without etcd.

```java
// In-test stub — not Mockito, used where fine-grained state transitions are needed
class FakeLeaseManager implements LeaseManager {
    private volatile boolean held = false;
    private long fencingToken = 0;

    void grant()   { fencingToken++; held = true; }
    void revoke()  { held = false; }

    @Override public long tryAcquire()         { return held ? fencingToken : -1; }
    @Override public void heartbeat(long token) { /* no-op */ }
    @Override public void release(long token)   { held = false; }
    @Override public boolean isHeld()           { return held; }
    @Override public long currentFencingToken() { return fencingToken; }
}
```

### `FakeBookChangedStreamPositionProvider`

Controls the tail position returned to `MarketDataStandbyLagMonitor`.

```java
class FakeBookChangedStreamPositionProvider
        implements BookChangedStreamPositionProvider {
    private long tailPosition = 0;
    void setTailPosition(long pos) { tailPosition = pos; }
    @Override public long tailPosition() { return tailPosition; }
}
```

### `RecordingSnapshotSink`

Captures FIX `MarketDataSnapshotFullRefresh` write attempts from `SnapshotPublisher`.

```java
class RecordingSnapshotSink {
    final List<Integer> publishedInstrumentIds = new ArrayList<>();
    boolean writeAttempted = false;

    void record(int instrumentId) {
        writeAttempted = true;
        publishedInstrumentIds.add(instrumentId);
    }
}
```

### `DepthCacheEntryBuilder`

Creates populated `DepthCacheEntry` instances with configurable bid/ask levels for use in snapshot tests.

```java
// Usage: DepthCacheEntryBuilder.forInstrument(1).withBid(100_0000, 500).withAsk(101_0000, 300).build()
class DepthCacheEntryBuilder {
    static DepthCacheEntryBuilder forInstrument(int instrumentId) { ... }
    DepthCacheEntryBuilder withBid(long priceFixed, long qty)       { ... }
    DepthCacheEntryBuilder withAsk(long priceFixed, long qty)       { ... }
    DepthCacheEntry build()                                          { ... }
}
```

### `BookChangedEventFactory`

Builds minimal `BookChanged` value objects for consumer tests without SBE wiring.

```java
class BookChangedEventFactory {
    static BookChanged withInstrument(int instrumentId) { ... }
    static BookChanged withBidLevel(int instrumentId, long price, long qty) { ... }
}
```

### `InMemoryLeaseManagerFixture`

Wraps `InMemoryLeaseManager` (already in `market-matching`) and exposes convenience methods for test setup. Used only in integration tests; unit tests use `FakeLeaseManager`.

### `CounterSlotCaptor`

Wraps an Agrona `CountersManager` and captures counter increments for assertion in lag monitor tests.

```java
class CounterSlotCaptor {
    final CountersManager countersManager;
    final int slotIndex;

    long readValue()  { return countersManager.getCounterValue(slotIndex); }
    void assertIncrementedBy(long delta) { ... }
}
```

---

## Unit Tests

### `SnapshotPublisherLeaseCheckTest`

**Covers:** AC-MDA-18, Rule 4

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `publishSnapshot_whenLeaseHeld_writesSnapshot` | `leaseHolder.isHeld()` returns `true` | `RecordingSnapshotSink.writeAttempted` is `true`; instrument ID recorded |
| `publishSnapshot_whenLeaseNotHeld_suppressesWrite` | `leaseHolder.isHeld()` returns `false` | `RecordingSnapshotSink.writeAttempted` is `false` |
| `publishSnapshot_whenLeaseNotHeld_logsWarn` | `leaseHolder.isHeld()` returns `false` | Log output at WARN level contains `"lease no longer held"` |
| `publishSnapshot_whenLeaseNotHeld_doesNotSendLogout` | `leaseHolder.isHeld()` returns `false` | `MarketDataAcceptor.sendLogoutToAllSessions()` is never called |
| `publishSnapshot_leaseCheckedOnEveryCall` | Lease transitions `true → false → true` across three sequential calls | Write is emitted only on first and third calls; second call is suppressed |
| `publishSnapshot_topologyA_skipsLeaseCheck` | Wired with `InMemoryLeaseManager` (always returns `true`) | Snapshot is always published; no mock interaction required |

**Mocking:** `MarketDataLeaseHolder` mocked with Mockito; `MarketDataAcceptor` mocked to verify no-logout. `RecordingSnapshotSink` used to capture write outcome.

---

### `MarketDataStandbyLagMonitorTest`

**Covers:** AC-MDA-06

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `checkLag_whenPositionsEqual_returnsZero` | `tailPosition == lastApplied` | Returns `0`; no counter increment; no WARN logged |
| `checkLag_whenLagBelowThreshold_returnsLag` | `tailPosition = 50`, `lastApplied = 30`, threshold `= 1000` | Returns `20`; no WARN |
| `checkLag_whenLagExceedsThreshold_emitsWarnAndIncrementsCounter` | Lag `= 1001`, threshold `= 1000` | Returns `1001`; WARN logged; `marketdata.ha.standby.lag.alert.total` incremented by 1 |
| `checkLag_whenLagEqualsThreshold_doesNotAlert` | Lag `= 1000`, threshold `= 1000` | No WARN; counter not incremented |
| `currentLag_returnsLastComputedValue` | `checkLag()` called once, then `currentLag()` called | Returns same value as `checkLag()` without re-reading stream position |
| `checkLag_withZeroThreshold_alwaysAlertsOnPositiveLag` | Threshold `= 0`, lag `= 1` | WARN emitted |

---

### `MarketDataHandoffGateTest`

**Covers:** AC-MDA-07, AC-MDA-08, AC-MDA-09

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `tryHandoff_whenNotPrimary_returnsNotPrimary` | `leaseHolder.isHeld()` returns `false` | Returns `HandoffResult.NOT_PRIMARY`; no logout sent |
| `tryHandoff_whenLagTooHigh_returnsLagTooHigh` | `isHeld()` true; `currentLag() = 101`; `handoffMaxLagEvents = 100` | Returns `HandoffResult.LAG_TOO_HIGH`; no logout sent |
| `tryHandoff_whenLagAtLimit_proceeds` | Lag `= 100`, limit `= 100` | Returns `HandoffResult.OK`; logout and lease release called |
| `tryHandoff_whenLagBelowLimit_executesHandoffSequence` | Lag `= 50`, limit `= 100` | `IoDispatcher.awaitDrained()` called first; then `sendLogoutToAllSessions()`; then `awaitAllSessionsClosed()`; then `leaseHolder.release()` in that order |
| `tryHandoff_callOrderVerified` | Normal preconditions | Mockito `InOrder` verifies drain → logout → await → release sequence |
| `tryHandoff_whenAwaitTimesOut_releasesLeaseAnyway` | `awaitAllSessionsClosed()` returns `false` (timeout) | Lease is still released; `marketdata.ha.handoff.timeout.total` incremented; returns `OK` |

**Mocking:** `MarketDataStandbyLagMonitor`, `SnapshotPublisher`, `MarketDataAcceptor`, `MarketDataLeaseHolder` mocked with Mockito. Mockito `InOrder` used for sequence verification.

---

### `BookChangeConsumerLeaseTransitionTest`

**Covers:** AC-MDA-03, AC-MDA-04, AC-MDA-13, AC-MDA-14

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `standbyRole_suppressesSnapshotPublication` | `isHeld()` returns `false`; `BookChanged` event arrives | `DepthCacheStore` is updated; `SnapshotPublisher.publishSnapshot()` is never called |
| `primaryRole_publishesSnapshot` | `isHeld()` returns `true`; `BookChanged` event arrives | `DepthCacheStore` updated; `SnapshotPublisher.publishSnapshot()` called once |
| `leaseTransitionFalseToTrue_callsOnLeaseAcquired` | `wasHeld = false`; next `processEvents()` sees `isHeld() = true` | `MarketDataAcceptor.startAcceptor()` called exactly once |
| `leaseTransitionFalseToTrue_doesNotTriggerOnSubsequentCalls` | Transition triggered; subsequent `processEvents()` calls with `isHeld() = true` | `startAcceptor()` called only once across multiple calls |
| `leaseTransitionTrueToFalse_doesNotCallStartAcceptor` | `wasHeld = true`; `isHeld()` transitions to `false` | No additional `startAcceptor()` call; no error |
| `depthCacheUpdatedRegardlessOfLeaseState` | Two `BookChanged` events: first while `isHeld() = false`, second while `isHeld() = true` | `DepthCacheStore` reflects both events |
| `standbyRole_lagCheckInvokedAfterInterval` | `processEvents()` called 100 times over simulated 1.1 seconds | `lagMonitor.checkLag()` called exactly once after the interval passes |

---

### `BookChangeConsumerPositionTrackingTest`

**Covers:** AC-MDA-17

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `lastAppliedPosition_incrementsExactlyOncePerEvent` | Five `BookChanged` events processed | `lastAppliedPosition()` returns `5`; no double-counting |
| `lastAppliedPosition_startsAtZero` | No events processed | `lastAppliedPosition()` returns `0` |
| `lastAppliedPosition_doesNotIncrementOnNullPoll` | Event source returns `null` (empty stream) | `lastAppliedPosition()` unchanged |
| `lastAppliedPosition_doesNotDecrease` | 10 events, then stream empty for many calls | `lastAppliedPosition()` remains at `10` |

---

### `MarketDataLeaseHolderTest`

**Covers:** AC-MDA-19 (volatile visibility), Rule 4 residual risk mitigation

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `isHeld_initiallyFalse_whenNoLeaseGranted` | `FakeLeaseManager` with no lease | `isHeld()` returns `false` |
| `isHeld_trueAfterAcquisition` | `FakeLeaseManager.grant()` called, then background poll fires | `isHeld()` returns `true` after at most one poll interval |
| `isHeld_falseAfterRevocation` | Lease previously held; `FakeLeaseManager.revoke()` called | After next heartbeat check, `isHeld()` returns `false` |
| `heartbeatMiss_incrementsCounter` | Heartbeat thread fires; `leaseManager.heartbeat()` throws | `marketdata.ha.heartbeat.miss.total` incremented; no exception propagated |
| `release_setsIsHeldFalse` | Lease held; `release()` called | `isHeld()` returns `false` immediately |
| `topologyA_inMemoryLease_isHeldAlwaysTrue` | Wired with `InMemoryLeaseManager` | `isHeld()` returns `true` without background threads |
| `fencingToken_incrementsOnEachAcquisition` | Lease released and re-acquired twice | `currentFencingToken()` values are strictly increasing across acquisitions |

---

### `MarketDataAcceptorHandoffTest`

**Covers:** AC-MDA-08, AC-MDA-11

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `sendLogoutToAllSessions_sendsLogoutToEachActiveSession` | Three active QFJ session IDs registered | `Session.logout("Planned handoff")` called for each of the three sessions |
| `sendLogoutToAllSessions_withNoActiveSessions_noError` | Session list is empty | No exception; no logout calls |
| `awaitAllSessionsClosed_returnsTrueWhenAllClose` | Two sessions close within timeout | Returns `true` before timeout |
| `awaitAllSessionsClosed_returnsFalseOnTimeout` | One session remains open past timeout | Returns `false`; does not block indefinitely |
| `startAcceptor_startsQfjAcceptor` | `startAcceptor()` called | Underlying QFJ `SocketAcceptor.start()` invoked exactly once |
| `startAcceptor_idempotent` | `startAcceptor()` called twice | `SocketAcceptor.start()` invoked only once |

---

### `DepthCacheStoreFreshnessTest`

**Covers:** AC-MDA-04, AC-MDA-10, AC-MDA-15

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `depthCache_reflectsAllAppliedEvents_atPromotionPoint` | 10 `BookChanged` events applied; lease acquired | `DepthCacheStore` state matches expected depth computed from all 10 events |
| `depthCache_instrumentNotSeenYet_returnsEmptyEntry` | `DepthCacheStore` has no entry for instrument 99 | `DepthCacheStore.get(99)` returns empty entry; `NoMDEntries=0` in snapshot |
| `depthCache_multipleInstruments_updatedIndependently` | Events for instruments 1 and 2 arrive interleaved | Each instrument's depth state is independently correct |
| `depthCache_bidAndAskLevels_sortedCorrectly` | Three bid levels at different prices | `DepthCacheEntry` bids are in descending price order (best bid first) |
| `depthCache_askLevels_sortedAscending` | Three ask levels at different prices | `DepthCacheEntry` asks are in ascending price order (best ask first) |

---

### `MarketDataConfigValidatorTest`

**Covers:** startup validation rules from `013-marketdata-ha.md §Configuration`

| Test Method | Precondition | Expected Outcome |
|-------------|-------------|-----------------|
| `validate_heartbeatIntervalGtHalfTtl_failsStartup` | `heartbeat-interval-seconds = 6`, `ttl-seconds = 10` | Validation error: heartbeat must be ≤ ttl / 2 |
| `validate_heartbeatIntervalEqualToHalfTtl_passes` | `heartbeat-interval-seconds = 5`, `ttl-seconds = 10` | No validation error |
| `validate_handoffMaxLagGteAlertThreshold_emitsWarning` | `handoff-max-lag-events = 1000`, `standby-lag-alert-threshold = 1000` | Warning logged; startup not failed |
| `validate_bookChangedLogDirMissing_topologyB_failsStartup` | Topology B; `book-changed-log-dir` not set | Validation error: path is required |
| `validate_bookChangedLogDirMissing_topologyA_passes` | Topology A; `book-changed-log-dir` not set | No validation error (not used in Topology A) |
| `validate_allValidHaConfig_passes` | All keys within valid ranges | No errors or warnings |

---

## Integration Tests

Integration tests use in-process wiring (Topology A plumbing with `InMemoryLeaseManager`) to avoid external process dependencies. Where lease-state control is needed, `FakeLeaseManager` is injected. Chronicle Queue integration tests use a temporary directory; no external service is required.

### `StandbyWarmupIntegrationTest`

**Covers:** AC-MDA-03, AC-MDA-06

| Test Method | Description |
|-------------|-------------|
| `standby_tailsBookChangedStream_withoutPublishingSnapshots` | Two `BookChangeConsumer` instances created; one acting as primary (`isHeld = true`), one as standby (`isHeld = false`). Ten `BookChanged` events are published to a shared in-memory stream. After processing, assert that (1) the standby's `DepthCacheStore` matches the primary's and (2) `SnapshotPublisher.publishSnapshot()` was never called on the standby. |
| `standby_lagMetric_updatesAsStreamAdvances` | Tail position advanced by 50 events; standby at position 20. `checkLag()` must return `30` and the `marketdata.ha.standby.lag.events` counter must reflect this. |
| `standby_lagAlert_firesWhenThresholdExceeded` | Threshold set to `5`; lag of `6` applied. Assert WARN log entry and alert counter increment. |

---

### `PlannedHandoffIntegrationTest`

**Covers:** AC-MDA-07, AC-MDA-08, AC-MDA-09, AC-MDA-10, AC-MDA-11, AC-MDA-12

| Test Method | Description |
|-------------|-------------|
| `plannedHandoff_blockedWhenLagExceedsMaxBound` | `handoffMaxLagEvents = 10`; standby lag = 15. Call `tryHandoff()`. Assert result is `LAG_TOO_HIGH`; lease not released. |
| `plannedHandoff_primarySendsLogoutBeforeRelease` | Happy path: lag within bound. Assert `sendLogoutToAllSessions()` is called before `leaseHolder.release()` using `InOrder` verification. |
| `plannedHandoff_releasesLeaseAfterAllSessionsClosed` | Happy path. Assert `leaseHolder.isHeld()` returns `false` after `tryHandoff()` completes. |
| `plannedHandoff_standbyStartsAcceptorOnLeaseAcquisition` | After primary releases, `FakeLeaseManager.grant()` is called on standby. Next `processEvents()` cycle must call `MarketDataAcceptor.startAcceptor()`. |
| `plannedHandoff_standbyDepthCacheCurrentAtPromotion` | Ten events applied to standby before promotion. After promotion, `DepthCacheStore` state must match the 10 applied events with no rebuild. |
| `plannedHandoff_subscriberResubscribeReceivesAccurateSnapshot` | After promotion, a new subscriber sends `MarketDataRequest` for instrument 1. Assert the emitted `MarketDataSnapshotFullRefresh` depth matches the pre-handoff book state. |

---

### `UnplannedFailoverIntegrationTest`

**Covers:** AC-MDA-13, AC-MDA-14, AC-MDA-15, AC-MDA-16

| Test Method | Description |
|-------------|-------------|
| `crashFailover_standbyTailsEventsDuringLeaseTtlWindow` | Primary's `FakeLeaseManager` is revoked. Five more `BookChanged` events are published to the stream. Standby's `BookChangeConsumer` processes them. Assert `lastAppliedPosition` advanced by 5 and `DepthCacheStore` updated. |
| `crashFailover_standbyAcquiresLeaseAndStartsAcceptor` | `FakeLeaseManager.grant()` called on standby. Next event loop cycle must call `MarketDataAcceptor.startAcceptor()`. |
| `crashFailover_depthCacheCurrentImmediatelyAfterPromotion` | Standby has processed N events. Promote via `FakeLeaseManager.grant()`. Assert `DepthCacheStore` reflects all N events without any additional processing. |
| `crashFailover_subscriberReceivesAccurateFirstSnapshot` | After promotion, simulate subscriber `MarketDataRequest`. Assert the snapshot sent equals the current `DepthCacheStore` state. |
| `crashFailover_oldPrimaryCanBeRedployedAsStandby` | After failover, re-create a second `BookChangeConsumer` with `isHeld = false`. It must tail the stream and update its own `DepthCacheStore` without holding the lease. |

---

### `StreamPositionMonotonicIntegrationTest`

**Covers:** AC-MDA-17

| Test Method | Description |
|-------------|-------------|
| `midStreamJoin_doesNotDuplicateEvents` | A `BookChangeConsumer` starts tailing a Chronicle Queue log that already has 100 events. It is positioned at event 50. Assert `lastAppliedPosition` starts at 50 and advances monotonically to 100 after processing; `DepthCacheStore` reflects only events 51–100, not earlier events. |
| `eventPosition_neverDecrements` | Normal processing of 20 events, followed by empty poll cycles, followed by 10 more events. Assert `lastAppliedPosition` sequence is strictly non-decreasing at all checkpoints. |
| `noEventSkipped_afterPositionRestore` | Simulate a `BookChangeConsumer` restart from a previously saved position 40 into a 60-event log. Assert all events 41–60 are applied to `DepthCacheStore` exactly once. |

---

### `DualLeaseHolderPartitionTest`

**Covers:** AC-MDA-19, Rule 4 residual risk

| Test Method | Description |
|-------------|-------------|
| `networkPartition_stalePrimarySupressedAfterOneKeepaliveInterval` | Two `MarketDataLeaseHolder` instances share a `FakeLeaseManager`. Grant lease to both simultaneously (simulating partition). After one keepalive interval, verify that the holder whose `isHeld()` returns `false` (the one that lost the race) does not produce any further snapshot writes in `SnapshotPublisher`. |
| `networkPartition_atMostOneStaleFIXMessagePermitted` | Under the above scenario, count the total number of FIX write attempts from the stale primary after `isHeld()` flips to `false`. Assert count is 0 (synchronous check) or at most 1 (residual GC-pause window). |
| `leaseReleaseAndReacquire_fencingTokenStrictlyIncreases` | Release and re-acquire three times. Each acquisition must produce a strictly greater fencing token than the previous. |

---

## Performance Tests (JMH)

Benchmarks live in `market-marketdata/src/jmh/java/`. Run after `mvn package` with the benchmark JAR.

### `SnapshotPublisherThroughputBenchmark`

**Target:** Measure the overhead of the `isHeld()` guard in the hot publication path.

```java
@State(Scope.Benchmark)
public class SnapshotPublisherThroughputBenchmark {

    private SnapshotPublisher publisher;
    private MarketDataLeaseHolder alwaysHeldLease;
    private DepthCacheStore depthCache;

    @Setup(Level.Trial)
    public void setup() {
        // Wire with InMemoryLeaseManager (isHeld() always true)
        // Pre-populate DepthCacheStore with depth-5 entries for 10 instruments
    }

    @Benchmark
    public void publishSnapshotWithLeaseCheck(Blackhole bh) {
        // One publishSnapshot() call per benchmark iteration
        // Measures: DepthCacheStore read + isHeld() check + FIX encode path
    }
}
```

**Acceptance target:** `publishSnapshot()` call overhead ≤ 5 µs per call at steady state (p99). The market data path is off the matching thread (N-04); the target is a reference point for regression detection, not an NFR threshold.

---

### `LagMonitorCheckLagBenchmark`

**Target:** Verify `checkLag()` cost inside the `BookChangeConsumer` event loop is negligible.

```java
@State(Scope.Benchmark)
public class LagMonitorCheckLagBenchmark {

    private MarketDataStandbyLagMonitor lagMonitor;

    @Setup(Level.Trial)
    public void setup() {
        // Wire with FakeBookChangedStreamPositionProvider
        // Set tail = 1000, lastApplied = 900 (lag = 100)
    }

    @Benchmark
    public long checkLagCost() {
        return lagMonitor.checkLag();
    }
}
```

**Acceptance target:** `checkLag()` ≤ 1 µs per call. Called at ~1 Hz from the event loop; cost is negligible at this rate.

---

## Acceptance Criteria Coverage

| AC ID | Criterion Summary | Covered By |
|-------|------------------|-----------|
| AC-MDA-01 | Chronicle Queue BookChanged write; no fsync | Inherited from Feature 006/009 tests; no new test needed |
| AC-MDA-02 | Topology C: both processes subscribe independently | `StandbyWarmupIntegrationTest` (in-process substitute for Aeron) |
| AC-MDA-03 | Standby tails stream; DepthCache updated; no snapshots published | `BookChangeConsumerLeaseTransitionTest`, `StandbyWarmupIntegrationTest` |
| AC-MDA-04 | On lease acquisition, acceptor starts; accurate snapshot with no rebuild | `BookChangeConsumerLeaseTransitionTest`, `PlannedHandoffIntegrationTest` |
| AC-MDA-05 | SubscriptionRegistry rebuilt organically | `PlannedHandoffIntegrationTest.standbyDepthCacheCurrentAtPromotion` (registry empty at promotion; subscriber re-subscribes) |
| AC-MDA-06 | Lag metric exposed; threshold configurable | `MarketDataStandbyLagMonitorTest`, `StandbyWarmupIntegrationTest` |
| AC-MDA-07 | Handoff blocked if lag exceeds bound | `MarketDataHandoffGateTest`, `PlannedHandoffIntegrationTest.plannedHandoff_blockedWhenLagExceedsMaxBound` |
| AC-MDA-08 | Primary completes in-flight publications then sends Logout | `MarketDataHandoffGateTest.tryHandoff_whenLagBelowLimit_executesHandoffSequence`, `PlannedHandoffIntegrationTest` |
| AC-MDA-09 | Primary releases lease | `MarketDataHandoffGateTest`, `PlannedHandoffIntegrationTest.plannedHandoff_releasesLeaseAfterAllSessionsClosed` |
| AC-MDA-10 | Standby serves accurate first snapshot | `PlannedHandoffIntegrationTest.plannedHandoff_subscriberResubscribeReceivesAccurateSnapshot` |
| AC-MDA-11 | Subscriber Logout/Logon cycle with FIX seq resync | `MarketDataAcceptorHandoffTest.sendLogoutToAllSessions_sendsLogoutToEachActiveSession` |
| AC-MDA-12 | Old primary shuts down; new standby deployed | `UnplannedFailoverIntegrationTest.crashFailover_oldPrimaryCanBeRedployedAsStandby` |
| AC-MDA-13 | Standby tails events during TTL window after crash | `UnplannedFailoverIntegrationTest.crashFailover_standbyTailsEventsDuringLeaseTtlWindow` |
| AC-MDA-14 | After crash failover, FIX acceptor starts with current DepthCache | `UnplannedFailoverIntegrationTest.crashFailover_standbyAcquiresLeaseAndStartsAcceptor`, `crashFailover_depthCacheCurrentImmediatelyAfterPromotion` |
| AC-MDA-15 | Subscribers reconnect; accurate first snapshot | `UnplannedFailoverIntegrationTest.crashFailover_subscriberReceivesAccurateFirstSnapshot` |
| AC-MDA-16 | Repaired primary starts as new standby | `UnplannedFailoverIntegrationTest.crashFailover_oldPrimaryCanBeRedployedAsStandby` |
| AC-MDA-17 | Mid-stream join: no duplicate or dropped event; position monotonic | `BookChangeConsumerPositionTrackingTest`, `StreamPositionMonotonicIntegrationTest` |
| AC-MDA-18 | `isHeld()` checked before each FIX write; false suppresses write, logs WARN, no Logout | `SnapshotPublisherLeaseCheckTest` (full unit coverage) |
| AC-MDA-19 | Under partition, stale primary stops within one keepalive interval; no duplicate book state | `DualLeaseHolderPartitionTest` |

---

## Test Configuration

### JUnit 5 Tags

| Tag | Meaning |
|-----|---------|
| `@Tag("unit")` | Pure unit tests; no I/O; run in `mvn test` (default) |
| `@Tag("integration")` | In-process integration tests; Chronicle Queue temp dir; run in `mvn verify` |
| `@Tag("ha")` | All Feature 013 tests; subset tag for CI filtering |

### Surefire Configuration

```xml
<!-- market-marketdata/pom.xml -->
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <groups>unit</groups>          <!-- only @Tag("unit") in mvn test -->
  </configuration>
</plugin>

<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-failsafe-plugin</artifactId>
  <configuration>
    <groups>integration</groups>   <!-- @Tag("integration") in mvn verify -->
  </configuration>
</plugin>
```

### Topology A Test Profile

All tests use `InMemoryLeaseManager` (or `FakeLeaseManager`) so that no etcd process is required. Tests that validate Topology B Chronicle Queue log tailing use a temporary directory created with `@TempDir`. No Docker is required for any test in this feature.

### Test Isolation

- Each unit test creates its own mock set; no shared static state.
- Integration tests use `@TempDir` for any Chronicle Queue log directories; each test gets a fresh directory.
- All timing in tests uses injected `Clock` or explicit position values rather than `System.currentTimeMillis()` to eliminate non-determinism.
- `FakeLeaseManager` is not thread-safe by design; tests that exercise multi-threaded lease transitions use `CountDownLatch` or `Phaser` for synchronisation.

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|-----------|-------------|-----------|
| Aeron multicast not tested | Topology C (Aeron) integration is not covered; `BookChangedLogTransport` for Aeron requires a live Aeron MediaDriver or embedded driver | Defer Topology C Aeron tests to a separate integration suite requiring Docker/embedded Aeron; mark with `@Tag("aeron")` and exclude from default CI |
| etcd lease TTL timing not tested | `MarketDataLeaseHolderTest` uses `FakeLeaseManager`; real TTL expiry timing under network partition is not verified in automated tests | Manual / canary test using embedded etcd (`io.etcd:jetcd-test`) in a separate `@Tag("etcd")` suite; not required for Feature 013 acceptance |
| QFJ session mock fidelity | `MarketDataAcceptorHandoffTest` mocks QFJ `Session` objects; real QFJ session lifecycle is not exercised | Covered by Feature 005 session integration tests; not duplicated here |
| GC pause residual risk (AC-MDA-19) | The single extra FIX write possible between `isHeld()` and socket write cannot be eliminated in a JVM test; `DualLeaseHolderPartitionTest` can only assert 0 or 1 extra write | The ≤ 1 write tolerance is the accepted design bound (Rule 4); assertion is `assertThat(extraWrites).isLessThanOrEqualTo(1)` |
| `IoDispatcher.awaitDrained()` abstraction | The handoff gate depends on an `IoDispatcher` drain mechanism not yet fully specified in `market-marketdata.md` | Tests mock `IoDispatcher`; the contract (blocks until I/O thread pool has no pending writes) is asserted via call-order verification only |
| `startAcceptor()` idempotency under concurrent calls | If the lease-acquisition watcher thread and the event loop both call `startAcceptor()` concurrently, a race is possible | `MarketDataAcceptorHandoffTest.startAcceptor_idempotent` covers the logical case; thread-safety implementation is tested via a concurrent stress test using `@RepeatedTest(100)` with two threads |
