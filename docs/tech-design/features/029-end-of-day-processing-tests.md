# Test Design: Feature 029 — End-of-Day Processing

> Source: `docs/system-design/features/029-end-of-day-processing/requirements.md`, `docs/system-design/features/029-end-of-day-processing/design.md`, `docs/tech-design/features/029-end-of-day-processing.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH
>
> **As implemented (T-0599, ADR 062).** There is no watermark: `FileEodWatermarkTest` and `InMemoryEodWatermarkTest` are removed with the classes, and the planned tests below that seed, read or write a watermark (`EodCrashRecoveryIT`, `EodAtomicWriteIT`'s watermark cases, the processor's watermark cases) describe the original design. What is built is tested by the T-0599 rows of "Test Class Inventory, as implemented (T-0523)".
>
> **As implemented (T-0523, ADR 061).** This test design predates the implementation. `EOD_CUT`, the injection pair and `EndOfDayLedgerTest` are gone: end of day is one `CLOSE_DAY` per shard, answered by `DAY_CLOSED`, with no saved date. The tests that cover it are listed under "Tests added by T-0523" below; where the tables name `EOD_CUT` or the injection pair, they describe the design before it.

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| EodEventSource event return type | B: Define `sealed interface EodEvent permits FillEvent, BustEvent, CorrectionEvent, EodCutEvent` in `market-api`; change `next()` to return `EodEvent` | A sealed return type enables exhaustive pattern-matching switch in `EodProcessor` and `ContinuousSettlementJob`, making unhandled event types a compile-time error rather than a runtime NPE/cast failure. Tests benefit from type-safe stubs: a fake `EodEventSource` can return `EodEvent` values without unchecked casts. |
| ContinuousSettlementJob tracking of already-settled fills | A: Settlement file existence check only — if output file already exists, skip and log WARN; re-scan all fills with `settlementDate == today` on each run | Avoids a separate settled-fill state store. Clean restart semantics: a re-run after a crash simply re-scans and skips if the file is already present. Tests can verify idempotency by calling `run()` twice and asserting the file is not overwritten. |
| SequencerInjectionPort blocking mechanism | A: Pre-allocated `InjectionRequest` with a `SynchronousQueue<InjectionResult>` response channel | A `SynchronousQueue` provides a clean blocking handoff with no spurious wakeups and is straightforward to test: a stub sequencer can `put()` a canned `InjectionResult` immediately, keeping unit tests fast and deterministic without thread synchronisation complexity. |
| EodProcessor start-of-business-day positioning | A: Timestamp-based scan — `ChronicleQueueEodEventSource` scans backward from current tail; `AuditStoreEodEventSource` uses JDBC `WHERE execution_date = :businessDate` | Each implementation's positioning logic is independently testable: the in-memory stub for unit tests simply tracks a configured start position; the JDBC implementation can be tested with H2 using a date-bounded query; the Chronicle Queue implementation tested with an embedded queue fixture. |
| EodController trigger-mode dispatch structure | A: Single `EodController` class with a `TriggerMode` field; both trigger methods public on the same class | A single class is straightforward to unit-test: tests can call `runScheduledClose()` or `runAdminCut()` directly on the same instance without needing separate test hierarchies. The `TriggerMode` field can be asserted to confirm correct configuration injection. |

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `SettlementPositionAccumulatorTest` | `com.soliscode.market.eod` | unit | 22 | Core position accumulation logic: fill accumulation, bust reversal, correction, packed key, buildRecords filtering |
| `PositionAccumulatorTest` | `com.soliscode.market.eod` | unit | 8 | Per-position arithmetic: netQty, grossTraded derivation, boundary values, sign correctness |
| `CsvSettlementFormatTest` | `com.soliscode.market.eod` | unit | 10 | CSV column order, header row, zero-row output, numeric precision, ISO-8601 date formatting |
| `EodProcessorTest` | `com.soliscode.market.eod` | unit | 24 | Settlement file existence guard, a date's events from its day-end records (T-0599: no watermark), accumulation loop, atomic write, post-snapshot bust handling, failure cleanup |
| `EodControllerTest` | `com.soliscode.market.eod` | unit | 16 | Trigger mode dispatch, injection pair ordering, recovery on startup, CancelAll(Day) re-injection on crash |
| `ContinuousSettlementJobTest` | `com.soliscode.market.eod` | unit | 18 | T+N settlement date computation, holiday adjustment, deferred fills, busted fill exclusion, idempotency on re-run |
| `BusinessCalendarTest` | `com.soliscode.market.eod` | unit | 12 | `isBusinessDay` weekend/holiday/empty calendar, `nextBusinessDay` boundary advancement, no-calendar pass-through |
| `DayEndIndexTest` | `com.soliscode.market.eod` | unit | 8 | T-0599 (replaces `FileEodWatermarkTest` and `InMemoryEodWatermarkTest`): a date's start and end from the day-end records: a first close, a close of several dates, an RFQ marker's range (a refused cut sent with the next date's), a re-sent marker, a day before the first settled date, the test reset |
| `EodMetricsTest` | `com.soliscode.market.eod` | unit | 6 | Counter slot allocation, fill/bust/correction counter increments, single-writer invariant |
| `EodEventSourceStubTest` | `com.soliscode.market.eod` | unit | 8 | Validates the test stub's `seekTo`, `hasNext`, `next`, `currentPosition` contract used by all unit tests |
| `ModuleDependencyTest` | `com.soliscode.market.eod` | unit | 1 | Compile-time: asserts `market-eod` pom declares no dependency on `market-session`, `market-matching`, `market-sequencer`, or `market-transport` |
| `EodBatchSettlementIT` | `com.soliscode.market.eod` | integration | 14 | End-to-end batch EOD run using `AuditStoreEodEventSource` with H2; both trigger modes; settlement file content and naming |
| `EodCrashRecoveryIT` | `com.soliscode.market.eod` | integration | 8 | Watermark-based resume, settlement file existence guard on restart, CancelAll re-injection idempotency |
| `ContinuousSettlementIT` | `com.soliscode.market.eod` | integration | 6 | T+N maturity, holiday deferral, mixed settlement lag instruments |
| `PostSnapshotBustIT` | `com.soliscode.market.eod` | integration | 6 | Pre-snapshot bust folded into settlement, post-snapshot bust produces correction record with all required fields |
| `EodAtomicWriteIT` | `com.soliscode.market.eod` | integration | 4 | Temp-then-rename atomicity verified via filesystem; partial file never observable at final path |
| `EndOfDaySystemTest` | `com.soliscode.market.systemtest` | system | 1 | AC-EOD-11: drives the live `EodController` bean from a Topology A Spring context (`runAdminCut`), asserts the settlement file appears at the configured output dir and the `.tmp` file is gone after the atomic rename. The remaining `eodCutDayOrdersCancelledGtcSurvive`, `closingPriceStoreUpdated`, `dailyVolumeStoreResetAtResetTime`, and `correctionRecordPostSnapshotBust` scenarios are deferred — see the Phase 6.2 deferral note in `029-end-of-day-processing/requirements.md`. |
| `EodSettlementAccumulatorBenchmark` | `com.soliscode.market.eod` | perf | 3 | JMH throughput benchmark for `SettlementPositionAccumulator` fill accumulation across varying account×instrument cardinality |

---

### Tests added by T-0523 (ADR 061)

| Test class | Module | Category | What it covers |
|------------|--------|----------|----------------|
| `CloseDayTest` | `market-matching` | unit | A close cancels every instrument's Day orders and answers one `DAY_CLOSED` (closed); the same date again, or an earlier one, cancels nothing (already); a shard behind by several dates closes them in one record (`aShardBehindBySeveralDatesClosesThemAllInOneRecord`); a start on a new shard is its starting point and cancels nothing, on a shard that has closed a date an ordinary close; `RESET` forgets the date; a replayed close emits nothing; the day state is in the venue snapshot |
| `VenueSnapshotVersionTest` | `market-matching` | unit | Venue snapshot version 5; a version-4 snapshot is refused, with the message that names the command and event logs |
| `VenueCommandIdsTest` | `market-api` | unit | The id's layout, `[0:1][producer:12][count:51]`, and 0 as none |
| `VenueCommandServiceTest` | `market-cluster` | unit | A venue command is applied once in a shard (a repeat with its id writes nothing; a new id does); a close answers one `DAY_CLOSED`; a venue-wide `STATE_TRANSITION` is echoed as `STATE_ACK`; a close is tapped to a moving instrument's shadow only when the shard closed |
| `VenueCommandClusterTest` | `market-cluster` | integration | Two three-member shards in one process: a close sent twice and again by the next instance cancels once; a close that reached one shard reaches the other at the take-up; a kill switch and a state change sent again change nothing |
| `VenueCommandsTest` | `market-aggregation` | unit | The replica's marks, outstanding commands and shard days from the records: only closed ends a day (volumes, report tails); a command is outstanding until every shard has it; marks per producer; each kind rebuilt; a start stays a start; the checkpoint (format 7) and the read-back state keep them |
| `VenueCommandSenderTest` | `market-app` | unit | Each venue command gets the next id and goes to every shard; a shard whose outbox is full holds up only its own queue; the take-up sends the outstanding commands first (`theTakeUpSendsTheOutstandingCommandsFirst`); off a cluster the command is sent at once |
| `EndOfDayRunTest` | `market-app` | unit | Rewritten: a run closes the date, settles it and prepares the next day; a date every shard has closed changes nothing (`ALREADY_COMPLETED`); a failed settlement is retried by the next trigger and an operator's run; a failing date holds back the next dates' settlement but not their close; a shard that missed dates closes them in one record (`aShardThatMissedDatesClosesThemInOneRecord`); a venue's first close settles its own date alone; a shard that does not answer leaves the run `WAITING`; the RFQ cut goes with the close and the missing cuts go before, and a refused one stops the later ones; start-up after the close, inside trading hours (a starting point; a shard behind is closed as usual), after a start before the first close (nothing settled), after a failed settlement (the owed date first); the timed task; a gateway other than gateway 1 sends nothing; the test reset forgets the shards' dates |
| `SettlementFromTheOutputIT` | `market-app` | integration | T-0599 (#599's first box): two real shards of three members; a three-date script whose shards close in different orders (one closes two dates in one record); each date's file holds every trade between the shard's closes, once; a settlement restarted part-way (new readers, sources and processor) writes the same files |
| `EodCutSettlementTest` | `market-app` | unit | (T-0599: through the real `RecordDayEnds`, one source for each shard; `SettlementCuts` and `FileEodWatermark` are removed) Range tests: one close of three dates gives the first the trades and the others nothing (`oneCloseOfThreeDatesGivesTheFirstTheTradesAndTheOthersNothing`); a start or an already is no cut, and a first close ends its own date alone |
| `ArtioOutboundEventPollerOfflineTest` | `market-session` | unit | No session's sequence numbers are reset by an already or a start; a closed record resets them once for the last date closed |
| `MarketConfigValidatorTest` | `market-app` | unit | `market.eod.state-dir` stops the venue at start-up, naming it |
| `PersistenceRestartSystemTest` | `market-system-tests` | system | An operator's run for a closed date after a restart changes nothing and resets no session |
| `EodResetSystemTest`, `TopologyCEodResetSystemTest` | `market-system-tests` | system | The daily volumes are reset at the shard's close, from its record |

Removed: `EndOfDayLedgerTest` (with `EndOfDayLedger`).

## Fixtures and Builders

### EodEventSourceStub

**Purpose:** In-memory `EodEventSource` implementation used by all unit tests. Pre-loaded with an ordered sequence of `EodEvent` values (`FillEvent`, `BustEvent`, `CorrectionEvent`, `EodCutEvent`). Tracks `seekTo` calls and `currentPosition` exactly.

**Used by:** `EodProcessorTest`, `EodControllerTest`, `ContinuousSettlementJobTest`, `SettlementPositionAccumulatorTest`

**Key methods:**
- `withEvents(EodEvent... events)` — loads an ordered event sequence
- `seekTo(long position)` — advances the internal cursor; subsequent `next()` returns events from that position onward
- `assertSeekCalledWith(long position)` — assertion helper verifying the processor seeked to the expected watermark

### FillEventBuilder

**Purpose:** Fluent builder for `FillEvent` test fixtures. Provides ergonomic defaults for all fields so tests can specify only the fields relevant to the scenario.

**Used by:** `SettlementPositionAccumulatorTest`, `EodProcessorTest`, `ContinuousSettlementJobTest`, `EodBatchSettlementIT`, `PostSnapshotBustIT`, `ContinuousSettlementIT`

**Key methods:**
- `FillEventBuilder withSeqNo(long seqNo)`
- `FillEventBuilder withAccount(int accountId)`
- `FillEventBuilder withInstrument(int instrumentId)`
- `FillEventBuilder asBuy(long qty)` / `asSell(long qty)`
- `FillEventBuilder withExecutionDate(long yyyymmdd)`
- `FillEvent build()`

### BustEventBuilder / CorrectionEventBuilder

**Purpose:** Fluent builders for `BustEvent` and `CorrectionEvent`, mirroring `FillEventBuilder`. Carry the `fillSeqNo` of the fill being busted or corrected.

**Used by:** `SettlementPositionAccumulatorTest`, `EodProcessorTest`, `PostSnapshotBustIT`

### SettlementRecordAssert

**Purpose:** Custom AssertJ assertion class for `SettlementRecord`. Provides fluent assertions for all CSV column fields without manually chaining `isEqualTo` on each field.

**Used by:** `SettlementPositionAccumulatorTest`, `EodProcessorTest`, `EodBatchSettlementIT`, `ContinuousSettlementIT`

**Key methods:**
- `hasLongQty(long expected)` / `hasShortQty(long expected)` / `hasNetQty(long expected)` / `hasGrossTraded(long expected)`
- `hasSettledFillCount(int expected)`
- `hasBusinessDate(LocalDate expected)` / `hasSettlementDate(LocalDate expected)`

### EodOutputDirFixture

**Purpose:** JUnit 5 extension (implementing `BeforeEachCallback` and `AfterEachCallback`) that creates a temporary directory before each test and deletes it after. Provides `Path outputDir()` and `Path correctionOutputDir()` accessors. Verifies the directory is clean at test start.

**Used by:** `EodProcessorTest`, `FileEodWatermarkTest`, `EodBatchSettlementIT`, `PostSnapshotBustIT`, `EodAtomicWriteIT`, `EodCrashRecoveryIT`

### CapturingSequencerInjectionPort

**Purpose:** Mockito-free test double for `SequencerInjectionPort`. Captures the `ByteBuffer` arguments passed to `injectPair()` and returns a pre-configured `InjectionResult`. Records the number of calls and the arguments for assertion.

**Used by:** `EodControllerTest`, `EodBatchSettlementIT`, `EodCrashRecoveryIT`

**Key methods:**
- `withResult(long firstSeqNo, long secondSeqNo)` — pre-configures the returned `InjectionResult`
- `assertCalledOnce()` / `assertCallCount(int expected)`
- `capturedFirstBuffer()` / `capturedSecondBuffer()` — return the `ByteBuffer` arguments for field-level assertions

### H2AuditStoreFixture

**Purpose:** Sets up an H2 in-memory database with the `market_trade_records` schema (as defined by Feature 028 audit trail). Provides helper methods to insert `FillEvent`, `BustEvent`, and `CorrectionEvent` rows. Used by integration tests that exercise `AuditStoreEodEventSource`.

**Used by:** `EodBatchSettlementIT`, `ContinuousSettlementIT`, `PostSnapshotBustIT`, `EodCrashRecoveryIT`

**Key methods:**
- `insertFill(FillEvent event)` / `insertBust(BustEvent event)` / `insertCorrection(CorrectionEvent event)`
- `DataSource dataSource()` — supplies the `DataSource` to `AuditStoreEodEventSource` under test

---

## Unit Tests

### SettlementPositionAccumulatorTest

**Tests:** `SettlementPositionAccumulator`
**Mocks:** None (pure unit test; `EodEventSourceStub` used to provide events but accumulator is called directly)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_accumulateLongQty_when_buyFillArrives` | Single buy fill for one (accountId, instrumentId) pair | `longQty` equals fill quantity; `shortQty` is zero; `settledFillCount` is 1 |
| `should_accumulateShortQty_when_sellFillArrives` | Single sell fill | `shortQty` equals fill quantity; `longQty` is zero |
| `should_trackMultiplePairsIndependently_when_differentAccountsAndInstruments` | Fills for (account=1, instr=1), (account=2, instr=1), (account=1, instr=2) | Each pair accumulates independently; no cross-contamination |
| `should_reverseContribution_when_bustApplied` | Fill followed by bust for same fill seqNo | `longQty` reduced by fill quantity; `settledFillCount` decremented |
| `should_reverseAndReapply_when_correctionApplied` | Fill followed by correction with different price and quantity | Running totals reflect corrected values only; original fill contribution fully reversed |
| `should_omitZeroActivityPairs_when_buildingRecords` | One pair with fills, one pair fully busted | `buildRecords()` returns only the pair with net non-zero activity |
| `should_packKeyCorrectly_when_accountIdOrInstrumentIdAtBoundary` | `accountId = Integer.MAX_VALUE`, `instrumentId = Integer.MAX_VALUE` | Packed key is `(long) accountId << 32 | (instrumentId & 0xFFFFFFFFL)`; no key collision with adjacent values |
| `should_computeNetQtyAsLongMinusShort` | Two buy fills and one sell fill | `netQty = longQty - shortQty` |
| `should_computeGrossTradedAsLongPlusShort` | Two buy fills and one sell fill | `grossTraded = longQty + shortQty` |
| `should_allowBustToProduceNegativeIntermediate_when_bustArrivesBeforeFill` | Bust arrives for a fill that is not yet accumulated (out-of-order edge case) | Accumulator handles negative intermediate correctly; final record reflects net position |
| `should_resetToZero_when_resetCalled` | Fill accumulated, then `reset()` called | `buildRecords()` returns empty list after reset; map is empty |
| `should_incrementFillsProcessedCounter_when_fillAccumulated` | `EodMetrics` counter is incremented per `accumulateFill()` call | Agrona counter slot value equals number of fills accumulated |
| `should_incrementBustsAppliedCounter_when_bustApplied` | `EodMetrics` counter is incremented per `applyBust()` call | Agrona counter slot value equals number of busts applied |
| `should_incrementCorrectionsAppliedCounter_when_correctionApplied` | `EodMetrics` counter is incremented per `applyCorrection()` call | Counter slot equals correction count |
| `should_returnCorrectSymbol_when_buildingRecords` | `buildRecords()` is called with a symbol map | `SettlementRecord.symbol()` matches the symbol for the given `instrumentId` |
| `should_setBusinessDateAndSettlementDate_when_buildingRecords` | `buildRecords(businessDate, settlementDate)` | Both dates are propagated to all returned `SettlementRecord` instances |
| `should_handleMaxLongQuantityWithoutOverflow` | Fill with `fillQuantity = Long.MAX_VALUE / 2` on both buy and sell side | `grossTraded` does not overflow; arithmetic remains correct |
| `should_supportMultipleFilledLotsForSamePair` | 1000 buy fills of quantity 1 for same pair | `longQty = 1000`; `settledFillCount = 1000` |
| `should_applyBustThenCorrectionCorrectly_when_bothArrive` | Fill, then bust, then correction for the same fill seqNo | Only the corrected values remain in the totals |
| `should_omitRowFromBuildRecords_when_longAndShortQtyBothZero` | Equal buy and sell fills, then both busted | Zero net and gross; pair omitted from `buildRecords()` output |
| `should_handleEmptyAccumulatorOnBuildRecords` | No fills accumulated | `buildRecords()` returns empty list; no exception thrown |
| `should_maintainOrderOfBuildRecordsForDeterministicOutput` | Multiple pairs accumulated | `buildRecords()` output is sorted by packed key for deterministic file ordering |

