# System Test Design

> Tier: End-to-end system tests against a fully running market application
> Test framework: JUnit 5 + AssertJ + QuickFIX/J (initiator) + Spring Boot Test
> Modules: `market-system-tests`, `market-test-support`

---

## Overview

System tests exercise the entire market application from the external FIX wire interface inward — through the session layer, sequencer, matching engine, and back out via execution reports and market data snapshots. They are end-to-end tests in the truest sense: a real QuickFIX/J initiator sends FIX messages to a running acceptor, and assertions are made on the FIX messages received back. No production code is mocked or substituted; the full Spring Boot application context runs as it would in production.

System tests are distinct from the module-level integration tests in `docs/tech-design/integration-tests.md` in two important ways. First, they operate entirely through the external FIX wire API — there is no `InProcessMatchingDriver` white-box access to order book state. All assertions are made on FIX messages alone, as a real participant would observe them. Second, they are structured to run against multiple topologies via parameterized base classes: the same test body can verify the same acceptance criteria against both Topology A (in-process transport) and Topology B (two Spring Boot contexts connected over loopback sockets). This topology-parameterization is the primary reason system tests exist as a separate tier.

The rollout is phased. Phase 1 delivers Topology A coverage using `@SpringBootTest` with `InProcessTransport` and no persistence. Phase 2 adds Topology B by spinning up two Spring Boot contexts in a single JVM (one with the session profile, one with the matching profile) connected over loopback TCP sockets. Phase 3 — Testcontainers multi-container — is held in reserve for the point at which full process isolation becomes a hard CI requirement; it is not currently planned and its design is deferred.

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Separate module | `market-system-tests` Maven module excluded from `mvn test` | System tests must not slow the standard build loop; they run in a dedicated CI stage or on demand |
| Shared test infrastructure | `market-test-support` Maven module | `FIXTestClient`, builders, and assertions are reused by both `market-system-tests` and individual module integration tests; a single module avoids duplication |
| Naming | "system tests" not "integration tests" | The module-level tier already uses the name "integration tests"; "system tests" reflects the external-API, full-stack scope |
| Phase 1 topology | Topology A only — `@SpringBootTest`, `InProcessTransport`, no persistence | Eliminates all socket, process, and database dependencies from the initial CI stage |
| Phase 2 topology | Two Spring Boot contexts in one JVM over loopback sockets | More representative than in-process but avoids Docker and multi-process CI machinery |
| Phase 3 topology | Testcontainers multi-container — deferred | Deferred until full process isolation becomes a CI requirement |
| Parameterized topology | Same test body parameterized over topology via JUnit 5 `@ParameterizedTest` and base classes | Prevents topology-specific test drift; acceptance criteria are topology-independent |
| FIX test client | QuickFIX/J initiator with `ClOrdID → CompletableFuture<ExecutionReport>` correlation | Highest-priority infrastructure piece; enables clean `send(…)` / `await(…)` API without `Thread.sleep` |
| FIX message builders | Fluent per-message-type builders for `NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest` | Reduces boilerplate in test methods; ensures required fields are always populated |
| Market data client | FIX port B initiator with instrument-keyed snapshot/update awaiting | Enables assertions on book depth after fills without white-box access |
| Base test classes | `TopologyASystemTest` and `TopologyBSystemTest` handling context lifecycle | Hides `@SpringBootTest`, `@DynamicPropertySource`, random port wiring, and client lifecycle from test methods |
| Custom AssertJ assertions | `ExecutionReportAssert` and `MarketDataSnapshotAssert` | Readable one-liner assertions; type-safe field access over raw QuickFIX/J `Message` objects |
| Async assertion pattern | `ClOrdID → CompletableFuture<ExecutionReport>` with `future.get(2, SECONDS)` | Single async mechanism for all order entry correlation; no polling or `sleep` in test code |
| `EodEventSource.next()` return type | `sealed interface EodEvent` in `market-api` | Already decided in Feature 029 test design |

---

## Module Structure

### market-test-support

**Purpose:** Shared test infrastructure library. Contains all test client classes, FIX message builders, AssertJ assertion extensions, and fixture utilities that are used by both `market-system-tests` and the integration test source sets of individual modules (e.g. the module-level integration tests in `market-app` that already use `FIXClientDriver`).

**Package root:** `com.soliscode.market.test`

**Maven scope:** `test` — never included on any production classpath. Declared as a `<scope>test</scope>` dependency by consumers.

**Dependencies:**
- `market-app` (test scope) — required so clients can depend on the full assembled application for `@SpringBootTest`
- QuickFIX/J (test scope)
- JUnit 5 (test scope)
- AssertJ (test scope)

**Contents:**

