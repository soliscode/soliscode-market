# Test Design: market-api

> Source: `docs/tech-design/modules/market-api.md`, `docs/system-design/components/domain-api/overview.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`, `docs/system-design/system/constitution.md`, ADR 001 (Layer Decoupling), ADR 004 (Transport and Codec)
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Overview

`market-api` is the dependency root of the entire system. It contains no business logic, no I/O, and no external dependencies — only interfaces, enums, one mutable class (`OrderContext`), and one utility class (`SortedLongKeyMap`). Tests in this module validate:

1. **Enum correctness** — wire values, FIX mappings, and completeness
2. **`SortedLongKeyMap` behaviour** — the only non-trivial implemented class
3. **`OrderContext` field semantics** — mutation rules, `pendingReplace` flag
4. **Interface contracts** — expressed as abstract contract tests that any implementation must pass (used later by `market-transport`, `market-matching`, etc.)
5. **Module constraint** — the module must have zero third-party compile dependencies (enforced via a dependency-scope test)

There are no Spring contexts, no I/O, and no external services in any test in this module.

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `SortedLongKeyMapTest` | `com.soliscode.market.api` | unit | ~30 | Sorted map operations, edge cases, allocation contract |
| `SortedLongKeyMapBenchmark` | `com.soliscode.market.api` | perf | 4 | JMH throughput/latency benchmarks for hot-path operations |
| `OrderContextTest` | `com.soliscode.market.api` | unit | ~15 | Field mutation, `pendingReplace` semantics, cumulative fields |
| `SideTest` | `com.soliscode.market.api` | unit | 4 | Wire values, enum completeness |
| `OrderTypeTest` | `com.soliscode.market.api` | unit | 6 | Wire values, completeness |
| `TimeInForceTest` | `com.soliscode.market.api` | unit` | 5 | Wire values, completeness |
| `ExecTypeTest` | `com.soliscode.market.api` | unit | 7 | Wire values, SBE-to-FIX offset documentation |
| `CommandTypeTest` | `com.soliscode.market.api` | unit | 8 | Wire values, completeness, kill-switch values |
| `EventTypeTest` | `com.soliscode.market.api` | unit | 5 | Wire values, completeness |
| `RfqEnumTest` | `com.soliscode.market.api` | unit | ~12 | Wire values for all RFQ-related enums |
| `TransportContractTest` | `com.soliscode.market.api.contract` | unit | ~10 | Abstract JUnit 5 contract test for `Transport<C,E>` implementors |
| `MatchingEngineContractTest` | `com.soliscode.market.api.contract` | unit | ~8 | Abstract contract test for `MatchingEngine` implementors |
| `LeaseManagerContractTest` | `com.soliscode.market.api.contract` | unit | ~10 | Abstract contract test for `LeaseManager` implementors |
| `ModuleDependencyTest` | `com.soliscode.market.api` | unit | 1 | Asserts zero third-party compile-scope dependencies |

---

## Fixtures and Builders

### `MatchingCommandFixture`

**Purpose:** Creates lightweight `MatchingCommand` stub instances backed by simple POJOs for use in contract tests and API-facing unit tests. Does not use `MutableMatchingCommand` (that lives in `market-matching`) — uses an anonymous class or a test-local record.

**Used by:** `TransportContractTest`, `MatchingEngineContractTest`

**Key methods:**

```java
// Returns a minimal NewOrder command
static MatchingCommand newOrder(int instrumentId, int side, long price, long qty)

// Returns a Cancel command
static MatchingCommand cancel(long orderId, int instrumentId)

// Returns a CancelReplace command
static MatchingCommand cancelReplace(long orderId, int instrumentId, long newPrice, long newQty)
```

### `MatchingEventFixture`

**Purpose:** Creates `MatchingEvent` stubs for drain/poll verification in `TransportContractTest`.

**Used by:** `TransportContractTest`

**Key methods:**

```java
static MatchingEvent execReport(long orderId, int execType, long fillPrice, long fillQty,
                                 long leavesQty, long cumQty, long eventSeqNo)
