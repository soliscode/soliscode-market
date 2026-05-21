# Test Design: Feature 009 — Persistence and Crash Recovery

> Source: docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/features/009-persistence/requirements.md, docs/system-design/features/009-persistence/design.md, docs/tech-design/features/009-persistence.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

### market-matching module

| Test Class | Category | Primary Focus |
|------------|----------|---------------|
| `WatermarkStoreTest` | Unit | File read/write, atomic update, corrupt/absent file handling |
| `SnapshotWriterTest` | Unit | Phase 1 serialization into pre-allocated buffer, CRC32 trailer, naming convention |
| `SnapshotLoaderTest` | Unit | CRC32 verification, multi-snapshot selection, degraded-mode fallback |
| `SequencerLogReplayerTest` | Unit | Idempotency guard (P-02), replay-start position calculation, skip-on-seqNo-leq |
| `EventLogWriterTest` | Unit | Topology A no-op, eventSeqNo assignment, append failure policy |
| `InstrumentProcessorPersistenceTest` | Unit | lastAppliedSeqNo tracking, watermark write interval, RECOVERY_FENCE emission condition |
| `RecoveryFenceTest` | Unit | P-19b (orphan detection), P-19c (clean watermark, no fence) |
| `SnapshotSchedulerTest` | Unit | Skip policy, consecutive-skip WARN, buffer overflow guard |
| `CrashRecoveryIntegrationTest` | Integration | SC-11: full crash + restart, order book correctness |
| `ExactlyOnceReplayIntegrationTest` | Integration | SC-12: command logged but not processed, applied exactly once |
| `SnapshotTrimIntegrationTest` | Integration | SC-13: snapshot + log segment trim + reload-from-snapshot |
| `OrphanEventFenceIntegrationTest` | Integration | P-19: orphan entries, RECOVERY_FENCE, audit consumer skip range |
| `AuditConsumerFenceSkipTest` | Integration | P-19c/d: AuditEventConsumer skips orphan range, idempotent write |
| `GtdRecoveryExpiryIntegrationTest` | Integration | P-20: expired GTD orders cancelled before Logon gate opens |

### market-sequencer module

| Test Class | Category | Primary Focus |
|------------|----------|---------------|
| `SequenceNumberStoreTest` | Unit | 8-byte big-endian write, FileChannel.force, absent/corrupt file policies (P-12) |
| `SequencerLogWriterTest` | Unit | Chronicle Queue append, write-order invariant (log before store update) |
| `SequencerLogWriterReplayTest` | Unit | Not yet written — unblocked as of 2026-04-28 (`SequencerLogReplayer` now exists). Plan: write commands → restart → replay log → assert order book reconstructed. |
| `SequencerRestartIntegrationTest` | Integration | AC-P-12: restart from log-tail seqNo + 1; WARN when store > log tail |
| `PersistenceRecoverySystemTest` | System | `should_recoverRestingOrders_afterRestart`, `should_recoverAndMatchAfterRestart` — verifies persistence wiring in-process. Full context-restart recovery deferred to a two-context harness. |

### market-session module

| Test Class | Category | Primary Focus |
|------------|----------|---------------|
| `OrderContextStoreTopologyATest` | Unit | AC-P-09: no Chronicle Queue opened, no files created in Topology A |
| `OrderContextStoreReplayTest` | Unit | Full replay from beginning, TERMINAL entries, P-08 hard requirement |
| `OrderContextSnapshotOptionATest` | Unit | AC-P-16a/c: EOD compaction content (TERMINAL only, no live orders), log segment deletion |
| `OrderContextSnapshotOptionBTest` | Unit | AC-P-16b/d: periodic compaction content (live + TERMINAL within D-1 window) |
| `OrderContextSnapshotLoadTest` | Unit | AC-P-16e/f: load from valid snapshot, corrupt fallback, degraded full replay |
| `DuplicateEventFilterTest` | Unit | AC-P-17b: eventSeqNo <= last processed discarded, counter incremented |
| `DuplicateEventFilterTopologyATest` | Unit | AC-P-17c: eventSeqNo == 0, guard disabled, all events pass through |
| `EventLogCatchUpReaderTest` | Unit | AC-P-17d: lastProcessedEventSeqNo initialized from catch-up position |
| `SessionEventLogWatermarkTest` | Unit | File write/read, fsync policy, FATAL on force failure |
| `ReferencePriceStoreFileTest` | Unit | AC-P-15: persist at close, load on startup (FILE backend) |
| `ReferencePriceStoreJdbcTest` | Unit | AC-P-15: JDBC read/write for reference prices |
| `SessionRecoveryGatingIntegrationTest` | Integration | AC-P-08: Logon gated until OrderContext replay complete |
| `NoDuplicateExecutionReportIntegrationTest` | Integration | AC-P-17e: no duplicate ExecutionReports after unplanned failover |

### market-app module

| Test Class | Category | Primary Focus |
|------------|----------|---------------|
| `PersistenceConfigValidationTest` | Unit | Startup validation rules: topology/enabled conflict, required paths, watermark-write-interval |
| `TopologyANoPersistenceTest` | Unit | AC-P-09: no persistence beans created; RecoveryHealthIndicator UP immediately |
| `RecoveryHealthIndicatorTest` | Unit | DOWN until matching recovery complete, transitions to UP |
| `SnapshotSchedulerBeanTest` | Unit | Bean not created when persistence disabled; @ConditionalOnProperty |

---

## Fixtures and Builders

### `PersistenceTestFixtures`

Utility class providing shared file-system setup for persistence tests:

