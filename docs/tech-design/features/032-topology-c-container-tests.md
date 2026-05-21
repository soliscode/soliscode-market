# Feature Implementation Design: 032 — Topology C Container-Based System Tests

> Source: [docs/system-design/features/032-topology-c-container-tests/design.md](../../system-design/features/032-topology-c-container-tests/design.md)
> Status: Design complete.

---

## Summary

Deliver a dedicated container-based system test suite validating the full Topology C deployment by running each component (matching-primary, relay, matching-standby, etcd) in its own isolated Docker container managed by Testcontainers. The test infrastructure lives in a new `market-container-tests` Maven module skipped by default and activated only in a dedicated CI gate. The suite is split into two phases:

- **Phase 1:** Happy-path order flow, relay path verification, and incremental market data delivery across two containers (matching-primary + relay).
- **Phase 2:** Crash-and-promote HA scenario with four containers (etcd + matching-primary + matching-standby + relay) sharing a named Docker volume for persistence.

The harness is structured as an abstract base class hierarchy: `ContainerTestBase` (Phase 1 lifecycle) and `HaContainerTestBase extends ContainerTestBase` (Phase 2 additions). A new `RelayReadinessIndicator` Spring Actuator health component is added to `market-marketdata` to provide a precise relay readiness gate.

---

## Affected Modules

| Module | Change Type | Reason |
|--------|-------------|--------|
| `market-container-tests` | **New module** | Dedicated Testcontainers integration test module; never on production classpath |
| `market-marketdata` | New class + constructor modification | `RelayReadinessIndicator` health component; `BookChangeConsumer` signals relay readiness via shared `AtomicBoolean`; `MarketDataConfig` declares `relayReady` bean |
| `market-test-support` | Method addition | `FixTestClient.awaitLogon(Duration)` using `CountDownLatch` for post-promotion reconnect synchronisation |
| Root `pom.xml` | Module declaration | Add `market-container-tests` to `<modules>` |

---

## Decisions

| Decision | Choice | Rationale |
|----------|--------|-----------|
| RelayReadinessIndicator state transition mechanism | **A: Shared `AtomicBoolean relayReady` injected via constructor into both `BookChangeConsumer` and `RelayReadinessIndicator`; `BookChangeConsumer` sets it `true` on `DUMP_END`; `RelayReadinessIndicator` reads it in `health()`** | Avoids Spring circular dependency; the `AtomicBoolean` is the minimal shared datum; `BookChangeConsumer` is already single-threaded on the market-data consumer thread, and the indicator reads from any thread, making `AtomicBoolean` the correct visibility primitive |
| `ContainerTestBase` field lifecycle | **B: Static `GenericContainer<?>` fields with manual `@BeforeAll` / `@AfterAll` lifecycle; explicit `container.start()` / `container.stop()` calls** | Full control over startup order and container dependency injection; `HaContainerTestBase` can SIGKILL the primary mid-test without fighting the Testcontainers `@Container` extension lifecycle; consistent with CT-08 sequential startup requirement |
| Aeron inter-container IP resolution | **C: Named Docker `Network` via `Network.newNetwork()`; all containers attached with `.withNetwork(network).withNetworkAliases("alias")`; Aeron channel URIs use network aliases as hostnames** | Integrates naturally with manual `@BeforeAll` lifecycle; no exec-into-container tricks; aliases are stable across container restarts within the same network; URIs constructed before `start()` match CT-05 |
| `awaitLogon()` placement | **A: `awaitLogon(Duration timeout)` added to `FixTestClient` in `market-test-support`; `CountDownLatch(1)` decremented in `onLogon()`; latch reset via a new `CountDownLatch(1)` in `onLogout()` to support Phase 2 reconnect** | Test-support module is the correct home for test-client helpers; the latch semantics are already present in `logonFuture` / `logoutFuture` `CompletableFuture` fields; replacing them with a resettable `CountDownLatch` enables the Phase 2 reconnect scenario where `onLogon()` fires a second time after promotion |
| `awaitStandbyLagBelow()` implementation | **A: HTTP polling — call standby's `/actuator/metrics/matching.standby.lag` via `getMappedPort(managementPort)`; parse JSON response in a loop until value <= threshold** | Decoupled from log format; the lag metric is already maintained by `StandbyLagMonitor` (Feature 012); the management port is already mapped for the CT-07 readiness gate; HTTP polling is straightforward and readable |
| `RelayReadinessIndicator` wiring | **A: Declare `AtomicBoolean relayReady` as a `@Bean` in `MarketDataConfig` (or a small new `@Configuration`); inject via constructor into both `RelayReadinessIndicator` and `BookChangeConsumer`** | A single named `@Bean` in the existing configuration class is the minimal, idiomatic Spring approach; constructor injection keeps both classes testable without a Spring context |

---

## New Classes

### `market-container-tests` module

---

#### `ContainerTestBase`

**Package:** `com.soliscode.market.containertests`

**Purpose:** Abstract JUnit 5 base class managing the Phase 1 two-container topology (matching-primary + relay). Owns container lifecycle, Docker network creation, Aeron channel URI injection, readiness gate polling, dynamic port discovery, FIX client initialisation, and `@AfterAll` teardown. All Phase 1 test classes extend this.

**Thread safety:** JUnit `@BeforeAll` / `@AfterAll` run on a single JUnit thread; `@BeforeEach` may run on different threads in parallel mode (Phase 1 test classes use per-class lifecycle so only one thread executes at a time).

**Key fields:**

```java
// Per-test-class, created in @BeforeAll
protected static Network network;
protected static GenericContainer<?> primaryContainer;
protected static GenericContainer<?> relayContainer;
protected static FixTestClient orderEntryClient;
protected static MarketDataTestClient marketDataClient;

// Image shared across all container test classes — built once at class load
private static final ImageFromDockerfile MARKET_IMAGE = buildImage();
```

**Key methods:**

