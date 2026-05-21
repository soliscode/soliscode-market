# Test Design: Feature 015 — Audit HA

> Source: docs/system-design/features/015-audit-ha/requirements.md, docs/system-design/features/015-audit-ha/design.md, docs/tech-design/features/015-audit-ha.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Type | Module | Target Class(es) |
|------------|------|--------|-----------------|
| `JdbcAuditEventLogWatermarkTest` | Unit | `market-audit` | `JdbcAuditEventLogWatermark` |
| `ShardTailerStateTest` | Unit | `market-audit` | `ShardTailerState` |
| `AuditEventConsumerTopologyATest` | Unit | `market-audit` | `AuditEventConsumer` (Topology A path) |
| `AuditEventConsumerRoundRobinTest` | Unit | `market-audit` | `AuditEventConsumer` (Topology B/C round-robin loop) |
| `AuditEventConsumerCorruptEntryTest` | Unit | `market-audit` | `AuditEventConsumer.handleCorruptEntry` |
| `AuditRecoveryCoordinatorTest` | Unit | `market-audit` | `AuditRecoveryCoordinator` |
| `JdbcTradeRecordWriterTest` | Unit | `market-audit` | `JdbcTradeRecordWriter` |
| `TradeRecordWriterDefaultMethodTest` | Unit | `market-audit` | `TradeRecordWriter` default method contract |
| `AuditMetricsTest` | Unit | `market-audit` | `AuditMetrics` |
| `AuditWatermarkRecoveryIntegrationTest` | Integration | `market-audit` | `AuditEventConsumer`, `JdbcAuditEventLogWatermark`, `JdbcTradeRecordWriter` |
| `AuditMultiShardIntegrationTest` | Integration | `market-audit` | `AuditEventConsumer`, `ShardTailerState`, `AuditRecoveryCoordinator` |
| `AuditRollingUpdateIntegrationTest` | Integration | `market-audit` | `AuditEventConsumer`, `AuditRecoveryCoordinator` |
| `AuditRetentionGapIntegrationTest` | Integration | `market-audit` | `AuditRecoveryCoordinator` (gap handling path) |
| `AuditCatchUpThroughputBenchmark` | JMH benchmark | `market-audit` | `AuditEventConsumer` catch-up loop |
| Phase 10.5 system test | System | `market-system-tests` | **NOT REQUIRED — Phase 10.5**: [docs/test-coverage-plan.md](../../test-coverage-plan.md) §10.5 explicitly says *"Already largely covered by `AuditRecoveryCoordinator` design and unit tests; add a Topology B end-to-end test only if a regression appears."* No new test class is planned. |

All integration tests in this list require a JDBC-capable in-memory database (H2 in PostgreSQL compatibility mode) or Testcontainers with `postgres:16`. Testcontainers-based tests are tagged `@Tag("docker")` and excluded from the default CI profile unless Docker is available.

---

## Fixtures and Builders

### `FakeChronicleQueue`

A test double that simulates a Chronicle Queue without I/O. Backed by a `List<byte[]>` of pre-encoded `MatchingEvent` SBE frames. Implements just enough of the Chronicle Queue tailer surface to exercise the `readingDocument()` / `isPresent()` / `index()` / `moveToIndex()` contract. Returns a controllable `DocumentContext` stub.

Key factory methods:
- `FakeChronicleQueue.withFillEvents(int count)` — pre-populates N synthetic fill events with sequential indices
- `FakeChronicleQueue.withCorruptEntryAt(long index)` — injects a corrupt frame (bad magic bytes) at the given index
- `FakeChronicleQueue.withEarliestAvailableIndex(long index)` — simulates segment trim; `moveToIndex(i)` returns false for any `i < index`

### `MatchingEventBuilder`

Assembles a `MutableMatchingEvent` with sensible defaults. Test methods call specific setters to vary only the property under test.

```java
MatchingEventBuilder.aFillEvent()
    .withShardId(0)
    .withSeqNo(1001L)
    .withOrderId(0x0001_000000000001L)
    .withInstrumentId(1)
    .withSide(Side.BUY)
    .withFillPrice(100_0000L)     // 100.0000 in fixed-point
    .withFillQty(100L)
    .build();
```

