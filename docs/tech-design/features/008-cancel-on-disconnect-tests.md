# Test Design: Feature 008 — Cancel on Disconnect

> Source: docs/system-design/features/008-cancel-on-disconnect/requirements.md, docs/system-design/features/008-cancel-on-disconnect/design.md, docs/tech-design/features/008-cancel-on-disconnect.md, docs/tech-design/reference/build-and-test.md, docs/tech-design/reference/java-conventions.md, docs/tech-design/reference/framework-patterns.md, docs/system-design/system/constitution.md
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Class | Module | Category | AC Coverage |
|-------|--------|----------|-------------|
| `CancelOnDisconnectHandlerTest` | `market-session` | Unit | AC-COD-01, AC-COD-03, AC-COD-07, AC-COD-08 |
| `PendingCancelAllRegistryTest` | `market-session` | Unit | AC-COD-04, AC-COD-05, AC-COD-08, AC-COD-13, AC-COD-14, AC-COD-15 |
| `OrderContextStoreCountNonTerminalTest` | `market-session` | Unit | AC-COD-01 (precondition: pendingCount snapshot) |
| `OrderManagerCancelAllTest` | `market-matching` | Unit | AC-COD-01, AC-COD-07, AC-COD-09 |
| `InstrumentProcessorCoalescingTest` | `market-matching` | Unit | AC-COD-01 (BookChanged coalescing), AC-COD-09 |
| `AuditEventConsumerCodTest` | `market-audit` | Unit | AC-COD-05, AC-COD-06, AC-COD-07 |
| `CodIntegrationTest` | `market-app` | Integration | AC-COD-01, AC-COD-02a, AC-COD-04, AC-COD-05, AC-COD-06 |
| `CodHeartbeatTimeoutTest` | `market-app` | Integration | AC-COD-02b |
| `CodReconnectGateTest` | `market-app` | Integration | AC-COD-04, AC-COD-05 |
| `CodResendRequestTest` | `market-app` | Integration | AC-COD-06 |
| `CodDoubleCancelAllTest` | `market-app` | Integration | AC-COD-09 |
| `CodFalseMarketCloseTest` | `market-app` | Integration | AC-COD-10 |
| `CancelAllThroughputBenchmark` | `market-matching` | JMH | N-02 / throughput baseline |

---

## Fixtures and Builders

### `CancelOnDisconnectFixtures`

Located in `market-session` test sources. Provides static factory methods to reduce boilerplate across unit tests.

```java
// Builds an OrderContext for a session with the given orderId and non-terminal status
static OrderContext activeContext(long orderId, int sessionId, String senderCompId, String targetCompId)

// Builds a terminal (CANCELLED) OrderContext
static OrderContext cancelledContext(long orderId, int sessionId)

// Builds a quickfix.SessionID from sender and target comp IDs
static quickfix.SessionID fixSessionId(String sender, String target)
```

### `MatchingCommandBuilder` (test utility)

Located in `market-api` or `market-matching` test sources. Wraps `MutableMatchingCommand` to fluently construct test commands.

```java
// Builds a CancelAll command (commandType=4) for a given sessionId
static MatchingCommand cancelAll(int sessionId)

// Builds a NewOrder command for a given sessionId and orderId
static MatchingCommand newOrder(int sessionId, long orderId, Side side, long price, long qty)
```

### `AuditEventConsumerBuilder` (test utility)

Constructs an `AuditEventConsumer` with all optional parameters nullable except `eventSource` and `tradeRecordWriter`, to avoid repetitive null-filling in unit tests.

```java
AuditEventConsumerBuilder withNotifier(CodCompletionNotifier notifier)
AuditEventConsumerBuilder withOrderContextStore(OrderContextStore store)
AuditEventConsumerBuilder withExecutionReportBuilder(ExecutionReportBuilder erb)
AuditEventConsumerBuilder withQfjMessageStoreWriter(QfjMessageStoreWriter writer)
AuditEventConsumer build()
```

### `PendingCancelAllRegistryAssert` (custom AssertJ assertion)

```java
// Asserts that the registry contains an entry for (sender, target)
PendingCancelAllRegistryAssert isBlocked(String sender, String target)

// Asserts that no entry exists for (sender, target)
PendingCancelAllRegistryAssert isUnblocked(String sender, String target)

// Asserts that the given sessionId integer is recorded as in-use
PendingCancelAllRegistryAssert containsSessionId(int sessionId)
```

