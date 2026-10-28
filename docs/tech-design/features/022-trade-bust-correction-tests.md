# Test Design: Feature 022 — Trade Bust / Correction

> Sources:
> - `docs/system-design/features/022-trade-bust-correction/requirements.md`
> - `docs/system-design/features/022-trade-bust-correction/design.md`
> - `docs/tech-design/features/022-trade-bust-correction.md`
> - `docs/tech-design/reference/java-conventions.md`
> - `docs/tech-design/reference/build-and-test.md`
> - `docs/tech-design/reference/framework-patterns.md`
> - `docs/system-design/system/constitution.md`
>
> Test framework: JUnit 5 + AssertJ + Mockito
>
> Modules under test: `market-matching`, `market-session`, `market-admin`, `market-api`

---

## 1. Decisions

The following choices were pre-decided before this document was authored. They are recorded here for traceability.

| # | Decision | Choice | Rationale |
|---|----------|--------|-----------|
| 1 | **`FillRecordStore` in unit tests** | Use Mockito mock for `FillRecordStore` in `BustCorrectionCommandHandler` and `BustCorrectionValidator` unit tests; reserve `InMemoryFillRecordStore` for its own dedicated `InMemoryFillRecordStoreTest` class. | Consistent with `ExecutionReportBuilderTest` pattern of mocking injected side-effect collaborators. A mock makes interaction verification (e.g., `markBusted()` called exactly once) straightforward without coupling test setup to the concrete store implementation. |
| 2 | **`AdminCommandProcessor` bust/correction test scope** | Create dedicated `AdminCommandProcessorBustCorrectionTest` with real `OrderManager` and `OrderBook` instances, without a full `InstrumentProcessor` wrapper; mirrors `AuctionManagerTest` pattern of separating substantial logic. Covers all 7 Rule TB-4/TB-5 order-state transition scenarios with focused test method names. | Real `OrderManager` and `OrderBook` objects provide behavioral fidelity for the order-state mutation and book re-entry paths. Avoiding the full `InstrumentProcessor` wrapper keeps test setup minimal and failures easy to diagnose. |
| 3 | **Integration test scope** | Single `TradeBustCorrectionIntegrationTest` in `market-session` wiring the full Topology A in-process stack: real `InstrumentProcessor`, real `BustCorrectionCommandHandler`, `InMemoryFillRecordStore`, mock `PositionStore`/`DailyVolumeStore`. Verifies AC-TB-01 through AC-TB-22 end-to-end from REST call to `ExecReport` production. Matches `DropCopyIntegrationTest` pattern. | A single integration test class with granular `@Test` methods is simpler to maintain than multiple integration test classes each bringing up a partial stack. Mocking `PositionStore`/`DailyVolumeStore` removes the Feature 018 dependency from this test class while still verifying the adjustment call sites. |
| 4 | **`JdbcFillRecordStore` test approach** | Single `JdbcFillRecordStoreTest` with H2 covering both functional correctness and concurrent `record()`/`find()` access (two `Thread` instances). Consistent with `JdbcReferencePriceStoreTest` pattern; one class per production class. | H2 exercises the actual JDBC INSERT/SELECT/UPDATE paths in a self-contained way with no external database required in CI. A single class that covers both functional and concurrent scenarios minimizes duplication of `DataSource` setup boilerplate. |
| 5 | **GTD-expiry-after-bust testing** | Set `expiryEpochMs` to a past timestamp (`System.currentTimeMillis() - 1`) for the expired case and a far-future timestamp (`System.currentTimeMillis() + 60_000_000L`) for the non-expired case. No `Clock` injection. Consistent with `GtdExpiryMonitorTest` approach. | The session layer uses `System.currentTimeMillis()` directly (§6.4). A past timestamp is always expired without needing to control time; a far-future timestamp is always valid. This is deterministic, requires no mock clock, and mirrors the existing GTD test pattern. |

---

## 2. Test Class Inventory

### 2.1 Unit Tests

| Class | Module | Package | Purpose |
|-------|--------|---------|---------|
| `InMemoryFillRecordStoreTest` | `market-session` | `com.soliscode.market.session` | `ConcurrentHashMap` contract: `record()`, `find()`, `markBusted()`, `markCorrected()`, idempotency, concurrent access |
| `JdbcFillRecordStoreTest` | `market-session` | `com.soliscode.market.session` | H2-backed: `record()`, `find()`, `markBusted()`, `markCorrected()`, `find()` returns null for missing, concurrent `record()`/`find()` |
| `FillEntryPoolTest` | `market-matching` | `com.soliscode.market.matching` | Pool claim/release lifecycle, exhaustion behavior, released entries are reusable |
| `AdminCommandProcessorBustCorrectionTest` | `market-matching` | `com.soliscode.market.matching` | All 7 TB-4/TB-5 order-state transition scenarios using real `OrderManager` + `OrderBook` |
| `BustCorrectionValidatorTest` | `market-admin` | `com.soliscode.market.admin` | Mockito `FillRecordStore`; all eligibility rules TB-9 through TB-13: feature-flag disabled, NOT_FOUND, already busted, zero qty, zero price, qty exceeds order qty, tick-size violation |
| `BustCorrectionCommandHandlerTest` | `market-session` | `com.soliscode.market.session` | Mockito `FillRecordStore`; `execType=7` and `8` dispatch; GTD expiry with past/future timestamps; `PositionStore`/`DailyVolumeStore` adjustment call arguments; `markBusted()`/`markCorrected()` called exactly once per bust/correction pair |
| `ExecutionReportBuilderBustCorrectionTest` | `market-session` | `com.soliscode.market.session` | New `execType=7/8` dispatch branches; `fillRecordStore.record()` called on `PARTIAL_FILL` and `FILL` events; `ExecRefID` set from fill record; new unique `ExecID` assigned |
| `TradeCaptureReportBuilderBustCorrectionTest` | `market-session` | `com.soliscode.market.session` | `buildBustCorrection()` sets `TradeReportTransType=1` (bust) and `=2` (correction), `OrigTradeReportID`, new `TradeReportID`, `LastPx`, `LastQty`, `TransactTime` |

### 2.2 Integration Tests

