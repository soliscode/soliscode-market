# Feature 032 — Topology C Container-Based System Tests: Requirements

> See [design.md](design.md) for design decisions and approach.
> This feature adds a dedicated test module that validates the full Topology C deployment using isolated process containers managed by a container orchestration framework.
> Related HA requirements: [../012-matching-ha/requirements.md](../012-matching-ha/requirements.md), [../013-marketdata-ha/requirements.md](../013-marketdata-ha/requirements.md), [../014-session-ha/requirements.md](../014-session-ha/requirements.md).
> Related persistence requirements: [../009-persistence/requirements.md](../009-persistence/requirements.md).

---

## Derivation Notes

The following decisions were pre-confirmed and are recorded here for traceability.

| Decision | Choice | Rationale |
|----------|--------|-----------|
| Module placement | New `market-container-tests` Maven module with its own skip flag (`skip.container.tests`, default `true`) and a dedicated CI gate | Keeps container tests isolated from the fast-path `market-system-tests` suite; the skip flag allows developers to opt-in on local machines without slowing CI on every commit; the separate CI gate mirrors the NFR N-11 Topology B/C requirement for a dedicated integration test gate |
| Inter-container transport (command path) | `HIGH_PERF` transport (Aeron UDP); each container runs its own embedded media driver; macOS UDP reliability is a known constraint documented in the Risks section | Exercises the real Topology C command transport end-to-end; `SOCKET` transport would not validate the Aeron UDP path that production deployments require; macOS constraint is documented rather than papered over |
| Market data relay transport | Aeron UDP unicast between the primary and relay containers | Consistent with Aeron UDP throughout; exercises the real Topology C relay path; avoids introducing an inconsistency where the command path is Aeron but the market data path is not |
| Phase 2 HA scope | Crash-and-promote only: SIGKILL the primary container, await lease TTL expiry, verify the standby promotes and order state survives | Full scenario mirroring of the in-process HA test suite is deferred to Phase 3 (future work); crash-and-promote is the most operationally critical HA path and the one most likely to expose container-level gaps |
| FIX client connection | Dynamic mapped ports via the container orchestration framework's port discovery API after container start | Eliminates port collision in parallel CI runs; no hard-coded port assignments in test code |
| Container image strategy | `ImageFromDockerfile` built from the fat JAR at test-class load time; no container image registry required; orchestration framework image cache used after first build | No registry dependency; image is always consistent with the current build artifact; rebuilds only when the JAR changes |

---

## Rules

### Rule CT-01 — Dedicated Test Module

The container-based system tests must reside in a dedicated Maven module (`market-container-tests`) that is separate from `market-system-tests`. The module must declare a build-time skip flag (`skip.container.tests`) that defaults to `true` so that container tests are excluded from the standard developer build and from the commit-level CI gate. A dedicated CI stage must execute the module with `skip.container.tests=false`.

### Rule CT-02 — Container Image from Build Artifact

The container image used by all test containers must be constructed at test-class load time from the fat JAR produced by the `market-app` module. No pre-built or registry-hosted image may be used. The image must be cached by the container orchestration framework between test runs and rebuilt only when the build artifact changes. The `market-container-tests` module must declare a build-time dependency on `market-app` so that the fat JAR is present at a deterministic path before any test container starts.

### Rule CT-03 — Container Roles (Phase 1)

Phase 1 tests must deploy the following container roles, each in its own isolated process container:

- **matching-primary**: runs `MarketApplication` with the `topology-c-primary` profile; owns the matching engine, sequencer, session layer, and order-entry FIX acceptor; publishes `BookChanged` and `BookDelta` events over the high-performance inter-container transport.
- **relay**: runs `MarketDataRelayApplication` with the `topology-c-relay` profile; subscribes to the matching-primary event stream via the high-performance inter-container transport; exposes a market-data FIX acceptor for test clients.

Each container must be assigned a unique internal network address by the container orchestration framework. Containers must communicate via the internal bridge network using those addresses. No inter-container communication may use the host loopback address.