---

### PositionAccumulatorTest

**Tests:** `PositionAccumulator`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_startAtZero_when_constructed` | Fresh `PositionAccumulator` | `longQty`, `shortQty`, `settledFillCount` all zero |
| `should_addToLongQty_when_buyApplied` | `addLong(100)` | `longQty == 100` |
| `should_addToShortQty_when_sellApplied` | `addShort(100)` | `shortQty == 100` |
| `should_computeNetQty_asLongMinusShort` | `addLong(300)`, `addShort(100)` | `netQty() == 200` |
| `should_computeGrossTraded_asLongPlusShort` | `addLong(300)`, `addShort(100)` | `grossTraded() == 400` |
| `should_handleNegativeNetQty_when_shortExceedsLong` | More short than long | `netQty()` is negative |
| `should_decrementSettledFillCount_when_bustApplied` | `settledFillCount = 3`, bust applied | `settledFillCount == 2` |
| `should_allowZeroQuantities` | No operations performed | `netQty() == 0`, `grossTraded() == 0` |

---

### CsvSettlementFormatTest

**Tests:** `CsvSettlementFormat`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnCsvExtension` | `fileExtension()` called | Returns `"csv"` |
| `should_writeHeaderRow_when_recordsEmpty` | Empty record list | Output starts with header row; no data rows |
| `should_writeOneRowPerRecord` | Three `SettlementRecord` instances | Three data rows plus header |
| `should_writeAllRequiredColumns_inCorrectOrder` | Single record with known values | Columns: `businessDate,accountId,instrumentId,symbol,longQty,shortQty,netQty,grossTraded,settledFillCount,settlementDate` |
| `should_formatBusinessDateAsIso8601` | Record with `businessDate = 2026-03-20` | CSV field contains `2026-03-20` |
| `should_formatSettlementDateAsIso8601` | Record with `settlementDate = 2026-03-22` | CSV field contains `2026-03-22` |
| `should_writeNumericFieldsWithoutDecimalPoint` | Quantity fields are `long` | No `.0` suffix; raw integer values |
| `should_handleNegativeNetQty_when_shortExceedsLong` | `netQty = -500` | Negative sign present in output |
| `should_notAllocatePerRow_when_writingManyRecords` | 10 000 records written | No `OutOfMemoryError`; `StringBuilder` reuse; validated by inspecting output size consistency |
| `should_handleSymbolWithComma_byQuoting` | Symbol contains a comma (e.g. `"A,B"`) | Field is quoted or comma is escaped; CSV is parseable by a standard parser |

