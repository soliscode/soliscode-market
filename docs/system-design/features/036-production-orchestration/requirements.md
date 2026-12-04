# Feature 036 — Production Orchestration: Requirements

> See [design.md](design.md) for design decisions, component layout, state machines, and Java integration.
> See [`ADR 026`](../../system/decisions/026-production-orchestration.md) (orchestrator choice), [`ADR 027`](../../system/decisions/027-multi-machine-deployment-topology.md) (topologies), [`ADR 028`](../../system/decisions/028-instrument-migration.md) (migration) for architectural commitments this feature operationalises.

---

## Rules

Rules are grouped by responsibility area. Each rule prescribes one observable orchestrator behaviour and is referenced by acceptance criteria below.

### Orchestrator core (ORC)

#### Rule ORC-1 — Single coordinator authority per scope

Exactly one orchestrator-coordinator instance is the *authoritative* coordinator at any moment within a given scope (single-region for Topology B/C/D; per-region plus a global coordinator pair for Topology E). Authority is established by holding an etcd lease (`/market/orchestrator/coordinator-lease`). Standby coordinators (Topology D / E) continuously observe the lease and the coordinator state in etcd, taking over within `lease.ttl` seconds of an active-coordinator lease loss.

Two coordinators must never both be authoritative — the lease + CAS-on-state-write pattern from T-0081 enforces this.

#### Rule ORC-2 — Per-host agent supervises only local processes

A per-host orchestrator-agent supervises only JVM processes physically running on its host. It does not directly start, stop, or signal processes on other hosts; cross-host actions go through the coordinator → target-agent path.

#### Rule ORC-3 — Coordinator never executes on the data path

The orchestrator must not intermediate any FIX → sequencer → matching → market-data flow. Specifically:

- No orchestrator process is a transport hop for `MatchingCommand` or `MatchingEvent` traffic.
- No orchestrator process is a transport hop for `BookChanged` / `35=W` / `35=X` traffic.
- No orchestrator process holds a write lock or a routing decision that runs on the per-order critical path.

Orchestrator interactions with venue processes happen via etcd (state), `/actuator/health` (HTTP polling), and signals (SIGTERM/SIGKILL for stop, SIGHUP optionally for config reload).

#### Rule ORC-4 — Operator-bypass forbidden by configuration

Production deployments must not install alternative orchestration tools (Nomad, systemd-as-service-manager, K8s, supervisord, monit). Process lifecycle is reachable only through:

- The orchestrator's CLI / REST API (preferred).
- Direct `kill` / `kill -9` of a PID as a last-resort manual override (which the orchestrator observes and reacts to).

`systemd` may run on the host for OS-level concerns (network, time sync, etcd itself in Topology B) but does not supervise venue JVMs. Venue JVMs are supervised exclusively by `orchestrator-agent`.

### Agent (AGT)

#### Rule AGT-1 — Process supervision via ProcessBuilder + ProcessHandle

The per-host agent starts each declared JVM via `ProcessBuilder`, captures the resulting `Process` / `ProcessHandle`, and observes lifecycle events (exit, signal delivery) via `ProcessHandle.onExit()`. Restart policy is per-role:

| Role | Default restart policy |
|---|---|
| `session`, `sequencer`, `matching`, `market-data`, `rfq` | Restart on unexpected exit; emit an audit record |
| `audit`, `admin` | Restart on unexpected exit; emit an audit record |
| `orchestrator-coordinator` | Restart on unexpected exit; loss triggers standby promotion if Topology ≥ D |
| `orchestrator-agent` itself | Self-respawn via the OS-level parent watchdog (see Rule AGT-7) |
| `etcd` | Restart on unexpected exit (single-node B) or rely on quorum survival (C/D/E) |

#### Rule AGT-2 — Restart backoff with circuit-breaker

After three consecutive unexpected exits within five minutes for the same role, the agent stops auto-restarting and emits a `CIRCUIT_OPEN` audit record. The coordinator marks the role unhealthy; further restart attempts require operator action via the CLI (`orchestrator restart --force <host> <role>`).

#### Rule AGT-3 — Graceful stop via SIGTERM