### Rule CT-04 — Container Roles (Phase 2 — HA)

Phase 2 tests must add the following container roles to the Phase 1 topology:

- **matching-standby**: a second `MarketApplication` instance running the same `topology-c-primary` profile with `market.matching.role=standby`; shares persistence volumes with the matching-primary container via a shared named volume; continuously tails the sequencer log and stays warm for promotion.
- **etcd**: a stock etcd service container; both the matching-primary and matching-standby must connect to this container for lease management; the matching-primary container must hold the matching-layer lease and renew it at the configured heartbeat interval.

### Rule CT-05 — Transport Configuration

The command-path transport between the session layer and the matching layer must use `HIGH_PERF` mode (Aeron UDP). Each container must run its own embedded Aeron media driver. The Aeron channel URI used for inter-container communication must reference each container's bridge network IP address (not a hostname alias) unless the container orchestration framework's DNS is configured to resolve hostnames in Aeron URI format. The `market-container-tests` module must supply the Aeron channel URIs to each container via environment variable or configuration file injection at test startup, after container IP addresses are known.

### Rule CT-06 — Port Discovery and FIX Client Connectivity

FIX test clients must connect to container-exposed ports using the dynamic mapped port assigned by the container orchestration framework after each container starts. No test may hard-code a host port number. The following port bindings must be mapped:

- Order-entry FIX acceptor on the matching-primary container.
- Market-data FIX acceptor on the relay container.

The test harness must read both mapped ports after the containers are confirmed ready and supply them to the test FIX client instances.

### Rule CT-07 — Container Readiness Gates

The test harness must not submit FIX traffic until each container has confirmed readiness. Readiness criteria:

- **matching-primary ready**: its FIX acceptor port is accepting TCP connections AND its health endpoint reports the matching layer's `RecoveryHealthIndicator` as `UP` (Topology A mode or `RECOVERED` in persistence mode).
- **relay ready**: its market-data FIX acceptor port is accepting TCP connections AND it has received at least one `DUMP_END` frame from the matching-primary, confirming that `DepthCache` is populated.
- **matching-standby ready (Phase 2)**: its health endpoint reports standby tailing active (lag metric present and non-error).
- **etcd ready (Phase 2)**: its client port is accepting connections and the cluster health check reports `healthy`.

The harness must fail the test with a clear diagnostic message if any container does not reach its readiness gate within a configurable startup timeout.

### Rule CT-08 — Container Startup Order

Containers must be started in the following order to satisfy dependency constraints:

1. etcd (Phase 2 only) — must be healthy before any matching process connects.
2. matching-primary — must reach `RecoveryHealthIndicator = UP/RECOVERED` before the relay or any FIX test client connects.
3. matching-standby (Phase 2) — may start concurrently with the relay after matching-primary is ready.
4. relay — must reach the `DUMP_END` ready gate after matching-primary is ready.

The harness must enforce this order explicitly rather than relying on timing.

### Rule CT-09 — Network Isolation

Each test class must receive its own isolated container network. Containers belonging to different concurrent test class executions must not share a network or a named volume. Named volumes for shared persistence (Phase 2) must be scoped to the individual test class execution. This ensures that parallel CI runs of different test classes do not interfere.

### Rule CT-10 — Phase 1: Happy-Path Order Flow

Phase 1 must include a test scenario that verifies end-to-end order flow through the full Topology C container stack:

1. A `FixTestClient` connects to the order-entry FIX acceptor on the matching-primary container and completes FIX logon.
2. A `MarketDataTestClient` connects to the market-data FIX acceptor on the relay container and subscribes to market data for a configured instrument.
3. The `FixTestClient` submits two opposing limit orders at the same price.
4. The test asserts that both sides receive fill execution reports (`ExecType=2`).
5. The test asserts that the `MarketDataTestClient` receives a `MarketDataSnapshotFullRefresh (35=W)` reflecting the post-fill book state (or an empty book if both sides are fully filled and the feature 026 incremental feed produces a `35=X` sequence ending in an empty book).