---

### EodProcessorTest

**Tests:** `EodProcessor`
**Mocks:** `EodEventSource` (replaced by `EodEventSourceStub`), `EodWatermark` (replaced by `InMemoryEodWatermark`), `SettlementFormat` (Mockito), `EodMetrics` (Mockito)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_skipRun_when_settlementFileAlreadyExists` | Settlement file exists at target path before `run()` | WARN logged; `SettlementFormat.write()` not called; settlement file unchanged |
| `should_seekToBeginningOfBusinessDay_when_noWatermark` | Watermark returns -1 | `eventSource.seekTo()` called with start-of-day position |
| `should_seekToWatermarkPosition_when_watermarkPresent` | Watermark returns position 42 | `eventSource.seekTo(42)` called before accumulation loop |
| `should_accumulateFillEvents_until_eodCutEvent` | Three fills then `EodCutEvent` then one more fill | Only three fills accumulated; accumulation stops at cut marker |
| `should_applyBustEvents_during_accumulationPass` | Fill then bust in event log before cut | `accumulator.applyBust()` called; bust reflected in settlement output |
| `should_applyCorrectionEvents_during_accumulationPass` | Fill then correction before cut | `accumulator.applyCorrection()` called; corrected values in output |
| `should_writeSettlementFile_atomically_afterAccumulation` | Normal run completes | Temp file created then renamed to final path; final path is observable |
| `should_writeWatermarkAtomically_with_settlementFile` | Normal run completes | `watermark.writeAtomic()` called with cut position after settlement file is written |
| `should_discardTempFile_when_formatWriteThrows` | `SettlementFormat.write()` throws `IOException` | Temp file is deleted; final path does not exist; `eod.run.failed` logged |
| `should_notModifyExistingSettlementFile_when_runFails` | Prior settlement file exists; write fails | Original file content unchanged |
| `should_writeHeaderOnlyFile_when_noFillsAccumulated` | No fills in event log before cut | `SettlementFormat.write()` called with empty list; settlement file created; `rowCount=0` in log |
| `should_nameSettlementFile_correctly` | Business date `2026-03-20`, shard ID 0 | Final path is `{outputDir}/settlement_2026-03-20_0.csv` |
| `should_writePostSnapshotCorrectionRecord_when_bustAfterFileWritten` | `handlePostSnapshotBust()` called after settlement file exists | Correction record file written to `correctionOutputDir`; original settlement file unchanged |
| `should_includeMandatoryFields_in_correctionRecord` | Post-snapshot bust with known fill identity and operator ID | Correction record contains `requiresManualHandling=true`, fill identity, original values, corrected values, operator identity, correction timestamp |
| `should_nameCorrectionRecordFile_correctly` | Post-snapshot bust with `correctionSeqNo=7` | File path is `settlement_{date}_{shardId}_correction_7.csv` |
| `should_logSettlementFileWritten_afterSuccessfulRun` | Normal run | `eod.settlement.file.written` logged with correct path and row count |
| `should_logRunCompleted_afterSuccessfulRun` | Normal run | `eod.run.completed` logged |
| `should_logRunFailed_when_eventSourceThrows` | `eventSource.next()` throws | `eod.run.failed` logged with error detail; watermark not advanced |
| `should_stopAccumulationAtCutSeqNo_notBeyond` | Stub delivers events past cut seqNo | No events after cut seqNo are accumulated |
| `should_recognizeStaleCutMarker_and_continueWaiting` | `EodCutEvent` carries a different business date | WARN logged; accumulation continues waiting for the correct date's marker |
| `should_notWriteToEventLog_or_commandLog` | Normal run | Only filesystem writes to `outputDir` and `correctionOutputDir`; no calls to injection port or transport |
| `should_emitFillsProcessedCount_to_metrics` | Five fills accumulated | `EodMetrics` fill counter equals 5 |
| `should_emitBustsAppliedCount_to_metrics` | Two busts applied | `EodMetrics` bust counter equals 2 |
| `should_emitCorrectionsAppliedCount_to_metrics` | One correction applied | `EodMetrics` correction counter equals 1 |

---

### EodControllerTest

**Tests:** `EodController`
**Mocks:** `SequencerInjectionPort` (replaced by `CapturingSequencerInjectionPort`), `EodProcessor` (Mockito), `EodEventSource` (replaced by `EodEventSourceStub`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_injectCancelAllThenEodCut_when_scheduledCloseFires` | `runScheduledClose()` called | `injectPair()` called with `CancelAll(Day)` buffer first, `EOD_CUT` buffer second |
| `should_delegateToProcessor_afterSuccessfulInjection_scheduledClose` | `runScheduledClose()` completes injection | `EodProcessor.run(cutSeqNo, businessDate)` called with `cutSeqNo = InjectionResult.secondSeqNo()` |
| `should_injectCancelAllThenEodCut_when_adminCutFires` | `runAdminCut()` called | Same injection pair assertion as scheduled-close path |
| `should_delegateToProcessor_afterSuccessfulInjection_adminCut` | `runAdminCut()` completes injection | `EodProcessor.run(cutSeqNo, businessDate)` called |
| `should_encodeCancelAllDay_withCorrectCommandTypeAndSide` | `runAdminCut()` or `runScheduledClose()` | `CancelAll(Day)` buffer has `commandType=4`, `side=1`, `price=businessDateYYYYMMDD` |
| `should_encodeEodCut_withCorrectCommandType` | Injection pair | `EOD_CUT` buffer has `commandType=9`, `orderId=businessDateYYYYMMDD` |
| `should_logEodRunStarted_at_triggerTime` | Either trigger method | `eod.run.started` log event emitted before injection |
| `should_logEodCutInjected_after_injection` | Either trigger method | `eod.cut.injected` log event emitted after successful `injectPair()` |
| `should_notDelegateToProcessor_when_injectionFails` | `injectPair()` throws `InjectionException` | `EodProcessor.run()` not called; `eod.run.failed` logged |
| `should_skipRecovery_when_settlementFileExists` | `recoverOnStartup()` called; settlement file present | INFO logged; no injection; `EodProcessor.run()` not called |
| `should_replayFromWatermark_when_watermarkPresentAndFileAbsent` | `recoverOnStartup()`: watermark present, settlement file absent | `EodProcessor.run()` called with watermark position as cut seqNo |
| `should_replayFromDayStart_when_neitherWatermarkNorFilePresent` | `recoverOnStartup()`: both absent | `EodProcessor.run()` called; event source seeked to start of business day |
| `should_reinjectCancelAll_when_cancelAllAbsentFromLog` | `recoverOnStartup()`: `EOD_CUT` in log but `CancelAll(Day)` absent | `injectPair()` called with new `CancelAll(Day)` and `EOD_CUT` at new sequence numbers |
| `should_notReinject_when_cancelAllPresentInLog` | `recoverOnStartup()`: both markers present | `injectPair()` not called; processor resumes from existing cut position |
| `should_haveTriggerModeField_matchingConfig` | Controller constructed with `TriggerMode.ADMIN_CUT` | `controller.triggerMode()` returns `ADMIN_CUT` |
| `should_useConfiguredShardId_in_encodedCommands` | Shard ID 3 configured | `EOD_CUT` and `CancelAll(Day)` buffers carry correct shard scope encoding |

