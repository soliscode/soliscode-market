# Test Design: Feature 018 — Pre-Trade Risk Limits

> Source: docs/system-design/features/018-pre-trade-risk-limits/requirements.md,
> docs/system-design/features/018-pre-trade-risk-limits/design.md,
> docs/tech-design/features/018-pre-trade-risk-limits.md,
> docs/tech-design/reference/java-conventions.md,
> docs/tech-design/reference/build-and-test.md,
> docs/tech-design/reference/framework-patterns.md,
> docs/system-design/system/constitution.md
>
> Test framework: JUnit 5 + AssertJ + Mockito (integration tests only) + JMH
>
> Module under test: `market-session`

---

## 1. Decisions

The following design choices were pre-decided before this document was authored. They are recorded here for traceability.

| # | Decision | Rationale |
|---|----------|-----------|
| 1 | **Concurrency test strategy for `PositionStore`/`DailyVolumeStore` → Barrier-based stress test using `CyclicBarrier` + `CountDownLatch` with a shared reusable `ContentionCoordinator` test utility class** (in the test infrastructure package) that encapsulates barrier setup, thread launching, and latch-await pattern — reusable across all concurrency tests in the project. | A barrier-based approach gives deterministic start synchronization (all threads begin at the same logical instant) without relying on timing or `Thread.sleep`. The shared `ContentionCoordinator` utility class prevents copy-pasting the barrier/latch boilerplate across every concurrency test in the project. It is annotation-free, JUnit 5–compatible, and makes the contention scenario explicit in each test body. |
| 2 | **`LimitResolver` test scope → Unit tests with real hand-constructed registry instances (`FirmRegistry`, `ParticipantRegistry`, `InstrumentRegistry`, `AccountRiskConfigRegistry` built directly using constructors with minimal in-memory state); no Mockito for `LimitResolver` tests; annotation-free and in-process.** | The five-level resolution chain is pure logic with no I/O. Real registry objects constructed from in-memory data are simpler to reason about than mocks because they exercise the actual map lookup paths. Mockito stubs for registries would only test that the resolver calls the right method, not that the chain terminates correctly. Annotation-free tests keep `LimitResolver` aligned with the module's no-Spring constraint. |
| 3 | **`RELOAD_RISK_CONFIG` atomicity test approach → Integration test using H2 in-memory database: `RiskConfigReloaderIntegrationTest` creates an H2 `DataSource`, inserts initial firm limits, calls `reload()`, updates H2, calls `reload()` again, verifies `FirmRegistry` reflects the new limits and `LimitResolver` returns the updated value.** | A real H2 database exercises the actual JDBC upsert and `StampedLock` reload path without requiring PostgreSQL in CI. H2 supports `ON CONFLICT DO UPDATE` syntax used by the persister upserts, making the test behaviorally equivalent to the production JDBC path for limit reload. |
| 4 | **`RiskAccumulatorPersister` dropped-write test granularity → Construct `RiskAccumulatorPersister` with `writeBufferSize=1` and do not start the flush thread; fill the queue, call `enqueuePositionWrite()` again (drop), assert `countersManager.getCounterValue(droppedWritesSlot) == 1` — completely deterministic, no threading, no timing dependency.** | With `writeBufferSize=1` and the flush thread not started, the queue stays full after the first enqueue. The second enqueue is guaranteed to drop. No `sleep`, no `poll`, no race. The Agrona counter is read immediately after. This approach is fully deterministic and fast, avoiding flaky timing-dependent assertions. |
| 5 | **`OpenOrderTracker` warm-start test decomposition → Integration test using real `OrderContextStore` backed by an in-memory `HashMap`; insert entries, call `allOpenOrders()`, then call `initializeFromOrderContextStore()`; asserts correctness of the contract between the two classes without Chronicle Queue.** | The `OrderContextStore` → `OpenOrderTracker` initialization contract involves real data traversal, not just method-call dispatch. Using a real `OrderContextStore` backed by a `HashMap` (in-memory, no Chronicle Queue) makes the test fast, in-process, and deterministic while still exercising the actual initialization logic. Chronicle Queue is not needed for this unit-level contract test. |
| 6 | **`LimitType` × `LimitResolver` coverage strategy → Representative subset — test all 5 precedence levels + 2 sentinels using one representative `LimitType` (`MAX_NET_LONG_POSITION`); add one field-dispatch smoke test per remaining 7 `LimitType` values at the account level; keeps `LimitResolverTest` to ~25 focused methods.** | Testing all 8 `LimitType` values × 5 precedence levels × 2 sentinels would produce 80+ test methods with high duplication. The precedence logic is identical across limit types (all branch on the same registry lookup chain). One `LimitType` exercised at every level proves the chain. Smoke tests for remaining types prove the field-dispatch mapping is correct without duplicating the precedence coverage. |

---

## 2. Test Class Inventory

All production test classes live in `com.soliscode.market.session` under `market-session/src/test/java/`.
All test infrastructure (fixtures, utilities) lives in `com.soliscode.market.session.testinfra`.

| Class | Category | Purpose |
|-------|----------|---------|
| `ContentionCoordinator` | Test infrastructure | Reusable barrier/latch harness for multi-thread contention tests |
| `RiskFixtures` | Test infrastructure | Static factory methods for registries and config objects used across risk tests |
| `PositionStoreTest` | Unit | `PositionStore.onFill()`, `reset()`, long/short side routing, net/gross derivation |
| `PositionStoreConcurrencyTest` | Concurrency | Concurrent fills from two threads on same `(accountId, instrumentId)` produce correct totals |
| `FirmPositionStoreTest` | Unit | `FirmPositionStore.onFill()`, firm-level aggregation, guard for `firmId=0` |
| `DailyVolumeStoreTest` | Unit | `DailyVolumeStore.onFill()`, `resetAll()`, `reset()`, notional accumulation |
| `DailyVolumeStoreConcurrencyTest` | Concurrency | Concurrent fills and `resetAll()` on shared record produce correct (not split) outcome |
| `FirmDailyVolumeStoreTest` | Unit | `FirmDailyVolumeStore.onFill()`, `resetAll()`, firm-level aggregation |
| `OpenOrderTrackerTest` | Unit | `tryAddOrder()`, `onFill()` partial and full, `removeOrder()`, `restingCount`, `restingNotional` |
| `OpenOrderTrackerLifecycleTest` | Unit | Phase 5.1: end-to-end add → terminal release across FILL, CANCEL, and REJECT paths; mixed lifecycle reuse of capacity; rejected `tryAddOrder` does not consume exposure |
| `OpenOrderTrackerInitTest` | Integration | `initializeFromOrderContextStore()` with real `OrderContextStore` (HashMap-backed) |
| `LimitResolverTest` | Unit | Five-level precedence chain (all levels) + 7 `LimitType` smoke tests, sentinel values |
| `RiskAccumulatorPersisterTest` | Unit | Dropped-write counter when buffer full (`writeBufferSize=1`, flush thread not started) |
| `RiskConfigReloaderTest` | Unit | YAML-source `reload()` returns error; reload result summary |
| `RiskConfigReloaderIntegrationTest` | Integration | H2-backed atomicity: initial limits → `reload()` → updated limits → `LimitResolver` returns new value |
| `RiskStartupValidatorTest` | Unit | Negative limit values fail startup; asymmetric / gross warnings |
| `RiskAdminCommandHandlerTest` | Unit | In-memory position reset, daily volume reset; Topology A YAML-source error behavior |
| `PreTradeValidatorRiskLimitsTest` | Unit | `risk.limit.breach` counter incremented on steps 23–26 rejections |
| `PreTradeValidatorLimitResolverIntegrationTest` | Unit | `PreTradeValidator` + `LimitResolver` + real stores: per-instrument override vs. global, account-level precedence |
| `FirmOpenOrderTrackerTest` | Unit | Cross-session firm aggregation, `initializeFromOrderContextStore()` |
| `FirmOpenOrderTrackerCancelReplaceTest` | Unit | Phase 5.1: replace delta up/down within limit, breach rollback (running sum unchanged on rejected replace), cancel-after-replace releases post-replace notional, interleaved replace + cancel across multiple firm orders |
| `AccountRegistryEffectiveAccountIdTest` | Unit | FIX Account tag 1 present → `getOrAssign()`; absent → `defaultAccountId()` |
| `RiskMetricsReporterTest` | Unit | `report()` reads `PositionStore` and writes Agrona counter slots |
| `DailyVolumeResetIntegrationTest` | Integration | `TradingScheduler.marketOpen()` → `DailyVolumeStore.resetAll()` and `FirmDailyVolumeStore.resetAll()` |
| `PositionWarmStartIntegrationTest` | Integration | H2-backed `PositionLoader.loadInto()` from `market_positions` table |
| `DailyVolumeWarmStartIntegrationTest` | Integration | H2-backed `DailyVolumeLoader.loadInto()` filters by `trading_date` |
| `PreTradeValidatorRiskBenchmark` | Performance (JMH) | Hot-path throughput of full `PreTradeValidator.validate()` including risk limit checks |

