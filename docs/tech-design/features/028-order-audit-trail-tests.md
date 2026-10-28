# Test Design: Feature 028 — Order Audit Trail

> Source: docs/system-design/features/028-order-audit-trail/requirements.md, docs/system-design/features/028-order-audit-trail/design.md, docs/tech-design/features/028-order-audit-trail.md, docs/tech-design/modules/market-audit.md, docs/tech-design/modules/market-session.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Test fixture decomposition strategy | B: Three per-concern fixtures — `ClockAndTimestampFixture` (session+matching layers, `ManualNanosecondClock` shared across both threads), `AuditConsumerFixture` (AuditEventConsumer + in-memory rejection queue + mock JDBC), `AuditJdbcFixture` (H2 in MODE=PostgreSQL, Flyway migrations, `JdbcAuditRecordWriter`) | Narrowly scoped, independently reusable, avoids H2 startup cost on clock-only tests |
| JDBC layer test strategy | A: H2 in MODE=PostgreSQL with Flyway migrations applied in `@BeforeAll`. Tests `JdbcAuditRecordWriter.writeInTransaction()`, `JdbcAuditEventLogWatermark.persistInTransaction()`, and the full `flushBatch()` transaction as real SQL. Validates `ON CONFLICT DO NOTHING` idempotent upsert and watermark co-commit correctness for AC-AT-11 and AC-AT-24 | Exercises real SQL semantics including constraint behavior and index usage without requiring PostgreSQL infrastructure in CI |
| Clock correctness test approach | A: `ManualNanosecondClock` for all unit tests of AC-AT-08 (`receiptTimestampNs < executionTimestampNs`) and AC-AT-09 (sweep fills share `executionTimestampNs`) — advance clock manually between capture points. Test `NanotimeAnchorClock` anchor refresh separately in a dedicated `NanotimeAnchorClockTest` that observes multiple refresh cycles and asserts drift is within interval + 2 ms for AC-AT-18 | Deterministic unit tests for business logic; separate bounded-drift test for the production clock implementation |
| AuditEventConsumer round-robin test strategy | A: In-memory stubs for all `AuditEventConsumer` unit tests — `ShardTailerState` backed by pre-loaded `ArrayDeque<MatchingEvent>`, rejection source backed by `MpscArrayQueue`, `RECOVERY_FENCE` injected as a synthetic fence event object. No Chronicle Queue in `market-audit` test scope. Chronicle Queue exercised in end-to-end integration tests in `market-app` scope | Keeps `market-audit` tests fast, deterministic, and dependency-free from Chronicle Queue at compile time |
| Session-layer rejection path test placement | A: Two-level approach. Unit test in `market-session` verifies `FIXTranslator` enqueues a correctly populated `MutableAuditRejection` into the rejection queue (assert all AT-6 fields via `AuditRejectionNotification` interface, no `market-audit` import). Separate integration test in `market-app` verifies end-to-end that the record appears in H2 `audit_order_events` with `shard_id=-1` and `execution_timestamp_ns=0` | Preserves compile-time layer isolation; each layer owns its own assertion scope |

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `ManualNanosecondClockTest` | `com.soliscode.market.api` | Unit | 4 | Verify `setTime`, `advance`, `currentTimeNs` contract of `ControllableNanosecondClock` |
| `NanotimeAnchorClockTest` | `com.soliscode.market.app.clock` | Unit | 5 | Verify anchor refresh, drift bound, volatile semantics, start/stop lifecycle |
| `FIXTranslatorAuditTest` | `com.soliscode.market.session` | Unit | 8 | Verify `receiptTimestampNs` capture, `clOrdId` encoding, rejection queue enqueue, AT-6 fields |
| `MutableAuditRejectionTest` | `com.soliscode.market.session` | Unit | 3 | Verify POJO field setters/getters and reset semantics |
| `AuditComplianceValidatorTest` | `com.soliscode.market.audit` | Unit | 6 | Verify startup validation rules for compliance mode + clock source combinations |
| `AuditOrderEventMapperTest` | `com.soliscode.market.audit` | Unit | 10 | Verify mapping from `MatchingEvent` and `AuditRejectionNotification` to `AuditOrderEvent` for all ExecType values and cancel reason codes |
| `InstrumentProcessorAuditTest` | `com.soliscode.market.matching` | Unit | 8 | Verify `executionTimestampNs` capture once per command, sweep timestamp sharing, `cancelReasonCode` derivation for all command types |
| `AuditEventConsumerRoundRobinTest` | `com.soliscode.market.audit` | Unit | 7 | Verify round-robin polling, batch accumulation, flush on size/time threshold, `RECOVERY_FENCE` orphan range skip |
| `JdbcAuditRecordWriterTest` | `com.soliscode.market.audit` | Unit | 6 | Verify `writeInTransaction`, idempotent upsert `ON CONFLICT DO NOTHING`, batch semantics against H2 |
| `JdbcAuditEventLogWatermarkTest` | `com.soliscode.market.audit` | Unit | 5 | Verify `persistInTransaction`, watermark read-on-startup, new-shard initialization |
| `AuditFlushBatchTransactionTest` | `com.soliscode.market.audit` | Integration | 4 | Verify full `flushBatch()` transaction: inserts + watermark updates committed atomically against H2 |
| `AuditSessionRejectionIntegrationTest` | `com.soliscode.market.app` | Integration | 5 | Verify end-to-end session-layer rejection path: FIX message in → `audit_order_events` row with `shard_id=-1`, `execution_timestamp_ns=0` |
| `AuditNewOrderIntegrationTest` | `com.soliscode.market.app` | Integration | 6 | Verify AC-AT-01 through AC-AT-09 in Topology A: new order, partial fill, fill, cancel, cancel-replace, GTD expiry, timestamp ordering |
| `AuditKillSwitchAndCoDIntegrationTest` | `com.soliscode.market.app` | Integration | 4 | Verify AC-AT-14, AC-AT-15: kill switch and CoD audit records with correct `cancelReasonCode` |
| `AuditRecoveryFenceTest` | `com.soliscode.market.audit` | Integration | 3 | Verify `RECOVERY_FENCE` orphan range skip; no duplicate records written after fence |
| `AuditWatermarkRestartTest` | `com.soliscode.market.audit` | Integration | 4 | Verify watermark survives simulated restart; consumer resumes from committed position (AC-AT-24) |
| `AuditThroughputBenchmark` | `com.soliscode.market.audit` | JMH | 2 | Measure `AuditEventConsumer.run()` throughput and `JdbcAuditRecordWriter.writeInTransaction()` batch write latency |

