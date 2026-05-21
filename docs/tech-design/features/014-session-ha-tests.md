# Test Design: Feature 014 — Session HA

> Source: docs/system-design/features/014-session-ha/requirements.md, docs/system-design/features/014-session-ha/design.md, docs/tech-design/features/014-session-ha.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Module | Category | Primary ACs Covered |
|-----------|--------|----------|---------------------|
| `SessionEventLogWatermarkTest` | `market-session` | Unit | AC-SL-02, AC-SL-02b |
| `DuplicateEventFilterTest` | `market-session` | Unit | AC-SL-16 |
| `QuiescenceMonitorTest` | `market-session` | Unit | AC-SL-06 through AC-SL-10 |
| `FileReferencePriceStoreTest` | `market-session` | Unit | startup price reload |
| `JdbcReferencePriceStoreTest` | `market-session` | Unit | startup price reload (JDBC) |
| `MarketAcceptorLogonGateTest` | `market-session` | Unit | AC-SL-04, AC-SL-07, AC-SL-13 |
| `ExecutionReportBuilderDedupTest` | `market-session` | Unit | AC-SL-16 |
| `OrderContextStoreReplayTest` | `market-session` | Unit | AC-SL-01 |
| `EventLogCatchUpReaderTest` | `market-session` | Unit | AC-SL-03, AC-SL-17, AC-SL-02b |
| `MarketConfigValidatorSessionHaTest` | `market-app` | Unit | quiescence config validation |
| `CrashRecoveryIntegrationTest` | `market-app` | Integration | AC-SL-01 through AC-SL-05, AC-SL-15 |
| `LogonGateIntegrationTest` | `market-app` | Integration | AC-SL-04, AC-SL-13, AC-SL-17 |
| `MatchingLayerFailoverDedupTest` | `market-app` | Integration | AC-SL-16 |
| `QuiescenceShutdownIntegrationTest` | `market-app` | Integration | AC-SL-06 through AC-SL-11 |
| `WatermarkFsyncFailureTest` | `market-session` | Unit | AC-SL-02 (failure path) |
| `EventLogGapHandlingTest` | `market-session` | Unit | AC-SL-03 gap edge case |
| `RecoveryTimeoutTest` | `market-session` | Unit | `recovery-timeout-seconds` expiry |
| `ReferencePriceReloadOnRestartTest` | `market-app` | Integration | reference price phase ordering |
| `SessionHaFailoverSystemTest` | `market-system-tests` | System | `inFlightOrderSurvivesSessionFailover` |

---

## Fixtures and Builders

### `WatermarkFileFixture`

Creates and tears down a temporary watermark file for unit tests.

```java
class WatermarkFileFixture {
    Path path;               // auto-created temp path

    // Writes a valid 8-byte big-endian long
    WatermarkFileFixture withPosition(long position);

    // Writes fewer or more bytes to simulate a corrupt file
    WatermarkFileFixture withCorruptContent(byte[] bytes);

    // Deletes the file to simulate an absent watermark
    WatermarkFileFixture asAbsent();
}
```

### `FakeMatchingEventSource`

Produces `MatchingEvent` stubs with controlled `eventSeqNo`, `orderId`, `shardId`, and `execType` values for catch-up and dedup tests. Uses Mockito stubs rather than SBE flyweights since the tested classes consume the interface, not the wire encoding.

```java
class FakeMatchingEventSource {
    // Returns a list of mock MatchingEvent objects with sequential eventSeqNo
    List<MatchingEvent> events(int count, int startSeqNo, int shardId);

    // Returns an event with eventSeqNo=0 (Topology A mode)
    MatchingEvent topologyAEvent();
}
```

### `FakeOrderContextStore`

Minimal in-memory stub implementing the `OrderContextStore` read interface for catch-up tests. Pre-loaded with `OrderContext` entries keyed on `orderId`.

### `FakeChronicleQueueTailer`

Wraps a `List<MatchingEvent>` as a tailer to avoid Chronicle Queue on-disk dependencies in unit tests. Advances an index on each `read()` call; returns null when exhausted. Tracks the starting position to verify watermark-based positioning.

### `QuiescenceStateBuilder`

Builds controlled state for `QuiescenceMonitor` tests by wiring stub `SessionDispatcher`, `ActiveRfqSet`, and `SpscArrayQueue` instances with configurable command-rate, RFQ-count, and queue-depth responses.

```java
class QuiescenceStateBuilder {
    QuiescenceStateBuilder withCommandRate(int commandsPerSecond);
    QuiescenceStateBuilder withActiveRfqs(int count);
    QuiescenceStateBuilder withOutboundDepth(int totalDepth);
    QuiescenceMonitor build(int minQuietSeconds, int maxWaitSeconds,
                            QuiescenceTimeoutAction action,
                            GracefulShutdownCallback callback);
}
```