### `InProcessTopologyHarness` (integration test harness)

Used by all `market-app` integration tests. Starts a full Topology A context (single-process, in-memory, no persistence) with:
- One `MarketAcceptor` on a random port
- One `MatchingThreadPool` with a single thread
- One `AuditEventConsumer` wired to a `CodCompletionNotifier` that delegates to `PendingCancelAllRegistry`
- A controllable `TradingScheduler` stub for market-open/close signals

Provides:
```java
FIXClientDriver connectClient(String sender, String target) // test FIX client
void disconnectClient(FIXClientDriver client)               // clean Logout
void dropTcpConnection(FIXClientDriver client)              // abrupt socket close (FIN/ACK)
void waitForRegistryEmpty(String sender, String target, Duration timeout)
void advanceClock(Duration d)  // for heartbeat-timeout tests
```

### `FIXClientDriver` (test FIX client)

Thin QuickFIX/J `Application` implementation used only in integration tests. Provides:
```java
void submitNewOrder(String clOrdId, String symbol, Side side, double price, int qty)
List<Message> receivedReports()
void sendResendRequest(int beginSeqNo, int endSeqNo)
void logoutAndWait(Duration timeout)
```

---

## Unit Tests

### `CancelOnDisconnectHandlerTest`

**Setup:** Mocks all four constructor dependencies: `ParticipantRegistry`, `OrderContextStore`, `SessionDispatcher`, `PendingCancelAllRegistry`.

---

**`onDisconnect_codEnabled_withOpenOrders_broadcastsCancelAllAndRegisters`**

Scenario: CoD=true; `OrderContextStore.countNonTerminal()` returns 3.

Assertions:
- `SessionDispatcher.removeSpsc(sessionId)` called once.
- `SessionDispatcher.dispatch(cmd)` called once with a `MatchingCommand` where `commandType()==4` and `sessionId()==expectedSessionId`.
- `PendingCancelAllRegistry.register(sessionId, sender, target, 3)` called once.

---

**`onDisconnect_codDisabled_noDispatchNoRegistration`** — AC-COD-03

Scenario: `ParticipantRegistry.isCodEnabled()` returns false.

Assertions:
- `SessionDispatcher.dispatch()` never called.
- `PendingCancelAllRegistry.register()` never called.
- `SessionDispatcher.removeSpsc()` is still called (SPSC teardown is unconditional).

---

**`onDisconnect_codEnabled_noOpenOrders_skipsAll`**

Scenario: CoD=true; `OrderContextStore.countNonTerminal()` returns 0.

Assertions:
- `SessionDispatcher.dispatch()` never called.
- `PendingCancelAllRegistry.register()` never called.
- `SessionDispatcher.removeSpsc()` still called.

---

**`onDisconnect_cancelAllFieldsZeroExceptCommandTypeAndSessionId`**

Scenario: CoD=true; one open order.

Assertion: the `MatchingCommand` captured via `ArgumentCaptor` has `instrumentId()==0`, `orderId()==0`, `price()==0`, `quantity()==0`, `side()==0`.

---

**`onDisconnect_queueFull_registersInPendingAnyway`**

Scenario: `SessionDispatcher.dispatch()` returns false (queue full).

Assertion: `PendingCancelAllRegistry.register()` is still called (gate blocks reconnect until operator intervention).

---

### `PendingCancelAllRegistryTest`

**`register_thenContains_returnsTrue`**

Registers `("MARKET", "CLIENT1", sessionId=5, pendingCount=2)`. Asserts `contains("MARKET", "CLIENT1")` returns true and `containsSessionId(5)` returns true.

---

**`decrementToZero_removesEntry`** — AC-COD-05

Registers with `pendingCount=1`. Calls `decrementAndClearIfZero("MARKET", "CLIENT1")` once. Asserts `contains("MARKET", "CLIENT1")` returns false and `containsSessionId(5)` returns false.

---

**`decrementPartial_entryStillPresent`**

Registers with `pendingCount=3`. Calls `decrementAndClearIfZero()` twice. Asserts `contains()` still returns true.

---

**`contains_absentKey_returnsFalse`**

Asserts `contains("MARKET", "UNKNOWN")` returns false on an empty registry.

---

**`register_multipleSessionsConcurrently_noLostDecrements`**

