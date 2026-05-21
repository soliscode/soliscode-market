# Test Design: Feature 003 — IOC/FOK Orders

> Source: docs/system-design/features/003-ioc-fok-orders/requirements.md, docs/system-design/features/003-ioc-fok-orders/design.md, docs/tech-design/features/003-ioc-fok-orders.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Class | Module | Package | Purpose |
|-------|--------|---------|---------|
| `IocOrderTest` | `market-matching` | `com.soliscode.market.matching` | Unit tests for IOC order residual-cancel logic in `OrderManager.process()` — all IOC outcome paths |
| `FokOrderTest` | `market-matching` | `com.soliscode.market.matching` | Unit tests for FOK dry-run, pass/fail decision, and live sweep in `OrderManager.process()` |
| `FokDryRunTest` | `market-matching` | `com.soliscode.market.matching` | Unit tests for `ClobMatchingEngine.computeFillableQty()` in isolation — filter logic, SMP, collar, early-exit |
| `FokScratchArrayTest` | `market-matching` | `com.soliscode.market.matching` | Unit tests for the `fokCancelRestingScratch` pre-allocated array — correct population, reset, live-sweep consumption, and overflow safety |
| `IocFokSmpTest` | `market-matching` | `com.soliscode.market.matching` | Focused tests for all SMP × IOC/FOK combinations (`NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH`) |
| `IocFokCollarTest` | `market-matching` | `com.soliscode.market.matching` | Focused tests for price-protection collar interaction with IOC and FOK market orders |
| `IocFokNoLiquidityModeTest` | `market-matching` | `com.soliscode.market.matching` | Focused tests for `market-order-no-liquidity` configuration interaction (`CANCEL`, `HOLD`, `REJECT_IF_EMPTY`) with both order types |
| `IocFokReportSequenceTest` | `market-matching` | `com.soliscode.market.matching` | Verifies the exact `ExecType` event sequence emitted for every outcome path (Rule IOC-5, FOK-2) |
| `IocFokAllocationTest` | `market-matching` | `com.soliscode.market.matching` | Verifies the matching hot path produces zero heap allocations for IOC/FOK submit and FOK dry-run |
| `StopIocFokRejectionTest` | `market-session` | `com.soliscode.market.session` | Unit tests for Stop-IOC/FOK rejection guard in `FIXTranslator.translateNewOrder()` |
| `IocFokCancelReplaceTest` | `market-session` | `com.soliscode.market.session` | Unit tests for cancel/replace of terminal IOC/FOK in `FIXTranslator.translateCancelReplace()` |
| `IocFokMatchingBenchmark` | `market-matching` | `com.soliscode.market.matching.bench` | JMH benchmarks for IOC sweep throughput and FOK dry-run + live sweep round-trip latency |

---

## Fixtures and Builders

### `MatchingCommandBuilder`

A fluent test-only builder for `MutableMatchingCommand` instances. Lives in `market-matching` test sources at `com.soliscode.market.matching.fixture.MatchingCommandBuilder`.

Key builder methods:

```java
MatchingCommandBuilder.newOrder()
    .orderType(OrderType.IOC)        // or FOK, LIMIT, MARKET
    .side(Side.BUY)
    .price(10_000_00)                // fixed-point: price × 10,000
    .quantity(100)
    .accountId(1)
    .firmId(10)
    .sessionId(1)
    .orderId(1L)
    .instrumentId(1)
    .build();
```

This builder is shared across all matching-layer test classes.

### `OrderBookFixture`

A helper that constructs a pre-populated `OrderBook` with resting orders at specified price levels. Lives in `com.soliscode.market.matching.fixture.OrderBookFixture`.

```java
OrderBookFixture.askSide()
    .level(100_00_0000, qty(50), accountId(2), firmId(20))   // price=100, qty=50
    .level(101_00_0000, qty(50), accountId(3), firmId(30))   // price=101, qty=50
    .build(orderEntryPool);
```

### `MatchingEngineHarness`

A test harness that wires a `ClobMatchingEngine` together with an `OrderManager`, `OrderBook`, `OrderStatePool`, `OrderEntryPool`, and a result-collection list. Lives in `com.soliscode.market.matching.fixture.MatchingEngineHarness`.

The harness exposes a `submit(MutableMatchingCommand)` method that calls `OrderManager.process()` and returns the collected `MatchingEvent` list for assertion. It accepts a `MatchingConfig` record to configure SMP mode, no-liquidity mode, and collar settings.

```java
MatchingEngineHarness harness = MatchingEngineHarness.builder()
    .noLiquidityMode(NoLiquidityMode.CANCEL)
    .smpMode(SmpMode.NONE)
    .priceProtection(PriceProtection.NONE)
    .orderStatePoolSize(1024)
    .build();

List<MatchingEvent> events = harness.submit(command);
```

### `EventAssertions`