static MatchingEvent rejected(long orderId)
```

### `OrderContextBuilder`

**Purpose:** Fluent builder for `OrderContext` instances; sets sensible defaults, allowing tests to override only the fields under test.

**Used by:** `OrderContextTest`

**Key methods:**

```java
OrderContextBuilder withOrderId(long id)
OrderContextBuilder withClOrdId(String clOrdId)
OrderContextBuilder withPendingReplace(boolean flag)
OrderContextBuilder withCumQty(long qty)
OrderContextBuilder withLeavesQty(long qty)
OrderContext build()
```

---

## Unit Tests

### `SortedLongKeyMapTest`

**Tests:** `SortedLongKeyMap<V>`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldReturnNullWhenKeyNotPresent` | `get()` on empty map | Returns `null` |
| `shouldInsertAndRetrieveWhenSingleEntry` | Single put/get round-trip | `get(k)` returns inserted value |
| `shouldMaintainAscendingKeyOrderWhenInsertedOutOfOrder` | Insert keys {5,1,3}; iterate | `forEach` visits keys in order 1,3,5 |
| `shouldReturnPreviousValueWhenKeyReplaced` | `put()` with existing key | Returns prior value; `size()` unchanged |
| `shouldReturnNullWhenRemovingAbsentKey` | `remove()` on absent key | Returns `null`; size unchanged |
| `shouldDecrementSizeWhenKeyRemoved` | `remove()` on present key | Returns removed value; `size()` decrements |
| `shouldProvideFirstKeyWhenMapNonEmpty` | Insert {3,1,2}; `firstKey()` | Returns 1 |
| `shouldProvideLastKeyWhenMapNonEmpty` | Insert {3,1,2}; `lastKey()` | Returns 3 |
| `shouldThrowOnFirstKeyWhenMapEmpty` | `firstKey()` on empty map | Throws `NoSuchElementException` (or implementation-defined exception) |
| `shouldThrowOnLastKeyWhenMapEmpty` | `lastKey()` on empty map | Throws `NoSuchElementException` |
| `shouldRejectInsertWhenCapacityExceeded` | Insert `capacity + 1` entries | Throws `IllegalStateException` or defined overflow exception |
| `shouldHandleMaxLongKey` | `put(Long.MAX_VALUE, v)` | Insert and retrieve succeeds; `lastKey()` = `Long.MAX_VALUE` |
| `shouldHandleMinLongKey` | `put(Long.MIN_VALUE, v)` | `firstKey()` = `Long.MIN_VALUE` |
| `shouldHandleBidPriceKeyConvention` | Keys = `Long.MAX_VALUE - price` for bids | Descending price iteration via ascending key order |
| `shouldIterateInKeyOrderWithoutAllocation` | `forEach` over 100 entries | All entries visited; consumer captures count only (no object allocation assertion, tested in benchmark) |
| `shouldReturnTrueForIsEmptyWhenNoEntries` | Fresh map | `isEmpty()` = true |
| `shouldReturnFalseForIsEmptyWhenHasEntries` | After one put | `isEmpty()` = false |
| `shouldReportCorrectSizeWhenMultipleOpsPerformed` | Put 5, remove 2 | `size()` = 3 |
| `shouldSupportDuplicateValueObjects` | Two keys mapping to equal values | Both stored; `get()` returns distinct instances by key |
| `shouldPreserveInsertOrderWithinForEachIteration` | Keys inserted in reverse order, iterated | `forEach` yields ascending key order |
| `shouldAllowReinsertionAfterRemoval` | Put key, remove key, put same key again | Second value retrieved correctly |
| `shouldReturnZeroSizeWhenEmpty` | New map | `size()` = 0 |
| `shouldIterateAllEntriesWhenFullCapacity` | Fill to capacity, `forEach` | All entries visited exactly once |
| `shouldCorrectlyLocateSurroundingKeysAfterInterleavedOperations` | Put {1,5,3}, remove 3, put 4 | Key order is {1,4,5} |

### `OrderContextTest`

