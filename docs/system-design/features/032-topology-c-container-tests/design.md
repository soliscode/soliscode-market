# Feature 032 — Topology C Container-Based System Tests: Design

## Summary

This feature delivers a dedicated container-based system test suite that validates the full Topology C deployment — matching-primary, relay, matching-standby, and etcd — by running each component in its own isolated process container managed by a container orchestration framework. The test infrastructure is organized as a new `market-container-tests` Maven module that is skipped by default and activated only in a dedicated CI gate. The suite is divided into two phases: Phase 1 exercises the happy-path order flow, relay path verification, and incremental market data delivery across a two-container topology (matching-primary + relay); Phase 2 adds a crash-and-promote HA scenario using a three-container topology (etcd + matching-primary + matching-standby) with a shared persistence volume. The harness is structured as a base class hierarchy — `ContainerTestBase` encapsulates Phase 1 container lifecycle (startup ordering, bridge IP resolution, Aeron channel URI injection, readiness gates, port discovery, and teardown); `HaContainerTestBase` extends it to add Phase 2 concerns (etcd-first startup, shared volume management, standby lag synchronisation, SIGKILL delivery, and promotion verification). A `RelayReadinessIndicator` health component is added to the relay process to expose a precise relay readiness gate via the existing `/actuator/health` endpoint. Container images are built from the fat JAR at test-class load time using `ImageFromDockerfile`; no image registry is required.

## Scope

**In scope:**
- `market-container-tests` Maven module: build lifecycle, skip flag, CI gate, image build from fat JAR
- `ContainerTestBase`: Phase 1 container lifecycle — starting matching-primary and relay containers, sequential bridge IP resolution, Aeron channel URI injection, readiness gates, dynamic mapped port exposure, `@AfterAll` teardown
- `HaContainerTestBase extends ContainerTestBase`: Phase 2 additions — etcd container, matching-standby container, shared named volume, standby lag barrier, `triggerPrimaryKill()` / `awaitPromotion()` helpers, volume teardown
- `RelayReadinessIndicator`: new health indicator component in the relay process reporting DOWN until `DUMP_END` is received and `DepthCache` is populated
- Phase 1 test scenarios: `HappyPathContainerTest`, `MarketDataRelayContainerTest`, `IncrementalMarketDataContainerTest`
- Phase 2 test scenario: `CrashAndPromoteContainerTest`
- FIX test client reconnect strategy: QFJ `ReconnectInterval` with `awaitLogon(timeout)` latch in the harness
- Network and volume isolation: per-test-class container network and uniquely named persistence volumes
- Container readiness gates (CT-07), startup ordering (CT-08), diagnostic capture on timeout (CT-19)
- CI platform documentation (Linux preferred, macOS constraint documented — CT-20)