### `FakeQfjSession`

Mockito-backed stub of the QFJ `Session` for unit tests that need to verify `Session.send()` or `Session.sendToTarget(Logout)` calls without a real QFJ acceptor socket. Records all calls for later assertion.

### `InstrumentBuilder` / `SessionConfigBuilder`

Thin builders for `InstrumentConfig` and `SessionConfig` records used in `MarketConfigValidator` tests.

---

## Unit Tests

### `SessionEventLogWatermarkTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `readReturnsStoredPosition` | `read()` returns the `long` written by a prior `advance()` | AC-SL-02 |
| `advancePersistsVieFsync` | After `advance(N)` the underlying file contains the big-endian encoding of N; verifies `FileChannel.force(true)` is called (spy or verify via file content) | AC-SL-02 |
| `readAbsentFileReturnsZeroAndLogsWarn` | Absent watermark file: `read()` returns 0; a WARN log entry is emitted naming the path and detected byte count | AC-SL-02b |
| `readCorruptFileTooShortReturnsZeroAndLogsWarn` | File with 4 bytes: `read()` returns 0; WARN log includes detected byte count | AC-SL-02b |
| `readCorruptFileTooLongReturnsZeroAndLogsWarn` | File with 16 bytes: `read()` returns 0; WARN log includes detected byte count | AC-SL-02b |
| `advanceFsyncFailureThrowsWatermarkFsyncException` | Inject a filesystem that forces `FileChannel.force()` to throw `IOException`; `advance()` must throw `WatermarkFsyncException` | AC-SL-02 |
| `lastKnownPositionReturnsConstructionTimeValue` | `lastKnownPosition()` returns the value read at construction; a subsequent `advance()` does not change it | AC-SL-02 |
| `readRoundTripLargePosition` | `advance(Long.MAX_VALUE - 1)` followed by `read()` returns the same value | AC-SL-02 |

### `DuplicateEventFilterTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `acceptsFirstEventWithPositiveSeqNo` | `accept()` returns true for the first event on a shard | AC-SL-16 |
| `acceptsStrictlyIncreasingSeqNo` | Accepts N, then N+1, then N+2 for the same shard | AC-SL-16 |
| `rejectsDuplicateSeqNo` | After accepting N, `accept()` returns false for N again | AC-SL-16 |
| `rejectsLowerSeqNo` | After accepting 10, `accept()` returns false for 8 | AC-SL-16 |
| `acceptsZeroSeqNoAlways` | `eventSeqNo=0` (Topology A) always returns true regardless of high-water state | AC-SL-16 |
| `shardIsolation` | Accepting seqNo=5 on shard 0 does not affect shard 1 | AC-SL-16 |
| `primeFromCatchUpSetsHighWater` | `primeFromCatchUp(shardId, 100)` causes subsequent `accept()` for seqNo=100 to return false | AC-SL-16 |
| `primeFromCatchUpIgnoresLowerValue` | `primeFromCatchUp(shardId, 50)` after manually accepting seqNo=80 does not lower the mark | AC-SL-16 |
| `multipleShardIndependentHighWaterMarks` | Each shard maintains its own `lastProcessedEventSeqNo`; no cross-shard interference | AC-SL-16 |

### `ExecutionReportBuilderDedupTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `buildReturnNullForDuplicateEvent` | When `DuplicateEventFilter.accept()` returns false, `build()` returns null | AC-SL-16 |
| `buildProceedsForNonDuplicateEvent` | When `DuplicateEventFilter.accept()` returns true, `build()` produces a non-null `ExecutionReport` | AC-SL-16 |
| `duplicateEventDoesNotInvokeOrderContextStore` | When a duplicate is detected, `OrderContextStore.get()` is never called (verified via Mockito `verify(never())`) | AC-SL-16 |

### `MarketAcceptorLogonGateTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `logonRejectedBeforeRecoveryComplete` | With `recoveryComplete=false`, `onLogon()` sends FIX Logout and throws `RejectLogon` | AC-SL-04 |
| `logonAcceptedAfterSetRecoveryComplete` | After `setRecoveryComplete()`, `onLogon()` does not throw `RejectLogon` | AC-SL-04 |
| `logonRejectedDuringQuiescenceWaiting` | With `quiescenceWaiting=true`, `onLogon()` for a new session rejects with "Planned maintenance" text | AC-SL-07 |
| `existingSessionNotAffectedByQuiescenceWaiting` | `quiescenceWaiting=true` does not trigger logout on a session that is already connected (checked via `onMessage()` path, not `onLogon()`) | AC-SL-07 |
| `setRecoveryCompleteIsVisibleAcrossThreads` | `setRecoveryComplete()` from one thread; a second thread calling `onLogon()` sees `recoveryComplete=true` (volatile happens-before guarantee verified behaviourally) | AC-SL-04 |
| `quiescenceWaitingFlagBlocksOnlyNewLogons` | Flag set after two sessions are connected; neither existing session receives an unsolicited Logout | AC-SL-07 |