**Tests:** `OrderContext`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_initialisePendingReplace_to_false` | Fresh `OrderContext` | `pendingReplace` starts `false` |
| `should_setPendingReplace_when_cancelReplaceForwarded` | Set `pendingReplace = true` | Field reads back `true` |
| `should_clearPendingReplace_when_replacedEventArrives` | Set then clear on Replace exec type | Field reads back `false` |
| `should_clearPendingReplace_when_fillEventArrives` | Set then clear on Fill exec type | Field reads back `false` |
| `should_clearPendingReplace_when_cancelledEventArrives` | Set then clear on Cancelled | `false` |
| `should_clearPendingReplace_when_rejectedEventArrives` | Set then clear on Rejected | `false` |
| `should_notClearPendingReplace_when_partialFillArrives` | Set, partial fill arrives | Field remains `true` |
| `should_accumulateCumQty_on_successive_partial_fills` | Two partial fills of qty 100 each | `cumQty` = 200 |
| `should_accumulateCumNotional_for_avgPxComputation` | Fill at price 1000000000 (i.e. 1.0), qty 50 | `cumNotional` (128-bit) = 50 × 1000000000; `averagePrice()` = 1000000000 |
| `should_decreaseLeavesQty_on_each_partial_fill` | Order qty 300, two fills of 100 | `leavesQty` = 100 |
| `should_setLeavesQtyToZero_on_full_fill` | Order qty 100, fill qty 100 | `leavesQty` = 0 |
| `shouldPreserveClOrdIdAsString` | Set `clOrdId = "ABC-123"` | Retrieved as `"ABC-123"` (no interning) |
| `shouldPreserveOrigClOrdIdIndependently` | Set both `clOrdId` and `origClOrdId` | Both fields hold distinct values |
| `shouldStoreAndRetrieveAllFixFields` | Build with all fields set | Each accessor returns the set value |
| `shouldHoldIndependentStatePerInstance` | Two `OrderContext` instances | Mutation of one does not affect the other |

### `SideTest`

**Tests:** `Side` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForBuy` | `Side.BUY.wireValue()` | Returns 0 |
| `shouldHaveCorrectWireValueForSell` | `Side.SELL.wireValue()` | Returns 1 |
| `shouldHaveExactlyTwoValues` | `Side.values().length` | Returns 2 |
| `shouldBeRetrievableByOrdinal` | `Side.values()[0]` | Returns `BUY` |

### `OrderTypeTest`

**Tests:** `OrderType` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForLimit` | `LIMIT.wireValue()` | 0 |
| `shouldHaveCorrectWireValueForMarket` | `MARKET.wireValue()` | 1 |
| `shouldHaveCorrectWireValueForIoc` | `IOC.wireValue()` | 2 |
| `shouldHaveCorrectWireValueForFok` | `FOK.wireValue()` | 3 |
| `shouldHaveCorrectWireValueForStop` | `STOP.wireValue()` | 4 |
| `shouldHaveCorrectWireValueForStopLimit` | `STOP_LIMIT.wireValue()` | 5 |

### `TimeInForceTest`

**Tests:** `TimeInForce` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForDay` | `DAY.wireValue()` | 0 |
| `shouldHaveCorrectWireValueForGtc` | `GTC.wireValue()` | 1 |
| `shouldHaveCorrectWireValueForIoc` | `IOC.wireValue()` | 3 |
| `shouldHaveCorrectWireValueForFok` | `FOK.wireValue()` | 4 |
| `shouldHaveCorrectWireValueForGtd` | `GTD.wireValue()` | 6 |

### `ExecTypeTest`

**Tests:** `ExecType` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForNew` | `NEW.wireValue()` | 0 |
| `shouldHaveCorrectWireValueForPartialFill` | `PARTIAL_FILL.wireValue()` | 1 |
| `shouldHaveCorrectWireValueForFill` | `FILL.wireValue()` | 2 |
| `shouldHaveCorrectWireValueForCancelled` | `CANCELLED.wireValue()` | 3 (not FIX '4') |
| `shouldHaveCorrectWireValueForRejected` | `REJECTED.wireValue()` | 4 (not FIX '8') |
| `shouldHaveCorrectWireValueForReplace` | `REPLACE.wireValue()` | 5 |
| `shouldHaveCorrectWireValueForExpired` | `EXPIRED.wireValue()` | 6 |

### `CommandTypeTest`

**Tests:** `CommandType` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForNewOrder` | `NEW_ORDER.wireValue()` | 1 |
| `shouldHaveCorrectWireValueForCancel` | `CANCEL.wireValue()` | 2 |
| `shouldHaveCorrectWireValueForCancelReplace` | `CANCEL_REPLACE.wireValue()` | 3 |
| `shouldHaveCorrectWireValueForCancelAll` | `CANCEL_ALL.wireValue()` | 4 |
| `shouldHaveCorrectWireValueForStateTransition` | `STATE_TRANSITION.wireValue()` | 5 |
| `shouldHaveCorrectWireValueForKillSwitchSession` | `KILL_SWITCH_SESSION.wireValue()` | 6 |
| `shouldHaveCorrectWireValueForKillSwitchFirm` | `KILL_SWITCH_FIRM.wireValue()` | 7 |
| `shouldHaveCorrectWireValueForKillSwitchAccount` | `KILL_SWITCH_ACCOUNT.wireValue()` | 8 |

