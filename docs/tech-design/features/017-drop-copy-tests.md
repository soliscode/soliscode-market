# Test Design: Feature 017 — Drop Copy

> Source: docs/system-design/features/017-drop-copy/requirements.md, docs/system-design/features/017-drop-copy/design.md, docs/tech-design/features/017-drop-copy.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH
>
> **T-0606 (ADR 064):** the tests of `DropCopyDispatcher`, `DropCopySessionState`, `DropCopyConsumerThread`,
> `TradePairingCoordinator` and `TradeReportIdGenerator` went with those classes. Drop copy's unit tests are now
> `DropCopyServiceTest` (pairing whatever the firms, each session's own firm's trades, ids from the record's identity,
> `PossResend`, the News first, a request's AQ and snapshot, a request from before the window refused, type 1's
> tagging, the default subscription off, a slow session logged out) and `ArtioTradeCaptureReportBuilderDropCopyTest`
> (`market-session`); the system tests `DropCopySystemTest` and `TopologyCDropCopySystemTest` (off a cluster) and
> `DropCopyRoleSystemTest` (the role on an orchestrated cluster). The inventory below is the design before T-0606.

---

## Test Class Inventory

| Class | Module | Category | AC Coverage |
|-------|--------|----------|-------------|
| `TradeReportIdGeneratorTest` | `market-session` | Unit | AC-DC-16 |
| [`TradeCaptureReportBuilderTest`](../../../market-session/src/test/java/com/soliscode/market/session/TradeCaptureReportBuilderTest.java) | `market-session` | Unit | AC-DC-02, AC-DC-16 — Phase 8.1 |
| `DropCopyDispatcherTest` | `market-session` | Unit | AC-DC-07, AC-DC-08, AC-DC-12, AC-DC-13, AC-DC-14, AC-DC-15 |
| [`DropCopyDispatcherFanoutTest`](../../../market-session/src/test/java/com/soliscode/market/session/DropCopyDispatcherFanoutTest.java) | `market-session` | Unit | AC-DC-08, AC-DC-14, AC-DC-15, **AC-DC-22 (regulatory firm-isolation)** — Phase 8.1 |
| `DropCopySystemTest` | `market-system-tests` | System | **DEFERRED — Phase 8.1**: blocked on four wiring gaps documented in [`017-drop-copy.md` § Phase 8.1 wiring gaps](017-drop-copy.md#phase-81-wiring-gaps-system-test-deferral) and the Phase 8.1 progress entry. Planned scenarios: `dropCopy_receivesMirrorOfExecutionReports`, `dropCopyPairedTcrForAggressorAndPassive`, `dropCopyReconnectResendsRecentReports`, `dropCopyIsolationNeverReceivesUnrelatedFirms`. |
| `DropCopySessionStateTest` | `market-session` | Unit | AC-DC-13 |
| `DropCopyConsumerThreadTest` | `market-session` | Unit | AC-DC-10, AC-DC-12 |
| `SessionHandlerDropCopyTest` | `market-session` | Unit | AC-DC-07, AC-DC-09, AC-DC-10 |
| `MarketAcceptorDropCopyTest` | `market-session` | Unit | AC-DC-03, AC-DC-04, AC-DC-05, AC-DC-11 |
| `MarketConfigValidatorDropCopyTest` | `market-app` | Unit | — |
| `DropCopyIntegrationTest` | `market-app` | Integration | AC-DC-01, AC-DC-02, AC-DC-06, AC-DC-08, AC-DC-11, AC-DC-14, AC-DC-15 |
| `DropCopyFanOutBenchmark` | `market-session` | JMH | AC-DC-10 |

---

## Fixtures and Builders

### `FillEventFixture`

Creates pairs of `MatchingEvent` stubs representing a complete trade (aggressive + passive).

```java
class FillEventFixture {
    static MatchingEvent aggressorFill(long orderId, long fillPrice, long fillQty, long execId) { ... }
    static MatchingEvent restingFill(long orderId, long fillPrice, long fillQty, long execId) { ... }
    static MatchingEvent partialFill(long orderId, long fillPrice, long fillQty, long execId) { ... }

    // Non-fill events for AC-DC-09 negative tests
    static MatchingEvent newEvent(long orderId) { ... }
    static MatchingEvent cancelledEvent(long orderId) { ... }
    static MatchingEvent rejectedEvent(long orderId) { ... }
    static MatchingEvent replaceEvent(long orderId) { ... }
}
```

### `OrderContextFixture`

Creates `OrderContext` records pre-populated with required fields.

```java
class OrderContextFixture {
    /** Order context with an explicit firmId — eligible for drop copy fan-out. */
    static OrderContext withFirm(long orderId, int firmId, String clOrdId,
                                  String account, long cumQty, long leavesQty) { ... }

    /** Order context without a firmId (null) — ineligible for drop copy fan-out. */
    static OrderContext noFirm(long orderId, String clOrdId) { ... }
}
```

### `DropCopySessionStateBuilder`

Constructs `DropCopySessionState` instances with a wired-up `MpscArrayQueue`.

```java
class DropCopySessionStateBuilder {
    static DropCopySessionState build(String senderCompId, String targetCompId,
                                       int firmId, int queueCapacity) { ... }
}
```

### `TradeCaptureReportAssert`

Custom AssertJ assertion that navigates a QFJ `Message` for `TradeCaptureReport` field assertions.

```java
class TradeCaptureReportAssert extends AbstractAssert<TradeCaptureReportAssert, quickfix.Message> {
    TradeCaptureReportAssert hasTradeReportId(String expected) { ... }
    TradeCaptureReportAssert hasTradeReportTransType(int expected) { ... }
    TradeCaptureReportAssert hasTrdType(int expected) { ... }
    TradeCaptureReportAssert hasSymbol(String expected) { ... }
    TradeCaptureReportAssert hasLastQty(double expected) { ... }
    TradeCaptureReportAssert hasLastPx(double expected) { ... }
    TradeCaptureReportAssert hasNoSidesCount(int expected) { ... }
    TradeCaptureReportAssert hasSide(int groupIndex, char expected) { ... }
    TradeCaptureReportAssert hasOrderId(int groupIndex, String expected) { ... }
    TradeCaptureReportAssert hasClOrdId(int groupIndex, String expected) { ... }
    TradeCaptureReportAssert hasAccount(int groupIndex, String expected) { ... }
    TradeCaptureReportAssert hasCumQty(int groupIndex, double expected) { ... }
    TradeCaptureReportAssert hasLeavesQty(int groupIndex, double expected) { ... }
    TradeCaptureReportAssert hasOrdStatus(int groupIndex, char expected) { ... }
}
```

### `MockMetricsCounters`

Provides simple long-array-backed stubs for Agrona `CountersManager` counters, so tests can assert counter increments without a full Agrona setup.

```java
class MockMetricsCounters {
    long deliveredTotal(int firmId) { ... }
    long queueFullTotal(String sessionId) { ... }
    long queuedGauge(String sessionId) { ... }
}
```

---

## Unit Tests

### `TradeReportIdGeneratorTest`

**Covers:** AC-DC-16

| Method | Assertion |
|--------|-----------|
| `firstValueIsOne` | `generator.next()` returns `"1"` |
| `valuesAreMonotonicallyIncreasing` | 100 consecutive calls produce `"1"`, `"2"`, …, `"100"` in order with no duplicates |
| `concurrentCallsProduceUniqueValues` | 10 threads each call `next()` 1000 times; all 10,000 returned strings form a set of size 10,000 (no duplicates) |
| `returnedValueIsDecimalString` | Returned string is parseable by `Long.parseLong()` |

### `TradeCaptureReportBuilderTest`

**Covers:** AC-DC-02, AC-DC-09 (builder only; the guard is in `SessionHandler`)

| Method | Assertion |
|--------|-----------|
| `buildSetsTradeReportIdFromGenerator` | Tag 571 equals `tradeReportIdGenerator.next()` value |
| `buildSetsTransTypeZeroForNormalFill` | Tag 487 = `0` when `transType=0` |
| `buildSetsTransTypeOneForBust` | Tag 487 = `1` when `transType=1` |
| `buildSetsTrdTypeZero` | Tag 828 = `0` (Regular Trade) |
| `buildSetsSymbolFromRegistry` | Tag 55 equals symbol looked up via `instrumentRegistry.symbolFor(instrumentId)` |
| `buildSetsLastQtyFromAggressorEvent` | Tag 32 equals `aggressorEvent.fillQuantity()` |
| `buildSetsLastPxFromAggressorEvent` | Tag 31 equals fixed-point-to-decimal conversion of `aggressorEvent.fillPrice()` |
| `buildSetsExecIdFromAggressorEvent` | Tag 17 equals `aggressorEvent.execId()` |
| `buildSetsTransactTimeFromParameter` | Tag 60 encoded timestamp equals the supplied `transactTime` epoch-millis |
| `buildSetsTradeDateAsCurrentDate` | Tag 75 is a valid YYYYMMDD string matching today's UTC date |
| `buildContainsExactlyTwoNoSidesEntries` | Tag 552 = `2` and the `NoSides` repeating group contains exactly 2 entries |
| `buySideGroupHasSideOneBuyer` | First `NoSides` entry with `Side=1` (Buy) matches the buy-side `OrderContext` fields: `OrderID`, `ClOrdID`, `Account`, `CumQty`, `LeavesQty`, `OrdStatus` |
| `sellSideGroupHasSideTwoSeller` | Second `NoSides` entry with `Side=2` (Sell) matches the sell-side `OrderContext` fields |
| `buildOmitsAccountTagWhenAbsent` | When `OrderContext.account()` is null, tag 1 is absent from the `NoSides` group entry |
| `buildIncludesAccountTagWhenPresent` | When `OrderContext.account()` is non-null, tag 1 equals the account string |
| `ordStatusIsPartiallyFilledWhenLeavesQtyNonZero` | Tag 39 = `1` (PartiallyFilled) in `NoSides` when `leavesQty > 0` |
| `ordStatusIsFilledWhenLeavesQtyZero` | Tag 39 = `2` (Filled) in `NoSides` when `leavesQty == 0` |
| `msgTypeIsAE` | Tag 35 = `AE` |
| `fixedPointPriceConversionIsCorrect` | Price `100050` (fixed-point, representing 10.005) maps to `10.005` as a FIX decimal |

### `DropCopyDispatcherTest`

**Covers:** AC-DC-07, AC-DC-08, AC-DC-13, AC-DC-14, AC-DC-15

| Method | Assertion |
|--------|-----------|
| `fanOutToSingleSessionForSingleFirm` | After registering one DC session for firm 1, `fanOut(1, 2, report)` enqueues the report exactly once in that session's queue |
| `fanOutToMultipleSessionsForSameFirm` | After registering two DC sessions for the same firm, `fanOut(firm, otherFirm, report)` enqueues the report in both sessions' queues |
| `fanOutToTwoFirmsInCrossTradeEachReceivesOne` | After registering one DC session per firm, `fanOut(firm1, firm2, report)` enqueues the report in both firm sessions (AC-DC-14) |
| `fanOutSelfTradeDeduplicatedToOneReport` | When `aggressiveFirmId == passiveFirmId`, `fanOut(firm, firm, report)` enqueues the report exactly once per DC session of that firm — not twice (AC-DC-15) |
| `fanOutNoOpWhenNoSessionsForFirm` | When no DC sessions registered for firm, `fanOut(firm, otherFirm, report)` does not throw and no queues are touched |
| `fanOutNoOpForSessionWithNoFirmId` | A call with `passiveFirmId == -1` (sentinel for "no firmId") dispatches only to the aggressive firm's sessions |
| `queueFullCounterIncrementedWhenQueueAtCapacity` | When the session's `MpscArrayQueue` is at capacity, `fanOut()` increments `drop_copy_queue_full_total` and does not block |
| `queueFullDoesNotDropFromAggressiveFirmIfOnly1OfNSessionsFull` | When one of two DC sessions for the same firm is full, the other session still receives the report |
| `registerAddsSessionToFirmIndex` | After `register(sessionId, firmId)`, `fanOut()` routes to that session |
| `unregisterRemovesSessionFromFirmIndex` | After `unregister(sessionId, firmId)`, `fanOut()` no longer routes to that session |
| `concurrentRegisterUnregisterDoesNotCorruptState` | 4 threads registering/unregistering while 2 threads calling `fanOut()` — no `ConcurrentModificationException`, no NPE, no lost sessions |

### `DropCopyConsumerThreadTest`

**Covers:** AC-DC-10, AC-DC-12

| Method | Assertion |
|--------|-----------|
| `consumerDrainsQueueAndCallsSendToTarget` | When a report is in the queue, the consumer thread calls `Session.sendToTarget()` exactly once per report |
| `deliveredCounterIncrementedAfterSuccessfulSend` | `drop_copy_reports_delivered_total` counter increments by 1 for each successful `sendToTarget()` |
| `sessionNotFoundExceptionSwallowed` | When `Session.sendToTarget()` throws `SessionNotFound`, the consumer does not propagate the exception and continues draining |
| `consumerParksWhenAllQueuesEmpty` | When all queues are empty the consumer thread parks (verified by asserting it does not busy-spin CPU — measured by thread CPU time over 50 ms) |
| `consumerDrainsMultipleSessionsInRoundRobin` | With reports in two DC session queues, both sessions are drained within one draining cycle |
| `stopFlagTerminatesRunLoop` | Setting `running = false` causes the `run()` method to return within 5 ms |

### `SessionHandlerDropCopyTest`

**Covers:** AC-DC-07, AC-DC-09, AC-DC-10

All external collaborators (`ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `DropCopyDispatcher`, `OrderContextStore`) are Mockito mocks or stubs.

| Method | Assertion |
|--------|-----------|
| `nonFillEventDoesNotInvokeTradeCaptureReportBuilder` | For each non-fill `ExecType` (New, Cancelled, Rejected, Replace), `processExecReport()` never calls `tradeCaptureReportBuilder.build()` |
| `nonFillEventDoesNotInvokeDropCopyDispatcher` | For each non-fill `ExecType`, `dropCopyDispatcher.fanOut()` is never called |
| `aggressorFillStoresPendingState` | After processing an aggressor fill event, `pendingAggressorEvent` is non-null and `tradeCaptureReportBuilder.build()` has not yet been called |
| `passiveFillTriggersTradeCaptureReportBuild` | After processing the resting-side fill event following an aggressor fill, `tradeCaptureReportBuilder.build()` is called exactly once with both events' data |
| `passiveFillClearsPendingState` | After the resting-side fill, `pendingAggressorEvent` is null |
| `executionReportSentBeforeDropCopyFanOut` | Using Mockito `InOrder`, assert `sendToTarget(execReport)` for the passive side is called before `dropCopyDispatcher.fanOut()` |
| `noFirmIdOnOrderContextSkipsDropCopy` | When `aggressorCtx.firmId() == null`, `tradeCaptureReportBuilder.build()` and `dropCopyDispatcher.fanOut()` are never called, even for a fill event |
| `multipleSweepesFanOutOnEachPair` | An aggressor order sweeping three resting levels produces three separate `fanOut()` calls, one per resting order (each pair handled independently) |
| `passiveFirmIdNullCaseUsesSentinelForFanOut` | When the resting side's `OrderContext.firmId()` is null, `fanOut()` is called with `passiveFirmId = -1` |

### `MarketAcceptorDropCopyTest`

**Covers:** AC-DC-03, AC-DC-04, AC-DC-05, AC-DC-11

| Method | Assertion |
|--------|-----------|
| `newOrderSingleOnDropCopySessionReturnsBusinessMessageReject` | `fromApp(newOrderSingle, dcSessionId)` sends `BusinessMessageReject` with `BusinessRejectReason=3` (AC-DC-03) |
| `businessMessageRejectTextForOrderEntry` | `BusinessMessageReject.Text` equals `"Order entry not supported on drop copy session"` |
| `orderCancelRequestOnDropCopySessionReturnsBusinessMessageReject` | `fromApp(cancelRequest, dcSessionId)` sends `BusinessMessageReject` with `BusinessRejectReason=3` (AC-DC-04) |
| `orderCancelReplaceRequestOnDropCopySessionReturnsBusinessMessageReject` | `fromApp(cancelReplaceRequest, dcSessionId)` sends `BusinessMessageReject` with `BusinessRejectReason=3` |
| `marketDataRequestOnDropCopySessionReturnsBusinessMessageReject` | `fromApp(marketDataRequest, dcSessionId)` sends `BusinessMessageReject` with `BusinessRejectReason=3` (AC-DC-05) |
| `businessMessageRejectTextForMarketData` | `BusinessMessageReject.Text` equals `"Market data not supported on drop copy session"` |
| `unknownMsgTypeOnDropCopySessionReturnsBusinessMessageReject` | Any other `MsgType` sent to `fromApp()` for a DC session also returns `BusinessMessageReject` with `BusinessRejectReason=3` |
| `dropCopyLogonRejectedWhenRecoveryIncomplete` | When `RecoveryHealthIndicator` returns `DOWN`, `onLogon()` for a DC session sends `Logout` with `Text="Recovery in progress"` (AC-DC-11) |
| `dropCopyLogonSucceedsWhenRecoveryComplete` | When recovery is complete, `onLogon()` calls `dropCopyDispatcher.register(sessionId, firmId)` |
| `dropCopyLogoutCallsUnregister` | `onLogout()` for a DC session calls `dropCopyDispatcher.unregister(sessionId, firmId)` |
| `dropCopyLogonDoesNotApplyPendingCancelAllGate` | Even when `PendingCancelAllRegistry` is non-empty for a firmId, a DC session logon is not rejected on that basis |
| `orderEntryMessageOnOrderEntrySessionIsNotRejected` | `fromApp(newOrderSingle, oeSessionId)` is processed normally (not rejected) — regression guard |

### `MarketConfigValidatorDropCopyTest`

**Covers:** Startup validation rules from `017-drop-copy.md §MarketConfigValidator`

| Method | Assertion |
|--------|-----------|
| `validationFailsWhenDropCopySessionHasNoFirmId` | Validator throws/reports error: `"DROP_COPY session EXCHANGE/DC-SESSION has no firm-id configured"` |
| `validationFailsWhenDuplicateSessionIdAcrossTypes` | Two sessions with identical `(SenderCompID, TargetCompID)` but different `session-type` values trigger: `"Duplicate session identity EXCHANGE/CLIENT across session types"` |
| `validationFailsWhenDropCopyPortMissingWithDcSessions` | If any `DROP_COPY` session is configured but `market.drop-copy.port` is absent, error reported |
| `validationWarnsWhenDcFirmIdHasNoOrderEntrySession` | A DC session whose `firm-id` has no corresponding `ORDER_ENTRY` session produces a warning log entry (non-fatal) |
| `validationPassesForWellFormedDropCopyConfig` | A complete valid config (port set, all DC sessions have firm-id, SenderCompID/TargetCompID globally unique) reports no errors |
| `validationAllErrorsReportedInBatch` | All validation failures are collected and reported together, not stopped at the first error |

---

## Integration Tests

All integration tests run in Topology A (`market.topology=SINGLE_PROCESS`, `market.transport.type=IN_PROCESS`). No warm-up is required for CI (see `build-and-test.md §8`). A lightweight embedded QFJ setup initializes both port A (order entry) and port C (drop copy) acceptors.

### `DropCopyIntegrationTest`

**Covers:** AC-DC-01, AC-DC-02, AC-DC-06, AC-DC-08, AC-DC-11, AC-DC-14, AC-DC-15

#### Setup

- Single instrument (`AAPL`, instrumentId=1).
- Firm `FIRMA` has one order-entry session (`FIRMA-OE`) and one drop copy session (`FIRMA-DC`).
- Firm `FIRMB` has one order-entry session (`FIRMB-OE`) and two drop copy sessions (`FIRMB-DC1`, `FIRMB-DC2`).
- Both DC sessions connect before each test. All tests use `@BeforeEach` to reset session state.

#### Test Methods

| Method | AC | Description |
|--------|----|-------------|
| `fillOnFirmaOeProducesTradeCaptureReportOnFirmaDc` | AC-DC-01 | Buy order on `FIRMA-OE` matches sell order on `FIRMB-OE`. `FIRMA-DC` receives exactly one `TradeCaptureReport` (MsgType=AE). |
| `tradeCaptureReportContainsCorrectNoSidesGroup` | AC-DC-02 | Verify `NoSides` group has two entries with correct `Side`, `OrderID`, `ClOrdID`, `Account`, `CumQty`, `LeavesQty`, `OrdStatus` for both sides. |
| `tradeCaptureReportHasCorrectTradeFields` | AC-DC-02 | `TradeReportID`, `TrdType=0`, `Symbol=AAPL`, `LastQty`, `LastPx`, `TradeDate`, `TransactTime`, `ExecID` all match expected values. |
| `firmBDropCopySessionsBothReceiveSameReport` | AC-DC-08 | `FIRMB-DC1` and `FIRMB-DC2` both receive the same `TradeCaptureReport` when a trade involves `FIRMB`. |
| `crossFirmTradeBothFirmsReceiveReport` | AC-DC-14 | A trade between `FIRMA-OE` and `FIRMB-OE` results in `FIRMA-DC` receiving one report and `FIRMB-DC1` + `FIRMB-DC2` each receiving one report. |
| `selfTradeWithinFirmaReceivesExactlyOneReport` | AC-DC-15 | A trade between two `FIRMA-OE` orders (allowed by SMP config) results in `FIRMA-DC` receiving exactly one `TradeCaptureReport`, not two. |
| `disconnectedDcSessionReceivesMissedReportsOnReconnect` | AC-DC-06 | Disconnect `FIRMA-DC`, generate a fill, reconnect `FIRMA-DC`; verify it receives the missed report via `ResendRequest`. |
| `dcLogonRejectedWhenRecoveryGateIsDown` | AC-DC-11 | Simulate incomplete recovery (`RecoveryHealthIndicator` returns `DOWN`); DC session logon attempt receives `Logout` from server. |
| `nonFillEventsNotDeliveredToDcSession` | — | Submit and cancel an order (no fill); assert `FIRMA-DC` receives zero `TradeCaptureReport` messages. |
| `partialFillProducesTradeCaptureReport` | — | A buy order partially fills against a smaller resting sell; assert `FIRMA-DC` receives one report with `LastQty` equal to the partial fill quantity and `OrdStatus=1` (PartiallyFilled) for the buy side. |
| `tradeReportIdMonotonicallyIncreasingAcrossFills` | AC-DC-16 | Three sequential trades produce `TradeReportID` values `"1"`, `"2"`, `"3"` in order. |

---

## Performance Tests (JMH)

### `DropCopyFanOutBenchmark`

**Covers:** AC-DC-10 — verifies that drop copy fan-out does not materially delay `ExecutionReport` delivery.

**Module:** `market-session` (or a dedicated `market-benchmarks` module if added).

**Run command:**
```
java -jar market-session/target/benchmarks.jar -f 1 -wi 5 -i 10 DropCopyFanOutBenchmark
```

#### Benchmark Methods

| Method | What Is Measured | Target |
|--------|------------------|--------|
| `baselineExecReportOnly` | Time to call `ExecutionReportBuilder.build()` and `sendToTarget()` for one fill pair, with no DC sessions registered | Baseline ns/op |
| `fanOutOneDcSession` | Same as baseline plus `TradeCaptureReportBuilder.build()` and `DropCopyDispatcher.fanOut()` to 1 DC session | ≤ 2× baseline |
| `fanOutFiveDcSessions` | Same plus fan-out to 5 DC sessions for the same firm | ≤ 5× baseline, still under 1 ms absolute |
| `fanOutTwoFirmsOneDcEach` | Cross-firm trade with one DC session per firm | ≤ 3× baseline |
| `queueOfferOnlyNoSend` | Isolated cost of `MpscArrayQueue.offer()` per call (no `TradeCaptureReport` construction) | Allocation-free path confirmation |

#### Setup Notes

- All `MpscArrayQueue` instances pre-sized to 4096 (default). The consumer thread is not running during these benchmarks (offer-only).
- `TradeCaptureReportBuilder` is pre-warmed for 5 iterations before measurement begins.
- Benchmarks use `@State(Scope.Thread)` per JMH conventions; `DropCopyDispatcher` is shared state.
- JMH `@Fork(1)` to isolate benchmark JVM.

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test Class | Test Method(s) |
|-------|-----------|------------|----------------|
| AC-DC-01 | Fill produces `TradeCaptureReport` on firm's DC session | `DropCopyIntegrationTest` | `fillOnFirmaOeProducesTradeCaptureReportOnFirmaDc` |
| AC-DC-02 | `NoSides` group with correct fields for both sides | `TradeCaptureReportBuilderTest`, `DropCopyIntegrationTest` | `buySideGroupHasSideOneBuyer`, `sellSideGroupHasSideTwoSeller`, `tradeCaptureReportContainsCorrectNoSidesGroup`, `tradeCaptureReportHasCorrectTradeFields` |
| AC-DC-03 | NewOrderSingle on DC session → BusinessMessageReject | `MarketAcceptorDropCopyTest` | `newOrderSingleOnDropCopySessionReturnsBusinessMessageReject`, `businessMessageRejectTextForOrderEntry` |
| AC-DC-04 | OrderCancelRequest on DC session → BusinessMessageReject | `MarketAcceptorDropCopyTest` | `orderCancelRequestOnDropCopySessionReturnsBusinessMessageReject` |
| AC-DC-05 | MarketDataRequest on DC session → BusinessMessageReject | `MarketAcceptorDropCopyTest` | `marketDataRequestOnDropCopySessionReturnsBusinessMessageReject`, `businessMessageRejectTextForMarketData` |
| AC-DC-06 | Reconnect after disconnect → missed reports via ResendRequest | `DropCopyIntegrationTest` | `disconnectedDcSessionReceivesMissedReportsOnReconnect` |
| AC-DC-07 | Order-entry session with no firmId → no fan-out | `SessionHandlerDropCopyTest`, `DropCopyDispatcherTest` | `noFirmIdOnOrderContextSkipsDropCopy`, `fanOutNoOpForSessionWithNoFirmId` |
| AC-DC-08 | Multiple DC sessions for same firm all receive same report | `DropCopyDispatcherTest`, `DropCopyIntegrationTest` | `fanOutToMultipleSessionsForSameFirm`, `firmBDropCopySessionsBothReceiveSameReport` |
| AC-DC-09 | Non-fill events do not produce TradeCaptureReport | `SessionHandlerDropCopyTest` | `nonFillEventDoesNotInvokeTradeCaptureReportBuilder`, `nonFillEventDoesNotInvokeDropCopyDispatcher` |
| AC-DC-10 | Drop copy fan-out does not delay primary ExecutionReport | `SessionHandlerDropCopyTest`, `DropCopyFanOutBenchmark` | `executionReportSentBeforeDropCopyFanOut`, `fanOutOneDcSession` |
| AC-DC-11 | DC logon rejected when recovery incomplete | `MarketAcceptorDropCopyTest`, `DropCopyIntegrationTest` | `dropCopyLogonRejectedWhenRecoveryIncomplete`, `dcLogonRejectedWhenRecoveryGateIsDown` |
| AC-DC-12 | Metrics counter increments on each delivered TradeCaptureReport | `DropCopyConsumerThreadTest` | `deliveredCounterIncrementedAfterSuccessfulSend` |
| AC-DC-13 | Drop copy queue-full counter increments when queue full | `DropCopyDispatcherTest` | `queueFullCounterIncrementedWhenQueueAtCapacity` |
| AC-DC-14 | Two-firm trade: both firms' DC sessions receive report | `DropCopyDispatcherTest`, `DropCopyIntegrationTest` | `fanOutToTwoFirmsInCrossTradeEachReceivesOne`, `crossFirmTradeBothFirmsReceiveReport` |
| AC-DC-15 | Same-firm self-trade: firm's DC receives exactly one report | `DropCopyDispatcherTest`, `DropCopyIntegrationTest` | `fanOutSelfTradeDeduplicatedToOneReport`, `selfTradeWithinFirmaReceivesExactlyOneReport` |
| AC-DC-16 | `TradeReportID` unique and monotonically increasing | `TradeReportIdGeneratorTest`, `DropCopyIntegrationTest` | `valuesAreMonotonicallyIncreasing`, `concurrentCallsProduceUniqueValues`, `tradeReportIdMonotonicallyIncreasingAcrossFills` |

---

## Test Configuration

### YAML for Unit Tests

Unit tests that require a `MarketProperties` context use this minimal configuration fragment:

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  drop-copy:
    port: 9880
    queue-size: 4096
    store-path: ./target/test-data/drop-copy-sessions
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMA-OE
      session-type: ORDER_ENTRY
      firm-id: FIRMA
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMA-DC
      session-type: DROP_COPY
      firm-id: FIRMA
```

### `MarketConfigValidatorDropCopyTest` Invalid Config Fragments

Each negative validation test constructs a `MarketProperties` object directly (no YAML parsing) with the specific invalid combination under test, then invokes `MarketConfigValidator.validate()`. This avoids Spring context startup cost for pure validation tests.

### Integration Test: Spring Context

`DropCopyIntegrationTest` uses `@SpringBootTest(webEnvironment = NONE)` with:

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  drop-copy:
    port: 0          # OS-assigned port for test isolation
    queue-size: 64
    store-path: ./target/test-data/drop-copy-sessions/${random.uuid}
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMA-OE
      session-type: ORDER_ENTRY
      firm-id: FIRMA
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMA-DC
      session-type: DROP_COPY
      firm-id: FIRMA
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMB-OE
      session-type: ORDER_ENTRY
      firm-id: FIRMB
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMB-DC1
      session-type: DROP_COPY
      firm-id: FIRMB
    - sender-comp-id: EXCHANGE
      target-comp-id: FIRMB-DC2
      session-type: DROP_COPY
      firm-id: FIRMB
```

Port 0 is used to obtain an OS-assigned ephemeral port, preventing conflicts in parallel CI runs. The port is read back via `DropCopyAcceptor.getLocalPort()` after the context starts.

### JUnit 5 Tags

| Tag | Applied To |
|-----|-----------|
| `@Tag("unit")` | All unit test classes |
| `@Tag("integration")` | `DropCopyIntegrationTest` |
| `@Tag("benchmark")` | `DropCopyFanOutBenchmark` (excluded from `mvn test` by default; run separately) |

---

## Gaps and Risks

### Gap 1: QFJ `Session.sendToTarget()` is a static method

`DropCopyConsumerThreadTest` cannot mock `Session.sendToTarget()` directly because it is a static method. Two mitigations:

- Extract a `DropCopyMessageSender` single-method interface (`void send(quickfix.Message msg, SessionID sid) throws SessionNotFound`) that wraps the static call. The consumer thread depends on this interface; tests inject a mock or spy.
- Alternatively, use a Mockito `MockedStatic<Session>` block (JUnit 5 + Mockito 4+). This is adequate but increases test fragility if the QFJ version changes.

Recommended approach: introduce `DropCopyMessageSender` interface. One additional class, but it makes `DropCopyConsumerThread` fully unit-testable and removes the static-mock dependency.

### Gap 2: QFJ FileStore gap-fill test requires real QFJ acceptor sockets

`disconnectedDcSessionReceivesMissedReportsOnReconnect` (AC-DC-06) requires a full QFJ session lifecycle (connect, disconnect, reconnect, `ResendRequest`). This test must run in the integration tier with actual socket connections. It will be slower than other integration tests (FIX reconnect has a minimum heartbeat interval). Mark it `@Tag("slow")` in addition to `@Tag("integration")` to allow CI pipelines to exclude it from fast-feedback runs if needed.

### Gap 3: MPSC queue producer-side assertion in `DropCopyDispatcherTest`

The `MpscArrayQueue.offer()` is called from the session thread (T1). Tests that invoke `fanOut()` directly from the test thread are effectively single-threaded. The concurrent test (`concurrentRegisterUnregisterDoesNotCorruptState`) partially covers multi-producer behaviour but does not exercise the precise scenario of two different session threads offering to the same `MpscArrayQueue` simultaneously. Consider a dedicated concurrency stress test using `java.util.concurrent.CyclicBarrier` to synchronise two producer threads.

### Gap 4: `TradeReportIdGenerator` persistence not tested

`TradeReportIdGenerator` is not persisted in v1 (design decision noted in `017-drop-copy.md`). There is no test for cross-restart uniqueness. If this is added in v2, the test class should be extended to cover seeding the counter from a persisted value.

### Gap 5: `pendingAggressorEvent` state leakage under fill event ordering failure

The design relies on Feature 001 Rule 7 guaranteeing that the aggressive-side fill event always immediately precedes the passive-side fill event. If this ordering is violated (e.g. by a future matching engine change), `pendingAggressorEvent` could accumulate stale state. Consider adding a defensive test:

- `sessionHandlerDoesNotBuildTcrWhenTwoAggressorFillsArrivedConsecutively`: simulate two consecutive aggressive-side fills with no intervening passive fill; assert the builder is not invoked, the stale pending state is cleared (or an error is logged), and no `NullPointerException` propagates.

This test also serves as a regression guard if the matching event ordering contract ever changes.

### Gap 6: Metrics integration not verified end-to-end

The unit tests for `DropCopyConsumerThread` and `DropCopyDispatcher` use `MockMetricsCounters`. There is no test that verifies the Micrometer counter names (`drop_copy_reports_delivered_total`, `drop_copy_queue_full_total`, `drop_copy_reports_queued`) are registered with correct labels in the `MeterRegistry`. Add a narrow Spring context test in `market-app` that loads only `MetricsConfiguration` plus the drop copy beans and asserts the counters are present by name. This is low-priority but catches naming mismatches before production.