```java
// Called from @BeforeAll in each subclass
protected static void startPhase1Containers() throws Exception;

// Construct Aeron UDP channel URI from alias and internal port
protected static String aeronUdpUri(String alias, int internalPort);

// Poll /actuator/health until component 'name' reports UP or timeout elapses
// On timeout: captures container logs, fails with descriptive message, triggers teardown
protected static void awaitHealthUp(GenericContainer<?> container,
                                    int managementPort,
                                    String componentName,
                                    Duration timeout);

// Capture logs of all containers to Failsafe report directory
protected static void captureContainerLogs(Path reportDir);

// Expose ports to subclasses
protected static int orderEntryPort();
protected static int marketDataPort();

// @BeforeAll — implemented in concrete subclass, calls startPhase1Containers()
// @AfterAll — stops relay then primary, captures logs, removes network
@AfterAll
static void tearDownPhase1() throws Exception;
```

**`buildImage()` details:**

```java
private static ImageFromDockerfile buildImage() {
    Path fatJar = findFatJar(); // searches market-app/target/market-app-*.jar
    return new ImageFromDockerfile("market-app:test-snapshot", /*deleteOnExit=*/false)
        .withDockerfileFromBuilder(builder -> builder
            .from("eclipse-temurin:25-jre")
            .copy("market-app.jar", "/app/market-app.jar")
            .entryPoint("java", "--enable-preview",
                        "-jar", "/app/market-app.jar")
            .build())
        .withFileFromPath("market-app.jar", fatJar);
}
```

**`startPhase1Containers()` sequence:**

```java
protected static void startPhase1Containers() throws Exception {
    network = Network.newNetwork();

    primaryContainer = new GenericContainer<>(MARKET_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("matching-primary")
        .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
        .withEnv("MARKET_LEASE_TYPE", "IN_MEMORY")
        .withExposedPorts(OE_PORT, MANAGEMENT_PORT)
        // Wait strategy: management port reachable (not readiness — that comes later)
        .waitingFor(Wait.forHttp("/actuator/health/liveness")
                        .forPort(MANAGEMENT_PORT)
                        .withStartupTimeout(Duration.ofSeconds(120)));

    primaryContainer.start();

    String primaryAeronMdUri = aeronUdpUri("matching-primary", AERON_MD_PORT);
    String primaryAeronCmdUri = aeronUdpUri("matching-primary", AERON_CMD_PORT);

    awaitHealthUp(primaryContainer, MANAGEMENT_PORT, "recovery", STARTUP_TIMEOUT);

    relayContainer = new GenericContainer<>(MARKET_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("relay")
        .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-relay")
        .withEnv("MARKET_MARKETDATA_RELAY_CHANNEL_AERON_ENDPOINT",
                 primaryAeronMdUri)
        .withExposedPorts(MD_PORT, MANAGEMENT_PORT);

    relayContainer.start();

    awaitHealthUp(relayContainer, MANAGEMENT_PORT, "relayReadiness", STARTUP_TIMEOUT);
}
```

**Dependencies:** Testcontainers (`GenericContainer`, `Network`, `ImageFromDockerfile`, `Wait`), JUnit 5, `FixTestClient`, `MarketDataTestClient`.

---

#### `HaContainerTestBase`

**Package:** `com.soliscode.market.containertests`

**Purpose:** Extends `ContainerTestBase` to add Phase 2 HA topology: etcd container, matching-standby container, and shared named Docker volume. Overrides `@BeforeAll` to implement the etcd-first startup order (CT-08). Provides `awaitStandbyLagBelow()`, `triggerPrimaryKill()`, and `awaitPromotion()` helpers.

**Thread safety:** Same as `ContainerTestBase`. SIGKILL delivery via `primaryContainer.getDockerClient().killContainerCmd()` is called from the single test thread.

**Key additional fields:**

```java
protected static GenericContainer<?> etcdContainer;
protected static GenericContainer<?> standbyContainer;
// Named volume shared by primary and standby
protected static String sharedVolumeName; // = "market-ct-" + testClassName + "-" + UUID
```

**Key methods:**

```java
// @BeforeAll: etcd → primary (+ volume) → standby → relay
protected static void startPhase2Containers() throws Exception;

// Helper: poll standby lag metric until value <= threshold
// GET http://localhost:{mappedMgmtPort}/actuator/metrics/matching.standby.lag
// Parses {"measurements":[{"statistic":"VALUE","value":N},...]}
// Fails with diagnostic if threshold not met within timeout
protected static void awaitStandbyLagBelow(long threshold, Duration timeout);

// Issue SIGKILL to the primary container
protected static void triggerPrimaryKill();

// Poll standby /actuator/health until matching role reports UP (primary role)
protected static void awaitPromotion(Duration timeout);

// @AfterAll: stop standby → stop primary → stop relay → stop etcd → delete volume
@AfterAll
static void tearDownPhase2() throws Exception;
```

**`startPhase2Containers()` sequence:**

```java
protected static void startPhase2Containers() throws Exception {
    network = Network.newNetwork();
    sharedVolumeName = "market-ct-" + simpleClassName() + "-" + UUID.randomUUID();

    // 1. Start etcd
    etcdContainer = new GenericContainer<>("quay.io/coreos/etcd:v3.5")
        .withNetwork(network)
        .withNetworkAliases("etcd")
        .withCommand("etcd",
            "--listen-client-urls=http://0.0.0.0:2379",
            "--advertise-client-urls=http://etcd:2379")
        .withExposedPorts(ETCD_CLIENT_PORT)
        .waitingFor(Wait.forHttp("/health").forPort(ETCD_CLIENT_PORT));
    etcdContainer.start();

    // 2. Start matching-primary with shared volume + etcd endpoint
    primaryContainer = new GenericContainer<>(MARKET_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("matching-primary")
        .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
        .withEnv("MARKET_LEASE_TYPE", "ETCD")
        .withEnv("MARKET_LEASE_ETCD_ENDPOINTS", "http://etcd:2379")
        .withEnv("MARKET_LEASE_ETCD_TTL_SECONDS", "10")
        .withEnv("MARKET_LEASE_ETCD_HEARTBEAT_INTERVAL_SECONDS", "3")
        .withCreateContainerCmdModifier(cmd -> cmd.withHostConfig(
            cmd.getHostConfig().withBinds(
                new Bind(sharedVolumeName, new Volume("/data/market")))))
        .withExposedPorts(OE_PORT, MANAGEMENT_PORT);
    primaryContainer.start();

    awaitHealthUp(primaryContainer, MANAGEMENT_PORT, "recovery", STARTUP_TIMEOUT);

    String primaryAeronMdUri = aeronUdpUri("matching-primary", AERON_MD_PORT);

    // 3. Start standby concurrently with relay (after primary ready)
    standbyContainer = new GenericContainer<>(MARKET_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("matching-standby")
        .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-primary")
        .withEnv("MARKET_MATCHING_ROLE", "standby")
        .withEnv("MARKET_LEASE_TYPE", "ETCD")
        .withEnv("MARKET_LEASE_ETCD_ENDPOINTS", "http://etcd:2379")
        .withCreateContainerCmdModifier(cmd -> cmd.withHostConfig(
            cmd.getHostConfig().withBinds(
                new Bind(sharedVolumeName, new Volume("/data/market")))))
        .withExposedPorts(MANAGEMENT_PORT);
    standbyContainer.start();

    // 4. Start relay
    relayContainer = new GenericContainer<>(MARKET_IMAGE)
        .withNetwork(network)
        .withNetworkAliases("relay")
        .withEnv("SPRING_PROFILES_ACTIVE", "topology-c-relay")
        .withEnv("MARKET_MARKETDATA_RELAY_CHANNEL_AERON_ENDPOINT", primaryAeronMdUri)
        .withExposedPorts(MD_PORT, MANAGEMENT_PORT);
    relayContainer.start();

    // Wait for standby lag metric to appear (CT-07 standby gate)
    awaitStandbyLagPresent(STARTUP_TIMEOUT);

    awaitHealthUp(relayContainer, MANAGEMENT_PORT, "relayReadiness", STARTUP_TIMEOUT);
}
```