| Class | Module | Package | Purpose |
|-------|--------|---------|---------|
| `TradeBustCorrectionIntegrationTest` | `market-session` | `com.soliscode.market.session` | Full Topology A in-process stack; verifies AC-TB-01 through AC-TB-22 end-to-end: bust, correction, double-bust rejection, GTD expiry post-bust, drop copy output, position adjustment |
| `JdbcFillRecordStoreWarmStartTest` | `market-session` | `com.soliscode.market.session` | H2-backed restart-scenario: write fill records, re-construct `JdbcFillRecordStore` from same `DataSource`, verify `find()` returns all previously recorded fills with correct field values |

---

## 3. Test Infrastructure

### 3.1 `ContentionCoordinator` (reuse from Feature 018)

`ContentionCoordinator` is defined in `com.soliscode.market.session.testinfra` (introduced by Feature 018 test design). It encapsulates the `CyclicBarrier` + `CountDownLatch` pattern for multi-thread contention tests. Both `InMemoryFillRecordStoreTest` concurrent access test and `JdbcFillRecordStoreTest` concurrent access test reuse this class directly. No copy or subclass is required.

### 3.2 `BustCorrectionEventFixture`

**Package:** `com.soliscode.market.session.testinfra`

Static factory methods for `MatchingEvent` stubs representing bust and correction events from the matching layer, mirroring `FillEventFixture` from Feature 017.

```java
class BustCorrectionEventFixture {
    /** Returns a BustCancel event (execType=7) for the given order. */
    static MatchingEvent bustCancel(long orderId, long fillId, long fillPrice,
                                    long fillQty, long cumQty, long leavesQty) { ... }

    /** Returns a BustCorrect event (execType=8) for the given order. */
    static MatchingEvent bustCorrect(long orderId, long fillId,
                                     long correctedPrice, long correctedQty,
                                     long cumQty, long leavesQty) { ... }
}
```

`fillId` is transported in the `eventSeqNo` field (§3.3 of the tech design); the fixture sets `eventSeqNo = fillId` accordingly.

### 3.3 `FillRecordFixture`

**Package:** `com.soliscode.market.session.testinfra`

Static factory for `FillRecord` instances used in mock stubs and assertions.

```java
class FillRecordFixture {
    static FillRecord active(long fillId, String execId, long fillPrice, long fillQty,
                              long buyOrderId, long sellOrderId,
                              long buyOrderQty, long sellOrderQty) { ... }

    static FillRecord busted(long fillId, String execId, long fillPrice, long fillQty,
                              long buyOrderId, long sellOrderId,
                              long buyOrderQty, long sellOrderQty) { ... }
}
```

### 3.4 `ExecutionReportAssert`

Custom AssertJ assertion for QFJ `ExecutionReport` bust/correction fields:

```java
class ExecutionReportAssert extends AbstractAssert<ExecutionReportAssert, quickfix.Message> {
    ExecutionReportAssert hasExecType(char expected) { ... }       // tag 150
    ExecutionReportAssert hasExecRefId(String expected) { ... }   // tag 19
    ExecutionReportAssert hasOrdStatus(char expected) { ... }      // tag 39
    ExecutionReportAssert hasCumQty(long expected) { ... }         // tag 14
    ExecutionReportAssert hasLeavesQty(long expected) { ... }      // tag 151
    ExecutionReportAssert hasLastPx(double expected, double delta) { ... }  // tag 31
    ExecutionReportAssert hasLastQty(long expected) { ... }        // tag 32
    ExecutionReportAssert hasAvgPx(double expected, double delta) { ... }   // tag 6
    ExecutionReportAssert hasExecId(String expected) { ... }       // tag 17
    ExecutionReportAssert hasExecIdNotEqualTo(String other) { ... }
}
```

### 3.5 H2 Schema for `market_fills`

Applied in `@BeforeEach` (or via `@Sql`) for `JdbcFillRecordStoreTest` and `JdbcFillRecordStoreWarmStartTest`:

```sql
CREATE TABLE IF NOT EXISTS market_fills (
    fill_id             BIGINT       NOT NULL PRIMARY KEY,
    exec_id             VARCHAR(64)  NOT NULL,
    fill_price          BIGINT       NOT NULL,
    fill_qty            BIGINT       NOT NULL,
    buy_order_id        BIGINT       NOT NULL,
    sell_order_id       BIGINT       NOT NULL,
    buy_order_qty       BIGINT       NOT NULL,
    sell_order_qty      BIGINT       NOT NULL,
    timestamp_nanos     BIGINT       NOT NULL,
    busted              BOOLEAN      NOT NULL DEFAULT FALSE,
    replacement_fill_id BIGINT
);
```

H2 compatibility note: H2 supports all DDL constructs used here without modification. Tests use `jdbc:h2:mem:fills_test;DB_CLOSE_DELAY=-1` to keep the in-memory database alive for the duration of the test class.

---

## 4. Unit Test Specifications

### 4.1 `InMemoryFillRecordStoreTest`

**Module:** `market-session`
**Class under test:** `InMemoryFillRecordStore`

| Method | Scenario | Assert |
|--------|----------|--------|
| `record_storesRecord` | Call `record()` with valid fields; call `find()` with same `fillId` | Returns `FillRecord` with all fields matching input; `busted=false`; `replacementFillId=0` |
| `find_returnsNullForUnknownFillId` | Call `find()` with a `fillId` that was never recorded | Returns `null` |
| `record_idempotency_secondRecordReplaces` | Call `record()` twice with same `fillId` but different `execId` | Second `find()` returns the second `execId` (last-write wins via `put`) |
| `markBusted_setsBustedFlag` | `record()` then `markBusted(fillId)` | Subsequent `find()` returns record with `busted=true` |
| `markBusted_noOpForUnknownFillId` | `markBusted()` on non-existent `fillId` | No exception; `find()` still returns `null` |
| `markCorrected_setsReplacementFillId` | `record()` then `markCorrected(fillId, replacementId)` | Subsequent `find()` returns record with `replacementFillId == replacementId` |
| `markCorrected_doesNotSetBustedFlag` | `markCorrected()` | `find().busted() == false` |
| `concurrent_recordAndFind_noDataRace` | Two threads: writer calls `record()` 1,000 times; reader calls `find()` concurrently | Using `ContentionCoordinator`; no exception; all records written by writer are findable after `run()` completes |
| `concurrent_markBusted_atomicUpdate` | One thread writes, another calls `markBusted()` on the same `fillId` concurrently | Using `ContentionCoordinator`; no exception; final `find()` shows a consistent record (not partially updated) |