A normal stop is delivered as `SIGTERM`. The agent waits `graceful-shutdown-timeout-seconds` (default `30`) for the process to exit; if it does not, the agent escalates to `SIGKILL` and emits a `FORCED_KILL` audit record.

Roles that need to flush state (matching primary, session, audit) must complete their drain within the graceful window. If they cannot, the operator must extend the timeout via config rather than waiving the safety check.

#### Rule AGT-4 — Local health monitoring

The agent polls `/actuator/health` on each supervised process every `health-poll-interval-seconds` (default `2`). A process is considered unhealthy after `health-failure-threshold` (default `3`) consecutive non-`UP` responses or connection failures. The agent reports `LOCAL_HEALTH_LOST` to etcd; the coordinator decides recovery action.

#### Rule AGT-5 — Etcd-based state reporting

The agent publishes its observable state under `/market/orchestrator/hosts/<hostId>` as a JSON record updated at least once per `agent-report-interval-seconds` (default `2`). The record names supervised processes, their PIDs, their `actuator/health` status, the agent's own up-time, and the agent's last-known coordinator-lease-holder identity.

#### Rule AGT-6 — Capability-restricted execution

The agent runs as a non-root user (the venue's service user). It does not have permission to bind privileged ports (the venue uses ports above 1024), open raw sockets, or modify host config outside its own working directory. The orchestrator therefore cannot escalate beyond what the service user can do — operator scrutiny stays at the service-user level.

#### Rule AGT-7 — Self-respawn

The agent's own process is supervised by an OS-level parent (systemd, dumb-init, or an equivalent). On agent crash the parent restarts it within `agent-respawn-timeout-seconds` (default `5`). The agent's restart re-reads etcd state and resumes supervision without restarting any of its supervised processes (idempotent recovery — re-attaches to existing PIDs via `ProcessHandle.of(pid)`).

### Coordinator (CRD)

#### Rule CRD-1 — Topology-validated deploy

On receiving a new manifest, the coordinator validates it against the topology schema before any deploy action. Validation includes:

- Host count matches the declared topology (`A=1, B=1, C=2, D=3, E≥6`).
- All required roles are mapped to hosts.
- ADR-025's "one active session per region" is preserved (no manifest places two `session-active` on the same region's host set).
- ADR-026's "no container engine" is preserved (no role declares a Docker / Podman image).
- With the matching cluster, a manifest with a session process (`session-active` or `session-cold-spare`) has at least one `aggregation-replica` (T-0513, [ADR 056](../../system/decisions/056-gateways-read-state-back.md)): a session process reads its state back from one at every start and takeover.

Invalid manifests are rejected with a structured error and no host receives any action.

#### Rule CRD-2 — Rolling deploy state machine

Rolling deploys advance one process at a time per Rule ORC-3 in ADR-026. The coordinator enforces the per-process state machine `PLANNED → STOPPED → UPGRADED → STARTED → READY → VERIFIED → ADVANCED`. Each transition is observable in etcd; advance to the next process requires `VERIFIED` of the current one.

`VERIFIED` requires both `/actuator/health` returning `UP` and the role's role-specific readiness signal (e.g., for matching, lease acquired *and* `lastAcceptedSeqNum > fence`).

#### Rule CRD-3 — Failover via T-0081 protocol

The coordinator drives matching primary→standby failover using the sequence-number-fenced handoff protocol validated by T-0081. The protocol is the implementation of ADR-028's cut-over phase. Specifically:

- Coordinator writes the handoff record into etcd at `/market/orchestrator/handoff/<shardId>`.
- Old primary observes `DRAINING`, stops accepting, publishes `stopped=true` with `lastAcceptedSeqNum`.
- Coordinator reads the fence, writes `AWAITING_REPLAY`.
- Standby observes `AWAITING_REPLAY`, replays to fence, publishes `replayed=fence`.
- Coordinator writes `PROMOTING`; standby becomes primary at `fence+1`.
- Coordinator writes `COMPLETE`, then next `STEADY`.

Maximum submitter-visible pause across the protocol is bounded at `50 ms` per the T-0081 measurement. Operators may tighten this for sensitive instruments via config.

#### Rule CRD-4 — Coordinator state durability