### `QuiescenceMonitorTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `declaresQuiescenceAfterMinQuietSeconds` | When all three conditions are 0 for `minQuietSeconds` iterations, `GracefulShutdownCallback` is invoked | AC-SL-08 |
| `resetsQuietCounterOnCommandRateSpike` | A single non-zero command rate sample resets the quiet counter to zero | AC-SL-08 |
| `resetsQuietCounterOnActiveRfq` | A non-zero active RFQ count resets the quiet counter | AC-SL-08 |
| `resetsQuietCounterOnNonEmptyOutboundQueue` | A non-zero total outbound depth resets the quiet counter | AC-SL-08 |
| `allThreeConditionsMustHoldSimultaneously` | Two conditions quiescent and one active: no quiescence declared | AC-SL-08 |
| `alertModeIncrementsCounterOnTimeout` | With `timeout-action=ALERT` and `maxWaitSeconds=1`, after one timeout cycle the `session.quiescence.timeout.total` counter is incremented and a WARN is logged | AC-SL-10 |
| `alertModeContinuesWaitingAfterTimeout` | With `timeout-action=ALERT`, `GracefulShutdownCallback` is NOT called even after `maxWaitSeconds` elapses | AC-SL-10 |
| `forceModeTriggerShutdownAfterTimeout` | With `timeout-action=FORCE` and `maxWaitSeconds=1`, `GracefulShutdownCallback` is called after the timeout fires | AC-SL-10 |
| `countersUpdatedEachSample` | Agrona counters for command rate, active RFQs, and outbound depth reflect the values sampled on each iteration | AC-SL-09 |
| `blockingConditionLoggedAtWarn` | WARN log entry names the specific blocking condition (e.g. "active RFQs=3") when timeout fires in ALERT mode | AC-SL-09 |
| `unlimitedWaitWhenMaxWaitSecondsIsZero` | With `maxWaitSeconds=0`, no timeout fires after any number of non-quiescent samples; `GracefulShutdownCallback` is never called prematurely | AC-SL-10 |

### `OrderContextStoreReplayTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `replayRebuildsActiveOrders` | After `replay()`, `byOrderId` contains all orders whose log entries have non-terminal status | AC-SL-01 |
| `replayRetainsTerminalOrderInClOrdIdIndex` | A TERMINAL log entry causes removal from `byOrderId` but retention in `byClOrdId` | AC-SL-01 |
| `replayFromEmptyLogProducesEmptyStore` | Empty Chronicle Queue log: `replay()` leaves both maps empty without error | AC-SL-01 |
| `replayAppliesAllEntriesInOrder` | Log with NEW then FILL then TERMINAL for the same orderId: final state reflects TERMINAL entry | AC-SL-01 |
| `replayChronicleQueueReadErrorThrowsOrderContextReplayException` | Injecting a Chronicle Queue tailer that throws on read causes `OrderContextReplayException` | AC-SL-01 |
| `replayFullLogWithMultipleSessionIds` | Orders interleaved across multiple sessions are all correctly rebuilt | AC-SL-01 |

### `EventLogCatchUpReaderTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `runProcessesAllEventsFromWatermarkToTail` | `run()` invokes `ExecutionReportBuilder.build()` and `Session.send()` for each event after the watermark | AC-SL-03 |
| `runAdvancesWatermarkAfterCompletion` | After `run()`, `SessionEventLogWatermark.lastKnownPosition()` equals the tail position | AC-SL-03 |
| `runPrimesDuplicateEventFilterAtEnd` | After `run()`, `DuplicateEventFilter` has a high-water mark equal to the maximum `eventSeqNo` in the catch-up range | AC-SL-16 |
| `runSkipsEventsBeforeWatermark` | When `FakeChronicleQueueTailer` starts at the watermark position, events before it are not passed to `ExecutionReportBuilder` | AC-SL-03 |
| `runLogsErrorAndContinuesOnGap` | When the tailer signals a gap (earliest segment beyond watermark), ERROR is logged with the gap range and replay continues from earliest available | AC-SL-03 |
| `sessionSendFailureThrowsCatchUpSendException` | `FakeQfjSession` configured to throw on `send()`; `run()` propagates `CatchUpSendException` | AC-SL-03 |
| `recoveryTimeoutExpiryThrowsCatchUpTimeoutException` | `recoveryTimeoutMs=1`; `FakeChronicleQueueTailer` simulates slow replay; `run()` throws `CatchUpTimeoutException` | `recovery-timeout-seconds` |
| `runIgnoresRecoveryFenceOrphanRange` | When a `RECOVERY_FENCE` event is present, orphaned events before it are skipped without `ExecutionReport` generation | AC-SL-03 |
| `runWithZeroEventsInRange` | No events between watermark and tail: `run()` completes without calling `Session.send()`; watermark advances to tail | AC-SL-03 |

### `WatermarkFsyncFailureTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `fsyncIoExceptionPropagatesAsWatermarkFsyncException` | `FileChannel.force(true)` throws `IOException`; `advance()` wraps it in `WatermarkFsyncException` | AC-SL-02 |
| `processTerminationCalledOnFsyncFailure` | The caller (startup orchestrator or live-operation loop) catches `WatermarkFsyncException` and calls `System.exit` or a configurable `FatalErrorHandler` | AC-SL-02 |

### `EventLogGapHandlingTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `gapIncrementsSesionEventLogGapTotalCounter` | Gap condition increments the `session.event.log.gap.total` Agrona counter by 1 | AC-SL-03 |
| `gapLogsErrorWithAffectedRange` | ERROR log entry includes the gap's start and end positions | AC-SL-03 |
| `gapDoesNotTerminateProcess` | Process continues and processes events from earliest available segment after a gap | AC-SL-03 |

### `RecoveryTimeoutTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `timeoutZeroMeansUnlimited` | `recovery-timeout-seconds=0` (unlimited): `run()` does not throw `CatchUpTimeoutException` even after extended replay | config |
| `positiveTimeoutExpiresOnSlowReplay` | `recovery-timeout-seconds=1` with a simulated slow tailer: `run()` throws `CatchUpTimeoutException` | config |

### `FileReferencePriceStoreTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `loadIntoPopulatesCacheFromCsv` | `loadInto()` reads all instrument lines and populates `LastTradePriceCache` correctly | startup price phase |
| `persistWritesAllInstrumentsToCsv` | `persist()` writes one line per instrument in the expected CSV format | graceful shutdown |
| `loadIntoSkipsMalformedLineWithWarn` | A line with missing fields is skipped; WARN is logged; other lines are loaded | startup price phase |
| `loadIntoNoOpWhenFileAbsent` | Missing file: `loadInto()` logs WARN and returns without populating cache | startup price phase |
| `persistOverwritesExistingFile` | `persist()` replaces the file contents; no stale lines remain | graceful shutdown |

### `JdbcReferencePriceStoreTest`

Uses H2 in-memory database.

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `loadIntoPopulatesCacheFromTable` | `loadInto()` reads all rows from `market_reference_prices` and populates `LastTradePriceCache` | startup price phase |
| `persistUpsertsMissingRow` | `persist()` INSERTs a row for an instrument not yet in the table | graceful shutdown |
| `persistUpdatesExistingRow` | `persist()` UPDATEs the existing row for an instrument already in the table | graceful shutdown |
| `persistFailureLogsWarnAndContinues` | JDBC exception during `persist()` is caught; WARN is logged; shutdown does not abort | graceful shutdown |

### `MarketConfigValidatorSessionHaTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `topologyBRequiresMinQuietSeconds` | `Topology.MULTI_PROCESS_LOCAL` without `min-quiet-seconds`: validator rejects with specific message | config validation |
| `topologyCRequiresMinQuietSeconds` | `Topology.MULTI_MACHINE` without `min-quiet-seconds`: validator rejects with specific message | config validation |
| `topologyADoesNotRequireMinQuietSeconds` | `Topology.SINGLE_PROCESS` without `min-quiet-seconds`: validator passes | config validation |
| `referenceStorTypeFileRequiresFilePath` | `store-type=FILE` without `file-path`: validator rejects with message referencing the missing key | config validation |
| `referenceStoreTypeNoneDoesNotRequireFilePath` | `store-type=NONE` without `file-path`: validator passes | config validation |
| `recoveryTimeoutSecondsNegativeIsRejected` | `recovery-timeout-seconds=-1`: validator rejects | config validation |
| `validConfigPassesAllChecks` | Complete valid Topology B config passes all new validator checks | config validation |

---

## Integration Tests