### 4.2 `JdbcFillRecordStoreTest`

**Module:** `market-session`
**Class under test:** `JdbcFillRecordStore`
**Setup:** H2 in-memory DataSource; schema created in `@BeforeEach`; table truncated between tests.

| Method | Scenario | Assert |
|--------|----------|--------|
| `record_insertsRowIntoDatabase` | Call `record()` with valid fields | `find(fillId)` returns non-null record with all fields matching input |
| `find_returnsNullForMissingFillId` | Query `fillId` that was never inserted | Returns `null` |
| `markBusted_updatesBustedColumn` | Insert via `record()`, call `markBusted(fillId)` | `find().busted() == true` |
| `markBusted_noOpIfAlreadyBusted` | `markBusted()` called twice | No exception; record remains `busted=true`; no duplicate update errors |
| `markCorrected_updatesReplacementFillIdColumn` | Insert, call `markCorrected(fillId, replacementId)` | `find().replacementFillId() == replacementId` |
| `markCorrected_doesNotSetBustedFlag` | `markCorrected()` | `find().busted() == false` |
| `record_duplicateFillId_throwsSqlException` | Insert same `fillId` twice | Second `record()` throws (H2 PRIMARY KEY violation); store handles or propagates predictably |
| `concurrent_recordAndFind_twoThreads` | Thread A: `record()` 500 fills; Thread B: `find()` each fill after A records it | Using `ContentionCoordinator`; all finds after the barrier return non-null values for fills that Thread A has committed; no `NullPointerException` |

### 4.3 `FillEntryPoolTest`

**Module:** `market-matching`
**Class under test:** `FillEntryPool`

| Method | Scenario | Assert |
|--------|----------|--------|
| `claim_returnsNonNullEntry` | Pool capacity ≥ 1; call `claim()` | Returns a non-null `FillEntry` with all fields zeroed |
| `release_returnedEntryIsReclaimable` | `claim()`, populate fields, `release(entry)`, `claim()` again | Second claim returns the same (or a freshly-reset equivalent) entry; fields are zeroed after `reset()` |
| `claim_afterExhaustion_returnsNull` | Capacity = 2; claim 2 entries; claim third | Returns `null` |
| `release_afterExhaustion_resumesClaims` | Exhaust pool, release one entry, claim again | Returns non-null |
| `release_resetsFields` | Populate all fields, `release()`, `claim()` | `fillId`, `buyOrderId`, `sellOrderId`, `fillPrice`, `fillQty` all zero; `busted=false` |
| `claim_singleThread_allEntriesDistinct` | Claim N entries; store in list | All entries are distinct object references |

### 4.4 `AdminCommandProcessorBustCorrectionTest`

**Module:** `market-matching`
**Class under test:** `AdminCommandProcessor`
**Setup:** Real `OrderManager`, real `OrderBook` (ask + bid `SortedLongKeyMap`), real `FillEntryPool` and `fillIndex`. One instrument, two orders (buy and sell), pre-filled state injected directly. No `InstrumentProcessor` wrapper.

The 7 order-state transition scenarios from Rules TB-4 and TB-5 are:

| Method | Scenario | Pre-condition | Assert |
|--------|----------|--------------|--------|
| `bust_filledOrder_returnsToNew` | Rule TB-4 item 1: only fill on a `Filled` order | `OrderState.status=FILLED`, `cumQty=100`, `leavesQty=0`; fill entry for both sides in `fillIndex` | After `handleBust()`: `cumQty=0`, `leavesQty=100`, `OrdStatus=NEW`; order re-inserted into `OrderBook` at original price; two `MatchingEvent(execType=7)` emitted |
| `bust_partiallyFilledOrder_adjustsQty` | Rule TB-4 item 2: partial fill busted; order remains partially filled | `cumQty=50`, `leavesQty=50`, `OrdStatus=PARTIALLY_FILLED`; `fillQty=50` in fill entry | After bust: `cumQty=0`, `leavesQty=100`; `OrdStatus=NEW` (returns to working); order re-inserted; two events emitted |
| `bust_anotherPartialFill_orderRemainsPartial` | Rule TB-4 item 2: bust one of two fills; order remains partially filled | Two fills recorded; bust the first (qty=30); `cumQty=80`, `leavesQty=20` | After bust: `cumQty=50`, `leavesQty=50`; `OrdStatus=PARTIALLY_FILLED`; order re-inserted |
| `bust_cancelledOrder_cumsOnlyNoReentry` | Rule TB-4 item 3: fill on cancelled order | `OrderState.status=CANCELLED`, `cumQty=100`, `leavesQty=0`; `fillQty=100` | After bust: `cumQty=0`; `leavesQty` unchanged (0); `OrdStatus=CANCELLED`; order NOT re-inserted into book |
| `bust_lateFailed_fillNotInIndex_emitsNoEvent` | D-6 late-failure: `fillEntry == null` (fill not in index) | `fillIndex` empty | No `MatchingEvent` emitted; WARN logged; counter `market.admin.bust-correction.late-failure` incremented |
| `correct_filledOrder_appliesNewQtyAndPrice` | Rule TB-5: correction modifies qty and price | `OrderState.status=FILLED`, `cumQty=100`, `leavesQty=0`; correctedQty=80, correctedPrice=P2 | After `handleCorrect()`: original bust applied (cumQty=0, leavesQty=100), then corrected fill applied (cumQty=80, leavesQty=20); `OrdStatus=PARTIALLY_FILLED`; two `MatchingEvent(execType=8)` emitted with `fillPrice=P2`, `fillQuantity=80` |
| `correct_resultingInFullFill_ordStatusFilled` | Rule TB-5: correction produces same qty, different price; order remains filled | `cumQty=100`, `leavesQty=0`; correctedQty=100 | After correction: `cumQty=100`, `leavesQty=0`; `OrdStatus=FILLED`; two events emitted; order NOT re-inserted |

### 4.5 `BustCorrectionValidatorTest`

**Module:** `market-admin`
**Class under test:** `BustCorrectionValidator`
**Setup:** Mockito `FillRecordStore`; real `InstrumentRegistry` with one instrument (tick size = 100); `AdminProperties` configured with `bustCorrectionEnabled=true` for positive cases.