### `EventTypeTest`

**Tests:** `EventType` enum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValueForExecReport` | `EXEC_REPORT.wireValue()` | 1 |
| `shouldHaveCorrectWireValueForBookChanged` | `BOOK_CHANGED.wireValue()` | 2 |
| `shouldHaveCorrectWireValueForPriceReference` | `PRICE_REFERENCE.wireValue()` | 3 |
| `shouldHaveCorrectWireValueForPhaseChange` | `PHASE_CHANGE.wireValue()` | 4 |
| `shouldHaveCorrectWireValueForKillSwitchAck` | `KILL_SWITCH_ACK.wireValue()` | 5 |

### `RfqEnumTest`

**Tests:** `RfqSide`, `RfqCommandType`, `RfqEventType`, `RfqSessionState`, `TimerType`, `TradingMode`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveCorrectWireValuesForRfqSide` | All three values | BUY=0, SELL=1, TWO_WAY=2 |
| `shouldHaveCorrectWireValuesForRfqCommandType` | All five values | 1-5 sequential |
| `shouldHaveCorrectWireValuesForRfqEventType` | All six values | 1-6 sequential |
| `shouldHaveAllStatesForRfqSessionState` | Six enum values | OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED |
| `shouldHaveCorrectWireValuesForTimerType` | WINDOW_EXPIRED, QUOTE_EXPIRED | 1, 2 |
| `shouldHaveAllModesForTradingMode` | Three enum values | ORDER, RFQ, BOTH |
| `shouldHaveNoDuplicateWireValuesForRfqCommandType` | All wire values | All distinct |
| `shouldHaveNoDuplicateWireValuesForRfqEventType` | All wire values | All distinct |
| `shouldHaveNoDuplicateWireValuesForCommandType` | All wire values | 1-8, no collision |
| `shouldHaveNoDuplicateWireValuesForEventType` | All wire values | 1-5, no collision |
| `shouldHaveNoDuplicateWireValuesForExecType` | All wire values | 0-6, no collision |

### `RfqDisclosureFieldsTest`

**Tests:** `RfqDisclosure`, `GroupableField.RFQ_DISCLOSURE` and `RFQ_ANONYMOUS_MIN_DEALERS`, and the config records that carry them (T-0313)
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `theFieldsHaveStableNamesAndTypes` | The two group-able fields | `RfqDisclosure` and `Integer` types |
| `effectiveConfigBuiltWithoutTheFieldsIsAnonymousWithAMinimumOfOne` | Effective config without the fields | `ANONYMOUS`, minimum 1 |
| `theModelsSayWhenTheyNameTheOtherSide` | `namesWhileQuoting()`, `namesOnTheFill()` | Only `FULL_DISCLOSURE` names while quoting; all but `ANONYMOUS` name on the fill |

### `TransportContractTest`

**Tests:** `Transport<MatchingCommand, MatchingEvent>` interface contract
**Note:** Abstract base class; concrete subclasses in `market-transport` will extend this with the actual implementation under test. The abstract class lives in `market-api/src/test/java` and is re-exported as a `test-jar` artifact for use by downstream modules.
**Mocks:** none (tests use a concrete implementation supplied by the subclass)