| Class | Purpose |
|-------|---------|
| `FixTestClient` | QuickFIX/J initiator wrapper; `ClOrdID → CompletableFuture<ExecutionReport>` correlation; send/await API |
| `MarketDataTestClient` | FIX port B initiator; instrument-keyed snapshot awaiting |
| `NewOrderSingleBuilder` | Fluent builder for `NewOrderSingle` (35=D) |
| `OrderCancelRequestBuilder` | Fluent builder for `OrderCancelRequest` (35=F) |
| `OrderCancelReplaceRequestBuilder` | Fluent builder for `OrderCancelReplaceRequest` (35=G) |
| `ExecutionReportAssert` | AssertJ assertion extension for QuickFIX/J `ExecutionReport` |
| `MarketDataSnapshotAssert` | AssertJ assertion extension for `MarketDataSnapshotFullRefresh` |
| `TopologyASystemTest` | JUnit 5 base class for Phase 1 system tests |
| `TopologyBSystemTest` | JUnit 5 base class for Phase 2 system tests |
| `SystemTestProperties` | Factory methods for standard test `MarketProperties` configurations |
| `FixpTestClient` (`test.fixp`) | The standard FIXP/SBE client of Feature 042 (T-0434): a FIXP 1.1 initiator over a plain socket, Idempotent out and Recoverable in, its codecs generated from its own copies of the published schemas (`src/main/sbe`); records each venue message as a `FixpReceived` and checks the venue's numbering as it counts it (`errors()`) |
| `FixpOrder` (`test.fixp`) | The fields of a FIXP NewOrderSingle or OrderCancelReplaceRequest, prices as decimals |

### market-system-tests

**Purpose:** End-to-end system test suite. Each test class asserts observable FIX-wire behaviour against the full running application. No production code is mocked.

**Package root:** `com.soliscode.market.systemtest`

**Maven scope:** This module is a standalone Maven module. It depends on `market-app` and `market-test-support` (both test scope). It is **excluded from the standard build** via a `<build><plugins>` entry in its `pom.xml` that binds the `maven-surefire-plugin` to skip tests by default (`<skipTests>true</skipTests>`). System tests are activated by running `mvn test -pl market-system-tests -Dskip.system.tests=false` or by the dedicated CI stage.

**How it is excluded from `mvn test`:**
```xml
<!-- market-system-tests/pom.xml -->
<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-surefire-plugin</artifactId>
      <configuration>
        <skipTests>${skip.system.tests}</skipTests>
      </configuration>
    </plugin>
  </plugins>
</build>
```

The parent POM sets `<skip.system.tests>true</skip.system.tests>` as a default property. Running `mvn test` from the root therefore skips all system tests. Running `mvn test -pl market-system-tests -Dskip.system.tests=false` runs only system tests.

**Dependencies:**
- `market-app` (test scope)
- `market-test-support` (test scope)
- Spring Boot Test (test scope)
- JUnit 5 (test scope)
- AssertJ (test scope)

---

## Test Infrastructure

### FIX Test Client (`FixTestClient`)

**Package:** `com.soliscode.market.test.fix`

**Purpose:** Wraps a QuickFIX/J `Initiator` session configured as an order entry client. Provides a clean send/await API for test code. This is the highest-priority infrastructure piece — all system test scenarios depend on it.

**Async correlation mechanism:** `FixTestClient` maintains a `ConcurrentHashMap<String, CompletableFuture<Message>>` keyed on `ClOrdID` (tag 11). When `send(Message)` is called, the client extracts the `ClOrdID` and registers a new `CompletableFuture` before writing the message to the QuickFIX/J session. The QFJ callback thread (`fromApp`) completes the future when an `ExecutionReport` (35=8) with a matching `ClOrdID` arrives. The `await` methods call `future.get(timeout, TimeUnit.SECONDS)` and wrap `TimeoutException` with a descriptive failure message.

For multi-fill scenarios (e.g. a sweep through multiple price levels), each `ExecutionReport` arrival completes the registered future. Tests needing to capture multiple reports for the same `ClOrdID` use `awaitReports(String clOrdId, int count, Duration timeout)`, which registers a `CompletableFuture<List<Message>>` that collects exactly `count` reports before completing.

**Constructor:**
```java
public FixTestClient(SessionSettings settings, String senderCompId, String targetCompId)
```

**Key methods:**

| Method | Description |
|--------|-------------|
| `start()` | Starts the QFJ initiator and blocks until Logon is confirmed (up to 5 s) |
| `stop()` | Sends Logout and tears down the initiator |
| `send(Message message)` | Sends a FIX message; registers a `CompletableFuture` keyed on `ClOrdID` if present |
| `awaitExecReport(String clOrdId, Duration timeout) → Message` | Returns the next `ExecutionReport` for the given `ClOrdID` within the timeout |
| `awaitExecReportWithType(String clOrdId, char execType, Duration timeout) → Message` | Returns the first `ExecutionReport` with the given `ExecType` (tag 150) |
| `awaitOrderCancelReject(String clOrdId, Duration timeout) → Message` | Returns `OrderCancelReject` (35=9) for the given `ClOrdID` |
| `awaitReports(String clOrdId, int count, Duration timeout) → List<Message>` | Returns exactly `count` `ExecutionReport`s for the given `ClOrdID` |
| `capturedMessages() → List<Message>` | All messages received since last `clearCaptured()` call |
| `clearCaptured()` | Resets the captured message list |
| `simulateDisconnect()` | Drops the TCP connection without sending Logout; used for cancel-on-disconnect tests |

**Lifecycle:** `FixTestClient` is created and started in `@BeforeAll` of the base test class; stopped in `@AfterAll`. The QFJ `SessionSettings` are provided by the base class and wire the initiator to the acceptor's random port.

---

### Market Data Subscriber (`MarketDataTestClient`)

**Package:** `com.soliscode.market.test.marketdata`

**Purpose:** Wraps a QuickFIX/J `Initiator` session connecting to the application's market data port (FIX port B). Subscribes to instruments and awaits `MarketDataSnapshotFullRefresh` (35=W) messages. Used to verify that fills propagate correctly to the depth cache.