| Method | Scenario | Mocking / Setup | Expected return |
|--------|----------|-----------------|----------------|
| `featureFlagDisabled_returnsInvalidState` | `bustCorrectionEnabled=false` | No store interaction needed | `AdminErrorBody(INVALID_STATE, "Trade bust/correction disabled")` |
| `fillNotFound_returnsNotFound` | `find(fillId)` returns `null` | `when(store.find(id)).thenReturn(null)` | `AdminErrorBody(NOT_FOUND)` |
| `fillAlreadyBusted_returnsInvalidState` | Record with `busted=true` | `when(store.find(id)).thenReturn(bustedRecord)` | `AdminErrorBody(INVALID_STATE, "Fill already busted")` |
| `validBustRequest_returnsNull` | Valid fill, `isBust=true` | `when(store.find(id)).thenReturn(activeRecord)` | `null` (no error) |
| `correction_zeroQty_returnsInvalidParams` | `correctedQty=0`, `isBust=false` | Active record in store | `AdminErrorBody(INVALID_PARAMS, "Corrected quantity must be > 0")` |
| `correction_zeroPrice_returnsInvalidParams` | `correctedPrice=0` | Active record in store | `AdminErrorBody(INVALID_PARAMS, "Corrected price must be > 0")` |
| `correction_qtyExceedsBuyOrderQty_returnsInvalidParams` | `correctedQty > buyOrderQty` | Record with `buyOrderQty=100`, `sellOrderQty=200`; `correctedQty=150` | `AdminErrorBody(INVALID_PARAMS, "Corrected quantity exceeds original order quantity")` |
| `correction_qtyExceedsSellOrderQty_returnsInvalidParams` | `correctedQty > sellOrderQty` | Record with `buyOrderQty=200`, `sellOrderQty=100`; `correctedQty=150` | `AdminErrorBody(INVALID_PARAMS, "Corrected quantity exceeds original order quantity")` |
| `correction_priceNotMultipleOfTickSize_returnsInvalidParams` | Tick size = 100; corrected price = 1050 (not multiple) | Active record | `AdminErrorBody(INVALID_PARAMS, "Price does not conform to tick size")` |
| `correction_priceConformsToTickSize_returnsNull` | Tick size = 100; corrected price = 1000 | Active record | `null` |
| `correction_allFieldsValid_returnsNull` | All checks pass | Active record; `correctedQty=50`, `correctedPrice=1000`, both within bounds | `null` |

### 4.6 `BustCorrectionCommandHandlerTest`

**Module:** `market-session`
**Class under test:** `BustCorrectionCommandHandler`
**Setup:** Mockito `FillRecordStore`, mock `OrderContextStore`, mock `ExecIdGenerator`, mock `PositionStore`, mock `DailyVolumeStore`, mock `DropCopyDispatcher`, mock `TradeCaptureReportBuilder`, mock `SessionDispatcher`. Stubs for `ExecIdGenerator.next()` return predictable unique strings.

| Method | Scenario | Setup | Assert |
|--------|----------|-------|--------|
| `handle_bustCancel_sendsExecTypeH` | `execType=7`; buy side | `store.find(fillId)` returns active record; `orderContextStore.get()` returns valid context | `Session.sendToTarget()` called with `ExecutionReport(ExecType=H)`; `ExecRefID` = original `execId` from fill record |
| `handle_bustCancel_updatesOrderContext` | `execType=7` | Valid context and fill record | `OrderContext` updated: `cumQty`, `leavesQty`, `ordStatus`, `cumNotional` reflect bust deltas |
| `handle_bustCancel_adjustsPositionStore_buySide` | Bust; buy side | `fillQty=100`, `fillPrice=5000_0000` | `positionStore.adjustLong(accountId, instrumentId, -100)` called |
| `handle_bustCancel_adjustsPositionStore_sellSide` | Bust; sell side | Same fill | `positionStore.adjustShort(accountId, instrumentId, -100)` called |
| `handle_bustCancel_adjustsDailyVolumeStore` | Bust | | `dailyVolumeStore.adjustCumQty(-100)` and `adjustCumNotional(-fillNotional)` called for each side |
| `handle_bustCancel_firstInvocation_callsMarkBusted` | First of two `handle()` calls | `isBuySide=true` (first call) | `fillRecordStore.markBusted(fillId)` called exactly once after first invocation completes |
| `handle_bustCancel_secondInvocation_doesNotCallMarkBustedAgain` | Second of two `handle()` calls | `isBuySide=false` (second call) | `markBusted()` total invocation count remains 1 |
| `handle_bustCancel_firstInvocation_dispatchesDropCopy` | First call | | `dropCopyDispatcher.dispatch()` called once; `tradeCaptureReportBuilder.buildBustCorrection(..., transType=1)` called |
| `handle_bustCancel_secondInvocation_noDropCopyDispatch` | Second call | | `dropCopyDispatcher.dispatch()` still called only once total |
| `handle_bustCorrect_sendsExecTypeG` | `execType=8` | Correction event | `ExecutionReport` has `ExecType=G` |
| `handle_bustCorrect_dropCopyTransType2` | `execType=8`; first call | | `buildBustCorrection(..., transType=2)` called |
| `handle_gtdExpired_cancelsOrderAfterBust` | GTD order with `expiryEpochMs = System.currentTimeMillis() - 1` | `OrderContext.expiryEpochMs` set to past timestamp; bust returns order to WORKING | Two exec reports sent: first `ExecType=H`, second `ExecType=4 (Cancelled)`; `SessionDispatcher.send(CancelCommand)` called |
| `handle_gtdNotExpired_noImmediateCancel` | GTD order with `expiryEpochMs = System.currentTimeMillis() + 60_000_000L` | | Only one exec report sent (`ExecType=H`); no cancel command dispatched |
| `handle_cancelledOrder_noGtdCheck` | Bust of fill on cancelled order; order remains `CANCELLED` | `OrdStatus=CANCELLED` in context after bust | GTD expiry check not performed; no cancel command dispatched |
| `handle_bustCorrect_marksCorrected` | Correction; first call | | `fillRecordStore.markCorrected(originalFillId, newFillId)` called exactly once |
| `handle_bustCorrect_writesNewFillRecord` | Correction; first call | | `fillRecordStore.record(newFillId, ...)` called with corrected price and qty |
| `handle_newExecIdAssigned_notEqualToOriginal` | Bust | Original `execId = "EXEC-100"` in fill record; generator returns `"EXEC-999"` | `ExecRefID = "EXEC-100"`, `ExecID = "EXEC-999"`; both present and distinct in the execution report |