---

## Fixtures and Builders

### `ClockAndTimestampFixture`

**Purpose:** Provides a `ManualNanosecondClock` instance shared between the session and matching layer under test. Manages clock time advancement so that `receiptTimestampNs` and `executionTimestampNs` have a deterministic, inspectable relationship.

**Used by:** `FIXTranslatorAuditTest`, `InstrumentProcessorAuditTest`, `AuditNewOrderIntegrationTest`, `AuditSessionRejectionIntegrationTest`

**Key methods:**

```java
// Shared ManualNanosecondClock starting at a fixed epoch
ManualNanosecondClock clock();

// Convenience: advance clock by given nanoseconds; returns new clock value
long advance(long deltaNs);

// Returns a NanosecondClock cast (read-only, for injection into production classes)
NanosecondClock readOnlyClock();

// Resets clock to initial value between tests
void reset();
```

---

### `AuditConsumerFixture`

**Purpose:** Wires an `AuditEventConsumer` backed by in-memory stubs. `ShardTailerState`s wrap `ArrayDeque<MatchingEvent>` suppliers; rejection log wraps a `MpscArrayQueue<AuditRejectionNotification>`. The JDBC tier is stubbed with a mock `AuditRecordWriter` (Mockito) or replaced with `AuditJdbcFixture` for SQL-path tests.

**Used by:** `AuditEventConsumerRoundRobinTest`, `AuditRecoveryFenceTest`, `AuditFlushBatchTransactionTest`

**Key methods:**

```java
// Build consumer with N shards, each pre-loaded with events
AuditConsumerFixture withShard(int shardId, List<MatchingEvent> events);

// Inject a pre-loaded rejection queue
AuditConsumerFixture withRejections(List<AuditRejectionNotification> rejections);

// Inject a RECOVERY_FENCE sentinel at a given index position
AuditConsumerFixture withRecoveryFence(int shardId, long fenceIndex, long safePosition);

// Build the AuditEventConsumer under test
AuditEventConsumer build();

// Access the captured AuditOrderEvent records (in-memory stub mode)
List<AuditOrderEvent> capturedEvents();
```

---

### `AuditJdbcFixture`

**Purpose:** Manages an H2 DataSource in `MODE=PostgreSQL`, applies Flyway migrations (including the `audit_order_events` and `audit_watermarks` migrations), and provides helpers to read rows from H2 after tests execute.

**Used by:** `JdbcAuditRecordWriterTest`, `JdbcAuditEventLogWatermarkTest`, `AuditFlushBatchTransactionTest`, `AuditSessionRejectionIntegrationTest`, `AuditNewOrderIntegrationTest`, `AuditWatermarkRestartTest`

**Key methods:**

```java
// @BeforeAll — creates DataSource, runs Flyway
static void initDb();

// @BeforeEach — truncates audit_order_events and audit_watermarks
void clearTables();

// Read all rows from audit_order_events, ordered by (shard_id, event_seq_no)
List<Map<String, Object>> readAuditEvents();

// Read the watermark position for a given shard_id
Long readWatermark(int shardId);

// Expose DataSource for injection
DataSource dataSource();
```

---

### `MatchingEventBuilder`

**Purpose:** Fluent builder for `MutableMatchingEvent` instances in tests. Sets sensible defaults for unused fields so individual tests only specify the fields under assertion.

**Used by:** `AuditOrderEventMapperTest`, `InstrumentProcessorAuditTest`, `AuditEventConsumerRoundRobinTest`

**Key methods:**

```java
static MatchingEventBuilder newEvent();
MatchingEventBuilder execType(ExecType t);
MatchingEventBuilder fillPrice(long p);
MatchingEventBuilder leavesQuantity(long q);
MatchingEventBuilder cancelReasonCode(int c);
MatchingEventBuilder receiptTimestampNs(long ns);
MatchingEventBuilder executionTimestampNs(long ns);
MatchingEventBuilder clOrdId(String id);
MatchingEventBuilder eventSeqNo(long n);
MutableMatchingEvent build();
```

---

### `AuditRejectionBuilder`

**Purpose:** Fluent builder for `MutableAuditRejection` instances. Defaults all fields to safe sentinel values.