**Dependencies:** All `ContainerTestBase` dependencies; Docker client API (for SIGKILL, volume management); `java.net.http.HttpClient` for lag metric polling.

---

#### `HappyPathContainerTest`

**Package:** `com.soliscode.market.containertests.phase1`

**Purpose:** Phase 1 test class. Exercises the happy-path order flow end-to-end: two crossing limit orders produce fill execution reports, and the relay delivers a market data snapshot.

**Extends:** `ContainerTestBase`

**Key test methods:**

```java
@Test
void crossingLimitOrdersProduceFillsAndMarketDataSnapshot() {
    // Submit buy and sell at same price
    // awaitExecReportWithType(buyClOrdId, '2', timeout) — Fill
    // awaitExecReportWithType(sellClOrdId, '2', timeout) — Fill
    // marketDataClient.awaitSnapshot(instrumentId, timeout)
    // assertThat(snapshot).hasNoLevels() — book is empty after two fills
}
```

**Acceptance criteria covered:** AC-CT-05 (CT-10).

---

#### `MarketDataRelayContainerTest`

**Package:** `com.soliscode.market.containertests.phase1`

**Purpose:** Phase 1 test class. Verifies the relay path: a resting order appears in the market data snapshot; cancelling it removes the level.

**Extends:** `ContainerTestBase`

**Key test methods:**

```java
@Test
void restingOrderAppearsInSnapshotAndCancelRemovesIt() {
    // Submit resting buy limit
    // awaitExecReportWithType(clOrdId, '0', timeout) — New
    // marketDataClient.awaitSnapshotWithBidLevel(instrumentId, price, timeout)
    // Submit cancel
    // awaitExecReportWithType(clOrdId, '4', timeout) — Cancelled
    // marketDataClient.awaitSnapshotWithNoBidLevels(instrumentId, timeout)
}
```

**Acceptance criteria covered:** AC-CT-06 (CT-11).

---

#### `IncrementalMarketDataContainerTest`

**Package:** `com.soliscode.market.containertests.phase1`

**Purpose:** Phase 1 test class. Verifies incremental market data delivery (Feature 026 path): MDUpdateType=1 subscription receives `35=W` baseline then `35=X` with monotonically increasing `RptSeq`.

**Extends:** `ContainerTestBase`

**Key override:** overrides `@BeforeAll` to inject `MARKET_MARKETDATA_INCREMENTAL_ENABLED=true` before calling `super.startPhase1Containers()`.

**Key test methods:**

```java
@Test
void incrementalSubscriptionReceivesBaselineThenDelta() {
    // MarketDataTestClient subscribes with MDUpdateType=1
    // Submit resting order
    // assertThat(capturedIncrementals).first().hasField(MDUpdateType, 0) — full refresh
    // Submit second order (partial fill)
    // assertThat(capturedIncrementals).last()
    //     .hasField(MDUpdateType, 1) — incremental
    //     .hasMonotonicallyIncreasingRptSeq()
}
```

**Acceptance criteria covered:** AC-CT-07 (CT-12).

---

#### `CrashAndPromoteContainerTest`

**Package:** `com.soliscode.market.containertests.phase2`

**Purpose:** Phase 2 HA test class. Exercises the crash-and-promote scenario: submit resting orders, await standby synchronisation, SIGKILL the primary, await standby promotion and FIX reconnect, verify recovered book.

**Extends:** `HaContainerTestBase`

**Key test methods:**

```java
@Test
void sigkillPrimaryStandbyPromotesAndOrderBookSurvives() {
    // 1. Submit resting buy order
    // 2. awaitStandbyLagBelow(0, Duration.ofSeconds(30))
    // 3. triggerPrimaryKill()
    // 4. awaitPromotion(Duration.ofSeconds(60)) — standby RecoveryHealthIndicator UP
    // 5. awaitLogon(Duration.ofSeconds(60)) — FixTestClient reconnects via QFJ
    // 6. Submit opposing sell at same price
    // 7. awaitExecReportWithType(sellClOrdId, '2', timeout) — Fill proves resting order survived
}
```

**Acceptance criteria covered:** AC-CT-08, AC-CT-09, AC-CT-10, AC-CT-11, AC-CT-17 (CT-13, CT-14, CT-15).

---

#### `ContainerReadinessPoller`

**Package:** `com.soliscode.market.containertests`

**Purpose:** Utility class. Polls Spring Actuator endpoints (`/health`, `/metrics`) over HTTP using `java.net.http.HttpClient`. Encapsulates retry loop, JSON parsing (Jackson `ObjectMapper`), timeout enforcement, and diagnostic message assembly. Stateless; all methods are static.

**Thread safety:** Stateless static methods; thread-safe.

**Key methods:**