```java
// Creates a temporary directory structure mimicking production layout
Path tempDir = PersistenceTestFixtures.tempPersistenceDir();
// └── snapshots/
// └── events/
// └── commands/
// └── sessions/
// └── watermark.dat
```

Key methods:
- `writeBigEndianLong(Path, long)` — writes a single 8-byte big-endian value to a file (used to set up `SequenceNumberStore` and `WatermarkStore` pre-conditions)
- `writeTwoLongWatermark(Path, long lastApplied, long safePos)` — writes a 16-byte watermark record
- `writeCorruptFile(Path)` — writes a file that is neither absent nor correctly sized (for corrupt-file path tests)
- `buildValidSnapshot(instrumentId, seqNo, bids, asks, stops)` — assembles a correct binary snapshot file with a valid CRC32 trailer in the temp directory
- `buildCorruptSnapshot(instrumentId, seqNo)` — assembles a snapshot file with an invalid CRC32

### `InMemoryChronicleQueueStub`

A test double for Chronicle Queue interactions in unit tests where Chronicle Queue itself is not under test. Implements the minimal `ExcerptAppender` / `ExcerptTailer` interface surface required by `EventLogWriter`, `SequencerLogWriter`, and `OrderContextStore`. Captures appended entries in a list for assertion.

### `MatchingCommandBuilder`

Fluent builder for `MutableMatchingCommand`:

```java
MatchingCommandBuilder.newOrder()
    .sessionId(1)
    .instrumentId(42)
    .orderId(0x0001_000000000001L)
    .side(Side.BUY)
    .price(10050L)
    .quantity(100L)
    .build();
```

### `MatchingEventBuilder`

Fluent builder for `MutableMatchingEvent` with `eventSeqNo` setter for dedup tests:

```java
MatchingEventBuilder.execReport()
    .orderId(orderId)
    .execType(ExecType.PARTIAL_FILL)
    .lastPx(10050L)
    .lastQty(50L)
    .eventSeqNo(42L)
    .build();
```

### `OrderBookPopulator`

Populates an `OrderBook` with a fixed set of bid and ask levels at known prices and quantities for snapshot serialization/deserialization round-trip tests.

### `WatermarkBuilder`

Creates `WatermarkStore` backing files with specific `(lastAppliedCommandSeqNo, eventLogSafePosition)` pairs for recovery-path pre-conditions.

---

## Unit Tests

### `WatermarkStoreTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `writeThenReadPreservesValues` | P-03, AC-P-19a | Write `(lastAppliedSeqNo, eventLogSafePosition)` and read back; values match |
| `absentFileReturnsZeroZero` | P-03 | Missing watermark file: both fields read as 0 |
| `corruptFileLogsWarnAndReturnsZero` | P-03 | File present but not exactly 16 bytes: WARN logged, both fields read as 0 |
| `writeUsesFileChannelForce` | AC-P-19a | `FileChannel.force(true)` called on each write (verified via spy) |
| `bothFieldsWrittenAtomicallySingleForce` | AC-P-19a | Only one `force()` call per write, not two separate calls |

### `SequenceNumberStoreTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `writeThenReadPreservesSeqNo` | P-12, AC-P-12a | Single 8-byte big-endian long survives write+read round trip |
| `absentFileReturnsZero` | P-12, AC-P-12b | Missing file: returns 0, WARN not required (absent is normal first start) |
| `fileShorterThan8BytesLogsWarnReturnsZero` | P-12, AC-P-12b | Truncated file (< 8 bytes): WARN logged, returns 0 |
| `fileLongerThan8BytesLogsWarnReturnsZero` | P-12, AC-P-12b | File > 8 bytes (corrupt): WARN logged, returns 0 |
| `writeUsesFileChannelForce` | AC-P-12a | `FileChannel.force(true)` called on every write |

### `SnapshotWriterTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `serializesOrderBookRoundTrip` | P-05 | Serialize populated `OrderBook`, deserialize with `SnapshotLoader`, assert bid/ask entries match |
| `serializesStopListRoundTrip` | P-05 | Serialize `StopList` entries, deserialize, assert stop entries match |
| `snapshotFileNameContainsInstrumentIdAndSeqNo` | P-05 | File named `snapshot-{instrumentId}-{logPosition}.snap` |
| `tempFileAtomicRename` | Design | Phase 2 writes to `.snap.tmp` then renames to `.snap`; no `.tmp` file remains |
| `crc32TrailerPresent` | P-06 | Trailer CRC32 computed over file body; verifiable by `SnapshotLoader` |
| `bufferOverflowTriggersFatal` | Design | When write offset would exceed buffer capacity, process exits with FATAL |
| `serializedSizeMatchesDesignSpec` | Design | Header (12 bytes) + bid entries + ask entries + stop entries + trailer (4 bytes) match layout spec |

### `SnapshotLoaderTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `loadsLatestValidSnapshotBySeqNo` | P-06, AC-P-06 | Multiple snapshots present; loader selects highest `logPosition` |
| `skipsCorruptSnapshotTriesNext` | Edge case | CRC32 mismatch on latest; loader falls back to next-oldest |
| `allSnapshotsCorruptDegradedMode` | Edge case, AC-P-16f | No valid snapshot; `load()` returns `logPosition = 0` |
| `absentSnapshotDirDegradedMode` | AC-P-16f | Directory absent or empty; returns `logPosition = 0` |
| `loadsIntoOrderBookAndStopList` | P-06 | After load, `OrderBook` contains expected bids/asks; `StopList` contains expected stops |