This scenario must exercise the full path: FIX inbound → session layer → sequencer → matching layer (across the inter-container transport) → event fan-out → relay (across the market data transport) → market data FIX client.

### Rule CT-11 — Phase 1: Market Data Relay Verification

Phase 1 must include a test scenario that verifies the relay path independently of order matching:

1. A `FixTestClient` submits a limit order that rests in the book (no opposing order).
2. The `MarketDataTestClient` asserts receipt of a `MarketDataSnapshotFullRefresh (35=W)` containing the resting order's price level on the correct side.
3. The `FixTestClient` cancels the resting order.
4. The `MarketDataTestClient` asserts receipt of a subsequent snapshot showing the price level removed.

This scenario confirms that `BookChanged` events emitted by the matching layer traverse the Aeron UDP relay channel and are published by the relay container's FIX acceptor.

### Rule CT-12 — Phase 1: Incremental Market Data (Feature 026)

When `market.market-data.incremental.enabled=true` is set in the container configuration, Phase 1 must include a test scenario verifying that a `MarketDataTestClient` requesting `MDUpdateType=1` receives:

1. An initial `MarketDataSnapshotFullRefresh (35=W)` as the baseline.
2. Subsequent `MarketDataIncrementalRefresh (35=X)` messages with monotonically increasing `RptSeq` for each book-changing operation.

The relay container must forward `DELTA` frames to incremental subscribers and `SNAPSHOT` frames to snapshot subscribers independently.

### Rule CT-13 — Phase 2: Crash-and-Promote HA Scenario

Phase 2 must include a test scenario that verifies the crash-and-promote failover path:

1. The `FixTestClient` submits one or more limit orders that rest in the book; order identities are recorded.
2. The matching-primary container is forcibly terminated (equivalent to SIGKILL) by the test harness.
3. The test harness waits for the etcd lease TTL to expire and for the matching-standby container to acquire the lease and reach a promoted-primary ready state (health endpoint transitions from standby to primary role).
4. The `FixTestClient` reconnects (standard FIX sequence-number resynchronisation via `ResendRequest` / `SequenceReset`).
5. The test asserts that the resting orders submitted before the crash are present in the recovered book, with correct prices, quantities, and side.
6. The `FixTestClient` submits opposing orders against the recovered resting orders and asserts fill execution reports are received, confirming that the promoted primary can execute.

### Rule CT-14 — Phase 2: Lease Management via External Service

Phase 2 tests must use a real external lease-management service container (etcd) rather than an in-memory stub or `InMemoryLeaseManager`. The etcd container must be configured with the same TTL and heartbeat parameters as a production Topology C deployment (`market.lease.etcd.ttl-seconds`, `market.lease.etcd.heartbeat-interval-seconds`). The test harness must supply the etcd endpoint address to both matching containers via environment variable injection.

Phase 1 tests may use `InMemoryLeaseManager` (no etcd container required) because Phase 1 does not exercise failover paths.

### Rule CT-15 — Persistence Volumes (Phase 2)

Phase 2 tests must configure the matching-primary and matching-standby containers to share a named Docker volume for the command log directory (`market.persistence.command-log-dir`) and the snapshot directory (`market.persistence.snapshot-dir`). The watermark file (`market.persistence.command-watermark-path`) must be on the shared volume so that the promoted standby can read the primary's last committed watermark at promotion time (Feature 009 Rule P-03 / Feature 012 Rule 1 HA-05). Each Phase 2 test class execution must use a uniquely named volume to prevent cross-test contamination.

### Rule CT-16 — Aeron Media Driver Configuration

Each container must be configured to run an embedded Aeron media driver with an IPC directory (`aeron.dir`) scoped to the container's local filesystem (e.g., `/dev/shm/aeron-{role}` or a writable tmpfs mount). No two containers may share an Aeron IPC directory. The Aeron channel URIs for UDP unicast must use each container's bridge network IP address, obtained after the container starts. The test harness must inject the resolved channel URIs into each container's configuration before traffic is sent.

### Rule CT-17 — FIX Session Configuration