**Constructor:**
```java
public MarketDataTestClient(SessionSettings settings, String senderCompId, String targetCompId)
```

**Key methods:**

| Method | Description |
|--------|-------------|
| `start()` | Starts the initiator; blocks until Logon confirmed |
| `stop()` | Logout and teardown |
| `subscribe(String symbol)` | Sends `MarketDataRequest` (35=V) for the given symbol with `SubscriptionRequestType=1` (snapshot and updates) |
| `awaitSnapshot(String symbol, Duration timeout) → Message` | Returns the next `MarketDataSnapshotFullRefresh` for the symbol within the timeout |
| `awaitSnapshotWith(String symbol, int bidLevels, int askLevels, Duration timeout) → Message` | Returns the next snapshot where the number of bid and ask `NoMDEntries` groups matches the given counts |
| `capturedSnapshots(String symbol) → List<Message>` | All `MarketDataSnapshotFullRefresh` messages received for the symbol since last clear |
| `clearCaptured()` | Resets all captured snapshots |

**Instrument keying:** `MarketDataTestClient` maintains a `ConcurrentHashMap<String, BlockingQueue<Message>>` keyed on FIX `Symbol` (tag 55). `awaitSnapshot` polls the queue with the given timeout.

---

### FIX Message Builders

**Package:** `com.soliscode.market.test.fix.builder`

Fluent builders that produce well-formed QuickFIX/J `Message` objects with required FIX 4.4 fields pre-populated. Test code supplies only the fields that vary between scenarios.

#### `NewOrderSingleBuilder`

```java
NewOrderSingleBuilder.create()
    .clOrdId("ORD-001")
    .symbol("AAPL")
    .side(Side.BUY)
    .orderType(OrdType.LIMIT)
    .quantity(new BigDecimal("100"))
    .price(new BigDecimal("150.00"))
    .timeInForce(TimeInForce.DAY)
    .build()   // → quickfix.fix44.NewOrderSingle
```

| Method | Tag | Notes |
|--------|-----|-------|
| `clOrdId(String)` | 11 | Required |
| `symbol(String)` | 55 | Required |
| `side(char)` | 54 | Required; `Side.BUY='1'`, `Side.SELL='2'` |
| `orderType(char)` | 40 | Required; `OrdType.LIMIT='2'`, `OrdType.MARKET='1'`, etc. |
| `quantity(BigDecimal)` | 38 | Required |
| `price(BigDecimal)` | 44 | Limit price; omit for market orders |
| `stopPx(BigDecimal)` | 99 | Stop trigger price |
| `timeInForce(char)` | 59 | Default `'0'` (Day) if not specified |
| `account(String)` | 1 | Optional |
| `minQty(BigDecimal)` | 110 | Minimum quantity; optional |
| `maxFloor(BigDecimal)` | 111 | Iceberg display clip; optional |
| `transactTime(LocalDateTime)` | 60 | Defaults to `LocalDateTime.now(UTC)` |

#### `OrderCancelRequestBuilder`

```java
OrderCancelRequestBuilder.create()
    .origClOrdId("ORD-001")
    .clOrdId("CXL-001")
    .symbol("AAPL")
    .side(Side.BUY)
    .build()
```

| Method | Tag | Notes |
|--------|-----|-------|
| `origClOrdId(String)` | 41 | Required; ID of order to cancel |
| `clOrdId(String)` | 11 | Required; unique ID for this cancel request |
| `symbol(String)` | 55 | Required |
| `side(char)` | 54 | Required |
| `transactTime(LocalDateTime)` | 60 | Defaults to `LocalDateTime.now(UTC)` |

#### `OrderCancelReplaceRequestBuilder`

```java
OrderCancelReplaceRequestBuilder.create()
    .origClOrdId("ORD-001")
    .clOrdId("RPL-001")
    .symbol("AAPL")
    .side(Side.BUY)
    .orderType(OrdType.LIMIT)
    .quantity(new BigDecimal("200"))
    .price(new BigDecimal("151.00"))
    .build()
```

| Method | Tag | Notes |
|--------|-----|-------|
| `origClOrdId(String)` | 41 | Required |
| `clOrdId(String)` | 11 | Required |
| `symbol(String)` | 55 | Required |
| `side(char)` | 54 | Required |
| `orderType(char)` | 40 | Required |
| `quantity(BigDecimal)` | 38 | Required |
| `price(BigDecimal)` | 44 | New limit price |
| `timeInForce(char)` | 59 | Optional; defaults to Day |
| `transactTime(LocalDateTime)` | 60 | Defaults to `LocalDateTime.now(UTC)` |

---

### Custom AssertJ Assertions

**Package:** `com.soliscode.market.test.assert`

AssertJ fluent assertion classes over QuickFIX/J `Message` objects. All assertion methods return `this` for chaining.

#### `ExecutionReportAssert`

Entry point: `MarketAssertions.assertThat(Message message)` — detects message type and returns the appropriate assertion subtype.