Integration tests run in Topology A with persistence enabled via embedded Chronicle Queue (temp directories). No Docker or external infrastructure is required unless JDBC variants are exercised with H2.

### `CrashRecoveryIntegrationTest`

**Setup:** A minimal Spring Boot context with Topology B/C configuration wired against local temp-directory Chronicle Queue files. A stub matching-layer `RecoveryHealthIndicator` is injected to control the `RECOVERED` signal.

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `orderContextStoreRebuiltFromLog` | After writing N `OrderContext` entries to the Chronicle Queue append log, a fresh `OrderContextStore.replay()` rebuilds all N entries with correct field values | AC-SL-01 |
| `fullReplayRequired_partialLogIsRejected` | Simulating a corrupt mid-log entry causes `OrderContextReplayException` and process abort | AC-SL-01 |
| `eventLogCatchUpWritesExecutionReportsToQfjFileStore` | After an event-log catch-up, QFJ `FileStore` contains the expected `ExecutionReport` messages in sequence-number order | AC-SL-03 |
| `fillsDuringOutagePresentInFileStoreOnRestart` | Matching layer produces 50 fills while the session process is simulated as down; on restart, catch-up stores all 50 reports; QFJ can replay them | AC-SL-15 |
| `qfjSessionStateRestoredFromFileStore` | Restart scenario: QFJ `FileStore` is loaded before acceptor opens; sequence numbers match the pre-shutdown values | AC-SL-05 |
| `catchUpBlocksUntilMatchingRecoveredSignal` | Stub health indicator starts at `DOWN`; catch-up must not begin; when flipped to `RECOVERED`, catch-up proceeds | AC-SL-17 |
| `watermarkAdvancedAfterCatchUpCompletes` | After catch-up, watermark file contains the tail position of the event log | AC-SL-02 |
| `restartWithCorruptWatermarkReplayFromStart` | Corrupt watermark file: catch-up begins from earliest available segment; WARN logged; no exception thrown | AC-SL-02b |
| `stopOrderFillDuringOutageDeliveredViaResendRequest` | Stop order triggers while session is down; event-log catch-up stores the fill `ExecutionReport`; QFJ resend replays it correctly | AC-SL-15 |

### `LogonGateIntegrationTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `logonRejectedDuringOrderContextStoreReplay` | While `OrderContextStore.replay()` is in progress, a Logon attempt receives `Logout` and is rejected | AC-SL-04 |
| `logonRejectedDuringEventLogCatchUp` | While `EventLogCatchUpReader.run()` is in progress, a Logon attempt is rejected | AC-SL-04 |
| `logonAcceptedAfterBothPhasesComplete` | After `OrderContextStore` replay and event-log catch-up both complete, Logon succeeds | AC-SL-04 |
| `logonBlockedUntilMatchingLayerRecovered` | Session-layer recovery complete but matching-layer `RECOVERED` not yet signalled: Logon is rejected | AC-SL-17 |
| `crashRecoveryDoesNotEnterQuiescenceMode` | After a crash restart (not a planned update signal), `quiescenceWaiting` remains false; existing Logon is not rejected for quiescence reasons | AC-SL-13 |

### `MatchingLayerFailoverDedupTest`

**Setup:** An in-process session handler fed events directly (bypassing QFJ transport). Events from a simulated "old primary" SPSC queue are followed by the same events from a simulated "new primary".

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `duplicateEventsAfterFailoverNotDeliveredToClient` | Events with `eventSeqNo` ≤ `lastProcessedEventSeqNo[shard]` are discarded; zero duplicate `ExecutionReport`s reach the FIX session | AC-SL-16 |
| `newEventsAfterFailoverAreDelivered` | Events with `eventSeqNo` beyond the high-water mark are delivered normally after failover | AC-SL-16 |
| `dedupGuardPrimedFromCatchUp` | Events that were processed during catch-up are correctly filtered when the same `eventSeqNo` values arrive on the live SPSC queue | AC-SL-16 |
| `sessionEventDuplicateTotalCounterIncrementedPerDiscard` | `session.event.duplicate.total` Agrona counter increments by exactly N for N discarded events | AC-SL-16 |
| `topologyAZeroSeqNoNeverFiltered` | With `eventSeqNo=0` (Topology A), events are never discarded regardless of prior state | AC-SL-16 |

### `QuiescenceShutdownIntegrationTest`