Each test FIX client session must use a unique SenderCompID and TargetCompID pair to avoid session identity collisions when multiple test classes run concurrently. Session configuration (SenderCompID, TargetCompID, host, port) must be derived at test startup from the container's dynamic mapped port, not from a static configuration file.

### Rule CT-18 — Test Lifecycle and Cleanup

The test harness must stop and remove all containers and named volumes created by a test class after the test class completes, regardless of test outcome (pass, fail, or timeout). Container logs must be captured and attached to the test report output so that failures are diagnosable without re-running tests. The harness must not rely on OS-level process cleanup to remove containers — explicit teardown must be called in an `@AfterAll` (or equivalent) lifecycle method.

### Rule CT-19 — Startup Timeout and Diagnostics

If any container does not reach its readiness gate within the configured startup timeout (`market.container.tests.startup-timeout-seconds`), the test harness must:

1. Capture the container's log output at the point of timeout.
2. Fail the test with a descriptive message that includes the container role, the readiness gate that was not met, and the elapsed time.
3. Proceed with teardown to stop and remove all containers.

The harness must not retry container startup automatically; each test run starts with fresh containers.

### Rule CT-20 — CI Platform Preference

The container test suite must document that Linux-based CI is the preferred execution environment for Aeron UDP inter-container tests. When running on macOS (e.g., developer laptops), Aeron UDP packet delivery across a container bridge network is subject to the macOS Docker networking constraint (UDP via `vpnkit` or `gVisor`). Tests that fail intermittently under macOS UDP may be annotated with a platform-awareness marker but must not be skipped unconditionally on macOS. The CI gate must execute on a Linux runner.

---

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-CT-01 | `market-container-tests` module builds without error when `skip.container.tests=true` (default); no container infrastructure is exercised during the standard `mvn package` build | Build verification |
| AC-CT-02 | When `skip.container.tests=false`, the container test suite is executed as part of the Maven build lifecycle via a dedicated Maven profile or Surefire/Failsafe configuration | Build verification |
| AC-CT-03 | The container image is built from the fat JAR at `market-app/target/market-app-*.jar`; the image contains the application and its runtime dependencies; no registry pull occurs during the build | Integration |
| AC-CT-04 | Each test class starts containers in the required order (etcd → matching-primary → standby/relay → ready gate); a test that receives a readiness timeout failure before the first FIX logon reports the container role and gate that failed, not a generic timeout | Integration |
| AC-CT-05 | Phase 1 happy-path: a `FixTestClient` logs on, submits two crossing limit orders, and receives `ExecType=2 (Fill)` execution reports on both sides; the `MarketDataTestClient` receives a `35=W` snapshot reflecting the post-fill state | E2E container |
| AC-CT-06 | Phase 1 relay: a resting limit order produces a `35=W` snapshot visible to the `MarketDataTestClient` connected to the relay container; cancelling the order produces a subsequent `35=W` showing the level removed | E2E container |
| AC-CT-07 | Phase 1 incremental (when enabled): `MarketDataTestClient` requesting `MDUpdateType=1` receives an initial `35=W` followed by `35=X` messages with monotonically increasing `RptSeq` for each book change; the relay forwards `DELTA` frames only to incremental subscribers | E2E container |
| AC-CT-08 | Phase 2 crash-and-promote: after matching-primary is SIGKILL'd, the matching-standby acquires the etcd lease within `market.lease.etcd.ttl-seconds + 5` seconds and its health endpoint reports primary role; resting orders submitted before the crash are present in the recovered book | E2E container |
| AC-CT-09 | Phase 2 crash-and-promote: after promotion, the `FixTestClient` reconnects via standard FIX sequence-number resynchronisation (`ResendRequest` / `SequenceReset`) without operator intervention | E2E container |
| AC-CT-10 | Phase 2 crash-and-promote: opposing orders submitted to the promoted primary against recovered resting orders produce fill execution reports, confirming that the matching engine is operational after promotion | E2E container |
| AC-CT-11 | Phase 2 lease: etcd TTL and heartbeat parameters match the production Topology C values configured in the test; the standby does not promote before the TTL elapses after primary termination | E2E container |
| AC-CT-12 | No two concurrently running test class executions share a container network or a named persistence volume; each class execution produces independently isolated containers | Build / CI verification |
| AC-CT-13 | After each test class completes (pass or fail), all containers created by that class are stopped and removed; named volumes are deleted; no orphaned containers remain on the Docker host | Integration |
| AC-CT-14 | Container log output is captured and written to the Surefire/Failsafe report directory for each container in the test class; the log is available in the test report without re-running the test | Integration |
| AC-CT-15 | Aeron channel URIs used by containers reference the container bridge network IP addresses, not `localhost` or `127.0.0.1`; the test harness resolves container IPs after start and injects them before traffic begins | Integration |
| AC-CT-16 | FIX client sessions use dynamic mapped ports; no FIX session configuration in the test codebase contains a hard-coded host port number | Code review |
| AC-CT-17 | The Phase 2 shared persistence volume contains the command log, snapshot directory, and watermark file; the promoted standby reads the watermark file from the shared volume and begins recovery from the correct position (Rule P-03 / HA-05) | E2E container |
| AC-CT-18 | When a container does not reach its readiness gate within `market.container.tests.startup-timeout-seconds`, the test fails with a message identifying the container role and the unsatisfied readiness gate; container logs are captured before teardown | Integration |
| AC-CT-19 | The CI pipeline executes the container test gate on a Linux runner; the test suite documentation states that macOS execution is supported for development but is subject to Aeron UDP reliability constraints | Documentation / CI config |
| AC-CT-20 | Phase 1 tests use `InMemoryLeaseManager` (no etcd container required); Phase 2 tests use a real etcd container; the two phases are clearly separated by test class or Maven module phase | Code review |