---

## 3. Test Infrastructure

### 3.1 `ContentionCoordinator`

**Package:** `com.soliscode.market.session.testinfra`

**Purpose:** Reusable utility class that encapsulates the `CyclicBarrier` + `CountDownLatch` pattern for multi-thread contention tests. Ensures all participating threads begin work at the same logical instant. Reusable across all concurrency tests in the project.

**API:**

```java
package com.soliscode.market.session.testinfra;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Barrier-based concurrency test harness.
 *
 * Usage pattern:
 *   ContentionCoordinator cc = new ContentionCoordinator(threadCount);
 *   for (int i = 0; i < threadCount; i++) {
 *       cc.addTask(() -> {
 *           cc.awaitBarrier();   // all threads rendezvous here
 *           doWork();
 *           cc.countDown();
 *       });
 *   }
 *   cc.run(5, TimeUnit.SECONDS);  // starts all tasks; waits for completion
 *   // inspect shared state after run()
 */
public final class ContentionCoordinator {

    private final int threadCount;
    private final CyclicBarrier barrier;
    private final CountDownLatch done;
    private final List<Runnable> tasks;
    private final List<Throwable> errors;

    /**
     * Constructs a coordinator for {@code threadCount} participant threads.
     * The barrier is set to {@code threadCount} parties (all threads synchronize together).
     */
    public ContentionCoordinator(int threadCount) { ... }

    /**
     * Registers a task to run on one participant thread.
     * The task body should call {@link #awaitBarrier()} before performing shared-state writes,
     * and {@link #countDown()} when done.
     * Tasks registered after {@link #run} is called are not executed.
     */
    public ContentionCoordinator addTask(Runnable task) { ... }

    /**
     * Blocks until all {@code threadCount} threads have called {@code awaitBarrier()},
     * then releases all threads simultaneously.
     * Wraps {@link CyclicBarrier#await()} — rethrows as {@link RuntimeException}.
     */
    public void awaitBarrier() { ... }

    /**
     * Decrements the completion latch. Each task must call this exactly once when finished.
     */
    public void countDown() { ... }

    /**
     * Starts all registered tasks on a fixed-size thread pool, waits up to {@code timeout} for
     * all tasks to call {@link #countDown()}, then shuts down the pool.
     *
     * @throws AssertionError if any task threw an exception or if the latch times out.
     */
    public void run(long timeout, TimeUnit unit) { ... }

    /**
     * Returns all exceptions thrown by tasks (empty if all tasks completed normally).
     * Useful for asserting no errors after {@link #run}.
     */
    public List<Throwable> errors() { ... }
}
```

**Usage contract:**

- Each task must call `awaitBarrier()` exactly once before performing the contended work.
- Each task must call `countDown()` exactly once when it has finished all assertions.
- The number of tasks added via `addTask()` must equal `threadCount`; `run()` will deadlock on the barrier otherwise.
- `run()` is a blocking call; it does not return until all tasks have called `countDown()` or the timeout expires.
- After `run()` returns, the shared state under test may be inspected on the calling (test) thread without any additional synchronization.
- `ContentionCoordinator` is not reusable across multiple `run()` calls (barrier/latch are one-shot).

---

### 3.2 `RiskFixtures`

**Package:** `com.soliscode.market.session.testinfra`

Static factory methods for constructing registry and config objects used throughout risk tests. All returned objects are pre-wired with minimal in-memory state; no Spring context, no external dependencies.

```java
public final class RiskFixtures {

    /** Returns a RiskConfig with all limits absent (-1L). */
    public static RiskConfig noLimits() { ... }

    /** Returns a RiskConfig with the specified global limits. */
    public static RiskConfig globalLimits(
        long maxNetLong, long maxNetShort, long maxGross,
        long maxDailyQty, long maxDailyNotional,
        long maxOpenExposure, long maxFirmOpenExposure, long maxOrderNotional) { ... }

    /**
     * Returns a FirmRegistry with one firm (firmId=1) populated with the given risk limits.
     * runtimeReloadEnabled=true (StampedLock active).
     */
    public static FirmRegistry singleFirmRegistry(int firmId, long maxNetLong,
        long maxNetShort, long maxGross, long maxDailyQty, long maxDailyNotional) { ... }

    /** Returns an empty FirmRegistry (no firms configured). */
    public static FirmRegistry emptyFirmRegistry() { ... }

    /**
     * Returns a ParticipantRegistry with one participant mapped to the given identities.
     */
    public static ParticipantRegistry singleParticipantRegistry(
        String senderCompId, int participantId, int firmId, int defaultAccountId,
        Long maxNetLong, Long maxNetShort, Long maxGross, Long maxDailyQty, Long maxDailyNotional,
        Long maxOpenExposure, Long maxOrderNotional) { ... }

    /** Returns an InstrumentRegistry with one instrument with no per-instrument risk overrides. */
    public static InstrumentRegistry instrumentRegistryNoRisk(int instrumentId) { ... }

    /**
     * Returns an InstrumentRegistry with one instrument with the specified per-instrument risk overrides.
     * A value of -1L means "not configured at instrument level" (inherits).
     * A value of 0L means "explicitly no limit for this instrument".
     */
    public static InstrumentRegistry instrumentRegistryWithRisk(int instrumentId,
        long maxNetLong, long maxNetShort, long maxGross,
        long maxDailyQty, long maxDailyNotional, long maxOpenExposure) { ... }

    /** Returns an AccountRiskConfigRegistry with one account override. */
    public static AccountRiskConfigRegistry singleAccountRegistry(int accountId,
        Long maxNetLong, Long maxNetShort, Long maxGross,
        Long maxDailyQty, Long maxDailyNotional, Long maxOpenExposure, Long maxOrderNotional) { ... }

    /** Returns an empty AccountRiskConfigRegistry (no account overrides). */
    public static AccountRiskConfigRegistry emptyAccountRegistry() { ... }
}
```

---

## 4. Unit Tests

### 4.1 `PositionStoreTest`

**Package:** `com.soliscode.market.session`
**Focus:** `PositionStore.onFill()`, `reset()`, `getOrCreate()`. No threading.

| Method | Validates | AC |
|--------|-----------|----|
| `onFill_buyFill_incrementsLongQty` | `onFill(side=BUY, fillQty=100)` → `longQty == 100`, `shortQty == 0` | AC-018-03 |
| `onFill_sellFill_incrementsShortQty` | `onFill(side=SELL, fillQty=50)` → `longQty == 0`, `shortQty == 50` | AC-018-03 |
| `onFill_partialFill_accumulatesCorrectly` | Two partial fills (BUY 30, BUY 70) → `longQty == 100` | AC-018-01 |
| `onFill_fullFill_countsSameAsPartial` | One full fill of 100 vs. two partials of 50 → same `longQty` | AC-018-01 |
| `onFill_doesNotIncrementOnResting` | No `onFill()` call unless explicitly invoked — `longQty` remains zero | AC-018-02 |
| `netQty_isBuyMinusSell` | 100 buys, 60 sells → `longQty - shortQty == 40` | AC-018-04 |
| `netQty_isNegativeWhenNetShort` | 30 buys, 80 sells → `longQty - shortQty == -50` | AC-018-04 |
| `grossQty_isBuyPlusSell` | 100 buys, 60 sells → `longQty + shortQty == 160` | AC-018-04 |
| `reset_setsSpecifiedValues` | After 10 fills, `reset(accountId, instrumentId, 5, 3)` → `longQty==5`, `shortQty==3` | AC-018-21 |
| `reset_toZero_clearsAccumulator` | After fills, `reset(accountId, instrumentId, 0, 0)` → `longQty==0`, `shortQty==0` | AC-018-21 |
| `differentInstrumentIds_maintainSeparateRecords` | Fill on `(acct=1, instr=1)` and `(acct=1, instr=2)` → independent records | — |
| `differentAccountIds_maintainSeparateRecords` | Fill on `(acct=1, instr=1)` and `(acct=2, instr=1)` → independent records | AC-018-35 |
| `topologyA_storeStartsEmpty` | Newly constructed `PositionStore` → `getOrCreate().longQty==0` | AC-018-27 |