A custom AssertJ assertion class for `List<MatchingEvent>`. Provides fluent assertions over the emitted event sequence, including:

```java
EventAssertions.assertThat(events)
    .hasSize(3)
    .event(0).hasExecType(ExecType.NEW)
    .event(1).hasExecType(ExecType.PARTIAL_FILL).hasCumQty(50).hasLeavesQty(50)
    .event(2).hasExecType(ExecType.CANCELLED).hasCumQty(50).hasLeavesQty(50);
```

### `FIXTranslatorHarness`

A test harness for `FIXTranslator` unit tests in `market-session`. Wires a `FIXTranslator` with mocked `OrderContextStore`, mocked `PreTradeValidator`, and a captured `MatchingCommand` sink. Lives in `com.soliscode.market.session.fixture.FIXTranslatorHarness`.

```java
FIXTranslatorHarness harness = FIXTranslatorHarness.defaults();
ExecutionReport report = harness.translateNewOrder(stopIocMessage, SESSION_ID, ORDER_ID);
assertThat(harness.capturedCommand()).isNull();  // no MatchingCommand created
```

### `CollarConfig`

A small immutable value class used by `MatchingEngineHarness` to configure collar tests:

```java
CollarConfig collar = CollarConfig.of(
    PriceProtection.COLLAR,
    CollarReference.LAST_TRADE,
    300  // width-bps
);
```

---

## Unit Tests

### `IocOrderTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_emitNewThenFilled_when_iocLimitFullyCrossesSufficientResting` | AC-IOC-01 | One or more resting asks fully filled; leavesQty=0; no CANCELLED emitted |
| `should_emitNewThenFillsThenCancelled_when_iocLimitPartiallyFills` | AC-IOC-02 | Book exhausted within limit price; leavesQty > 0; CANCELLED with correct cumQty |
| `should_emitNewThenCancelledWithZeroFills_when_iocLimitNonMarketable` | AC-IOC-03 | Buy limit price below best ask; sweep produces no fills; cumQty=0, leavesQty=originalQty |
| `should_emitNewThenFilled_when_iocMarketFullyCrosses` | AC-IOC-04 | Market IOC; sufficient asks; full fill; no CANCELLED |
| `should_emitNewThenCancelled_when_iocMarketEmptyBookCancelMode` | AC-IOC-05 | CANCEL mode; empty ask book; zero fills; ExecType=New then Cancelled |
| `should_emitRejectedOnly_when_iocMarketEmptyBookRejectIfEmptyMode` | AC-IOC-06 | REJECT_IF_EMPTY; empty book; only REJECTED event; no preceding NEW |
| `should_cancelResidual_when_iocMarketHoldModeConfigured` | AC-IOC-07 | HOLD mode; IOC overrides; residual cancelled; same outcome as CANCEL mode |
| `should_emitFillsThenCancelled_when_iocMarketBooksExhaustedMidSweep` | AC-IOC-08 | Partial fills produced at consumed levels; CANCELLED covers remaining leavesQty |
| `should_cancelOnSmpAggressive_when_sameAccountRestingFirst` | AC-IOC-09 | SMP=CANCEL_AGGRESSIVE; SMP-matching resting first; IOC cancelled; zero fills |
| `should_keepPriorFillAndCancelOnSmpAggressive_when_sameAccountRestingEncounteredAfterFill` | AC-IOC-10 | SMP=CANCEL_AGGRESSIVE; first resting fills normally; second is same-account; partial fill kept; IOC cancelled |
| `should_notEmitCancelled_when_iocOrderFullyFilledDuringSweep` | (edge case) | leavesQty reaches 0 mid-sweep; FILLED emitted; no CANCELLED |
| `should_emitCancelledForResidual_when_iocLimitSweepHaltsAtCollarBand` | AC-IOC-03 (collar) | IOC market + COLLAR; sweep halts at collar breach; single CANCELLED carries correct cumQty and leavesQty |