**Out of scope:**
- See [requirements.md Out of Scope section](requirements.md#out-of-scope-v1) for the full list. Key exclusions: Phase 3 full scenario mirroring, session-layer HA containers, RFQ engine containers, Aeron IPC or multicast transport, Kubernetes deployment validation, performance measurement.

## Derivation Notes

The following twelve decisions were made during the requirements and design phases and are recorded here for traceability.

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Module placement | New `market-container-tests` Maven module with `skip.container.tests` flag (default `true`) and a dedicated CI gate | Keeps container tests isolated from the fast-path `market-system-tests` suite; the skip flag allows developer opt-in without slowing CI on every commit; the separate CI gate mirrors the NFR N-11 Topology B/C requirement |
| Inter-container transport (command path) | `HIGH_PERF` transport (Aeron UDP) with each container running its own embedded media driver | Exercises the real Topology C command transport end-to-end; `SOCKET` transport would not validate the Aeron UDP path that production deployments require; macOS constraint is documented rather than papered over |
| Market data relay transport | Aeron UDP unicast between matching-primary and relay containers | Consistent with Aeron UDP throughout; exercises the real Topology C relay path; avoids introducing a transport inconsistency where the command path is Aeron but the market data path is not |
| Phase 2 HA scope | Crash-and-promote only: SIGKILL the primary container, await lease TTL expiry, verify standby promotes and order state survives | Full scenario mirroring of the in-process HA test suite is deferred to Phase 3; crash-and-promote is the most operationally critical HA path and the one most likely to expose container-level gaps |
| FIX client connection | Dynamic mapped ports via the container orchestration framework's port discovery API after container start | Eliminates port collision in parallel CI runs; no hard-coded port assignments in test code |
| Container image strategy | `ImageFromDockerfile` built from the fat JAR at test-class load time; container orchestration framework image cache used after first build | No registry dependency; image is always consistent with the current build artifact; rebuilds only when the JAR changes |
| Test harness structure | Abstract base class hierarchy: `ContainerTestBase` (Phase 1 topology) and `HaContainerTestBase extends ContainerTestBase` (Phase 2 adds etcd and standby) | Startup ordering, readiness gates, IP injection, and teardown written once in inheritable base classes; Phase 2 concerns layered on top without duplicating Phase 1 logic |
| Aeron channel URI resolution | Sequential startup with `withEnv()` injection: read each container's bridge IP after it starts, construct the Aeron channel URI, inject into the next container's environment before calling `start()` | Natural fit with CT-08 ordering; no exec restarts needed; each container receives correctly-scoped URIs before its process starts |
| Standby-lag synchronisation barrier | Poll the standby container's `/actuator/metrics/matching.ha.standby.lag.sequences` endpoint until lag is at or below the configured threshold before triggering SIGKILL | Precise and decoupled from log format; uses the management port already mapped for the CT-07 readiness gate; the lag metric is already maintained by `StandbyLagMonitor` per Feature 012 |
| Phase 1/Phase 2 harness sharing | Shared base class with subclass extension: `ContainerTestBase` brings up matching-primary and relay; `HaContainerTestBase` overrides startup to add etcd-first ordering, standby container, and shared volume attachment; common readiness gates and Aeron URI injection written once | Eliminates duplication of the Phase 1 container lifecycle; Phase 2 test scenarios inherit all Phase 1 verification infrastructure automatically |
| Relay readiness gate for `DUMP_END` | A dedicated `RelayReadinessIndicator` health component in the relay process reports `UP` only after `DUMP_END` is received and `DepthCache` is populated; the test harness polls `/actuator/health` | Consistent with matching-primary's `RecoveryHealthIndicator` pattern; decoupled from log scraping; health endpoint is already mapped for CT-07 |
| FIX client reconnect retry ownership | QFJ built-in `ReconnectInterval` owns transport-level Logon retries; test harness adds an `awaitLogon(timeout)` latch that blocks assertions until `onLogon()` fires or timeout elapses | Clear separation of concerns: QFJ handles TCP reconnect and FIX Logon retries; the harness provides a test-synchronisation barrier without reimplementing FIX retry logic |

## Implementation Approach

### market-container-tests Module

The `market-container-tests` Maven module is declared in the parent POM and activated only when the `skip.container.tests` property is set to `false`. The module declares a `provided`-scope dependency on `market-app` so that the fat JAR is present at a deterministic path (`market-app/target/market-app-${project.version}.jar`) before any test container starts. An `ImageFromDockerfile` descriptor in the test harness base class constructs the container image from this JAR at test-class load time; the container orchestration framework caches the image and skips the build if the JAR has not changed. The module uses the Maven Failsafe plugin to run integration tests, ensuring that the post-integration-test teardown phase fires even on test failure. Container logs are written to the Failsafe report directory for each container.

### ContainerTestBase

`ContainerTestBase` is an abstract JUnit 5 base class that owns the Phase 1 container lifecycle. It follows the startup order mandated by CT-08:

1. **Start matching-primary.** The matching-primary container runs `MarketApplication` with the `topology-c-primary` Spring profile and `InMemoryLeaseManager` (no etcd in Phase 1). The container exposes the order-entry FIX acceptor port and the management port (for health and metrics). After `start()` returns, the harness reads the container's bridge network IP address from the container orchestration framework's network inspection API.

2. **Construct matching-primary Aeron channel URI.** Using the bridge IP obtained in step 1, the harness assembles the Aeron UDP unicast channel URI for both the command-path publisher and the `BookChanged` event publisher. These URIs reference the bridge IP directly — not a hostname alias — to comply with CT-05 and CT-16.

3. **Wait for matching-primary readiness.** The harness polls `/actuator/health` on the management port until `RecoveryHealthIndicator` reports `UP` (or `RECOVERED` in persistence mode) or the startup timeout elapses. On timeout, container log output is captured and the test fails with a message identifying the container role and the unsatisfied gate.

4. **Start relay container.** The relay container runs `MarketDataRelayApplication` with the `topology-c-relay` Spring profile. Before calling `start()`, the harness injects the matching-primary Aeron channel URIs into the relay container's environment via `withEnv()`. The relay exposes the market-data FIX acceptor port and management port.

5. **Wait for relay readiness.** The harness polls `/actuator/health` on the relay's management port until `RelayReadinessIndicator` reports `UP` — confirming that the relay has received at least one `DUMP_END` frame and that `DepthCache` is populated.

6. **Resolve dynamic mapped ports.** After both containers are ready, the harness reads the host-mapped port for the order-entry FIX acceptor (from matching-primary) and the market-data FIX acceptor (from relay). These ports are made available to subclasses as `orderEntryPort()` and `marketDataPort()` accessors.

7. **Initialise test FIX clients.** The harness creates a `FixTestClient` connected to the order-entry port and a `MarketDataTestClient` connected to the market-data port. Each uses a unique `SenderCompID` / `TargetCompID` pair derived from the test class name to prevent session identity collisions in parallel runs.

8. **Await FIX logon.** The harness calls `awaitLogon(timeout)` on each test client, blocking until `onLogon()` fires or the timeout elapses.

`ContainerTestBase` registers a JUnit 5 `@AfterAll` method that stops both containers in reverse order and removes them, regardless of test outcome. Container log output is attached to the Failsafe report during teardown.

### HaContainerTestBase

`HaContainerTestBase extends ContainerTestBase` adds the Phase 2 HA topology. It overrides the startup sequence to prepend etcd and append the matching-standby:

1. **Create shared persistence volume.** The harness creates a named Docker volume with the prefix `market-ct-` followed by the test class name and a random UUID, ensuring per-execution isolation per CT-09 and CT-15. The volume covers the command log directory, snapshot directory, and watermark file path.

2. **Start etcd container.** The harness starts a stock etcd container (`quay.io/coreos/etcd:v3.5`) and waits for its client port to accept connections and its cluster health check to report `healthy`. The etcd endpoint address is captured.

3. **Inject etcd endpoint into matching-primary and inject shared volume.** Before calling `super.startMatchingPrimary()`, the subclass override adds `withEnv()` entries for `market.lease.etcd.endpoints` and attaches the shared named volume at the configured command-log and snapshot paths. The matching-primary container is then started through the inherited Phase 1 startup path (steps 1–5 above), which applies the Phase 1 readiness gate.

4. **Start matching-standby container.** After the matching-primary is ready (per step 3 of the Phase 1 sequence), the harness starts the matching-standby container with the same `topology-c-primary` profile, `market.matching.role=standby`, the shared named volume, and the etcd endpoint. The harness polls the standby's `/actuator/health` endpoint until the standby confirms its tailing is active (lag metric present).

5. **Relay startup and FIX logon** proceed through the inherited Phase 1 path.

`HaContainerTestBase` overrides `@AfterAll` to stop and remove the matching-standby and etcd containers in addition to the Phase 1 containers, and to delete the named persistence volume.

**Helper methods provided to subclasses:**

- `awaitStandbyLagBelow(threshold, timeout)` — polls `/actuator/metrics/matching.ha.standby.lag.sequences` on the standby container until the reported value is at or below `threshold`, or fails the test with a diagnostic message on timeout. This is called by Phase 2 scenarios before triggering the crash.
- `triggerPrimaryKill()` — issues a SIGKILL to the matching-primary container via the container orchestration framework's `kill` API.
- `awaitPromotion(timeout)` — polls the standby container's `/actuator/health` endpoint until its `RecoveryHealthIndicator` reports primary role (i.e., `UP` for the active matching role rather than standby tailing), or fails the test on timeout.

### RelayReadinessIndicator

`RelayReadinessIndicator` is a new health indicator component added to the relay process (`market-marketdata` module). It exposes a single health status on the `/actuator/health` endpoint's component map. Its state machine has two states:

- **DOWN (initial):** The relay has not yet received a `DUMP_END` frame from the matching-primary, or `DepthCache` has not been populated with at least one instrument's book state.
- **UP:** At least one `DUMP_END` frame has been received and `DepthCache` contains a non-empty entry for at least one instrument.

The `DepthCacheLoader` (the component responsible for processing the initial `DUMP_END` sequence from the matching-primary) signals `RelayReadinessIndicator` when the transition condition is met. The indicator registers itself with the framework's `HealthContributorRegistry`; no additional endpoint wiring is required.

This design is consistent with the matching-primary's `RecoveryHealthIndicator` pattern (Feature 009), which follows the same approach of a component-level indicator updated by the domain object that performs the transition.

### Phase 1 Test Scenarios

Each Phase 1 test class extends `ContainerTestBase` and acquires its own isolated container network.

**`HappyPathContainerTest` (Rule CT-10, AC-CT-05):** Connects a `FixTestClient` to the order-entry acceptor and a `MarketDataTestClient` to the relay's market-data acceptor. Submits two opposing limit orders at the same price. Asserts that both sides receive `ExecutionReport` with `ExecType=2 (Fill)`. Asserts that `MarketDataTestClient` receives a `MarketDataSnapshotFullRefresh (35=W)` reflecting the post-fill book state.

**`MarketDataRelayContainerTest` (Rule CT-11, AC-CT-06):** Submits a resting limit order and asserts that `MarketDataTestClient` receives a `35=W` with the resting level. Cancels the order and asserts that `MarketDataTestClient` receives a subsequent `35=W` showing the level removed.

**`IncrementalMarketDataContainerTest` (Rule CT-12, AC-CT-07):** Configured with `market.market-data.incremental.enabled=true`. Connects a `MarketDataTestClient` requesting `MDUpdateType=1`. Asserts receipt of an initial `35=W` baseline, followed by `35=X` messages with monotonically increasing `RptSeq` for each subsequent book-changing operation.

### Phase 2 Test Scenario

**`CrashAndPromoteContainerTest` (Rules CT-13, CT-14, CT-15, AC-CT-08..AC-CT-11, AC-CT-17):** Extends `HaContainerTestBase`. The scenario proceeds in the following steps:

1. Submit one or more limit orders that rest in the book. Record their identities.
2. Call `awaitStandbyLagBelow(threshold, timeout)` to guarantee the standby has applied all submitted commands before the crash is triggered.
3. Call `triggerPrimaryKill()` to SIGKILL the matching-primary container.
4. Call `awaitPromotion(timeout)` to block until the standby reports primary role.
5. Call `awaitLogon(timeout)` to block until the `FixTestClient` re-establishes its FIX session via QFJ's built-in `ReconnectInterval`.
6. Assert that the resting orders submitted before the crash are present in the recovered book by submitting opposing orders and asserting fill execution reports.

### QFJ ReconnectInterval and awaitLogon

The test FIX session configuration sets a short `ReconnectInterval` (for example, 1 second) so that QFJ begins reconnecting immediately after the primary's TCP acceptor disappears. The harness `awaitLogon(timeout)` latch is implemented as a `CountDownLatch` decremented in the `FixTestClient.onLogon()` callback. `CrashAndPromoteContainerTest` calls `awaitLogon()` after `awaitPromotion()` to synchronise before submitting post-promotion orders. This decouples transport-level reconnect (QFJ's responsibility) from test-level assertion synchronisation (the harness's responsibility).

## Data Flow

### Phase 1 — Happy-Path Order Flow

```mermaid
sequenceDiagram
    participant TH as Test Harness (JVM)
    participant FIX as FixTestClient
    participant MP as matching-primary container
    participant RL as relay container
    participant MD as MarketDataTestClient

    TH->>MP: start container (topology-c-primary profile)
    Note over MP: RecoveryHealthIndicator UP
    TH->>RL: start container (topology-c-relay profile, Aeron URI injected)
    Note over RL: RelayReadinessIndicator UP (DUMP_END received)
    TH->>FIX: connect to orderEntryPort (dynamic mapped)
    TH->>MD: connect to marketDataPort (dynamic mapped)
    FIX->>MP: FIX Logon
    MD->>RL: FIX Logon + MarketDataRequest (subscribe)
    FIX->>MP: NewOrderSingle (buy)
    FIX->>MP: NewOrderSingle (sell, crossing)
    Note over MP: matching-primary matches orders
    MP-->>FIX: ExecutionReport ExecType=Fill (buy side)
    MP-->>FIX: ExecutionReport ExecType=Fill (sell side)
    MP->>RL: BookChanged event (Aeron UDP unicast)
    RL-->>MD: MarketDataSnapshotFullRefresh 35=W
```

### Phase 2 — Crash-and-Promote Sequence

```mermaid
sequenceDiagram
    participant TH as Test Harness (JVM)
    participant FIX as FixTestClient
    participant MP as matching-primary container
    participant SB as matching-standby container
    participant ET as etcd container

    Note over TH: awaitStandbyLagBelow(0, timeout)
    TH->>MP: SIGKILL (triggerPrimaryKill)
    Note over MP: process terminated
    Note over ET: lease TTL elapses (market.lease.etcd.ttl-seconds)
    ET-->>SB: lease available
    SB->>ET: tryAcquire lease (fencing token N+1)
    Note over SB: promotes to primary role
    Note over SB: RecoveryHealthIndicator reports primary UP
    TH->>TH: awaitPromotion(timeout)
    FIX->>SB: TCP reconnect (QFJ ReconnectInterval)
    FIX->>SB: FIX Logon + ResendRequest
    SB-->>FIX: FIX Logon + SequenceReset (or gap-fill)
    TH->>TH: awaitLogon(timeout)
    FIX->>SB: NewOrderSingle (opposing order against recovered resting order)
    SB-->>FIX: ExecutionReport ExecType=Fill
```

## Error Handling

| Condition | Component | Behavior | Test Sees |
|-----------|-----------|----------|-----------|
| Relay connects before matching-primary FIX acceptor is open (CT-08 race) | Relay process (Aeron subscriber retry) + `RelayReadinessIndicator` | Relay retries its Aeron subscription with bounded exponential backoff; `RelayReadinessIndicator` stays DOWN until `DUMP_END` arrives; harness readiness gate blocks FIX client connections | Startup proceeds normally; no FIX traffic is sent until the relay gate is satisfied |
| Aeron embedded media driver not initialised before application opens channel | Container startup health check; harness readiness gate (CT-07) | The application process fails its own health check; the harness treats a failed `/actuator/health` as a readiness gate failure | Test fails via CT-19 path: container logs captured, failure message identifies the container role and unsatisfied gate, teardown proceeds |
| Container does not reach readiness gate within startup timeout (CT-19) | Test harness | Captures container log output, fails the test with a message identifying the container role and the unsatisfied readiness gate, proceeds with teardown | Test failure with diagnostic container logs; no orphaned containers |
| FIX logon race after crash-and-promote — standby FIX acceptor not yet open during promotion window | QFJ `ReconnectInterval` + harness `awaitLogon(timeout)` latch | QFJ retries Logon at `ReconnectInterval` until accepted; harness blocks on `awaitLogon(timeout)`; refused TCP connections and FIX `Logout`-on-logon during the promotion window are treated as transient by QFJ and do not terminate the retry loop | Harness blocks transparently; test assertions do not execute until Logon succeeds or timeout elapses |
| Standby not yet tailed past pre-crash orders at time of SIGKILL (R-CT-05) | `awaitStandbyLagBelow()` helper in `HaContainerTestBase` | Phase 2 tests call `awaitStandbyLagBelow(threshold, timeout)` before `triggerPrimaryKill()`; polls standby lag metric until lag is at or below threshold; fails with diagnostic on timeout | Test waits for synchronisation; SIGKILL is only issued after standby has applied all pre-crash commands |
| Shared persistence volume not writable inside container (CT-15) | `HaContainerTestBase` setup | Harness verifies volume mount and writability inside each container before proceeding to order submission; fails at the setup stage with a descriptive error | Test fails at setup, before any FIX traffic is sent |
| Named volume absent or watermark file missing after crash — standby reads position 0 | Matching-standby process (Feature 009 Rule P-06) | Standby handles missing watermark by recovering from position 0 (replay from start of log); this is the defined behaviour from Feature 009 | Phase 2 test accounts for this by verifying book state correctness after promotion regardless of whether a snapshot was taken before the crash |
| etcd container unhealthy at Phase 2 startup | `HaContainerTestBase` startup gate | Matching-primary and matching-standby containers are not started until the etcd health check passes; if etcd does not reach `healthy` within startup timeout, the Phase 2 test class fails at setup | Test fails at setup with a message identifying etcd as the unsatisfied gate; matching containers are never started |
| Container image build fails at test-class load time (CT-02) | Container orchestration framework image build; test class load | The entire test class fails with a descriptive build error that includes the image build log; no test method proceeds; error message states that `mvn package -pl market-app` must be run first | Test class load fails with a clear error before any container starts |
| Aeron UDP unreliable on macOS (R-CT-01, CT-20) | CI platform constraint | No timing-based workarounds or `Thread.sleep()` calls; readiness gates and event-driven synchronisation are used throughout; intermittent failures on macOS are annotated with a platform-awareness marker but not unconditionally skipped; CI gate runs on a Linux runner | macOS developer runs are advisory; CI gate on Linux is authoritative |
| Port mapping collision in parallel CI (CT-09) | Container orchestration framework random port assignment | Test harness never requests a specific host port; all port bindings are ephemeral; parallel test class executions on the same runner receive independent port assignments | No interference between concurrent test class executions |
| Container log capture on test failure (CT-18) | Failsafe plugin + harness `@AfterAll` | `@AfterAll` captures container log output and writes it to the Failsafe report directory before stopping containers; fires on pass, fail, and timeout | Container logs are available in the test report without re-running the test |

## Open Questions

None. All design decisions have been resolved during the requirements and design phases.