---

### 4.2 `PositionStoreConcurrencyTest`

**Package:** `com.soliscode.market.session`
**Focus:** Per-record locking under contention. Uses `ContentionCoordinator`.

| Method | Validates | AC |
|--------|-----------|----|
| `concurrentBuyFills_fromTwoThreads_sumCorrectly` | Two threads each call `onFill(BUY, 1000)` simultaneously; after both finish, `longQty == 2000` | AC-018-26 |
| `concurrentSellFills_fromTwoThreads_sumCorrectly` | Two threads each call `onFill(SELL, 500)`; after both finish, `shortQty == 1000` | AC-018-26 |
| `concurrentMixedFills_sumCorrectly` | Thread A: 1000 BUY fills of 1 each; Thread B: 1000 SELL fills of 1 each; final `longQty==1000`, `shortQty==1000` | AC-018-26 |
| `concurrentFills_noRecordCorruption` | Runs 10 iterations of two-thread stress; all iterations produce correct totals | AC-018-26 |

**Setup pattern using `ContentionCoordinator`:**

```java
@Test
void concurrentBuyFills_fromTwoThreads_sumCorrectly() throws Exception {
    PositionStore store = new PositionStore();
    int accountId = 1, instrumentId = 1;
    int fillsPerThread = 1000;

    ContentionCoordinator cc = new ContentionCoordinator(2);
    cc.addTask(() -> {
        cc.awaitBarrier();
        for (int i = 0; i < fillsPerThread; i++) {
            store.onFill(accountId, instrumentId, Side.BUY, 1L);
        }
        cc.countDown();
    });
    cc.addTask(() -> {
        cc.awaitBarrier();
        for (int i = 0; i < fillsPerThread; i++) {
            store.onFill(accountId, instrumentId, Side.BUY, 1L);
        }
        cc.countDown();
    });
    cc.run(10, TimeUnit.SECONDS);

    assertThat(cc.errors()).isEmpty();
    PositionRecord record = store.getOrCreate(accountId, instrumentId);
    assertThat(record.longQty).isEqualTo(fillsPerThread * 2L);
}
```

---

### 4.3 `FirmPositionStoreTest`

**Package:** `com.soliscode.market.session`
**Focus:** `FirmPositionStore.onFill()` aggregation and `firmId=0` guard.

| Method | Validates | AC |
|--------|-----------|----|
| `onFill_aggregatesTwoSessions_sameParticipant` | Two fills (BUY 100 each) for the same `(firmId, instrumentId)` → `longQty == 200` | AC-018-05 |
| `onFill_separateFirms_doNotAggregateToEachOther` | Fill for firmId=1 and firmId=2 → records are independent | AC-018-05 |
| `session_withNoFirmId_doesNotUpdateFirmStore` | If caller guards `if (firmId != 0)`, store for `firmId=0` must never be called; assert store is empty | AC-018-06 |
| `reset_clearsFirmRecord` | After fills, `reset(firmId, instrumentId, 0, 0)` → `longQty==0` | AC-018-21 |

---

### 4.4 `DailyVolumeStoreTest`

**Package:** `com.soliscode.market.session`
**Focus:** `DailyVolumeStore.onFill()`, `resetAll()`, `reset()`.

| Method | Validates | AC |
|--------|-----------|----|
| `onFill_accumulatesDailyCumQty` | Two fills of 100 and 200 → `dailyCumQty == 300` | AC-018-01 |
| `onFill_accumulatesDailyCumNotional` | Fill qty=100 at price=50_0000 → `dailyCumNotional == 100 * 50_0000` | AC-018-01 |
| `onFill_doesNotDecrement_onCancel` | Cancel events must not call `onFill()`; store unchanged after cancel sequence | AC-018-02 |
| `resetAll_zerosAllRecords` | After fills on two records, `resetAll()` → both `dailyCumQty==0` and `dailyCumNotional==0` | AC-018-07, AC-018-08 |
| `reset_singleRecord_doesNotAffectOthers` | `reset(accountId=1, instr=1)` leaves `(accountId=2, instr=1)` record unchanged | AC-018-23 |
| `differentKeys_maintainSeparateRecords` | Fills on `(acct=1,instr=1)` and `(acct=1,instr=2)` are independent | — |
| `topologyA_storeStartsEmpty` | Newly constructed store → `getOrCreate().dailyCumQty == 0` | AC-018-27 |

---

### 4.5 `DailyVolumeStoreConcurrencyTest`

**Package:** `com.soliscode.market.session`
**Focus:** Concurrent `onFill()` and `resetAll()` produce atomically-correct (not split) outcomes. Uses `ContentionCoordinator`.

| Method | Validates | AC |
|--------|-----------|----|
| `concurrentFills_sumCorrectly` | Two threads each call `onFill(qty=1, notional=1)` 1000 times; final `dailyCumQty==2000` | AC-018-26 |
| `concurrentFillAndReset_neitherSplitsRecord` | Thread A: `onFill()` in tight loop; Thread B: `resetAll()` once after barrier; after both done, assert `dailyCumQty` is a non-negative, internally consistent value | AC-018-07 |

---

### 4.6 `FirmDailyVolumeStoreTest`

**Package:** `com.soliscode.market.session`
**Focus:** `FirmDailyVolumeStore.onFill()` and `resetAll()`.

| Method | Validates | AC |
|--------|-----------|----|
| `onFill_aggregatesAcrossParticipants_sameInstrument` | Two fills for `(firmId=1, instr=1)` → `dailyCumQty` is their sum | AC-018-09 |
| `resetAll_zerosAllFirmRecords` | After fills on two firm records, `resetAll()` → both zero | AC-018-09 |
| `separateFirms_doNotInterfere` | Fills for firmId=1 and firmId=2 remain in separate records | — |

---

### 4.7 `OpenOrderTrackerTest`

**Package:** `com.soliscode.market.session`
**Focus:** Per-session `OpenOrderTracker` behavior. Single-threaded (per design).

| Method | Validates | AC |
|--------|-----------|----|
| `tryAddOrder_incrementsRestingCount` | `tryAddOrder(orderId=1, notional=10_000)` → `restingCount == 1` | AC-018-12 |
| `tryAddOrder_incrementsRestingNotional` | Add order with notional 50_000 → `restingNotional == 50_000` | AC-018-12 |
| `onFill_fullFill_decrementsRestingCount` | Add, then `onFill(leavesQty=0)` → `restingCount == 0` | AC-018-12 |
| `onFill_fullFill_removesRestingNotional_entirely` | Add notional=50_000, full fill → `restingNotional == 0` | AC-018-12 |
| `onFill_partialFill_reducesNotionalByFillNotional` | Add notional=50_000, partial fill qty=30 price=1000 → `restingNotional == 50_000 - 30_000` | AC-018-13 |
| `onFill_partialFill_doesNotDecrementRestingCount` | Partial fill → `restingCount` still 1 | AC-018-13 |
| `removeOrder_onCancel_removesEntireNotional` | Add `(orderId, notional=100_000)`, `removeOrder(orderId)` → `restingNotional == 0`, `restingCount == 0` | AC-018-14 |
| `removeOrder_onExpiry_removesEntireNotional` | Same as cancel path — `removeOrder()` removes remaining notional | AC-018-14 |
| `multipleOrders_trackIndependently` | Add 3 orders, remove middle → count==2, notional is sum of remaining two | — |
| `onFill_unknownOrderId_skipsUpdate_doesNotThrow` | Fill for orderId not in tracker → no exception, notional unchanged | — |
| `restingNotional_neverGoesNegative_afterPartialFills` | Several partial fills summing to more than original notional → `restingNotional >= 0` (capped at 0 defensively) | — |