### `FokOrderTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_emitNewThenFilled_when_fokLimitDryRunPassesExactLiquidity` | AC-FOK-01 | Exactly sufficient liquidity at limit price; dry run passes; live sweep fills completely |
| `should_emitNewThenCancelled_when_fokLimitDryRunFailsInsufficientQty` | AC-FOK-02 | Total resting qty < order qty; dry run fails; CANCELLED with cumQty=0 |
| `should_emitCancelled_when_fokLimitDryRunFailsDueToPriceFilter` | AC-FOK-03 | Sufficient total qty but some beyond limit price; dry run limit-filter excludes them; fails |
| `should_emitNewThenFilled_when_fokMarketDryRunPassesSufficientLiquidity` | AC-FOK-04 | Market FOK; sufficient asks; dry run passes; live sweep fills completely |
| `should_emitNewThenCancelled_when_fokMarketDryRunFailsInsufficientLiquidity` | AC-FOK-05 | Market FOK; insufficient asks; dry run fails; CANCELLED (cumQty=0) |
| `should_emitRejectedOnly_when_fokMarketEmptyBookRejectIfEmptyMode` | AC-FOK-06 | REJECT_IF_EMPTY; empty book; REJECTED; dry run not reached; no NEW |
| `should_notPartiallyFill_when_fokDryRunFails` | (invariant) | FOK cannot partial-fill; if dry run fails, zero fills are produced regardless of partial fillable qty |
| `should_emitNewThenFilled_when_fokOrderRequiresMultiplePriceLevels` | (edge case) | fillableQty summed across levels equals order qty exactly; passes; live sweep consumes exactly all levels |
| `should_emitNewThenCancelled_when_secondFokAfterFirstConsumesAllLiquidity` | (edge case) | Two consecutive FOK orders; first consumes all liquidity; second FOK dry run finds empty book; fails |
| `should_emitNewThenCancelled_when_fokNonEmptyBookButDryRunFails` | AC-FOK-15 | REJECT_IF_EMPTY with non-empty book; dry run fails; ExecType=NEW then CANCELLED; REJECT_IF_EMPTY does not apply to non-empty book |

### `FokDryRunTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

Tests target `ClobMatchingEngine.computeFillableQty()` directly via the `MatchingEngineHarness`, inspecting the returned value rather than emitted events.

| Method | Description |
|--------|-------------|
| `should_returnFullOrderQty_when_sufficientLiquidityAtSingleLevel` | All liquidity at one price; fillableQty = order.quantity |
| `should_returnSummedQty_when_liquiditySpansMultipleLevels` | fillableQty accumulated across price levels |
| `should_earlyExitWhenFillableQtyMeetsOrderQty` | Traversal stops as soon as fillableQty >= order.quantity; remaining levels not visited |
| `should_excludeOutOfRangeLevels_when_limitPriceFilterActive` | FOK limit buy at 100; levels at 101 not counted |
| `should_countAllLevels_when_marketOrderAndNoCollar` | No limit-price filter for market orders with NONE protection |
| `should_resetScratchIndexBeforeEachCall` | Two consecutive `computeFillableQty()` calls; scratch from first call is not visible in second |
| `should_returnZero_when_bookEmpty` | Empty opposite book; fillableQty = 0 |
| `should_returnPartialCount_when_liquidityExistsButBelowOrderQty` | fillableQty returned is the actual available qty (< order.quantity); caller decides to cancel |

### `FokScratchArrayTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_populateScratchWithSameAccountOrderIds_when_smpCancelRestingDuringDryRun` | AC-FOK-07 | Dry run with CANCEL_RESTING; same-account orderId appended to `fokCancelRestingScratch` |
| `should_cancelScratchOrdersInLiveSweep_when_dryRunPassed` | AC-FOK-07 | Live sweep reads scratch; emits CANCELLED for those orders before filling from others |
| `should_notPopulateScratch_when_smpModeIsNotCancelResting` | AC-FOK-09 | CANCEL_AGGRESSIVE path; scratch not populated; early exit returns 0 |
| `should_resetScratchLengthAtStartOfEachDryRun` | (invariant) | Second FOK order's dry run starts with scratchLen=0 even if first dry run populated entries |
| `should_notOverflowScratch_when_restingOrdersAtMaxPoolSize` | (boundary) | Scratch sized to `order-state-pool-size`; constructing with N resting same-account orders at max size does not overflow or throw |

### `IocFokSmpTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_countSameAccountOrder_when_smpModeNone` | (SMP=NONE) | Same-account resting order counted normally; fillable |
| `should_cancelIocAtSmpPoint_when_smpAggressiveAndSameAccountFirst` | AC-IOC-09 | SMP=CANCEL_AGGRESSIVE; first resting order is same-account; IOC cancelled at that point |
| `should_keepPriorFill_when_smpAggressiveFiresAfterNonSmpFill` | AC-IOC-10 | SMP=CANCEL_AGGRESSIVE; first order fills; second is same-account; prior fill retained |
| `should_skipSameAccountOrderInIocSweep_when_smpCancelResting` | (IOC+CANCEL_RESTING) | Same-account resting order skipped (cancelled); sweep continues to next eligible order |
| `should_cancelBothInIocSweep_when_smpCancelBoth` | (IOC+CANCEL_BOTH) | Both the incoming IOC and the same-account resting are cancelled; prior fills kept |
| `should_failDryRunImmediately_when_smpAggressiveAndSameAccountFound` | AC-FOK-09 | FOK dry run; CANCEL_AGGRESSIVE; returns 0 on first same-account encounter |
| `should_failDryRunImmediately_when_smpCancelBothAndSameAccountFound` | (FOK+CANCEL_BOTH) | FOK dry run; CANCEL_BOTH; same early-exit semantics as CANCEL_AGGRESSIVE |
| `should_excludeSameAccountFromFillableQty_when_smpCancelResting` | AC-FOK-07, AC-FOK-08 | FOK dry run; CANCEL_RESTING; same-account excluded; other liquidity counts |
| `should_failDryRun_when_smpCancelRestingExcludesOnlyLiquidity` | AC-FOK-08 | Same-account order is the only ask; excluded; fillableQty=0; dry run fails; CANCELLED |
| `should_passWithAccountKey_when_differentAccountSameFirm` | (SMP key = ACCOUNT) | Two accounts, same firm; no SMP trigger; order fills normally |
| `should_triggerSmpWithFirmKey_when_sameFirmDifferentAccount` | (SMP key = FIRM) | SMP key=FIRM; same firmId, different accountId; SMP fires |