**Setup:** Minimal wired session context with controllable command submission, RFQ set, and outbound queue depth.

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `operatorSignalSetsQuiescenceWaitingMode` | After operator signal, `MarketAcceptor.quiescenceWaiting=true`; existing sessions unaffected; new Logon rejected | AC-SL-06, AC-SL-07 |
| `quiescenceReachedAfterMinQuietSeconds` | When all conditions = 0 for `min-quiet-seconds`, `GracefulShutdownCallback` is invoked | AC-SL-08 |
| `gracefulShutdownSendsLogoutToAllSessions` | On quiescence, FIX Logout is sent to all connected sessions (verified via `FakeQfjSession`) | AC-SL-11 |
| `watermarkRecordedAtCurrentTailOnShutdown` | After graceful shutdown, watermark file equals the event log tail position at shutdown time | AC-SL-11 |
| `referencePricePersistedOnShutdown` | With `store-type=FILE`, `ReferencePriceStore.persist()` is called during shutdown sequence step 4 | AC-SL-11 |
| `alertTimeoutMetricIncrements` | `timeout-action=ALERT`, quiescence never reached: `session.quiescence.timeout.total` increments each timeout cycle | AC-SL-10 |
| `forceTimeoutProceedsWithLogout` | `timeout-action=FORCE`: after `max-wait-seconds`, graceful shutdown proceeds without quiescence | AC-SL-10 |
| `quiescenceMonitorReportsBlockingConditionInLogs` | WARN log entry contains the name of the blocking condition while waiting | AC-SL-09 |

### `ReferencePriceReloadOnRestartTest`

| Method | Assertion Concept | AC |
|--------|------------------|----|
| `referencePriceLoadedBeforeEventLogCatchUp` | Injecting a `ReferencePriceStore` that tracks call order: `loadInto()` is called before `EventLogCatchUpReader.run()` | phase ordering (design §3.1) |
| `priceBandCheckDuringCatchUpUsesRestoredPrice` | An event processed during catch-up whose price would fail the price band check if no reference price were loaded is correctly evaluated with the loaded reference price | phase ordering |

---

## Performance Tests (JMH)

JMH benchmarks live in `market-session` under `src/jmh/java/`. Run after `mvn package` with the shaded benchmark JAR.

Note: Session-HA performance tests target the dedup filter (hot path) and the watermark write (periodic path). The catch-up reader and quiescence monitor are inherently off-critical-path and are not JMH-benchmarked; their latency tolerance is measured by integration test wall-clock assertions.

### `DuplicateEventFilterBenchmark`

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public boolean acceptNewEvent(BenchmarkState state) {
    // Pre-allocated MatchingEvent with monotonically increasing eventSeqNo
    return state.filter.accept(state.nextEvent(), state.shardId);
}

@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public boolean acceptDuplicateEvent(BenchmarkState state) {
    // Same eventSeqNo each call — always rejected
    return state.filter.accept(state.duplicateEvent, state.shardId);
}
```

**Target:** Both `accept()` paths must achieve throughput > 50 million ops/s (< 20 ns per call) since this runs on every event drained from the session SPSC queue. The accept-duplicate path must be no slower than the accept-new path.

**Zero-allocation requirement:** `@GC.Alloc` assertion in `@Setup` verifies no heap allocation occurs per `accept()` call (consistent with N-03 requirements for the session thread's event-drain path).

### `SessionEventLogWatermarkBenchmark`

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public void advance(BenchmarkState state) throws Exception {
    // Measures fsync latency; expected to be ~0.5–5 ms per call on a local SSD
    state.watermark.advance(state.position++);
}
```

**Target:** Not a hot-path benchmark. Documents baseline fsync latency on test hardware. Used to calibrate `SessionEventLogWatermark.advance()` call frequency (advance after each event batch, not per-event).

---

## Acceptance Criteria Coverage