---

### 4.8 `OpenOrderTrackerInitTest`

**Package:** `com.soliscode.market.session`
**Category:** Integration (real `OrderContextStore`, no Chronicle Queue)
**Focus:** `OpenOrderTracker.initializeFromOrderContextStore()` contract with a HashMap-backed `OrderContextStore`.

**Setup:** Construct an `OrderContextStore` backed by `new HashMap<>()` (no Chronicle Queue). Insert entries with status `WORKING`, `PARTIALLY_FILLED`, `CANCELLED`, and `FILLED`. Verify `initializeFromOrderContextStore()` includes only `WORKING` and `PARTIALLY_FILLED` entries.

| Method | Validates | AC |
|--------|-----------|----|
| `init_countsWorkingOrders_correctly` | Insert 3 WORKING orders → `restingCount == 3` after init | AC-018-32 |
| `init_countsPartiallyFilledOrders_correctly` | Insert 2 PARTIALLY_FILLED orders → included in count | AC-018-32 |
| `init_excludesCancelledOrders` | Insert 2 CANCELLED orders → `restingCount` does not include them | AC-018-32 |
| `init_excludesFilledOrders` | Insert 2 FILLED orders → excluded from count | AC-018-32 |
| `init_computesRestingNotional_fromPriceTimesLeavesQty` | WORKING order: `price=100_0000`, `leavesQty=50` → `restingNotional += 100_0000 * 50` | AC-018-32 |
| `init_partiallyFilled_usesLeavesQty_notOriginalQty` | PARTIALLY_FILLED order: original qty=100, leavesQty=40, price=200_0000 → adds `40 * 200_0000` | AC-018-32 |
| `init_emptyStore_producesZeroCount` | Empty `OrderContextStore` → `restingCount==0`, `restingNotional==0` | AC-018-32 |
| `init_idempotent_ifCalledTwiceWithSameData` | Calling `initializeFromOrderContextStore()` on an empty tracker twice with same data should not double-count (or throw) | AC-018-32 |

---

### 4.9 `LimitResolverTest`

**Package:** `com.soliscode.market.session`
**Focus:** Five-level precedence chain using `MAX_NET_LONG_POSITION` as the representative `LimitType`; smoke tests for remaining 7 `LimitType` values at account level. All registries constructed in-memory using `RiskFixtures` — no Mockito.

#### 4.9.1 Precedence chain (using `MAX_NET_LONG_POSITION`)

| Method | Validates | AC |
|--------|-----------|----|
| `resolve_returnsAccountLimit_whenAccountLimitConfigured` | Account limit=500; participant=1000; firm=2000; instr=3000; global=4000 → returns 500 | AC-018-18 |
| `resolve_skipsAccount_fallsToParticipant_whenAccountAbsent` | No account limit; participant=1000 configured → returns 1000 | AC-018-18 |
| `resolve_skipsParticipant_fallsToFirm_whenParticipantAbsent` | No account or participant; firm=2000 → returns 2000 | AC-018-18 |
| `resolve_skipsAccount_skipsParticipant_skipsAbsentFirm_returnsInstrument` | Only per-instrument limit=3000 configured → returns 3000 | AC-018-16, AC-018-33 |
| `resolve_returnsGlobal_whenAllHigherLevelsAbsent` | Only global=4000 configured → returns 4000 | AC-018-34 |
| `resolve_returnsNegativeOne_whenNothingConfiguredAtAnyLevel` | All registries empty or null; no global → returns -1L | AC-018-16 |
| `resolve_returnsZero_whenAccountLevelExplicitlyZero` | Account limit=0; global=4000 → returns 0L (check disabled at account scope) | AC-018-17 |
| `resolve_returnsZero_whenInstrumentLevelExplicitlyZero_globalConfigured` | Instrument-level=0; global=4000 → returns 0L (per-instrument zero overrides global) | AC-018-17 |
| `resolve_perInstrumentLimit_overridesGlobal` | Per-instrument=500; global=1000 → returns 500 | AC-018-16, AC-018-34 |
| `resolve_globalOnly_whenInstrumentAbsent_globalConfigured` | No per-instrument; global=1000 → returns 1000 | AC-018-33 |

#### 4.9.2 `LimitType` field-dispatch smoke tests (account level; one test per remaining type)

| Method | `LimitType` | Validates |
|--------|-------------|-----------|
| `resolve_maxNetShortPosition_accountLevel` | `MAX_NET_SHORT_POSITION` | Account registry returns configured value |
| `resolve_maxGrossPosition_accountLevel` | `MAX_GROSS_POSITION` | Account registry returns configured value |
| `resolve_maxDailyQty_accountLevel` | `MAX_DAILY_QTY` | Account registry returns configured value |
| `resolve_maxDailyNotional_accountLevel` | `MAX_DAILY_NOTIONAL` | Account registry returns configured value |
| `resolve_maxOpenExposure_accountLevel` | `MAX_OPEN_EXPOSURE` | Account registry returns configured value |
| `resolve_maxFirmOpenExposure_accountLevel` | `MAX_FIRM_OPEN_EXPOSURE` | Account registry returns configured value |
| `resolve_maxOrderNotional_accountLevel` | `MAX_ORDER_NOTIONAL` | Account registry returns configured value |

---

### 4.10 `RiskAccumulatorPersisterTest`

**Package:** `com.soliscode.market.session`
**Focus:** Dropped-write detection when write buffer is full. Flush thread is NOT started.

| Method | Validates | AC |
|--------|-----------|----|
| `enqueuePositionWrite_whenBufferFull_dropsWrite_andIncrementsCounter` | `writeBufferSize=1`; enqueue first write (fills buffer); enqueue second write (drops); `droppedWritesSlot` counter == 1 | AC-018-29 |
| `enqueuePositionWrite_whenBufferFull_inMemoryAccumulatorUnchanged` | After drop: `PositionStore` still reflects the in-memory fill value (unaffected by dropped persistence write) | AC-018-29 |
| `enqueueDailyVolumeWrite_whenBufferFull_dropsWrite` | Same as above but using `enqueueDailyVolumeWrite()` | AC-018-29 |
| `enqueuePositionWrite_firstWrite_succeeds_noCounter` | First write with buffer capacity 1 succeeds; counter == 0 | — |

**Setup:**

```java
@BeforeEach
void setUp() {
    countersManager = new CountersManager(
        new UnsafeBuffer(new byte[CountersManager.METADATA_LENGTH]),
        new UnsafeBuffer(new byte[CountersManager.VALUES_LENGTH]));
    droppedWritesSlot = countersManager.allocate("risk.persist.dropped-writes");

    // writeBufferSize=1, flushIntervalMs=500 — flush thread NOT started
    persister = new RiskAccumulatorPersister(
        /* dataSource */ null,   // not needed (flush thread not started)
        /* writeBufferSize */ 1,
        /* flushIntervalMs */ 500,
        countersManager,
        droppedWritesSlot);
    // Do NOT call persister.start()
}

@Test
void enqueuePositionWrite_whenBufferFull_dropsWrite_andIncrementsCounter() {
    persister.enqueuePositionWrite(1, 1, 100L, 50L);  // fills the 1-slot buffer
    persister.enqueuePositionWrite(1, 1, 110L, 50L);  // buffer full → drop

    assertThat(countersManager.getCounterValue(droppedWritesSlot)).isEqualTo(1L);
}
```

---

### 4.11 `RiskConfigReloaderTest`

**Package:** `com.soliscode.market.session`
**Focus:** YAML-source error behavior (unit; no H2 needed here).

| Method | Validates | AC |
|--------|-----------|----|
| `reload_whenConfigSourceIsYaml_throwsUnsupportedOperationException` | `RiskConfigReloader` constructed with `ConfigSource.YAML` → `reload()` throws `UnsupportedOperationException` | AC-018-20 |
| `adminCommandHandler_whenReloadThrows_returnsErrorResponse` | `AdminCommandHandler.handle(RELOAD_RISK_CONFIG)` catches the exception and returns `AdminResponse` with status ERROR and explanatory message | AC-018-20 |
| `reload_returnsCorrectSummaryCount` | Constructed with JDBC source and populated `FirmRegistry`/`ParticipantRegistry`; `reload()` returns `ReloadResult` with non-zero counts | AC-018-19 |