**Used by:** `FIXTranslatorAuditTest`, `AuditOrderEventMapperTest`, `AuditEventConsumerRoundRobinTest`, `AuditSessionRejectionIntegrationTest`

**Key methods:**

```java
static AuditRejectionBuilder newRejection();
AuditRejectionBuilder orderId(long id);
AuditRejectionBuilder sessionId(int id);
AuditRejectionBuilder receiptTimestampNs(long ns);
AuditRejectionBuilder clOrdId(String id);
AuditRejectionBuilder rejectionSeqNo(long n);
AuditRejectionBuilder rejectText(String text);
MutableAuditRejection build();
```

---

## Unit Tests

### `ManualNanosecondClockTest`

**Tests:** `ManualNanosecondClock` (implements `ControllableNanosecondClock`)
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `returnsInitialTime` | `new ManualNanosecondClock(1_000_000L)` → `currentTimeNs()` | Returns `1_000_000L` without drift |
| `setTimeUpdatesCurrentTime` | `setTime(5_000_000L)` → `currentTimeNs()` | Returns `5_000_000L` |
| `advanceIncrementsByDelta` | `advance(1_000L)` twice → `currentTimeNs()` | Returns `initialTime + 2_000L` |
| `advanceByZeroIsNoop` | `advance(0)` → `currentTimeNs()` | Returns `initialTime` unchanged |

---

### `NanotimeAnchorClockTest`