```java
// Poll /actuator/health and return true when named component status == "UP"
public static void awaitComponentUp(String host, int port,
                                    String componentName,
                                    Duration timeout,
                                    Supplier<String> logSupplier);

// Poll /actuator/metrics/{metricName} and return when reported value <= threshold
public static void awaitMetricBelow(String host, int port,
                                    String metricName,
                                    long threshold,
                                    Duration timeout,
                                    Supplier<String> logSupplier);

// Parse {"measurements":[{"statistic":"VALUE","value":N}]} and return N as long
static long extractMetricValue(String json);
```

**Dependencies:** `java.net.http.HttpClient`, Jackson `ObjectMapper`.

---

### `market-marketdata` module

---

#### `RelayReadinessIndicator`

**Package:** `com.soliscode.market.marketdata`

**Purpose:** Spring Actuator `HealthIndicator` component. Reports `DOWN` until the relay process has received at least one `DUMP_END` frame from the matching-primary and the `DepthCacheStore` is populated. Reports `UP` thereafter. Satisfies the CT-07 relay readiness gate.

**Thread safety:** `health()` is called from the Actuator HTTP thread. The `AtomicBoolean relayReady` is the only shared state; its atomic visibility guarantee is sufficient.

**State:** Two states only: DOWN (initial) and UP (permanent after transition).

**Key fields:**

```java
private final AtomicBoolean relayReady; // injected — shared with BookChangeConsumer
```

**Key methods:**

```java
@Override
public Health health() {
    return relayReady.get()
        ? Health.up().withDetail("reason", "DUMP_END received, DepthCache populated").build()
        : Health.down().withDetail("reason", "Awaiting DUMP_END from matching-primary").build();
}
```

**Spring wiring:** `@Component` annotation; `relayReady` injected via constructor from the `AtomicBoolean` bean declared in `MarketDataConfig`.

**Activation:** Active only in relay process (profile `topology-c-relay` and `topology-b-relay`). Guarded by `@ConditionalOnProperty(name = "market.market-data.relay-channel.enabled", havingValue = "true")` or an equivalent profile condition.

**Dependencies:** `spring-boot-starter-actuator`, `AtomicBoolean` (from `MarketDataConfig` bean).

---

## Modified Classes

### `market-marketdata`: `BookChangeConsumer`

**Location:** `/market-marketdata/src/main/java/com/soliscode/market/marketdata/BookChangeConsumer.java`

**Change:** Add `relayReady` `AtomicBoolean` field. Set it to `true` the first time the relay process processes a `DUMP_END` frame (after the `DepthCacheStore` has been updated). The `DUMP_END` is the sentinel frame emitted by the matching-primary at the end of the initial snapshot dump; the relay's `BookChangeConsumer` already processes this transition point.

**New constructor parameter:**

```java
// Add to both constructors — nullable to preserve Topology A/B compatibility
private final @Nullable AtomicBoolean relayReady; // null in non-relay deployments
```

**New logic in `drainBookChangedEvents()`:**

```java
// After processing a DUMP_END BookChanged event:
if (event.eventType() == BookChangedEventType.DUMP_END && relayReady != null) {
    relayReady.set(true);
}
```

**Backward compatibility:** `relayReady` parameter defaults to `null` when not provided. Existing Topology A and B wiring is unchanged; only the relay-process `@Bean` declarations in `MarketDataConfig` pass a non-null value.

**Why here and not in `RelayFrameDispatcher`:** `BookChangeConsumer` is the single-threaded event loop that processes the `DUMP_END` sentinel from the matching-primary in the relay process. Setting `relayReady` here is on-thread and allocation-free. `RelayFrameDispatcher` dispatches FIX frames to subscribers and is not the correct hook for the readiness gate.

---

### `market-marketdata`: `MarketDataConfig`

**Location:** `market-app/src/main/java/com/soliscode/market/app/config/MarketDataConfig.java` (or the equivalent relay-profile configuration class in `market-marketdata` or `market-app`)

**Change:** Declare an `AtomicBoolean relayReady` `@Bean` and inject it into both `RelayReadinessIndicator` and `BookChangeConsumer`.

```java
@Bean
@ConditionalOnProperty(name = "market.market-data.relay-channel.enabled", havingValue = "true")
public AtomicBoolean relayReady() {
    return new AtomicBoolean(false);
}

@Bean
@ConditionalOnProperty(name = "market.market-data.relay-channel.enabled", havingValue = "true")
public RelayReadinessIndicator relayReadinessIndicator(AtomicBoolean relayReady) {
    return new RelayReadinessIndicator(relayReady);
}

// BookChangeConsumer bean declaration gains relayReady parameter:
@Bean
public BookChangeConsumer bookChangeConsumer(
        DepthCacheStore depthCacheStore,
        SnapshotEncoder snapshotEncoder,
        // ... other deps ...
        @Nullable AtomicBoolean relayReady) { // null in non-relay profiles
    return new BookChangeConsumer(/* ... */, relayReady);
}
```

---

### `market-test-support`: `FixTestClient`

**Location:** `/market-test-support/src/main/java/com/soliscode/market/test/fix/FixTestClient.java`

**Change:** Replace the existing `CompletableFuture<Void> logonFuture` / `logoutFuture` pattern with resettable `CountDownLatch` fields to support Phase 2 reconnect (where `onLogon()` fires a second time after standby promotion).

**Existing code that changes:**

```java
// BEFORE:
private final CompletableFuture<Void> logonFuture = new CompletableFuture<>();
private final CompletableFuture<Void> logoutFuture = new CompletableFuture<>();
```

**After:**

```java
// AFTER: volatile latch references — replaced atomically on each logout/logon cycle
private volatile CountDownLatch logonLatch = new CountDownLatch(1);
private volatile CountDownLatch logoutLatch = new CountDownLatch(1);
```

**New public method:**

```java
/// Blocks until the FIX session reaches Logon state or the timeout elapses.
/// Safe to call multiple times across reconnect cycles — each call creates a
/// new latch in onLogout() so the next onLogon() decrements a fresh latch.
///
/// @param timeout maximum wait duration
/// @throws AssertionError if Logon is not confirmed within {@code timeout}
public void awaitLogon(Duration timeout) {
    try {
        boolean signalled = logonLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!signalled) {
            throw new AssertionError(
                "FIX Logon not confirmed within " + timeout
                + " for sender=" + senderCompId);
        }
    } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new RuntimeException(
            "Interrupted awaiting Logon for sender=" + senderCompId, e);
    }
}
```