---

### 4.12 `RiskStartupValidatorTest`

**Package:** `com.soliscode.market.session`
**Focus:** `RiskStartupValidator.validate()` error detection.

| Method | Validates | AC |
|--------|-----------|----|
| `validate_negativeLimitValue_returnsError` | `market.risk.max-net-long-position = -1` → error list non-empty, contains field name | AC-018-24 |
| `validate_multipleNegativeValues_reportsAll` | Two negative values → error list has two entries | AC-018-24 |
| `validate_zeroLimitValue_isValid` | Any limit value=0 → no error (zero = explicitly no limit) | — |
| `validate_positiveValues_returnsEmptyErrors` | All configured values positive → empty error list | — |
| `validate_asymmetricNetLimits_logsWarnButNoError` | `max-net-long` configured, `max-net-short` absent → no error, WARN expectation verified via log capture | — |
| `validate_grossLessThanSumOfNetLimits_logsWarnButNoError` | `max-gross < max-net-long + max-net-short` → no error, WARN | — |
| `validate_firmLimitsConfigured_firmRegistryAbsent_logsWarn` | Firm limits present but `FirmRegistry` is null → WARN logged, no error | AC-018-25 |
| `validate_firmRegistryAbsent_noFirmConfig_noWarn` | No firm limits, no `FirmRegistry` → no warnings, no errors | AC-018-25 |

---

### 4.13 `RiskAdminCommandHandlerTest`

**Package:** `com.soliscode.market.session`
**Focus:** In-memory position/volume reset; Topology A behavior for YAML source.

| Method | Validates | AC |
|--------|-----------|----|
| `resetPosition_updatesInMemoryPositionStore` | `resetPosition(acct=1, instr=1, long=5, short=3)` → `positionStore.getOrCreate(1,1).longQty==5` | AC-018-21 |
| `resetPosition_doesNotCancelRestingOrders` | Before reset: 2 orders in `OpenOrderTracker`; after `resetPosition()`: tracker unchanged | AC-018-22 |
| `resetFirmPosition_updatesFirmStore` | `resetFirmPosition(firmId=1, instr=1, 0, 0)` → firm record zeroed | AC-018-21 |
| `resetDailyVolume_zerosSingleRecord` | `resetDailyVolume(acct=1, instr=1)` → `dailyVolumeStore.getOrCreate(1,1).dailyCumQty==0` | AC-018-23 |
| `resetDailyVolume_doesNotAffectOtherRecords` | Reset `(1,1)`, read `(1,2)` → `(1,2)` still has original value | AC-018-23 |
| `topologyA_reloadRiskConfig_returnsError` | `configSource=YAML`, `reload()` → `AdminResponse` status is ERROR | AC-018-28 |
| `topologyA_resetPosition_succeedsInMemory_noJdbcWrite` | `configSource=YAML`, `resetPosition()` → in-memory store updated, no `NullPointerException` on null persister | AC-018-28 |

---

### 4.14 `PreTradeValidatorRiskLimitsTest`

**Package:** `com.soliscode.market.session`
**Focus:** `risk.limit.breach` counter is incremented on limit rejections at steps 23–26.

| Method | Validates | AC |
|--------|-----------|----|
| `step23_notionalCapBreach_incrementsBreachCounter` | Order notional > `MAX_ORDER_NOTIONAL` → breach counter for N-1 == 1 | AC-018-31 |
| `step24_openExposureBreach_incrementsBreachCounter` | Open exposure + new order > `MAX_OPEN_EXPOSURE` → breach counter for N-2 == 1 | AC-018-31 |
| `step24a_firmOpenExposureBreach_incrementsBreachCounter` | Firm exposure + new order > `MAX_FIRM_OPEN_EXPOSURE` → breach counter for N-2F == 1 | AC-018-31 |
| `step25_netLongPositionBreach_incrementsBreachCounter` | `longQty + orderQty > MAX_NET_LONG_POSITION` → breach counter for N-3 == 1 | AC-018-31 |
| `step26_dailyQtyBreach_incrementsBreachCounter` | `dailyCumQty + orderQty > MAX_DAILY_QTY` → breach counter for N-4 == 1 | AC-018-31 |
| `noBreachOnPassingOrder_counterStaysZero` | Valid order → no breach counters incremented | AC-018-31 |
| `multipleBreaches_counterAccumulates` | Two N-3 breaches → counter for N-3 == 2 | AC-018-31 |

---

### 4.15 `PreTradeValidatorLimitResolverIntegrationTest`

**Package:** `com.soliscode.market.session`
**Focus:** `PreTradeValidator` wired with `LimitResolver` and real stores; verifies per-instrument override, account-level precedence, and zero-limit explicit opt-out.

| Method | Validates | AC |
|--------|-----------|----|
| `perInstrumentLimit_overridesGlobal_orderRejected` | Global max-net-long=1000; per-instrument=100; order of qty=50 after 80 buys → rejected (per-instrument would be exceeded) | AC-018-16 |
| `perInstrumentLimitZero_skipCheck_orderAccepted` | Global max-net-long=100; per-instrument=0; order of qty=500 → accepted (instrument opted out) | AC-018-17 |
| `accountLevelLimit_overridesParticipant` | Account limit=50; participant limit=200; position=40; order qty=15 → rejected at account level | AC-018-18 |
| `participantLimit_appliesWhenNoAccountLimit` | No account limit; participant limit=100; position=90; order qty=15 → rejected at participant level | AC-018-18 |
| `firmLimit_appliesWhenNoParticipantOrAccountLimit` | No account/participant limit; firm limit=500; firm position=490; order qty=15 → rejected at firm level | AC-018-18 |
| `globalLimit_appliesWhenNoOtherLevelsConfigured` | Only global limit=100; position=90; order qty=15 → rejected | AC-018-33, AC-018-34 |
| `noLimitConfigured_orderAlwaysAccepted` | All limits absent (-1L); any quantity → never rejected by N-3 | AC-018-27 |
| `accountLevelFillUpdatesAccountAccumulator` | Order with FIX Account tag=`ALT_ACCT`; fill arrives → `(ALT_ACCT accountId, instrumentId)` record updated | AC-018-35 |

---

### 4.16 `FirmOpenOrderTrackerTest`

**Package:** `com.soliscode.market.session`
**Focus:** Cross-session aggregation (mirrors `FirmPositionStoreTest` style).

| Method | Validates | AC |
|--------|-----------|----|
| `twoSessions_sameFirm_aggregateRestingNotional` | Session A adds 50_000; Session B adds 30_000; firm notional==80_000 | AC-018-15 |
| `onFill_reducesAggregateNotional` | Firm notional=80_000; fill on Session A reduces by 10_000 → 70_000 | AC-018-15 |
| `initializeFromOrderContextStore_populatesCorrectly` | Insert 2 WORKING orders for firm; `initializeFromOrderContextStore()` → firm notional is sum of their notionals | AC-018-32 |

---

### 4.17 `AccountRegistryEffectiveAccountIdTest`

**Package:** `com.soliscode.market.session`
**Focus:** `AccountRegistry.effectiveAccountId()` logic.

| Method | Validates | AC |
|--------|-----------|----|
| `fixAccountTagPresent_usesGetOrAssign` | FIX Account="ALT" → `accountRegistry.getOrAssign("ALT")` result used | AC-018-35 |
| `fixAccountTagAbsent_usesParticipantDefault` | FIX Account absent → `participantRegistry.get(senderCompId).defaultAccountId()` | AC-018-35 |
| `fixAccountTagEmpty_treatedAsAbsent` | FIX Account="" → uses default account | AC-018-35 |
| `sameFixAccountString_returnsSameId_onSecondCall` | `getOrAssign("ALT")` called twice → same id returned both times | — |

---

### 4.18 `RiskMetricsReporterTest`

**Package:** `com.soliscode.market.session`
**Focus:** `RiskMetricsReporter.report()` writes correct counter values.