---

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `skip.container.tests` | `true`, `false` | `true` | Maven property; when `true`, the `market-container-tests` module is skipped entirely and no containers are started. Set to `false` in the dedicated CI container test gate or for local container test runs. |
| `market.container.tests.startup-timeout-seconds` | positive integer | `120` | Maximum seconds to wait for any individual container to reach its readiness gate after start. Applied independently to each container. Failure emits the container's log and fails the test. |
| `market.container.tests.image-tag` | string | `market-app:test-${project.version}` | Tag applied to the container image built from the fat JAR. Used by the container orchestration framework's image cache to detect whether a rebuild is needed. |
| `market.container.tests.phase2.etcd-image` | string | `quay.io/coreos/etcd:v3.5` | Container image used for the etcd service in Phase 2 tests. Must be a stock etcd image; no custom image is permitted. |
| `market.container.tests.phase2.volume-prefix` | string | `market-ct-` | Prefix for named persistence volumes created by Phase 2 test class executions. A unique suffix (e.g., test class name + random UUID) is appended to ensure isolation. |
| `market.lease.etcd.ttl-seconds` | positive integer | `10` | etcd lease TTL used in Phase 2 containers; governs the crash-and-promote detection window. Must match the value documented in Feature 012 production configuration. |
| `market.lease.etcd.heartbeat-interval-seconds` | positive integer | `3` | Primary heartbeat renewal interval in Phase 2 containers. Must be ≤ `ttl-seconds / 2`. Must match Feature 012 production configuration. |
| `market.persistence.snapshot-interval-seconds` | positive integer | `300` | Snapshot interval configured in the matching-primary container for Phase 2 tests. May be reduced (e.g., `30`) in Phase 2 crash-and-promote tests to ensure a snapshot exists before the primary is killed. |
| `market.market-data.incremental.enabled` | `true`, `false` | `false` | When `true`, enables the incremental market data feed (Feature 026) in Phase 1 incremental tests. The `CT-12` scenario requires this to be set to `true` in the relay container. |

---

## Edge Cases