### `IocFokCollarTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_haltIocSweepAtCollarBreach_when_collarModeActive` | AC-IOC-03 (collar) | IOC market; collar band; mid-sweep price breaches band; sweep halts; residual cancelled |
| `should_continueSweepWithinCollarBand_when_collarModeActive` | (positive) | All fills within band; sweep continues normally; fills produced |
| `should_emitSingleCancelledReport_when_iocCollarHaltsAndResidualCancelled` | AC-IOC-03 | Combined collar-halt + IOC residual cancel emits exactly one CANCELLED report with correct cumQty and leavesQty |
| `should_countOnlyInBandFillableQty_when_fokCollarModeActive` | AC-FOK-10 | FOK + COLLAR; only in-band resting orders counted in dry run; out-of-band excluded |
| `should_passDryRun_when_inBandFillableQtyMeetsOrderQty` | AC-FOK-10 | FOK + COLLAR; in-band qty >= order.quantity; dry run passes; all fills within band |
| `should_failDryRun_when_inBandFillableQtyBelowOrderQty` | AC-FOK-11 | FOK + COLLAR; in-band qty < order.quantity (out-of-band would suffice but is excluded); dry run fails |
| `should_captureCollarReferenceOncePerDryRun_when_lastTradeReference` | (Rule FOK-4) | LAST_TRADE reference captured before dry run; same value used in live sweep; cache update does not occur until after submit() returns |
| `should_haltIocSweepIfCollarBreached_when_bestOppositeReference` | (Rule IOC-3) | BEST_OPPOSITE reference; price shifts permissively during live sweep; sweep behaviour is consistent with dry-run |

### `IocFokNoLiquidityModeTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

| Method | AC | Description |
|--------|----|-------------|
| `should_cancelResidual_when_iocMarketEmptyBookCancelMode` | AC-IOC-05 | CANCEL mode; empty book; ExecType=New then Cancelled |
| `should_cancelResidualNotHold_when_iocMarketHoldModeConfigured` | AC-IOC-07 | HOLD mode; IOC overrides HOLD; residual cancelled not held |
| `should_emitRejectedWithoutNew_when_iocMarketEmptyBookRejectIfEmptyMode` | AC-IOC-06 | REJECT_IF_EMPTY; empty book; REJECTED emitted; no NEW |
| `should_notApplyRejectIfEmpty_when_iocLimitOrderAndEmptyBook` | (Rule IOC-2 note) | REJECT_IF_EMPTY applies only to market orders; IOC limit with empty book gets NEW + CANCELLED |
| `should_emitRejectedWithoutNew_when_fokMarketEmptyBookRejectIfEmptyMode` | AC-FOK-06 | FOK + REJECT_IF_EMPTY; empty book; REJECTED; dry run not reached |
| `should_cancelNotReject_when_fokDryRunFailsWithNonEmptyBook` | AC-FOK-15 | REJECT_IF_EMPTY; non-empty book; dry run fails; CANCELLED emitted (not REJECTED); REJECT_IF_EMPTY boundary is empty-book only |
| `should_proceedToDryRun_when_fokMarketNonEmptyBookRejectIfEmptyMode` | (Rule FOK-3) | REJECT_IF_EMPTY; book has orders; pre-check passes; dry run proceeds |

### `IocFokReportSequenceTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("unit")`

Verifies that the exact event sequence (type, cumQty, leavesQty, ordStatus) matches the tables in Rule IOC-5 and Rule FOK-2 for each distinct outcome path.