| Method | Validates | AC |
|--------|-----------|----|
| `report_writesNetLongPosition_toCounterSlot` | `PositionStore` has record with `longQty=100`, `shortQty=60`; `report()` → net-long counter slot == 40 | AC-018-30 |
| `report_writesNetShortPosition_toCounterSlot` | `longQty=60`, `shortQty=100`; net-short counter slot == 40 (absolute) | AC-018-30 |
| `report_writesGrossPosition_toCounterSlot` | `longQty=100`, `shortQty=60`; gross counter slot == 160 | AC-018-30 |
| `report_writesDailyVolume_toCounterSlot` | `DailyVolumeStore` record `dailyCumQty=500`; qty counter slot == 500 | AC-018-30 |
| `report_afterReset_counterReflectsZero` | After `resetAll()`, `report()` → net-long counter == 0 | AC-018-30 |

---

## 5. Integration Tests

### 5.1 `RiskConfigReloaderIntegrationTest`

**Category:** Integration (H2 in-memory database)
**Package:** `com.soliscode.market.session`
**Focus:** Atomicity of `RELOAD_RISK_CONFIG` — `FirmRegistry` reflects new limits after reload; `LimitResolver` returns updated value. Validates AC-018-19.

**Setup:** Create H2 `DataSource`. Run schema migrations for `market_firm_config` and `market_participant_config`. Construct real `FirmRegistry` (with `StampedLock`), real `ParticipantRegistry`, and `LimitResolver`. Construct `RiskConfigReloader` pointing at H2.

| Method | Validates | AC |
|--------|-----------|----|
| `reload_updatesMaxNetLongPosition_inFirmRegistry` | Insert `max-net-long-position=1000` for `FIRM_A`; `reload()`; `FirmRegistry.get(firmAId).maxNetLongPosition()==1000` | AC-018-19 |
| `reload_secondCall_withUpdatedDbValue_limitsChange` | After first reload: net-long=1000; update H2 to net-long=500; second `reload()`; `LimitResolver.resolve(MAX_NET_LONG_POSITION, ...)` returns 500 | AC-018-19 |
| `reload_atomicPerFirm_noOrderSeesPartialLimitSet` | Concurrent `resolve()` calls during `reload()` see either old limits or new limits for any given firm — never a mix of old and new fields for the same firm | AC-018-19 |
| `reload_participantRecord_updatesParticipantLimits` | Update `market_participant_config` for `participantId=2`; `reload()`; subsequent `resolve()` uses new participant-level limit | AC-018-19 |
| `reload_returnsCorrectCountOfReloadedRecords` | H2 has 2 firms and 3 participants; `reload()` → `ReloadResult(firmRecordsReloaded=2, participantRecordsReloaded=3)` | AC-018-19 |
| `reload_yamlSource_returnsErrorResponse` | `configSource=YAML` → `AdminCommandHandler` response has status ERROR containing "JDBC required" | AC-018-20 |

---

### 5.2 `PositionWarmStartIntegrationTest`

**Category:** Integration (H2)
**Package:** `com.soliscode.market.session`
**Focus:** `PositionLoader.loadInto()` from `market_positions` table. Validates AC-018-10.

**Setup:** H2 `DataSource`. Create and populate `market_positions` table.

| Method | Validates | AC |
|--------|-----------|----|
| `loadInto_populatesLongQtyAndShortQty_fromMarketPositions` | Row: `(account_id=1, instrument_id=1, long_qty=500, short_qty=200)` → store record `longQty==500`, `shortQty==200` | AC-018-10 |
| `loadInto_multipleRows_populatesAllRecords` | 3 rows in table → 3 records in store after load | AC-018-10 |
| `loadInto_emptyTable_storeRemainsEmpty` | No rows → store has no records | AC-018-10 |
| `loadFirmInto_populatesFirmPositionStore` | `market_firm_positions` row loaded into `FirmPositionStore` | AC-018-10 |

---

### 5.3 `DailyVolumeWarmStartIntegrationTest`

**Category:** Integration (H2)
**Package:** `com.soliscode.market.session`
**Focus:** `DailyVolumeLoader.loadInto()` date filtering. Validates AC-018-11.

**Setup:** H2. Populate `market_daily_volume` with rows for current date and prior dates.

| Method | Validates | AC |
|--------|-----------|----|
| `loadInto_loadsOnlyCurrentTradingDate_rows` | Insert rows for today and yesterday; `loadInto(store, today)` → only today's row loaded | AC-018-11 |
| `loadInto_priorDateRows_ignored` | Row with `trading_date = yesterday` → not loaded; store does not have that record | AC-018-11 |
| `loadInto_populatesDailyCumQtyAndNotional` | Row: `daily_cum_qty=1000`, `daily_cum_notional=5000000` → record values match | AC-018-11 |
| `loadInto_noRowsForToday_storeEmpty` | Only prior-date rows exist → store starts empty | AC-018-11 |

---

### 5.4 `DailyVolumeResetIntegrationTest`

**Category:** Integration (in-process; no external DB)
**Package:** `com.soliscode.market.session`
**Focus:** `TradingScheduler.marketOpen()` triggers `DailyVolumeStore.resetAll()` and `FirmDailyVolumeStore.resetAll()`. Validates AC-018-07, AC-018-08, AC-018-09.

**Setup:** Construct `DailyVolumeStore`, `FirmDailyVolumeStore`, `MarketStateManager`, and `TradingScheduler` manually (no Spring context). Pre-populate stores with nonzero fill data.

| Method | Validates | AC |
|--------|-----------|----|
| `marketOpen_resetsDailyVolumeStore_cumQtyToZero` | After populating store, call `marketOpen()` → `dailyCumQty == 0` for all records | AC-018-07 |
| `marketOpen_resetsDailyVolumeStore_cumNotionalToZero` | `dailyCumNotional == 0` after `marketOpen()` | AC-018-08 |
| `marketOpen_resetsFirmDailyVolumeStore` | Firm store records zeroed after `marketOpen()` | AC-018-09 |
| `marketOpen_setsMarketStateToOpen_beforeResetsComplete` | `MarketStateManager.isOpen()` is set before reset — orders arriving after market open have already-reset state | AC-018-07 |
| `marketOpen_emptyStores_noError` | Calling `marketOpen()` on empty stores → no exception | — |

---

## 6. Performance Benchmarks (JMH)

### `PreTradeValidatorRiskBenchmark`

**Module:** `market-session` (benchmark sources in `src/jmh/java/`)
**Run after:** `mvn package`
**Execution:** `java -jar market-session/target/benchmarks.jar -f 1 -wi 5 -i 10 -t 1`

**Purpose:** Measure throughput of `PreTradeValidator.validate()` including the full risk limit check path (steps 23–26 via `LimitResolver`). Verifies the pre-trade session-thread path does not introduce significant latency overhead relative to Feature 004 baseline.

```java
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
public class PreTradeValidatorRiskBenchmark {

    private PreTradeValidator validator;
    private MatchingCommand command;  // pre-allocated; reused per invocation

    @Setup(Level.Trial)
    public void setup() {
        // Construct validator with full risk limit wiring:
        //   LimitResolver with 5-level chain (all registries in-memory)
        //   PositionStore, DailyVolumeStore, OpenOrderTracker (all empty — no limits breached)
        //   global limits configured for all 8 LimitTypes
        //   Per-instrument override on instrument 1
        // The order scenario is always within limits → all steps pass (no early exit from breaches)
        ...
    }

    @Benchmark
    public ValidationResult validate_passingOrder_allRiskChecks() {
        return validator.validate(command);
    }
}
```

**Scenarios:**

| Scenario | Configuration | Goal |
|----------|---------------|------|
| `validate_passingOrder_noLimitsConfigured` | All limits absent; risk checks are no-ops | Baseline: no limit overhead |
| `validate_passingOrder_allRiskLimitsConfigured` | Global + per-instrument + account limits; order passes all | Measure limit-resolution overhead |
| `validate_passingOrder_fiveLevelPrecedenceChain` | All 5 precedence levels populated; account-level limit applies | Full chain traversal cost |

**Acceptance target:** Risk limit overhead (difference between scenarios 1 and 2) must be < 500 ns/op on the benchmark host. This is not a hard pass/fail gate in CI but is reviewed manually against the baseline from Feature 004 (`PreTradeValidatorBenchmark`).

---

## 7. Acceptance Criteria Coverage

Every AC from requirements.md must map to at least one test method.