Registers 10 sessions each with `pendingCount=100`. 10 threads each decrement their assigned session 100 times concurrently. After all threads finish, asserts all 10 entries are removed. Uses `CountDownLatch` for synchronised start.

---

**`sessionIdWrapAround_skipsInUseId`** — AC-COD-08

Registers sessionId=42. Simulates `allocateSessionId()` probing: asserts `containsSessionId(42)` returns true (would be skipped) and `containsSessionId(43)` returns false (usable).

---

### `OrderContextStoreCountNonTerminalTest`

**`countNonTerminal_mixedStatuses_returnsOnlyActiveCount`**

Adds 5 `OrderContext` entries for sessionId=1: 3 with status OPEN/PARTIALLY_FILLED (non-terminal), 2 with status CANCELLED/FILLED (terminal). Asserts `countNonTerminal(1) == 3`.

---

**`countNonTerminal_emptyStore_returnsZero`**

Empty `OrderContextStore`. Asserts `countNonTerminal(99) == 0`.

---

**`countNonTerminal_differentSessionId_returnsZero`**

Adds entries for sessionId=1 only. Asserts `countNonTerminal(2) == 0`.

---

### `OrderManagerCancelAllTest`

**Setup:** Constructs an `OrderManager` with pre-allocated pools (`OrderStatePool`, `OrderEntryPool`). Uses a real `OrderBook` and `StopList`. Uses a mock `MatchingEngine` and a capturing `EventEmitter`.

---

**`processCancelAll_cancelsAllBookOrders_emitsOneCancelledPerOrder`** — AC-COD-01

Places 3 resting limit orders (sessionId=5) in the book across 2 price levels. Issues `CANCEL_ALL` for sessionId=5. Asserts:
- `EventEmitter` received 3 `ExecType=Cancelled` events, each with the correct `orderId`.
- `OrderBook` has no remaining entries for any of those orderIds.
- `OrderStatePool` has had all 3 `OrderState` instances returned (poolSize unchanged).

---

**`processCancelAll_cancelsStopListOrders`** — AC-COD-01 (stop-list scope from requirements)

Places 2 stop orders in the `StopList` for sessionId=5. Issues `CANCEL_ALL`. Asserts both stop orders receive `ExecType=Cancelled` events and are removed from the `StopList`.

---

**`processCancelAll_alreadyFilledOrder_skippedIdempotently`** — AC-COD-09

Places 2 orders. Manually marks one as FILLED. Issues `CANCEL_ALL`. Asserts only 1 `Cancelled` event is emitted (the filled order is skipped).

---

**`processCancelAll_secondCallForSameSession_noEvents`** — AC-COD-09

Issues `CANCEL_ALL` for sessionId=5 twice. Asserts second invocation emits zero events.

---

**`processCancelAll_racingFill_fillCountsAsResolution`** — AC-COD-07

Places one order. Directly transitions its `OrderState` to FILLED (simulating a fill arriving before the CancelAll). Issues `CANCEL_ALL`. Asserts zero `Cancelled` events emitted and `sessionOrders` entry is cleaned up.

---

**`processCancelAll_differentSession_unaffected`**

Places orders for sessionId=5 and sessionId=6. Issues `CANCEL_ALL` for sessionId=5 only. Asserts sessionId=6 orders remain in the book.

---

### `InstrumentProcessorCoalescingTest`

**Setup:** Uses a real `InstrumentProcessor` with a real `OrderManager` and a capturing `BookChangedEmitter`. Owns 2 instruments (ids 1 and 2).

---

**`cancelAll_suppressesPerCancelBookChanged_emitsOnePerAffectedInstrument`**

Places 5 orders across instruments 1 and 2 for sessionId=3. Processes `CANCEL_ALL`. Asserts:
- Exactly 2 `BookChanged` events emitted (one per instrument).
- No `BookChanged` event has a timestamp between the first and last `Cancelled` events (i.e., none were emitted mid-cancellation).

---

**`cancelAll_unaffectedInstrument_noBookChanged`**

Places orders only for instrument 1. Processes `CANCEL_ALL`. Asserts exactly 1 `BookChanged` event emitted (instrument 1 only; no event for instrument 2).

---

**`cancelAll_noOpenOrders_noBookChanged`**

No resting orders for the target session. Processes `CANCEL_ALL`. Asserts zero `BookChanged` events emitted.