---

### ContinuousSettlementJobTest

**Tests:** `ContinuousSettlementJob`
**Mocks:** `EodEventSource` (replaced by `EodEventSourceStub`), `BusinessCalendar` (Mockito or real for calendar tests), `SettlementFormat` (Mockito), `SettlementPositionAccumulator` (real)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_includeFill_when_settlementDateEqualsToday` | Fill with `executionDate=D`, `lagDays=2`, `today=D+2` | Fill included in settlement output |
| `should_deferFill_when_settlementDateInFuture` | Fill with `executionDate=D`, `lagDays=2`, `today=D+1` | Fill not included; no rows in output |
| `should_excludeFill_when_alreadyBusted` | Fill followed by bust; bust applied before settlement date | Fill excluded from rolling settlement file |
| `should_groupByAccountAndInstrument` | Multiple fills for different pairs maturing today | One `SettlementRecord` per `(accountId, instrumentId)` pair |
| `should_adjustSettlementDate_when_fallsOnHoliday` | `executionDate + lagDays` falls on a Saturday | Fill deferred to Monday; appears in settlement file on Monday's run |
| `should_adjustSettlementDate_when_fallsOnConfiguredHoliday` | `executionDate + lagDays` falls on a configured holiday date | Fill deferred to next business day |
| `should_treatAllDaysAsBusinessDays_when_noCalendarConfigured` | Empty holiday set | Saturday T+N date is not adjusted; fill appears on computed date |
| `should_writeSettlementFileAtomically` | Normal run | Temp file renamed to final path; final path observable |
| `should_skipRun_when_settlementFileAlreadyExists` | Output file exists before `run()` | WARN logged; `SettlementFormat.write()` not called; file unchanged |
| `should_writeDifferentDailyFiles_for_differentLagValues` | Instrument A has `lagDays=1`, instrument B has `lagDays=2`; run on day D+2 | Instrument A's fill not included (settled D+1); instrument B's fill included |
| `should_nameRollingSettlementFile_correctly` | `today=2026-03-22`, shard ID 0 | File path is `{outputDir}/settlement_2026-03-22_0.csv` |
| `should_includeAllFillsMaturingToday_across_multipleInstruments` | Three instruments all with `lagDays=2`, run on T+2 | All three instruments' fills present in single settlement file |
| `should_notBlockMatchingThread` | Job runs on dedicated EOD thread | No shared state or synchronization with matching-layer classes |
| `should_logSettlementFileWritten_onSuccess` | Normal run | `eod.settlement.file.written` logged with path and row count |
| `should_logRunCompleted_onSuccess` | Normal run | `eod.run.completed` logged |
| `should_logRunFailed_when_eventSourceThrows` | `EodEventSource.next()` throws | `eod.run.failed` logged |
| `should_handleEmptyBusinessDay_when_noFillsMatureToday` | No fills mature today | Settlement file written with header only; row count 0 |
| `should_rescanAllFillsOnEachRun` | `run()` called twice same day (idempotency) | Second run re-scans fills; skips file write due to existence guard; no duplicate accumulation |

---

### BusinessCalendarTest

**Tests:** `BusinessCalendar`
**Mocks:** None

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnTrue_for_weekday_when_noHolidaysConfigured` | Monday with empty holiday set | `isBusinessDay()` returns `true` |
| `should_returnFalse_for_Saturday` | Saturday | `isBusinessDay()` returns `false` |
| `should_returnFalse_for_Sunday` | Sunday | `isBusinessDay()` returns `false` |
| `should_returnFalse_for_configuredHoliday` | Weekday listed in holiday set | `isBusinessDay()` returns `false` |
| `should_returnTrue_for_weekdayNotInHolidaySet` | Weekday not in holiday set | `isBusinessDay()` returns `true` |
| `should_returnSameDate_when_dateIsAlreadyBusinessDay` | Monday | `nextBusinessDay()` returns Monday |
| `should_advanceToMonday_when_dateIsSaturday` | Saturday | `nextBusinessDay()` returns Monday |
| `should_advanceToMonday_when_dateIsSunday` | Sunday | `nextBusinessDay()` returns Monday |
| `should_advanceToNextBusinessDay_when_dateIsConfiguredHoliday` | Holiday on a Tuesday | `nextBusinessDay()` returns Wednesday |
| `should_advancePastMultipleConsecutiveHolidays` | Thursday through Monday all holidays | `nextBusinessDay(Thursday)` returns Tuesday |
| `should_treatAllDaysAsBusinessDays_when_calendarIsEmpty` | No holidays configured | `isBusinessDay(Saturday)` returns `true`; `nextBusinessDay(Saturday)` returns Saturday |
| `should_beImmutableAfterConstruction` | Calendar constructed; holiday set mutated externally | Calendar behaviour unchanged |