| Method | Asserts |
|--------|---------|
| `hasExecType(char)` | `ExecType` (tag 150) equals expected value |
| `hasOrdStatus(char)` | `OrdStatus` (tag 39) equals expected value |
| `hasClOrdId(String)` | `ClOrdID` (tag 11) equals expected value |
| `hasOrderId(String)` | `OrderID` (tag 37) equals expected value |
| `hasFillPrice(BigDecimal)` | `LastPx` (tag 31) equals expected value (within scale tolerance) |
| `hasFillQty(BigDecimal)` | `LastQty` (tag 32) equals expected value |
| `hasCumQty(BigDecimal)` | `CumQty` (tag 14) equals expected value |
| `hasLeavesQty(BigDecimal)` | `LeavesQty` (tag 151) equals expected value |
| `hasOrdRejReason(int)` | `OrdRejReason` (tag 103) equals expected value; fails with descriptive message if field absent |
| `hasSymbol(String)` | `Symbol` (tag 55) equals expected value |
| `hasNoFill()` | `LastQty` is zero or absent and `ExecType` is not a fill type |
| `isFill()` | `ExecType='2'` (Fill) |
| `isPartialFill()` | `ExecType='1'` (PartialFill) |
| `isNew()` | `ExecType='0'` (New) |
| `isCancelled()` | `ExecType='4'` (Cancelled) |
| `isRejected()` | `ExecType='8'` (Rejected) |

#### `MarketDataSnapshotAssert`

Entry point: `MarketAssertions.assertThatSnapshot(Message message)`.

| Method | Asserts |
|--------|---------|
| `hasSymbol(String)` | `Symbol` (tag 55) equals expected value |
| `hasBidLevels(int)` | Number of `NoMDEntries` groups with `MDEntryType=0` (Bid) equals expected count |
| `hasAskLevels(int)` | Number of `NoMDEntries` groups with `MDEntryType=1` (Offer) equals expected count |
| `hasBidAtPrice(BigDecimal, BigDecimal)` | Bid side has an entry with the given price (tag 270) and size (tag 271) |
| `hasAskAtPrice(BigDecimal, BigDecimal)` | Ask side has an entry with the given price and size |
| `hasEmptyBook()` | Zero bid and zero ask levels |
| `hasTotalLevels(int)` | Total `NoMDEntries` group count equals expected value |

---

### Spring Boot Test Base Classes

#### `TopologyASystemTest`

**Package:** `com.soliscode.market.test`

**Purpose:** JUnit 5 abstract base class for all Phase 1 system tests. Manages the Spring Boot application context lifecycle, random port wiring, and FIX client lifecycle for Topology A (single-process, `InProcessTransport`, no persistence).

**Key design:**

```java
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = MarketApplication.class
)
@ActiveProfiles("topology-a")
public abstract class TopologyASystemTest {

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", () -> findFreePort());
        registry.add("market.market-data.port", () -> findFreePort());
        registry.add("market.transport.type", () -> "IN_PROCESS");
        registry.add("market.persistence.enabled", () -> "false");
        registry.add("market.metrics.enabled", () -> "false");
        // instrument and session config added by subclass or fixture
    }

    protected static FixTestClient orderEntryClient;
    protected static MarketDataTestClient marketDataClient;

    @BeforeAll
    static void startClients(@Autowired Environment env) {
        int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
        int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);
        orderEntryClient = new FixTestClient(buildInitiatorSettings(oePort), "CLIENT1", "MARKET");
        orderEntryClient.start();
        marketDataClient = new MarketDataTestClient(buildInitiatorSettings(mdPort), "MDCLIENT1", "MARKET");
        marketDataClient.start();
    }

    @AfterAll
    static void stopClients() {
        orderEntryClient.stop();
        marketDataClient.stop();
    }
}
```

**Fields exposed to subclasses:**
- `orderEntryClient` — started and logged on `FixTestClient`; ready for `send`/`await` calls
- `marketDataClient` — started and logged on `MarketDataTestClient`
- `additionalOrderEntryClient(String senderCompId)` — factory method for tests requiring multiple simultaneous sessions (e.g. matching tests with two clients)

**Random port wiring:** `@DynamicPropertySource` allocates two free ports via `findFreePort()` (binds and immediately closes a `ServerSocket` with port 0) and injects them as `market.order-entry.port` and `market.market-data.port`. The QuickFIX/J `SessionSettings` for the test clients are built from these same port values, ensuring the initiator connects to the right acceptor socket.

**Context reuse:** `@SpringBootTest` on the abstract class, combined with Spring's context caching, means the application context is started once per test class (or shared across classes with the same configuration). Tests that mutate application state (e.g. kill switch tests) must extend a separate subclass configured with `@DirtiesContext` to prevent state leakage.

#### `TopologyBSystemTest`

**Package:** `com.soliscode.market.test`

**Purpose:** JUnit 5 abstract base class for Phase 2 system tests. Starts two Spring Boot application contexts in a single JVM — one with the session profile (accepts FIX connections, routes commands to matching via socket) and one with the matching profile (accepts commands over a loopback TCP socket, routes events back) — and connects them over loopback sockets.

**Two-context setup:**