### `SequencerLogReplayerTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `skipsCommandsAtOrBelowLastApplied` | P-02, AC-P-02 | Commands with seqNo <= lastApplied are not forwarded to `InstrumentProcessor` |
| `appliesCommandsAboveLastApplied` | P-02 | Commands with seqNo > lastApplied are forwarded exactly once |
| `replayStartsAtMaxSnapshotAndWatermarkPlusOne` | P-06, P-03 | Effective start = `max(snapshotSeqNo, lastAppliedSeqNo) + 1` |
| `replayIsIdempotentOnRepeat` | P-02 | Running replay twice over the same log produces identical final state |
| `emptyLogProducesNoEvents` | P-06 | Zero commands in log: no calls to `InstrumentProcessor.processCommand` |

### `EventLogWriterTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `topologyAIsNoOp` | P-09, AC-P-09 | `NoOpEventLogWriter`: no Chronicle Queue opened, append returns without writing |
| `topologyBAssignsEventSeqNoFromChronicleIndex` | P-17, AC-P-17a | `eventSeqNo` set to Chronicle Queue index returned by append |
| `appendFailureTriggersFatal` | Design | If `ExcerptAppender.writeDocument()` throws, FATAL logged, exception re-thrown |
| `eventSeqNoMonotonicallyIncreases` | AC-P-17a | Successive appends produce strictly increasing `eventSeqNo` values |

### `InstrumentProcessorPersistenceTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `watermarkWrittenEveryNCommands` | Design (watermark-write-interval) | After N commands, `WatermarkStore.write()` called; after N-1 commands, not yet called |
| `lastAppliedSeqNoAdvancesOnEachCommand` | P-03 | `lastAppliedSeqNo` field updated on every processCommand call |
| `eventLogSafePositionSetOnceAtStartup` | P-19, Design | Field set during recovery init; not modified during live processing |
| `recoveryFenceEmittedWhenOrphanDetected` | P-19b, AC-P-19b | Event log tail > eventLogSafePosition at startup: RECOVERY_FENCE appended |
| `recoveryFenceNotEmittedOnCleanWatermark` | P-19c, AC-P-19c | Event log tail == eventLogSafePosition: no RECOVERY_FENCE written |

### `DuplicateEventFilterTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `passesThroughFirstEventAnySeqNo` | P-17 | First event with any seqNo > 0 is passed through |
| `discardsEventWithSeqNoLeqLast` | AC-P-17b | Event with eventSeqNo <= lastProcessedEventSeqNo: discarded, counter incremented |
| `discardsEventWithSeqNoEqualToLast` | AC-P-17b | Boundary: exact match on lastProcessedEventSeqNo also discarded |
| `passesEventWithSeqNoGreaterThanLast` | AC-P-17b | eventSeqNo > last: passes through, last updated |
| `topologyAZeroSeqNoAlwaysPasses` | AC-P-17c | eventSeqNo == 0: guard disabled, event passes unconditionally regardless of last |
| `counterIncrementedOnDuplicate` | AC-P-17b | Each discarded event increments `session.event.duplicate.total` |
| `initializedFromCatchUpPositionNotZero` | AC-P-17d | `lastSeenEventSeqNo` initialised from `SessionEventLogWatermark` on startup |

### `OrderContextStoreTopologyATest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `noChronicleQueueOpenedInTopologyA` | AC-P-09 | `put()` and `remove()` succeed without any file I/O; no Chronicle Queue instance created |
| `noPersistenceFilesCreated` | AC-P-09 | After multiple store operations, no `.cq4` files exist in the test temp directory |

### `OrderContextStoreReplayTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `fullReplayRebuildsAllLiveEntries` | P-08, AC-P-08 | Append PUT for N orders, replay from start, assert all N present in store |
| `terminalEntriesRemovedFromLiveMap` | P-08 | REMOVE record in log causes entry to be absent from live map after replay |
| `partialReplayIsRejected` | P-08 | Truncated Chronicle Queue log: `EventLogCatchUpReader` logs FATAL and halts |

### `OrderContextSnapshotOptionATest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `optionASnapshotContainsOnlyTerminalEntriesWithinDedupWindow` | AC-P-16c | After EOD CancelAll, snapshot contains only TERMINAL entries within `clordid-dedup-window-hours` |
| `optionASnapshotContainsNoLiveOrders` | AC-P-16c | No live (non-terminal) entries in Option A snapshot |
| `optionASnapshotTerminalEntriesOlderThanWindowExcluded` | AC-P-16c | TERMINAL entries with `terminalTimestamp` older than D-1 window are absent from snapshot |
| `optionADeletesAllLogSegmentsAfterFsync` | AC-P-16a | All `.cq4` log segments deleted after snapshot fsync |
| `missingTradingHoursCloseRejectsMarketCloseStrategy` | Config validation | `MarketConfigValidator` rejects `context-log-compaction-strategy=MARKET_CLOSE` when `trading-hours.close` absent |

### `OrderContextSnapshotOptionBTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `optionBSnapshotContainsAllLiveOrders` | AC-P-16d | All non-terminal `OrderContext` entries present in periodic snapshot |
| `optionBSnapshotContainsTerminalEntriesWithinDedupWindow` | AC-P-16d | TERMINAL entries within D-1 window present; entries outside window absent |
| `optionBDeletesOnlySegmentsBeforeDedupBoundary` | AC-P-16b | Only log segments before `(snapshot_position - D1_position)` eligible for deletion |

### `OrderContextSnapshotLoadTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `replayStartsFromSnapshotLogPosition` | AC-P-16e | Chronicle Queue replay opens at snapshot's `logPosition`, not at 0 |
| `corruptSnapshotCrc32FallsBackToNextOldest` | AC-P-16f | CRC32 mismatch on most-recent snapshot; next-oldest loaded instead |
| `noValidSnapshotFullLogReplay` | AC-P-16f | All snapshots corrupt or absent; replay begins from Chronicle Queue position 0 |

### `SessionEventLogWatermarkTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `writeThenReadPreservesPosition` | P-08 | Watermark survives write + read round trip |
| `fsyncCalledOnWrite` | Design | `FileChannel.force(true)` called on each watermark update |
| `fsyncFailureTriggersFatal` | Design (error table: SessionEventLogWatermark fsync failure) | IOException from `force()` causes FATAL log and process exit |

### `ReferencePriceStoreFileTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `persistLoadsRoundTrip` | AC-P-15 | `persist()` writes CLOB and RFQ last prices to file; `loadInto()` restores them into `LastTradePriceCache` |
| `missingFileProducesNoEntriesOnLoad` | AC-P-15 | Absent file: `loadInto()` returns without populating cache (cold start) |

### `ReferencePriceStoreJdbcTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `persistWritesToMarketReferencePricesTable` | AC-P-15 | SQL INSERT/UPDATE written to `market_reference_prices` table via `JdbcTemplate` (Mockito) |
| `loadIntoPopulatesCacheFromJdbc` | AC-P-15 | SQL SELECT result set mapped to `LastTradePriceCache` entries |

### `PersistenceConfigValidationTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `topologyAWithPersistenceEnabledRejectedAtStartup` | Design (config validation) | `market.persistence.enabled=true` + `SINGLE_PROCESS` topology: startup fails with descriptive error |
| `missingSnapshotDirRejectedWhenEnabled` | Design | `snapshot-dir` absent: startup fails |
| `missingWatermarkFileRejectedWhenEnabled` | Design | `watermark-file` absent: startup fails |
| `missingEventLogPathRejectedWhenEnabled` | Design | `event-log-path` absent: startup fails |
| `watermarkWriteIntervalZeroRejected` | Design | `watermark-write-interval < 1`: startup fails |
| `auditLogRetentionDaysLessThanTwoRejected` | Edge case (requirements) | `audit-log-retention-days < 2`: `MarketConfigValidator` fails startup |
| `commandLogMinRetentionDaysLessThanTwoRejected` | Edge case | `command-log-min-retention-days < 2`: startup fails |
| `allValidConfigPassesValidation` | Design | Well-formed Topology B/C config: `MarketConfigValidator` passes without error |

### `RecoveryHealthIndicatorTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `initialStateIsDown` | P-10, AC-P-10 | `RecoveryHealthIndicator` reports DOWN before recovery completes |
| `transitionsToUpOnRecoveredSignal` | P-10 | After `setStatus(RECOVERED)`, health check reports UP |
| `topologyAReportsUpImmediately` | AC-P-09 | In Topology A, indicator is UP from construction |

### `TopologyANoPersistenceTest`

| Method | Rule/AC | Description |
|--------|---------|-------------|
| `eventLogWriterIsNoOp` | AC-P-09 | In Topology A Spring context, `EventLogWriter` bean is `NoOpEventLogWriter` |
| `snapshotSchedulerBeanAbsent` | AC-P-09 | `SnapshotScheduler` bean not present when `market.persistence.enabled=false` |
| `watermarkStoreIsInMemory` | AC-P-09 | `WatermarkStore` bean is in-memory variant, no file I/O |

---

## Integration Tests

Integration tests run in Topology B configuration using temporary Chronicle Queue directories and real file system I/O. No Docker is required; Chronicle Queue operates entirely in-process on the test classpath.

### `CrashRecoveryIntegrationTest` (SC-11)

**Setup:** spin up matching layer in Topology B mode with a temporary snapshot and command log directory. Populate order book with a known set of resting orders at specified prices and quantities. Confirm orders acknowledged.

| Method | AC | Description |
|--------|----|-------------|
| `restingOrdersSurviveCrashAndRestart` | AC-P-01, AC-P-06, SC-11 | Crash simulation (abrupt InstrumentProcessor shutdown before snapshot). Restart. Assert all pre-crash resting orders present in recovered book with correct prices, quantities, and time-priority ordering |
| `stateConsistencyAfterMultipleRestarts` | SC-11 | Three crash-restart cycles; book state identical to in-memory reference after each restart |
| `stopListSurvivesCrash` | P-05, P-06 | Stop orders present in `StopList` before crash; present after recovery |

### `ExactlyOnceReplayIntegrationTest` (SC-12)

**Setup:** inject a command into the command log that has not yet been applied to the order book (simulate crash between log append and matching). Restart.

| Method | AC | Description |
|--------|----|-------------|
| `commandLoggedButNotProcessedAppliedExactlyOnce` | AC-P-02, SC-12 | Command with seqNo > lastAppliedSeqNo produces exactly one fill event; no duplicate event in event log |
| `commandAlreadyAppliedNotReapplied` | AC-P-02 | Command with seqNo <= lastAppliedSeqNo: replay skips it; order state unchanged |
| `partialSweepBeforeCrashCompletedOnReplay` | SC-12 | IOC order partially matched before crash; replay completes the sweep; cumulative fill totals correct |

### `SnapshotTrimIntegrationTest` (SC-13)

