# Feature Implementation Design: 036 — Production Orchestration

> Source: [docs/system-design/features/036-production-orchestration/](../../system-design/features/036-production-orchestration/_index.md)
> ADRs: [026-production-orchestration](../../system-design/system/decisions/026-production-orchestration.md), [027-multi-machine-deployment-topology](../../system-design/system/decisions/027-multi-machine-deployment-topology.md), [028-instrument-migration](../../system-design/system/decisions/028-instrument-migration.md)
> Spike report: [docs/spikes/T-0081-custom-orchestrator-spike.md](../../spikes/T-0081-custom-orchestrator-spike.md)
> Status: Design complete; phased implementation plan below.

---

## Summary

Build the venue's production orchestrator as a single Maven module, `market-orchestrator`, already scaffolded by the T-0081 spike. This tech design fleshes out the agent, coordinator, migrator, and CLI components on top of the protocol primitive (`SeqNumFencedHandoff` + `HandoffStore` + `WorkerReportStore`) that the spike already validated.

Single-layer custom orchestrator per ADR-026: process supervision + service discovery + multi-machine deploy + venue state machine + audit in one Java artifact. Bare JVMs (no containers per ADR-026). Etcd for both lease and coordinator state (no Consul). Spring Boot for DI / config / Actuator across all orchestrator processes; `picocli` for the CLI. OSI-OSS dependencies only (no BSL components).

The build estimate from the T-0081 spike is **~8–12 weeks AI-agent-driven** for production-ready coordinator + agent + migrator + venue-integration + operational maturity. This tech design organises the work into seven implementation phases, each independently testable.

---

## Affected Modules

| Module | Change type | Reason |
|---|---|---|
| `market-orchestrator` | Major extension | New packages for agent, coordinator, migrator, CLI; reuses existing handoff-protocol and etcd-store packages from the T-0081 spike. |
| `market-session` | New mode + controller | `market.session.mode = ACTIVE | COLD_SPARE`; `SessionColdSpareController` watches etcd for active-binding key and binds the QFJ acceptor on signal. Required for Topology D / E. |
| `market-matching` | Per-instrument snapshot + per-instrument event subscription | `BookSnapshotProvider` interface (in `market-api`) + matching-side implementation; new `InstrumentEventSubscription` channel for migration's catch-up phase. Required for ADR-028 migration. |
| `market-admin` | New `AUDIT_EVENT` admin command type | Orchestrator dual-writes audit records via `AdminCommandRouter`'s existing path. New `SimpleAdminCommand` `commandType` value. |
| `market-api` | New interfaces | `BookSnapshotProvider`, `InstrumentEventStream` (per-instrument event subscription), `OrchestratorAuditRecord` (audit envelope). All annotation-free. |
| `market-app` | Optional `@ConditionalOnProperty` wiring | Allow the venue app to register itself with a co-located orchestrator-agent rather than running standalone. Topology B/C/D/E only; Topology A doesn't run the orchestrator. |
| `market-system-tests` | New tests | Per-topology system tests (`TopologyBSystemTest`, etc.) using the existing process-spawning patterns plus the new orchestrator-CLI. |

No changes to `market-sequencer`, `market-transport`, `market-audit`, `market-rfq`, `market-marketdata`, `market-eod` for the orchestrator MVP. Those modules expose `/actuator/health` (already do) and accept SIGTERM (already do); that's sufficient for orchestrator integration.

---

## Module Layout — `market-orchestrator`

### Package structure