```java
public abstract class TopologyBSystemTest {

    protected static ConfigurableApplicationContext sessionContext;
    protected static ConfigurableApplicationContext matchingContext;
    protected static FixTestClient orderEntryClient;
    protected static MarketDataTestClient marketDataClient;

    @BeforeAll
    static void startContexts() {
        int matchingPort   = findFreePort();
        int sessionOePort  = findFreePort();
        int sessionMdPort  = findFreePort();

        // Start matching context first (it binds the server socket)
        matchingContext = new SpringApplicationBuilder(MarketApplication.class)
            .profiles("topology-b", "matching-only")
            .properties(
                "market.transport.type=SOCKET",
                "market.transport.matching-port=" + matchingPort,
                "market.persistence.enabled=false"
            )
            .run();

        // Start session context (connects to matching socket)
        sessionContext = new SpringApplicationBuilder(MarketApplication.class)
            .profiles("topology-b", "session-only")
            .properties(
                "market.transport.type=SOCKET",
                "market.transport.matching-host=localhost",
                "market.transport.matching-port=" + matchingPort,
                "market.order-entry.port=" + sessionOePort,
                "market.market-data.port=" + sessionMdPort,
                "market.persistence.enabled=false"
            )
            .run();

        orderEntryClient = new FixTestClient(
            buildInitiatorSettings(sessionOePort), "CLIENT1", "MARKET");
        orderEntryClient.start();
        marketDataClient = new MarketDataTestClient(
            buildInitiatorSettings(sessionMdPort), "MDCLIENT1", "MARKET");
        marketDataClient.start();
    }

    @AfterAll
    static void stopContexts() {
        orderEntryClient.stop();
        marketDataClient.stop();
        sessionContext.close();
        matchingContext.close();
    }
}
```

**Profile design:** The `matching-only` Spring profile activates `MatchingOnlyConfiguration` (starts `MdSbeInstrumentRouter`, `MatchingThreadPool`, `SocketTransport` server side; does not start `MarketAcceptor` or `MarketDataAcceptor`). The `session-only` profile activates `SessionOnlyConfiguration` (starts `MarketAcceptor`, `MarketDataAcceptor`, `SocketTransport` client side; does not start `MatchingThreadPool`). Both profiles are set via `spring.profiles.active` in the respective property overrides.

**Context ordering:** The matching context must be started and have bound its server socket before the session context attempts to connect. `TopologyBSystemTest` starts the matching context first and polls `RecoveryHealthIndicator` (or a matching-layer `ServerSocket.isBound()` check) before starting the session context.

---

### Test Reset Command (`TestResetService`)

**Package:** `com.soliscode.market.app.config`

**Purpose:** Coordinates a full state reset across all layers between test methods, providing complete test isolation without restarting the Spring context. All system test classes share a single Spring context for performance; the reset command returns the system to a clean initial state equivalent to a fresh startup before every `@Test` method.

**Gating:** The `TestResetService` bean is created only when `market.testing.reset-enabled=true` is set in configuration. The flag defaults to `false` and must never be enabled in production. The system test YAML (`application-topology-a.yml`) sets it to `true`.

**Reset sequence:**

1. **Session layer:** `OrderContextStore.reset()` clears all order contexts and the ClOrdID dedup index. `PendingCancelAllRegistry.reset()` clears all pending cancel entries. Each active `SessionHandler.resetState()` resets the `restingOrderCount` counter.
2. **Matching layer:** A `MatchingCommand` with `commandType=RESET(10)` is sent to the matching transport. The matching thread's `InstrumentProcessor.processCommand()` handles it by calling `OrderManager.reset(engine)`, which clears the order book (`ClobMatchingEngine.reset()`), stop list (`StopList.clear()`), all order state pools, and session/firm/account indexes. `lastAppliedSeqNo` is reset to 0 to accept fresh commands.
3. **Drain:** A brief pause (100ms) allows the matching thread to process the reset and the `SessionResponsePoller` to drain any residual events.

**Integration:** `TopologyASystemTest.@BeforeEach` autowires `TestResetService` (optional — `required=false`) and calls `resetAll()` before every test method. It also calls `clearCaptured()` on the shared FIX test clients to discard any buffered messages from previous tests.

**ADR:** [Decision 014 — Test Reset Command](../system-design/system/decisions/014-test-reset-command.md)

---

## Test Class Inventory