| Method | AC | Description |
|--------|----|-------------|
| `recoveryLoadsSnapshotNotFullLog` | AC-P-06, SC-13 | After snapshot written, pre-snapshot command log segments trimmed, restart from snapshot only |
| `commandLogSegmentsDeletedAfterSnapshotConfirmed` | AC-P-07 | Segments ending before `snapshotSeqNo` deleted; segments at or after retained |
| `retentionFloorPreventsEarlyDeletion` | AC-P-07 | `command-log-min-retention-days=2`: segments < 2 days old not deleted even if before snapshot position |
| `snapshotTriggerArrivesAsControlMessage` | P-05, Design | `SnapshotTrigger` delivered via MPSC queue; snapshot position equals seqNo at trigger time |

### `OrphanEventFenceIntegrationTest` (P-19)

**Setup:** simulate crash mid-IOC sweep (partial events appended to event log, watermark not advanced). Restart.

| Method | AC | Description |
|--------|----|-------------|
| `recoveryFenceWrittenWhenOrphansPresent` | AC-P-19b | Event log tail > eventLogSafePosition: RECOVERY_FENCE entry present in event log after restart |
| `recoveryFenceNotWrittenOnCleanShutdown` | AC-P-19c | Graceful shutdown: event log tail == eventLogSafePosition, no RECOVERY_FENCE |
| `recoveryReplayCompletesAfterFence` | P-19 | Events after RECOVERY_FENCE are the complete recovery-replay events for the partial command |

### `AuditConsumerFenceSkipTest` (P-19c/d)

| Method | AC | Description |
|--------|----|-------------|
| `orphanRangeSkippedByAuditConsumer` | AC-P-19d | `AuditEventConsumer` does not commit orphan entries (indices in `[safePosition, FENCE_index)`) to trade record store |
| `recoveryReplayEventsAfterFenceCommitted` | AC-P-19d | Events after RECOVERY_FENCE index committed normally |
| `idempotentWriteAfterPartialOrphanCommit` | AC-P-19e | Audit consumer watermark already past safePosition (some orphans committed pre-crash): recovery-replay events use INSERT OR IGNORE; no duplicate trade records |
| `tradeRecordStoreContainsExactFillsFromCompleteExecution` | AC-P-19e | Post-crash trade records contain exactly the fills from the complete re-execution, with no duplicates from pre-crash partial execution |

### `GtdRecoveryExpiryIntegrationTest` (P-20)

| Method | AC | Description |
|--------|----|-------------|
| `expiredGtdOrdersCancelledBeforeLoginGateOpens` | AC-P-20a | GTD order with `expireAt` < recovery completion time: `ExecType=Expired` event in event log before Logon gate opens |
| `expiredGtdOrderNotPresentAsRestingOrder` | AC-P-20c | Recovered order book contains no GTD order whose expiry elapsed during outage |
| `expiredGtdExecutionReportInQfjStore` | AC-P-20b | `ExecType=Expired` stored in QFJ message store; delivered to reconnecting client via ResendRequest |
| `alreadyCancelledGtdIdempotent` | P-20 | GTD order cancelled before crash; recovery expiry is no-op (no spurious Expired event) |

### `SequencerRestartIntegrationTest` (P-12)

| Method | AC | Description |
|--------|----|-------------|
| `sequencerResumesFromLogTailPlusOne` | AC-P-12 | Sequencer restart: first new command assigned seqNo = logTailSeqNo + 1 |
| `storeValueGreaterThanLogTailLogsWarn` | AC-P-12 | SequenceNumberStore > log tail: WARN logged; log tail used as authoritative value |
| `storeValueEqualToLogTailNormalStart` | AC-P-12 | SequenceNumberStore == log tail: clean state, no WARN |
| `absentStoreFileUsesLogTail` | AC-P-12b | Missing `.dat` file: treated as value 0; restart from log tail |

### `SessionRecoveryGatingIntegrationTest` (P-08)

| Method | AC | Description |
|--------|----|-------------|
| `logonGatedUntilOrderContextReplayComplete` | AC-P-08 | FIX Logon rejected while `RecoveryHealthIndicator` is DOWN |
| `logonAcceptedAfterFullReplay` | AC-P-08 | After OrderContext log fully replayed, Logon accepted |
| `partialOrderContextLogFatals` | P-08 | Truncated Chronicle Queue log causes session process FATAL before acceptor opens |

### `NoDuplicateExecutionReportIntegrationTest` (P-17)

| Method | AC | Description |
|--------|----|-------------|
| `noDuplicateExecReportsAfterUnplannedFailover` | AC-P-17e | Simulate primary crash mid-delivery; standby promoted; reconnecting client receives each ExecutionReport exactly once |
| `standbyEventSeqNoInitializedOnPromotion` | AC-P-17d | New primary initialises `lastProcessedEventSeqNo` from event log catch-up watermark before accepting clients |

---

## Performance Tests (JMH)

All benchmarks live in `market-matching/src/jmh/java/` and run after `mvn package` with `java -jar market-matching/target/benchmarks.jar`.

### `SnapshotSerializationBenchmark`

**Goal:** verify that Phase 1 snapshot serialization (matching thread) completes in < 10 µs per instrument at maximum pool size.

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public void serializeMaxPoolSizeOrderBook(SnapshotState state) {
    state.snapshotWriter.serialize(
        state.instrumentId,
        state.snapshotSeqNo,
        state.orderBook,   // pre-populated to order-state-pool-size entries
        state.stopList
    );
}
```

| Parameter | Value |
|-----------|-------|
| Forks | 1 |
| Warmup iterations | 5 |
| Measurement iterations | 10 |
| State scope | `Benchmark` (shared pre-allocated state) |
| Target | p99 < 10 µs (single instrument, max pool size) |

### `WatermarkWriteBenchmark`

**Goal:** verify that periodic watermark file write stays below 5 µs on NVMe (excluding the exceptional fsync path).

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public void writeWatermark(WatermarkState state) {
    state.watermarkStore.write(state.seqNo++, state.safePos);
}
```