**Modified callbacks:**

```java
@Override
public void onLogon(SessionID sessionId) {
    log.info("Logon confirmed: {}", sessionId);
    logonLatch.countDown();       // unblocks awaitLogon()
}

@Override
public void onLogout(SessionID sessionId) {
    log.info("Logout: {}", sessionId);
    logoutLatch.countDown();
    logonLatch = new CountDownLatch(1); // reset for next reconnect cycle
}
```

**Impact on `start()`:** `start()` replaces the `logonFuture.get(10, ...)` call with `awaitLogon(Duration.ofSeconds(10))`. This is a transparent change — callers of `start()` are unaffected.

**Impact on `awaitLogout()`:** `awaitLogout()` replaces `logoutFuture.get(...)` with `logoutLatch.await(...)`. Semantics are identical.

---

## Data Flow Traces

### Phase 1 Startup Sequence

```mermaid
sequenceDiagram
    participant JVM as Test JVM
    participant DN as Docker Network
    participant MP as matching-primary
    participant RL as relay

    JVM->>DN: Network.newNetwork()
    JVM->>MP: new GenericContainer(MARKET_IMAGE).withNetwork(DN)
    JVM->>MP: container.start() — profile=topology-c-primary
    Note over MP: Spring Boot starts, MediaDriver launches, RecoveryHealthIndicator=DOWN
    Note over MP: Recovery completes, RecoveryHealthIndicator=UP
    JVM->>JVM: awaitHealthUp(primary, "recovery", 120s)
    JVM->>JVM: aeronUdpUri("matching-primary", AERON_MD_PORT) -> uri
    JVM->>RL: new GenericContainer(MARKET_IMAGE).withEnv("...relay.uri", uri)
    JVM->>RL: container.start() — profile=topology-c-relay
    Note over RL: Aeron subscriber connects to primary Aeron publisher
    Note over MP: Primary sends DUMP_END on Aeron channel
    Note over RL: BookChangeConsumer processes DUMP_END, relayReady.set(true)
    Note over RL: RelayReadinessIndicator.health() returns UP
    JVM->>JVM: awaitHealthUp(relay, "relayReadiness", 120s)
    JVM->>JVM: getMappedPort(OE_PORT) -> orderEntryPort
    JVM->>JVM: getMappedPort(MD_PORT) -> marketDataPort
    JVM->>JVM: new FixTestClient(settings, senderCompId, targetCompId).start()
    JVM->>JVM: new MarketDataTestClient(settings, ...).start()
    JVM->>JVM: fixClient.awaitLogon(Duration.ofSeconds(30))
```

### Phase 2 Startup Sequence

```mermaid
sequenceDiagram
    participant JVM as Test JVM
    participant ET as etcd
    participant MP as matching-primary
    participant SB as matching-standby
    participant RL as relay

    JVM->>JVM: createNamedVolume("market-ct-CrashAndPromoteContainerTest-UUID")
    JVM->>ET: etcdContainer.start()
    Note over ET: etcd cluster healthy
    JVM->>MP: primaryContainer.start() (etcd endpoint + shared volume injected)
    Note over MP: RecoveryHealthIndicator UP, lease acquired from etcd
    JVM->>SB: standbyContainer.start() (etcd endpoint + shared volume)
    JVM->>RL: relayContainer.start() (Aeron URI points to matching-primary alias)
    Note over SB: Tailing sequencer log via shared volume, lag metric published
    JVM->>JVM: awaitStandbyLagPresent(120s) — lag metric appears in standby /actuator/metrics
    Note over RL: DUMP_END received, RelayReadinessIndicator UP
    JVM->>JVM: awaitHealthUp(relay, "relayReadiness", 120s)
    JVM->>JVM: FIX clients connected and logged on
```

### Phase 1 Happy-Path Order Flow

```mermaid
sequenceDiagram
    participant FIX as FixTestClient
    participant MP as matching-primary
    participant RL as relay
    participant MD as MarketDataTestClient

    FIX->>MP: NewOrderSingle (buy, limit, qty=100 at 100.00)
    MP-->>FIX: ExecutionReport ExecType=0 (New)
    FIX->>MP: NewOrderSingle (sell, limit, qty=100 at 100.00)
    Note over MP: Matching engine matches buy+sell
    MP-->>FIX: ExecutionReport ExecType=2 (Fill, buy side)
    MP-->>FIX: ExecutionReport ExecType=2 (Fill, sell side)
    Note over MP: BookChanged event published on Aeron UDP to relay alias
    MP->>RL: BookChanged (Aeron UDP unicast via Docker network alias)
    Note over RL: BookChangeConsumer updates DepthCacheStore, encodes snapshot
    RL-->>MD: MarketDataSnapshotFullRefresh 35=W (empty book after fills)
```

### Phase 2 Crash-and-Promote Sequence

```mermaid
sequenceDiagram
    participant FIX as FixTestClient
    participant MP as matching-primary
    participant SB as matching-standby
    participant ET as etcd
    participant RL as relay
    participant TH as Test Harness

    FIX->>MP: NewOrderSingle (resting buy limit)
    MP-->>FIX: ExecutionReport ExecType=0 (New)
    Note over SB: Tailing shared volume command log, applying commands
    TH->>TH: awaitStandbyLagBelow(0, 30s) — polls SB /actuator/metrics/matching.standby.lag
    TH->>MP: SIGKILL (Docker kill API via DockerClient)
    Note over MP: Process terminated immediately
    Note over ET: Primary lease heartbeat stops
    ET->>ET: TTL elapses (market.lease.etcd.ttl-seconds=10)
    SB->>ET: tryAcquire lease — succeeds (fencing token N+1)
    Note over SB: Promotes to primary role, begins serving FIX sessions
    TH->>TH: awaitPromotion(60s) — polls SB /actuator/health until RecoveryHealthIndicator UP
    Note over FIX: QFJ ReconnectInterval fires — TCP connect to standby OE port
    FIX->>SB: FIX Logon
    SB-->>FIX: FIX Logon ACK
    TH->>TH: fixClient.awaitLogon(60s) — CountDownLatch.await()
    FIX->>SB: NewOrderSingle (sell, crosses resting buy)
    SB-->>FIX: ExecutionReport ExecType=2 (Fill) — proves resting order survived
```