---

### FileEodWatermarkTest

**Tests:** `FileEodWatermark`
**Mocks:** None (uses `EodOutputDirFixture` for real filesystem I/O)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_returnNegativeOne_when_noWatermarkFileExists` | Watermark file absent | `lastCommittedPosition()` returns -1 |
| `should_returnPosition_when_watermarkFileExists` | `writeAtomic()` then `lastCommittedPosition()` | Returns the written position |
| `should_writeAtomicallyViaTempThenRename` | `writeAtomic()` called | Temp file not visible at final path; final watermark file exists after call |
| `should_ignoreTempFile_when_processKilledDuringWrite` | Temp file left behind (simulated by creating a `.tmp` file manually) | `lastCommittedPosition()` returns -1 (only reads committed final file) |
| `should_returnNegativeOne_when_watermarkIsForDifferentDate` | Watermark written for `2026-03-19`; queried for `2026-03-20` | Returns -1 |
| `should_nameWatermarkFile_correctly` | Business date `2026-03-20`, shard ID 2 | File path is `{outputDir}/watermark_2026-03-20_2.txt` |
| `should_overwriteWatermark_when_writtenTwice` | Two `writeAtomic()` calls with different positions | Second call's position is returned |
| `should_handleLargePosition_without_truncation` | Position = `Long.MAX_VALUE` | Value read back equals `Long.MAX_VALUE` |
| `should_returnNegativeOne_when_watermarkFileCorrupted` | Watermark file contains non-numeric content | Returns -1 and logs WARN; no exception propagated |
| `should_notLeakResourcesOnReadError` | Read path throws `IOException` | No open file handles left; subsequent reads succeed |

---

### EodMetricsTest

**Tests:** `EodMetrics`
**Mocks:** Agrona `CountersManager` — real (in-memory buffers)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_allocateThreeCounterSlots_at_construction` | `EodMetrics` constructed | `CountersManager` has three active slots for fills, busts, and corrections |
| `should_incrementFillsCounter_when_incrementFillsCalled` | `incrementFills()` called 5 times | Fill counter value is 5 |
| `should_incrementBustsCounter_when_incrementBustsCalled` | `incrementBusts()` called 3 times | Bust counter value is 3 |
| `should_incrementCorrectionsCounter_when_incrementCorrectionsCalled` | `incrementCorrections()` called once | Corrections counter value is 1 |
| `should_exposeCountersReadableFromReporterThread` | Writer thread increments; reader thread reads | Agrona volatile-safe read returns the written value without explicit synchronization |
| `should_resetCounters_when_resetCalled` | Counters incremented then `reset()` called | All counter slots return 0 after reset |