Target: p99 < 5 µs per write.

### `EventLogWriterThroughputBenchmark`

**Goal:** verify that Chronicle Queue append throughput supports ≥ 10,000 events/s per shard without exceeding the budget fraction of the N-01 1 ms round-trip.

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public void appendMatchingEvent(EventLogState state) {
    state.eventLogWriter.append(state.event);
}
```

Target: ≥ 500,000 appends/s (50× the minimum required throughput; leaves margin for batching and GC).

### `DuplicateEventFilterBenchmark`

**Goal:** confirm the dedup filter costs ≤ 50 ns per event on the hot path.

```java
@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public boolean filterEventHotPath(FilterState state) {
    return state.filter.accept(state.event);   // eventSeqNo always > lastSeen
}
```

Target: p99 < 50 ns (one comparison + branch; no allocation).

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test Class | Test Method |
|-------|-----------|------------|-------------|
| AC-P-01 | Sequencer assigns monotonic seqNos; log survives restart | `SequencerRestartIntegrationTest` | `sequencerResumesFromLogTailPlusOne` |
| AC-P-02 | Replay skips commands with seqNo <= last-applied | `SequencerLogReplayerTest` | `skipsCommandsAtOrBelowLastApplied`, `appliesCommandsAboveLastApplied` |
| AC-P-03 | Watermark file tracks position; replay starts at max(snapshot, watermark) + 1 | `WatermarkStoreTest`, `SequencerLogReplayerTest` | `writeThenReadPreservesValues`, `replayStartsAtMaxSnapshotAndWatermarkPlusOne` |
| AC-P-04 | Event log contains every MatchingEvent; audit consumer tails independently | `EventLogWriterTest`, `AuditConsumerFenceSkipTest` | `topologyBAssignsEventSeqNoFromChronicleIndex`, `recoveryReplayEventsAfterFenceCommitted` |
| AC-P-05 | Snapshots written at configured interval; record sequencer-log position | `SnapshotWriterTest`, `SnapshotTrimIntegrationTest` | `snapshotFileNameContainsInstrumentIdAndSeqNo`, `snapshotTriggerArrivesAsControlMessage` |
| AC-P-06 | Recovery loads latest valid snapshot and replays from recorded position | `SnapshotLoaderTest`, `CrashRecoveryIntegrationTest` | `loadsLatestValidSnapshotBySeqNo`, `restingOrdersSurviveCrashAndRestart` |
| AC-P-07 | Log segments before confirmed snapshot position eligible for deletion; retention floor maintained | `SnapshotTrimIntegrationTest` | `commandLogSegmentsDeletedAfterSnapshotConfirmed`, `retentionFloorPreventsEarlyDeletion` |
| AC-P-07a | Event log segment not deleted until age > audit-log-retention-days AND watermark past it | `PersistenceConfigValidationTest` | `auditLogRetentionDaysLessThanTwoRejected` (config guard); integration coverage deferred to Feature 015 audit tests |
| AC-P-07b | WARN emitted when age-eligible segment not yet consumed by audit consumer | Deferred — requires audit consumer integration; note in Gaps section |
| AC-P-07c | FATAL and exit when un-deletable segments persist beyond audit-offline-max-hours | Deferred — see Gaps section |
| AC-P-08 | OrderContext log fully replayed on restart; partial recovery rejected | `OrderContextStoreReplayTest`, `SessionRecoveryGatingIntegrationTest` | `fullReplayRebuildsAllLiveEntries`, `logonGatedUntilOrderContextReplayComplete` |
| AC-P-09 | Topology A: no Chronicle Queue opened; no persistence files created | `OrderContextStoreTopologyATest`, `TopologyANoPersistenceTest` | `noChronicleQueueOpenedInTopologyA`, `noPersistenceFilesCreated`, `eventLogWriterIsNoOp` |
| AC-P-10 | FIX clients reconnect via standard seq-num resync after recovery | `SessionRecoveryGatingIntegrationTest` | `logonAcceptedAfterFullReplay` |
| AC-P-12 | Sequencer resumes from log-tail seqNo + 1; WARN if store > log tail | `SequencerRestartIntegrationTest`, `SequenceNumberStoreTest` | `sequencerResumesFromLogTailPlusOne`, `storeValueGreaterThanLogTailLogsWarn` |
| AC-P-12a | SequenceNumberStore is 8-byte big-endian long; written via FileChannel.force(true) | `SequenceNumberStoreTest` | `writeThenReadPreservesSeqNo`, `writeUsesFileChannelForce` |
| AC-P-12b | Absent or corrupt SequenceNumberStore: WARN; stored value treated as 0 | `SequenceNumberStoreTest` | `absentFileReturnsZero`, `fileShorterThan8BytesLogsWarnReturnsZero`, `fileLongerThan8BytesLogsWarnReturnsZero` |
| AC-P-15 | Reference prices persisted at market close; loaded on startup before event-log catch-up | `ReferencePriceStoreFileTest`, `ReferencePriceStoreJdbcTest` | `persistLoadsRoundTrip`, `loadIntoPopulatesCacheFromJdbc` |
| AC-P-16a | MARKET_CLOSE compaction triggers at close; all log segments deleted after fsync | `OrderContextSnapshotOptionATest` | `optionADeletesAllLogSegmentsAfterFsync` |
| AC-P-16b | PERIODIC compaction triggers at interval; only segments before D-1 boundary deleted | `OrderContextSnapshotOptionBTest` | `optionBDeletesOnlySegmentsBeforeDedupBoundary` |
| AC-P-16c | Option A snapshot contains only TERMINAL entries within D-1 window; no live orders | `OrderContextSnapshotOptionATest` | `optionASnapshotContainsOnlyTerminalEntriesWithinDedupWindow`, `optionASnapshotContainsNoLiveOrders` |
| AC-P-16d | Option B snapshot contains all live orders plus TERMINAL entries within D-1 window | `OrderContextSnapshotOptionBTest` | `optionBSnapshotContainsAllLiveOrders`, `optionBSnapshotContainsTerminalEntriesWithinDedupWindow` |
| AC-P-16e | Restart with valid snapshot: replay from snapshot log position; bounded replay time | `OrderContextSnapshotLoadTest` | `replayStartsFromSnapshotLogPosition` |
| AC-P-16f | Corrupt or missing snapshot: next-oldest attempted; none valid → full log replay | `OrderContextSnapshotLoadTest`, `SnapshotLoaderTest` | `corruptSnapshotCrc32FallsBackToNextOldest`, `allSnapshotsCorruptDegradedMode` |
| AC-P-17a | Every MatchingEvent carries eventSeqNo equal to its Chronicle Queue index | `EventLogWriterTest` | `topologyBAssignsEventSeqNoFromChronicleIndex`, `eventSeqNoMonotonicallyIncreases` |
| AC-P-17b | Session layer discards any MatchingEvent with eventSeqNo <= last; increments counter | `DuplicateEventFilterTest` | `discardsEventWithSeqNoLeqLast`, `counterIncrementedOnDuplicate` |
| AC-P-17c | Topology A: eventSeqNo = 0; dedup guard disabled | `DuplicateEventFilterTopologyATest` | `topologyAZeroSeqNoAlwaysPasses` |
| AC-P-17d | lastProcessedEventSeqNo initialized from last catch-up position before acceptor opens | `DuplicateEventFilterTest`, `NoDuplicateExecutionReportIntegrationTest` | `initializedFromCatchUpPositionNotZero`, `standbyEventSeqNoInitializedOnPromotion` |
| AC-P-17e | After unplanned failover, no duplicate ExecutionReports to FIX clients | `NoDuplicateExecutionReportIntegrationTest` | `noDuplicateExecReportsAfterUnplannedFailover` |
| AC-P-18d | Topology B: local Chronicle Queue tailer used; EventLogRelayServer not started | `TopologyANoPersistenceTest` (by analogy; Topology B-specific bean assertion) | Covered in `PersistenceConfigValidationTest` for bean presence |
| AC-P-19a | Watermark records both fields in single FileChannel.force(true) call | `WatermarkStoreTest` | `writeUsesFileChannelForce`, `bothFieldsWrittenAtomicallySingleForce` |
| AC-P-19b | On restart with orphan entries, RECOVERY_FENCE appended before command log replay | `RecoveryFenceTest`, `OrphanEventFenceIntegrationTest` | `recoveryFenceEmittedWhenOrphanDetected`, `recoveryFenceWrittenWhenOrphansPresent` |
| AC-P-19c | On restart with no orphan entries, no RECOVERY_FENCE appended | `RecoveryFenceTest`, `OrphanEventFenceIntegrationTest` | `recoveryFenceNotEmittedOnCleanWatermark`, `recoveryFenceNotWrittenOnCleanShutdown` |
| AC-P-19d | AuditEventConsumer skips entries in orphan range; no orphan-derived trade records | `AuditConsumerFenceSkipTest` | `orphanRangeSkippedByAuditConsumer` |
| AC-P-19e | Trade record store contains exactly fills from complete recovery-replay execution | `AuditConsumerFenceSkipTest` | `tradeRecordStoreContainsExactFillsFromCompleteExecution`, `idempotentWriteAfterPartialOrphanCommit` |
| AC-P-20a | All elapsed GTD orders receive Expired events before Logon gate opens | `GtdRecoveryExpiryIntegrationTest` | `expiredGtdOrdersCancelledBeforeLoginGateOpens` |
| AC-P-20b | GTD expiry events in QFJ store; delivered via ResendRequest | `GtdRecoveryExpiryIntegrationTest` | `expiredGtdExecutionReportInQfjStore` |
| AC-P-20c | No expired GTD order in recovered book when Logon gate opens | `GtdRecoveryExpiryIntegrationTest` | `expiredGtdOrderNotPresentAsRestingOrder` |

---

## Test Configuration

### Maven module placement

| Module | Test classes |
|--------|-------------|
| `market-matching` | `WatermarkStoreTest`, `SnapshotWriterTest`, `SnapshotLoaderTest`, `SequencerLogReplayerTest`, `EventLogWriterTest`, `InstrumentProcessorPersistenceTest`, `RecoveryFenceTest`, `SnapshotSchedulerTest`, `CrashRecoveryIntegrationTest`, `ExactlyOnceReplayIntegrationTest`, `SnapshotTrimIntegrationTest`, `OrphanEventFenceIntegrationTest`, `AuditConsumerFenceSkipTest`, `GtdRecoveryExpiryIntegrationTest` |
| `market-sequencer` | `SequenceNumberStoreTest`, `SequencerLogWriterTest`, `SequencerRestartIntegrationTest` |
| `market-session` | `OrderContextStoreTopologyATest`, `OrderContextStoreReplayTest`, `OrderContextSnapshotOptionATest`, `OrderContextSnapshotOptionBTest`, `OrderContextSnapshotLoadTest`, `DuplicateEventFilterTest`, `DuplicateEventFilterTopologyATest`, `EventLogCatchUpReaderTest`, `SessionEventLogWatermarkTest`, `ReferencePriceStoreFileTest`, `ReferencePriceStoreJdbcTest`, `SessionRecoveryGatingIntegrationTest`, `NoDuplicateExecutionReportIntegrationTest` |
| `market-app` | `PersistenceConfigValidationTest`, `TopologyANoPersistenceTest`, `RecoveryHealthIndicatorTest`, `SnapshotSchedulerBeanTest` |

### JUnit 5 tags

| Tag | Applied to |
|-----|-----------|
| `@Tag("unit")` | All unit tests |
| `@Tag("integration")` | All integration tests |
| `@Tag("persistence")` | All tests in this feature |
| `@Tag("topology-a")` | Tests asserting Topology A no-op behaviour |

### Application configuration for integration tests

Integration tests run with:

```yaml
market:
  topology: MULTI_PROCESS_LOCAL
  persistence:
    enabled: true
    snapshot-dir: ${java.io.tmpdir}/market-test/snapshots
    event-log-path: ${java.io.tmpdir}/market-test/events/shard-0
    watermark-file: ${java.io.tmpdir}/market-test/watermark.dat
    watermark-write-interval: 1   # write every command for deterministic test assertions
    snapshot-interval-seconds: 3600  # disable automatic snapshots; tests trigger manually
    audit-log-retention-days: 2
    command-log-min-retention-days: 2
  sequencer:
    log-path: ${java.io.tmpdir}/market-test/commands/shard-0
    metadata-path: ${java.io.tmpdir}/market-test/commands/shard-0/seq.meta