### `TradeRecordAssert`

Custom AssertJ assertion for the `TradeRecord` value type. Provides `hasShardId(int)`, `hasSeqNo(long)`, `hasOrderId(long)`, `hasFillPrice(long)`, `hasFillQty(long)`. Reduces test verbosity for JDBC write assertions.

### `WatermarkDbFixture`

JUnit 5 extension that creates and tears down an H2 `audit_watermarks` table with the schema from `V5__add_audit_watermarks.sql`. Provides:
- `insertWatermark(int shardId, long position)` — seed row
- `readWatermark(int shardId) → long` — assertion helper
- `rowCount() → int` — asserts no orphaned rows

### `TradeRecordDbFixture`

Companion extension that creates `market_trade_records` with the `UNIQUE (shard_id, seq_no)` constraint. Provides:
- `countRecords() → int`
- `findRecord(int shardId, long seqNo) → Optional<TradeRecord>`

### `InMemoryAuditMetrics`

Test implementation of `AuditMetrics` backed by simple `AtomicLong` counters. Used instead of the Agrona `CountersManager` in unit tests to avoid off-heap setup. Exposes `getCorruptEntries()`, `getWatermarkGaps()`, `getCatchUpEventsProcessed()`, `getTradeRecordsWritten()`, `getWriteErrors()`.

---

## Unit Tests

### `JdbcAuditEventLogWatermarkTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `loadFromDb_returnsMinusOneWhenNoRowExists` | No row for shard 0 in `audit_watermarks` | `lastCommittedPosition()` returns `-1` |
| `loadFromDb_returnsCommittedPositionOnExistingRow` | Row exists with `position=500` | `lastCommittedPosition()` returns `500` |
| `advance_updatesInMemoryPositionOnly` | Call `advance(501)` without calling `persistInTransaction` | `lastCommittedPosition()` returns `501`; no DB write yet |
| `advance_rejectsNonMonotonicPosition` | Call `advance(500)` when current position is `500` | Throws `IllegalArgumentException` |
| `advance_rejectsRegressingPosition` | Call `advance(499)` when current position is `500` | Throws `IllegalArgumentException` |
| `persistInTransaction_writesInsertWhenNoExistingRow` | No existing row; call `advance(1)` then `persistInTransaction(conn)` | Row inserted with `shard_id=0, position=1` |
| `persistInTransaction_updatesExistingRow` | Existing row with `position=1`; call `advance(2)` then `persistInTransaction(conn)` | Row updated to `position=2`; exactly one row in table |
| `persistInTransaction_isIdempotentOnConflict` | Two identical `persistInTransaction` calls with same position | Second upsert leaves `position` unchanged; no duplicate row |
| `flush_isNoOp` | Call `flush()` at any time | No exception; no DB write |

### `ShardTailerStateTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `consecutiveCorruptMutationViaArrayRef` | Record created with `consecutiveCorrupt = new int[]{0}`; increment via `consecutiveCorrupt()[0]++` | Field value is `1` after increment (record is not replaced) |
| `shardIdAccessor` | Record constructed with `shardId=2` | `shardId()` returns `2` |
| `recordEquality` | Two records with identical field references | `equals` holds by Java record semantics |

### `AuditEventConsumerTopologyATest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `drainsFillEventsFromInMemoryQueue` | `SpscArrayQueue` contains 3 fill events; consumer drains until queue empty | `TradeRecordWriter.write()` called 3 times in order |
| `ignoresNonFillEvents` | Queue contains a `BookChanged` event (eventType=2) followed by a fill | Only one `TradeRecordWriter.write()` call |
| `stopsWhenRunningFlagCleared` | `running` set to `false` during drain | Consumer exits loop without processing further entries |
| `noWatermarkInteractionInTopologyA` | Full drain cycle | No watermark object accessed; `FileAuditEventLogWatermark` is a no-op |
| `noExceptionWhenQueueEmpty` | Empty queue polled repeatedly | No exception; idle strategy invoked |

### `AuditEventConsumerRoundRobinTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `drainsAllShardsInRoundRobin` | Two shards each with 5 fill events | All 10 fill events processed in round-robin order; both shards fully drained |
| `continuesOtherShardsWhenOneShardIsEmpty` | Shard 0 has 3 events; shard 1 has 0 events | Shard 0's 3 events processed; shard 1 polled but skipped |
| `callsIdleStrategyWhenAllShardsEmpty` | Both shards empty on first iteration | Idle strategy invoked; no `TradeRecordWriter.write()` call |
| `eachFillCallsProcessEventTransactionally` | Single shard with 2 fill events | `processEventTransactionally` called twice with correct shard and event |
| `skipsNonFillEventsWithoutWritingRecord` | Single shard with interleaved fill and `PhaseChange` events (eventType=4) | `TradeRecordWriter.write()` called only for fill events |
| `resetsConsecutiveCorruptCounterAfterValidEntry` | Shard has 1 corrupt entry followed by 2 valid entries | `consecutiveCorrupt[0]` is `0` after the valid entries |

### `AuditEventConsumerCorruptEntryTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `singleCorruptEntryLogsWarnAndContinues` | One corrupt entry, threshold=3 | WARN logged; `audit.corrupt.entries.total` incremented to 1; tailer advanced past corrupt index; next valid entry is processed |
| `twoConsecutiveCorruptEntriesDoNotExit` | Two consecutive corrupt entries, threshold=3 | Process continues; `consecutiveCorrupt[0]` reaches 2 |
| `thresholdExceededCallsSystemExit` | Four consecutive corrupt entries, threshold=3 | `System.exit(1)` called; FATAL log emitted with shard id and count |
| `corruptEntryCounterResetAfterValidEntry` | 2 corrupt entries followed by 1 valid entry, threshold=3 | `consecutiveCorrupt[0]` reset to 0; no exit |
| `corruptEntryMetricIncrementedPerEntry` | 3 separate corrupt entries across different iterations | `audit.corrupt.entries.total` is 3 |

Test note: `System.exit(1)` is intercepted using a JVM Security Manager stub or a `SystemExitException` pattern (e.g. via `SecurityManager` override or `System.setOut` replacement) to assert without terminating the test JVM.

### `AuditRecoveryCoordinatorTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `opensTailerAtWatermarkPluOne` | Shard with watermark at position 99 | Tailer opened via `moveToIndex(100)` |
| `opensTailerAtPositionZeroWhenNoWatermark` | Watermark returns `-1` (no row) | Tailer opened via `moveToIndex(0)` |
| `drainsFromResumePositionToTail` | 50 entries between watermark and tail | `processEventTransactionally` called 50 times; `AUDIT_CATCHUP_COMPLETE` logged |
| `emitsCatchupStartedLogEvent` | Normal catch-up | `AUDIT_CATCHUP_STARTED` structured log event emitted per shard |
| `emitsCatchupCompleteLogEvent` | All shards caught up | `AUDIT_CATCHUP_COMPLETE` log event emitted once |
| `incrementsAuditCatchupEventsProcessed` | 30 entries processed during catch-up | `audit.catchup.events.processed` counter is 30 |
| `handlesRetentionGapByResumingFromEarliestAvailable` | Resume position 50; earliest available is 75 | Logs ERROR with gap range (50 to 75); `audit.watermark.gap.total` incremented; tailing begins from 75 |
| `handlesMultipleShardsCatchUpIndependently` | Three shards with different watermarks | Each shard opens tailer at its own `watermark + 1`; all shards drained to their respective tails |

### `JdbcTradeRecordWriterTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `writeInTransaction_insertsRowWhenNoConflict` | No existing row for (shard_id=0, seq_no=1001) | Row inserted with all fill fields; `SELECT COUNT(*)` returns 1 |
| `writeInTransaction_doesNothingOnConflict` | Row already exists for (0, 1001) | Second insert is silently ignored; `SELECT COUNT(*)` remains 1; no exception |
| `writeInTransaction_usesCallerConnection` | Connection passed has `autoCommit=false` | No commit called inside `writeInTransaction`; caller commits externally; row visible only after caller commits |
| `writeFillsBothSidesAsSeparateRows` | Fill event produces buyer and seller records | Two rows inserted with correct `side` values and same `seq_no` |
| `write_defaultMethodDelegatesToNonTransactionalWrite` | `FileTradeRecordWriter` stub with default `writeInTransaction` | `write(record)` is called; no JDBC interaction |

### `TradeRecordWriterDefaultMethodTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `defaultWriteInTransactionDelegatesToWrite` | Anonymous `TradeRecordWriter` implementation that overrides only `write` | Calling `writeInTransaction(conn, record)` invokes `write(record)` |

### `AuditMetricsTest`

| Method | Scenario | Expected |
|--------|----------|----------|
| `allCounterSlotsAllocatedAtConstruction` | `AuditMetrics` constructed with a `CountersManager` | Slots for all four counters claimed without error |
| `incrementCorruptEntries_incrementsCorrectSlot` | Call `incrementCorruptEntries()` twice | Counter at `audit.corrupt.entries.total` slot is 2 |
| `incrementWatermarkGaps_incrementsCorrectSlot` | Call `incrementWatermarkGaps()` once | Counter at `audit.watermark.gap.total` slot is 1 |
| `incrementCatchUpEventsProcessed_addsCorrectDelta` | Call `incrementCatchUpEventsProcessed(100)` | Counter at `audit.catchup.events.processed` is 100 |
| `shardLagGauge_updatedPerShard` | Call `updateShardLag(shardId=1, lag=250)` | Per-shard gauge slot for shard 1 reflects value 250 |

---

## Integration Tests

### `AuditWatermarkRecoveryIntegrationTest`

Tests AC-AU-02 and AC-AU-03: watermark survives process restart and catch-up processes all fills.

**Setup:** H2 in PostgreSQL mode with `audit_watermarks` and `market_trade_records` tables. One shard backed by a `FakeChronicleQueue` with 10 fill events (indices 0–9).

| Method | Steps | Expected |
|--------|-------|----------|
| `watermarkPersistedAfterFirstRun` | Start consumer; process events 0–4; simulate shutdown mid-stream | `audit_watermarks` row shows position 4 |
| `catchUpResumesFromLastWatermarkOnRestart` | Initial run processes 0–4; second instance starts with same DB | Second run processes events 5–9 only; total `market_trade_records` rows = 10 |
| `noFillsOmittedAfterCrashMidTransaction` | Commit succeeds for 0–3; JDBC exception on position 4 (simulated); restart | On restart, event 4 is re-processed; `market_trade_records` has exactly 5 rows; watermark = 4 |
| `idempotentInsertPreventsDoubleCountOnRestart` | Events 0–5 committed to DB; watermark not advanced (simulates crash between commit and `advance`); restart | Events 0–5 are re-processed; `DO NOTHING` prevents duplicates; total rows = 6; no exception |
| `watermarkRowCreatedForNewShard` | No pre-existing row for shard 0; consumer processes 3 events | `audit_watermarks` row created with `position = 2` (0-indexed Chronicle Queue index of third event) |

### `AuditMultiShardIntegrationTest`

Tests AC-AU-05: one tailer and one watermark per shard, same process.

**Setup:** Two `FakeChronicleQueue` instances for shards 0 and 1, each with 20 fill events.

| Method | Steps | Expected |
|--------|-------|----------|
| `eachShardHasIndependentWatermark` | Full drain of both shards | Two rows in `audit_watermarks` with correct positions; neither watermark value equals the other shard's |
| `slowShardDoesNotBlockFastShard` | Shard 1's `FakeChronicleQueue` stalls on read 10 | Shard 0 continues to drain normally; shard 1 halts at position 9 |
| `orphanedWatermarkRowIsHarmless` | Shard 2 row pre-seeded in DB; no tailer configured for shard 2 | No error on startup; shard 2 row remains untouched |
| `allShardsDrainedBeforeShutdown` | Both shards have pending events when `stop()` is called | Shutdown waits for final transaction commit on each shard; `AUDIT_SHUTDOWN_COMPLETE` logged |