### 4.7 `ExecutionReportBuilderBustCorrectionTest`

**Module:** `market-session`
**Class under test:** `ExecutionReportBuilder`
**Setup:** Mockito `FillRecordStore`, mock `ExecIdGenerator`, mock `OrderContextStore`. Existing non-bust execution path is out of scope for this test class (covered by `ExecutionReportBuilderTest`).

| Method | Scenario | Assert |
|--------|----------|--------|
| `fillEvent_callsStoreRecord` | `execType=PARTIAL_FILL (1)` event | `fillRecordStore.record(tradeReportId, execId, fillPrice, fillQty, buyOrderId, sellOrderId, buyOrderQty, sellOrderQty, any)` called once |
| `fullFillEvent_callsStoreRecord` | `execType=FILL (2)` event | `fillRecordStore.record()` called once |
| `nonFillEvent_doesNotCallStoreRecord` | `execType=NEW (0)` event | `fillRecordStore.record()` never called |
| `cancelEvent_doesNotCallStoreRecord` | `execType=CANCELLED (3)` | `fillRecordStore.record()` never called |
| `bustCancelEvent_dispatchesToHandler` | `execType=7 (BustCancel)` | `bustCorrectionCommandHandler.handle(event, isBuySide)` called once |
| `bustCorrectEvent_dispatchesToHandler` | `execType=8 (BustCorrect)` | `bustCorrectionCommandHandler.handle(event, isBuySide)` called once |
| `bustCancelEvent_doesNotCallStoreRecord` | `execType=7` | `fillRecordStore.record()` never called (record was written at original fill time) |

### 4.8 `TradeCaptureReportBuilderBustCorrectionTest`

**Module:** `market-session`
**Class under test:** `TradeCaptureReportBuilder.buildBustCorrection()`

| Method | Scenario | Assert |
|--------|----------|--------|
| `buildBustCorrection_bust_setsTransType1` | `transType=1` | `TradeReportTransType` (tag 487) = `1` |
| `buildBustCorrection_correction_setsTransType2` | `transType=2` | `TradeReportTransType` = `2` |
| `buildBustCorrection_setsOrigTradeReportId` | Valid fill record | `OrigTradeReportID` (tag 572) = `String.valueOf(fillRecord.fillId())` |
| `buildBustCorrection_assignsNewTradeReportId` | Two successive calls | `TradeReportID` (tag 571) values differ (monotonic) |
| `buildBustCorrection_setsLastPxAndLastQty` | Bust: original price; Correction: corrected price | `LastPx` = `PriceScale.format(lastPx)` (full precision, no trailing zeros); `LastQty` = provided `lastQty` |
| `buildBustCorrection_setsTransactTime` | | `TransactTime` (tag 60) present and parseable as UTC timestamp |
| `buildBustCorrection_includesBothNoSidesGroups` | | `NoSides` group count = 2; buy side `OrderID` matches `buyCtx.orderId()`; sell side matches `sellCtx.orderId()` |

---

## 5. Integration Test Specifications

### 5.1 `TradeBustCorrectionIntegrationTest`

**Module:** `market-session`
**Stack:** Full Topology A in-process stack — real `InstrumentProcessor` (with `OrderManager`, `OrderBook`, `FillEntryPool`, fill index), real `ExecutionReportBuilder` (with `FillRecordStore`), real `BustCorrectionCommandHandler`, `InMemoryFillRecordStore`, mock `PositionStore`, mock `DailyVolumeStore`. A `FakeQfjSession` captures all sent `ExecutionReport` objects in a list for assertion.

`@BeforeEach`: start one instrument (id=1, symbol=AAPL, tickSize=100); establish two sessions (CLIENT1 = buy side, CLIENT2 = sell side). Submit a buy limit order and a sell limit order that match; capture the resulting fill `ExecID` and `TradeReportID` from the `InMemoryFillRecordStore`.