| Method | Description |
|--------|-------------|
| `should_emitOnlyRejected_when_iocRejectIfEmptyPath` | Outcome: REJECT_IF_EMPTY → exactly one event: REJECTED; OrdStatus=Rejected |
| `should_emitNewThenCancelled_when_iocZeroFillsPath` | Outcome: zero fills → NEW (OrdStatus=New), CANCELLED (cumQty=0, leavesQty=originalQty, OrdStatus=Cancelled) |
| `should_emitNewFillsCancelled_when_iocPartialFillPath` | Outcome: partial fill → NEW, one or more PARTIAL_FILL events, CANCELLED (cumQty=filled, leavesQty=residual) |
| `should_emitNewFillsFilled_when_iocFullFillPath` | Outcome: fully filled → NEW, fill(s), FILL (no CANCELLED) |
| `should_emitOnlyRejected_when_fokRejectIfEmptyPath` | Outcome: REJECT_IF_EMPTY → exactly one event: REJECTED; no NEW |
| `should_emitNewThenCancelled_when_fokDryRunFailPath` | Outcome: dry run fails → NEW, CANCELLED (cumQty=0, leavesQty=originalQty) |
| `should_emitNewFillsFilled_when_fokDryRunPassPath` | Outcome: dry run passes → NEW, fill(s), FILL (no CANCELLED) |
| `should_notEmitPartialFillThenCancelled_when_fokPath` | Invariant: FOK never produces a partial-fill-then-cancel sequence |
| `should_emitCancelledWithCorrectCumQtyAndLeavesQty_when_iocResidualCancelled` | Residual CANCELLED event carries cumQty = total filled during sweep and leavesQty = original qty - cumQty |

---

## Integration Tests

### `IocFokOrderIntegrationTest`

Package: `com.soliscode.market.matching`
Tag: `@Tag("integration")`

Wires a full `InstrumentProcessor` → `OrderManager` → `ClobMatchingEngine` pipeline using `InProcessTransport` (Topology A). Does not start Spring context; constructs components manually. Validates end-to-end event routing through the `SpscArrayQueue`.

| Method | Description |
|--------|-------------|
| `should_routeIocFillAndCancelEventsToSpscQueue` | IOC partial fill; verify both FILL and CANCELLED events arrive in the per-session SPSC queue |
| `should_routeFokDryRunFailCancelledEventToSpscQueue` | FOK dry run fails; CANCELLED arrives in SPSC queue; no fill events present |
| `should_routeFokFilledEventsToSpscQueue_when_dryRunPasses` | FOK with sufficient liquidity; fill events arrive in SPSC; no CANCELLED |
| `should_cancelSmpRestingOrdersAndFillOthers_when_fokSmpCancelResting` | FOK + SMP=CANCEL_RESTING; CANCELLED events for same-account orders and FILL for the FOK emitted |
| `should_notEmitBookChanged_when_fokDryRunFails` | FOK dry run fails; `BookChanged` is not emitted because no book mutation occurred |
| `should_emitBookChanged_when_iocFillConsumesLevel` | IOC fills a level; `BookChanged` event emitted after the sweep |

---

## Performance Tests (JMH)

### `IocFokMatchingBenchmark`

Package: `com.soliscode.market.matching.bench`
Location: `market-matching/src/jmh/java/`
Run after `mvn package`: `java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10`

#### Benchmark methods

| Method | Mode | Description | Target |
|--------|------|-------------|--------|
| `iocLimitSweepSingleLevel` | `AverageTime` | IOC limit buy sweeping a single-level ask book, steady-state warm book | ≤ 500 ns/op |
| `iocMarketSweepMultiLevel` | `AverageTime` | IOC market buy sweeping 10 ask levels, book rebuilt each invocation from pre-allocated pool | ≤ 1,000 ns/op |
| `fokDryRunPassSingleLevel` | `AverageTime` | FOK dry-run (`computeFillableQty()`) over a single-level book, dry run passes | ≤ 300 ns/op |
| `fokDryRunPlusLiveSweep` | `AverageTime` | FOK round-trip: dry run then live sweep, single level | ≤ 800 ns/op |
| `fokDryRunFailEarlyExit` | `AverageTime` | FOK dry run with empty book — early exit path; measures overhead of the REJECT_IF_EMPTY check and zero-traversal path | ≤ 100 ns/op |
| `fokDryRunMultiLevel10` | `AverageTime` | FOK dry run over 10 levels, fills summed across levels | ≤ 600 ns/op |
| `fokSmpCancelRestingDryRun` | `AverageTime` | FOK dry run with CANCEL_RESTING; scratch array populated and reset | ≤ 400 ns/op |

#### Allocation verification

Each benchmark method is annotated with `@BenchmarkMode` and wrapped in a Blackhole to prevent dead-code elimination. After the warm-up phase, the benchmark asserts (via Blackhole sampling) that no heap allocations are produced per invocation on the matching thread path.

The benchmark harness pre-allocates the `OrderBook`, `OrderEntryPool`, `OrderStatePool`, and the `fokCancelRestingScratch` array before the measurement phase. The book is repopulated between iterations using pre-allocated `OrderEntry` objects obtained from the pool, consistent with the production allocation contract.