| AC ID | Criterion Summary | Test Class(es) | Test Methods |
|-------|------------------|----------------|--------------|
| AC-SL-01 | `OrderContextStore` rebuilt from Chronicle Queue log from beginning | `OrderContextStoreReplayTest`, `CrashRecoveryIntegrationTest` | `replayRebuildsActiveOrders`, `orderContextStoreRebuiltFromLog`, `fullReplayRequired_partialLogIsRejected` |
| AC-SL-02 | Watermark fsynced after each batch; fsync failure terminates process | `SessionEventLogWatermarkTest`, `WatermarkFsyncFailureTest` | `advancePersistsVieFsync`, `fsyncIoExceptionPropagatesAsWatermarkFsyncException`, `processTerminationCalledOnFsyncFailure` |
| AC-SL-02b | Absent/corrupt watermark: WARN logged; catch-up from earliest segment | `SessionEventLogWatermarkTest`, `CrashRecoveryIntegrationTest` | `readAbsentFileReturnsZeroAndLogsWarn`, `readCorruptFileTooShortReturnsZeroAndLogsWarn`, `restartWithCorruptWatermarkReplayFromStart` |
| AC-SL-03 | Missed `MatchingEvent`s processed on restart; stored in QFJ `FileStore` | `EventLogCatchUpReaderTest`, `CrashRecoveryIntegrationTest` | `runProcessesAllEventsFromWatermarkToTail`, `eventLogCatchUpWritesExecutionReportsToQfjFileStore` |
| AC-SL-17 | Catch-up blocked until matching layer emits RECOVERED | `EventLogCatchUpReaderTest`, `LogonGateIntegrationTest`, `CrashRecoveryIntegrationTest` | `catchUpBlocksUntilMatchingRecoveredSignal`, `logonBlockedUntilMatchingLayerRecovered` |
| AC-SL-04 | Logon gated until both recovery phases complete | `MarketAcceptorLogonGateTest`, `LogonGateIntegrationTest` | `logonRejectedBeforeRecoveryComplete`, `logonAcceptedAfterSetRecoveryComplete`, `logonAcceptedAfterBothPhasesComplete` |
| AC-SL-05 | QFJ session state loaded on restart; sequence number resynchronisation | `CrashRecoveryIntegrationTest` | `qfjSessionStateRestoredFromFileStore` |
| AC-SL-06 | Operator can signal update intent; session enters quiescence-waiting mode | `QuiescenceMonitorTest`, `QuiescenceShutdownIntegrationTest` | `operatorSignalSetsQuiescenceWaitingMode` |
| AC-SL-07 | In quiescence-waiting mode, new Logon rejected; existing sessions continue | `MarketAcceptorLogonGateTest`, `QuiescenceShutdownIntegrationTest` | `logonRejectedDuringQuiescenceWaiting`, `existingSessionNotAffectedByQuiescenceWaiting` |
| AC-SL-08 | Quiescence detected when all three conditions = 0 for `min-quiet-seconds` | `QuiescenceMonitorTest`, `QuiescenceShutdownIntegrationTest` | `declaresQuiescenceAfterMinQuietSeconds`, `allThreeConditionsMustHoldSimultaneously` |
| AC-SL-09 | `QuiescenceMonitor` reports blocking conditions as metrics and structured logs | `QuiescenceMonitorTest`, `QuiescenceShutdownIntegrationTest` | `countersUpdatedEachSample`, `blockingConditionLoggedAtWarn`, `quiescenceMonitorReportsBlockingConditionInLogs` |
| AC-SL-10 | Max-wait timeout triggers ALERT or FORCE | `QuiescenceMonitorTest`, `QuiescenceShutdownIntegrationTest` | `alertModeIncrementsCounterOnTimeout`, `alertModeContinuesWaitingAfterTimeout`, `forceModeTriggerShutdownAfterTimeout` |
| AC-SL-11 | On quiescence, Logout sent, connections closed, watermark recorded, shutdown clean | `QuiescenceShutdownIntegrationTest` | `gracefulShutdownSendsLogoutToAllSessions`, `watermarkRecordedAtCurrentTailOnShutdown`, `referencePricePersistedOnShutdown` |
| AC-SL-12 | Session layer crash does not affect matching layer | Architectural — verified by project topology design; covered by Feature 012 tests | n/a (no session-layer test needed) |
| AC-SL-13 | After crash, crash recovery executes; quiescence gating does not apply | `LogonGateIntegrationTest` | `crashRecoveryDoesNotEnterQuiescenceMode` |
| AC-SL-14 | Clients reconnect after crash; fills available via `ResendRequest` | `CrashRecoveryIntegrationTest` | `fillsDuringOutagePresentInFileStoreOnRestart` |
| AC-SL-15 | Fills during session outage captured in event log; delivered via catch-up | `CrashRecoveryIntegrationTest` | `fillsDuringOutagePresentInFileStoreOnRestart`, `stopOrderFillDuringOutageDeliveredViaResendRequest` |
| AC-SL-16 | Duplicate `MatchingEvent`s after matching-layer failover discarded; no duplicate `ExecutionReport`s | `DuplicateEventFilterTest`, `ExecutionReportBuilderDedupTest`, `MatchingLayerFailoverDedupTest` | Full dedup test suite |

---

## Test Configuration

### Module placement

All unit tests in: `market-session/src/test/java/com/soliscode/market/session/`
All integration tests in: `market-app/src/test/java/com/soliscode/market/app/`
JMH benchmarks in: `market-session/src/jmh/java/com/soliscode/market/session/`

### JUnit 5 tags

| Tag | Used For |
|-----|----------|
| `@Tag("unit")` | All unit tests in `market-session` |
| `@Tag("integration")` | All integration tests in `market-app` |
| `@Tag("benchmark")` | JMH benchmark discovery (excluded from `mvn test`) |