---

### ModuleDependencyTest

**Tests:** `market-eod` Maven pom.xml
**Mocks:** None (POM inspection or compile-time classpath assertion)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_haveNoCompileScopeDependency_on_forbiddenModules` | Reads `market-eod/pom.xml` | No `compile`-scope dependency on `market-session`, `market-matching`, `market-sequencer`, or `market-transport`; only `market-api` is in compile scope (Agrona is permitted as a direct dependency of `market-eod`) |

---

## Integration Tests

### EodBatchSettlementIT

**Scope:** `EodController`, `EodProcessor`, `AuditStoreEodEventSource`, `SettlementPositionAccumulator`, `CsvSettlementFormat`, `FileEodWatermark`, `BusinessCalendar`
**Setup:** H2 in-memory database populated via `H2AuditStoreFixture`; real `EodOutputDirFixture` for filesystem; `CapturingSequencerInjectionPort` replacing real sequencer

| Method | Scenario | End-to-End Flow |
|--------|----------|-----------------|
| `should_produceCsvSettlementFile_when_scheduledCloseTriggered` | Event log contains fills and `EodCutEvent`; `runScheduledClose()` called | `EodEventSource` reads audit records; accumulator sums positions; `CsvSettlementFormat` writes file; file exists at `settlement_{date}_0.csv` |
| `should_produceCsvSettlementFile_when_adminCutTriggered` | No `CLOSED` event; `runAdminCut()` called | Same settlement pipeline; file produced while instrument notionally in `CONTINUOUS` |
| `should_containCorrectPositions_when_multipleAccountsAndInstruments` | Five fills across three (account, instrument) pairs | Settlement file has three data rows; `longQty`, `shortQty`, `netQty` match sum of fills per pair |
| `should_applyBust_when_bustArrivesBeforeCutPosition` | Bust event in audit store at `seqNo < cutSeqNo` | Busted fill's contribution absent from settlement file |
| `should_omitZeroActivityRows_from_settlementFile` | One pair fully busted | Busted pair row absent from CSV output |
| `should_produceSameOutput_when_positionStoreIsReset` | `PositionStore` administratively reset to zero; EOD run uses audit store only | Settlement output matches raw audit records regardless of `PositionStore` state |
| `should_injectCommandsInCorrectOrder_and_consecutive` | `runAdminCut()` called | `CapturingSequencerInjectionPort` received `CancelAll(Day)` as first buffer; `EOD_CUT` as second; returned `InjectionResult(N, N+1)` |
| `should_writeWatermark_alongside_settlementFile` | Normal run completes | Watermark file `watermark_{date}_0.txt` exists in output directory; contains cut seqNo |
| `should_writeHeaderOnlyFile_when_noFillsInAuditStore` | Audit store has no fill records | Settlement file created with header row only; `rowCount=0` logged |
| `should_not_overwrite_existing_settlement_file` | Settlement file created; second `run()` called | WARN logged; file content unchanged; second write not performed |
| `should_produceCorrectFileName_for_givenDateAndShardId` | Date `2026-03-20`, shard 0 | File named `settlement_2026-03-20_0.csv` |
| `should_logAllExpectedEvents_during_fullRun` | Complete run | Log captures: `eod.run.started`, `eod.cut.injected`, `eod.settlement.file.written`, `eod.run.completed` in order |
| `should_handleMultipleInstrumentsWithDifferentSettlementDates_in_batchMode` | Three instruments; all fills up to cut included regardless of T+N lag | All three instruments present in single settlement file; `settlementDate` column distinguishes them |
| `should_produceSeparateCorrectionRecord_when_postSnapshotBustArrives` | `handlePostSnapshotBust()` called after settlement file written | Correction record exists in `correctionOutputDir`; original file unchanged; `requiresManualHandling=true` |

---

### EodCrashRecoveryIT

**Scope:** `EodController`, `EodProcessor`, `FileEodWatermark`, `AuditStoreEodEventSource`
**Setup:** `EodOutputDirFixture`; `H2AuditStoreFixture`; watermark file pre-seeded on disk to simulate partial run state

| Method | Scenario | End-to-End Flow |
|--------|----------|-----------------|
| `should_completRun_when_restartedAfterCrash_with_watermarkPresent` | Watermark at position 50, settlement file absent, `EOD_CUT` at position 100 | `EodProcessor` seeks to position 50; accumulates events 50–100; writes settlement file; watermark updated to 100 |
| `should_replayFromDayStart_when_restartedAfterCrash_noWatermark` | No watermark file; settlement file absent; `EOD_CUT` at position 100 | `EodProcessor` seeks to start of business day; full replay; settlement file produced |
| `should_skipReplay_when_settlementFileAlreadyExists_on_startup` | Settlement file exists from completed run | `recoverOnStartup()` logs INFO "already complete"; no injection; no processor call |
| `should_reinjectCancelAll_when_onlyEodCutPresentInLog` | `EOD_CUT` at position 101 exists; no `CancelAll(Day)` at position 100 | `CapturingSequencerInjectionPort` receives new `CancelAll(Day)` injection; matching layer no-op confirmed |
| `should_notReinject_when_bothMarkersPresent` | Both `CancelAll(Day)` and `EOD_CUT` in log | `injectPair()` not called; processor resumes from existing cut position |
| `should_notProduceDuplicateEventsBeforeWatermark` | Watermark at position 50; five events before position 50 and five after | Settlement output equals sum of only the five events after position 50 |
| `should_writeSettlementFileAtomically_on_crashRecoveryCompletion` | Crash recovery completes normally | Final settlement file at correct path; temp file absent |
| `should_logRunFailedAndNotAdvanceWatermark_when_resumeReadFails` | Audit store read throws after watermark seek | `eod.run.failed` logged; watermark unchanged; settlement file absent |

---

### ContinuousSettlementIT

**Scope:** `ContinuousSettlementJob`, `AuditStoreEodEventSource`, `BusinessCalendar`, `CsvSettlementFormat`
**Setup:** `H2AuditStoreFixture`; `EodOutputDirFixture`; `BusinessCalendar` constructed with explicit holiday set

| Method | Scenario | End-to-End Flow |
|--------|----------|-----------------|
| `should_includeFillInRollingFile_when_settlementDateIsToday` | Fill on day D with `lagDays=2`; job runs on D+2 | Fill appears in `settlement_{D+2}_0.csv` |
| `should_deferFill_when_settlementDateIsInFuture` | Fill on day D with `lagDays=2`; job runs on D+1 | No data row in settlement file for D+1 |
| `should_deferToNextBusinessDay_when_settlementDateFallsOnHoliday` | T+2 falls on a Saturday | Fill appears on Monday's rolling settlement file |
| `should_produceSeparateFilesForDifferentLagValues` | Instrument A `lagDays=1`, instrument B `lagDays=2`; job runs on D+2 | Instrument A absent (settled D+1); instrument B present; files named correctly |
| `should_skipRunIdempotently_when_fileAlreadyExists` | `run()` called twice same day | Second call logs WARN; file content unchanged |
| `should_excludeBustedFill_from_rollingSettlement` | Fill busted in audit store before job runs | Fill absent from rolling settlement file |

---

### PostSnapshotBustIT

**Scope:** `EodProcessor`, `AuditStoreEodEventSource`, `CsvSettlementFormat`, `FileEodWatermark`
**Setup:** `EodOutputDirFixture`; `H2AuditStoreFixture`

| Method | Scenario | End-to-End Flow |
|--------|----------|-----------------|
| `should_foldBust_into_settlement_when_bustBeforeCutPosition` | Bust at seqNo 50, cut at seqNo 100 | Bust applied during accumulation; busted fill absent from settlement output |
| `should_produceSettlementFile_reflecting_netOfBust` | Buy fill of 200, bust for 100 | `longQty = 200 - 100 = 100`... No wait: bust reverses the original fill entirely. Single fill of 200 busted: `longQty = 0`; pair omitted from output |
| `should_writeCorrectionRecord_when_bustArrivesAfterFileWritten` | Settlement file written; `handlePostSnapshotBust()` called | Correction record file at `settlement_{date}_0_correction_{seqNo}.csv` exists in `correctionOutputDir` |
| `should_includeMandatoryFieldsInCorrectionRecord` | Post-snapshot bust with known operator ID | `requiresManualHandling=true`; fill identity; original longQty/shortQty; corrected values; operator ID; correction timestamp |
| `should_notModifySettlementFile_when_postSnapshotBustHandled` | Settlement file exists; correction record written | Original settlement file content byte-for-byte unchanged |
| `should_logCorrectionRecordWritten_with_warnLevel` | Post-snapshot bust handling | `eod.correction-record.written` WARN log emitted |

---

### EodAtomicWriteIT

**Scope:** `EodProcessor` atomic write path; `FileEodWatermark` atomic write
**Setup:** `EodOutputDirFixture`; filesystem-level temp file interception

| Method | Scenario | End-to-End Flow |
|--------|----------|-----------------|
| `should_neverObservePartialFileAtFinalPath` | Thread observing directory while EOD processor writes | Final path does not exist until `Files.move()` succeeds; at no point is a partial file at the final path |
| `should_cleanUpTempFile_when_writeThrows` | `SettlementFormat.write()` throws mid-write | Temp file deleted; final path absent |
| `should_cleanUpTempFile_when_watermarkWriteThrows` | Watermark temp write fails after settlement file renamed | Temp watermark file not left behind |
| `should_writeWatermarkAndSettlementFile_atomicallyAs_unit` | Both writes succeed | Either both files exist or neither file exists (no partial state) |

---

## Performance Tests (JMH)

### EodSettlementAccumulatorBenchmark

**Target:** `SettlementPositionAccumulator.accumulateFill()` and `applyBust()`
**Metric:** Throughput (ops/sec)
**Baseline:** > 2M `accumulateFill()` calls/sec at 1 000 active (account, instrument) pairs; < 500 ns amortised per call at 10 000 pairs

**Benchmark methods:**
- `accumulateFill_lowCardinality` — 100 distinct (account, instrument) pairs; 1M fills; measures Agrona `Long2ObjectHashMap` hit rate at low cardinality
- `accumulateFill_highCardinality` — 10 000 distinct pairs; 1M fills; measures map growth and lookup cost
- `applyBust_afterFill` — alternating fill/bust pairs; measures reversal overhead

**Setup:** Pre-allocate `FillEvent` and `BustEvent` arrays at benchmark setup; no allocation during measured iterations. Use JMH `@State(Scope.Thread)` to isolate accumulator state per thread.

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-EOD-01 | `EodBatchSettlementIT` | `should_produceCsvSettlementFile_when_scheduledCloseTriggered` | Settlement file produced before next day's `PRE_OPEN` verified by test asserting file exists after `run()` completes |
| AC-EOD-02 | `EodControllerTest`, `EodBatchSettlementIT` | `should_injectCancelAllThenEodCut_when_adminCutFires`, `should_produceCsvSettlementFile_when_adminCutTriggered` | Trading-continues aspect covered by `EodControllerTest` asserting no `CLOSED` event is awaited |
| AC-EOD-03 | `EodControllerTest`, `EodBatchSettlementIT` | `should_encodeCancelAllDay_withCorrectCommandTypeAndSide`, `should_injectCommandsInCorrectOrder_and_consecutive` | `InjectionResult.firstSeqNo < secondSeqNo` asserted |
| AC-EOD-04 | Matching-layer test scope (Feature 016 / matching module tests) | — | `CancelAll(Day)` processing in `InstrumentProcessor` is a matching-layer responsibility; covered by existing or future matching-module tests |
| AC-EOD-05 | Matching-layer test scope | — | GTD expiry evaluation against cut date is matching-layer logic |
| AC-EOD-06 | `SettlementPositionAccumulatorTest`, `EodBatchSettlementIT` | `should_omitZeroActivityPairs_when_buildingRecords`, `should_omitZeroActivityRows_from_settlementFile` | Zero-activity rows omitted; non-zero rows present |
| AC-EOD-07 | `EodBatchSettlementIT` | `should_containCorrectPositions_when_multipleAccountsAndInstruments`, `should_produceSameOutput_when_positionStoreIsReset` | Positions match raw event log sums; independent of `PositionStore` |
| AC-EOD-08 | `EodProcessorTest`, `PostSnapshotBustIT` | `should_applyBustEvents_during_accumulationPass`, `should_foldBust_into_settlement_when_bustBeforeCutPosition` | Bust before cut reduces output quantity |
| AC-EOD-09 | `PostSnapshotBustIT` | `should_writeCorrectionRecord_when_bustArrivesAfterFileWritten`, `should_notModifySettlementFile_when_postSnapshotBustHandled` | Original file unchanged; correction record produced |
| AC-EOD-10 | `EodProcessorTest`, `PostSnapshotBustIT` | `should_includeMandatoryFields_in_correctionRecord` | All required fields present in correction record |
| AC-EOD-11 | `EodAtomicWriteIT`, `EodProcessorTest` | `should_neverObservePartialFileAtFinalPath`, `should_writeSettlementFile_atomically_afterAccumulation` | Temp-then-rename atomicity verified at filesystem level |
| AC-EOD-12 | `CsvSettlementFormatTest`, `EodBatchSettlementIT` | `should_writeAllRequiredColumns_inCorrectOrder`, `should_produceCsvSettlementFile_when_scheduledCloseTriggered` | All 10 required columns present |
| AC-EOD-13 | Gap — see Gaps section | — | Custom format registered via `@ConditionalOnMissingBean`; requires Spring context; defer to `market-app` integration tests |
| AC-EOD-14 | Deferred to `EodResetSchedulerTest` in `market-app` test scope | — | `EodResetScheduler` is a `market-app` `@Scheduled` component; requires Spring context to verify cron fires at configured time |
| AC-EOD-15 | `EodCrashRecoveryIT` | `should_completRun_when_restartedAfterCrash_with_watermarkPresent`, `should_notProduceDuplicateEventsBeforeWatermark` | Watermark-based resume; no re-processing before watermark position |
| AC-EOD-16 | `EodControllerTest`, `EodBatchSettlementIT` | `should_delegateToProcessor_afterSuccessfulInjection_adminCut`, `should_produceCsvSettlementFile_when_adminCutTriggered` | Admin-cut path does not require `CLOSED` event |
| AC-EOD-17 | `ContinuousSettlementIT` | `should_includeFillInRollingFile_when_settlementDateIsToday` | Fill appears exactly on T+2, not on execution day |
| AC-EOD-18 | `ContinuousSettlementIT`, `BusinessCalendarTest` | `should_deferToNextBusinessDay_when_settlementDateFallsOnHoliday`, `should_advanceToMonday_when_dateIsSaturday` | Holiday deferral to next business day |
| AC-EOD-19 | `ContinuousSettlementIT` | `should_produceSeparateFilesForDifferentLagValues` | Different lag values produce fills in different daily settlement files |
| AC-EOD-20 | `EodBatchSettlementIT` | `should_produceSameOutput_when_positionStoreIsReset` | Settlement computed from event log; prior `PositionStore` reset does not affect output |
| AC-EOD-21 | `ModuleDependencyTest` | `should_haveNoCompileScopeDependency_on_forbiddenModules` | POM inspection verifies module boundary |
| AC-EOD-22 | Design constraint (no shared state) | — | `EodProcessorTest` and `EodControllerTest` verify no matching-layer types are referenced; concurrency isolation verified by code review |
| AC-EOD-23 | `EodProcessorTest`, `EodBatchSettlementIT` | `should_logSettlementFileWritten_afterSuccessfulRun`, `should_logAllExpectedEvents_during_fullRun` | Log event emitted with correct path and row count |
| AC-EOD-24 | `EodProcessorTest` | `should_logRunFailed_when_eventSourceThrows`, `should_notModifyExistingSettlementFile_when_runFails` | `eod.run.failed` logged; prior file unmodified |
| AC-EOD-25 | `EodCrashRecoveryIT` | `should_reinjectCancelAll_when_onlyEodCutPresentInLog`, `should_notReinject_when_bothMarkersPresent` | Re-injection is a no-op for matching layer; double cancellation does not occur |

---

## Test Configuration

```yaml
# src/test/resources/application-eod-test.yml
market:
  eod:
    trigger-mode: ADMIN_CUT
    admin-cut-time: "16:00"
    settlement-mode: EOD_BATCH
    settlement-format: CSV
    output-dir: "${eod.test.output-dir}"      # injected by EodOutputDirFixture
    correction-output-dir: "${eod.test.output-dir}"
    continuous-settlement-time: "00:00"
    business-calendar: []                      # empty = all days are business days
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      eod:
        settlement-mode: EOD_BATCH
        settlement-lag-days: 2
    - id: 2
      symbol: MSFT
      tick: "0.0001"
      eod:
        settlement-mode: CONTINUOUS
        settlement-lag-days: 2