Throughput target: `iocLimitSweepSingleLevel` throughput mode should sustain ≥ 10,000 ops/ms, consistent with NFR N-02 (≥ 10,000 matched orders/second per instrument).

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) |
|-------|------------|----------------|
| AC-IOC-01 | `IocOrderTest` | `should_emitNewThenFilled_when_iocLimitFullyCrossesSufficientResting` |
| AC-IOC-02 | `IocOrderTest`, `IocFokReportSequenceTest` | `should_emitNewThenFillsThenCancelled_when_iocLimitPartiallyFills`, `should_emitNewFillsCancelled_when_iocPartialFillPath` |
| AC-IOC-03 | `IocOrderTest` | `should_emitNewThenCancelledWithZeroFills_when_iocLimitNonMarketable` |
| AC-IOC-04 | `IocOrderTest` | `should_emitNewThenFilled_when_iocMarketFullyCrosses` |
| AC-IOC-05 | `IocOrderTest`, `IocFokNoLiquidityModeTest` | `should_emitNewThenCancelled_when_iocMarketEmptyBookCancelMode`, `should_cancelResidual_when_iocMarketEmptyBookCancelMode` |
| AC-IOC-06 | `IocOrderTest`, `IocFokNoLiquidityModeTest`, `IocFokReportSequenceTest` | `should_emitRejectedOnly_when_iocMarketEmptyBookRejectIfEmptyMode`, `should_emitRejectedWithoutNew_when_iocMarketEmptyBookRejectIfEmptyMode`, `should_emitOnlyRejected_when_iocRejectIfEmptyPath` |
| AC-IOC-07 | `IocOrderTest`, `IocFokNoLiquidityModeTest` | `should_cancelResidual_when_iocMarketHoldModeConfigured`, `should_cancelResidualNotHold_when_iocMarketHoldModeConfigured` |
| AC-IOC-08 | `IocOrderTest` | `should_emitFillsThenCancelled_when_iocMarketBooksExhaustedMidSweep` |
| AC-IOC-09 | `IocOrderTest`, `IocFokSmpTest` | `should_cancelOnSmpAggressive_when_sameAccountRestingFirst`, `should_cancelIocAtSmpPoint_when_smpAggressiveAndSameAccountFirst` |
| AC-IOC-10 | `IocOrderTest`, `IocFokSmpTest` | `should_keepPriorFillAndCancelOnSmpAggressive_when_sameAccountRestingEncounteredAfterFill`, `should_keepPriorFill_when_smpAggressiveFiresAfterNonSmpFill` |
| AC-FOK-01 | `FokOrderTest`, `IocFokReportSequenceTest` | `should_emitNewThenFilled_when_fokLimitDryRunPassesExactLiquidity`, `should_emitNewFillsFilled_when_fokDryRunPassPath` |
| AC-FOK-02 | `FokOrderTest`, `IocFokReportSequenceTest` | `should_emitNewThenCancelled_when_fokLimitDryRunFailsInsufficientQty`, `should_emitNewThenCancelled_when_fokDryRunFailPath` |
| AC-FOK-03 | `FokOrderTest`, `FokDryRunTest` | `should_emitCancelled_when_fokLimitDryRunFailsDueToPriceFilter`, `should_excludeOutOfRangeLevels_when_limitPriceFilterActive` |
| AC-FOK-04 | `FokOrderTest` | `should_emitNewThenFilled_when_fokMarketDryRunPassesSufficientLiquidity` |
| AC-FOK-05 | `FokOrderTest` | `should_emitNewThenCancelled_when_fokMarketDryRunFailsInsufficientLiquidity` |
| AC-FOK-06 | `FokOrderTest`, `IocFokNoLiquidityModeTest`, `IocFokReportSequenceTest` | `should_emitRejectedOnly_when_fokMarketEmptyBookRejectIfEmptyMode`, `should_emitRejectedWithoutNew_when_fokMarketEmptyBookRejectIfEmptyMode`, `should_emitOnlyRejected_when_fokRejectIfEmptyPath` |
| AC-FOK-07 | `IocFokSmpTest`, `FokScratchArrayTest`, `IocFokOrderIntegrationTest` | `should_excludeSameAccountFromFillableQty_when_smpCancelResting`, `should_populateScratchWithSameAccountOrderIds_when_smpCancelRestingDuringDryRun`, `should_cancelSmpRestingOrdersAndFillOthers_when_fokSmpCancelResting` |
| AC-FOK-08 | `IocFokSmpTest` | `should_failDryRun_when_smpCancelRestingExcludesOnlyLiquidity` |
| AC-FOK-09 | `IocFokSmpTest`, `FokScratchArrayTest` | `should_failDryRunImmediately_when_smpAggressiveAndSameAccountFound`, `should_notPopulateScratch_when_smpModeIsNotCancelResting` |
| AC-FOK-10 | `IocFokCollarTest` | `should_passDryRun_when_inBandFillableQtyMeetsOrderQty` |
| AC-FOK-11 | `IocFokCollarTest` | `should_failDryRun_when_inBandFillableQtyBelowOrderQty` |
| AC-FOK-12 | `StopIocFokRejectionTest` | `should_rejectWithOrdRejReason0_when_stopIocOrderSubmitted` |
| AC-FOK-13 | `StopIocFokRejectionTest` | `should_rejectWithOrdRejReason0_when_stopFokOrderSubmitted` |
| AC-FOK-14 | `IocFokCancelReplaceTest` | `should_returnOrderCancelReject_when_cancelReplaceArrivesForTerminalIocOrder`, `should_returnOrderCancelReject_when_cancelReplaceArrivesForTerminalFokOrder` |
| AC-FOK-15 | `FokOrderTest`, `IocFokNoLiquidityModeTest` | `should_emitNewThenCancelled_when_fokNonEmptyBookButDryRunFails`, `should_cancelNotReject_when_fokDryRunFailsWithNonEmptyBook` |