| Method | AC Coverage | Scenario | Assert |
|--------|-------------|----------|--------|
| `bust_validFill_bothSessionsReceiveExecTypeH` | AC-TB-01, AC-TB-02 | REST `POST /admin/trades/{id}/bust` on the matched fill | Both CLIENT1 and CLIENT2 receive `ExecType=H`; `ExecRefID` matches original fill `ExecID` |
| `bust_correctCumQtyAndLeavesQty_fullFill` | AC-TB-02, AC-TB-03 | Bust of single full fill | Exec reports show `CumQty=0`, `LeavesQty=originalQty`, `OrdStatus=New` |
| `bust_singleFillFilledOrder_returnsToNew` | AC-TB-03 | Both orders were `Filled`; one fill each | Both orders return to `OrdStatus=New`; orders re-appear in order book |
| `bust_partialFill_adjustsQtyCorrectly` | AC-TB-04 | Submit 2 partial fills; bust the second | `CumQty` decremented by busted qty; `LeavesQty` incremented; `OrdStatus=Partially Filled` |
| `bust_cancelledOrder_remainsCancelled` | AC-TB-05 | Fill, then cancel, then bust the fill | `OrdStatus=Cancelled` in exec report; no re-entry into book |
| `bust_unknownTradeReportId_returnsNotFound` | AC-TB-06 | REST bust with non-existent ID | HTTP 404; no exec reports sent |
| `bust_alreadyBusted_returnsInvalidState` | AC-TB-07, AC-TB-23 | Bust, then bust again | HTTP 409 on second request; no second exec report |
| `bust_dropCopyReceivesTradeCaptureReport` | AC-TB-08 | Bust with a drop copy session registered | Drop copy session receives `TradeCaptureReport(TradeReportTransType=1, OrigTradeReportID)` |
| `bust_adjustsPositionStore` | AC-TB-09 | Bust a fill | `positionStore.adjustLong(buy, -qty)` and `positionStore.adjustShort(sell, -qty)` each called once (verified via Mockito) |
| `bust_adjustsDailyVolumeStore` | AC-TB-10 | Bust a fill | `dailyVolumeStore.adjustCumQty(-qty)` and `adjustCumNotional(-notional)` called for both sides |
| `correct_validRequest_bothSessionsReceiveExecTypeG` | AC-TB-11, AC-TB-12 | REST `POST /admin/trades/{id}/correct` with new price and qty | Both sessions receive `ExecType=G`; `ExecRefID`, `LastPx`, `LastQty`, adjusted `CumQty`, `LeavesQty`, recomputed `AvgPx` correct |
| `correct_reducedQty_orderReturnsToPartiallyFilled` | AC-TB-13 | Correction reduces fill qty; `leavesQty > 0` after | `OrdStatus=Partially Filled` in exec report |
| `correct_zeroQty_returnsInvalidParams` | AC-TB-14 | `correctedQty=0` | HTTP 400; no exec reports |
| `correct_invalidTickSize_returnsInvalidParams` | AC-TB-15 | Corrected price not conforming to tick size | HTTP 400 |
| `correct_updatesPositionAndVolume` | AC-TB-16 | Correction | `positionStore` and `dailyVolumeStore` adjusted: reversal of original then addition of corrected |
| `participantCannotInitiateBust` | AC-TB-17 | `TradeCaptureReportRequest` sent on order-entry port A | Session layer rejects with `BusinessMessageReject(BusinessRejectReason=3)`; no admin processing |
| `bust_reportHasNewUniqueExecId` | AC-TB-19 | Bust report | `ExecID` in bust report is different from `ExecID` in original fill report |
| `bust_disconnectedSession_gapFillOnReconnect` | AC-TB-20 | Bust while buy-side session disconnected; reconnect; `ResendRequest` | Bust exec report delivered via gap-fill; `OrdStatus` in `OrderContextStore` updated before reconnect |
| `bust_gtdExpiredOrder_immediatelyCancelled` | AC-TB-21 | Bust of a GTD order; `expiryEpochMs = System.currentTimeMillis() - 1` (set in `OrderContext` before bust) | Two exec reports: first `ExecType=H`, then `ExecType=4 (Cancelled)`; final `OrdStatus=Cancelled` |
| `bust_rfqFill_samePathAsClob` | AC-TB-22 | Fill created via synthetic RFQ fill event (same `execType=1/2` path); then bust | Identical `ExecType=H` output as CLOB fill bust; position adjustment called with same args |
| `bust_dropCopyTradeCaptureReport` | AC-TB-27 | Correction with drop copy session | Drop copy receives `TradeCaptureReport(TradeReportTransType=2, OrigTradeReportID)` |
| `bust_sequenceOrderedRelativeToConcurrentFills` | AC-TB-24 | Submit new order flow concurrently with bust command (using in-process `InstrumentProcessor` single-threaded nature) | Both bust and new order flow complete; final book state is consistent; no `IllegalStateException` |

### 5.2 `JdbcFillRecordStoreWarmStartTest`

**Module:** `market-session`
**Stack:** H2 in-memory DataSource (persistent across instances: `DB_CLOSE_DELAY=-1`).

| Method | Scenario | Assert |
|--------|----------|--------|
| `warmStart_recordsSurviveStoreReconstruction` | Write 10 fill records via `JdbcFillRecordStore` instance A; construct a new `JdbcFillRecordStore` instance B from the same `DataSource`; call `find()` for each `fillId` on B | All 10 records returned; all fields match what was written; `busted=false` |
| `warmStart_bustedFlagPersists` | Write fill, call `markBusted()`, reconstruct store | New instance `find()` returns `busted=true` |
| `warmStart_correctedFillIdPersists` | Write fill, `markCorrected(fillId, replacementId)`, reconstruct | New instance `find().replacementFillId() == replacementId` |
| `warmStart_emptyTable_findReturnsNull` | No rows in table | `find()` returns `null` for any `fillId` |

---

## 6. Acceptance Criteria Coverage

Every AC-TB-* entry from requirements.md is mapped to at least one test method.