---

## Maven Module Configuration

### `market-container-tests/pom.xml` (structure)

```xml
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>com.soliscode</groupId>
    <artifactId>market</artifactId>
    <version>1.0-SNAPSHOT</version>
  </parent>

  <artifactId>market-container-tests</artifactId>
  <packaging>jar</packaging>

  <description>
    Container-based system tests for Topology C using Testcontainers.
    Skipped by default (skip.container.tests=true). Activate with
    mvn verify -pl market-container-tests -Dskip.container.tests=false
  </description>

  <dependencies>
    <!-- market-app fat JAR: provided scope so Maven resolves the artifact
         and the JAR is present at market-app/target/ before tests run -->
    <dependency>
      <groupId>com.soliscode</groupId>
      <artifactId>market-app</artifactId>
      <scope>provided</scope>
    </dependency>
    <dependency>
      <groupId>com.soliscode</groupId>
      <artifactId>market-test-support</artifactId>
      <scope>test</scope>
    </dependency>

    <!-- Testcontainers -->
    <dependency>
      <groupId>org.testcontainers</groupId>
      <artifactId>testcontainers</artifactId>
      <version>${testcontainers.version}</version>
      <scope>test</scope>
    </dependency>
    <dependency>
      <groupId>org.testcontainers</groupId>
      <artifactId>junit-jupiter</artifactId>
      <version>${testcontainers.version}</version>
      <scope>test</scope>
    </dependency>

    <!-- Jackson for Actuator JSON parsing in ContainerReadinessPoller -->
    <dependency>
      <groupId>com.fasterxml.jackson.core</groupId>
      <artifactId>jackson-databind</artifactId>
      <scope>test</scope>
    </dependency>

    <!-- JUnit 5 + AssertJ -->
    <dependency>
      <groupId>org.junit.jupiter</groupId>
      <artifactId>junit-jupiter</artifactId>
    </dependency>
    <dependency>
      <groupId>org.assertj</groupId>
      <artifactId>assertj-core</artifactId>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-failsafe-plugin</artifactId>
        <configuration>
          <!-- Skip by default; activate with -Dskip.container.tests=false -->
          <skipITs>${skip.container.tests}</skipITs>
          <!-- Match test class naming convention -->
          <includes>
            <include>**/*ContainerTest.java</include>
          </includes>
          <!-- Failsafe report dir: target/failsafe-reports -->
          <reportsDirectory>${project.build.directory}/failsafe-reports</reportsDirectory>
          <argLine>
            --enable-preview
            --add-opens java.base/jdk.internal.misc=ALL-UNNAMED
            --add-opens java.base/sun.nio.ch=ALL-UNNAMED
          </argLine>
        </configuration>
        <executions>
          <execution>
            <goals>
              <goal>integration-test</goal>
              <goal>verify</goal>
            </goals>
          </execution>
        </executions>
      </plugin>

      <!-- Surefire: skip all tests in this module (no unit tests here) -->
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <configuration>
          <skipTests>true</skipTests>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
```

### Root `pom.xml` change

Add `<module>market-container-tests</module>` to the `<modules>` block and add `skip.container.tests` to `<properties>`:

```xml
<properties>
  <!-- existing -->
  <skip.system.tests>true</skip.system.tests>
  <!-- new -->
  <skip.container.tests>true</skip.container.tests>
</properties>

<modules>
  <!-- existing modules ... -->
  <module>market-container-tests</module>
</modules>
```

### Testcontainers version management in parent `pom.xml`

```xml
<properties>
  <testcontainers.version>1.20.4</testcontainers.version>
</properties>

<dependencyManagement>
  <dependencies>
    <!-- Testcontainers BOM -->
    <dependency>
      <groupId>org.testcontainers</groupId>
      <artifactId>testcontainers-bom</artifactId>
      <version>${testcontainers.version}</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

### Fat JAR dependency resolution

`market-container-tests` declares a `provided`-scope dependency on `market-app`. Because Maven resolves the entire reactor before building any module, `market-app` is built before `market-container-tests`. The `ImageFromDockerfile` in `ContainerTestBase` searches for the fat JAR at:

```
${project.basedir}/../market-app/target/market-app-${project.version}.jar
```

This path is deterministic across all developer machines and CI environments. If the JAR is absent, `buildImage()` throws an `IllegalStateException` with an actionable error message: `"market-app fat JAR not found. Run: mvn package -pl market-app -am"`.

### CI gate command

```bash
mvn verify -pl market-container-tests -Dskip.container.tests=false \
    -am --no-transfer-progress