---

## Session Layer Unit Tests

### `StopIocFokRejectionTest`

Package: `com.soliscode.market.session`
Tag: `@Tag("unit")`

Targets `FIXTranslator.translateNewOrder()`. All tests use `FIXTranslatorHarness` with a mocked `OrderContextStore` and mocked `PreTradeValidator`. The mock `PreTradeValidator` is configured to pass (should never be reached on the rejection path).

| Method | AC | Description |
|--------|----|-------------|
| `should_rejectWithOrdRejReason0_when_stopIocOrderSubmitted` | AC-FOK-12 | OrdType=3 (Stop), TIF=3 (IOC); REJECTED ExecutionReport returned; OrdRejReason=0; no MatchingCommand captured |
| `should_rejectWithOrdRejReason0_when_stopFokOrderSubmitted` | AC-FOK-13 | OrdType=3 (Stop), TIF=4 (FOK); REJECTED ExecutionReport returned; OrdRejReason=0; no MatchingCommand captured |
| `should_rejectWithOrdRejReason0_when_stopLimitIocOrderSubmitted` | AC-FOK-12 | OrdType=4 (StopLimit), TIF=3 (IOC); REJECTED returned |
| `should_rejectWithOrdRejReason0_when_stopLimitFokOrderSubmitted` | AC-FOK-13 | OrdType=4 (StopLimit), TIF=4 (FOK); REJECTED returned |
| `should_notStoreOrderContext_when_stopIocRejected` | AC-FOK-12 | `OrderContextStore.put()` not called; no context created for a rejected order |
| `should_notForwardMatchingCommand_when_stopIocRejected` | AC-FOK-12 | `MatchingCommand` sink is null / not invoked |
| `should_notFirePreTradeValidator_when_stopIocRejected` | AC-FOK-12 | Guard fires before `PreTradeValidator`; validator mock `validate()` not called |
| `should_allowLimitIocOrders_when_notStopCombination` | (boundary) | OrdType=2 (Limit), TIF=3 (IOC); guard does not fire; command forwarded normally |
| `should_allowMarketFokOrders_when_notStopCombination` | (boundary) | OrdType=1 (Market), TIF=4 (FOK); guard does not fire; command forwarded normally |

### `IocFokCancelReplaceTest`

Package: `com.soliscode.market.session`
Tag: `@Tag("unit")`

Targets `FIXTranslator.translateCancelReplace()`. Verifies the existing terminal-state guard covers IOC/FOK.

| Method | AC | Description |
|--------|----|-------------|
| `should_returnOrderCancelReject_when_cancelReplaceArrivesForTerminalIocOrder` | AC-FOK-14 | `OrderContext.status` = CANCELLED (IOC resolved); `isTerminal()` returns true; `OrderCancelReject (CxlRejReason=0)` returned |
| `should_returnOrderCancelReject_when_cancelReplaceArrivesForTerminalFokOrder` | AC-FOK-14 | `OrderContext.status` = CANCELLED (FOK resolved); same response |
| `should_returnOrderCancelReject_when_cancelReplaceArrivesForFilledFokOrder` | AC-FOK-14 | `OrderContext.status` = FILLED; same terminal guard; `CxlRejReason=0` |
| `should_includeTooLateToCancelText_when_terminalIocCancelReplace` | (detail) | Response message text is "Too Late to Cancel" |

---

## Test Configuration

### JUnit Tags

| Tag | Purpose | Typical execution |
|-----|---------|-------------------|
| `@Tag("unit")` | Pure unit tests; no Spring context, no I/O, no network | `mvn test` (default; all tags included) |
| `@Tag("integration")` | Multi-component wiring tests; no Spring context but full pipeline | `mvn test` (default) |
| `@Tag("slow")` | Any test with non-trivial setup time (book with many levels) | Excluded from quick local runs via Surefire config |

To run only unit tests:
```
mvn test -Dgroups=unit
```

To exclude slow tests:
```
mvn test -DexcludedGroups=slow
```