All coordinator state lives in etcd. No coordinator action depends on in-memory state that does not survive a coordinator restart. Specifically: in-flight deploys, in-flight migrations, in-flight failovers, audit records — all are persisted before the coordinator acks the originating CLI / REST request, so a restarted (or promoted-standby) coordinator can resume cleanly.

#### Rule CRD-5 — Quorum requirement

The coordinator does not take any state-changing action while etcd quorum is unavailable. Read-only queries are served; write attempts return `QUORUM_UNAVAILABLE` to the caller. The coordinator emits a `QUORUM_LOST` audit record on first detection and a `QUORUM_RESTORED` record on recovery.

### Instrument migration (MIG)

#### Rule MIG-1 — One InstrumentMigrator per region

Exactly one `InstrumentMigrator` instance per region serves migration requests. It runs in-process within the active orchestrator-coordinator; standby coordinators do not run their own migrator (would risk concurrent migrations).

#### Rule MIG-2 — Live-migration five-phase protocol

Migrations execute the five-phase live-migration protocol from ADR-028 (subscribe → initial snapshot → catch-up → sync → cut-over). The cut-over phase invokes the same Rule CRD-3 fenced-handoff primitive used for failover.

#### Rule MIG-3 — No concurrent migrations of the same instrument

The migrator refuses to start a new migration for instrument X if any migration for X is in flight. The CLI/REST returns `MIGRATION_IN_FLIGHT`.

#### Rule MIG-4 — Migration audit per ADR-028

Every migration creates a single audit record on completion (or failure) containing: instrument-id, source shard, target shard, reason (`FAILOVER`/`LOAD_BALANCING`/`ACTIVATION`/`EVICTION`/`OPERATOR`), operator identity (or policy-component identity), start timestamp, phase timestamps, cut-over timestamp, final state, fence value, and submitter-visible pause measured.

#### Rule MIG-5 — Halted instruments cannot migrate

An instrument in `HALTED` or `SUSPENDED` trading state may not be migrated. The migrator refuses with `INSTRUMENT_NOT_TRADABLE`. Migration during `AUCTION` phase is also refused (auction state is in-flight matching state that is not migration-safe with the current snapshot design); operators wait for `CONTINUOUS_TRADING` to migrate auction-phase instruments.

### Rolling deploy (ROLL)

#### Rule ROLL-1 — Per-process granularity

The smallest unit advanced by a rolling deploy is one OS process (per Rule CRD-2). Per-host or per-zone deploys are not supported as atomic units.

#### Rule ROLL-2 — Deploy preconditions

A rolling deploy advances only if all of the following hold for the target process at advance time:

- The target's role has a warm standby that has been ready for at least `warm-stability-seconds` (default `30`).
- The target's host reports `agent.healthy = true` per Rule AGT-4.
- Etcd quorum is intact (per Rule CRD-5).
- No instrument migrations targeting roles on the target host are in flight.
- For matching roles specifically: the standby's `lastAppliedSeqNum` is within `replication-lag-tolerance-events` (default `100`) of the primary's `lastAcceptedSeqNum`.

A deploy that finds any precondition unmet pauses with `DEPLOY_BLOCKED` and surfaces the failing precondition to the operator. The operator may force-advance via `orchestrator deploy advance --override <precondition>` with an audit record.

#### Rule ROLL-3 — Non-stop during continuous trading

The orchestrator permits rolling deploys during continuous trading **when** Rule ROLL-2's preconditions hold. This is the load-bearing operational property non-stop deploys require; the deploy gating is the protocol, not a time-of-day window.

The orchestrator refuses to start a rolling deploy during the trading-phase transitions `PRE_OPEN`, `OPENING_AUCTION`, `OPENING_AUCTION_UNCROSS`, `CLOSING_AUCTION`, `CLOSING_AUCTION_UNCROSS`, and `EOD_RESET`. These phases have in-flight matching state that the cut-over primitive does not preserve cleanly. Operators wait for `CONTINUOUS_TRADING` (or `CLOSED`).

#### Rule ROLL-4 — Rollback within an advance