```

Temporary directories are created in `@BeforeEach` and deleted in `@AfterEach` using `Files.createTempDirectory` and `PathUtils.deleteRecursively` (JUnit 5 `@TempDir`).

### Chronicle Queue test scope

Chronicle Queue is declared with `test` scope in any module that requires it only for integration tests. Production modules that are conditional on `market.persistence.enabled=true` must not import Chronicle Queue in their production source sets unless they are `market-sequencer` or `market-matching` (where it is a first-class dependency).

### H2 usage

`ReferencePriceStoreJdbcTest` uses H2 in-memory mode (declared `test` scope) to verify SQL correctness of `JdbcReferencePriceStore` without requiring a live PostgreSQL instance.

---

## Gaps and Risks

| Gap | Description | Mitigation |
|-----|-------------|-----------|
| AC-P-07b — Log trimmer WARN on lagging audit consumer | `LogTrimmerAuditConsumerGuardTest` is not listed above; the log-trimming job interacts with both `AuditEventConsumer` watermark and the `WatermarkStore`. This test requires the full log-trimmer component (not yet designed) and belongs to Feature 015 (Audit HA). | Defer to Feature 015 audit tests; add coverage note to that feature's test design doc |
| AC-P-07c — Log trimmer FATAL on audit-offline-max-hours exceeded | Same dependency on log-trimmer component design. | Defer to Feature 015 |
| AC-P-11 — Standby log tailing; events written to local event log; SPSC delivery suppressed | Requires warm standby infrastructure from Feature 012 (Matching HA). | Defer to Feature 012 test design; cross-reference AC-P-11 there |
| AC-P-13 — Standby pre-establishes outbound Transport connections | Standby process lifecycle owned by Feature 012. | Defer to Feature 012 |
| AC-P-14 — TRIGGERED_PENDING stops submitted on lease acquisition | Depends on `LeaseHolder` and Feature 007 stop-list design. | Covered by Feature 012 HA tests; add AC-P-14 as a cross-reference there |
| AC-P-18a/b/c — EventLogRelayServer Topology C behaviour | Topology C relay implementation is a v1 deliverable for multi-machine deployments. Unit tests for `EventLogRelayServer` and `EventLogRelayTransport` belong to a dedicated Topology C integration suite. | Defer; document as an open test item when Topology C implementation begins |
| AC-P-21 — Planned handoff watermark match | Planned handoff is a Feature 012 HA protocol detail. | Defer to Feature 012 |
| Watermark write interval vs. correctness | `watermark-write-interval > 1` in production means the watermark can lag by up to N commands. Tests use interval=1 for determinism. A separate stress test should verify that interval=100 still produces correct recovery (idempotency guard catches the replay). | Add `WatermarkWriteIntervalStressTest` noting that interval=100 stress test is deferred to a performance harness |
| Snapshot buffer overflow guard | The FATAL path for `UnsafeBuffer` overflow during Phase 1 is difficult to trigger without misconfiguring `snapshot-buffer-bytes` below the pool-size minimum. `MarketConfigValidator` prevents this at startup. Test `bufferOverflowTriggersFatal` uses reflection or a dedicated test-only constructor to bypass config validation and force the overflow condition. | Use a package-private test constructor on `SnapshotWriter` accepting a too-small buffer size |
| Chronicle Queue DAILY roll crossing in tests | Tests that write entries across a midnight boundary will produce two `.cq4` files. Integration tests should use `@TempDir`-scoped queues with test-controlled roll cycles (e.g. `SECONDLY` for determinism) when testing segment-deletion behaviour. | Set roll cycle to `RollCycles.TEST_SECONDLY` in test configuration |