```java
// Pattern: abstract factory method supplies the implementation
public abstract class TransportContractTest {
    protected abstract Transport<MatchingCommand, MatchingEvent> createTransport(int capacity);
}
```

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldReturnTrueWhenCommandSuccessfullySent` | Send one command to empty queue | `send()` returns `true` |
| `shouldReturnFalseWhenSendToFullTransport` | Fill to capacity then send one more | `send()` returns `false` without throwing |
| `shouldReturnNullWhenPollOnEmptyQueue` | `poll()` on empty transport | Returns `null` |
| `should_roundTrip_command_via_send_and_poll` | Send one command; poll it back | Polled event/command fields match sent fields |
| `should_drainUpToLimit_events` | Enqueue 5 events; `drain(h, 3)` | Handler called 3 times; returns 3 |
| `shouldDrainZeroWhenEmpty` | `drain(h, 10)` on empty transport | Handler never called; returns 0 |
| `shouldReturnFalseOnSendAfterClose` | `close()` then `send()` | Returns `false` |
| `shouldReturnNullOnPollAfterClose` | `close()` then `poll()` | Returns `null` |
| `shouldBeIdempotentOnClose` | `close()` twice | No exception thrown |
| `shouldProcessCommandsInFifoOrder` | Send 3 commands with identifiable orderId values | `poll()` returns them in send order |

### `MatchingEngineContractTest`

**Tests:** `MatchingEngine` interface contract
**Note:** Abstract base class; `ClobMatchingEngineTest` in `market-matching` will extend this.
**Mocks:** none

```java
public abstract class MatchingEngineContractTest {
    protected abstract MatchingEngine createEngine();
    protected abstract MatchingCommand newLimitOrder(int side, long price, long qty, long orderId, int instrumentId);
    protected abstract MatchingCommand cancel(long orderId, int instrumentId);
}
```

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldReturnNonNullListWhenSubmitted` | Any valid command | Return value is never `null` |
| `shouldReturnNewAckWhenNoMatchOnSubmit` | Buy limit with no opposing | Result contains `ExecType=NEW` event |
| `should_throwIllegalState_when_bookIsCrossedAfterProcessing` | Engine in crossed state | `IllegalStateException` thrown |
| `shouldInvalidateReturnedListOnNextSubmit` | Retain list reference; call submit again | List contents replaced (reference still valid but reflects new call) |
| `shouldReturnEmptyListWhenCancelUnknownOrder` | Cancel for `orderId` not in book | Result contains `ExecType=REJECTED` event |
| `shouldReturnFillEventsWhenMatchOccurs` | Crossing bid/ask orders | Fill events with non-zero `fillPrice` and `fillQuantity` |
| `shouldReturnRejectedEventWhenCancelReplaceUnknownOrder` | CancelReplace with unknown orderId | `ExecType=REJECTED` in result |
| `shouldReturnEmptyListForCancelAllWithNoOpenOrders` | `CancelAll` on empty engine | Empty result list |

### `LeaseManagerContractTest`

**Tests:** `LeaseManager` interface contract
**Note:** Abstract base class; `InMemoryLeaseManagerTest` in `market-matching` will extend this.
**Mocks:** none