---

### `AuditEventConsumerCodTest`

**Setup:** Uses `AuditEventConsumerBuilder` with mocked `OrderContextStore`, `ExecutionReportBuilder`, `QfjMessageStoreWriter`, and a capturing `CodCompletionNotifier`. Drains events from an in-memory `SpscArrayQueue`.

---

**`cancelledEvent_forPendingSession_storesReportAndNotifies`** — AC-COD-05, AC-COD-06

Enqueues an `ExecType=Cancelled` `MatchingEvent` for orderId=100. `OrderContextStore.get(100)` returns a valid `OrderContext`. Processes the event.

Assertions:
- `ExecutionReportBuilder.buildCancelled()` called once.
- `QfjMessageStoreWriter.store()` called once with the built report.
- `CodCompletionNotifier.onCodComplete("MARKET", "CLIENT1")` called once.

---

**`fillEvent_forPendingSession_notifiesCompletion`** — AC-COD-07

Enqueues an `ExecType=Fill` event for a session in the `PendingCancelAllRegistry`. Processes the event.

Assertions:
- `TradeRecordWriter.write()` called (normal fill handling).
- `CodCompletionNotifier.onCodComplete()` called once (fill counts toward `pendingCount` resolution).

---

**`cancelledEvent_orderContextMissing_notifiesAnywayToPreventStuckGate`**

Enqueues a `Cancelled` event where `OrderContextStore.get()` returns null.

Assertions:
- `QfjMessageStoreWriter.store()` not called (no report to store).
- `CodCompletionNotifier.onCodComplete()` still called once (count must still decrement to avoid stuck gate).

---

**`cancelledEvent_codNotifierNull_noNullPointerException`**

Constructs `AuditEventConsumer` with `codCompletionNotifier=null`. Enqueues a `Cancelled` event. Asserts no exception thrown.

---

**`fillEvent_notInPendingRegistry_notifierNotCalled`**

Enqueues a fill event for a session that has no entry in `PendingCancelAllRegistry`.

Assertion: `CodCompletionNotifier.onCodComplete()` never called.

---

## Integration Tests

All integration tests use `InProcessTopologyHarness` in Topology A (single-process, in-memory). No persistence or Chronicle Queue is active. Run with `@Tag("integration")`.

---

### `CodIntegrationTest`

---

**`cleanLogout_withOpenOrders_cancelAllOrdersAndConfirmReports`** — AC-COD-01

1. Connect CLIENT1 (CoD=true).
2. Submit 3 limit orders; await `ExecType=New` for each.
3. Call `client.logoutAndWait()`.
4. Await `harness.waitForRegistryEmpty("MARKET", "CLIENT1", Duration.ofSeconds(5))`.
5. Connect CLIENT1 again (new session).
6. Send `ResendRequest(1, 0)`.
7. Receive all replayed messages; assert exactly 3 `ExecType=Cancelled` reports are among them.

---

**`socketClose_withOpenOrders_cancelAllTriggered`** — AC-COD-02a

1. Connect CLIENT1 (CoD=true); submit 2 orders.
2. Call `harness.dropTcpConnection(client)` (abrupt socket close, no FIX Logout).
3. Await `waitForRegistryEmpty` with a timeout of `HeartBtInt + 5 s`.
4. Assert QFJ `MessageStore` contains 2 `Cancelled` reports.

---

**`reconnectDuringPendingCancelAll_receivesLogout`** — AC-COD-04

1. Connect CLIENT1 (CoD=true); submit 2 orders.
2. Introduce a pause in `AuditEventConsumer` processing (delay injected via test hook) to hold the registry populated.
3. Call `client.logoutAndWait()`.
4. Immediately attempt a second `connectClient("MARKET", "CLIENT1")`.
5. Assert the second connect receives a FIX `Logout` (RejectLogon) within 2 s.
6. Release the pause; await `waitForRegistryEmpty`.
7. Assert a third `connectClient()` succeeds.

---

**`reconnectAfterRegistryCleared_succeeds`** — AC-COD-05

1. Connect CLIENT1; submit 1 order; disconnect cleanly.
2. Await `waitForRegistryEmpty`.
3. Connect CLIENT1 again; assert Logon response (no Logout received).

---

**`resendRequest_deliversCancelledReports`** — AC-COD-06