### `AuditRollingUpdateIntegrationTest`

Tests AC-AU-06 and AC-AU-09: planned update with no cross-layer coordination; catch-up bounded by downtime times fill rate.

**Setup:** `FakeChronicleQueue` for one shard pre-populated with 300,000 fill entries (simulating 30 s of downtime at 10,000 fills/s).

| Method | Steps | Expected |
|--------|-------|----------|
| `noCoordinationSignalRequiredOnRestart` | Watermark seeded at position 0; consumer started | Consumer reads watermark and begins catch-up without any external trigger or handshake |
| `catchUpCompletesWithin30Seconds` | 300,000-entry queue; consumer started with watermark=0 | All 300,000 entries processed; `AUDIT_CATCHUP_COMPLETE` logged within 30 s wall time |
| `catchUpEmitsProgressCounter` | 300,000 entries in queue | `audit.catchup.events.processed` reaches 300,000; counter is monotonically increasing |
| `liveEventsDrainedAfterCatchUp` | Catch-up completes; 10 more events appended to queue | 10 additional events processed in live-tail mode; total records = 300,010 |

Performance assertion in `catchUpCompletesWithin30Seconds` uses `assertThat(durationMs).isLessThan(30_000)`. This is a functional throughput bound test, not a JMH benchmark. If this test proves flaky in slow CI environments, it can be promoted to the JMH benchmark class and removed from integration tests.

### `AuditRetentionGapIntegrationTest`

Tests AC-AU-07: watermark before earliest retained segment produces alert, resumes from earliest, reports gap.

**Setup:** `FakeChronicleQueue` for one shard with earliest available index at 200. DB watermark seeded with position 50.

| Method | Steps | Expected |
|--------|-------|----------|
| `logsErrorWithGapRange` | Consumer started; `moveToIndex(51)` returns `false` from `FakeChronicleQueue` | `AUDIT_WATERMARK_GAP` ERROR log entry containing `expected-position=51, earliest-available=200, gap=149` |
| `incrementsWatermarkGapCounter` | Gap condition encountered once | `audit.watermark.gap.total` is 1 |
| `resolvesGapByResumingFromEarliestAvailable` | Gap detected; consumer continues | Tailing begins from position 200; subsequent fill events are processed normally |
| `gapEntriesAbsentFromTradeRecords` | Gap from 51 to 199; entries 200–210 present in queue | `market_trade_records` contains only entries from position 200 onwards; no row for any index < 200 |

---

## Performance Tests (JMH)

### `AuditCatchUpThroughputBenchmark`

**Class:** `com.soliscode.market.audit.AuditCatchUpThroughputBenchmark`
**Module:** `market-audit`
**Benchmark mode:** `Throughput`

**Purpose:** Verify that the round-robin drain loop can process ≥ 300,000 fill events per second per shard (satisfying AC-AU-09: 300,000 entries in under 30 s implies sustained throughput > 10,000 entries/s; the benchmark validates the realistic ceiling).

**Setup:**
- One shard with a pre-populated `FakeChronicleQueue` of 1,000,000 synthetic fill events.
- `JdbcTradeRecordWriter` replaced with a no-op stub (to isolate Chronicle Queue read throughput from JDBC write throughput).
- `JdbcAuditEventLogWatermark` replaced with an in-memory stub.
- Benchmark resets the tailer position to the start before each invocation.

| Benchmark Method | Measured Unit | Target |
|-----------------|---------------|--------|
| `drainOneShard_noJdbc` | Events/second | ≥ 1,000,000 events/s (warm, single-shard, no JDBC) |
| `drainTwoShards_noJdbc` | Events/second | ≥ 800,000 total events/s (two shards round-robin) |