| Test Class | Module | Category | Topology | Purpose |
|------------|--------|----------|----------|---------|
| `NewOrderSystemTest` | market-system-tests | order-lifecycle | A, B | Limit order submission; ExecType=New confirmed via FIX |
| `OrderCancelSystemTest` | market-system-tests | order-lifecycle | A, B | Cancel resting order; ExecType=Cancelled |
| `OrderCancelReplaceSystemTest` | market-system-tests | order-lifecycle | A, B | Cancel/replace price and quantity; priority reset confirmation |
| `FullMatchSystemTest` | market-system-tests | matching | A, B | Two clients; opposing limit orders cross; both sides receive Fill |
| `PartialMatchSystemTest` | market-system-tests | matching | A, B | Partial fill; aggressor gets PartialFill; resting residual visible in market data |
| `PriceTimePrioritySystemTest` | market-system-tests | matching | A, B | Multiple resting orders at same price; FIFO fill order verified |
| `MarketDataDepthSystemTest` | market-system-tests | market-data | A, B | Book depth snapshot reflects resting orders; updates after cancel |
| `MarketDataAfterFillSystemTest` | market-system-tests | market-data | A, B | Fill removes level from book; `MarketDataSnapshotFullRefresh` shows correct depth |
| `SessionLogonLogoutSystemTest` | market-system-tests | session | A, B | Logon/Logout sequence; Heartbeat exchange |
| `CancelOnDisconnectSystemTest` | market-system-tests | session | A, B | Simulated disconnect; open orders cancelled; subsequent ExecType=Cancelled received |
| `MultiSessionSystemTest` | market-system-tests | session | A, B | Two concurrent order-entry sessions; routing isolation |
| `TopologyBTransportSystemTest` | market-system-tests | topology-b | B only | Verifies commands traverse the loopback socket; fill arrives at session process |
| `CrossedBookSystemFuzzTest` | market-system-tests | invariant | A | Property-based fuzz test (SC-08): submits randomized sequences of NOS, Cancel, CancelReplace, stop triggers via FIX wire; asserts `bestBid < bestAsk` after each operation via `InProcessMatchingDriver` query |
| `FixpOrderEntrySystemTest` | market-system-tests | binary order entry | A | Feature 042 TST-1 over the binary port with `FixpTestClient`: negotiate, establish, each request, a fill, a gap, a resend, retransmission after a reconnect, renegotiation, cancel on disconnect, the throttle, keepalive, the graceful finish (T-0434) |
| `FixpParitySystemTest` | market-system-tests | binary order entry | A | Feature 042 TST-2 at system level: the same requests over FIX 4.4 and FIXP (new, replace, cancel, each accepted and rejected; a mass cancel; a mass cancel after a fill, a cancel and a replace, counting only the orders still open (T-0451); the throttle's rejects; a fill), each report compared field by field as FIX tags (T-0449) |
| `FixpOrderEntryRestartSystemTest` | market-system-tests | binary order entry | B | Feature 042 RTX-6: a FIXP session's numbers, stored reports and applied numbers survive a venue restart (T-0434) |
| `SessionAllocationFreeTest` | market-system-tests | allocation | A | Allocation-tracking test (NFR N-03): verifies `FIXTranslator.translateNewOrder()` → `SessionDispatcher.send()` path under steady-state NOS flow produces zero heap allocations per order using JMH GC profiler |

---

## System Test Scenarios

### Order Lifecycle

#### `NewOrderSystemTest`

Tests the basic order submission path from FIX wire to ExecReport. Parameterized to run against both topologies.

| Method | Scenario |
|--------|----------|
| `limitBuyNoOpposite_receivesExecTypeNew` | Limit buy with no opposing orders; ExecType=New returned with correct ClOrdID, OrderID, LeavesQty |
| `limitSellNoOpposite_receivesExecTypeNew` | Same for sell side |
| `marketOrderInEmptyBook_receivesReject` | Market order with no opposing orders; ExecType=Rejected (depends on `market-order-no-liquidity` config) |
| `orderWithUnknownSymbol_receivesBusinessReject` | Symbol not in config; `BusinessMessageReject` (35=j) returned |

**Assertion pattern:**
```java
String clOrdId = "ORD-" + UUID.randomUUID();
Message nos = new NewOrderSingleBuilder()
    .clOrdId(clOrdId).symbol("AAPL").side(Side.BUY)
    .orderType(OrdType.LIMIT).quantity("100").price("150.00")
    .build();
orderEntryClient.send(nos);
Message report = orderEntryClient.awaitExecReportWithType(clOrdId, ExecType.NEW, Duration.ofSeconds(2));
MarketAssertions.assertThat(report)
    .isNew()
    .hasClOrdId(clOrdId)
    .hasLeavesQty(new BigDecimal("100"))
    .hasCumQty(BigDecimal.ZERO);
```

#### `OrderCancelSystemTest`

| Method | Scenario |
|--------|----------|
| `cancelRestingOrder_receivesExecTypeCancelled` | Submit limit order; submit cancel; ExecType=Cancelled with LeavesQty=0 |
| `cancelUnknownOrder_receivesOrderCancelReject` | Cancel for non-existent ClOrdID; `OrderCancelReject` (35=9) returned |
| `cancelAlreadyFilledOrder_receivesOrderCancelReject` | Order filled in same test; subsequent cancel returns `OrderCancelReject` |

#### `OrderCancelReplaceSystemTest`

| Method | Scenario |
|--------|----------|
| `replacePrice_receivesExecTypeReplace` | Submit; cancel/replace with new price; ExecType=Replace (150=5) returned with updated price |
| `replaceQuantityDown_preservesPriority` | Quantity decrease preserves queue position; subsequent fill at original priority |
| `replaceQuantityUp_resetsPriority` | Quantity increase resets queue position per `RESET_ON_ANY_CHANGE` policy |
| `replaceOnFilledOrder_receivesOrderCancelReject` | Fully filled order cannot be replaced |

---

### Matching

#### `FullMatchSystemTest`

Requires two simultaneous `FixTestClient` sessions (CLIENT1 as aggressor, CLIENT2 as resting). Both clients are started in `@BeforeAll`.

| Method | Scenario |
|--------|----------|
| `opposingLimitOrders_bothSidesReceiveFill` | CLIENT2 rests sell at 100; CLIENT1 buys at 100; both receive ExecType=Fill |
| `aggressorPriceHigherFillsAtRestingPrice` | CLIENT1 buys at 105 against CLIENT2 sell at 100; fill price = 100 |
| `fillRemovesLevelFromBook_marketDataUpdated` | After full fill, `MarketDataTestClient` receives snapshot with zero levels |

#### `PartialMatchSystemTest`

| Method | Scenario |
|--------|----------|
| `partialFill_aggressorReceivesPartialFill` | Aggressor buy 200 against resting sell 100; aggressor ExecType=PartialFill, LeavesQty=100 |
| `partialFill_restingOrderFilled` | Resting side receives ExecType=Fill |
| `residual_visibleInMarketData` | After partial fill, snapshot reflects aggressor residual on bid side |

#### `PriceTimePrioritySystemTest`

| Method | Scenario |
|--------|----------|
| `twoRestingOrdersSamePrice_filledFIFO` | Two resting sells at 100 (CLIENT2 first, CLIENT3 second); single buy 200 fills CLIENT2 first, then CLIENT3 |
| `betterPriceFillsFirst` | Resting sell at 99 and resting sell at 100; buy fills at 99 first |

---

### Market Data

#### `MarketDataDepthSystemTest`

| Method | Scenario |
|--------|----------|
| `restingLimitBuy_appearsInBidSnapshot` | Submit limit buy; subscribe to market data; snapshot has one bid level at correct price and size |
| `cancelledOrderRemovedFromSnapshot` | Submit and cancel; subsequent snapshot shows zero bid levels |
| `multipleRestingOrders_correctDepth` | Submit three bids at different prices; snapshot has three bid levels in price order |

#### `MarketDataAfterFillSystemTest`

| Method | Scenario |
|--------|----------|
| `fullFill_emptyBookSnapshot` | After full fill, snapshot shows empty book |
| `partialFillReducedQuantityInSnapshot` | After partial fill, snapshot shows reduced quantity at the resting price level |

---

### Session Management

#### `SessionLogonLogoutSystemTest`

| Method | Scenario |
|--------|----------|
| `logon_succeeds_and_heartbeatsExchanged` | Client connects; Logon accepted; Heartbeat received within configured interval |
| `logoutGraceful` | Client sends Logout; acceptor responds with Logout; no pending orders remain |
| `duplicateLogon_firstSessionLoggedOut` | Second Logon from different initiator for same session ID triggers FORCE_LOGOUT_OLD |

#### `CancelOnDisconnectSystemTest`

| Method | Scenario |
|--------|----------|
| `disconnect_cancelsOpenOrders` | Submit two resting orders; simulate disconnect (drop TCP without Logout); reconnect and await two ExecType=Cancelled reports |
| `gracefulLogout_doesNotCancelOrders` | Submit order; send Logout; reconnect; order still resting (cancel-on-disconnect only fires on unclean disconnect) |

#### `MultiSessionSystemTest`

| Method | Scenario |
|--------|----------|
| `twoSessions_orderRoutedToCorrectSession` | CLIENT1 submits; fill event arrives only on CLIENT1's session; CLIENT2 receives nothing |
| `twoSessions_independentBookVisibility` | Both sessions subscribe to market data; both receive the same snapshot |

---

### Topology B: Multi-Process

#### `TopologyBTransportSystemTest`

These tests are Phase 2 only. They extend `TopologyBSystemTest` and verify that the socket transport layer does not break observable FIX behaviour. The test scenarios are intentionally identical to the matching scenarios above — topology difference is the entire point.

| Method | Scenario |
|--------|----------|
| `limitOrder_traversesSocketTransport_receivesExecTypeNew` | NewOrderSingle traverses session→matching socket; ExecType=New returned |
| `fullMatch_traversesSocketTransport_bothSidesFilled` | Two clients; opposing orders; fill confirmed via FIX on both sides across socket transport |
| `marketDataUpdate_afterFill_viaSocketTransport` | Fill propagates from matching process through socket to session process's market data acceptor |

---

## Test Configuration

### Topology A Test `application.yml`

This YAML is used as a Spring `@TestPropertySource` or supplied via `@DynamicPropertySource`. Random ports are injected by the base class; the YAML provides all other settings.

```yaml
market:
  config:
    source: YAML
  topology: SINGLE_PROCESS
  transport:
    type: IN_PROCESS
    inbound-queue-capacity: 128
    outbound-queue-capacity: 64
  persistence:
    enabled: false
  metrics:
    enabled: false
  matching:
    thread-count: 1
    order-state-pool-size: 1024
    cancel-replace-priority: RESET_ON_ANY_CHANGE
    self-match-prevention: NONE
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
  pre-trade:
    max-resting-orders: 512
  market-data:
    depth: 5
  order-entry:
    port: 0          # overridden by @DynamicPropertySource
  market-data:
    port: 0          # overridden by @DynamicPropertySource
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT3
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: MDCLIENT1
      session-type: MARKET_DATA
      allowed-instruments: "*"
  session:
    store-type: MEMORY
    heartbeat-policy: SERVER_WINS
    seq-num-reset-policy: CONTINUE
    double-logon-policy: FORCE_LOGOUT_OLD
    min-heartbeat-interval: 5
```

### Topology B Test Application YAMLs

Two YAML profiles are activated in the two-context setup. They are provided as classpath resources in `market-system-tests/src/test/resources/`.

#### Session process (`application-session-only.yml`)

```yaml
market:
  config:
    source: YAML
  topology: MULTI_PROCESS_LOCAL
  transport:
    type: SOCKET
    matching-host: localhost
    matching-port: 0          # overridden by TopologyBSystemTest at startup
    inbound-queue-capacity: 128
    outbound-queue-capacity: 64
  codec:
    type: TEXT
  persistence:
    enabled: false
  metrics:
    enabled: false
  order-entry:
    port: 0                   # overridden by TopologyBSystemTest
  market-data:
    port: 0                   # overridden by TopologyBSystemTest
    depth: 5
  matching:
    order-state-pool-size: 1024
  pre-trade:
    max-resting-orders: 512
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
  sessions:
    - sender-comp-id: MARKET
      target-comp-id: CLIENT1
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: CLIENT2
      cancel-on-disconnect: true
      allowed-instruments: "*"
    - sender-comp-id: MARKET
      target-comp-id: MDCLIENT1
      session-type: MARKET_DATA
      allowed-instruments: "*"
  session:
    store-type: MEMORY
    heartbeat-policy: SERVER_WINS
    seq-num-reset-policy: CONTINUE
    double-logon-policy: FORCE_LOGOUT_OLD
    min-heartbeat-interval: 5
```

#### Matching process (`application-matching-only.yml`)

```yaml
market:
  config:
    source: YAML
  topology: MULTI_PROCESS_LOCAL
  transport:
    type: SOCKET
    matching-port: 0          # overridden by TopologyBSystemTest
  codec:
    type: TEXT
  persistence:
    enabled: false
  metrics:
    enabled: false
  matching:
    thread-count: 1
    order-state-pool-size: 1024
    cancel-replace-priority: RESET_ON_ANY_CHANGE
    self-match-prevention: NONE
    market-order-no-liquidity: CANCEL
    market-order-price-protection: NONE
  instruments:
    - id: 1
      symbol: AAPL
      tick: "0.0001"
    - id: 2
      symbol: MSFT
      tick: "0.0001"
```

---

## Execution

### Running System Tests

System tests are excluded from the standard `mvn test` build and must be run explicitly.

| Command | Effect |
|---------|--------|
| `mvn test` (from root) | Runs all module-level unit and integration tests; skips system tests |
| `mvn test -pl market-system-tests -Dskip.system.tests=false` | Runs Phase 1 (Topology A) system tests only |
| `mvn test -pl market-system-tests -Dskip.system.tests=false -Dtest.topology=A` | Explicit Topology A filter (default) |
| `mvn test -pl market-system-tests -Dskip.system.tests=false -Dtest.topology=B` | Runs Phase 2 (Topology B) system tests; requires Phase 2 infrastructure to be wired |
| `mvn test -pl market-system-tests -Dskip.system.tests=false -Dtest=FullMatchSystemTest` | Runs a single system test class |

All commands are run from the `market/` directory.

### CI Integration

The recommended CI pipeline has three sequential stages. System tests are in a dedicated stage after the standard build stage, so a failing unit or integration test does not waste time on system test startup.

```
Stage 1 — Build and Unit Tests
  mvn clean test
  (all modules; unit tests and module-level integration tests; system tests skipped)
  Failure: fail fast; do not proceed to Stage 2

Stage 2 — System Tests (Topology A)
  mvn test -pl market-system-tests -Dskip.system.tests=false -Dtest.topology=A
  Requires: Stage 1 passed
  Duration target: < 3 minutes (single Spring context start ~1 s; ~12 test classes × ~10 s each)
  Failure: fail the PR/build; block merge

Stage 3 — System Tests (Topology B) [Phase 2 only]
  mvn test -pl market-system-tests -Dskip.system.tests=false -Dtest.topology=B
  Requires: Stage 2 passed
  Duration target: < 5 minutes (two context startups; socket connection overhead)
  Failure: fail the PR/build; block merge
```

Stage 3 is added to the pipeline only once the Phase 2 infrastructure (two-context setup in `TopologyBSystemTest`) is implemented and stable.

---

## Gaps and Risks

| Gap / Risk | Notes |
|------------|-------|
| **No kill switch / admin API system tests yet** | Kill switch and admin API tests require the Admin transport to be wired in the test context; deferred until the Admin API module is stable |
| **No RFQ system tests in Phase 1** | RFQ tests require multiple sessions with dealer/requester roles; deferred to a dedicated `RfqSystemTest` class in a later phase |
| **No persistence / crash recovery system tests** | Crash recovery requires process termination and restart; not feasible in a single-JVM Spring context setup; deferred to Phase 3 (Testcontainers) |
| **Topology B port allocation race** | `findFreePort()` has a TOCTOU race: the port is free when checked but may be taken before the server binds it. Mitigated by retrying context startup on `BindException`; not fully eliminated |
| **Context startup time under CI load** | Spring Boot context startup time may exceed 5 s on loaded CI machines; `awaitExecReportWithType` timeouts (2 s default) may need to be lengthened for CI |
| **No multi-shard system tests** | Phase 1 uses a single matching thread and a single instrument shard; multi-shard routing is covered by the module-level integration test `MultiInstrumentRoutingIntegrationTest`, not by system tests |
| **Topology B `TextCodec` only** | The two-context loopback setup uses `TextCodec` for simplicity; `SbeCodec` over sockets is not tested in system tests — that path is covered by benchmarks and the `market-transport` integration tests |
| **Phase 3 (Testcontainers) not designed** | Full process isolation and Docker-based multi-container tests are deferred; they are not needed to satisfy current AC coverage |
| **Topology B end-to-end tests required before go-live** | SC-11 (crash recovery), SC-12 (exactly-once replay), SC-13 (snapshot-then-trim) are verified at module integration level only. Before production go-live, Phase 2 Topology B system tests with real Chronicle Queue I/O must pass in CI Stage 3. This is a **go-live gate** — not a deferral |