| AC | Criterion summary | Primary test class(es) | Test method(s) |
|----|-------------------|------------------------|----------------|
| AC-TB-01 | REST bust returns OK; both sessions receive `ExecType=H` | `TradeBustCorrectionIntegrationTest` | `bust_validFill_bothSessionsReceiveExecTypeH` |
| AC-TB-02 | `ExecType=H` carries correct `ExecRefID`, `CumQty`, `LeavesQty`, `OrdStatus` | `TradeBustCorrectionIntegrationTest`, `BustCorrectionCommandHandlerTest` | `bust_validFill_bothSessionsReceiveExecTypeH`, `bust_correctCumQtyAndLeavesQty_fullFill`, `handle_newExecIdAssigned_notEqualToOriginal` |
| AC-TB-03 | Bust of only fill on `Filled` order → `OrdStatus=New`, `leavesQty` = busted qty | `TradeBustCorrectionIntegrationTest`, `AdminCommandProcessorBustCorrectionTest` | `bust_singleFillFilledOrder_returnsToNew`, `bust_filledOrder_returnsToNew` |
| AC-TB-04 | Bust of partial fill → `cumQty` decremented, `leavesQty` incremented | `TradeBustCorrectionIntegrationTest`, `AdminCommandProcessorBustCorrectionTest` | `bust_partialFill_adjustsQtyCorrectly`, `bust_partiallyFilledOrder_adjustsQty` |
| AC-TB-05 | Bust of fill on cancelled order → `OrdStatus=Cancelled`; no re-entry | `TradeBustCorrectionIntegrationTest`, `AdminCommandProcessorBustCorrectionTest` | `bust_cancelledOrder_remainsCancelled`, `bust_cancelledOrder_cumsOnlyNoReentry` |
| AC-TB-06 | Bust of non-existent `TradeReportID` → `NOT_FOUND`; no exec reports | `BustCorrectionValidatorTest`, `TradeBustCorrectionIntegrationTest` | `fillNotFound_returnsNotFound`, `bust_unknownTradeReportId_returnsNotFound` |
| AC-TB-07 | Bust of already-busted fill → `INVALID_STATE`; no exec reports | `BustCorrectionValidatorTest`, `TradeBustCorrectionIntegrationTest` | `fillAlreadyBusted_returnsInvalidState`, `bust_alreadyBusted_returnsInvalidState` |
| AC-TB-08 | Bust produces `TradeCaptureReport(TradeReportTransType=1, OrigTradeReportID)` on drop copy | `TradeBustCorrectionIntegrationTest`, `TradeCaptureReportBuilderBustCorrectionTest` | `bust_dropCopyReceivesTradeCaptureReport`, `buildBustCorrection_bust_setsTransType1`, `buildBustCorrection_setsOrigTradeReportId` |
| AC-TB-09 | Bust updates `PositionStore`: buy `longQty` decremented, sell `shortQty` decremented | `BustCorrectionCommandHandlerTest`, `TradeBustCorrectionIntegrationTest` | `handle_bustCancel_adjustsPositionStore_buySide`, `handle_bustCancel_adjustsPositionStore_sellSide`, `bust_adjustsPositionStore` |
| AC-TB-10 | Bust updates `DailyVolumeStore`: `dailyCumQty` and `dailyCumNotional` decremented | `BustCorrectionCommandHandlerTest`, `TradeBustCorrectionIntegrationTest` | `handle_bustCancel_adjustsDailyVolumeStore`, `bust_adjustsDailyVolumeStore` |
| AC-TB-11 | REST correct returns OK; both sessions receive `ExecType=G` | `TradeBustCorrectionIntegrationTest` | `correct_validRequest_bothSessionsReceiveExecTypeG` |
| AC-TB-12 | `ExecType=G` carries `ExecRefID`, corrected `LastPx`, `LastQty`, adjusted `CumQty`, `LeavesQty`, recomputed `AvgPx` | `TradeBustCorrectionIntegrationTest`, `BustCorrectionCommandHandlerTest` | `correct_validRequest_bothSessionsReceiveExecTypeG`, `handle_bustCorrect_sendsExecTypeG` |
| AC-TB-13 | Correction reducing fill qty → `OrdStatus=Partially Filled` if `leavesQty > 0` | `TradeBustCorrectionIntegrationTest`, `AdminCommandProcessorBustCorrectionTest` | `correct_reducedQty_orderReturnsToPartiallyFilled`, `correct_filledOrder_appliesNewQtyAndPrice` |
| AC-TB-14 | `correctedQty = 0` → `INVALID_PARAMS` | `BustCorrectionValidatorTest`, `TradeBustCorrectionIntegrationTest` | `correction_zeroQty_returnsInvalidParams`, `correct_zeroQty_returnsInvalidParams` |
| AC-TB-15 | Corrected price not conforming to tick size → `INVALID_PARAMS` | `BustCorrectionValidatorTest`, `TradeBustCorrectionIntegrationTest` | `correction_priceNotMultipleOfTickSize_returnsInvalidParams`, `correct_invalidTickSize_returnsInvalidParams` |
| AC-TB-16 | Correction updates `PositionStore` and `DailyVolumeStore` (reverse + apply corrected) | `BustCorrectionCommandHandlerTest`, `TradeBustCorrectionIntegrationTest` | `handle_bustCorrect_dropCopyTransType2`, `correct_updatesPositionAndVolume` |
| AC-TB-17 | Participant cannot initiate bust from order-entry session | `TradeBustCorrectionIntegrationTest` | `participantCannotInitiateBust` |
| AC-TB-18 | Audit record created with fill identity and operator identity | `TradeBustCorrectionIntegrationTest`, `BustCorrectionCommandHandlerTest` | Covered by verifying `auditWriter.writeBustCorrectionRecord()` mock call in integration test setup; see Gaps §8 |
| AC-TB-19 | Bust/correction reports carry a new unique `ExecID` | `BustCorrectionCommandHandlerTest`, `TradeBustCorrectionIntegrationTest` | `handle_newExecIdAssigned_notEqualToOriginal`, `bust_reportHasNewUniqueExecId` |
| AC-TB-20 | Disconnected session receives `ExecType=H` via gap-fill on reconnect | `TradeBustCorrectionIntegrationTest` | `bust_disconnectedSession_gapFillOnReconnect` |
| AC-TB-21 | Bust of GTD order with passed expiry → immediate cancellation | `BustCorrectionCommandHandlerTest`, `TradeBustCorrectionIntegrationTest` | `handle_gtdExpired_cancelsOrderAfterBust`, `bust_gtdExpiredOrder_immediatelyCancelled` |
| AC-TB-22 | Bust of RFQ fill → same `ExecType=H` and position adjustments as CLOB fill | `TradeBustCorrectionIntegrationTest` | `bust_rfqFill_samePathAsClob` |
| AC-TB-23 | Second bust of same fill → `INVALID_STATE` | `BustCorrectionValidatorTest`, `TradeBustCorrectionIntegrationTest`, `AdminCommandProcessorBustCorrectionTest` | `fillAlreadyBusted_returnsInvalidState`, `bust_alreadyBusted_returnsInvalidState`, `bust_lateFailed_fillNotInIndex_emitsNoEvent` |
| AC-TB-24 | Bust sequenced in FIFO order; no race with in-flight fill | `TradeBustCorrectionIntegrationTest` | `bust_sequenceOrderedRelativeToConcurrentFills` |
| AC-TB-25 | Topology B/C: bust applied at same sequence position on standby | Not covered in unit/integration test tier (requires Topology B/C replay infrastructure); see Gaps §8 |
| AC-TB-26 | Bust admin command logged with operator identity, fill identity, outcome | `BustCorrectionValidatorTest` (feature-flag path does not log), `TradeBustCorrectionIntegrationTest` (log output assertion) | See Gaps §8 |
| AC-TB-27 | Correction produces `TradeCaptureReport(TradeReportTransType=2, OrigTradeReportID)` on drop copy | `TradeCaptureReportBuilderBustCorrectionTest`, `TradeBustCorrectionIntegrationTest` | `buildBustCorrection_correction_setsTransType2`, `bust_dropCopyTradeCaptureReport` |
| AC-TB-28 | Bust restoring previously-breached position limit allows future orders up to restored headroom | `TradeBustCorrectionIntegrationTest` | `bust_adjustsPositionStore` (position adjustment verified; future-order headroom check requires Feature 018 integration — see Gaps §8) |

---

## 7. Test Configuration

### 7.1 Maven test execution

All test classes run with standard `mvn test` from `market/`. Single-class execution:

```bash
# Run all bust/correction tests
mvn test -Dtest="InMemoryFillRecordStoreTest,JdbcFillRecordStoreTest,FillEntryPoolTest,AdminCommandProcessorBustCorrectionTest,BustCorrectionValidatorTest,BustCorrectionCommandHandlerTest,ExecutionReportBuilderBustCorrectionTest,TradeCaptureReportBuilderBustCorrectionTest,TradeBustCorrectionIntegrationTest,JdbcFillRecordStoreWarmStartTest"

# Single method
mvn test -Dtest="AdminCommandProcessorBustCorrectionTest#bust_filledOrder_returnsToNew"
```