If a process started via deploy fails to reach `VERIFIED` within `verify-timeout-seconds` (default `60`), the coordinator stops the new process and starts the prior version from the upgrade artifact's predecessor (which the agent retains). The deploy state moves to `ROLLED_BACK` and the audit record names the failure mode. Subsequent advances are blocked until the operator resumes.

### Observability (OBS)

#### Rule OBS-1 — Prometheus pull

Each orchestrator process exposes `/actuator/prometheus`. A Prometheus instance (run by the orchestrator's observability profile) scrapes all process endpoints at `scrape-interval-seconds` (default `15`). Metrics include process supervision counters, lease state, audit-event rates, per-role health, and topology-validation outcomes.

#### Rule OBS-2 — Structured logs to Loki

Each orchestrator process writes structured JSON logs (Logback `JsonEncoder`) to local files under `/var/log/market/<role>/`. A local Vector or fluent-bit agent forwards them to Loki (or an equivalent log sink). The orchestrator does not directly write to remote sinks — the local file is the durable record; remote forwarding is best-effort.

#### Rule OBS-3 — Audit log durability

Audit records (orchestrator actions: deploy, failover, migration, kill-switch, halt, EOD-reset) write to **two** durable destinations:

- The matching layer's existing command log (Chronicle Queue) via an `AUDIT_EVENT` admin-command type — ensures audit is part of the venue's existing durable record.
- A separate orchestrator-specific Chronicle Queue at `/var/lib/market/orchestrator/audit/` — survives full venue outage including matching loss.

Both writes must succeed before the originating action returns `OK`. The orchestrator does not consider an audit "best-effort"; failure to record audit is a venue-degraded condition.

#### Rule OBS-4 — Dashboard fidelity per topology

Each canonical topology (B / C / D / E) ships with a Grafana dashboard set that covers: per-host process status, per-role lease state, in-flight deploy / migration / failover, etcd quorum status, replication lag, audit-event rate, and SLO budgets (per `performance-targets.md §4.9`).

### Audit (AUD)

#### Rule AUD-1 — Operator identity required

Every orchestrator action originating from the CLI / REST must name the operator identity (typically via mutual-TLS client cert subject or admin-token claim). Actions without identifiable operators are rejected.

#### Rule AUD-2 — Policy-component identity for automatic actions

Actions originated by policy components (failure detector, load balancer, engine pool manager) name the policy component, not an operator. The audit record carries the policy component's identity, the trigger condition, and the chosen action.

#### Rule AUD-3 — Precondition snapshot in audit

The audit record for a state-changing action captures the preconditions checked (e.g., quorum state, warm-stability time, lease holder) at the moment the action started. This supports post-incident review of "what did the orchestrator know when it acted?"

#### Rule AUD-4 — Audit retention

Audit records persist for at least `audit-retention-days` (default `365` for production deployments; `30` for dev). Retention beyond the orchestrator's local Chronicle Queue may be implemented by an external log-shipping process (out of scope for this feature).

### Topology validation (TOP)

#### Rule TOP-1 — Manifest schema enforces ADR-027 layouts

The orchestrator's deploy manifest schema is one of `topology: A | B | C | D | E`. For each value, the schema constrains:

- The minimum and required host count.
- The required role assignments per host.
- The required etcd quorum size.
- The forbidden role co-locations (e.g., active session and DR session in Topology E must not share a host).

Manifests that violate the schema fail validation per Rule CRD-1.

#### Rule TOP-2 — Topology changes require redeployment

The coordinator does not promote a Topology C deployment to a Topology D one online (per ADR-027). Changing topology requires a full deploy with a new manifest; the orchestrator surfaces this as a deploy-time decision, not a runtime mode.

#### Rule TOP-3 — Cross-region failover requires operator

For Topology E, the orchestrator does not automatically fail over between regions (per ADR-027). Only an explicit operator command (`orchestrator failover --region <dr>`) initiates region failover. The orchestrator may *suggest* failover by emitting `REGION_FAILOVER_RECOMMENDED` when the primary region is unreachable from the DR region's perspective; the suggestion is informational, not actionable by the orchestrator itself.

---

## Acceptance criteria

Each acceptance criterion is a discrete behaviour that an integration test or system test must demonstrate. Numbering reuses the rule prefix for traceability.

### Core orchestrator (ORC-AC)

- [ ] **AC-ORC-1**: Coordinator-lease test — two coordinator instances start; only one acquires the lease; the other waits in standby state.
- [ ] **AC-ORC-2**: Coordinator lease handoff — kill the active coordinator; standby acquires the lease within `lease.ttl + 1 s`; coordinator state is recoverable from etcd.
- [ ] **AC-ORC-3**: Per-host agent isolation — agent on host A cannot start a process on host B (attempting via CLI returns `WRONG_HOST_FOR_PROCESS`).
- [ ] **AC-ORC-4**: Orchestrator data-path neutrality — under sustained load (per the `T-0079` Topology B run), per-process latency taps show no orchestrator path on the FIX → matching → market-data trace.

### Agent (AGT-AC)

- [ ] **AC-AGT-1**: Process start + monitor — agent starts a JVM via `ProcessBuilder`; observes `ProcessHandle.onExit` and reports status to etcd.
- [ ] **AC-AGT-2**: Circuit-breaker — three crashes within five minutes triggers `CIRCUIT_OPEN`; further auto-restarts blocked.
- [ ] **AC-AGT-3**: SIGTERM escalation — graceful stop sends SIGTERM; after `graceful-shutdown-timeout-seconds`, escalates to SIGKILL; audit records both events.
- [ ] **AC-AGT-4**: Health-probe failure — process returning `DOWN` thrice consecutively is marked unhealthy; coordinator notified.
- [ ] **AC-AGT-5**: State-reporting freshness — agent's etcd entry is no more than `2 × agent-report-interval-seconds` stale at any moment.
- [ ] **AC-AGT-6**: Non-root execution — agent's effective UID is the service user; attempting privileged-port bind fails predictably.
- [ ] **AC-AGT-7**: Agent self-respawn — parent watchdog kills the agent; agent restarts; reattaches to existing PIDs without restarting supervised processes.

### Coordinator (CRD-AC)

- [ ] **AC-CRD-1**: Manifest validation — manifest with mismatched topology fails with structured error; no host receives action.
- [ ] **AC-CRD-2**: Per-process deploy state machine — each transition `PLANNED → ... → ADVANCED` is durably persisted; `VERIFIED` requires both health-UP and role-specific readiness.
- [ ] **AC-CRD-3**: T-0081 protocol integration — coordinator drives the fenced handoff for matching failover; submitter-visible pause < 50 ms.
- [ ] **AC-CRD-4**: Coordinator restart resumes — in-flight deploy / migration / failover survives coordinator restart; promoted standby continues from etcd state.
- [ ] **AC-CRD-5**: Quorum guard — under simulated etcd quorum loss, state-changing actions return `QUORUM_UNAVAILABLE`; recover after quorum returns.

### Migration (MIG-AC)

- [ ] **AC-MIG-1**: Single-instrument migration — migrate instrument X from shard A to shard B during continuous trading; submitter-visible pause < 50 ms; exactly-once acceptance preserved.
- [ ] **AC-MIG-2**: Concurrent-different-instrument migrations — migrate X and Y simultaneously to different targets; both complete; no cross-talk.
- [ ] **AC-MIG-3**: Refuse concurrent same-instrument — second migration for X while first in flight returns `MIGRATION_IN_FLIGHT`.
- [ ] **AC-MIG-4**: Migration audit record — completed migration produces a single audit record with all required fields.
- [ ] **AC-MIG-5**: Refuse halted-instrument migration — migrate while instrument is in `HALTED` returns `INSTRUMENT_NOT_TRADABLE`.

### Rolling deploy (ROLL-AC)

- [ ] **AC-ROLL-1**: Per-process advance — deploy across three processes (session, matching primary, matching standby); coordinator advances one at a time; each transition observable in etcd.
- [ ] **AC-ROLL-2**: Precondition gating — start a deploy while etcd quorum is missing one node — deploy proceeds (2/3 is healthy); break quorum to 1/3 — deploy pauses with `DEPLOY_BLOCKED`.
- [ ] **AC-ROLL-3**: Continuous-trading deploy — start a rolling matching upgrade during continuous trading; deploy completes with zero rejected orders (within Rule ROLL-2 preconditions).
- [ ] **AC-ROLL-4**: Refuse during auction — attempt to start a rolling deploy during `OPENING_AUCTION_UNCROSS`; orchestrator refuses with `PHASE_NOT_DEPLOYABLE`.
- [ ] **AC-ROLL-5**: Rollback — induce a new-version startup failure; deploy state moves to `ROLLED_BACK`; previous version is restored.

### Observability (OBS-AC)

- [ ] **AC-OBS-1**: Prometheus scrape — orchestrator's `/actuator/prometheus` endpoint exposes the required metric set; Prometheus instance can scrape and ingest.
- [ ] **AC-OBS-2**: Structured logs — per-process log files contain valid JSON; Vector/fluent-bit can parse and forward.
- [ ] **AC-OBS-3**: Audit dual-write — every state-changing action lands in both the matching command log and the orchestrator's local audit queue; partial-write failure causes the originating action to fail.
- [ ] **AC-OBS-4**: Per-topology dashboards — dashboards exist for B / C / D / E; spot-check key panels (process status, lease state, deploys) render data from a running deployment.
- [ ] **AC-OBS-5**: Health-indicator hot-path discipline audit — enumerate every existing and orchestrator-introduced `org.springframework.boot.actuator.health.HealthIndicator` (`RecoveryHealthIndicator`, sequencer / matching / market-data / RFQ health indicators, plus the new orchestrator-side ones). Confirm in each one that the implementation uses only volatile / atomic reads (no `synchronized`, no `ReentrantLock`, no I/O) so that the `/actuator/health` poll cannot block any hot-path mutex. Surfaced by the F-036 independent design review (finding G3); ties to the §10.3 discipline rule.

### Audit (AUD-AC)

- [ ] **AC-AUD-1**: Operator identity — anonymous CLI invocation rejected; identified invocation accepted with operator name in the audit record.
- [ ] **AC-AUD-2**: Policy-component identity — failover triggered by failure detector records the policy component identity, not an operator.
- [ ] **AC-AUD-3**: Precondition snapshot — audit record for a deploy captures the quorum state, warm-stability time, and lease-holder identity at the moment the action started.
- [ ] **AC-AUD-4**: Retention — audit records persist beyond a coordinator restart and beyond the matching layer's command-log rotation.

### Topology (TOP-AC)

- [ ] **AC-TOP-1**: Schema enforcement — manifest declaring Topology D with only two hosts fails validation.
- [ ] **AC-TOP-2**: Online topology change refused — runtime command `orchestrator deploy --topology D` while currently on C fails; surfaces the redeploy requirement.
- [ ] **AC-TOP-3**: Cross-region manual gate — Topology E with primary region unreachable from DR; orchestrator emits `REGION_FAILOVER_RECOMMENDED` but does not act; explicit `orchestrator failover --region dr` then transitions.

---

## Multi-host failure scenarios

This section enumerates the operational failure scenarios the orchestrator must handle. Each scenario maps to detection, recovery, and validation criteria. The detail builds on ADR-027's per-topology failure analysis.

### Host loss

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Primary host (host-1) total loss | B / C / D / E | Lease loss + agent unreachable | Promote standbys per ADR-027 per-topology section | RTO matches `performance-targets.md §4.9` |
| Standby host (host-2) total loss | B / C / D / E | Agent unreachable | Mark standbys unavailable; reduced HA | Operator notified; no traffic impact |
| Arbiter / etcd-only host (host-3) total loss | D / E | etcd quorum reports member loss | Quorum survives at 2/3; venue continues | No traffic impact |

### Network partition

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Host-1 partitioned from host-2/3 | C / D | host-1's lease cannot be renewed; standbys take over | Standbys promote; partitioned primary self-fences on lease loss | No double-primary observed |
| Partial partition (host-1 reaches host-2 but not host-3) | D | etcd quorum survives via host-1+host-2; lease holder retains lease | Operator notified; orchestrator continues serving | Quorum-survival metric |
| Inter-region partition | E | Cross-region replication lag exceeds threshold | Operator decides whether to fail over; orchestrator does not act | Operator workflow exercised in DR drill |

### Process failure (per ADR-027 §Topology X)

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Matching primary OOM | All | etcd lease loss within TTL | T-0081 fenced handoff to standby | Submitter-visible pause < 50 ms |
| Matching primary GC pause > lease TTL | All | Lease loss → re-acquisition race | Either same primary re-acquires (fence advances on its own report) or standby promotes; both paths safe via CAS | No double-primary; no double-fill |
| Sequencer primary crash | All | Lease loss | Promote sequencer standby | Session backpressures briefly; replay from watermark |
| Session-1 crash | All | Health probe + parent watchdog | Topology B/C: restart by agent; D/E: bind cold-spare | Clients reconnect within session-layer RTO budget |
| Market-data primary crash | All | Lease loss | Promote market-data standby | Subscribers may reconnect; book state preserved |
| Etcd member crash | C / D / E | etcd quorum reports member loss | Quorum survives N-1; member restarts; rejoins | No data-path impact |
| Coordinator crash | B / C: in-place restart; D / E: hot-standby promotes | Health probe + lease | B/C: agent restarts coordinator; D/E: standby takes lease | No deploy/failover gap in D/E |

### Resource exhaustion

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Out-of-memory on a process | All | Process exits with OOMError | Restart via agent; circuit-breaker kicks in after 3 consecutive | Audit record names the role; alert fires |
| Disk full on a host | All | Health probe degrades (Chronicle Queue write fails) | Operator notified; agent does not auto-recover | Capacity dashboards flag in advance |
| File-descriptor exhaustion | All | Health probe + log entry | Restart in-place after operator intervention | Audit record captures the symptom |
| Etcd disk full | C / D / E | etcd member reports IO error; quorum may degrade | Operator must extend storage; orchestrator pauses state-changing actions while degraded | Quorum-health alert |

### Slow / hung process

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Matching primary processes commands slower than target | All | Per-stage `LatencyTaps` exceed budget; lease still renewed | Soft-trigger investigation; operator may force-fail | Latency-aware health (see Rule AGT-4 extension below) |
| Process up but `/actuator/health` reports `OUT_OF_SERVICE` | All | Health probe | Coordinator marks unhealthy; standby promotion if applicable | Audit captures the role + reason |
| Process up but lease-renew thread starves | All | Lease lost despite process responsive | Standby promotes; CAS-on-fence-write keeps protocol safe | Race-free per T-0081 design |

### Planned drain

| Scenario | Topology applicability | Detection | Recovery | Validation |
|---|---|---|---|---|
| Drain primary for maintenance | All | Operator command via CLI | Run failover protocol; promoted standby serves; original host marked maintenance | Submitter-visible pause < 50 ms |
| Drain standby for maintenance | All | Operator command via CLI | Mark standby unavailable; reduced HA documented in audit | No traffic impact |
| Drain entire host | C / D / E | Operator command | Sequence of role drains; ends with agent stop | All process state moved before drain completes |

---

## Notes and out-of-scope

- **Operator authentication / authorization detail.** This feature requires `operator identity` per Rule AUD-1 but does not specify the auth mechanism (mTLS, OAuth, SSH-key, etc.). Auth is configured by the deployment; the orchestrator accepts an authenticated principal and treats it as opaque for audit purposes.
- **Specific Grafana dashboard JSON.** Acceptance criterion AC-OBS-4 requires *that* per-topology dashboards exist; the specific JSON ships as deployment artefacts under `market-orchestrator/deploy/grafana/` (out of system-design scope).
- **Vault / OpenBao replacement for file-based secrets.** Rule AGT-6 + ADR-026 use file-based secrets with HSM for production keys. Vault is excluded for licence reasons (BSL); OpenBao is a future option.
- **Cross-region active-active.** Per ADR-027, out of scope.
- **Cloud / Kubernetes deployment.** Per ADR-026, out of scope.
- **Mid-flow RFQ migration.** Per ADR-028, out of scope (flows are transient; engine placement only).
- **Specific orchestrator REST/CLI command surface.** Documented in [design.md](design.md) and the tech-design — this requirements doc establishes behaviours, not interface details.
