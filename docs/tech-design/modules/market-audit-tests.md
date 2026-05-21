# Test Design: market-audit

> Source: `docs/tech-design/modules/market-audit.md`, `docs/system-design/components/audit/overview.md`, `docs/system-design/features/015-audit-ha/requirements.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/tech-design/reference/framework-patterns.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `TradeRecordTest` | `com.soliscode.market.audit` | unit | 8 | Validates `TradeRecord` value semantics and orderId/sessionId encoding |
| `TradeRecordFormatterTest` | `com.soliscode.market.audit` | unit | 10 | CSV and JSON output format correctness; StringBuilder reuse |
| `FileAuditEventLogWatermarkTest` | `com.soliscode.market.audit` | unit | 9 | File watermark read/write, atomic rename, first-start sentinel, monotonicity guard |
| `JdbcAuditEventLogWatermarkTest` | `com.soliscode.market.audit` | unit | 8 | JDBC watermark load, advance semantics, persistInTransaction, flush no-op |
| `AuditEventConsumerTopologyATest` | `com.soliscode.market.audit` | unit | 12 | Topology A drain loop: fill filtering, batch processing, stop signal, metrics |
| `FileTradeRecordWriterTest` | `com.soliscode.market.audit` | unit | 9 | File append, flush, close, I/O error tolerance, daily rotation |
| `JdbcTradeRecordWriterTest` | `com.soliscode.market.audit` | unit | 7 | writeInTransaction idempotency (ON CONFLICT DO NOTHING), non-transactional fallback |
| `AuditMetricsTest` | `com.soliscode.market.audit` | unit | 6 | Enabled vs. no-op mode; counter increment paths |
| `AuditRecoveryCoordinatorTest` | `com.soliscode.market.audit` | unit | 8 | Catch-up sequencing, retention-gap handling, corrupt-entry counting |
| `AuditEventConsumerTopologyBCIntegrationTest` | `com.soliscode.market.audit` | integration | 14 | Multi-shard round-robin, transactional write + watermark, crash recovery, duplicate suppression |
| `AuditWatermarkCrashRecoveryIntegrationTest` | `com.soliscode.market.audit` | integration | 6 | Simulated process kill between write and watermark advance; verify re-delivery is idempotent |
| `AuditRetentionGapIntegrationTest` | `com.soliscode.market.audit` | integration | 4 | Watermark behind earliest segment: verify gap alert, resume from earliest, no crash |
| `AuditShutdownDrainIntegrationTest` | `com.soliscode.market.audit` | integration | 4 | Graceful stop() drains remaining events; AUDIT_SHUTDOWN_COMPLETE emitted |
| `AuditConsumerThroughputBenchmark` | `com.soliscode.market.audit` | perf | 2 | Sustained throughput of audit consumer drain loop |

---

## Fixtures and Builders

### `MatchingEventFixture`

**Purpose:** Constructs stub `MatchingEvent` instances with configurable `execType`, `orderId`, `instrumentId`, `fillPrice`, `fillQuantity`, `cumulativeQuantity`, and `leavesQuantity`.
**Used by:** `AuditEventConsumerTopologyATest`, `AuditRecoveryCoordinatorTest`, `AuditEventConsumerTopologyBCIntegrationTest`

```java
MatchingEvent fillEvent = MatchingEventFixture.fill()
    .orderId(0x0001_000000000001L)
    .instrumentId(1)
    .fillPrice(1_000_000L)          // 100.0000 fixed-point
    .fillQuantity(10)
    .cumulativeQuantity(10)
    .leavesQuantity(0)
    .build();

MatchingEvent nonFillEvent = MatchingEventFixture.withExecType(ExecType.NEW).build();
```

**Key methods:**
- `fill()` — pre-sets `execType=PARTIAL_FILL`; override with `execType(ExecType)`
- `withExecType(ExecType)` — produces a non-fill event (NEW, CANCELLED, REJECTED, REPLACE, EXPIRED)
- `build()` — returns a `Mockito.mock(MatchingEvent.class)` with all stubs applied

### `TradeRecordFixture`

**Purpose:** Creates `TradeRecord` instances with known field values for formatter and writer tests.
**Used by:** `TradeRecordTest`, `TradeRecordFormatterTest`, `FileTradeRecordWriterTest`, `JdbcTradeRecordWriterTest`

```java
TradeRecord record = TradeRecordFixture.defaults()
    .orderId(0x0001_000000000042L)
    .instrumentId(2)
    .side(0)            // BUY
    .fillPrice(2_500_000L)
    .fillQuantity(5)
    .cumulativeQuantity(5)
    .leavesQuantity(0)
    .timestampNanos(1_000_000_000L)
    .build();