```

`-am` (also make) ensures Maven builds `market-app` and its transitive dependencies before running the container tests. The CI job runs on a Linux runner to satisfy CT-20.

---

## Configuration Parameters

| Parameter | Default | Source | Notes |
|-----------|---------|--------|-------|
| `skip.container.tests` | `true` | Maven property | Controls Failsafe `<skipITs>` in `market-container-tests` |
| `market.container.tests.startup-timeout-seconds` | `120` | JVM system property (read by `ContainerTestBase`) | Maximum seconds to wait for each readiness gate |
| `market.container.tests.image-tag` | `market-app:test-snapshot` | `ContainerTestBase` constant | Testcontainers image tag; no registry required |
| `market.container.tests.phase2.etcd-image` | `quay.io/coreos/etcd:v3.5` | `HaContainerTestBase` constant | etcd container image |
| `market.container.tests.phase2.volume-prefix` | `market-ct-` | `HaContainerTestBase` constant | Prefix for named Docker volumes; test class name + UUID appended |
| `market.lease.etcd.ttl-seconds` | `10` | Container env var (`MARKET_LEASE_ETCD_TTL_SECONDS`) | Etcd lease TTL in Phase 2 containers; shorter than production to reduce test duration |
| `market.lease.etcd.heartbeat-interval-seconds` | `3` | Container env var | Etcd heartbeat interval in Phase 2 containers |
| `market.persistence.snapshot-interval-seconds` | `30` | Container env var (Phase 2 only) | Reduced from 300 to enable snapshot-based recovery tests within the test timeout |
| `market.market-data.incremental.enabled` | `false` | Container env var (Phase 1 `IncrementalMarketDataContainerTest` only) | Enables incremental market data path (Feature 026) |
| Aeron MD port (internal) | `20000` | `ContainerTestBase` constant | Internal port for Aeron UDP market data channel; not mapped to host |
| Aeron CMD port (internal) | `20001` | `ContainerTestBase` constant | Internal port for Aeron UDP command channel; not mapped to host |
| OE FIX port (internal) | `9876` | `ContainerTestBase` constant | Order-entry FIX acceptor port inside the container; mapped to an ephemeral host port |
| MD FIX port (internal) | `9877` | `ContainerTestBase` constant | Market-data FIX acceptor port inside the relay container; mapped to an ephemeral host port |
| Management port (internal) | `8080` | `ContainerTestBase` constant | Spring Actuator management port; mapped for health/metrics polling |

---

## Error Handling

| Condition | Detection Point | Behavior | Test Outcome |
|-----------|----------------|----------|--------------|
| Fat JAR not found at image build time | `ContainerTestBase.buildImage()` at test-class load | `IllegalStateException` with message: `"market-app fat JAR not found. Run: mvn package -pl market-app -am"` | Entire test class fails to load; no container starts |
| Container readiness gate times out (CT-19) | `ContainerReadinessPoller.awaitComponentUp()` | Capture container log to Failsafe report dir; throw `AssertionError` identifying container role and unsatisfied gate | Test fails with diagnostic; `@AfterAll` teardown proceeds |
| etcd unhealthy at Phase 2 startup | `HaContainerTestBase.startPhase2Containers()` Testcontainers wait strategy | Testcontainers timeout on `Wait.forHttp("/health")`; container logs captured; startup fails | Phase 2 test class setup fails before any matching container starts |
| Docker daemon unavailable | `ContainerTestBase.buildImage()` / first `container.start()` | Testcontainers `ContainerLaunchException` with descriptive message | Test class load fails; CI job fails with clear error |
| Aeron channel not connected within startup timeout | `awaitHealthUp(primary, "recovery", ...)` — `RecoveryHealthIndicator` stays DOWN | Timeout expires; container log captured; test fails with message identifying `recovery` as the unsatisfied gate | Test fails at startup; teardown stops and removes the primary container |
| Relay DUMP_END not received within startup timeout | `awaitHealthUp(relay, "relayReadiness", ...)` — `RelayReadinessIndicator` stays DOWN | Timeout expires; both container logs captured; test fails | Test fails at startup; teardown stops both containers |
| Standby lag does not reach threshold before SIGKILL deadline | `awaitStandbyLagBelow()` timeout | `AssertionError` with current lag value, threshold, and elapsed time; test fails before `triggerPrimaryKill()` is called | Crash-and-promote test fails at barrier; no SIGKILL issued; teardown proceeds |
| Standby does not promote within `awaitPromotion()` timeout | `awaitPromotion()` HTTP polling loop | `AssertionError` identifying standby container and elapsed time; all four container logs captured to report dir | Test fails post-SIGKILL; teardown stops remaining containers |
| FIX logon not confirmed after promotion within `awaitLogon()` timeout | `FixTestClient.awaitLogon()` `CountDownLatch.await()` | `AssertionError` with senderCompId and timeout duration | Test fails post-promotion; teardown proceeds |
| Named Docker volume not writable inside container | `HaContainerTestBase` volume writability check (exec into container pre-test) | `ContainerExecException`; setup fails with message identifying volume name and mount path | Phase 2 test class setup fails before FIX traffic is sent |
| Port mapping collision (parallel CI runs) | N/A — Testcontainers always assigns ephemeral host ports | No collision possible; `getMappedPort()` returns a unique host port per container instance | No impact; parallel test class executions receive independent port assignments |
| Container log capture failure in `@AfterAll` | `captureContainerLogs()` `IOException` | Logged as a warning; container shutdown proceeds regardless | Logs may be incomplete; test outcome is unaffected |
| Aeron UDP unreliable on macOS | Readiness gate polling + event-driven synchronisation | No `Thread.sleep()` workarounds; readiness gates absorb timing variance; intermittent macOS failures annotated with `@DisabledOnOs(OS.MAC)` only if shown to be deterministically failing, not as a preemptive workaround | CI gate on Linux is authoritative (CT-20) |

---

## Acceptance Criteria Mapping

| AC | Rule | Implementing Class(es) / Method(s) |
|----|------|------------------------------------|
| AC-CT-01 | CT-01: Dedicated module, skip flag, CI gate | `market-container-tests/pom.xml` — `<skipITs>${skip.container.tests}</skipITs>`; root `pom.xml` `<module>` entry; CI job definition |
| AC-CT-02 | CT-02: `ImageFromDockerfile` from fat JAR | `ContainerTestBase.buildImage()` — `ImageFromDockerfile` from `market-app/target/market-app-*.jar` |
| AC-CT-03 | CT-03: Phase 1 containers with correct profiles | `ContainerTestBase.startPhase1Containers()` — `SPRING_PROFILES_ACTIVE=topology-c-primary` and `topology-c-relay` |
| AC-CT-04 | CT-04: Phase 2 adds standby + etcd | `HaContainerTestBase.startPhase2Containers()` — `etcdContainer` + `standbyContainer` start |
| AC-CT-05 | CT-05: HIGH_PERF Aeron UDP transport; aliases in URIs | `ContainerTestBase.aeronUdpUri()` — `aeron:udp?endpoint=<alias>:<port>`; Docker network aliases |
| AC-CT-06 | CT-06: Dynamic mapped ports | `ContainerTestBase.orderEntryPort()` / `marketDataPort()` — `getMappedPort()` after `start()` |
| AC-CT-07 | CT-07: Readiness gates — primary RecoveryHealthIndicator, relay RelayReadinessIndicator, standby lag metric | `ContainerReadinessPoller.awaitComponentUp("recovery", ...)`, `awaitComponentUp("relayReadiness", ...)`, `awaitStandbyLagPresent()` |
| AC-CT-08 | CT-08: Startup order: etcd → primary → standby+relay | `HaContainerTestBase.startPhase2Containers()` — sequential start calls in prescribed order |
| AC-CT-09 | CT-09: Per-test-class isolated Docker network and named volumes | `ContainerTestBase` — `Network.newNetwork()` in `@BeforeAll`; `HaContainerTestBase` — unique volume name with UUID |
| AC-CT-10 | CT-10: Happy-path — two crossing orders → fills + snapshot | `HappyPathContainerTest.crossingLimitOrdersProduceFillsAndMarketDataSnapshot()` |
| AC-CT-11 | CT-11: Relay — resting order in snapshot; cancel removes it | `MarketDataRelayContainerTest.restingOrderAppearsInSnapshotAndCancelRemovesIt()` |
| AC-CT-12 | CT-12: Incremental — 35=W baseline + 35=X with monotonic RptSeq | `IncrementalMarketDataContainerTest.incrementalSubscriptionReceivesBaselineThenDelta()` |
| AC-CT-13 | CT-13: Crash-and-promote — SIGKILL, promotion, recovered book, fills | `CrashAndPromoteContainerTest.sigkillPrimaryStandbyPromotesAndOrderBookSurvives()` |
| AC-CT-14 | CT-14: Real etcd with production TTL/heartbeat values | `HaContainerTestBase` — `MARKET_LEASE_ETCD_TTL_SECONDS=10`, `MARKET_LEASE_ETCD_HEARTBEAT_INTERVAL_SECONDS=3` env vars |
| AC-CT-15 | CT-15: Shared named volume covering command-log, snapshot, watermark | `HaContainerTestBase` — named volume mounted at `/data/market` in both primary and standby containers |
| AC-CT-16 | CT-16: Aeron IPC dirs scoped to container local filesystem | Each container's embedded `MediaDriver` writes its Aeron directory to `/tmp/aeron-<pid>` inside the container; no host path mounts for Aeron IPC |
| AC-CT-17 | CT-17: Unique SenderCompID/TargetCompID per test class | `ContainerTestBase` — `senderCompId = "CT-" + simpleClassName() + "-OE"` derived from `getClass().getSimpleName()` |
| AC-CT-18 | CT-18: `@AfterAll` teardown + container logs to report dir | `ContainerTestBase.tearDownPhase1()` / `HaContainerTestBase.tearDownPhase2()` — `captureContainerLogs(reportDir)` then `container.stop()` |
| AC-CT-19 | CT-19: Startup timeout → capture logs, fail descriptively, proceed with teardown | `ContainerReadinessPoller.awaitComponentUp()` — captures `container.getLogs()` on timeout, wraps in `AssertionError` with role/gate identification |
| AC-CT-20 | CT-20: Linux CI preferred; macOS constraint documented; no Thread.sleep() | All synchronisation via readiness gates and `CountDownLatch.await()`; no `Thread.sleep()` calls; module README notes macOS Aeron constraint; CI gate runs on Linux |

---

## Concurrency Notes

**Test JVM thread model:**

- All `@BeforeAll` and `@AfterAll` methods run on a single JUnit thread per test class.
- Test methods within a single class run sequentially (JUnit 5 default; no `@Execution(CONCURRENT)` annotation used here).
- Multiple test classes may run concurrently if Maven Failsafe is configured with `forkCount > 1`, but each class gets its own `Network`, container instances, and port mappings — no shared state between test classes.

**`RelayReadinessIndicator` and `BookChangeConsumer` interaction:**

- `bookChangeConsumer` thread writes `relayReady.set(true)` exactly once.
- `RelayReadinessIndicator.health()` is called from the Spring Actuator HTTP handler thread.
- `AtomicBoolean` provides the required `happens-before` guarantee: the write is visible to all subsequent reads regardless of which thread calls `health()`.
- No lock is needed; the transition is monotonic (DOWN → UP, never reversed).

**`FixTestClient` latch reset:**

- `onLogon()` and `onLogout()` are called from the QFJ callback thread.
- `awaitLogon()` is called from the test thread.
- `logonLatch` is `volatile`; the assignment in `onLogout()` (`logonLatch = new CountDownLatch(1)`) is visible to subsequent reads in `awaitLogon()`.
- Race condition analysis: if `onLogon()` fires before `awaitLogon()` is called, `countDown()` has already decremented the latch to 0, and `awaitLogon()` returns immediately. This is correct behaviour.

**Container lifecycle threads:**

- Testcontainers' `container.start()` blocks the calling thread until the container's wait strategy is satisfied. Phase 1 and Phase 2 `startPhase1Containers()` / `startPhase2Containers()` run sequentially on the `@BeforeAll` thread.
- Standby and relay containers may logically start "concurrently" (after the primary is ready) but are started with sequential `start()` calls; true parallelism is not required and would complicate the Aeron URI injection.

**`ContainerReadinessPoller` HTTP calls:**

- All HTTP polling in `ContainerReadinessPoller` uses a `java.net.http.HttpClient` configured with `executor(Executors.newVirtualThreadPerTaskExecutor())` and a per-request connect timeout. No shared state; safe to call from any thread.

---

## Dependencies on Other Features

| Feature | Dependency | Nature |
|---------|-----------|--------|
| Feature 009 — Persistence | `RecoveryHealthIndicator` in `market-app` used as the readiness gate pattern; snapshot/watermark file layout referenced by Phase 2 shared volume paths | Pattern reference; no code change required in Feature 009 |
| Feature 012 — Matching HA | `StandbyLagMonitor` publishes `matching.standby.lag` Micrometer metric; `awaitStandbyLagBelow()` polls this metric | No code change required; metric must be present for the lag barrier to work |
| Feature 013 — Market Data HA | `MarketDataLeaseHolder` gates market data publishing in the relay process; `RelayReadinessIndicator` co-exists with lease state | No code change; `RelayReadinessIndicator` is independent of the lease |
| Feature 026 — Incremental Market Data | `IncrementalMarketDataContainerTest` exercises the Feature 026 relay path; `MARKET_MARKETDATA_INCREMENTAL_ENABLED=true` is required | No code change; incremental path must be functional before this test passes |
| Feature 031 — Config Service | `market.lease.etcd.*` and other runtime config values injected as env vars; if Feature 031 moves these to `SystemConfigService`, container env var names may need updating | Low risk; container tests use env var injection independent of `SystemConfigService` |
| `market-test-support` — `FixTestClient` | Modified to add resettable `CountDownLatch` for `awaitLogon()`; existing `awaitLogout()` migrated to `CountDownLatch` | Backward-compatible change; all existing callers of `start()` and `awaitLogout()` are unaffected |