```
com.soliscode.market.orchestrator
├── handoff/                         (EXISTING from T-0081 spike — no changes)
│   ├── HandoffRecord
│   ├── HandoffState
│   ├── HandoffStore                 (interface)
│   ├── WorkerReport
│   ├── WorkerReportStore            (interface)
│   └── SeqNumFencedHandoff
├── etcd/                            (EXISTING — extends with new stores)
│   ├── EtcdHandoffStore
│   ├── EtcdWorkerReportStore
│   ├── EtcdManifestStore            (NEW)
│   ├── EtcdDeployStateStore         (NEW)
│   ├── EtcdMigrationStore           (NEW)
│   ├── EtcdHostStateStore           (NEW)
│   ├── EtcdCoordinatorLease         (NEW)
│   └── EtcdAuditMirror              (NEW)
├── agent/                           (NEW)
│   ├── OrchestratorAgentApplication (Spring Boot main)
│   ├── ProcessSupervisor
│   ├── SupervisedProcess
│   ├── HealthProbe
│   ├── AgentReporter
│   ├── AgentRestApi
│   ├── CircuitBreaker
│   └── ParentWatchdogIntegration
├── coordinator/                     (NEW)
│   ├── OrchestratorCoordinatorApplication (Spring Boot main)
│   ├── CoordinatorLeaseManager
│   ├── DeployDriver
│   ├── DeployStateMachine
│   ├── FailoverPolicy
│   ├── AuditWriter
│   ├── ManifestValidator
│   └── CoordinatorRestApi
├── agentclient/                     (AgentClient, the coordinator's client of the per-host agents;
│   └── AgentClient                   its own package so deploy/ and marketdata/ use it without a cycle)
├── migration/                       (NEW — implements ADR-028)
│   ├── InstrumentMigrator
│   ├── MigrationPhase
│   ├── MigrationRecord
│   ├── MigrationHandle
│   ├── SnapshotShipper
│   ├── CatchUpMonitor
│   └── PolicyContact
│       ├── FailoverPolicyClient
│       ├── LoadBalancerPolicyClient
│       └── EnginePoolPolicyClient    (consumed by T-0017)
├── cli/                             (NEW)
│   ├── OrchestratorCliMain (main)
│   ├── OrchestratorCli (picocli command)
│   ├── ApplyCommand
│   ├── StatusCommand
│   ├── DeployCommand
│   ├── FailoverCommand
│   ├── MigrateCommand
│   ├── DrainCommand
│   └── RestartCommand
├── manifest/                        (NEW)
│   ├── DeploymentManifest
│   ├── HostSpec
│   ├── RoleSpec
│   ├── ManifestSchema
│   └── TopologyKind                 (enum A/B/C/D/E)
├── audit/                           (NEW)
│   ├── OrchestratorAuditRecord
│   ├── AuditEventType
│   ├── AuditOperator
│   └── PreconditionSnapshot
└── metrics/                         (NEW)
    └── OrchestratorMicrometerBinder
```

The `handoff/` and `etcd/` packages already exist from T-0081; new packages are added without disturbing them.

### Boot artefacts

Two separate Spring Boot mains, one CLI main:

| Artefact | `main()` | Spring profile | Notes |
|---|---|---|---|
| `OrchestratorAgentApplication` | `agent.OrchestratorAgentApplication.main` | `orchestrator-agent` | Runs on every host (one per host) |
| `OrchestratorCoordinatorApplication` | `coordinator.OrchestratorCoordinatorApplication.main` | `orchestrator-coordinator` | Runs on hosts hosting the coordinator role (1 in B, 1 in C, 2 in D, 2+ per region in E) |
| `OrchestratorCli` | `cli.OrchestratorCliMain.main` | n/a (no Spring) | Plain executable JAR using picocli; HTTP client to coordinator REST. Output through picocli's writers (`CommandLine.getOut()`, `getErr()`), not `System.out` (T-0371) |

Single `pom.xml` builds all three with separate `spring-boot-maven-plugin` executions producing three executable JARs.

---

## Java Types — Highlights

### Agent

```java
package com.soliscode.market.orchestrator.agent;

/// Per-host orchestrator agent. Supervises local JVMs via ProcessBuilder.
@SpringBootApplication
@ConfigurationPropertiesScan
public class OrchestratorAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(OrchestratorAgentApplication.class, args);
    }
}

@Component
public final class ProcessSupervisor {
    private final ConcurrentHashMap<String, SupervisedProcess> processes;
    private final CircuitBreaker circuitBreaker;
    private final AuditWriter audit;

    public void startProcess(String role, RoleSpec spec) { /* ProcessBuilder.start() */ }
    public void stopProcess(String role, Duration gracefulTimeout) { /* SIGTERM + escalate */ }
    public void onProcessExit(String role, int exitCode) { /* restart policy + circuit breaker */ }
    public boolean reattachExisting(String role, long pid) { /* AGT-7 idempotent recovery */ }
}

@Component
public final class HealthProbe {
    private final ScheduledExecutorService scheduler;
    private final WebClient actuatorClient;

    @Scheduled(fixedRateString = "${market.orchestrator.health-poll-interval-seconds:2}000")
    public void pollAll() { /* hits /actuator/health for each supervised role */ }
}

@RestController
@RequestMapping("/agent/v1")
public final class AgentRestApi {
    @PostMapping("/processes/{role}/start") public ResponseEntity<?> start(...) { }
    @PostMapping("/processes/{role}/stop") public ResponseEntity<?> stop(...) { }
    @GetMapping("/processes/{role}/status") public ProcessStatus status(...) { }
    @GetMapping("/health") public AgentHealth health() { }
}
```