```

### `InMemoryAuditEventLogWatermark`

**Purpose:** In-memory no-op `AuditEventLogWatermark` for Topology A tests that do not exercise durable watermark behavior.
**Used by:** `AuditEventConsumerTopologyATest`

```java
InMemoryAuditEventLogWatermark wm = new InMemoryAuditEventLogWatermark();
// wm.lastCommittedPosition() starts at -1
// wm.advance(pos) updates in-memory state
// wm.flush() is a no-op
```

### `CapturingTradeRecordWriter`

**Purpose:** In-memory `TradeRecordWriter` that captures every `write()` call for assertion.
**Used by:** `AuditEventConsumerTopologyATest`, `AuditRecoveryCoordinatorTest`

```java
CapturingTradeRecordWriter writer = new CapturingTradeRecordWriter();
// writer.written() returns List<TradeRecord> in call order
// writer.flushCount() returns number of flush() calls
```

### `H2AuditDataSource`

**Purpose:** Configures an H2 in-memory `DataSource` with the `audit_watermarks` and `market_trade_records` schema applied via test-scope SQL scripts. Used only for unit tests; integration tests use a real PostgreSQL schema via TestContainers (if available) or H2 compatibility mode.
**Used by:** `JdbcAuditEventLogWatermarkTest`, `JdbcTradeRecordWriterTest`

---

## Unit Tests

### `TradeRecordTest`

**Tests:** `TradeRecord`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_encodeSessionId_in_upperSixteenBitsOfOrderId` | `orderId = 0x0001_000000000042L` | Upper 16 bits (`orderId >>> 48`) equal session ID 1 |
| `should_storeBuySide_when_sideIsZero` | `side=0` | `record.side() == 0` |
| `should_storeSellSide_when_sideIsOne` | `side=1` | `record.side() == 1` |
| `should_preserveFixedPointFillPrice` | `fillPrice=1_234_567L` | Round-trip through record constructor returns identical value |
| `should_preserveAllFields_when_constructedWithFullArguments` | All fields set | Each accessor returns its constructor argument |
| `should_treatRecordsAsEqual_when_allFieldsMatch` | Two identical records | `equals()` and `hashCode()` agree |
| `should_treatRecordsAsNotEqual_when_orderIdDiffers` | Different `orderId` | Records are not equal |
| `should_allowZeroLeavesQuantity` | `leavesQuantity=0` | Record constructed without exception |

---

### `TradeRecordFormatterTest`

**Tests:** `TradeRecordFormatter`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_formatCsv_containsAllFieldsInOrder` | Format=CSV, known record | Output matches `orderId,instrumentId,side,fillPrice,fillQty,cumQty,leavesQty,timestampNanos` |
| `should_formatJson_containsAllFieldsWithKeys` | Format=JSON | Output is valid JSON with all expected keys |
| `should_reuseBuffer_betweenFormatCalls` | Two successive calls | Second call overwrites first; returned `CharSequence` reflects second record |
| `should_notAllocate_during_formatCall` | CSV format, warm call | `CharSequence` returned without creating a new `StringBuilder` (verified by reference identity of buffer) |
| `should_formatCsv_withNegativeOrdId` | `orderId = Long.MIN_VALUE` | No exception; leading `-` in output |
| `should_formatJson_withMaxLongValues` | All fields `Long.MAX_VALUE` | No integer overflow or truncation |
| `should_formatCsv_withZeroQuantities` | `fillQty=0`, `cumQty=0`, `leavesQty=0` | Zeros represented as `0` in output |
| `should_produceSeparateBuffers_when_twoFormattersCreated` | Two `TradeRecordFormatter` instances | Each instance has an independent `StringBuilder` |
| `should_produceNewlineTerminatedOutput_when_appendedByWriter` | CSV format | Caller responsibility to append newline; format() itself does not append `\n` |
| `should_formatJson_producesNoTrailingComma` | JSON format | Last field entry before `}` has no trailing comma |

---

### `FileAuditEventLogWatermarkTest`

**Tests:** `FileAuditEventLogWatermark`
**Mocks:** none (uses `@TempDir`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnNegativeOne_when_noWatermarkFileExists` | Fresh temp dir, shard 0 | `lastCommittedPosition() == -1` |
| `should_persistAndReload_after_advance` | Advance to 42, construct new instance from same dir | `lastCommittedPosition() == 42` on second instance |
| `should_useAtomicRename_so_fileIsNeverPartiallyWritten` | Advance to a value | Temp file does not exist after `advance()` completes |
| `should_throwIllegalArgument_when_advancingBackwards` | Advance to 10, then advance to 5 | `IllegalArgumentException` thrown |
| `should_throwIllegalArgument_when_advancingToSamePosition` | Advance to 10, advance to 10 | `IllegalArgumentException` thrown |
| `should_flush_persistsCurrentPosition` | Advance to 20, call `flush()`, new instance | `lastCommittedPosition() == 20` |
| `should_supportMultipleShards_in_sameDirectory` | Two watermarks (shard 0, shard 1) in same dir | Each reads its own file independently |
| `should_nameFile_with_shardIdSuffix` | Shard id 7 | File `shard-7.watermark` created in dir |
| `should_handleMissingParentDirectory_gracefully` | Watermark dir does not exist | Either creates dir or throws an IOException (not NPE) |