1. Connect CLIENT1; submit 3 orders (sequence numbers 2, 3, 4); disconnect.
2. Await registry clear.
3. Reconnect; send `ResendRequest(5, 0)` (covering the gap).
4. Assert `receivedReports()` contains 3 messages with `ExecType=Cancelled`, each with the correct `ClOrdID`.

---

### `CodHeartbeatTimeoutTest`

**`heartbeatTimeout_triggersCancelAll`** — AC-COD-02b

1. Connect CLIENT1 with `HeartBtInt=5`; submit 2 orders.
2. Stop the client from sending any FIX messages (freeze the connection without closing the socket).
3. Advance the harness clock by `2 × HeartBtInt + 1 s` to trigger QFJ heartbeat timeout.
4. Await `waitForRegistryEmpty("MARKET", "CLIENT1", Duration.ofSeconds(15))`.
5. Assert 2 `Cancelled` reports in `MessageStore`.

Note: Uses a clock-injectable QFJ `SystemTime` adapter or integrates with the harness's `advanceClock()` hook. If QFJ does not support injectable time in the test environment, this test uses a real wall-clock sleep with `HeartBtInt=2 s` to bound test duration to ~10 s.

---

### `CodDoubleCancelAllTest`

**`doubleCancel_codAndMarketClose_idempotent_noExtraReports`** — AC-COD-09

1. Connect CLIENT1 (CoD=true) with 3 open orders.
2. Simultaneously: trigger clean Logout (CoD path) and call `harness.triggerMarketClose()` (scheduler path).
3. Await `waitForRegistryEmpty`.
4. Assert `MessageStore` contains exactly 3 `Cancelled` reports (not 6).

---

### `CodFalseMarketCloseTest`

**`codFalse_disconnect_ordersRemainInBook`** — AC-COD-03

1. Connect CLIENT2 (CoD=false); submit 2 orders.
2. Disconnect cleanly.
3. Assert `OrderBook` for the relevant instrument still contains both orders.
4. Assert `PendingCancelAllRegistry` has no entry for CLIENT2.

---

**`codFalse_marketClose_ordersAreKilled`** — AC-COD-10

1. Connect CLIENT2 (CoD=false); submit 2 GTC orders; disconnect.
2. Reconnect CLIENT2; submit 1 more GTC order.
3. Trigger `harness.triggerMarketClose()`.
4. Await reports on the reconnected session.
5. Assert all 3 orders receive `ExecType=Cancelled` reports.

---

### `CodSessionIdIsolationTest`

**`newSessionAfterCod_freshSessionId_oldCancelAllDoesNotAffectNewOrders`** — AC-COD-08

1. Connect CLIENT1 (sessionId assigned = S1); submit order O1.
2. Disconnect; await registry clear.
3. Reconnect CLIENT1 (sessionId assigned = S2, S2 ≠ S1); submit order O2.
4. Assert O2 receives `ExecType=New` and is resting in the book.
5. Inject a synthetic `CancelAll(S1)` directly into the MPSC queue.
6. Assert O2 is NOT cancelled (CancelAll targeted S1, not S2).

---

## Performance Tests (JMH)

### `CancelAllThroughputBenchmark`

**Location:** `market-matching/src/test/java/.../CancelAllThroughputBenchmark.java`

**Run:** `java -jar market-matching/target/benchmarks.jar -f 1 -wi 5 -i 10 -t 1`

---

**`benchmarkCancelAll_1000Orders`**

State setup:
- Pre-fill `OrderManager` with 1000 resting limit orders for a single `sessionId`, distributed across 10 price levels in one `OrderBook`.
- Pre-allocate `OrderStatePool` and `OrderEntryPool` large enough to hold all orders.
- Pre-construct a `MutableMatchingCommand` with `commandType=4`.

Benchmark body:
```
@Benchmark
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public void cancelAll_1000Orders(BenchmarkState state) {
    state.orderManager.processCancelAll(
        state.sessionId, state.instrumentId,
        state.orderBook, state.stopList, state.devNullEmitter);
    state.teardownAndReinstate(); // restore pool state between iterations
}
```

Target: completing 1000-order `CancelAll` in < 1 ms per invocation at warm JIT (p99 ≤ 1 ms), consistent with the N-01 latency budget. Throughput mode expresses this as operations/second; target ≥ 1,000 ops/s.