### Coordinator

```java
package com.soliscode.market.orchestrator.coordinator;

@SpringBootApplication
@ConfigurationPropertiesScan
public class OrchestratorCoordinatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(OrchestratorCoordinatorApplication.class, args);
    }
}

@Component
public final class CoordinatorLeaseManager {
    private final Client etcdClient;
    private volatile boolean active = false;

    @PostConstruct
    public void start() { /* lease acquire loop */ }

    public boolean isActive() { return active; }
}

@Component
@ConditionalOnProperty(name = "market.orchestrator.coordinator.active-only", havingValue = "true",
                        matchIfMissing = false)
public final class DeployDriver {
    private final EtcdDeployStateStore stateStore;
    private final AgentClient agentClient;
    private final CoordinatorLeaseManager leaseManager;
    private final AuditWriter audit;

    public DeployHandle startDeploy(DeploymentManifest manifest, AuditOperator operator) { }
    public void advance(String deployId) { }
    public void abort(String deployId) { }
}

@Component
public final class FailoverPolicy {
    private final EtcdHandoffStore handoffStore;
    private final SeqNumFencedHandoff handoffProtocol;
    private final WatchClient etcdWatch;
    private final AuditWriter audit;

    @PostConstruct
    public void watchLeases() { /* etcd watch on lease keys */ }
    private void onLeaseLost(ShardId shard) { /* invoke handoff */ }
}

@RestController
@RequestMapping("/coordinator/v1")
public final class CoordinatorRestApi {
    @PostMapping("/manifests/apply") public DeployHandle apply(@RequestBody DeploymentManifest m) { }
    @GetMapping("/status") public CoordinatorStatus status() { }
    @PostMapping("/deploys/{id}/advance") public void advance(@PathVariable String id) { }
    @PostMapping("/failover/{shardId}") public FailoverHandle failover(@PathVariable int shardId) { }
    @PostMapping("/migrations") public MigrationHandle migrate(@RequestBody MigrationRequest req) { }
    @PostMapping("/drains/{hostId}") public DrainHandle drain(@PathVariable String hostId) { }
}
```

### Instrument migrator (ADR-028)

```java
package com.soliscode.market.orchestrator.migration;

@Component
public final class InstrumentMigrator {
    private final EtcdMigrationStore migrationStore;
    private final EtcdWorkerReportStore reportStore;
    private final SeqNumFencedHandoff cutOver;
    private final BookSnapshotProvider snapshotProvider;
    private final InstrumentEventStream eventStream;
    private final AuditWriter audit;

    public MigrationHandle migrate(int instrumentId,
                                     ShardId source, ShardId target,
                                     MigrationReason reason,
                                     AuditOperator operator) {
        // 1. Validate: instrument tradable, no in-flight migration for X, target healthy.
        // 2. Write SUBSCRIBE phase to etcd; target subscribes to X's event stream.
        // 3. Write INITIAL_SNAPSHOT; source produces snapshot at S_0; ship to target.
        // 4. Write CATCH_UP; target replays from S_0.
        // 5. Write SYNC; orchestrator polls until gap < threshold.
        // 6. Invoke cutOver (T-0081 protocol parameterised for instrument).
        // 7. Write DONE; emit audit.
    }

    public Optional<MigrationHandle> currentMigration(int instrumentId) { }
    public boolean cancel(MigrationHandle handle) { }
}

public enum MigrationReason {
    FAILOVER, LOAD_BALANCING, ACTIVATION, EVICTION, OPERATOR
}
```

### Manifest validator