**Execution:**
```bash
java -jar market-audit/target/benchmarks.jar -f 1 -wi 5 -i 10 AuditCatchUpThroughputBenchmark
```

**Rationale:** The functional integration test `catchUpCompletesWithin30Seconds` provides a wall-clock bound with real Chronicle Queue I/O. The JMH benchmark isolates the loop logic and provides stable regression tracking across commits. The JDBC write throughput is separately benchmarked by `JdbcTradeRecordWriterBenchmark` (not in this feature scope).

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test Class | Test Method(s) |
|-------|-----------|------------|----------------|
| AC-AU-01 | `AuditEventConsumer` tails event log via independent tailer per shard (Topology B/C) | `AuditMultiShardIntegrationTest` | `eachShardHasIndependentWatermark`, `slowShardDoesNotBlockFastShard` |
| AC-AU-02 | Durable watermark per shard updated after each record write and survives restart | `AuditWatermarkRecoveryIntegrationTest` | `watermarkPersistedAfterFirstRun`, `catchUpResumesFromLastWatermarkOnRestart` |
| AC-AU-03 | On restart, audit layer resumes from last watermark; all fills processed in order; none omitted | `AuditWatermarkRecoveryIntegrationTest` | `catchUpResumesFromLastWatermarkOnRestart`, `noFillsOmittedAfterCrashMidTransaction` |
| AC-AU-04 | Single-instance consumer; no lease, standby, or quiescence gating | `AuditEventConsumerRoundRobinTest` | `drainsAllShardsInRoundRobin` (no mock `LeaseManager` in wiring); `AuditRollingUpdateIntegrationTest.noCoordinationSignalRequiredOnRestart` |
| AC-AU-05 | Multiple shards: one tailer and one watermark per shard, same process | `AuditMultiShardIntegrationTest` | `eachShardHasIndependentWatermark` |
| AC-AU-06 | Planned update: catches up from watermark; no coordination with other layers | `AuditRollingUpdateIntegrationTest` | `noCoordinationSignalRequiredOnRestart`, `liveEventsDrainedAfterCatchUp` |
| AC-AU-07 | Watermark before earliest retained segment: alert logged, resumes from earliest, reports gap | `AuditRetentionGapIntegrationTest` | `logsErrorWithGapRange`, `resolvesGapByResumingFromEarliestAvailable`, `incrementsWatermarkGapCounter`, `gapEntriesAbsentFromTradeRecords` |
| AC-AU-08 | Topology A: drains in-memory queue; no watermark or catch-up | `AuditEventConsumerTopologyATest` | `drainsFillEventsFromInMemoryQueue`, `noWatermarkInteractionInTopologyA` |
| AC-AU-09 | Catch-up at 10,000 fills/s for 30 s downtime completes in under 30 s | `AuditRollingUpdateIntegrationTest` | `catchUpCompletesWithin30Seconds`; `AuditCatchUpThroughputBenchmark.drainOneShard_noJdbc` |
| AC-AU-10 | No fill duplicated in `market_trade_records` after rolling restart | `AuditWatermarkRecoveryIntegrationTest` | `idempotentInsertPreventsDoubleCountOnRestart`; `JdbcTradeRecordWriterTest.writeInTransaction_doesNothingOnConflict` |

---

## Test Configuration

### H2 Schema Setup

Integration tests use H2 in PostgreSQL compatibility mode (`MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE`). The `WatermarkDbFixture` and `TradeRecordDbFixture` JUnit 5 extensions create tables using the DDL from `V5__add_audit_watermarks.sql`:

```java
@ExtendWith({WatermarkDbFixture.class, TradeRecordDbFixture.class})
class AuditWatermarkRecoveryIntegrationTest { ... }
```

The H2 datasource is created per test class with `@BeforeAll` to minimize setup overhead. Each test method gets a clean slate via `@BeforeEach` truncate, not table recreation.

### Chronicle Queue Test Double

`FakeChronicleQueue` uses an in-process `ArrayList<byte[]>` as the log. No real disk or off-heap memory is allocated. This keeps unit tests fast (< 10 ms each) and avoids Chronicle Queue's native file mapping from interfering with CI file system limits.