---

**`benchmarkCancelAll_stopListOnly_500Orders`**

Same setup but orders are placed in `StopList` rather than `OrderBook`. Validates stop-list cancellation is equally fast.

---

**`benchmarkPendingCancelAllRegistry_decrementThroughput`**

Measures concurrent decrement throughput of `PendingCancelAllRegistry` under contention from 4 threads, each calling `decrementAndClearIfZero()` for their own session entry. Baseline: ≥ 1,000,000 decrements/second aggregate (this operation is off the matching hot path but must not become a bottleneck when many sessions disconnect concurrently).

---

## Acceptance Criteria Coverage

| AC ID | Criterion | Test(s) | Category |
|-------|-----------|---------|----------|
| AC-COD-01 | Clean Logout triggers CancelAll for all open orders when CoD=true | `CancelOnDisconnectHandlerTest#onDisconnect_codEnabled_withOpenOrders_*`, `OrderManagerCancelAllTest#processCancelAll_cancelsAllBookOrders_*`, `CodIntegrationTest#cleanLogout_*` | Unit + Integration |
| AC-COD-02a | TCP FIN/ACK disconnect triggers CancelAll when CoD=true | `CodIntegrationTest#socketClose_withOpenOrders_cancelAllTriggered` | Integration |
| AC-COD-02b | Heartbeat timeout triggers CancelAll; fires after QFJ detection cycle | `CodHeartbeatTimeoutTest#heartbeatTimeout_triggersCancelAll` | Integration |
| AC-COD-03 | No CancelAll sent when CoD=false | `CancelOnDisconnectHandlerTest#onDisconnect_codDisabled_noDispatchNoRegistration`, `CodFalseMarketCloseTest#codFalse_disconnect_ordersRemainInBook` | Unit + Integration |
| AC-COD-04 | Reconnect attempt during pending CancelAll receives Logout | `PendingCancelAllRegistryTest#register_thenContains_returnsTrue`, `CodIntegrationTest#reconnectDuringPendingCancelAll_receivesLogout` | Unit + Integration |
| AC-COD-05 | Reconnect succeeds after all CoD Cancelled events processed | `PendingCancelAllRegistryTest#decrementToZero_removesEntry`, `AuditEventConsumerCodTest#cancelledEvent_forPendingSession_storesReportAndNotifies`, `CodIntegrationTest#reconnectAfterRegistryCleared_succeeds` | Unit + Integration |
| AC-COD-06 | Reconnecting client receives ExecType=Cancelled via ResendRequest | `AuditEventConsumerCodTest#cancelledEvent_forPendingSession_storesReportAndNotifies`, `CodIntegrationTest#resendRequest_deliversCancelledReports` | Unit + Integration |
| AC-COD-07 | Racing fill resolves correctly; pendingCount decremented | `OrderManagerCancelAllTest#processCancelAll_racingFill_*`, `AuditEventConsumerCodTest#fillEvent_forPendingSession_notifiesCompletion` | Unit |
| AC-COD-08 | New session assigned fresh sessionId; old orders unaffected | `PendingCancelAllRegistryTest#sessionIdWrapAround_skipsInUseId`, `CodSessionIdIsolationTest#newSessionAfterCod_freshSessionId_*` | Unit + Integration |
| AC-COD-09 | Double CancelAll idempotent; no duplicate reports | `OrderManagerCancelAllTest#processCancelAll_secondCallForSameSession_noEvents`, `CodDoubleCancelAllTest#doubleCancel_codAndMarketClose_idempotent_*` | Unit + Integration |
| AC-COD-10 | CoD=false sessions have GTC orders cancelled at market close | `CodFalseMarketCloseTest#codFalse_marketClose_ordersAreKilled` | Integration |

---

## Test Configuration

### YAML (Topology A test harness)

```yaml
market:
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
  persistence:
    enabled: false
  metrics:
    enabled: false
  order-entry:
    port: 0           # random port; harness reads assigned port after startup
  market-data:
    port: 0
    depth: 1
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
  sessions:
    tcp-keepalive-idle-seconds: 0  # disabled in unit/integration tests
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      heartbeat-interval: 5       # short interval to bound timeout-test duration
      cancel-on-disconnect: true
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      heartbeat-interval: 5
      cancel-on-disconnect: false
```

### JUnit 5 Tags