### 7.2 H2 DataSource configuration

For `JdbcFillRecordStoreTest` and `JdbcFillRecordStoreWarmStartTest`, the `DataSource` is constructed programmatically in `@BeforeAll`:

```java
@BeforeAll
static void setUpDataSource() {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:fills_test;DB_CLOSE_DELAY=-1");
    config.setUsername("sa");
    config.setPassword("");
    config.setMaximumPoolSize(4);  // allow concurrent access in concurrency tests
    dataSource = new HikariDataSource(config);
}
```

The H2 schema (see §3.5) is applied via `@BeforeEach` using `JdbcTemplate.execute()`. The table is dropped and re-created between tests to ensure isolation.

### 7.3 `FakeQfjSession` (test double)

For `TradeBustCorrectionIntegrationTest`, a `FakeQfjSession` collects all `Session.sendToTarget()` calls:

```java
class FakeQfjSession {
    List<quickfix.Message> sent = new CopyOnWriteArrayList<>();

    void sendToTarget(quickfix.Message msg, SessionID sessionId) {
        sent.add(msg);
    }

    List<quickfix.Message> messagesOfType(String msgType) {
        return sent.stream()
            .filter(m -> msgType.equals(getField(m, MsgType.FIELD)))
            .toList();
    }
}
```

One `FakeQfjSession` per session ID (CLIENT1, CLIENT2, DROP_COPY_1) in the integration test.

### 7.4 Topology A YAML test config

Integration tests construct `MarketProperties` directly from a test record — no YAML file required. Key values:

```java
MarketProperties testProps = new MarketProperties(
    Topology.SINGLE_PROCESS,
    new Matching(/* pool-size= */ 1024, /* fill-entry-pool-size= */ 1024, ...),
    new Admin(/* bustCorrectionEnabled= */ true, /* fillRecordStoreType= */ "MEMORY"),
    List.of(new InstrumentConfig(1, "AAPL", 100, ...)),
    ...
);
```

---

## 8. Gaps and Risks

| # | Gap | Severity | Mitigation |
|---|-----|----------|-----------|
| G-1 | **AC-TB-25 (Topology B/C standby consistency)** not covered: verifying that the standby matching process applies the bust at the same sequence position requires the Chronicle Queue log-replay infrastructure (Topology B/C only). This cannot be exercised in Topology A unit or integration tests. | Low — the mechanism is the existing sequencer log-replay path (Feature 009, already tested). The bust command enters the log identically to any other admin command. | Mark as verified by structural argument in the test inventory; no new test class needed unless a Topology B/C integration harness is introduced in a future sprint. |
| G-2 | **AC-TB-26 (operator identity logging)** is partially covered: `AdminCommandLogger` in `market-admin` logs operator identity at route time, but the integration test does not assert log output format. | Low — log content testing is generally fragile and adds maintenance burden. | Document the logging contract in `AdminCommandLogger` Javadoc; add a structured log assertion only if a log-aggregation compliance check is added to CI. |
| G-3 | **AC-TB-28 (restored headroom allows future orders)** is only half-covered: `bust_adjustsPositionStore` verifies the position decrement, but no test submits a subsequent order and verifies it is accepted rather than rejected. Full coverage requires wiring `PreTradeValidator` with real `LimitResolver` in the integration test. | Medium — the risk is that `BustCorrectionCommandHandler` calls the wrong adjustment method and the limit is not truly restored. | Add an extended method `bust_restoredPosition_allowsFutureOrder` to `TradeBustCorrectionIntegrationTest` in a follow-up once the Feature 018 and Feature 022 integration test infrastructure are both stable. Until then, manual regression testing covers this path. |
| G-4 | **HALTED instrument re-entry** (Edge Cases in requirements.md): the `HELD_PENDING_RESUME` code path in `BustCorrectionCommandHandler` (§6 of design) is not exercised by any test in this design. | Medium — the path involves the session layer re-submitting a `MatchingCommand(NewOrder)` on instrument-resumed notification. | Add `bust_haltedInstrument_orderHeldUntilResume` to `TradeBustCorrectionIntegrationTest` in a follow-up when instrument state transition integration tests (Feature 016) are available. |
| G-5 | **Pending replace interaction** (Edge Cases) is not tested: a bust arriving while `pendingReplace=true` is in `OrderContext`. | Low — the design specifies the bust is applied first and the pending replace resolves against the restored state in sequence. The sequencer ordering guarantee ensures no interleaving. | Document as a known untested edge case; add a targeted `AdminCommandProcessorBustCorrectionTest` method if a regression is observed. |
| G-6 | **`FillEntryPool` exhaustion warning path** (`pool == null` fill, late-failure outcome) is not covered by `FillEntryPoolTest` at the system level. `AdminCommandProcessorBustCorrectionTest` covers the `null` fill-index path (G-5 row in the test table) but does not synthesize a pool-exhaustion scenario end-to-end. | Low — pool sizing validation at startup (`MarketConfigValidator`) makes exhaustion unlikely in production. | `FillEntryPoolTest.claim_afterExhaustion_returnsNull` verifies the pool returns `null` correctly; the system-level consequence (late-failure counter) is exercised in `AdminCommandProcessorBustCorrectionTest.bust_lateFailed_fillNotInIndex_emitsNoEvent`. Coverage is adequate for the current design phase. |
| G-7 | **`JdbcFillRecordStore` duplicate fill_id insert behavior** is H2-specific (throws `DataIntegrityViolationException`). If `ExecutionReportBuilder` ever calls `record()` twice for the same `fillId`, the exception propagates to the session thread. The test `record_duplicateFillId_throwsSqlException` documents this contract but does not test recovery. | Low — fill IDs are assigned by `TradeReportIdGenerator` (monotonic); duplicates are not expected. | Document in `JdbcFillRecordStore` Javadoc that callers must not call `record()` with a duplicate `fillId`. |
| G-8 | **Audit record content** written by `AuditEventConsumer` (§5.7 of design) is not unit-tested in this feature's test design. `AuditEventConsumer` extension is a `market-audit` module concern. | Low — the audit path is off-critical-path; functional correctness is documented in Feature 028 test design. | Add a `AuditEventConsumerBustCorrectionTest` in `market-audit` module when Feature 028 tests are authored. |