---

### `JdbcAuditEventLogWatermarkTest`

**Tests:** `JdbcAuditEventLogWatermark`
**Mocks:** none (uses `H2AuditDataSource`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnNegativeOne_when_noRowExistsForShard` | Fresh schema, shard 0 | `lastCommittedPosition() == -1` |
| `should_loadExistingPosition_when_rowPresent` | Pre-seed row with position=100 | `lastCommittedPosition() == 100` on construction |
| `should_updateInMemoryPosition_when_advance_called` | Advance to 55 | In-memory `lastCommittedPosition() == 55` |
| `should_notWriteToDb_when_advance_called` | Advance to 55, query DB | DB row not updated until `persistInTransaction` is called |
| `should_persistPosition_when_persistInTransaction_called` | Open connection, call `persistInTransaction` and commit | DB row reflects new position |
| `should_upsert_when_rowAlreadyExists` | Existing row, `persistInTransaction` with new position | Row updated (not duplicate inserted) |
| `should_beNoOp_when_flush_called` | Call `flush()` without open transaction | No DB I/O; no exception |
| `should_throwIllegalArgument_when_advancingBackwards` | Advance to 50, then advance to 30 | `IllegalArgumentException` |

---

### `AuditEventConsumerTopologyATest`

**Tests:** `AuditEventConsumer` (Topology A constructor)
**Mocks:** `MatchingEvent` (via `MatchingEventFixture`); `AuditEventLogWatermark` (no-op `InMemoryAuditEventLogWatermark`); `CapturingTradeRecordWriter`

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_writeTradeRecord_when_partialFillEventReceived` | Queue contains one `PARTIAL_FILL` event | `CapturingTradeRecordWriter.written()` has one entry with correct fields |
| `should_writeTradeRecord_when_fillEventReceived` | Queue contains one `FILL` event | Writer receives record |
| `should_skipEvent_when_newOrderEventReceived` | Queue contains one `NEW` event | Writer receives no records; skip counter incremented |
| `should_skipEvent_when_cancelledEventReceived` | Queue contains one `CANCELLED` event | Writer receives no records |
| `should_skipEvent_when_rejectedEventReceived` | Queue contains `REJECTED` | Writer receives no records |
| `should_skipEvent_when_expiredEventReceived` | Queue contains `EXPIRED` | Writer receives no records |
| `should_processBatch_of_mixedEvents` | Queue with 3 fills, 2 cancels, 1 new | Writer receives exactly 3 records |
| `should_flushWriter_after_eachBatch` | Batch of fills exhausted | `writer.flushCount() >= 1` after `run()` iteration |
| `should_stopProcessing_when_stop_called` | `stop()` called before queue is empty | Consumer drains remaining events and returns from `run()` |
| `should_emitShutdownComplete_log_when_stopped` | Graceful stop | Structured log event `AUDIT_SHUTDOWN_COMPLETE` emitted (verified via log capture) |
| `should_incrementEventsProcessedCounter_for_allEvents` | 5 events of mixed type | `AuditMetrics.eventsProcessed` == 5 |
| `should_incrementEventsSkippedCounter_for_nonFillEvents` | 3 non-fill events | `AuditMetrics.eventsSkipped` == 3 |

---

### `FileTradeRecordWriterTest`

**Tests:** `FileTradeRecordWriter`
**Mocks:** none (uses `@TempDir`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_createOutputFile_when_firstWriteCalled` | Fresh temp dir | File `trades-{today}.log` created in output dir |
| `should_appendFormattedRecord_followed_by_newline` | Write one record | File contains formatted line + newline |
| `should_appendMultipleRecords_in_order` | Write three records | File contains three lines in insertion order |
| `should_flush_pendingData_to_disk` | Write then call `flush()` | File is non-empty and consistent |
| `should_close_writer_idempotently` | `close()` called twice | No exception on second call |
| `should_tolerateIoError_without_throwing` | Write to a read-only path | Exception swallowed; error counter incremented |
| `should_openNewFile_when_dateChanges` | Advance clock past midnight boundary | New file for next date is created |
| `should_useConfiguredFormat` | Format=JSON | Output lines begin with `{` |
| `should_preAllocateFormatter_at_construction` | Inspect internal `formatter` field via reflection | `TradeRecordFormatter` created once; not per write |

---

### `JdbcTradeRecordWriterTest`

**Tests:** `JdbcTradeRecordWriter`
**Mocks:** none (uses `H2AuditDataSource`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_insertRecord_when_writeInTransaction_called` | Open connection, call `writeInTransaction`, commit | Row present in `market_trade_records` |
| `should_notDuplicateRecord_when_sameShardSeqNo_insertedTwice` | Insert then insert same `(shard_id, seq_no)` pair | Second `INSERT ... ON CONFLICT DO NOTHING` leaves count unchanged |
| `should_rollbackRecord_when_transactionNotCommitted` | Call `writeInTransaction` then roll back | No row in table |
| `should_insertBothSides_as_separate_records` | Two `writeInTransaction` calls with different `orderId` but same `seq_no` after shard diff | Distinct records for different `(shard_id, seq_no)` |
| `should_beNoOp_when_flush_called` | `flush()` | No exception; no DB interaction |
| `should_beNoOp_when_close_called` | `close()` | No exception |
| `should_writeRecord_via_nonTransactionalPath` | `write(record)` (standalone, no open connection) | Record persisted after method returns |

---

### `AuditMetricsTest`

**Tests:** `AuditMetrics`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_notThrow_when_all_increment_methods_called_in_disabled_mode` | No-arg constructor | All `increment*()` methods execute without exception |
| `should_incrementTradeRecordsWritten_counter` | Enabled mode; call `incrementTradeRecordsWritten()` once | Counter value is 1 |
| `should_incrementEventsProcessed_counter` | Call five times | Counter value is 5 |
| `should_incrementEventsSkipped_counter` | Call twice | Counter value is 2 |
| `should_incrementWriteErrors_counter` | Call once | Counter value is 1 |
| `should_incrementCorruptEntries_counter` | Call three times | Counter value is 3 |

---

### `AuditRecoveryCoordinatorTest`

**Tests:** `AuditRecoveryCoordinator`
**Mocks:** `AuditEventConsumer` (Mockito spy; verify `processEventTransactionally` calls), `AuditMetrics` (spy)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_processFillEvents_during_catchUp` | Shard with 3 fill events between watermark and tail | `processEventTransactionally` called 3 times |
| `should_skipNonFillEvents_during_catchUp` | Shard with 2 fills + 3 non-fills | `processEventTransactionally` called exactly 2 times |
| `should_emitCatchupStartedLog_before_draining` | Any shard | `AUDIT_CATCHUP_STARTED` log event emitted |
| `should_emitCatchupCompleteLog_after_draining` | Any shard | `AUDIT_CATCHUP_COMPLETE` log event emitted |
| `should_handleRetentionGap_by_resumingFromEarliestAvailable` | Watermark position < earliest available segment | Tailer repositioned to earliest; `AUDIT_WATERMARK_GAP` ERROR logged; `audit.watermark.gap.total` incremented |
| `should_incrementCatchupEventsProcessed_for_eachEntry` | 5 entries processed during catch-up | `metrics.incrementCatchupEventsProcessed()` called 5 times |
| `should_processCatchUp_across_multipleShards` | 2 shards, each with 2 fill events | 4 calls to `processEventTransactionally` total |
| `should_notCallProcessEventTransactionally_when_shardIsAtTail` | Watermark == current tail | 0 calls to `processEventTransactionally` |

---

## Integration Tests

### `AuditEventConsumerTopologyBCIntegrationTest`

**Scope:** `AuditEventConsumer` (Topology B/C path), `JdbcAuditEventLogWatermark`, `JdbcTradeRecordWriter`, `AuditRecoveryCoordinator`
**Setup:** H2 in-memory `DataSource` with `audit_watermarks` + `market_trade_records` schema; in-memory event log stub that implements Chronicle Queue `ExcerptTailer` contract (or a real Chronicle Queue in a `@TempDir`); two shards

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_writeFillRecord_and_advanceWatermark_in_singleTransaction` | Single fill event on shard 0 | Event decoded → `writeInTransaction` + `persistInTransaction` → `conn.commit()` → record in DB; watermark updated |
| `should_notWriteRecord_when_noFillEvents` | Non-fill events only | `market_trade_records` empty; watermark unchanged |
| `should_roundRobin_acrossShards` | Shard 0 has 2 fills, shard 1 has 3 fills | All 5 records written; each shard's watermark advances independently |
| `should_rollbackBothRecordAndWatermark_on_jdbcError` | `DataSource` throws `SQLException` mid-transaction | DB row absent; watermark unchanged; `audit.write.errors.total` incremented |
| `should_resumeFromWatermark_after_restart` | Process shard fill at index 10; restart consumer; shard offers fills at 11, 12 | Consumer starts tailer at 11; fills at 11 and 12 written; fill at 10 not duplicated |
| `should_suppressDuplicate_when_sameShardSeqNoReDelivered` | Force re-delivery of already-committed entry | `ON CONFLICT DO NOTHING`; record count unchanged |
| `should_processAllCatchUpFills_before_enteringLiveTail` | Watermark at 5; shard has fills at 6, 7, 8, then live tail at 9, 10 | Catch-up writes 6–8 in order; then live writes 9–10 |
| `should_stopGracefully_when_stop_called` | `stop()` called with 3 pending events | Consumer drains 3 events, commits, emits `AUDIT_SHUTDOWN_COMPLETE`, returns |
| `should_handleMultipleShards_withDifferentLags` | Shard 0 at tail; shard 1 lagged by 100 events | Shard 1 catches up independently; shard 0 watermark not held back |
| `should_emitPerShardLagMetric` | 50-event lag on shard 1 | `audit.shard.lag.events` gauge reflects the lag |
| `should_tolerateSingleCorruptEntry` | One corrupt entry injected in shard log | Corrupt entry skipped; WARN logged; subsequent entries processed normally; `audit.corrupt.entries.total` == 1 |
| `should_exitWithFatal_when_consecutiveCorruptThresholdExceeded` | `maxConsecutiveCorrupt=3`; 3 consecutive corrupt entries | `AUDIT_CORRUPT_FATAL` logged; `System.exit(1)` called (intercepted in test via `SecurityManager` or `ExitException` stub) |
| `should_processFilesWithNanos_timestamps` | Fill event with `timestampNanos = System.nanoTime()` | `TradeRecord.timestampNanos` captured at audit-consumer time, not zero |
| `should_writeRecordForBothSides_of_fill` | Matching layer emits two fill events (aggressor + resting) for one match | Two `TradeRecord` rows in `market_trade_records` with distinct `order_id` |

---

### `AuditWatermarkCrashRecoveryIntegrationTest`

**Scope:** `JdbcAuditEventLogWatermark`, `JdbcTradeRecordWriter`, transactional commit atomicity
**Setup:** H2 `DataSource`; simulated crash by rolling back transaction after partial execution

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_neitherRecordNorWatermark_persisted_when_transactionRolledBack` | Roll back transaction after `writeInTransaction` but before commit | `market_trade_records` empty; `audit_watermarks` unchanged |
| `should_notIncrementInMemoryWatermark_when_transactionRolledBack` | Roll back and inspect `lastCommittedPosition()` | Returns pre-transaction value |
| `should_reProcessEntry_on_next_start_when_crash_before_commit` | Fill at index 7 committed; crash; restart; re-deliver index 7 | Idempotent insert; single row; watermark advances to 7 exactly once |
| `should_advanceWatermark_only_after_successfulCommit` | Happy path commit | `lastCommittedPosition()` reflects post-commit value |
| `should_notAdvanceWatermark_when_persistInTransaction_not_called` | Omit `persistInTransaction` call | `lastCommittedPosition()` stays at prior value |
| `should_handleConcurrentRestarts_idempotently` | Two consecutive restarts, each replaying the same range | `market_trade_records` count is idempotent across both restarts |

---

### `AuditRetentionGapIntegrationTest`

**Scope:** `AuditRecoveryCoordinator`, `AuditEventLogWatermark` (file or JDBC), in-memory Chronicle Queue stub
**Setup:** Chronicle Queue stub that reports earliest available index = 100; watermark = 50

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_logWatermarkGapError_when_watermarkBeforeEarliestSegment` | Watermark 50, earliest available 100 | `AUDIT_WATERMARK_GAP` ERROR logged with gap range `[50, 100)` |
| `should_resumeFromEarliestAvailable_when_gapDetected` | As above | Tailer positioned at 100; events from 100 onward processed |
| `should_incrementWatermarkGapMetric_when_gapDetected` | As above | `audit.watermark.gap.total` counter == 1 |
| `should_processFillsAfterGap_normally` | Gap detected, fills at 100–105 | All 6 fills written; watermark advances to 105 |

---

### `AuditShutdownDrainIntegrationTest`

**Scope:** `AuditEventConsumer` stop signal; drain of in-flight events
**Setup:** In-memory event supplier with 10 queued fills; consumer started on background thread

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_drainAllPendingEvents_before_returning_from_run` | `stop()` called while 10 events queued | All 10 records written before `run()` returns |
| `should_emitShutdownCompleteLog` | Graceful stop | `AUDIT_SHUTDOWN_COMPLETE` structured log event emitted |
| `should_notLoseEvents_when_stop_called_during_batch` | Stop signal arrives mid-batch | Batch finishes; writer flushed |
| `should_closeWriterOnStop` | `FileTradeRecordWriter` configured | Writer is flushed and closed after consumer stops |

---

## Performance Tests (JMH)

### `AuditConsumerThroughputBenchmark`

**Target:** `AuditEventConsumer.run()` inner drain loop (Topology A path with `CapturingTradeRecordWriter` replaced by a no-op writer)
**Metric:** throughput (ops/sec), where one op = one `poll()` + filter + `write()` cycle
**Baseline:** > 2,000,000 events/sec sustained (the audit consumer is off-critical-path; its throughput must keep up with a 10,000 fills/sec matching throughput with at least 200× headroom)

```java
@State(Scope.Thread)
public class AuditConsumerThroughputBenchmark {

    private Supplier<MatchingEvent> eventSource;
    private NoOpTradeRecordWriter writer;

    @Setup
    public void setUp() {
        // Pre-fill a ring of 1024 MatchingEvent stubs cycling between FILL and non-fill
        // Supplier drains them round-robin
    }

    @Benchmark
    @BenchmarkMode(Mode.Throughput)
    public void drainOneEvent(Blackhole bh) {
        // Call the same filter-and-write path exercised by AuditEventConsumer
    }

    @Benchmark
    @BenchmarkMode(Mode.SampleTime)
    public void drainBatchOf256(Blackhole bh) {
        // Drain 256 events in a tight loop; measures batch processing latency
    }
}
```

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-AU-01 | `AuditEventConsumerTopologyBCIntegrationTest` | `should_writeFillRecord_and_advanceWatermark_in_singleTransaction`, `should_roundRobin_acrossShards` | Verifies CQ tailer per shard; no in-memory queue in B/C path |
| AC-AU-02 | `AuditEventConsumerTopologyBCIntegrationTest`, `JdbcAuditEventLogWatermarkTest` | `should_writeFillRecord_and_advanceWatermark_in_singleTransaction`, `should_persistPosition_when_persistInTransaction_called` | Watermark updated after each write and survives restart |
| AC-AU-03 | `AuditEventConsumerTopologyBCIntegrationTest`, `AuditWatermarkCrashRecoveryIntegrationTest` | `should_resumeFromWatermark_after_restart`, `should_reProcessEntry_on_next_start_when_crash_before_commit` | No fills omitted; restart resumes from last committed position |
| AC-AU-04 | `AuditEventConsumerTopologyBCIntegrationTest` | `should_handleMultipleShards_withDifferentLags` | No lease, no standby; single consumer confirmed by design |
| AC-AU-05 | `AuditEventConsumerTopologyBCIntegrationTest` | `should_roundRobin_acrossShards`, `should_handleMultipleShards_withDifferentLags` | One tailer + watermark per shard; all consumed by same consumer |
| AC-AU-06 | `AuditEventConsumerTopologyBCIntegrationTest` | `should_processAllCatchUpFills_before_enteringLiveTail` | Catch-up completes without coordinating with other layers |
| AC-AU-07 | `AuditRetentionGapIntegrationTest` | `should_logWatermarkGapError_when_watermarkBeforeEarliestSegment`, `should_resumeFromEarliestAvailable_when_gapDetected`, `should_incrementWatermarkGapMetric_when_gapDetected` | Alert logged; resumes from earliest; gap metric incremented |
| AC-AU-08 | `AuditEventConsumerTopologyATest` | All tests in class | Topology A drains in-memory queue; no watermark or catch-up |
| AC-AU-09 | `AuditConsumerThroughputBenchmark` | `drainBatchOf256` | Throughput >> 10,000 fills/sec; 300,000-entry catch-up within 30 s at benchmark rate |
| AC-AU-10 | `AuditEventConsumerTopologyBCIntegrationTest`, `AuditWatermarkCrashRecoveryIntegrationTest` | `should_suppressDuplicate_when_sameShardSeqNoReDelivered`, `should_reProcessEntry_on_next_start_when_crash_before_commit` | Idempotent `ON CONFLICT DO NOTHING` prevents duplicate records |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml (market-audit test profile)
market:
  topology: SINGLE_PROCESS
  persistence:
    enabled: false
  audit:
    enabled: true
    trade-record-dir: ${java.io.tmpdir}/audit-test/trades
    watermark-dir: ${java.io.tmpdir}/audit-test/watermarks
    watermark:
      store-type: FILE
    format: CSV
    batch-size: 16
    idle-strategy: YIELD
    ha:
      max-consecutive-corrupt-entries: 3
  metrics:
    enabled: false
```

```yaml
# src/test/resources/application-integration-test.yml (integration profile — H2)
market:
  audit:
    watermark:
      store-type: JDBC
    batch-size: 64
```

**JUnit 5 tags used:**

| Tag | Scope |
|-----|-------|
| `@Tag("unit")` | All unit tests; fast; no I/O except `@TempDir` filesystem |
| `@Tag("integration")` | Integration tests with JDBC or Chronicle Queue |
| `@Tag("performance")` | JMH benchmarks (run separately after `mvn package`) |

Run unit tests only:
```bash
mvn test -Dgroups="unit"
```

Run integration tests:
```bash
mvn test -Dgroups="integration"
```

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|-----------|-------------|------------|
| Chronicle Queue unavailable in unit scope | Chronicle Queue is a runtime-only dependency; unit tests cannot import `ExcerptTailer` directly | Introduce a `EventLogTailer` interface in `market-audit` wrapping `ExcerptTailer`; unit tests use a stub; integration tests use a real Chronicle Queue in `@TempDir`. Alternatively, integration tests for Topology B/C can be tagged `@Tag("integration")` and executed separately |
| `System.exit(1)` in fatal corrupt-entry path | Standard JUnit cannot intercept `System.exit(1)` without a `SecurityManager`, which is deprecated in Java 17+ | Use a `FatalHandler` interface (default: `() -> System.exit(1)`) injected into `AuditEventConsumer`; tests inject a handler that throws a custom `FatalException` instead |
| Transactional atomicity is hard to observe externally | The single-transaction boundary between trade record and watermark is the key correctness invariant but involves internal JDBC state | Use `AuditWatermarkCrashRecoveryIntegrationTest` with deliberate rollbacks; assert both table state and in-memory watermark before and after each simulated failure |
| AC-AU-09 catch-up duration is a throughput target, not a timing assertion | 30-second wall-clock bound is environment-dependent | Express as a JMH throughput assertion: verify > 10,000 events/sec sustained; document that 300,000 entries complete in < 30 s at that rate; do not use `@Timeout` in CI tests |
| No domain-model unit for `MatchingEvent` | `MatchingEvent` is a `market-api` flyweight interface; `market-audit` tests need stubs | `MatchingEventFixture` creates Mockito mocks; integration tests use `MutableMatchingEvent` from `market-matching` or a local stub record implementing the interface |