### System.exit Interception

Tests that assert on `System.exit(1)` in `AuditEventConsumerCorruptEntryTest` use a JUnit 5 extension that installs a `SecurityManager` stub before the test and restores it after. The `SecurityManager.checkExit(int status)` implementation throws a `SystemExitException` instead of calling the native exit. The extension is registered via `@ExtendWith(SystemExitInterceptor.class)`.

Alternative: replace the direct `System.exit(1)` call in `handleCorruptEntry` with an injectable `Runnable fatalExitHook` (defaulting to `() -> System.exit(1)`). This makes the test simpler and avoids `SecurityManager`. The tech design should be clarified on which approach is preferred.

### JMH Benchmark Execution

Benchmarks run from the shaded benchmark JAR produced by `mvn package`:

```bash
java -jar market-audit/target/benchmarks.jar -f 1 -wi 5 -i 10
```

Benchmarks are not run as part of `mvn test`. They require explicit invocation and are excluded from the Surefire test runner via `@Tag("benchmark")`.

### Tags

| Tag | Applied To | Purpose |
|-----|------------|---------|
| `@Tag("unit")` | All `*Test` classes in `market-audit` | Fast, no I/O, run in default `mvn test` |
| `@Tag("integration")` | `*IntegrationTest` classes | Require H2 or Docker; excluded from unit-only profile |
| `@Tag("docker")` | Tests using Testcontainers (optional Postgres variant) | Excluded from CI unless `DOCKER_AVAILABLE=true` |
| `@Tag("benchmark")` | JMH classes | Never run via Surefire |

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|------------|-------------|------------|
| `System.exit(1)` testability | `handleCorruptEntry` calls `System.exit(1)` directly, requiring `SecurityManager` interception or an injectable hook to test without killing the JVM | Recommend injectable `fatalExitHook` in `AuditEventConsumer` constructor (defaults to `() -> System.exit(1)`); this is a minor design clarification not affecting AC coverage |
| Chronicle Queue API surface | `FakeChronicleQueue` must faithfully simulate the `DocumentContext` / `ExcerptTailer` contract; Chronicle Queue's API is not interface-only in all versions, complicating mocking | Use Chronicle Queue's own in-process `SingleChronicleQueue` in a temp directory for integration tests if `FakeChronicleQueue` fidelity becomes a source of test failures |
| H2 PostgreSQL compatibility | H2's `ON CONFLICT DO NOTHING` support in PostgreSQL mode is generally reliable but may diverge for complex upsert patterns | Use Testcontainers with real PostgreSQL 16 for `JdbcTradeRecordWriterTest` if H2 compatibility issues arise |
| JDBC rollback simulation | Simulating a mid-commit failure (for `noFillsOmittedAfterCrashMidTransaction`) requires a mock `DataSource` that throws on `commit()` at a controlled point | Use a `SpyDataSource` wrapping H2 that throws `SQLException` on the N-th `commit()` call |
| Catch-up throughput assertion fragility | `catchUpCompletesWithin30Seconds` is a wall-clock test; it may be flaky under CI resource contention | Set a generous bound (e.g. 120 s for CI) and rely on `AuditCatchUpThroughputBenchmark` for the precise throughput regression guarantee |
| `audit.shard.lag.events` gauge testing | The per-shard lag gauge requires access to both the tailer's current index and the log tail position, which the `FakeChronicleQueue` must expose | Add `tailIndex()` to the `FakeChronicleQueue` API; the gauge computation is `tailIndex - tailerIndex` and should have a dedicated unit test in `AuditMetricsTest.shardLagGauge_updatedPerShard` |
| Graceful shutdown drain coverage | The integration test `allShardsDrainedBeforeShutdown` must observe that the final transaction commits before the thread exits, which is timing-sensitive | Use a `CountDownLatch` in the test: the `FakeChronicleQueue` releases the latch when the last entry is read; the test asserts the latch reaches zero before asserting on DB row counts |