- **Container start race — relay connects before matching-primary FIX acceptor is open:** The relay container must retry its connection to the matching-primary Aeron channel with bounded exponential backoff. The relay's readiness gate (CT-07) blocks test FIX client connections until the relay confirms receipt of `DUMP_END`. The test harness must not attempt FIX logon to the relay until this gate is satisfied.

- **Aeron media driver not ready at container startup:** If the embedded Aeron media driver has not initialised its IPC directory before the application attempts to open a channel, the application will fail to start. Each container must include a startup health check that confirms the media driver is running before the application process proceeds to open transport channels. The test harness treats a failed health check as a readiness gate failure (CT-19) and captures logs.

- **FIX logon race after container restart (Phase 2):** After crash-and-promote, the promoted standby must complete its own session-layer recovery (OrderContextStore rebuild and event log catch-up per Feature 014 Rule SL-01..SL-04) before opening its FIX acceptor to new Logon requests. FIX test clients must retry the Logon with a configurable reconnect interval and must not treat a refused TCP connection or a FIX Logout-on-logon as a permanent failure during the promotion window. The harness must implement a retry loop bounded by `market.container.tests.startup-timeout-seconds`.

- **Standby container not yet tailing at time of primary crash (Phase 2):** If the standby container has not yet tailed past the sequence position of the resting orders submitted before the crash, those orders may not be in the standby's in-memory book at promotion time. Phase 2 tests must insert a synchronisation step after submitting pre-crash orders — waiting for the standby's lag metric to drop to zero (or below a configured threshold) before triggering the crash. This prevents false test failures caused by standby lag rather than a correctness defect.

- **Named volume not visible across container restarts (Phase 2):** The shared persistence volume must be created before the matching-primary container starts and must remain mounted on both the primary and standby containers for the full test class lifecycle. The test harness must verify that the volume is mounted and writable inside each container before proceeding to order submission. If volume mount verification fails, the test fails at the setup stage with a descriptive error.

- **Port mapping collision in parallel CI:** Two concurrent test class executions on the same CI runner must not conflict on mapped host ports. The test harness must rely exclusively on the container orchestration framework's random port assignment (CT-06) and must never request a specific host port. Parallel safety is an explicit design requirement.

- **Aeron UDP unreliable on macOS (documented constraint):** On macOS Docker, UDP packets between containers may be dropped or delayed by the network virtualisation layer. If a Phase 1 or Phase 2 test fails intermittently on macOS due to missing Aeron frames, the failure is consistent with the known macOS Docker UDP constraint (CT-20). The correct remediation is to run the test on a Linux host, not to switch to a different transport or add artificial delays. Tests must not include `Thread.sleep()` or timing-based workarounds for this constraint; instead they must use readiness gates and event-driven synchronisation.

- **Image build failure at test-class load time:** If the fat JAR is absent or the container image build fails during test-class load, the entire test class must fail with a descriptive build error that includes the image build log output. No test method within the class may proceed. The error message must clearly state that `mvn package -pl market-app` must be run before executing the container test suite.

- **etcd container unavailable at Phase 2 startup:** If the etcd container fails to reach a healthy state within the startup timeout, the Phase 2 test class fails immediately at the setup stage. The matching-primary and matching-standby containers must not be started until the etcd health check passes, because they attempt to connect to etcd at startup and will fail their own readiness gates if etcd is absent.

- **Watermark file absent after crash (Phase 2):** If the matching-primary container is killed before it writes its first watermark flush, the watermark file on the shared volume may be absent or reflect position 0. The promoted standby must handle this by beginning recovery from position 0 (consistent with Feature 009 Rule P-06 — if no snapshot exists, replay begins from the start of the log). The Phase 2 crash-and-promote test must account for this edge case and verify that recovery still produces the correct book state.

---

## Out of Scope (v1)

- **Phase 3 — full scenario mirroring of in-process HA test suite in containers:** Planned handoff, sequencer failover, session-layer crash-and-recover, and GTD expiry during recovery are not tested in containers in v1. These scenarios are covered by the in-process `market-system-tests` harness and are deferred to a future Phase 3 container test expansion.