**Tests:** `NanotimeAnchorClock`
**Mocks:** None (real `System.nanoTime()` and `System.currentTimeMillis()`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `currentTimeNsIsApproximatelyNow` | Call `currentTimeNs()` on fresh `NanotimeAnchorClock` | Value is within 10 ms of `System.currentTimeMillis() * 1_000_000` |
| `anchorRefreshBoundsDrift` | Start clock with 20 ms interval; sleep 5 × interval; call `currentTimeNs()` twice 1 ms apart | Absolute difference ≤ interval + 2 ms (AC-AT-18) |
| `stopHaltsRefreshThread` | `start()`; `stop()`; verify background thread terminates within 500 ms | No `InterruptedException`; thread is no longer alive |
| `concurrentReadsAreConsistent` | 4 threads call `currentTimeNs()` 10,000× concurrently | No exception; values are monotonically non-decreasing within each thread |
| `firstCallBeforeStartReturnsAnchoredValue` | `currentTimeNs()` without calling `start()` first | Returns a value based on initial anchor; does not throw |

---

### `FIXTranslatorAuditTest`

**Tests:** `FIXTranslator` (audit-related changes)
**Mocks:** `PreTradeValidator` (configured to pass or fail), `SessionDispatcher`, `OrderContextStore`, `NanosecondClock` (using `ManualNanosecondClock` from `ClockAndTimestampFixture`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `translateNewOrderCapturesReceiptTimestampNs` | Clock set to T1; translate a valid `NewOrderSingle`; capture command from mock transport | `MatchingCommand.receiptTimestampNs()` == T1 (AC-AT-01) |
| `translateNewOrderEncodesClOrdId` | Translate `NewOrderSingle` with `ClOrdID=ORDER-ABC`; inspect encoded command | `MatchingCommand.clOrdId()` == `"ORDER-ABC"` (truncated to 64 chars) |
| `clOrdIdExceeding64CharsTruncated` | `ClOrdID` of 70 chars; inspect command | `clOrdId()` length == 64 |
| `preTradeFailureEnqueuesRejectionWithReceiptTimestampNs` | Clock set to T1; `PreTradeValidator` returns rejection; inspect rejection queue | `MutableAuditRejection.receiptTimestampNs()` == T1, `executionTimestampNs` absent (not a field on rejection), `seqNo` not set on rejection type (AC-AT-06) |
| `preTradeFailureEnqueuesRejectionWithCorrectFields` | Translate rejected order; assert all AT-6 fields on rejection | `orderId`, `sessionId`, `instrumentId`, `side`, `clOrdId`, `accountId`, `rejectText` all populated |
| `preTradeFailureDoesNotEnqueueMatchingCommand` | Translate rejected order; verify mock transport never called | `SessionDispatcher.dispatch()` not invoked |
| `rejectionSeqNoIsMonotonicallyIncreasing` | Two successive rejections | `rejectionSeqNo` of second rejection > first |
| `receiptTimestampNsNotRegeneratedAtTranslationStages` | Clock advanced after capture; inspect command | `receiptTimestampNs` equals T1 (captured before pre-trade check, never regenerated) |

---

### `MutableAuditRejectionTest`

**Tests:** `MutableAuditRejection`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `allFieldsReadableAfterSetting` | Set all fields via setter chain; read via `AuditRejectionNotification` interface | Each accessor returns the set value |
| `fillFieldsAreAlwaysZero` | Read `fillPrice()`, `fillQuantity()`, `leavesQuantity()`, `cumulativeQuantity()` without setting | All return 0 (rejection invariant from AT-6) |
| `resetToDefaultsByCallingSetters` | Set fields; call setters again with different values | New accessor values reflect second call |

---

### `AuditComplianceValidatorTest`

**Tests:** `AuditComplianceValidator`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `mifid2WithNanotimeAnchorAndHighInterval` | `compliance-mode=MIFID2_RTS25`, `source=NANOTIME_ANCHOR`, `interval=2000` ms | Throws `AuditConfigurationException` (AC-AT-20) |
| `mifid2WithNanotimeAnchorAndBoundaryInterval` | `compliance-mode=MIFID2_RTS25`, `source=NANOTIME_ANCHOR`, `interval=1000` ms | Does not throw |
| `mifid2WithJniClockAnyInterval` | `compliance-mode=MIFID2_RTS25`, `source=JNI_CLOCK_REALTIME`, `interval=5000` ms | Does not throw (JNI clock exempt from interval constraint) |
| `catModeWithNanotimeAnchor` | `compliance-mode=CAT`, `source=NANOTIME_ANCHOR`, `interval=2000` ms | Does not throw (CAT does not mandate clock source) |
| `noneComplianceMode` | `compliance-mode=NONE`, any clock source and interval | Does not throw |
| `mifid2WithNanotimeAnchorLogsWarning` | `compliance-mode=MIFID2_RTS25`, `source=NANOTIME_ANCHOR`, valid interval | Validates that a WARN is recorded (via log capture or metrics); process starts |

---

### `AuditOrderEventMapperTest`

**Tests:** `AuditOrderEventMapper`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `mapsNewEventFromMatchingEvent` | `MatchingEventBuilder` with `execType=NEW`, both timestamps, `clOrdId` | `eventType="New"`, both timestamps copied, `shardId` set, `cancelReasonCode=null` or empty |
| `mapsPartialFillEventFromMatchingEvent` | `execType=PARTIAL_FILL`, non-zero `fillPrice`, non-zero `leavesQuantity` | `eventType="PartialFill"`, fill fields populated correctly |
| `mapsFillEventLeavesQuantityZero` | `execType=FILL`, `leavesQuantity=0` | `eventType="Fill"`, `leavesQuantity=0` (AC-AT-03) |
| `mapsCancelledWithCancelReasonCode` | `execType=CANCELLED`, `cancelReasonCode=2` (COD) | `eventType="Cancelled"`, `cancelReasonCode="COD"` (AC-AT-04) |
| `mapsExpiredEvent` | `execType=EXPIRED` | `eventType="Expired"` (AC-AT-05) |
| `mapsReplaceEvent` | `execType=REPLACE` | `eventType="Replace"` (AC-AT-07) |
| `mapsRejectionFromAuditRejectionNotification` | `AuditRejectionBuilder` with all fields set | `shardId=-1`, `executionTimestampNs=0`, `seqNo=0`, `eventType="Rejected"`, `receiptTimestampNs` preserved (AC-AT-06) |
| `mapsKillSwitchCancelReasonCode` | `cancelReasonCode=4` (KILL_SWITCH) | `cancelReasonCode="KILL_SWITCH"` (AC-AT-14) |
| `mapsCodCancelReasonCode` | `cancelReasonCode=2` (COD) | `cancelReasonCode="COD"` (AC-AT-15) |
| `unknownCancelReasonCodeFallsBackToWireValue` | `cancelReasonCode=99` (unknown) | Does not throw; returns numeric string or NONE |

---

### `InstrumentProcessorAuditTest`

**Tests:** `InstrumentProcessor` (audit-related changes)
**Mocks:** `ClobMatchingEngine` (returns pre-scripted `MatchingEvent` lists), `EventLogWriter` (captures emitted events)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `executionTimestampNsCapturedOncePerCommand` | Clock at T1; dispatch single command; advance clock to T2; assert all emitted events | All emitted events have `executionTimestampNs=T1`, not T2 (AC-AT-02) |
| `sweepFillsShareExecutionTimestampNs` | Command produces 3 fill events (multi-level sweep); clock at T1; advance between fills | All 3 events have identical `executionTimestampNs=T1` (AC-AT-09) |
| `receiptTimestampNsCopiedFromCommand` | Command carries `receiptTimestampNs=T_receipt`; emitted events inspected | All emitted events have `receiptTimestampNs=T_receipt` (AC-AT-01) |
| `clOrdIdCopiedFromCommand` | Command carries `clOrdId="ORDER-XYZ"`; emitted events inspected | All emitted events have `clOrdId="ORDER-XYZ"` |
| `cancelCommandSetsCodCancelReasonCode` | `commandType=CANCEL_ALL`; emitted cancelled event | `cancelReasonCode=COD` (AC-AT-15) |
| `killSwitchCommandSetsKillSwitchCancelReasonCode` | `commandType=KILL_SWITCH_SESSION`; cancelled event | `cancelReasonCode=KILL_SWITCH` (AC-AT-14) |
| `clientCancelSetsClientRequestCancelReasonCode` | `commandType=CANCEL`; cancelled event | `cancelReasonCode=CLIENT_REQUEST` |
| `syntheticCommandSetsReceiptTimestampNsFromClock` | Synthetic command (`receiptTimestampNs=0`); inject non-zero clock | `receiptTimestampNs` is set to `clock.currentTimeNs()` at command generation time (AT-1 for synthetic commands) |

---

### `AuditEventConsumerRoundRobinTest`

**Tests:** `AuditEventConsumer` (round-robin logic, batch flush, orphan range skip)
**Mocks:** `AuditRecordWriter` (Mockito capture), JDBC (not exercised in this class)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `roundRobinDrainsAllShards` | 2 shards, 3 events each; single rejection; run one batch cycle | All 7 events captured by mock `AuditRecordWriter` in round-robin order |
| `batchFlushOnSizeThreshold` | `batch-size=4`; inject 4 events; run loop | Flush triggered exactly once; `auditRecordWriter.write()` called 4× |
| `batchFlushOnTimeThreshold` | `batch-size=100`; inject 2 events; advance elapsed time past `flush-interval-ms` | Flush triggered with 2 events despite not reaching size threshold |
| `rejectionLogPolledInRoundRobin` | 1 shard event + 1 rejection; inspect captured events | Both appear in captured event list; rejection has `shardId=-1` |
| `recoveryFenceSkipsOrphanRange` | Inject events E1, RECOVERY_FENCE(safe=5, fence=8), E9, E10 for shard 0 | E1 written; events 5–7 (orphan range) absent; E9 and E10 written (AC-AT-25) |
| `idleWhenAllSourcesEmpty` | No events in any source | Loop idles; no flush attempt; no exception |
| `redeliveredEventDiscardedByIdempotentUpsert` | Same `(shardId, eventSeqNo)` delivered twice; mock writer records calls | `AuditRecordWriter.writeInTransaction()` called twice but DB mock returns `ON CONFLICT DO NOTHING` (validated at JDBC layer) |

---

### `JdbcAuditRecordWriterTest`

**Tests:** `JdbcAuditRecordWriter`
**Mocks:** None (uses `AuditJdbcFixture` with real H2)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `writeInTransactionInsertsRow` | Write one `AuditOrderEvent` in a committed transaction | Row present in H2 with all fields matching (AC-AT-01 schema) |
| `writeInTransactionOnConflictDoesNothing` | Write same `(shard_id, event_seq_no)` twice | Only one row in table; no exception (AC-AT-11) |
| `writeRejectionRowWithShardIdMinusOne` | Write `AuditOrderEvent` with `shardId=-1`, `executionTimestampNs=0`, `seqNo=0` | Row present with correct sentinel values (AC-AT-06) |
| `rollbackLeavesNoRow` | Write inside a transaction; roll back | No row in table |
| `allAT6FieldsPersisted` | Write event with all AT-6 fields populated | H2 row contains `cancel_reason_code`, `bust_correction_ref`, `operator_id`, `cl_ord_id`, `account_id` exactly as written |
| `batchOf100EventsAllPersisted` | Write 100 events in sequence in one transaction | 100 rows in H2 with distinct `(shard_id, event_seq_no)` |

---

### `JdbcAuditEventLogWatermarkTest`

**Tests:** `JdbcAuditEventLogWatermark`
**Mocks:** None (uses `AuditJdbcFixture` with real H2)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `persistInTransactionWritesWatermarkRow` | `persistInTransaction(conn, position=1000)` for `shard_id=0` | `audit_watermarks` row has `position=1000` for `shard_id=0` (AC-AT-24) |
| `persistInTransactionUpdatesExistingRow` | Write watermark 500; then write 1000 for same shard | Single row with `position=1000` |
| `watermarkReadOnStartupReturnsCommittedPosition` | Write watermark 750; construct new `JdbcAuditEventLogWatermark`; read | Returns 750 |
| `newShardWithNoWatermarkRowReturnsZero` | No row for `shard_id=5` | Read returns 0 (treat as new shard) |
| `watermarkRollbackLeavesOldValue` | Write 500; begin new transaction; write 1000; roll back | Read returns 500 (AC-AT-24 invariant) |

---

## Integration Tests

### `AuditFlushBatchTransactionTest`

**Scope:** `market-audit` module; H2 in-process database via `AuditJdbcFixture`; no Spring context; `AuditEventConsumer` constructed directly
**Setup:** `@BeforeAll` applies Flyway migrations to H2. `@BeforeEach` truncates tables and builds `AuditConsumerFixture` with `AuditJdbcFixture.dataSource()`.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `flushBatchCommitsEventsAndWatermarksAtomically` | 3 events from 2 shards + 1 rejection pre-loaded; run loop until flush | 3 rows in `audit_order_events`; watermark rows for `shard_id=0`, `shard_id=1`, `shard_id=-1` all updated in single transaction |
| `flushBatchRollbackRetainsEventsInBuffer` | Inject a JDBC failure on first commit; verify retry | No rows committed on failure; buffer retained; second flush (after recovery) writes all rows |
| `partialBatchFlushedOnTimeThreshold` | 2 events loaded; `batch-size=100`; `flush-interval-ms=10`; wait 20 ms | 2 rows written despite not reaching batch size |
| `idempotentUpsertOnRestart` | Write batch; truncate `audit_watermarks` (simulate consumer restart); replay same events | Only 1 row per `(shard_id, event_seq_no)` in H2; no primary-key constraint violation (AC-AT-11) |

---

### `AuditSessionRejectionIntegrationTest`

**Scope:** `market-app` module; Topology A wiring (in-memory queues, `ManualNanosecondClock`, H2 audit store); Spring context with `@SpringBootTest` or direct constructor wiring
**Setup:** `@BeforeAll` applies Flyway to H2. `@BeforeEach` resets clock to T=0, truncates tables.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `sessionRejectionProducesAuditRowWithSentinelValues` | Submit `NewOrderSingle` that fails pre-trade check (tick-size violation); wait for audit consumer flush | `audit_order_events` row: `shard_id=-1`, `execution_timestamp_ns=0`, `seq_no=0`, `receipt_timestamp_ns=T1`, `event_type="Rejected"` (AC-AT-06) |
| `sessionRejectionClOrdIdPreserved` | Submit rejected order with `ClOrdID=REJ-001`; inspect H2 | `cl_ord_id="REJ-001"` in audit row |
| `multipleRejectionSeqNosAreUnique` | Submit 5 rejected orders; inspect H2 | 5 rows with distinct `event_seq_no` under `shard_id=-1` |
| `sessionRejectionDoesNotProduceMatchingLayerRow` | Rejected order; inspect H2 | No row with `shard_id >= 0` for the rejected orderId |
| `acceptedOrderProducesMatchingLayerRow` | Submit accepted order; wait for audit flush | Row with `shard_id=0`, `event_type="New"`, non-zero `execution_timestamp_ns` |

---

### `AuditNewOrderIntegrationTest`

**Scope:** `market-app` module; Topology A; `ManualNanosecondClock` shared between `FIXTranslator` and `InstrumentProcessor`; H2 audit store
**Setup:** Clock starts at `T=1_000_000_000L`. Each test advances clock as needed between session and matching capture points.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `newLimitOrderProducesNewAuditRecord` | Submit valid `NewOrderSingle`; clock at T1 (receipt) and T2 (execution) | H2 row: `event_type="New"`, `receipt_timestamp_ns=T1`, `execution_timestamp_ns=T2`, `T2 > T1`, correct `order_id`, `instrument_id`, `seq_no` (AC-AT-01, AC-AT-08) |
| `partialFillProducesCorrectFillFields` | Two orders cross; verify partial fill rows for both sides | Both aggressor and resting order rows: `event_type="PartialFill"`, correct `fill_price`, `fill_quantity`, `leaves_quantity`, `cumulative_quantity` (AC-AT-02) |
| `fullFillProducesLeavesQuantityZero` | Orders fully match | `event_type="Fill"`, `leaves_quantity=0` (AC-AT-03) |
| `cancelProducesAuditRowWithReasonCode` | Submit and then cancel resting order | `event_type="Cancelled"`, `cancel_reason_code="CLIENT_REQUEST"` (AC-AT-04) |
| `cancelReplaceProducesReplaceAuditRecord` | Cancel/replace accepted | `event_type="Replace"`, correct updated fields (AC-AT-07) |
| `sweepFillsShareExecutionTimestampNs` | New aggressive order sweeps 2 resting orders; clock advances between fills within matching | All fill events share same `execution_timestamp_ns` value (AC-AT-09) |

---

### `AuditKillSwitchAndCoDIntegrationTest`

**Scope:** `market-app` module; Topology A; H2 audit store
**Setup:** Orders placed; kill switch or disconnect triggered.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `killSwitchCancelsProduceCancelReasonKillSwitch` | Submit resting order; trigger `KILL_SWITCH_SESSION` admin command; wait for audit flush | `audit_order_events` rows for cancelled orders: `cancel_reason_code="KILL_SWITCH"` (AC-AT-14) |
| `cancelOnDisconnectProducesCodCancelReason` | Submit resting order; simulate client disconnect with `cancel-on-disconnect=true`; wait for flush | `cancel_reason_code="COD"` (AC-AT-15) |
| `killSwitchMultipleOrdersAllCancelled` | 3 resting orders; kill switch; wait for flush | 3 Cancelled rows with `cancel_reason_code="KILL_SWITCH"` |
| `codDoesNotAffectOtherSessionOrders` | Two sessions, one disconnects; 3 orders per session | Only disconnected session's orders have `cancel_reason_code="COD"`; other session's orders unaffected |

---

### `AuditRecoveryFenceTest`

**Scope:** `market-audit` module; `AuditConsumerFixture` with in-memory stubs; `AuditJdbcFixture` for write verification
**Setup:** Pre-load shard event streams with synthetic `RECOVERY_FENCE` sentinels.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `orphanRangeEventsSkipped` | Pre-load: E1(seqNo=1), RECOVERY_FENCE(safePos=1, fenceIdx=5), E5(seqNo=5), E6(seqNo=6) | Only E1, E5, E6 written to H2; events at seqNo 2–4 (orphan range) absent (AC-AT-25) |
| `postFenceEventsWrittenNormally` | Same setup; verify E5 and E6 present | Two rows in H2 at expected `event_seq_no` values |
| `noRecoveryFenceMeansNormalProcessing` | No fence sentinel in stream; events E1–E5 | All 5 rows written |

---

### `AuditWatermarkRestartTest`

**Scope:** `market-audit` module; `AuditJdbcFixture`; `AuditConsumerFixture` constructed twice (simulating restart)
**Setup:** First consumer instance writes events and advances watermark. Fixture torn down. Second instance constructed from same H2 state.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `watermarkSurvivesRestart` | First consumer writes 10 events, flushes (watermark=10). Second consumer starts. Pre-load shard with events 1–15. | Second consumer begins at position 11 (from watermark); events 1–10 re-delivered but discarded by idempotent upsert; events 11–15 newly written (AC-AT-24) |
| `noEventsWrittenBeforeWatermarkOnRestart` | Watermark at position 5; re-deliver events 1–5 plus new event 6 | Only event 6 appears as new insert; events 1–5 hit `ON CONFLICT DO NOTHING` |
| `newShardAddedAfterRestartStartsFromZero` | Existing watermark for `shard_id=0`; new `shard_id=1` has no watermark row | `shard_id=1` tailer starts from position 0; `audit_watermarks` row for `shard_id=1` inserted on first flush |
| `watermarkForRejectionLogSurvivesRestart` | Rejection log watermark at position 7; re-deliver rejections 1–7 plus new 8 | Only rejection 8 newly inserted; `shard_id=-1` watermark row updated to 8 |

---

## Performance Tests (JMH)

### `AuditThroughputBenchmark`

**Target:** `AuditEventConsumer.run()` round-robin loop throughput and `JdbcAuditRecordWriter.writeInTransaction()` batch write latency
**Metric:** Throughput (ops/s) for consumer loop; latency histogram (ns) for JDBC batch write
**Baseline:** Consumer loop should sustain > 100,000 events/s on audit consumer thread without blocking; JDBC batch of 100 records should complete in < 10 ms p99 against H2 (off-critical-path; no N-01 constraint applies)

**Benchmark methods:**

```java
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public void auditConsumerRoundRobinThroughput(AuditConsumerState state) {
    // Poll one event from pre-loaded in-memory queue; run mapper; add to batch buffer
    // Do not flush — measures pure consumer loop overhead
}

@Benchmark
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public void jdbcBatchWriteOf100Events(JdbcState state) throws SQLException {
    // Execute flushBatch() with 100 pre-built AuditOrderEvent records against H2
    // Measures: PreparedStatement batch execution + watermark UPDATE + COMMIT
}
```

**Run command:** `java -jar market-audit/target/benchmarks.jar -f 1 -wi 5 -i 10 AuditThroughputBenchmark`

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-AT-01 | `AuditNewOrderIntegrationTest` | `newLimitOrderProducesNewAuditRecord` | Verifies `eventType=New`, both timestamps, `orderId`, `seqNo`, `instrumentId` |
| AC-AT-02 | `AuditNewOrderIntegrationTest` | `partialFillProducesCorrectFillFields` | Both aggressor and resting fill rows |
| AC-AT-03 | `AuditNewOrderIntegrationTest` | `fullFillProducesLeavesQuantityZero` | `leavesQuantity=0` |
| AC-AT-04 | `AuditNewOrderIntegrationTest`, `AuditOrderEventMapperTest` | `cancelProducesAuditRowWithReasonCode`, `mapsCancelledWithCancelReasonCode` | Non-empty `cancelReasonCode` |
| AC-AT-05 | `AuditOrderEventMapperTest` | `mapsExpiredEvent` | `eventType="Expired"` via mapper; integration test for GTD covered by `AuditNewOrderIntegrationTest` extension |
| AC-AT-06 | `AuditSessionRejectionIntegrationTest`, `FIXTranslatorAuditTest`, `AuditOrderEventMapperTest` | `sessionRejectionProducesAuditRowWithSentinelValues`, `preTradeFailureEnqueuesRejectionWithReceiptTimestampNs`, `mapsRejectionFromAuditRejectionNotification` | `executionTimestampNs=0`, `seqNo=0` |
| AC-AT-07 | `AuditNewOrderIntegrationTest`, `AuditOrderEventMapperTest` | `cancelReplaceProducesReplaceAuditRecord`, `mapsReplaceEvent` | `eventType="Replace"` |
| AC-AT-08 | `AuditNewOrderIntegrationTest` | `newLimitOrderProducesNewAuditRecord` | `receiptTimestampNs < executionTimestampNs` asserted; `ManualNanosecondClock` guarantees deterministic ordering |
| AC-AT-09 | `InstrumentProcessorAuditTest`, `AuditNewOrderIntegrationTest` | `sweepFillsShareExecutionTimestampNs`, `sweepFillsShareExecutionTimestampNs` | Single `executionTimestampNs` per command across all fill events |
| AC-AT-10 | `AuditWatermarkRestartTest` | `watermarkSurvivesRestart` | Events during outage replayed; none omitted or duplicated |
| AC-AT-11 | `JdbcAuditRecordWriterTest`, `AuditFlushBatchTransactionTest` | `writeInTransactionOnConflictDoesNothing`, `idempotentUpsertOnRestart` | `ON CONFLICT DO NOTHING` idempotency |
| AC-AT-12 | `AuditOrderEventMapperTest` (stub) | Mapped via `fromMatchingEvent()` for `execType=TRADE_BUST` | Full integration deferred to Feature 022; mapper logic validated via stub |
| AC-AT-13 | `AuditOrderEventMapperTest` (stub) | Mapped via `fromMatchingEvent()` for `execType=TRADE_CORRECT` | Original fill row immutability verified by separate select |
| AC-AT-14 | `AuditKillSwitchAndCoDIntegrationTest`, `InstrumentProcessorAuditTest` | `killSwitchCancelsProduceCancelReasonKillSwitch`, `killSwitchCommandSetsKillSwitchCancelReasonCode` | `cancelReasonCode=KILL_SWITCH` |
| AC-AT-15 | `AuditKillSwitchAndCoDIntegrationTest`, `InstrumentProcessorAuditTest` | `cancelOnDisconnectProducesCodCancelReason`, `cancelCommandSetsCodCancelReasonCode` | `cancelReasonCode=COD` |
| AC-AT-16 | Out of scope for Feature 028 test suite | — | Stop trigger two-record sequence covered in Feature 007 integration tests; audit record presence verified as part of stop trigger feature validation |
| AC-AT-17 | `AuditFlushBatchTransactionTest` | `flushBatchCommitsEventsAndWatermarksAtomically` | Multi-shard `shard_id` distinctness; no collision; validated with 2 shards |
| AC-AT-18 | `NanotimeAnchorClockTest` | `anchorRefreshBoundsDrift` | Drift ≤ interval + 2 ms |
| AC-AT-19 | `AuditComplianceValidatorTest` | `mifid2WithJniClockAnyInterval`, `noneComplianceMode` | Clock source selection logic; JNI path wired by `market-app` config (not unit-testable without native library) |
| AC-AT-20 | `AuditComplianceValidatorTest` | `mifid2WithNanotimeAnchorAndHighInterval` | Process refuses to start (exception thrown) |
| AC-AT-21 | `JdbcAuditRecordWriterTest` | `allAT6FieldsPersisted` + direct H2 query ordered by `event_seq_no` | Index on `(order_id, event_seq_no)` exercised |
| AC-AT-22 | `AuditSessionRejectionIntegrationTest` | `sessionRejectionProducesAuditRowWithSentinelValues` | Session-layer rejections queryable by `receipt_timestamp_ns`; instrument+time index exercised |
| AC-AT-23 | `AuditThroughputBenchmark` | `auditConsumerRoundRobinThroughput` | Confirms consumer does not block matching thread; throughput metric |
| AC-AT-24 | `AuditWatermarkRestartTest`, `JdbcAuditEventLogWatermarkTest` | `watermarkSurvivesRestart`, `persistInTransactionWritesWatermarkRow` | Watermark co-committed with events; resume from committed position |
| AC-AT-25 | `AuditRecoveryFenceTest` | `orphanRangeEventsSkipped` | Orphan-range events absent from H2 after fence processing |
| AC-AT-26 | Out of scope for Feature 028 test suite | — | Iceberg refill synthetic New records validated in Feature 023 integration tests; audit presence verified there |
| AC-AT-27 | Out of scope for primary test suite | — | Retention expiry requires Chronicle Queue log trimming; validated in manual/operational test or future market-app integration test with Chronicle Queue |

---

## Test Configuration

```yaml
# application-audit-test.yml (market-app test profile)
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  audit:
    clock:
      source: NANOTIME_ANCHOR
      anchor-refresh-interval-ms: 100
    compliance-mode: NONE
    store:
      batch-size: 10
      flush-interval-ms: 50
    ha:
      max-consecutive-corrupt-entries: 3
    compliance:
      gap-check-interval-ms: 60000
    persistence:
      audit-log-retention-days: 7
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
```

```properties
# H2 datasource for AuditJdbcFixture (test scope, market-audit and market-app)
spring.datasource.url=jdbc:h2:mem:auditdb;MODE=PostgreSQL;DB_CLOSE_DELAY=-1
spring.datasource.driver-class-name=org.h2.Driver
spring.datasource.username=sa
spring.datasource.password=
spring.flyway.locations=classpath:db/migration
```

---

## Gaps and Risks

| Gap / Risk | Description | Mitigation |
|------------|-------------|------------|
| Chronicle Queue not exercised in unit scope | `market-audit` unit tests use in-memory stubs; Chronicle Queue tailer behavior (including corruption and `RECOVERY_FENCE` sentinel deserialization) is not tested at unit level | Validated in `market-app` end-to-end tests in Topology B/C scope (not part of this document); `AuditRecoveryFenceTest` covers the consumer logic with stubs |
| JNI clock source (`JNI_CLOCK_REALTIME`) untestable without native library | Unit tests cannot exercise the JNI path in standard CI without a native library on the classpath | Compliance validator startup test (`AC-AT-19`) validates that JNI is selected by config; clock accuracy in JNI mode is verified manually or in a dedicated native-enabled test environment |
| AC-AT-10 (consumer restart with real Chronicle Queue) | `AuditWatermarkRestartTest` uses in-memory stubs; the Chronicle Queue position semantics differ from array index semantics | Supplement with an optional CI-gated integration test in `market-app` that uses a temporary Chronicle Queue directory; tag with `@Tag("chronicle")` and skip by default |
| AC-AT-27 (retention expiry gap detection) | Requires Chronicle Queue log segment trimming; cannot be simulated with in-memory stubs | Mark AC-AT-27 as a manual operational test for release validation; document the manual procedure in the runbook |
| Multi-process session-layer rejection path (Topology B/C) | `AuditSessionRejectionIntegrationTest` runs in Topology A (single process); shared Chronicle Queue rejection log in Topology B/C is not tested | End-to-end multi-process test is required before Topology B/C production certification; deferred to `market-app` system test scope |
| `NanotimeAnchorClock` concurrent anchor refresh discontinuity | Monotonicity is not guaranteed across anchor refresh boundary; `receiptTimestampNs < executionTimestampNs` may occasionally fail under extreme clock discontinuity | Unit tests use `ManualNanosecondClock` for determinism; `NanotimeAnchorClockTest` adds a bounded-drift assertion but cannot guarantee strict monotonicity across refresh events; tolerance of 1 ms is documented in AC-AT-08 |
| Trade bust and correction (AC-AT-12, AC-AT-13) | Full integration test requires Feature 022 to be implemented; mapper logic tested with stubs only | Mark as deferred; add `@Disabled("Requires Feature 022")` annotation; activate when Feature 022 tests are added |
| Gap detection job (`AuditGapDetector`) | No unit test for the SQL gap-detection query | Add `AuditGapDetectorTest` against H2 once the SQL query is finalized; low priority since gap detection is a read-only background job with no correctness impact on the audit write path |