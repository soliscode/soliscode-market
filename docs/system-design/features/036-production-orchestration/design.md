# Feature 036 — Production Orchestration: Design

> Architectural commitments come from [`ADR 026`](../../system/decisions/026-production-orchestration.md), [`ADR 027`](../../system/decisions/027-multi-machine-deployment-topology.md), [`ADR 028`](../../system/decisions/028-instrument-migration.md).
> Operational rules and acceptance criteria are in [requirements.md](requirements.md).
> Java implementation detail is in [`../../../tech-design/features/036-production-orchestration.md`](../../../tech-design/features/036-production-orchestration.md).

---

## 1. Components

The orchestrator is a single Maven module (`market-orchestrator`, ADR-026's single-layer principle) with five logical components. The T-0081 spike already established the protocol primitive (`SeqNumFencedHandoff` + `HandoffStore` + `WorkerReportStore`); this feature adds the surrounding components.

```
                                      ┌────────────────────────────────────────────────────┐
                                      │ Operator                                           │
                                      │ ┌─────────────────┐                                │
                                      │ │ orchestrator-cli│  (Spring Boot CLI app)         │
                                      │ └────────┬────────┘                                │
                                      └──────────┼─────────────────────────────────────────┘
                                                 │  REST / gRPC
                                                 ▼
┌────────────────────── orchestrator-coordinator (per region) ────────────────────────────┐
│                                                                                          │
│   ┌──────────────┐  ┌──────────────┐  ┌──────────────┐  ┌────────────────────────────┐  │
│   │ DeployDriver │  │ FailoverPolicy │  │ InstrumentMigrator │  │ AuditWriter   │  │
│   │ (CRD-2)      │  │ (CRD-3, T-0081)│  │ (MIG, ADR-028)     │  │ (OBS-3, AUD)  │  │
│   └──────┬───────┘  └────────┬───────┘  └────────┬─────────┘  └────────┬───────────┘  │
│          │                   │                   │                     │              │
│          └───────────────────┴───────────────────┴─────────────────────┘              │
│                                       │                                                  │
│                                       ▼                                                  │
│                          ┌────────────────────────────┐                                  │
│                          │ Etcd primitives:            │                                 │
│                          │ - coordinator lease         │                                 │
│                          │ - manifest                  │                                 │
│                          │ - deploy state              │                                 │
│                          │ - handoff records           │                                 │
│                          │ - worker reports            │                                 │
│                          │ - audit log mirror          │                                 │
│                          └─────────────┬──────────────┘                                  │
└──────────────────────────────────────  │  ─────────────────────────────────────────────  ┘
                                         │
                       ┌─────────────────┼─────────────────┐
                       │                 │                 │
                       ▼                 ▼                 ▼
   ┌─────────────────────────── orchestrator-agent (per host) ──────────────────────────┐
   │                                                                                      │
   │   ┌─────────────────────┐   ┌────────────────────┐   ┌─────────────────────────┐   │
   │   │ ProcessSupervisor   │   │ HealthProbe        │   │ AgentReporter           │   │
   │   │ (AGT-1, AGT-2,      │   │ (AGT-4)            │   │ (AGT-5)                 │   │
   │   │  AGT-3)             │   │                    │   │                         │   │
   │   └─────────┬───────────┘   └──────────┬─────────┘   └──────────┬──────────────┘   │
   │             │                          │                        │                  │
   │             ▼                          ▼                        ▼                  │
   │   Supervised JVMs (session, sequencer, matching, market-data, rfq, audit, admin)   │
   │   via ProcessBuilder / ProcessHandle                                                │
   └──────────────────────────────────────────────────────────────────────────────────────┘
```

### 1.1 `orchestrator-coordinator`

One process per region (Topology B/C/D) or per scope (Topology E adds a global coordinator pair). Authoritative coordinator holds `/market/orchestrator/coordinator-lease`. Hosts the following internal components:

- **`DeployDriver`** — drives the `PLANNED → STOPPED → UPGRADED → STARTED → READY → VERIFIED → ADVANCED` per-process state machine (Rule CRD-2). Reads the manifest from etcd, computes the per-host plan, dispatches per-process actions to the appropriate `orchestrator-agent` via the agent's REST API, observes the resulting state in etcd.
- **`FailoverPolicy`** — listens to `LeaseManager` events from Feature 012 (matching) and Feature 013 (market-data) plus the sequencer lease. On a lease loss for a primary role, kicks off the T-0081 fenced handoff via `SeqNumFencedHandoff` (already in place from the spike).
- **`InstrumentMigrator`** — implements ADR-028's five-phase live migration. Exposes the `migrate(instrumentId, source, target, reason)` API consumed by the failure detector, load balancer, engine pool manager, and operator CLI.
- **`AuditWriter`** — dual-writes audit records to (a) the matching command log via an `AUDIT_EVENT` admin-command type and (b) a local orchestrator Chronicle Queue. Rule OBS-3. **Both writes are queued onto a bounded `AsyncAuditQueue` (drained by a dedicated audit-writer thread) — fire-and-forget from the originating orchestrator action's perspective.** If the queue is full (writer cannot keep up), the originating action receives a synchronous `AUDIT_BACKPRESSURE` failure rather than blocking; that maps to the "audit write failure is venue-degraded" semantic in Rule OBS-3 and surfaces as the `orchestrator.audit.write_failures_total` metric. The async pattern guarantees that orchestrator audit writes never appear on any per-order or per-tick path even indirectly — and that bursts of orchestrator activity (e.g. a multi-instrument failover) cannot saturate the matching command log via audit traffic.
- **`CoordinatorLeaseManager`** — wraps the etcd lease that gates "am I the authoritative coordinator?" Standby coordinators sit in the polling loop; they advance to active only after acquiring the lease via CAS.

### 1.2 `orchestrator-agent`

One process per host (every host in the topology, including Topology D's etcd-only host-3 — the agent there just supervises the local etcd member and orchestrator-coordinator standby). Components:

- **`ProcessSupervisor`** — owns `ProcessBuilder` invocations and the `ProcessHandle` set for all supervised JVMs on this host. Handles start, graceful stop (SIGTERM + escalation to SIGKILL per Rule AGT-3), restart-on-crash with circuit-breaker (Rule AGT-2). Re-attaches to existing PIDs on agent restart (Rule AGT-7).
- **`HealthProbe`** — polls `/actuator/health` on each supervised JVM at `health-poll-interval-seconds` (Rule AGT-4). Detects `OUT_OF_SERVICE` / `DOWN` / connection failure.
- **`AgentReporter`** — publishes the agent's observable state to `/market/orchestrator/hosts/<hostId>` every `agent-report-interval-seconds` (Rule AGT-5).
- **`AgentRestApi`** — small embedded HTTP server (Spring Boot WebFlux) accepting structured commands from the coordinator: `start <role>`, `stop <role>`, `verify-ready <role>`. Authenticated by mutual TLS between coordinator and agent.

### 1.3 `orchestrator-cli`

Plain executable JAR using `picocli`. Communicates with the active coordinator via a REST endpoint. Commands:

| Command | Purpose | Rule reference |
|---|---|---|
| `apply <manifest>` | Submit a new manifest; coordinator validates and starts deploy. | CRD-1, ROLL-1 |
| `status` | Show current topology state, per-host process status, in-flight actions. | OBS-1, OBS-4 |
| `deploy start <artifact>` | Begin a rolling deploy to a new artifact version. | ROLL-1, ROLL-2 |
| `deploy advance` | Manual advance of a paused deploy. | ROLL-2 |
| `deploy abort` | Abort an in-flight deploy; roll back if past `STARTED`. | ROLL-5 |
| `failover <shardId>` | Manually trigger a primary→standby failover for a matching shard. | CRD-3 |
| `migrate <instrumentId> --to <shardId>` | Manually migrate an instrument. | MIG-1, MIG-2 |
| `drain <hostId>` | Mark a host for maintenance; sequence role drains. | ADR-027 §planned drain |
| `failover --region <dr>` | Topology E only — cross-region failover. | TOP-3 |
| `restart --force <hostId> <role>` | Bypass circuit-breaker. | AGT-2 |

REST endpoint mirrors the CLI surface. The orchestrator does not run a UI; Grafana is the operator dashboard (read-only).

### 1.4 Existing components reused

From T-0081 (already implemented in `market-orchestrator`):

- `SeqNumFencedHandoff` — the protocol primitive.
- `HandoffStore` / `EtcdHandoffStore` — etcd-backed coordinator state.
- `WorkerReportStore` / `EtcdWorkerReportStore` — etcd-backed worker reports.
- `HandoffRecord`, `WorkerReport`, `HandoffState` — domain types.

From Feature 012:

- `EtcdLeaseManager` — the lease the coordinator integrates with for matching failover. The orchestrator does not own this lease; it observes it.

---

## 2. Etcd schema

Single shared etcd cluster per region. Topology E runs one etcd cluster per region plus a small "global etcd" cluster for cross-region coordinator state (not for venue traffic).

```
/market/
├── orchestrator/
│   ├── coordinator-lease                    (lease key; value = coordinator identity)
│   ├── manifest                             (current deployment manifest; YAML)
│   ├── topology                             (declared topology: A|B|C|D|E)
│   ├── deploys/
│   │   └── <deployId>/
│   │       ├── plan                         (per-process step list)
│   │       ├── state                        (current step + state)
│   │       └── audit                        (per-step audit fingerprints)
│   ├── handoff/
│   │   └── <shardId>                        (T-0081 record; per-shard)
│   ├── workers/
│   │   └── <workerId>                       (T-0081 worker report; one per supervised role instance)
│   ├── hosts/
│   │   └── <hostId>                         (agent state; per-host)
│   ├── migrations/
│   │   └── <instrumentId>                   (in-flight migration record; ADR-028)
│   ├── audit-mirror/
│   │   └── <timestamp-uuid>                 (rotating mirror; primary store is Chronicle Queue)
│   └── circuit-breakers/
│       └── <hostId>:<role>                  (open circuits per AGT-2)
└── matching/
    └── lease                                (Feature 012; orchestrator reads, doesn't write)
```

All keys have a TTL or are owned by a lease where appropriate. Specifically:

- `coordinator-lease` has TTL = `coordinator.lease.ttl-seconds` (default `10`).
- `hosts/<hostId>` has TTL = `2 × agent-report-interval-seconds` (default `4 s`). Agent missing report → key expires → coordinator detects host loss.
- `deploys/<deployId>/state` is persistent (survives coordinator restart per Rule CRD-4).
- `handoff/<shardId>` is persistent (T-0081 design).
- `migrations/<instrumentId>` is persistent.
- `audit-mirror/<...>` rotates per `audit-retention-days` (Rule AUD-4) via a background sweep; the primary audit store is Chronicle Queue.

### 2.1 Manifest schema

Declarative deployment manifest (YAML in etcd, validated against a JSON schema in the coordinator):

```yaml
version: 1
topology: D
region: us-east-prod
artifact:
  jar: /var/lib/market/artifacts/market-app-1.42.0.jar
  config-overlay: /etc/market/overlays/us-east-prod.yml
hosts:
  - id: host-1
    address: 10.1.0.10
    roles:
      - session-active
      - sequencer-active
      - matching-primary
      - market-data-primary
      - rfq-active
      - admin-active
      - orchestrator-coordinator-active
      - orchestrator-agent
      - etcd
  - id: host-2
    address: 10.1.0.11
    roles:
      - session-cold-spare
      - sequencer-standby
      - matching-standby
      - market-data-standby
      - rfq-standby
      - admin-standby
      - audit
      - orchestrator-coordinator-standby
      - orchestrator-agent
      - etcd
  - id: host-3
    address: 10.1.0.12
    roles:
      - orchestrator-agent
      - etcd
secrets:
  source: file
  path: /etc/market/secrets/
observability:
  prometheus:
    scrape-interval-seconds: 15
  loki:
    endpoint: http://loki.us-east-prod.internal:3100
```

Schema validation per Rule TOP-1 happens before any host is contacted.

### 2.2 Worker-report schema (ADR-028 extension)

T-0081 defined the report for failover; ADR-028 extends it for migration. The same `WorkerReport` record carries:

```java
record WorkerReport(
    String workerId,
    long lastAcceptedSeqNum,           // primary side
    boolean stopped,                    // drained flag
    long replayedSeqNum,                // standby side
    long firstAcceptedAfterPromotion,   // new primary side
    // Extended for ADR-028 migration:
    int migratingInstrumentId,          // 0 when not in migration
    long migrationSnapshotSeqNum,       // S_0 for the migration
    boolean migrationCaughtUp           // target reports it has applied through S_0+gap
)
```

A worker may simultaneously serve normal traffic and participate in one or more migrations; per-instrument fields are namespaced under the migration's etcd key.

---

## 3. State machines

### 3.1 Coordinator lease

```
                  ┌─────────┐    acquire-lease via CAS    ┌─────────┐
                  │         │ ───────────────────────────▶ │         │
                  │ STANDBY │                             │ ACTIVE  │
                  │         │ ◀─────────────────────────── │         │
                  └─────┬───┘    lease lost (any reason)  └─────┬───┘
                        │                                       │
                        │                              renew-fail / step-down
                        │                                       │
                        ▼                                       ▼
                   tick lease watch                       release & STANDBY
```

Standby coordinator continuously watches the lease key; on lease-key vanish (TTL expiry of active coordinator) it attempts CAS-acquisition. The first standby to succeed becomes active; others retain STANDBY. Active coordinator periodically renews the lease (every `lease.ttl-seconds / 3`).

### 3.2 Per-process deploy

```
PLANNED  ─stop→  STOPPED  ─upgrade→  UPGRADED  ─start→  STARTED  ─health-ok→  READY
                                                                                  │
                                                                          role-readiness
                                                                                  │
                                                                                  ▼
                                                                              VERIFIED
                                                                                  │
                                                                          coordinator advances
                                                                                  │
                                                                                  ▼
                                                                              ADVANCED
```

Failure paths:
- `STARTED → STARTUP_FAILED` if `verify-timeout-seconds` elapses without `READY`. Triggers Rule ROLL-5 rollback.
- Any state → `ABORTED` on operator-initiated abort.
- `ROLLED_BACK` after rollback completes.

Per-process state lives at `/market/orchestrator/deploys/<deployId>/state/<processId>`. Coordinator restart re-reads and resumes from the recorded state.

### 3.3 Failover (T-0081, recap)

`STEADY → DRAINING → AWAITING_REPLAY → PROMOTING → COMPLETE → STEADY` (next epoch).

Already documented in T-0081's spike report; reused unchanged.

### 3.4 Migration (ADR-028)

Five phases (per ADR-028):

```
SUBSCRIBE  ─→  INITIAL_SNAPSHOT  ─→  CATCH_UP  ─→  SYNC  ─→  CUT_OVER  ─→  DONE
```

`CUT_OVER` reduces to the failover state machine (3.3) parameterised for the single instrument. Migration record lives at `/market/orchestrator/migrations/<instrumentId>`.

### 3.5 Drain (host or role)

```
SERVING  ─drain-start→  DRAINING  ─all-roles-quiesced→  QUIESCED  ─operator-stops→  STOPPED
```

A host drain decomposes into per-role drains in dependency order: market-data primary first (subscribers reconnect), then matching primary (T-0081 handoff), then sequencer primary (sequencer handoff), then session (clients reconnect via cold-spare or restart), then audit/admin/agent. Each role's drain is observable in etcd.

---

## 4. Integration with prior features

### 4.1 Feature 012 — Matching layer failover

The orchestrator's `FailoverPolicy` is a *consumer* of Feature 012's `EtcdLeaseManager`. The lease is the trigger; the orchestrator is the actor:

```
EtcdLeaseManager (existing)        FailoverPolicy (new)
        │                                │
        │  observes lease key            │
        │  on its own behalf             │
        ▼                                │
   lease lost                            │
        │                                │
   InstrumentProcessor halts             │
   (already implemented)                 │
                                         │
        ┌────────────────────────────────┘
        │
        ▼
   FailoverPolicy detects lease loss via etcd watch on
   /market/matching/lease; invokes SeqNumFencedHandoff
   for the affected shard.
```

The orchestrator does not change Feature 012's lease semantics. It adds the orchestration of the *handoff* — drain, fence, replay, promote — which Feature 012 has historically left as "operator decides what to do next."

### 4.2 Feature 013 — Market-data HA

Same pattern as 4.1 — orchestrator's `FailoverPolicy` observes the market-data lease and drives the market-data primary→standby handoff. Market-data does not need T-0081's fence (book state is not authoritative on market-data; it's a fan-out cache); a simpler lease-based promotion suffices.

### 4.3 Feature 014 — Session-layer recovery

Topology B/C: session-1 crash triggers `ProcessSupervisor` restart. Topology D/E: session-1 crash triggers cold-spare bind on session-2 (new code in this feature — see `SessionColdSpareController` in the tech-design). On a matching cluster a restarted session process and a spare that binds both read their state back from an aggregation replica first (§7.3).

### 4.4 Feature 015 — Config service

The orchestrator's manifest carries the artifact + config-overlay path. The deploy step `STARTED` invokes the existing config service's startup path; runtime config updates (post-deploy) still go through the existing `SystemConfigService` admin command.

---

## 5. Per-topology behaviour

### 5.1 Topology A

The orchestrator is not deployed (per ADR-027). `MarketApplication.main()` runs as before; no coordinator, no agent, no migrator. Acceptance tests for Topology A exercise the existing single-JVM lifecycle, not the orchestrator.

### 5.2 Topology B

Single host. One agent, one coordinator (no hot standby), 13 supervised processes including a single-node etcd. Failover happens on-host (matching primary → matching standby, both on host-1). Cold-spare session is not deployed (Topology B uses restart-in-place per ADR-027 §Topology B).

### 5.3 Topology C

Two hosts. Two agents (one per host), one coordinator (no hot standby — C's known SPOF). Cross-host failover. Etcd needs an off-host arbiter for quorum survival. Cold-spare session is not deployed.

### 5.4 Topology D

Three hosts. Three agents. Two coordinators (active + hot standby). In-region three-node etcd quorum. **Cold-spare session is deployed** on host-2 — the JVM is running, the FIX acceptor is not bound; on host-1 loss the orchestrator binds the acceptor (Feature 014 extension implemented as `SessionColdSpareController`).

### 5.5 Topology E

Two regions, each running Topology D internally. Plus:

- Cross-region replication for sequencer log (existing Chronicle Queue replication, configured to span regions).
- Per-region coordinator pair PLUS a "global coordinator pair" running on a small pair of hosts that watches both regional etcd clusters.
- Operator-only cross-region failover command (Rule TOP-3).

Topology E's design adds new code only for the global coordinator pair; everything else reuses Topology D's components per region.

---

## 6. Observability pipeline

```
each orchestrator process
  │
  ├── /actuator/prometheus  ←──── Prometheus scrape
  │                                  │
  │                                  ▼
  │                              Prometheus (per region)
  │                                  │
  │                                  ▼
  │                              Grafana dashboards (per region)
  │
  ├── /var/log/market/<role>/  ──── Vector / fluent-bit (local)
  │                                  │
  │                                  ▼
  │                              Loki (per region)
  │                                  │
  │                                  ▼
  │                              Grafana panel (per region)
  │
  └── audit records  ─────────── Chronicle Queue (matching + orchestrator-local)
```

**Metrics exposed** (the orchestrator's own metric set, in addition to the existing market-app metrics):

| Metric | Type | Description |
|---|---|---|
| `orchestrator.deploys.in_flight` | gauge | Count of in-flight deploys |
| `orchestrator.deploy.advance.duration_seconds` | histogram | Per-process advance duration |
| `orchestrator.failovers.completed_total` | counter | Failover completions by shard + reason |
| `orchestrator.failover.duration_seconds` | histogram | End-to-end failover duration |
| `orchestrator.migrations.in_flight` | gauge | Count of in-flight migrations |
| `orchestrator.migration.duration_seconds` | histogram | Per-instrument migration duration by phase |
| `orchestrator.coordinator.lease_holder` | gauge (1/0) | Whether this instance holds the coordinator lease |
| `orchestrator.agent.supervised_processes` | gauge | Per-host supervised JVM count |
| `orchestrator.health.failures_total` | counter | Health-probe failures by role |
| `orchestrator.circuit_breakers.open` | gauge | Count of open circuit-breakers |
| `orchestrator.etcd.quorum_size` | gauge | Current etcd quorum size as observed |
| `orchestrator.audit.write_failures_total` | counter | Audit-dual-write failures |

Per-topology Grafana dashboards consume these.

---

## 7. Cold-spare session design (Topology D)

The session cold-spare is a fully-initialized JVM with Spring context bootstrapped but the FIX acceptor unbound. Implemented as:

- New `market.session.mode` configuration: `ACTIVE | COLD_SPARE`. `ACTIVE` is the default and reproduces today's behaviour. `COLD_SPARE` initializes everything except the QFJ `SocketAcceptor.start()`.
- A new `SessionColdSpareController` (in `market-session`) listens for an etcd key `/market/orchestrator/session/<region>/active-binding` and binds the acceptor when its host is named as the new active.
- The active-binding key is owned by the coordinator. On host-1 loss, the coordinator (or its promoted standby) writes the key to name host-2; host-2's `SessionColdSpareController` binds.
- **Several gateways, binding by name (T-0522, [ADR 057](../../system/decisions/057-several-gateways.md)).** On a matching cluster each gateway (a number named on its session hosts, its producer id) has its own binding (gateway 1's is the key above; gateway `g`'s `.../gateway-<g>/active-binding`), and every session process, whatever its role, starts as a spare and binds only if its gateway's binding names it, read from etcd at its start and again before it opens its epochs. The manifest's `session-active` creates the binding only if none exists, and a deploy replaces one that names a host no longer among the gateway's. An old active started again after a takeover therefore waits. A fenced exit (status 71) is restarted without counting towards the agent's circuit breaker.
- The *existing* TCP connections terminate; clients reconnect. **On a matching cluster, since T-0513 ([ADR 056](../../system/decisions/056-gateways-read-state-back.md), 2026-12-03):** FIX session state is *not* transferred, and the open orders are not lost with the old process. Before the spare binds it reads its state back from an aggregation replica (§7.3). Each session then starts again at 1: its first Logon must ask for the reset (`ResetSeqNumFlag=Y`, `MsgSeqNum` 1), and the venue sends again the reports that the session may lack, with their original `ExecID`, those that the process before may have sent marked `PossResend=Y`. (History: T-0269 / [ADR 043](../../system/decisions/043-order-entry-session-replication.md) transferred the session state through an asynchronous session journal that the spare replayed, so that sequence numbers continued. T-0513 removed that mechanism and its `session.replication.*` gauges. Before T-0269, as ADR-024 had it, the spare started fresh and clients logged on with `ResetOnLogon=Y`.)

Estimated implementation: ~3–5 days for `SessionColdSpareController` + the mode flag + tests.

### 7.1 Orchestrator-side signal path (T-0089 / Phase 7)

The coordinator's side of the signal path landed in T-0089:

- `SessionBinding` record — `(region, activeHostId, boundAtEpochMillis, boundByOperator)`. Serialized as JSON in etcd at `/market/orchestrator/session/<region>/active-binding`.
- `SessionBindingStore` interface + `EtcdSessionBindingStore` — CAS-on-modRevision write semantics so two coordinators racing the bind decision cannot both write.
- `SessionFailoverPolicy` — `requestBind(region, hostId, operator)` writes the binding and emits a `PHASE_TRANSITION` audit record with `kind=cold-spare-bind`. `currentBinding(region)` reads for status/diagnostic display. v1 is operator-driven; automated host-loss-triggered bind lands in Phase 8 hardening.
- Coordinator REST: `POST /coordinator/v1/session/bind` (body: `{region, activeHostId, operator}`), `GET /coordinator/v1/session/{region}/binding`.
- CLI: `orchestrator session-bind --region <r> --host <h> --operator <op>` and `orchestrator session-binding <r>`.

### 7.2 Session-side contract (deferred to `market-session` task)

What `market-session` must implement to consume the orchestrator's signal:

1. New config flag `market.session.mode: ACTIVE | COLD_SPARE` (default `ACTIVE`).
2. `SessionColdSpareController` Spring component, conditional on `market.session.mode = COLD_SPARE`. On start, the controller:
   - Does **not** bind the QFJ acceptor.
   - Opens a jetcd watch on `/market/orchestrator/session/<region>/active-binding`.
   - When the watch fires with a `SessionBinding` whose `activeHostId` matches this host, calls `MarketAcceptor.bind()` to start the QFJ acceptor.
   - Idempotent — if the binding flaps, the controller binds only when its host is named and the acceptor is not already bound.
3. Health-probe behaviour in the cold-spare mode: `/actuator/health` returns `UP` from the JVM's perspective; a custom indicator reports `binding-state` so the agent can show whether the acceptor is bound. This lets the agent supervise both modes uniformly.
4. When the cold-spare binds, existing TCP connections to the old active host terminate and clients reconnect. On a matching cluster their sessions start again at 1, at a Logon that asks for the reset, and their reports are sent again (§7.3, ADR 056). (From T-0269 until T-0513 the sessions resumed on the spare without a reset, [ADR 043](../../system/decisions/043-order-entry-session-replication.md); before T-0269 they logged on with `ResetOnLogon=Y`, ADR-024.)

### 7.3 What a spare does when it is named: the read-back (T-0513, ADR 056)

*This section replaces "Session replication (T-0269, ADR 043)". T-0513 removed session replication: the session journal, the spare's replay, the `--market.session.replication.*` arguments and the ports `aeronBasePort + 3000` to `+ 3003`. The design is [ADR 056](../../system/decisions/056-gateways-read-state-back.md), sections 4, 5 and 7, with "As built".*

**The manifest rule.** With the matching cluster, a manifest that has a session process (`session-active` or `session-cold-spare`) and no `aggregation-replica` role is refused by the manifest check: a session process reads its state back from an aggregation replica at every start. One replica is the least. Two are needed for a venue that must not stop for one.

**The deploy order.** A deploy starts the matching members first, then the aggregation replicas, then every other process. A replica declares no readiness, so "before" is the order of the starts only: a session process waits by itself until a replica is ready and complete.

**The read-back argument.** `ManifestHostResolver` gives both session roles every replica's endpoint for gateways, in the manifest's order: `--market.session.read-back.replicas=<host:port>,...`. A session process on a matching cluster that is given none does not start.

**The spare.** A cold spare opens no epoch and reads nothing while it waits. When the binding names its host, and before `SessionColdSpareController` binds either acceptor (FIX or binary), it does what the active does at every start:

1. It chooses a replica that is ready and complete, and asks again until one answers.
2. It opens an epoch in each shard. The shard's grant is the fence: from then on the old process's requests are refused, whether that process is stopped or not, and a fenced process exits (status 71).
3. It asks the replica for its state as of the fence, and builds its open orders, their `ClOrdID`s, the used `ClOrdID`s, each session's open exposure and resting-order counts, and the good-till-date expiries from the answer.
4. It applies the output records that it kept since its fence record, reads on from the stream, and binds.

Every session is logged off after a takeover. A participant's first Logon must ask for the reset, and its waiting reports are fetched from a replica before the Logon is answered. Cancel-on-disconnect does not run at a takeover: the orders stay on the book.

**The takeover request is not built (T-0547).** ADR 056's section 6 makes a takeover one request with a known result (`PENDING`, `ACCEPTED` or `REFUSED`, with the result written under the request's id). Until T-0547 the binding is as §7.1 describes it: one record with the active host's name, and a spare that is named by it reads its state back and binds.

The contract is intentionally narrow — the orchestrator publishes a binding; the session JVM reads it and binds its acceptor. No bidirectional RPC, no orchestrator dependency on session-internal types. Implementation tracked as a follow-on task on `market-session` once Phase 7 closes.

---

## 8. Test strategy

The orchestrator's tests span three levels.

### 8.1 Unit tests

Per-component, per-class. Test fixtures use the in-memory `HandoffStore` / `WorkerReportStore` substitutes from T-0081. Coordinator state machines, manifest validation, deploy preconditions, and circuit-breaker logic are unit-testable without real processes.

### 8.2 Integration tests (etcd-backed)

Once T-0082's bare-process etcd test harness lands, these ITs validate the real `EtcdHandoffStore` / `EtcdWorkerReportStore` bindings, CAS contention behaviour, and lease semantics. Each IT spins up a real etcd via `EtcdTestHarness`, runs the protocol, asserts the property, tears down.

The T-0081 spike's `SeqNumFencedHandoffIT` is the template; etcd-backed variants follow the same pattern.

### 8.3 System tests (multi-process)

The orchestrator's full multi-process behaviour is tested via the same ProcessBuilder harness the orchestrator itself uses in production. A `TopologyBSystemTest`, `TopologyCSystemTest`, etc., spawn the canonical role set as separate JVMs on the test host, run the orchestrator end-to-end, and assert SLO budgets.

These tests are slow (~30 s each) and run as part of `market-system-tests` rather than `market-orchestrator` unit-test scope.

### 8.4 Chaos tests

Periodic chaos-style runs in CI exercise the failure scenarios from requirements.md §"Multi-host failure scenarios". Each scenario gets a dedicated test that:

- Brings up the canonical topology.
- Triggers the failure (kill -9 a PID, partition the network with iptables, fill the disk).
- Asserts the orchestrator's expected recovery.
- Records the RTO observed vs. the SLO budget.

Chaos tests are valuable but expensive; they run on a nightly schedule rather than per-commit.

---

## 9. Open design questions for follow-on tasks

These are real and deferred to implementation tasks:

1. **Coordinator-agent RPC protocol.** REST or gRPC? REST is simpler and matches the rest of the codebase; gRPC has better typed contracts. Recommendation: REST with `OpenAPI` schema validation for v1; revisit if telemetry shows REST overhead matters.
2. **Manifest schema validator.** Hand-rolled or `everit-org/json-schema`? Hand-rolled is fine for the small surface; JSON Schema gives free CLI validation.
3. **Per-region "global coordinator" placement for Topology E.** Run on the primary region's host-3 (the etcd-only host), or on a separate pair of small hosts? The latter is cleaner but adds two more hosts to Topology E's cost.
4. **Lease TTL tuning.** Default `10 s`; trade-off between failover RTO and false-positive failovers under transient network blips. T-0076 should produce evidence here.
5. **Audit-mirror retention strategy.** Local Chronicle Queue is durable; the etcd `audit-mirror` is for cross-process accessibility. How is it rotated? Recommend: local CQ never deletes; etcd mirror keeps last 24 h with a background sweep.
6. **Cold-spare session-process memory footprint.** Per Open Question 4 in ADR-027; measurement task pre-implementation.
7. **`orchestrator deploy --dry-run` semantics.** Should the orchestrator simulate the deploy and report what would happen? Useful for operator confidence; deferred to v2 unless trivial.
8. **Inter-region replication transport for Topology E.** Aeron over WAN, Chronicle Queue replication, or a managed service? Topology-E-specific; deferred to that topology's first real deployment.

---

## 10. Design review — orchestrator hot-path neutrality

Closes T-0080's "Design review confirms the chosen orchestrator stays out of the FIX hot-path on every topology" acceptance criterion. The review traces the **FIX → matching → market-data** order-flow path and the **matching → market-data → subscribers** book-update path in each canonical topology, identifies every orchestrator-related touchpoint, and verifies (or surfaces a fix for) hot-path neutrality.

Definition of "on the hot path": a process, API call, lock acquisition, network hop, or shared-state read/write that occurs **per-order** or **per-tick of matching output**. Things that happen periodically (every 2 s health probes, every few seconds lease renewals, ad-hoc operator commands, failover and migration cut-overs) are control plane and are explicitly out-of-scope for "hot path."

### 10.1 Per-topology hot-path trace

#### Topology A

Hot path is fully in-process; no orchestrator processes exist (per ADR-027). Trivially neutral.

#### Topology B (single host, multi-process)

```
FIX client ── TCP ──▶ session-1 ── pre-trade ── SBE/Aeron-IPC ──▶ sequencer-1
                                                                       │
                                                                  Chronicle Queue
                                                                       │
                                                                 (tail) │
                                                                       ▼
session-1 ◀── SBE/Aeron-IPC ──── matching-1 ◀────────────────────── matching-1
   │                              │
   ▼                              └── SBE/Aeron-IPC ──▶ market-data-1 ── TCP ──▶ MD subscribers
FIX client (ER)
```

Orchestrator processes on host-1: `orchestrator-agent-1`, `orchestrator-coordinator-1`, `etcd-1`. None of them appears in the trace above.

| Orchestrator activity in B | Touches hot path? | Why not |
|---|---|---|
| `ProcessSupervisor` (start/stop JVMs) | No | Lifecycle only; not invoked per order |
| `HealthProbe` (`/actuator/health` every 2 s) | No | Spring Actuator runs on a separate HTTP port; health indicators use volatile/atomic reads (see §10.3 discipline rule) |
| `AgentReporter` (etcd write every 2 s) | No | Periodic |
| `AgentRestApi` (HTTP commands from coordinator) | No | Lifecycle commands only |
| `CoordinatorLeaseManager` (etcd lease renew every ~3 s) | No | Coordinator lease, not matching lease |
| `DeployDriver` | No | Only fires during operator-initiated deploys |
| `FailoverPolicy` (etcd watch on matching lease) | No | Async watch; fires on lease loss event only, never per-order |
| `InstrumentMigrator` | See §10.2 below |
| `AuditWriter` | No | Per orchestrator action, not per order |
| `CoordinatorRestApi` | No | Operator commands |
| etcd quorum traffic | No | Lease renewal, manifest reads, coordinator state writes — all control plane |

**Result: hot-path neutral in B.** ✓

#### Topology C (two hosts)

Same trace as B; processes are distributed across host-1 (active) and host-2 (standbys). Standbys tail logs but do not participate in active order flow. Cross-host orchestrator activity:

- `orchestrator-agent-2` polls `/actuator/health` on host-2's standby processes; standbys are not on the active hot path.
- Coordinator-to-etcd traffic crosses hosts via etcd cluster; not per-order.

**Result: hot-path neutral in C.** ✓

#### Topology D (three hosts)

Same as C plus:

- `session-2` on host-2 is a **cold-spare** — JVM running, FIX acceptor unbound. No traffic. Not on hot path until promoted.
- `SessionColdSpareController` (in `market-session`) watches an etcd key `/market/orchestrator/session/<region>/active-binding`. The watch is async; activation happens during failover, not per order.
- `orchestrator-coordinator-2` (hot-standby) tails coordinator state from etcd. No traffic flows through it during normal operation.
- `etcd-3` on host-3 participates in quorum only. Lease renewal traffic is control plane.
- `orchestrator-agent-3` on host-3 supervises etcd-3 only. No venue traffic.

**Result: hot-path neutral in D.** ✓

#### Topology E (multi-region)

Each region is internally Topology D — within-region hot path is identical and verified above. Cross-region activities:

- **Global orchestrator coordinator pair** — watches both regions' etcd clusters. Does not intermediate matching/session traffic in either region.
- **Cross-region sequencer log replication** — runs as a separate transport (Aeron over WAN or managed replication). This is a **Feature 014/012 extension, not the orchestrator's responsibility on the data path**. The orchestrator coordinates the *setup* of the replication channel (manifest declares the replication endpoint) but does not sit in the replication data path.
- **Cross-region failover** — operator-triggered (Rule TOP-3). Does not happen during normal operation.

**Result: hot-path neutral in E.** ✓

### 10.2 One area surfacing a clarification — instrument migration's subscribe channel

ADR-028 specifies a five-phase live-migration protocol whose first phase ("SUBSCRIBE") starts shipping the source shard's events for the migrating instrument to the target shard. While a migration is in flight, the source shard's matching thread is producing events that must reach the subscribe channel.

**Finding.** The current design does not explicitly state that the subscribe-channel publish must be non-blocking from the matching thread's perspective. If implemented naively (synchronous publish to the subscribe channel from the matching thread), a slow target shard would back-pressure the source's hot path — violating hot-path neutrality during migration.

**Clarification (applied below to `§3.4 Migration` and ADR-028 follow-on work):**

> The per-instrument event subscription channel **must be publish-and-forget from the matching thread's perspective**. Specifically:
>
> - The matching thread writes its events to its primary event log (Chronicle Queue / Aeron) as it does today — unchanged hot path.
> - A separate **subscribe-forwarder thread** tails the primary event log filtered by instrument-id and republishes matching events for the migrating instrument(s) to the subscribe channel.
> - The forwarder thread is decoupled from the matching thread. If the forwarder lags beyond a configured threshold (`migration.subscribe-forwarder-lag-events`, default `10 000` events), the **migration is aborted**. The matching thread is never blocked.
> - Aborted migrations clean up via `InstrumentMigrator.cancel(handle)`; the source shard remains the authoritative owner of the instrument; an audit record names the lag-induced abort.

This makes the orchestrator's worst-case impact on the matching thread during migration **zero**: the matching thread writes to its log as it always does; the forwarder runs on a different thread; if the forwarder can't keep up, the *migration* is aborted, not the *trading*.

**Status.** Clarification recorded here and applied to the migration phase description below. ADR-028 to be amended in a follow-on edit (next sub-step of this task) with the same explicit rule.

### 10.3 Discipline rules emerging from the review

Two discipline rules tighten the design to maintain hot-path neutrality:

1. **Subscribe-forwarder back-pressure rule** (per §10.2 above). Captured here; to be reflected in ADR-028 and in `market-matching`'s `InstrumentEventStream` implementation contract.
2. **Actuator health-indicator discipline.** `/actuator/health` is consulted every `health-poll-interval-seconds` (default `2 s`) per supervised process. Health indicators consulted by the endpoint **must use volatile / atomic reads only — never block on hot-path mutexes**. Existing health indicators in the codebase (sequencer health, matching health, etc.) already follow this pattern; new orchestrator-introduced health indicators must continue to. This rule lands in `docs/tech-design/reference/framework-patterns.md` alongside the existing Spring Boot patterns.

### 10.4 Topology summary

| Topology | Hot-path-neutral? | Notes |
|---|---|---|
| A | ✓ (trivially) | No orchestrator deployed |
| B | ✓ | All orchestrator activity in control plane |
| C | ✓ | Cross-host orchestrator traffic is control plane only |
| D | ✓ | Cold-spare + hot-standby coordinator are inactive until promoted |
| E | ✓ | Cross-region replication is a separate transport; orchestrator coordinates setup only |

Plus the conditional clarification in §10.2: migration's subscribe channel must be publish-and-forget. With that rule in force, migration is also hot-path-neutral.

**Self-review conclusion: hot-path neutrality holds across all five topologies, subject to enforcing the two discipline rules in §10.3 during implementation.**

### 10.5 Independent review and applied fixes

A separate agent reviewed the four reference docs (ADR-026, ADR-027, ADR-028, this design doc) on 2026-05-13 with no prior context on the work and the explicit charter to refute the hot-path-neutrality claim.

**Independent verdict: verified with caveats.** No actual hot-path violations found. Four documentation-level gaps surfaced (G1–G4); each has been resolved by an inline amendment to the load-bearing doc:

| Finding | Resolution applied | Location |
|---|---|---|
| **G1** — Routing-table update mechanism during migration cut-over not specified | Specified as `AtomicReference<int[]>` immutable-snapshot swap; session dispatch reads via single volatile-get; zero etcd I/O on the hot path. Closes ADR-028 Open Question 8 inline. | `docs/tech-design/modules/market-session.md §5.11`; ADR-028 §"Subscribe-channel hot-path neutrality rule" + Open Question 8 |
| **G2** — Drain mechanism (refuse-new-orders-for-X) implementation not specified | Specified as single per-instrument volatile `drainingPastFence` flag read on the matching thread. | ADR-028 §"Subscribe-channel hot-path neutrality rule" |
| **G3** — Actuator `/health` discipline rule is forward-looking; existing HealthIndicators not audited | Added AC-OBS-5 requiring an enumeration of every `HealthIndicator` and confirmation of volatile/atomic-only reads. | F-036/requirements.md §Observability |
| **G4** — `AuditWriter` synchrony was unspecified | Specified as async fire-and-forget via bounded `AsyncAuditQueue` drained by a dedicated audit-writer thread; full queue produces `AUDIT_BACKPRESSURE` to caller rather than blocking. | F-036/design.md §1.1 |

With all four amendments applied, the independent review's verdict converges with the self-review's conclusion. **Hot-path neutrality holds across A / B / C / D / E** and the two discipline rules in §10.3 are now reflected in: the routing-map update protocol (G1), the drain mechanism specification (G2), the health-indicator audit AC (G3 → AC-OBS-5), and the async audit-writer pattern (G4).

The independent review also confirmed two specific concerns the self-review handled correctly: (a) `SessionColdSpareController`'s etcd watch is async and the QFJ acceptor bind happens once at promotion (not per accepted connection), and (b) the cross-region replication transport in Topology E is correctly characterised as out-of-band rather than orchestrator-mediated.

**T-0080 design-review AC closure status: closed.** Both the self-review and independent review verdicts are recorded above with traceability to the applied fixes.

## Related

- [requirements.md](requirements.md) — rules and acceptance criteria.
- [`../../../tech-design/features/036-production-orchestration.md`](../../../tech-design/features/036-production-orchestration.md) — Java class layout, Spring Boot wiring, module boundaries.
- ADR 026 / 027 / 028 — architectural commitments.
- T-0081 spike report at `docs/spikes/T-0081-custom-orchestrator-spike.md` — protocol primitive evidence and edge-case enumeration.
- Feature 012 / 013 / 014 / 015 — pre-existing pieces the orchestrator integrates with.