- **Aeron IPC transport between containers:** Containers do not share a host IPC namespace; Aeron shared-memory IPC cannot cross container boundaries. Only Aeron UDP unicast is used for inter-container transport.

- **Aeron multicast for market data:** Multicast address routing across Docker bridge networks is platform-dependent and unreliable on macOS. All market data transport in this feature uses Aeron UDP unicast.

- **Container image registry:** No image is pushed to or pulled from a remote registry. The image is always built locally from the fat JAR.

- **Kubernetes deployment validation:** Container tests run under the container orchestration framework in standalone mode. No Kubernetes manifests, Helm charts, or orchestrator-specific health probes are tested.

- **Session-layer HA in containers:** A standby session-layer container is not deployed in Phase 1 or Phase 2. Session-layer crash recovery in a container context is deferred to Phase 3.

- **RFQ engine container:** The RFQ engine is not deployed as a separate container in Phase 1 or Phase 2. RFQ scenarios in a container context are deferred to Phase 3.

- **Performance measurement:** Container tests do not assert latency or throughput SLAs. NFR N-01 (≤1 ms round-trip) does not apply to container tests; Docker networking and media driver overhead make sub-millisecond measurement meaningless in this context. Throughput and latency targets are validated by dedicated benchmark harnesses outside this feature.

---

## Risks

| ID | Risk | Likelihood | Impact | Mitigation |
|----|------|-----------|--------|------------|
| R-CT-01 | Aeron UDP packet loss across Docker bridge network on macOS causes intermittent Phase 1/2 test failures | High (macOS-specific) | Medium | Execute CI gate on a Linux runner; document macOS constraint (Rule CT-20); developer runs on macOS are advisory only |
| R-CT-02 | Container image build time (fat JAR → Docker image) adds significant latency to test-class load time | Medium | Low | Container orchestration framework image cache eliminates rebuild on repeat runs; first build is a one-time cost per developer machine / CI runner |
| R-CT-03 | Shared volume locking conflicts between matching-primary and matching-standby containers in Phase 2 (e.g., Chronicle Queue file locking) | Low | High | Chronicle Queue supports concurrent tailers on the same files; only one writer (primary) per file; volume is created fresh for each test class execution; no cross-test contamination |
| R-CT-04 | etcd container startup latency causes Phase 2 startup timeout failures on slow CI runners | Low | Medium | Default startup timeout of 120 seconds is generous for etcd; configurable via `market.container.tests.startup-timeout-seconds` |
| R-CT-05 | Standby container lag at the moment of crash causes false Phase 2 test failures | Medium | Medium | Rule CT-13 requires waiting for standby lag ≤ threshold before triggering crash; the test harness must poll the standby lag metric before proceeding |

---

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [009 — Persistence](../009-persistence/requirements.md) | Phase 2 tests exercise crash recovery (Rules P-01..P-06) and the promotion-time watermark write (Rule P-03); shared persistence volumes must be configured per Rule P-03 and HA-05 |
| [012 — Matching HA](../012-matching-ha/requirements.md) | Phase 2 tests exercise the crash-and-promote failover path (Rules 1 and 3); lease TTL configuration must match Feature 012 values; the promotion sequence (Rules 1 HA-01..HA-05) is exercised end-to-end in containers |
| [013 — Market Data HA](../013-marketdata-ha/requirements.md) | Phase 1 tests exercise the relay path (Rules MDA-02..MDA-05); the relay container exercises the Topology C Aeron subscriber model |
| [014 — Session HA](../014-session-ha/requirements.md) | Phase 2 crash-and-promote exercises session-layer FIX reconnect and sequence-number resynchronisation (Rules SL-01..SL-05, SL-12..SL-15); the FIX test client's reconnect behaviour must match the standard FIX resync protocol |
| [026 — Incremental Market Data](../026-incremental-market-data/requirements.md) | Rule CT-12 exercises the incremental market data relay path (Rules IMD-02..IMD-04, IMD-12) end-to-end across containers when `market.market-data.incremental.enabled=true`; this dependency is optional — Phase 1 can run without it |