```java
package com.soliscode.market.orchestrator.manifest;

public record DeploymentManifest(
    int version,
    TopologyKind topology,
    String region,
    ArtifactSpec artifact,
    List<HostSpec> hosts,
    SecretsSpec secrets,
    ObservabilitySpec observability
) { }

public enum TopologyKind { A, B, C, D, E }

@Component
public final class ManifestValidator {
    public ValidationResult validate(DeploymentManifest manifest) {
        // Rule TOP-1 enforcement:
        // - Topology A: hosts.size() == 1, no orchestrator roles.
        // - Topology B: hosts.size() == 1, full canonical role set.
        // - Topology C: hosts.size() == 2, no cold-spare-session, no hot-standby-coordinator.
        // - Topology D: hosts.size() == 3, requires cold-spare-session AND
        //   hot-standby-coordinator AND 3-node etcd quorum.
        // - Topology E: hosts.size() >= 6, region symmetry required, global coordinator pair declared.
    }
}
```

**The gateways' read-back (T-0513, ADR 056, section 4).** With the matching cluster:

- `ManifestValidator` refuses a manifest that has a session process (`session-active` or `session-cold-spare`) and no `aggregation-replica` role: a session process reads its state back from an aggregation replica at every start.
- `DeployDriver` orders a deploy's steps: the matching members first, then the aggregation replicas, then every other process. A replica declares no readiness, so the order is of the starts only; a session process waits by itself for a ready replica.
- `ManifestHostResolver` gives both session roles `--market.session.read-back.replicas=` with every replica's endpoint for gateways, in the manifest's order. The `--market.session.replication.*` arguments of T-0269 and the ports `aeronBasePort + 3000` to `+ 3003` are gone.
- The takeover as one request (ADR 056, section 6) was dropped (#547). **Several gateways (T-0522, ADR 057):** `HostSpec` has `gateway` and `orderEntryPort`; `DeploymentManifest.gateways()`; `ManifestValidator` wants one `session-active` (and in D one `session-cold-spare`) for each gateway 1 to N, refuses RFQ with several, and a gateway on a host without a session role; `ManifestHostResolver` gives a session process its gateway as `producer-id` (admin 4095), every venue process `--market.session.gateways`, and on a cluster with etcd starts the `session-active` as a spare with `--market.session.cold-spare.gateway` and `creates-binding=true`, and gives no gateway the migration settings when there are several. `EtcdSessionBindingStore` keys a binding by region and gateway; `SessionFailoverPolicy.replaceIfStale` runs at each manifest apply; `startMigration` is refused (409) with several gateways. `ProcessSupervisor` keeps the `Process`, reads its exit status, and restarts status 71 without recording a crash.

Tests: `ManifestValidatorTest`, `ManifestHostResolverAggregationTest`, `DeployDriverTest`.

### CLI

```java
package com.soliscode.market.orchestrator.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;

@Command(name = "orchestrator", subcommands = {
    ApplyCommand.class,
    StatusCommand.class,
    DeployCommand.class,
    FailoverCommand.class,
    MigrateCommand.class,
    DrainCommand.class,
    RestartCommand.class
})
public final class OrchestratorCli implements Runnable {
    @Override public void run() { /* prints help */ }
}

// T-0371: main() lives in OrchestratorCliMain (Checkstyle's UncommentedMain allows it only in *Main)
public final class OrchestratorCliMain {
    public static void main(String[] args) {
        System.exit(new CommandLine(new OrchestratorCli()).execute(args));
    }
}

@Command(name = "apply", description = "Submit a deployment manifest")
class ApplyCommand implements Callable<Integer> {
    @CommandLine.Parameters String manifestPath;
    @Override public Integer call() {
        // HTTP POST to coordinator's /coordinator/v1/manifests/apply
    }
}
```

---

## Configuration schema (`application-orchestrator.yml`)

Reused across agent + coordinator with profile-specific overrides.

```yaml
market:
  orchestrator:
    # Coordinator
    coordinator:
      lease:
        ttl-seconds: 10
        renew-interval-seconds: 3
      verify-timeout-seconds: 60
      warm-stability-seconds: 30
      replication-lag-tolerance-events: 100

    # Agent
    agent:
      report-interval-seconds: 2
      respawn-timeout-seconds: 5
      health-poll-interval-seconds: 2
      health-failure-threshold: 3
      circuit-breaker:
        consecutive-failures: 3
        window-seconds: 300
      graceful-shutdown-timeout-seconds: 30

    # Etcd
    etcd:
      endpoints:
        - http://host-1:2379
        - http://host-2:2379
        - http://host-3:2379
      operation-timeout-seconds: 5

    # Audit
    audit:
      retention-days: 365
      local-queue-path: /var/lib/market/orchestrator/audit
      etcd-mirror-retention-hours: 24

    # Observability
    observability:
      prometheus:
        scrape-interval-seconds: 15
      log-format: json
      log-path: /var/log/market/

  session:
    mode: ACTIVE        # or COLD_SPARE for Topology D/E spare session processes
```

Property class:

```java
@ConfigurationProperties(prefix = "market.orchestrator")
@ConstructorBinding
public record OrchestratorProperties(
    CoordinatorProperties coordinator,
    AgentProperties agent,
    EtcdProperties etcd,
    AuditProperties audit,
    ObservabilityProperties observability
) { }
```

Per the memory note about Spring Boot nested-record binding, each nested record must be `@ConstructorBinding`-annotated explicitly; do not rely on the convenience constructor pattern.

---

## Module dependencies

`market-orchestrator/pom.xml` currently (from T-0081 spike) declares:

- `market-api`
- `market-admin`
- `io.etcd:jetcd-core`
- `spring-boot-starter`, `spring-boot-starter-web`, `spring-boot-starter-actuator`
- `micrometer-core`
- `slf4j-api`

Additions for this feature:

- `info.picocli:picocli` (CLI argument parsing — Apache 2.0, OSI-OSS).
- `spring-boot-starter-webflux` (`WebClient` for agent's actuator polling; non-blocking).
- `net.openhft:chronicle-queue` (audit log local store — already transitively available).
- `org.springframework.boot:spring-boot-starter-validation` (manifest schema validation via Jakarta Validation).

No BSL dependencies introduced.

---

## Test approach

### Unit tests (`src/test/java`)

Per-class tests for state machines, manifest validators, circuit-breaker logic. Use the existing in-memory `HandoffStore` / `WorkerReportStore` substitutes from T-0081 plus new `InMemoryDeployStateStore`, etc., for components that need an etcd-like backend in tests.

### Integration tests (`src/test/java/.../*IT.java`)

Bring up a real etcd via the T-0082 bare-process harness (when it lands) and validate:

- `EtcdManifestStoreIT` — manifest persistence, CAS on updates.
- `EtcdDeployStateStoreIT` — deploy state survives coordinator restart.
- `CoordinatorLeaseManagerIT` — two coordinator instances; lease handoff correctness.
- `InstrumentMigratorIT` — full five-phase migration with stand-in workers (extends the T-0081 spike pattern).

### System tests (in `market-system-tests`)

Multi-process tests using the orchestrator itself:

- `TopologyBSystemTest` — spawn the full Topology B process set; run the orchestrator end-to-end.
- `TopologyCSystemTest` — two-host topology (simulated on a single host with distinct port ranges per "host").
- `TopologyDSystemTest` — three-host topology, exercise the cold-spare session bind path.
- `GatewayReadBackSystemTest` (T-0513, `ForkGroup4Suite`) — Topology D with two aggregation replicas, over the FIX wire: a gateway that is killed and started again, and a takeover by the spare after host-1 is lost, each read their state back; the reset at Logon and the reports sent again. It replaces `SessionFailoverSystemTest` and `ResumingOrderFlow`, which went with session replication, as did the nightly chaos test `theSessionsHostIsLostTheSpareResumesItsSessions`.
- The system-test deployments on the matching cluster have aggregation replicas, which the manifest check now requires: `topology-c.yaml`, `topology-c-two-shards.yaml` and `topology-c-market-data-layer.yaml` one (on host-3), `topology-d.yaml` two (on host-2 and host-3).
- `RollingDeploySystemTest` — start a rolling deploy of matching; assert zero rejected orders.
- `FailoverRtoSystemTest` — measure failover RTO; tied to T-0076.
- `MigrationDuringTradingSystemTest` — migrate an instrument while a driver submits at 200/s.
- `ChaosScenariosNightlyTest` — the chaos suite from requirements.md §"Multi-host failure scenarios"; nightly schedule.

---

## Implementation phases

Estimated effort assumes AI-agent-driven work calibrated against T-0081's spike (~95 min for the protocol primitive). Each phase is independently testable and lands in its own PR.

### Phase 1 — Coordinator core + etcd stores (~1 week)

Land:
- `CoordinatorLeaseManager`
- `EtcdManifestStore`, `EtcdDeployStateStore`, `EtcdMigrationStore`, `EtcdHostStateStore`, `EtcdCoordinatorLease`, `EtcdAuditMirror`
- Manifest validator + topology schemas
- ITs against the T-0082 etcd harness (which must land first)

### Phase 2 — Per-host agent (~1.5 weeks)

Land:
- `OrchestratorAgentApplication` with `ProcessSupervisor`, `HealthProbe`, `AgentReporter`, `AgentRestApi`, `CircuitBreaker`
- ITs spawning real child processes (simple sleeping JVMs) to exercise the supervisor

### Phase 3 — Deploy driver + state machine (~1.5 weeks)

Land:
- `DeployDriver` + `DeployStateMachine`
- Coordinator REST API for deploy commands
- ITs for per-process state-machine transitions
- System test `RollingDeploySystemTest`

### Phase 4 — Failover policy integration (~1 week)

Land:
- `FailoverPolicy` wiring to existing `EtcdLeaseManager` (Feature 012)
- Integration with the T-0081 `SeqNumFencedHandoff` (already in place)
- ITs simulating lease loss
- System test `FailoverRtoSystemTest`

### Phase 5 — Instrument migration (~2 weeks)

Land:
- `BookSnapshotProvider` interface + `market-matching` implementation
- `InstrumentEventStream` per-instrument subscription channel
- `InstrumentMigrator` five-phase protocol
- ITs for each phase
- System test `MigrationDuringTradingSystemTest`

### Phase 6 — CLI + observability (~1 week)

Land:
- `OrchestratorCli` with picocli
- Prometheus metrics binder
- Logback JSON config + Loki forwarding artefacts
- Grafana dashboard JSON for B / C / D / E
- ITs for CLI → REST → coordinator round-trip

### Phase 7 — Topology D + cold-spare session (~1 week)

Land:
- `market.session.mode = COLD_SPARE` mode in `market-session`
- `SessionColdSpareController` watching etcd
- Hot-standby coordinator (already enabled by Phase 1's `CoordinatorLeaseManager`; specific Topology-D wiring)
- System test `TopologyDSystemTest`

### Phase 8 — Hardening (~2–4 weeks)

The "12 deferred edge cases" from the T-0081 spike report:

- Coordinator crash mid-handoff resume tests
- Primary crash during DRAINING (lease-expiry fallback path)
- Standby crash during AWAITING_REPLAY (retry-with-different-standby path)
- Slow standby beyond `phaseTimeout`
- Network-partition simulations
- Audit-log replication semantics
- Risk-aware fail-closed integration with `RiskService`
- Operational runbooks and on-call training material

Phase 8 runs in parallel with operational rollout to early-test deployments.

**Total**: Phases 1–7 = ~8 weeks. Phase 8 = ~2–4 weeks. Matches the T-0081 spike report's 8–12 week estimate.

---

## Open implementation questions

1. **Coordinator-agent transport — REST vs gRPC.** Defaulted to REST in the design; revisit if integration tests reveal REST overhead.
2. **Manifest schema validator — hand-rolled vs JSON Schema library.** Recommend `everit-org/json-schema` (Apache 2.0) for free OpenAPI generation; hand-rolled if integration is awkward.
3. **WebClient vs RestTemplate for agent's actuator polling.** Recommend WebClient (non-blocking, modern); RestTemplate is fine for the CLI's coordinator client.
4. **Pre-flight version compatibility check.** Before deploying a new artifact, the coordinator should verify the new version is compatible with the current data formats (Chronicle Queue schemas, SBE schemas). Out of scope for v1 unless a quick check is cheap; deferred.
5. **Audit log encryption at rest.** For regulatory compliance some venues require audit log encryption. File-system level encryption (LUKS / FileVault) covers it; application-level encryption is out of scope for v1.

---

## Related

- [`../../system-design/features/036-production-orchestration/requirements.md`](../../system-design/features/036-production-orchestration/requirements.md) — operational rules.
- [`../../system-design/features/036-production-orchestration/design.md`](../../system-design/features/036-production-orchestration/design.md) — components and state machines.
- ADR 026 / 027 / 028 — architectural commitments.
- [`docs/spikes/T-0081-custom-orchestrator-spike.md`](../../spikes/T-0081-custom-orchestrator-spike.md) — protocol primitive evidence.
- Feature 012 / 013 / 014 / 015 — integration points.
- T-0082 — bare-process etcd test harness (prerequisite for IT validation).