Run only unit tests: `mvn test -Dgroups=unit`
Run only integration tests: `mvn test -Dgroups=integration`

### Temporary file management

All tests that create Chronicle Queue files or watermark files use JUnit 5's `@TempDir` to provision a per-test temp directory. No test writes to the working directory or relies on state from a prior test.

### Fake time in `QuiescenceMonitorTest`

`QuiescenceMonitor` must accept an injectable `Clock` (or `LongSupplier` for `nanoTime`) to allow tests to advance time without real `Thread.sleep()` or `LockSupport.parkNanos()` calls. The monitor's internal sample loop is parameterised by the clock; tests inject a controlled clock that advances one second per iteration.

### H2 schema setup for JDBC tests

`JdbcReferencePriceStoreTest` applies the Flyway migration `V2__add_reference_prices.sql` to an H2 in-memory datasource using `Flyway.configure().dataSource(...).load().migrate()` in a `@BeforeEach` method. The datasource is created fresh per test method to avoid cross-test pollution.

### Stub Chronicle Queue tailer injection

`EventLogCatchUpReader` and `OrderContextStore` receive their Chronicle Queue tailers via constructor injection. Unit tests inject `FakeChronicleQueueTailer` (no on-disk files); integration tests inject real Chronicle Queue tailers pointing at `@TempDir` directories.

### Spring Boot integration test slice

`CrashRecoveryIntegrationTest` and `QuiescenceShutdownIntegrationTest` use `@SpringBootTest(classes = {TopologyBCConfiguration.class, ...})` with a minimal set of beans: session-HA classes under test, `FakeQfjSession`, and an in-memory `CountersManager`. The full `MarketApplication` context is not loaded. `@ActiveProfiles("topology-bc")` activates Topology B/C wiring.

---

## Gaps and Risks

| Gap / Risk | Severity | Mitigation |
|------------|----------|------------|
| **`Session.send()` during catch-up requires a real or realistic QFJ session.** `FakeQfjSession` must accurately reproduce QFJ's sequence-number allocation and `FileStore` write behaviour; an inaccurate stub could pass tests that fail in production. | High | Integration tests (`CrashRecoveryIntegrationTest`) use a real embedded QFJ `FileStore` backed by `@TempDir`; only unit tests use `FakeQfjSession`. |
| **Chronicle Queue version compatibility.** `FakeChronicleQueueTailer` must match the real tailer API; Chronicle Queue API changes between versions could silently break the fake. | Medium | Pin Chronicle Queue version in the parent POM (already done per Feature 009); review fake on each Chronicle Queue upgrade. |
| **`QuiescenceMonitor` time-based tests are fragile.** Real-time sampling introduces flakiness in CI; clock injection must be part of the production class, not a test-only subclass. | High | `QuiescenceMonitor` constructor accepts an injectable `Clock`; production wiring passes `Clock.systemUTC()`; tests pass a controlled clock. |
| **`WatermarkFsyncFailureTest` requires filesystem-level fault injection.** Standard `FileChannel` cannot be easily mocked via Mockito (final class). | Medium | Wrap `FileChannel.force()` in a package-private `FsyncOperation` functional interface injected at construction time; tests inject a throwing lambda. |
| **Matching-layer `RecoveryHealthIndicator` polling in integration tests.** Tests that assert catch-up blocks on `RECOVERED` need a controllable health indicator without a real matching process. | Medium | Inject a `Supplier<Boolean>` (`matchingLayerRecovered`) into the startup orchestrator; integration tests flip it programmatically after asserting the blocking behaviour. |
| **`DuplicateEventFilterBenchmark` allocation assertion.** JMH does not natively fail on allocation; the "zero allocation" assertion requires a custom JMH profiler or external tooling. | Low | Use JMH's `-prof gc` to verify `alloc.rate` ≈ 0 in the benchmark run; document as a manual CI step until a JMH allocation profiler integration is added. |
| **Event log gap scenario in integration tests.** Simulating a log gap (trimmed segment) requires Chronicle Queue segment management that may be Chronicle-version-specific. | Medium | Use `FakeChronicleQueueTailer` for gap unit tests; mark the gap integration test as `@Disabled("requires Chronicle Queue segment trim support")` until a reliable trim API is identified. |
| **Topology C (`EventLogRelayTransport`) not covered.** This feature's catch-up uses `EventLogRelayTransport` in Topology C; no integration test exercises the relay. | Medium | Capture as a known gap; add a Topology C catch-up integration test in Feature 018 (Topology C transport) or a dedicated network-transport test module. |