```

```yaml
# Integration test H2 datasource (src/test/resources/application-h2.yml)
spring:
  datasource:
    url: jdbc:h2:mem:eod-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL
    driver-class-name: org.h2.Driver
    username: sa
    password:
  sql:
    init:
      mode: always
      schema-locations: classpath:schema-h2-audit.sql   # creates market_trade_records table
```

```java
// JUnit 5 tags for selective test execution
@Tag("unit")        // fast, no I/O, no Spring context
@Tag("integration") // may use filesystem or H2; no external containers required
@Tag("perf")        // JMH benchmarks; run via shaded JAR
```

---

## Gaps and Risks

| Gap | AC | Mitigation |
|-----|----|-----------|
| **AC-EOD-04 and AC-EOD-05: CancelAll(Day) matching-layer application** | AC-EOD-04, AC-EOD-05 | These are matching-layer concerns (`InstrumentProcessor` handling of `commandType=4, side=1`). They must be covered by the `market-matching` test suite. The `EodControllerTest` verifies that the correct buffer encoding is emitted; the matching-layer test verifies the buffer is applied correctly. Document this as a cross-module coverage dependency. |
| **AC-EOD-13: Custom settlement format via Spring `@ConditionalOnMissingBean`** | AC-EOD-13 | The pluggability is a Spring wiring concern in `market-app`. A `market-app` integration test (Spring context test) should register a custom `SettlementFormat` bean and assert that `EodProcessor` uses it. This is deferred to the `market-app` test scope where Spring context is available. |
| **AC-EOD-14: DailyVolumeStore reset at configured wall-clock time** | AC-EOD-14 | `EodResetScheduler` is a `market-app` `@Scheduled` component. Verifying the cron fires at the configured wall-clock time requires either a Spring `@Scheduled` integration test with a fast-forwarded clock (non-trivial) or a unit test that extracts the cron expression from the configuration and asserts it is correct, plus a separate test that calls `resetDailyVolumes()` directly and asserts `DailyVolumeStore.reset()` is invoked. The latter is recommended; full timing verification is impractical in unit scope. |
| **AC-EOD-22: Matching throughput unaffected during EOD** | AC-EOD-22 | A true throughput measurement requires an end-to-end load test against a running process (Topology B/C). This cannot be automated as a unit or integration test. Mitigation: document the design guarantee (independent Chronicle Queue tailer; no shared mutable state) and verify it by code review. A JMH benchmark measuring matching throughput in isolation (existing `market-matching` benchmarks) serves as the baseline; a dedicated EOD concurrent load test is a manual QA gate. |
| **Chronicle Queue EodEventSource (Topology B/C event log path)** | AC-EOD-07, AC-EOD-15 | `ChronicleQueueEodEventSource` requires an embedded Chronicle Queue for testing. Integration tests in this document use `AuditStoreEodEventSource` with H2 to avoid the Chronicle Queue dependency. A separate `ChronicleQueueEodEventSourceIT` should be added in the `market-eod` module with an embedded Chronicle Queue fixture; this is noted as a future test class not designed in this document because the Chronicle Queue embedding pattern is not yet standardised across the test suite. |
| **Multi-shard settlement (more than one shard per process)** | AC-EOD-19 | The integration tests use a single shard (shard ID 0). Multi-shard scenarios (separate `SettlementPositionAccumulator` and `EodProcessor` per shard) are not covered here. Manual QA verification with a two-shard configuration is the recommended mitigation. |