```java
public abstract class LeaseManagerContractTest {
    protected abstract LeaseManager createLeaseManager();
}
```

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldReturnPositiveTokenWhenLeaseAcquired` | Fresh `LeaseManager`; `tryAcquire()` | Returns positive token |
| `shouldIndicateHeldWhenAcquired` | `tryAcquire()` succeeds | `isHeld()` = true |
| `shouldReturnCurrentTokenWhenLeaseHeld` | After `tryAcquire()` | `currentFencingToken()` equals returned token |
| `shouldReturnNegativeOneWhenAlreadyHeld` | `tryAcquire()` twice on same manager | Second call returns -1 |
| `shouldIndicateNotHeldAfterRelease` | Acquire then `release(token)` | `isHeld()` = false after release |
| `shouldPermitReacquisitionAfterRelease` | Acquire, release, acquire again | Second `tryAcquire()` returns positive token |
| `shouldIncrementTokenOnReacquisition` | Acquire, release, acquire | Second token > first token |
| `shouldNoOpOnHeartbeatWithStaleToken` | Acquire, then `heartbeat(token - 1)` | No exception; `isHeld()` unchanged |
| `shouldNoOpOnReleaseWithStaleToken` | Acquire, release with wrong token | `isHeld()` unchanged (still held or already released per impl contract) |
| `shouldBeThreadSafeForIsHeldAndCurrentFencingToken` | Concurrent `isHeld()` + `currentFencingToken()` reads | No data race / no exception |

### `ModuleDependencyTest`

**Tests:** `market-api` Maven dependency graph
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `shouldHaveNoThirdPartyCompileDependencies` | Inspect classpath entries visible at compile scope | Only `rt.jar` / JDK modules; zero third-party JARs |

**Implementation note:** This test uses the `ClassLoader.getSystemClassLoader().getURLs()` (or `ModuleLayer` API in Java 25) to enumerate compile-time classpath entries at test runtime. Any entry not from the JDK constitutes a failure. This test enforces the module constraint documented in section 1 of `market-api.md`.

---

## Integration Tests

`market-api` itself has no integration tests — it contains no I/O, no Spring beans, and no infrastructure. Integration tests that exercise `market-api` types (e.g., round-trip via an `InProcessTransport`) live in the `market-transport` integration test suite, which can extend `TransportContractTest`.

---

## Performance Tests (JMH)

### `SortedLongKeyMapBenchmark`

**Target:** `SortedLongKeyMap<ArrayDeque<Object>>`
**Location:** `market-api/src/test/java` (included in shaded benchmark JAR via `market-matching/pom.xml` JMH configuration; may alternatively be co-located in `market-matching` if the benchmark JAR is built there)
**Run command:** `java -jar benchmarks.jar SortedLongKeyMapBenchmark -f 1 -wi 5 -i 10`

| Benchmark Method | Metric | Baseline Target |
|------------------|--------|----------------|
| `benchmarkGet_existingKey` | throughput | > 200 M ops/sec (cache-resident array scan, N=50) |
| `benchmarkPut_existingKey` | throughput | > 50 M ops/sec (binary search + no shift for replace) |
| `benchmarkPut_newKey_midPoint` | throughput | > 20 M ops/sec (binary search + arraycopy shift, N=50) |
| `benchmarkForEach_fullIteration` | throughput | > 5 M ops/sec for N=50 entries; verifies no allocation per call |

**Benchmark state setup:**

```java
@State(Scope.Thread)
public static class MapState {
    SortedLongKeyMap<ArrayDeque<Object>> map;

    @Setup(Level.Trial)
    public void setup() {
        map = new SortedLongKeyMap<>(512);
        // Pre-populate 50 entries representing a realistic depth-of-book size
        for (int i = 0; i < 50; i++) {
            map.put(i * 100L, new ArrayDeque<>());
        }
    }
}
```

**Notes:**
- JMH `-prof gc` should be run to verify zero allocation per `forEach` call (N-03 contract).
- Baseline targets are for a single thread on a modern desktop CPU; matching-thread deployment targets the same single-threaded access pattern.

---

## Acceptance Criteria Coverage

`market-api` does not have per-feature acceptance criteria (it contains no features, only contracts). The tests here verify the architectural constraints that every downstream feature depends on.

| Constraint | Test Class | Test Method(s) | Notes |
|------------|-----------|----------------|-------|
| N-05: No crossed book (assertion contract) | `MatchingEngineContractTest` | `should_throwIllegalState_when_bookIsCrossedAfterProcessing` | Contract test any `MatchingEngine` implementation must satisfy |
| N-03: Allocation-free hot path — `SortedLongKeyMap` | `SortedLongKeyMapBenchmark` | `benchmarkForEach_fullIteration` with `-prof gc` | Zero allocation per `forEach` call |
| N-06: Independent testability of matching engine | `MatchingEngineContractTest` | All methods | Engine is fully testable against the interface alone |
| N-08: Extensibility via strategy interfaces | `TransportContractTest`, `MatchingEngineContractTest`, `LeaseManagerContractTest` | All contract methods | New implementations tested by extending the abstract test class |
| ADR-001: No cross-layer compile deps | `ModuleDependencyTest` | `shouldHaveNoThirdPartyCompileDependencies` | Zero third-party JAR dependencies enforced at test time |
| ADR-004: Transport/codec separation | `TransportContractTest` | `shouldReturnFalseOnSendAfterClose`, `shouldReturnNullOnPollAfterClose` | Transport contract is codec-agnostic |
| Wire value correctness (all `commandType` / `eventType` routing) | `CommandTypeTest`, `EventTypeTest`, `ExecTypeTest`, `RfqEnumTest` | All wire-value assertion methods | Prevents silent routing failures if a wire value is changed |
| `CommandType` 5–8 (kill switch / state transition) present | `CommandTypeTest` | `shouldHaveCorrectWireValueForStateTransition`, `shouldHaveCorrectWireValueForKillSwitchSession`, `shouldHaveCorrectWireValueForKillSwitchFirm`, `shouldHaveCorrectWireValueForKillSwitchAccount` | ADR traceable to Features 016 and 020 |
| `EventType` 4–5 (phase change / kill switch ack) present | `EventTypeTest` | `shouldHaveCorrectWireValueForPhaseChange`, `shouldHaveCorrectWireValueForKillSwitchAck` | No collision between feature 016 (=4) and 020 (=5) |
| `pendingReplace` flag semantics | `OrderContextTest` | `should_notClearPendingReplace_when_partialFillArrives`, `should_clearPendingReplace_*` | Session layer depends on this for duplicate cancel-replace rejection |
| Bid key encoding convention (`Long.MAX_VALUE - price`) | `SortedLongKeyMapTest` | `shouldHandleBidPriceKeyConvention` | Ensures descending price iteration for bids works correctly |

---

## Test Configuration

All tests in `market-api` are pure unit tests. No Spring context, no file I/O, no network.

```yaml
# No application.yml needed for market-api tests.
# JUnit 5 tags for selective execution:
#   @Tag("unit")   — all test classes except benchmarks
#   @Tag("perf")   — JMH benchmarks (not run during mvn test)
```

Maven Surefire configuration (in `market-api/pom.xml`):

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-surefire-plugin</artifactId>
  <configuration>
    <!-- Exclude abstract contract base classes from direct execution -->
    <excludes>
      <exclude>**/*ContractTest.java</exclude>
    </excludes>
  </configuration>
</plugin>
```