### Test Scope and Module Placement

| Test class | Maven module | Test source root |
|------------|-------------|-----------------|
| `IocOrderTest`, `FokOrderTest`, `FokDryRunTest`, `FokScratchArrayTest`, `IocFokSmpTest`, `IocFokCollarTest`, `IocFokNoLiquidityModeTest`, `IocFokReportSequenceTest`, `IocFokAllocationTest` | `market-matching` | `src/test/java` |
| `IocFokOrderIntegrationTest` | `market-matching` | `src/test/java` |
| `IocFokMatchingBenchmark` | `market-matching` | `src/jmh/java` |
| `StopIocFokRejectionTest`, `IocFokCancelReplaceTest` | `market-session` | `src/test/java` |

### Mocking Policy

| Component | Strategy | Rationale |
|-----------|----------|-----------|
| `ClobMatchingEngine` | Real implementation | The feature's core logic lives here; mocking it would not test the actual behaviour |
| `OrderBook` | Real implementation (via `OrderBookFixture`) | Book state mutation is central to sweep correctness |
| `OrderStatePool` / `OrderEntryPool` | Real implementations, sized for test scenarios | Ensures allocation-free contract holds in tests |
| `Transport` / `SpscArrayQueue` | Real `SpscArrayQueue` in integration tests; not used in unit tests | Unit tests collect events directly from the result list returned by `OrderManager.process()` |
| `PreTradeValidator` | Mockito mock (configured to pass) in session-layer tests | Session-layer tests focus on the FIXTranslator guard logic; pre-trade rules are out of scope |
| `OrderContextStore` | Mockito mock in session-layer tests | OrderContextStore backed by Chronicle Queue in production; Mockito stub sufficient for guard path |
| `LastTradePriceCache` | Real implementation (single entry) in collar tests | Collar reference price must be readable; mock would require fragile argument capture |

### No-Spring Rule

All unit and integration tests in `market-matching` and `market-session` must not start a Spring `ApplicationContext`. These modules are annotation-free by design (constitution Layer Isolation Laws). Tests construct all dependencies manually through the harness fixtures described above.

---

## Gaps and Risks

| Gap / Risk | Severity | Notes |
|------------|----------|-------|
| `computeFillableQty()` is a private method on `ClobMatchingEngine` | Low | `FokDryRunTest` accesses it through `MatchingEngineHarness` which calls it via package-private visibility or through a test-scoped subclass hook. If the method is private (not package-private), the harness may need to use reflection or a thin package-private accessor method added for test purposes only. Prefer package-private over reflection. |
| Collar reference price consistency between dry-run and live sweep (Rule FOK-4, BEST_OPPOSITE) | Medium | The design states that BEST_OPPOSITE shifts permissively during the live sweep, so no dry-run approval can be revoked. This invariant is asserted in `IocFokCollarTest.should_haltIocSweepIfCollarBreached_when_bestOppositeReference` but requires careful book construction — the test must verify the live sweep never retroactively fails a fill that the dry run approved. |
| Allocation-free verification in `IocFokAllocationTest` | Medium | Java has no standard in-process allocation counter. The test can use `ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()` deltas or a dedicated `AllocationInstrumenter` (from Google's `java-allocation-instrumenter` library). JMH's `@Measurement` with `GC.runFinalization` hints and profilers (`-prof gc`) are preferred in the benchmark. For the unit test, a simpler approach is to run the hot path N times and assert that GC collection count does not increase. Document this limitation in the test class Javadoc. |
| FOK + collar + CANCEL_RESTING combination | Low | This three-way interaction (collar filter + SMP scratch + live sweep cancels) is covered only indirectly by `IocFokCollarTest` and `IocFokSmpTest` separately. A dedicated combinatorial test covering all three active simultaneously may be warranted. Consider adding `should_passDryRun_when_collarAndSmpCancelRestingBothActive` to `FokDryRunTest` in a future iteration. |
| `fokCancelRestingScratch` maximum length assumption | Low | The scratch array is sized to `order-state-pool-size`, which is the upper bound on all resting orders across all instruments on one matching thread. The test in `FokScratchArrayTest.should_notOverflowScratch_when_restingOrdersAtMaxPoolSize` validates this boundary, but the test must construct a book with `N = pool-size` same-account resting orders, which may be slow. Tag this test with `@Tag("slow")` and use a reduced pool size (e.g., 64) for the boundary check to keep test runtime bounded. |
| Session-layer tests depend on QuickFIX/J `Message` API | Low | `StopIocFokRejectionTest` and `IocFokCancelReplaceTest` require constructing QFJ `NewOrderSingle` and `OrderCancelReplaceRequest` FIX messages directly. Ensure `quickfixj-core` is on the test classpath of `market-session`. QuickFIX/J is an expected transitive dependency; no new test-scope dependency should be required. |