| AC ID | Test Class(es) | Test Method(s) |
|-------|----------------|----------------|
| AC-018-01 | `PositionStoreTest` | `onFill_partialFill_accumulatesCorrectly`, `onFill_fullFill_countsSameAsPartial` |
| AC-018-01 | `DailyVolumeStoreTest` | `onFill_accumulatesDailyCumQty`, `onFill_accumulatesDailyCumNotional` |
| AC-018-02 | `PositionStoreTest` | `onFill_doesNotIncrementOnResting` |
| AC-018-02 | `DailyVolumeStoreTest` | `onFill_doesNotDecrement_onCancel` |
| AC-018-03 | `PositionStoreTest` | `onFill_buyFill_incrementsLongQty`, `onFill_sellFill_incrementsShortQty` |
| AC-018-04 | `PositionStoreTest` | `netQty_isBuyMinusSell`, `netQty_isNegativeWhenNetShort`, `grossQty_isBuyPlusSell` |
| AC-018-05 | `FirmPositionStoreTest` | `onFill_aggregatesTwoSessions_sameParticipant` |
| AC-018-06 | `FirmPositionStoreTest` | `session_withNoFirmId_doesNotUpdateFirmStore` |
| AC-018-07 | `DailyVolumeStoreTest` | `resetAll_zerosAllRecords` |
| AC-018-07 | `DailyVolumeResetIntegrationTest` | `marketOpen_resetsDailyVolumeStore_cumQtyToZero` |
| AC-018-08 | `DailyVolumeStoreTest` | `resetAll_zerosAllRecords` |
| AC-018-08 | `DailyVolumeResetIntegrationTest` | `marketOpen_resetsDailyVolumeStore_cumNotionalToZero` |
| AC-018-09 | `FirmDailyVolumeStoreTest` | `resetAll_zerosAllFirmRecords` |
| AC-018-09 | `DailyVolumeResetIntegrationTest` | `marketOpen_resetsFirmDailyVolumeStore` |
| AC-018-10 | `PositionWarmStartIntegrationTest` | `loadInto_populatesLongQtyAndShortQty_fromMarketPositions`, `loadInto_multipleRows_populatesAllRecords` |
| AC-018-11 | `DailyVolumeWarmStartIntegrationTest` | `loadInto_loadsOnlyCurrentTradingDate_rows`, `loadInto_priorDateRows_ignored` |
| AC-018-12 | `OpenOrderTrackerTest` | `tryAddOrder_incrementsRestingCount`, `tryAddOrder_incrementsRestingNotional`, `onFill_fullFill_decrementsRestingCount`, `onFill_fullFill_removesRestingNotional_entirely` |
| AC-018-13 | `OpenOrderTrackerTest` | `onFill_partialFill_reducesNotionalByFillNotional`, `onFill_partialFill_doesNotDecrementRestingCount` |
| AC-018-14 | `OpenOrderTrackerTest` | `removeOrder_onCancel_removesEntireNotional`, `removeOrder_onExpiry_removesEntireNotional` |
| AC-018-15 | `FirmOpenOrderTrackerTest` | `twoSessions_sameFirm_aggregateRestingNotional`, `onFill_reducesAggregateNotional` |
| AC-018-16 | `LimitResolverTest` | `resolve_perInstrumentLimit_overridesGlobal` |
| AC-018-16 | `PreTradeValidatorLimitResolverIntegrationTest` | `perInstrumentLimit_overridesGlobal_orderRejected` |
| AC-018-17 | `LimitResolverTest` | `resolve_returnsZero_whenInstrumentLevelExplicitlyZero_globalConfigured` |
| AC-018-17 | `PreTradeValidatorLimitResolverIntegrationTest` | `perInstrumentLimitZero_skipCheck_orderAccepted` |
| AC-018-18 | `LimitResolverTest` | `resolve_returnsAccountLimit_whenAccountLimitConfigured`, `resolve_skipsAccount_fallsToParticipant_whenAccountAbsent`, `resolve_skipsParticipant_fallsToFirm_whenParticipantAbsent` |
| AC-018-18 | `PreTradeValidatorLimitResolverIntegrationTest` | `accountLevelLimit_overridesParticipant`, `participantLimit_appliesWhenNoAccountLimit`, `firmLimit_appliesWhenNoParticipantOrAccountLimit` |
| AC-018-19 | `RiskConfigReloaderIntegrationTest` | `reload_updatesMaxNetLongPosition_inFirmRegistry`, `reload_secondCall_withUpdatedDbValue_limitsChange` |
| AC-018-20 | `RiskConfigReloaderTest` | `reload_whenConfigSourceIsYaml_throwsUnsupportedOperationException`, `adminCommandHandler_whenReloadThrows_returnsErrorResponse` |
| AC-018-20 | `RiskConfigReloaderIntegrationTest` | `reload_yamlSource_returnsErrorResponse` |
| AC-018-21 | `RiskAdminCommandHandlerTest` | `resetPosition_updatesInMemoryPositionStore`, `resetFirmPosition_updatesFirmStore` |
| AC-018-22 | `RiskAdminCommandHandlerTest` | `resetPosition_doesNotCancelRestingOrders` |
| AC-018-23 | `RiskAdminCommandHandlerTest` | `resetDailyVolume_zerosSingleRecord` |
| AC-018-24 | `RiskStartupValidatorTest` | `validate_negativeLimitValue_returnsError`, `validate_multipleNegativeValues_reportsAll` |
| AC-018-25 | `RiskStartupValidatorTest` | `validate_firmRegistryAbsent_noFirmConfig_noWarn` |
| AC-018-25 | `FirmPositionStoreTest` | `session_withNoFirmId_doesNotUpdateFirmStore` |
| AC-018-26 | `PositionStoreConcurrencyTest` | `concurrentBuyFills_fromTwoThreads_sumCorrectly`, `concurrentMixedFills_sumCorrectly` |
| AC-018-26 | `DailyVolumeStoreConcurrencyTest` | `concurrentFills_sumCorrectly` |
| AC-018-27 | `PositionStoreTest` | `topologyA_storeStartsEmpty` |
| AC-018-27 | `DailyVolumeStoreTest` | `topologyA_storeStartsEmpty` |
| AC-018-27 | `PreTradeValidatorLimitResolverIntegrationTest` | `noLimitConfigured_orderAlwaysAccepted` |
| AC-018-28 | `RiskAdminCommandHandlerTest` | `topologyA_reloadRiskConfig_returnsError`, `topologyA_resetPosition_succeedsInMemory_noJdbcWrite` |
| AC-018-29 | `RiskAccumulatorPersisterTest` | `enqueuePositionWrite_whenBufferFull_dropsWrite_andIncrementsCounter`, `enqueuePositionWrite_whenBufferFull_inMemoryAccumulatorUnchanged` |
| AC-018-30 | `RiskMetricsReporterTest` | `report_writesNetLongPosition_toCounterSlot`, `report_writesDailyVolume_toCounterSlot` |
| AC-018-31 | `PreTradeValidatorRiskLimitsTest` | `step23_notionalCapBreach_incrementsBreachCounter`, `step24_openExposureBreach_incrementsBreachCounter`, `step25_netLongPositionBreach_incrementsBreachCounter`, `step26_dailyQtyBreach_incrementsBreachCounter` |
| AC-018-32 | `OpenOrderTrackerInitTest` | `init_countsWorkingOrders_correctly`, `init_countsPartiallyFilledOrders_correctly`, `init_excludesCancelledOrders`, `init_computesRestingNotional_fromPriceTimesLeavesQty` |
| AC-018-32 | `FirmOpenOrderTrackerTest` | `initializeFromOrderContextStore_populatesCorrectly` |
| AC-018-33 | `LimitResolverTest` | `resolve_skipsAccount_skipsParticipant_skipsAbsentFirm_returnsInstrument`, `resolve_globalOnly_whenInstrumentAbsent_globalConfigured` |
| AC-018-33 | `PreTradeValidatorLimitResolverIntegrationTest` | `globalLimit_appliesWhenNoOtherLevelsConfigured` |
| AC-018-34 | `LimitResolverTest` | `resolve_perInstrumentLimit_overridesGlobal`, `resolve_returnsGlobal_whenAllHigherLevelsAbsent` |
| AC-018-34 | `PreTradeValidatorLimitResolverIntegrationTest` | `perInstrumentLimit_overridesGlobal_orderRejected` |
| AC-018-35 | `AccountRegistryEffectiveAccountIdTest` | `fixAccountTagPresent_usesGetOrAssign`, `fixAccountTagAbsent_usesParticipantDefault` |
| AC-018-35 | `PreTradeValidatorLimitResolverIntegrationTest` | `accountLevelFillUpdatesAccountAccumulator` |