Contract test base classes (`TransportContractTest`, `MatchingEngineContractTest`, `LeaseManagerContractTest`) must be packaged in a `test-jar` artifact so downstream modules can extend them:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-jar-plugin</artifactId>
  <executions>
    <execution>
      <goals><goal>test-jar</goal></goals>
    </execution>
  </executions>
</plugin>
```

Downstream modules (e.g., `market-transport`, `market-matching`) declare:

```xml
<dependency>
  <groupId>com.soliscode</groupId>
  <artifactId>market-api</artifactId>
  <type>test-jar</type>
  <scope>test</scope>
</dependency>
```

---

## Gaps and Risks

| Area | Gap | Mitigation |
|------|-----|------------|
| `SortedLongKeyMap` allocation contract | The `shouldIterateAllEntriesWhenFullCapacity` and `benchmarkForEach_fullIteration` tests assert no allocation indirectly via JMH `-prof gc`. A unit-level allocation assertion (e.g., using a custom `AllocationRecorder`) would be more precise but requires instrumentation not available in standard JUnit 5. | JMH gc profiler is sufficient for N-03 validation; document expectation in test comments. |
| `ModuleDependencyTest` implementation | Enumerating compile-scope dependencies from within the running JVM is environment-dependent (module path vs classpath). Java 25 module system may require using `ModuleLayer` instead of `ClassLoader.getSystemClassLoader().getURLs()`. | Prototype the approach at implementation time; fall back to a Maven Enforcer rule if in-JVM reflection is unreliable. |
| Contract test reuse across modules | Abstract contract tests must be packaged as `test-jar` and declared as `test`-scope dependencies in consuming modules. This is an unconventional Maven pattern that may require explicit configuration. | Documented in the Test Configuration section; validated during `market-transport` module implementation. |
| `MatchingEngineContractTest` crossed-book trigger | The contract test must trigger a crossed-book state without depending on internal implementation details of the engine. This may be difficult to achieve through the public `submit()` API alone without cooperation from the concrete engine. | The contract test may need a protected `injectCrossedState()` hook that concrete test subclasses implement; or the test may simply document that the crossed-book invariant is verified in the concrete implementation test rather than the abstract contract. |
| `OrderContext` field completeness | `OrderContext` has many fields; the test covers the semantically important ones (`pendingReplace`, cumulative fields). Trivial accessor tests for static fields (`senderCompId`, `symbol`, etc.) are intentionally omitted. | Cover static-field round-trips via `OrderContextBuilder` in `shouldStoreAndRetrieveAllFixFields`; individual getter/setter tests not warranted. |