| Tag | Usage |
|-----|-------|
| `@Tag("unit")` | `CancelOnDisconnectHandlerTest`, `PendingCancelAllRegistryTest`, `OrderContextStoreCountNonTerminalTest`, `OrderManagerCancelAllTest`, `InstrumentProcessorCoalescingTest`, `AuditEventConsumerCodTest` |
| `@Tag("integration")` | All `market-app` integration tests |
| `@Tag("slow")` | `CodHeartbeatTimeoutTest` (wall-clock dependent; may take ≥10 s) |

Unit tests run on every build (`mvn test`). Integration tests are tagged `integration`; exclude `slow` tests in fast-feedback builds:

```bash
mvn test -Dgroups="unit"                        # unit tests only
mvn test -Dgroups="unit,integration"            # unit + integration (excludes slow)
mvn test -Dgroups="unit,integration,slow"       # full suite including heartbeat-timeout test
```

### Maven Module Placement

| Test Class | Maven Module |
|-----------|-------------|
| `CancelOnDisconnectHandlerTest` | `market-session` |
| `PendingCancelAllRegistryTest` | `market-session` |
| `OrderContextStoreCountNonTerminalTest` | `market-session` |
| `OrderManagerCancelAllTest` | `market-matching` |
| `InstrumentProcessorCoalescingTest` | `market-matching` |
| `AuditEventConsumerCodTest` | `market-audit` |
| All `Cod*IntegrationTest` classes | `market-app` |
| `CancelAllThroughputBenchmark` | `market-matching` |

---

## Gaps and Risks

### Gap: No TCP-level network fault injection in unit tests

AC-COD-02a requires simulating a raw socket close (FIN/ACK without a FIX Logout). The `InProcessTopologyHarness.dropTcpConnection()` method must wrap an actual loopback TCP socket, not an in-process queue. This requires the test harness to spin up a real QFJ acceptor on a loopback port — which is Topology A with a real TCP transport rather than `InProcessTransport`. Consider adding a `TopologyATcpHarness` that uses `SocketTransport` only for the FIX session port, keeping all other layers in-process.

### Gap: Heartbeat timeout test relies on QFJ internal timing

`CodHeartbeatTimeoutTest` cannot control QFJ's internal heartbeat timer without patching or replacing `SystemTime`. If QFJ does not expose an injectable `SystemTime`, the test must sleep in real wall-clock time. Annotate with `@Tag("slow")` and document the `HeartBtInt=2 s` minimum to keep total test time under 15 s. Investigate `quickfix.SystemTime` for injectability in QFJ 2.x.

### Gap: `AuditEventConsumer` cross-thread `OrderContextStore` access is design-level, not test-level

The cross-thread read documented in the tech design (`AuditEventConsumer` reads `OrderContextStore` after session teardown) cannot be directly tested by a unit test. A data-race detection tool (e.g., `ThreadSanitizer` via native agent, or a Mockito verify-ordering approach) would be needed to confirm ordering. Document this gap and rely on the integration tests and code-review requirement from the tech design.

### Gap: `BookChanged` coalescing timing assertion

`InstrumentProcessorCoalescingTest` asserts that no `BookChanged` is emitted mid-cancellation. This is straightforward to assert via event ordering in the `BookChangedEmitter` capture list. However, if the `InstrumentProcessor` is refactored to be asynchronous in a future version, this assertion would need to change. Mark the test with a comment indicating the determinism assumption.

### Risk: `PendingCancelAllRegistry` stuck-gate scenario

The error-handling note in the tech design identifies a risk: if `OrderContextStore.get()` returns null for every order in a cancelled session, `pendingCount` could get stuck unless the simpler "always call `onCodComplete` per Cancelled event" approach is used. The test `AuditEventConsumerCodTest#cancelledEvent_orderContextMissing_notifiesAnywayToPreventStuckGate` directly validates the chosen safe path. This test is critical and must not be skipped.

### Risk: SessionId wrap-around race

The `sessionIdWrapAround_skipsInUseId` unit test covers correctness of `containsSessionId()`. The concurrent wrap-around scenario (wrap occurring while a `decrementAndClearIfZero` call is in flight) is harder to test deterministically. The `ConcurrentHashMap` + `AtomicInteger` design makes this safe by construction; a comment in `PendingCancelAllRegistryTest` should reference this and explain why explicit race testing is not necessary.