---

## 8. Test Configuration

### 8.1 Test application profile (`application-test.yml`)

Used by integration tests that require minimal Spring Boot context (e.g., `DailyVolumeResetIntegrationTest` if wired via Spring). Most integration tests construct objects directly without Spring context.

```yaml
# market-session/src/test/resources/application-test.yml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  risk:
    max-net-long-position: -1       # absent = disabled
    max-net-short-position: -1
    max-gross-position: -1
    max-daily-qty: -1
    max-daily-notional: -1
    max-open-exposure: -1
    max-firm-open-exposure: 0
    max-order-notional: -1
    persist:
      write-buffer-size: 10000
      flush-interval-ms: 500
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
      risk:
        max-net-long-position: -1   # no per-instrument override
```

### 8.2 H2 test schema (for integration tests using `DataSource`)

Applied programmatically via `JdbcTemplate.execute()` in `@BeforeEach` for H2-backed integration tests. Mirrors the production Flyway schema (`V4__add_risk_tables.sql`) but uses H2-compatible DDL.

```sql
-- H2-compatible schema for integration test setup

CREATE TABLE IF NOT EXISTS market_positions (
    account_id    INTEGER NOT NULL,
    instrument_id INTEGER NOT NULL,
    long_qty      BIGINT  NOT NULL DEFAULT 0,
    short_qty     BIGINT  NOT NULL DEFAULT 0,
    updated_at    TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, instrument_id)
);

CREATE TABLE IF NOT EXISTS market_firm_positions (
    firm_id       INTEGER NOT NULL,
    instrument_id INTEGER NOT NULL,
    long_qty      BIGINT  NOT NULL DEFAULT 0,
    short_qty     BIGINT  NOT NULL DEFAULT 0,
    PRIMARY KEY (firm_id, instrument_id)
);

CREATE TABLE IF NOT EXISTS market_daily_volume (
    account_id          INTEGER   NOT NULL,
    instrument_id       INTEGER   NOT NULL,
    trading_date        DATE      NOT NULL,
    daily_cum_qty       BIGINT    NOT NULL DEFAULT 0,
    daily_cum_notional  BIGINT    NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, instrument_id, trading_date)
);

CREATE TABLE IF NOT EXISTS market_firm_config (
    firm_id    VARCHAR(64) NOT NULL,
    config_key VARCHAR(64) NOT NULL,
    value      VARCHAR(255) NOT NULL,
    PRIMARY KEY (firm_id, config_key)
);

CREATE TABLE IF NOT EXISTS market_participant_config (
    participant_id INTEGER     NOT NULL,
    config_key     VARCHAR(64) NOT NULL,
    value          VARCHAR(255) NOT NULL,
    PRIMARY KEY (participant_id, config_key)
);
```

**H2 JDBC URL for tests:**

```
jdbc:h2:mem:risk_test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE
```

`MODE=PostgreSQL` enables PostgreSQL-compatible `ON CONFLICT DO UPDATE` syntax used by the persister upsert statements.

### 8.3 Maven Surefire configuration

No special configuration needed beyond the parent POM. JMH benchmarks are excluded from `mvn test` and run only after `mvn package` via the shaded benchmark JAR:

```bash
# Run benchmarks manually (not in CI by default)
java -jar market-session/target/benchmarks.jar \
     PreTradeValidatorRiskBenchmark \
     -f 1 -wi 5 -i 10 -t 1
```

### 8.4 Concurrency test JVM flags

`ContentionCoordinator`-based tests do not require special JVM flags. They run within the standard Surefire fork. No `-XX:+UseZGC` is needed; N-03 is relaxed in Topology A (the test environment).

---

## 9. Gaps and Risks

| # | Gap / Risk | Severity | Mitigation |
|---|-----------|----------|------------|
| 1 | **`FirmRegistry.StampedLock` reload atomicity under sustained load** — The `RiskConfigReloaderIntegrationTest` constructs a simple concurrent scenario, but it cannot fully exercise the optimistic read path of `StampedLock` failing and falling back to a pessimistic read (requires sustained reader throughput during a reload). A comprehensive lock-validation test would need JMH-level thread counts. | Medium | The test verifies correctness (old vs. new limits, never partial limits). The `StampedLock` guarantee is provided by the JDK. Defer load-under-reload testing to performance test stage if needed. |
| 2 | **`PositionStore` warm-start undercount on crash (async persistence limitation)** — There is no test for the declared limitation that a crash before flush may leave `market_positions` undercounting fills. This is a declared limitation, not a bug. | Low | Document the limitation in the test fixture comments. Optionally add a negative test that confirms: if `flush-interval-ms` is set to a very long interval and a crash is simulated (via `stop()` without awaiting flush), the persisted value is behind the in-memory value. |
| 3 | **`DailyVolumeStore.resetAll()` called while a fill is in progress** — The concurrency test (`DailyVolumeStoreConcurrencyTest`) verifies "not split" but does not verify the exact boundary case where `onFill()` runs concurrently with `resetAll()` and the fill lands in the new day's total. Deterministic reproduction of this race is difficult without injecting test hooks inside the `synchronized` block. | Medium | The per-record lock semantics are sufficient by design analysis. The test asserts the final value is non-negative and internally consistent. Accept this coverage level. |
| 4 | **`AccountRiskConfigRegistry` populated from JDBC (`market_account_config` table)** — No integration test covers loading from H2 for account-level config. The `PositionWarmStartIntegrationTest` covers `market_positions` loading but account risk config loading via `FirmConfigLoader.loadAccountRiskConfig()` is only tested in unit scope via `RiskFixtures.singleAccountRegistry()`. | Low | Add `AccountRiskConfigWarmStartIntegrationTest` in a follow-on test sprint if per-account limit overrides are deployed. For initial implementation, the unit coverage via `LimitResolverTest` is sufficient. |
| 5 | **`RiskAccumulatorPersister` flush thread correctness** — The unit test (`RiskAccumulatorPersisterTest`) deliberately does not start the flush thread. The actual JDBC upsert path of the flush thread is covered only by `PositionWarmStartIntegrationTest` (which reads persisted data but does not exercise the flush thread directly). A direct test of the flush thread (start it, enqueue, wait for flush, verify H2) would be more complete. | Medium | Add `RiskAccumulatorPersisterFlushIntegrationTest` wired with H2: start flush thread, enqueue position writes, wait `flush-interval-ms + buffer`, assert `market_positions` rows exist in H2. Defer to follow-on if initial delivery is time-constrained. |
| 6 | **Metrics counter slot naming correctness** — `RiskMetricsReporterTest` verifies that the counter slot is written with the correct value, but it constructs the counter slot directly. It does not verify that the slot name string (e.g., `"risk.position.net-long"`) matches the string used by `MetricsReporter` to bridge into Micrometer. A naming mismatch would silently produce zero metrics in production. | Low | Add a test asserting that `countersManager.getLabel(slot)` equals the expected metric name string as defined in Rule METRICS-1. |
| 7 | **Spring wiring of `SessionConfiguration` beans** — Feature 018 adds 8+ new beans to `SessionConfiguration`. No test currently verifies that the Spring `ApplicationContext` loads without error with all new beans wired. This gap could lead to wiring failures discovered only at runtime. | High | Add `SessionConfigurationContextTest` as a Spring `@SpringBootTest` (Topology A, YAML source, no JDBC) that simply loads the context and asserts it starts without exception. This is a smoke test of the DI graph and should be added before the first deployment. |
| 8 | **Baseline performance comparison against Feature 004** — The JMH benchmark measures `PreTradeValidator.validate()` with risk limit checks enabled, but there is no automated comparison against the Feature 004 benchmark baseline to detect regression. | Low | Record the Feature 004 benchmark result as a documented baseline. Revisit if the Feature 018 benchmark shows > 500 ns overhead on the limit resolution path. |
