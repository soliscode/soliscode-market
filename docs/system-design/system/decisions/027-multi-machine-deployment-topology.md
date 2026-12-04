# Decision 027 — Canonical multi-machine deployment topologies

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the topologies, from step 2 on: the aggregation cluster's replicas (step 2, T-0520), several gateways in place of the cold session spare (step 4, T-0522; step 3 is built except the takeover request, T-0547: a session process on a matching cluster reads its state back from an aggregation replica at every start and takeover, [ADR 056](056-gateways-read-state-back.md), so a cluster deployment with a session process needs a replica, and the cold spare stays as a process that waits to be named), RFQ's cluster (step 7, T-0310), and the cluster log in every persistent deployment (step 9, T-0526). Until each merges, this ADR describes the venue as it is.

## Decision

Five canonical deployment topologies are supported by the venue, enacted by the production orchestrator (ADR-026). Three are pre-existing in `architecture.md §2`; this ADR locks in their **canonical role-to-host layouts** (previously left to "whatever the operator configures") and defines two new topologies for high-availability deployments:

| Topology | Hosts | HA | Use case |
|---|---:|---|---|
| **A** | 1 | None | Dev / test / simulation. Single JVM. |
| **B** | 1 | Per-module active/standby (intra-host) | Low-volume production on a single physical host. |
| **C** | 2 | Per-module active/standby across hosts | Standard production. Single-region. |
| **D** *(new)* | 3 | Active/standby + warm session standby + dedicated etcd quorum host | Production with sub-minute matching RTO and warm session standby. |
| **E** *(new)* | 6+ | Active/standby per region + cross-region failover | Multi-region DR. Asymmetric — second region carries no live traffic until promoted. |

For each topology, the ADR pins:

- The exact set of processes that run on each host (canonical layout — operators can deviate but the orchestrator defaults to this layout).
- The failure-domain boundaries (what happens if any one host is lost).
- The orchestrator's role in detecting failure and effecting recovery.
- The constraints from prior ADRs that gate the topology (notably ADR-024 on session-layer HA limits and ADR-025 on session-process cardinality).

Topology selection is a **deploy-time configuration choice**, not a runtime mode. Switching between B / C / D / E requires re-deployment with new host inventory and config; the orchestrator does not promote a Topology B deployment to a Topology D one online.

This ADR does **not** specify host hardware sizing (CPU / RAM / storage), network topology (single switch vs leaf-spine vs SR-IOV NIC), or rack / PDU / power diversity. Those are operational concerns layered on top of the role layout.

## Context

### Why pin canonical layouts now

Three reasons:

1. **The orchestrator (ADR-026) needs concrete defaults.** A "deploy a new Topology C venue" command must know where each process lands by default. Without a canonical layout, every venue invents its own placement and operational runbooks drift.
2. **Failure-domain analysis is meaningful only against a fixed layout.** "If host A is lost, what does the venue do?" is answerable only when you know what was on host A. Today the architecture doc leaves placement open.
3. **ADR-026's `MigrationReason.FAILOVER` policy needs to know what migrates where.** Failover paths through `InstrumentMigrator` (ADR-028) depend on which hosts hold the pre-paired standbys.

These layouts are *defaults*. Operators can deviate (e.g., co-locate market-data with matching on a single beefy host) but the orchestrator's templates, runbooks, and SLO measurements all assume the canonical mapping.

### Constraints carried forward

From prior ADRs and features:

- **ADR-024** (QFJ → Artio deferral): the FIX engine's `FileStore` is single-writer and the `Application` callback model has no session-handoff protocol. **Warm session-layer standby is not cleanly possible on QFJ.** Topology D's "warm session standby" is therefore a cold-spare: a second session-process exists but is not connected; on primary loss the orchestrator starts it and accepts new logons; existing TCP connections terminate and clients reconnect. Sub-second session-layer RTO is not in scope until Artio is adopted (one of ADR-024's re-open triggers).
- **ADR-025** (single-process session layer): only one session process per venue per active region. Topology D has exactly one *active* session process plus one *cold-spare*; Topology E has exactly one active per region.
- **ADR-026** (single-layer custom orchestrator): the orchestrator owns process supervision across hosts. Per-host agents (planned, deferred from T-0081 spike) supervise local JVMs; the central coordinator drives cross-host actions.
- **ADR-028** (instrument migration): in any topology with multiple matching shards, the orchestrator's `InstrumentMigrator` is the path for moving instrument books across shards / hosts.
- **Feature 012** (matching failover via etcd lease): matching primary+standby pattern; the lease lives in etcd.
- **Feature 013** (market-data HA): market-data primary+standby; both tail the same `BookChanged` stream.

### What's intentionally not specified

- **Host hardware.** The performance-targets.md doc (§3) defines hardware *baselines* against which SLOs are measured; deciding which specific server SKU runs in production is a procurement question outside this ADR.
- **Network topology details.** Single L2 switch vs leaf-spine vs SR-IOV NICs vs DPDK is decided per-deployment based on the latency budget and available infrastructure.
- **Network partition handling beyond the lease.** The matching layer's lease detection handles primary-loss-by-partition the same as primary-loss-by-crash. Cross-region partition handling in Topology E is decided by the global orchestrator policy (see Topology E section).
- **Backup, log retention, and DR-restore procedures.** These are operational documents, not architecture decisions.

## Failure-mode framework

Each topology section below documents failures at two levels:

1. **Host failure** — the host's network and processes are simultaneously lost (hardware fault, power loss, kernel panic, network isolation). Host loss is rare but consequential; the topology must define what survives.
2. **Process failure** — a single JVM exits or becomes unresponsive while the host and other processes on it are healthy. Process failures are *much* more frequent: OOM, unhandled exception, JVM crash, GC-induced lease loss, deadlock, file-descriptor exhaustion. The topology must define recovery for each role independently.

### Process-failure detection mechanisms

Three orthogonal detection paths run continuously across every topology B+:

| Mechanism | Watches | Detects | Latency budget |
|---|---|---|---|
| **etcd lease** | matching primary, sequencer primary, market-data primary, RFQ primary, orchestrator-coordinator | Process unable to renew its lease (crash, hang, GC pause, network isolation) | Lease TTL — default 10 s |
| **`/actuator/health` probe** | All Spring-Boot processes (session, audit, admin, the same primaries above as a second signal) | Process up but unhealthy (queue backed up, downstream dependency down) | Configurable; default 2 s poll, 3-strike failure |
| **Parent watchdog** | orchestrator-agent, JVM child processes | Process exited (any exit code), child OS-level | Immediate (SIGCHLD) |

Lease and health probe are complementary: lease catches the "process is gone or hung" case; health probe catches the "process is up but degraded" case. Parent watchdog catches OS-level termination.

### Process-failure recovery actions

Three recovery actions cover all roles:

| Action | When used | Mechanism |
|---|---|---|
| **Restart in-place** | Stateless roles (audit, admin, orchestrator-agent itself, etcd) | orchestrator-agent fork+exec; for the agent itself, parent watchdog or self-respawn |
| **Promote standby** | Stateful primaries with warm standby (matching, sequencer, market-data, RFQ in C/D/E) | T-0081 fenced handoff (matching) or simpler lease-based handoff (sequencer, market-data, RFQ) |
| **Bind cold spare** | session (Topology D only — process is running, FIX acceptor unbound) | Orchestrator signals the cold-spare to bind |

A few roles in Topology B have standbys on the same host; the same primary/standby promotion runs but cross-host failure tolerance is not gained.

## Topology A — Single Process

**One host, one JVM, all layers in-process.**

```
┌───────────────────────────────────────┐
│ host-1                                │
│  ┌─────────────────────────────────┐  │
│  │ MarketApplication (single JVM)  │  │
│  │  - session                      │  │
│  │  - sequencer (in-process)       │  │
│  │  - matching (1 shard)           │  │
│  │  - market-data                  │  │
│  │  - RFQ                          │  │
│  │  - audit                        │  │
│  │  - admin                        │  │
│  └─────────────────────────────────┘  │
└───────────────────────────────────────┘
```

**Host failure.** Host-1 loss = venue down. No HA.

**Process failure.** The single JVM crashing = venue down. There are no separate processes, no standbys. Recovery requires JVM restart with command-log replay (where persistence is enabled — by default it isn't in Topology A). Recovery time is bounded by JVM cold-start, Spring context bootstrap, and command-log replay; on the order of tens of seconds for a small venue.

**Orchestrator role.** None. Topology A runs without the orchestrator — `MarketApplication.main()` directly. The orchestrator's components (per-host agent, coordinator, `InstrumentMigrator`) are not deployed in Topology A.

This is consistent with `architecture.md §2` and is included here only for completeness.

## Topology B — Multi-Process, Single Host

**One host, N JVMs, per-module active/standby via second JVM of each role.**

Canonical layout — six processes, all on `host-1`:

| Process | Role | Notes |
|---|---|---|
| `session-1` | session (active) | QFJ acceptor, all FIX traffic |
| `sequencer-1` | sequencer (active) | Sole writer of durable command log |
| `sequencer-2` | sequencer (standby) | Idle; takes over on lease loss |
| `matching-1` | matching (primary) | All instruments (or shard 1 if shard-config) |
| `matching-2` | matching (standby) | Tails sequencer log; warm |
| `market-data-1` | market-data (primary) | Publishes book deltas |
| `market-data-2` | market-data (standby) | Subscribes same stream; warm |
| `rfq-1` | RFQ engine | Co-located per ADR + architecture.md §2 |
| `audit-1` | audit | Off-critical-path persistence |
| `admin-1` | admin | Admin REST + FIX-admin |
| `orchestrator-agent-1` | per-host agent | Supervises all of the above |
| `orchestrator-coordinator-1` | central coordinator | Sole instance for the venue; on same host |
| `etcd-1` | etcd | Single-node etcd (no quorum) |

**Host failure.** Host-1 loss = venue down. No cross-host failover possible.

**Process failure.** All primaries have warm standbys on the *same host*, so process-level crashes are recoverable but a host failure cascades all of them simultaneously. Per-role behavior:

| Role | Detection | Recovery action | RTO | Cascading effect |
|---|---|---|---|---|
| `session-1` | health probe + parent watchdog | Restart in-place by orchestrator-agent | seconds | All FIX clients disconnect and reconnect — no warm spare in B |
| `sequencer-1` | etcd lease | Promote `sequencer-2` (same host) | < lease TTL (10 s) | Session backpressures briefly; in-flight commands replay from watermark |
| `sequencer-2` | health probe | Restart in-place | seconds | No traffic impact; reduced HA until restored |
| `matching-1` (primary) | etcd lease | T-0081 fenced handoff to `matching-2` | < lease TTL + cut-over (~10–20 s total) | Brief order-flow pause bounded by `performance-targets.md §4.9`; market-data continues |
| `matching-2` (standby) | health probe | Restart in-place; re-tail sequencer log | seconds + replay catch-up | No traffic impact; reduced HA |
| `market-data-1` (primary) | etcd lease | Promote `market-data-2` | < lease TTL | Subscribers may reconnect; book state preserved on standby |
| `market-data-2` (standby) | health probe | Restart in-place; re-subscribe | seconds | Reduced HA |
| `rfq-1` | etcd lease + health probe | Promote `rfq-1` standby (if configured) or restart in-place | seconds | In-flight RFQs may timeout to requesters; new RFQs accepted on recovery |
| `audit-1` | health probe | Restart in-place | seconds | None on critical path — audit events queue in upstream Chronicle Queue and drain on restart |
| `admin-1` | health probe | Restart in-place | seconds | No operator commands during gap; admin REST returns 503 |
| `orchestrator-agent-1` | parent watchdog (systemd-equivalent self-respawn) | Self-respawn | seconds | Cannot supervise local processes during the gap; in-flight orchestrator actions stall |
| `orchestrator-coordinator-1` | parent watchdog | Restart in-place by `orchestrator-agent-1` | seconds | No automated failover actions during the gap — **B's single SPOF in the orchestrator** |
| `etcd-1` | parent watchdog | Restart in-place by `orchestrator-agent-1` | seconds | All lease-dependent failover stops during the gap — **B's other SPOF**; new failovers paused but existing lease holders continue serving |

**Orchestrator role.** Per-host agent supervises all 13 processes. Central coordinator drives the failover protocol (T-0081 fenced handoff for matching; simpler lease-based handoff for sequencer / market-data). Rolling deploys advance one process at a time, primary→standby→upgrade→promote per ADR-026.

**Constraints worth knowing.** Single-node etcd has no quorum — if etcd crashes, all lease-dependent failover stops. That's tolerable for B because the whole topology is a single point of failure anyway. Production-grade Topology B includes etcd auto-restart in `orchestrator-agent-1`'s supervised set.

**Cascading process failures.** Two cases are worth calling out explicitly: (1) `etcd-1` crashing while another primary's lease is about to expire — the primary's renewals fail; on etcd restart the standby may have already acquired (or the primary re-acquires depending on timing). The protocol is safe (CAS on lease key) but observable behavior depends on the race. (2) `orchestrator-coordinator-1` crashing during a deploy — the deploy state lives in etcd, so a restarted coordinator resumes from where the prior one stopped (T-0081 spike validated this for the handoff state machine).

## Topology C — Multi-Host (standard production)

**Two hosts, processes distributed across them, per-module active/standby with cross-host pairing.**

Canonical layout — `host-1` carries the active workload, `host-2` carries standbys plus market-data:

| Process | Host | Role |
|---|---|---|
| `session-1` | host-1 | session (active) |
| `sequencer-1` | host-1 | sequencer (active) |
| `sequencer-2` | host-2 | sequencer (standby) |
| `matching-1` | host-1 | matching (primary) |
| `matching-2` | host-2 | matching (standby) |
| `market-data-1` | host-1 | market-data (primary) |
| `market-data-2` | host-2 | market-data (standby) |
| `rfq-1` | host-1 | RFQ engine |
| `rfq-2` | host-2 | RFQ standby (optional; per Feature 011) |
| `audit-1` | host-2 | audit (off-host from active workload) |
| `admin-1` | host-1 | admin |
| `orchestrator-agent-1` | host-1 | per-host agent |
| `orchestrator-agent-2` | host-2 | per-host agent |
| `orchestrator-coordinator-1` | host-1 | central coordinator |
| `etcd-1`, `etcd-2`, `etcd-3` | one each per host + arbiter | three-node etcd quorum (see below) |

**etcd in Topology C.** Two hosts cannot provide etcd quorum (`n=2` doesn't tolerate any failure). Two options:

- **Run a third etcd node off-venue** (e.g., on a small arbiter VM). Operationally cheap; degrades to "needs arbiter reachable to survive a host loss."
- **Co-locate two etcd nodes on host-1 and one on host-2** (no — this loses the host-failure-tolerance property).
- **Run three-node etcd across host-1 + host-2 + an arbiter**: this is the recommended configuration. The arbiter is a small VM or dedicated host that runs only etcd; it does not run venue processes.

**Host failure (host-1 loss).** Matching standby on host-2 promotes (Feature 012 + ADR-028 cut-over). Sequencer standby on host-2 promotes. Market-data standby on host-2 promotes. Session-layer is on host-1 only — **the session layer goes down with host-1**. Clients reconnect to the cold-spare session that the orchestrator starts on host-2 (Topology D introduces a warm session standby; Topology C does not).

**Host failure (host-2 loss).** No active processes lost; standbys are unavailable until host-2 recovers or the orchestrator re-pairs them on host-1 (which is degraded — all roles on one host, no HA, equivalent to Topology B).

**Process failure.** Recovery semantics are the same as Topology B for primaries with cross-host standbys — but the standby is on the *other* host, so a single process crash does not coincide with the loss of its standby (unlike B where same-host standbys could share a host-level fault):

| Role | Host | Detection | Recovery action | RTO | Cascading effect |
|---|---|---|---|---|---|
| `session-1` | host-1 | health probe + parent watchdog | Restart in-place by `orchestrator-agent-1` | seconds | All FIX clients disconnect and reconnect (no spare in C) |
| `sequencer-1` | host-1 | etcd lease | Promote `sequencer-2` on host-2 | < lease TTL | Session backpressures; in-flight commands replay |
| `sequencer-2` | host-2 | health probe | Restart in-place by `orchestrator-agent-2` | seconds | Reduced HA |
| `matching-1` (primary) | host-1 | etcd lease | T-0081 fenced handoff to `matching-2` on host-2 | < lease TTL + cut-over | Brief order-flow pause; market-data continues |
| `matching-2` (standby) | host-2 | health probe | Restart in-place; re-tail sequencer log | seconds | Reduced HA |
| `market-data-1` (primary) | host-1 | etcd lease | Promote `market-data-2` on host-2 | < lease TTL | Subscribers may reconnect |
| `market-data-2` (standby) | host-2 | health probe | Restart in-place | seconds | Reduced HA |
| `rfq-1` | host-1 | etcd lease + health probe | Promote `rfq-2` on host-2 (if configured) or restart in-place | seconds | In-flight RFQs may timeout |
| `rfq-2` | host-2 | health probe | Restart in-place | seconds | Reduced HA |
| `audit-1` | host-2 | health probe | Restart in-place by `orchestrator-agent-2` | seconds | None on critical path |
| `admin-1` | host-1 | health probe | Restart in-place | seconds | No operator commands during gap |
| `orchestrator-agent-1` | host-1 | parent watchdog | Self-respawn | seconds | Cannot supervise host-1 processes during gap |
| `orchestrator-agent-2` | host-2 | parent watchdog | Self-respawn | seconds | Cannot supervise host-2 processes during gap |
| `orchestrator-coordinator-1` | host-1 | parent watchdog | Restart in-place by `orchestrator-agent-1` | seconds | **C's coordinator SPOF**: no automated cross-host failover during gap. If `orchestrator-coordinator-1` is unhealthy *and* host-1 fails before recovery, no automated promotion happens; operator must intervene |
| `etcd-1` / `-2` / `-3` | host-1 / host-2 / arbiter | etcd built-in quorum | Surviving 2/3 nodes continue serving | seconds | Quorum survives any single etcd loss; 2 simultaneously lost stops failover |

**Orchestrator role.** Two per-host agents, one coordinator on host-1. Coordinator coordinates cross-host failover via the etcd lease. On host-1 loss the coordinator is also lost; **C does not have an automatic coordinator failover** — the operator (or external watchdog) must start a coordinator on host-2 before automated actions resume. Topology D addresses this with a hot standby.

**Session-layer RTO under host-1 loss.** Bounded by (a) detection time (lease TTL, default 10 s), (b) session-layer process startup on host-2 (a few seconds), (c) FIX client reconnect time (varies by client). Order of seconds — meets `performance-targets.md §4.9`'s session-layer < 60 s dev / < 30 s prod targets but does not approach single-digit-second goals; that's Topology D.

**Cascading process failures.** The dangerous combination in C is `orchestrator-coordinator-1` + `etcd-1` + `host-1` near-simultaneously. Coordinator lost → no automatic actions; etcd-1 lost → quorum survives (2/3); host-1 lost shortly after → matching/sequencer/market-data standbys can promote *only if* etcd quorum is intact, but no coordinator means the cut-over is not driven. Operator escalation is required. Topology D's hot-standby coordinator removes this scenario.

## Topology D — Multi-Host with warm session standby (new)

**Three hosts, dedicated etcd quorum, session-layer cold-spare ready to start (still bounded by ADR-024 QFJ FileStore constraint).**

| Process | Host | Role |
|---|---|---|
| `session-1` | host-1 | session (active) |
| `session-2` | host-2 | session (cold-spare — process running, not accepting connections) |
| `sequencer-1` | host-1 | sequencer (active) |
| `sequencer-2` | host-2 | sequencer (standby) |
| `matching-1` | host-1 | matching (primary) |
| `matching-2` | host-2 | matching (standby) |
| `market-data-1` | host-1 | market-data (primary) |
| `market-data-2` | host-2 | market-data (standby) |
| `rfq-1` | host-1 | RFQ engine |
| `rfq-2` | host-2 | RFQ standby |
| `audit-1` | host-2 | audit |
| `admin-1` | host-1 | admin |
| `admin-2` | host-2 | admin (standby) |
| `orchestrator-agent-1` | host-1 | per-host agent |
| `orchestrator-agent-2` | host-2 | per-host agent |
| `orchestrator-agent-3` | host-3 | per-host agent |
| `orchestrator-coordinator-1` | host-1 | central coordinator (active) |
| `orchestrator-coordinator-2` | host-2 | central coordinator (hot standby — tails coordinator state) |
| `etcd-1` | host-1 | etcd |
| `etcd-2` | host-2 | etcd |
| `etcd-3` | host-3 | etcd (full quorum node, not a thin arbiter) |

**What's different from Topology C.**

1. **Three-host etcd quorum** without an off-venue arbiter. Host-3 runs etcd and orchestrator-agent only; it's a small machine. This makes Topology D tolerant of any one host loss without external dependencies.
2. **Cold-spare session process** (`session-2`) on host-2. It is a fully-initialized JVM with the codebase loaded but FIX acceptor not bound. On host-1 loss, the orchestrator binds the acceptor on host-2 in milliseconds — the cold-spare elapsed-time from "host-1 lost" to "session-2 accepting logons" is dominated by detection (lease TTL ~10 s) and acceptor bind (~100 ms). Pre-existing TCP connections still terminate and clients still reconnect — **this is not a warm-handoff session** because QFJ's FileStore is single-writer and its `Application` callback has no session-handoff protocol (ADR-024).
3. **Hot-standby orchestrator coordinator**. Both `orchestrator-coordinator-1` and `-2` tail the coordinator state (which lives in etcd); on host-1 loss, `-2` immediately takes over without needing to rebuild state.

**Host failure (host-1 loss).** Matching, sequencer, market-data, RFQ standbys on host-2 promote. The cold-spare session on host-2 binds its FIX acceptor and starts accepting reconnects. The coordinator standby on host-2 takes over. Total venue RTO: bounded by lease TTL (~10 s) plus the slowest standby's catch-up time. Per `performance-targets.md §4.9` this is in the sub-30 s prod range. Session-layer RTO is identical to Topology C in the sense that clients must reconnect; the difference is operator effort (zero — the orchestrator drives it automatically — vs Topology C where the orchestrator first has to *start* the session process on host-2).

**Host failure (host-2 loss).** Standbys lost; venue continues serving from host-1. Operator should restore host-2 before another failure, or accept reduced HA temporarily.

**Host failure (host-3 loss).** etcd quorum survives (2/3 nodes); host-3 carries no venue traffic; no operational impact.

**Process failure.** Identical to Topology C for the shared roles, with three meaningful differences highlighted in **bold**:

| Role | Host | Detection | Recovery action | RTO | Cascading effect |
|---|---|---|---|---|---|
| `session-1` | host-1 | health probe + parent watchdog | **Bind cold-spare `session-2` on host-2** | < lease TTL + acceptor bind (~100 ms) | Clients reconnect; orchestrator-driven (zero operator effort, materially faster than C) |
| `session-2` | host-2 | health probe (limited — process is running but unbound) | Restart in-place; remains unbound | seconds | Reduced HA (no spare ready until restored) |
| `sequencer-1` | host-1 | etcd lease | Promote `sequencer-2` on host-2 | < lease TTL | Same as C |
| `matching-1` (primary) | host-1 | etcd lease | T-0081 handoff to `matching-2` on host-2 | < lease TTL + cut-over | Same as C |
| `market-data-1` (primary) | host-1 | etcd lease | Promote `market-data-2` on host-2 | < lease TTL | Same as C |
| `rfq-1` | host-1 | etcd lease + health probe | Promote `rfq-2` on host-2 | seconds | Same as C |
| `audit-1` | host-2 | health probe | Restart in-place | seconds | Same as C |
| `admin-1` | host-1 | health probe | **Promote `admin-2` on host-2** | seconds | No operator-command gap (Topology C had one) |
| `admin-2` | host-2 | health probe | Restart in-place | seconds | Reduced HA |
| `orchestrator-agent-1` / `-2` / `-3` | host-1 / -2 / -3 | parent watchdog | Self-respawn | seconds | Local supervision gap on that host |
| `orchestrator-coordinator-1` (active) | host-1 | etcd lease + health probe | **`orchestrator-coordinator-2` on host-2 takes over** | < lease TTL | **No coordinator gap — D's defining improvement over C.** Automated actions continue uninterrupted |
| `orchestrator-coordinator-2` (standby) | host-2 | health probe | Restart in-place | seconds | Reduced coordinator HA |
| `etcd-1` / `-2` / `-3` | host-1 / -2 / -3 | etcd built-in quorum | Surviving 2/3 nodes continue serving | seconds | **No external arbiter dependency** (improvement over C); quorum survives any single etcd loss |

The three improvements over C are all about removing single-points-of-failure in the orchestrator and admin paths:

1. **Cold-spare session** removes the "session process must be cold-started" delay.
2. **Hot-standby coordinator** removes the "automated cross-host failover stops while operator restarts the coordinator" gap.
3. **In-region etcd quorum** removes the dependency on an off-venue arbiter for etcd quorum survival.

**Cascading process failures.** The "all three SPOFs simultaneously" scenario from Topology C no longer applies. The remaining dangerous combination is host-1 + host-2 near-simultaneously, which leaves only host-3 (etcd + agent only, no venue traffic) — venue down. That requires two host losses, not the single host loss C tolerates only marginally.

**When to deploy.** Topology D is the recommended production layout when the operator wants sub-30 s recovery without the cost of cross-region replication. It is the smallest topology that tolerates any single-host failure without external dependencies.

**Cost.** Three hosts (one of which is "small"). Roughly 1.5× Topology C's hardware budget for materially better operational properties.

## Topology E — Multi-region (new)

**Six or more hosts across two regions; one region is active, the other is asymmetric warm-standby. Designed for disaster recovery, not for active-active load distribution.**

```
┌─────────────────────── region-primary ──────────────────────┐
│  host-p1, host-p2, host-p3 (= Topology D)                    │
│                                                              │
│  All active processes here; all client traffic here          │
└──────────────────────────────────────────────────────────────┘
                            │
                            │  (replicated state, lag-bounded)
                            ▼
┌─────────────────────── region-dr ────────────────────────────┐
│  host-d1, host-d2, host-d3 (Topology D layout, idle)         │
│                                                              │
│  All processes running but as standbys to region-primary;    │
│  no FIX traffic accepted, no participant logons              │
└──────────────────────────────────────────────────────────────┘
```

Each region runs a complete Topology D internally. Cross-region replication is one-way (primary → DR) and lag-bounded. The DR region's processes are running but tracking primary; they do not serve traffic.

**Why asymmetric (not active-active).**

- **Cross-region latency** is fundamentally higher than within-region (typically 10–100 ms RTT vs <1 ms). The matching layer's hot path is constrained to within-region.
- **ADR-025** (single-process session layer) precludes active-active session layout; only one session process per venue per active region.
- **Active-active across regions would require a global sequence-number authority** with consensus across regions — a different distributed-systems problem from anything else in this codebase.

Active-active is therefore explicitly **out of scope** for this ADR. If a venue ever needs it, it's a separate design effort that reopens ADR-010 (sequencer single-writer) and ADR-025 (single-process session).

**Cross-region replication.**

- Sequencer log replicates from primary region's `sequencer-1` to DR region's `sequencer-1` via Chronicle Queue tailing over the inter-region link (or a managed replication channel — design decision deferred to feature work).
- Matching standbys in DR tail their region's `sequencer-1` (which is itself tailing primary region's).
- Market-data, RFQ, audit similarly replicate within DR.
- etcd is **not replicated across regions**. Each region has its own three-node quorum. Cross-region coordination uses a separate "global orchestrator coordinator" that watches both regions' etcd clusters.

**Region failover.**

Triggered explicitly by an operator. The orchestrator does not automatically fail over across regions because:

1. Cross-region failover is a human-judgment decision (it has client-facing implications — connection migration, potentially regulatory notifications).
2. Automatic cross-region failover risks split-brain if the network partitions between regions; the operator must decide which region is authoritative.

The orchestrator provides the *mechanism* (operator CLI: `orchestrator failover --region region-dr --reason "primary region datacenter outage"`); the *policy* of when to invoke it is explicitly out of scope and lives in operational runbooks.

**Replication-lag SLO.** DR region's sequencer log lags primary by some bounded amount (target: < 1 s under normal load). If the lag exceeds the configured threshold, the orchestrator alerts. On region failover, the DR region begins serving at the last replicated sequence number; orders submitted to the primary region in the lag window are **lost** unless the inter-region channel carried them through before failure. This is a regulatory/business decision the operator owns.

**Process failure within a region.** Identical to Topology D — each region runs its own Topology D internally. Process-level failures in the primary region recover via the per-role table from Topology D and do *not* trigger region failover. Process failures in the DR region degrade DR's readiness (less of a hot spare) but do not affect primary-region service.

**Process failure scope distinctions in E:**

| Scope | Recovery | Decision-maker |
|---|---|---|
| Single primary-region process crash | Topology D's per-role recovery | Orchestrator (automatic) |
| Single primary-region host loss | Topology D's host-failure recovery | Orchestrator (automatic) |
| Primary-region etcd quorum loss (2/3 etcd nodes simultaneously) | Cross-region failover candidate | **Operator** (manual; orchestrator surfaces the signal but does not act) |
| Primary-region datacenter loss | Cross-region failover | **Operator** (manual) |
| Inter-region replication link loss | DR lags; alerts fire; no failover | Operator monitors; chooses to accept lag or wait for link |

The deliberate manual gate on cross-region failover is a safety property — the orchestrator can detect "primary region is unreachable" but cannot distinguish between (a) the primary region is down and (b) the primary region is up but the DR region is partitioned from it. Without that disambiguation, automatic cross-region failover risks split-brain. The operator's judgment closes that gap.

**Global orchestrator coordinator.** A single coordinator instance globally observes both regions' etcd clusters and serves the cross-region migration / failover API. It is not on the regional hot path. When it crashes, no automatic cross-region actions happen until it restarts — but in-region operations continue normally (driven by each region's own coordinator). The global coordinator is therefore a control-plane SPOF for region-level operations only; it can run as a Topology D coordinator-pair on a small dedicated host pair.

**When to deploy.** When the venue's availability requirement explicitly includes datacenter-loss survival. Most regional exchanges do not have this requirement; some (e.g., post-2008 systemically-important venues) do.

**Cost.** Two complete Topology D deployments + inter-region link + global orchestrator coordinator. Roughly 2× Topology D's hardware budget plus inter-region bandwidth.

## Orchestrator configuration per topology

The orchestrator's deployment manifest (etcd-resident, per ADR-026) declares the topology and the role-to-host bindings:

```yaml
# Example: Topology D manifest (excerpt)
topology: D
region: us-east-prod
hosts:
  - id: host-1
    address: 10.1.0.10
    roles: [session-active, sequencer-active, matching-primary, market-data-primary,
            rfq-active, admin-active, orchestrator-agent, orchestrator-coordinator-active,
            etcd]
  - id: host-2
    address: 10.1.0.11
    roles: [session-cold-spare, sequencer-standby, matching-standby, market-data-standby,
            rfq-standby, admin-standby, audit, orchestrator-agent,
            orchestrator-coordinator-standby, etcd]
  - id: host-3
    address: 10.1.0.12
    roles: [orchestrator-agent, etcd]
```

The orchestrator validates manifests against a topology schema at deploy time; mismatches (e.g., declaring Topology D but only listing two hosts) fail loudly.

**Topology migration is not supported online.** Changing from Topology C to Topology D requires (a) deploying the third host, (b) updating the manifest, (c) the orchestrator notices the new host and provisions the additional standby + etcd node, (d) once stable, switching the active session-process to be paired with a cold-spare. Each of those steps is a separate, observable orchestrator action — not a single "promote topology" command.

## Consequences

### For developers

- The orchestrator's manifest schema must enumerate the role types in the table above. New role types (e.g., a hypothetical "instrument-router" process) require both a code change and a schema update.
- Feature 012's matching failover already aligns with this layout. No code changes needed for B / C.
- Topology D's cold-spare session process needs a new mode: "JVM running, FIX acceptor not bound, ready to bind on signal from the orchestrator." This is a session-layer feature (estimated ~3–5 days of work) and lands as part of the orchestrator integration.
- Topology E's cross-region replication is a substantial new feature. Not scoped here; tracked as a future task triggered by an explicit deployment requirement.

### For operators

- A new venue deploys Topology C unless explicit requirements indicate D or E. Topology B is reserved for low-volume environments where a single-host failure domain is acceptable.
- The orchestrator CLI gains topology-specific commands: `orchestrator deploy --topology D`, `orchestrator failover --region region-dr` (Topology E only), etc.
- Each topology has an associated SLO profile in `performance-targets.md §4.9` for failure-domain RTOs.

### For SLO measurement

- `performance-targets.md §4.9` already lists RTO budgets per failure type. Those budgets should be re-confirmed against the canonical layouts pinned here.
- T-0076 (failover RTO measurement task) needs to specify which topology its measurements target. Recommend Topology C as the default measurement; T-0076's scope can extend to D once the cold-spare session is implemented.

### For T-0079 / Topology B perf re-measurement

T-0079 measures Topology B's per-process IPC overhead. That measurement is unchanged by this ADR — it just now points at a canonical Topology B layout instead of "some multi-process configuration."

## Rationale

### Why pin layouts rather than leave to operators

Operators *can* deviate, but the orchestrator's runbooks, monitoring dashboards, failover protocols, and SLO measurements need a fixed reference point. Without a canonical layout, every venue invents its own placement scheme and every operational document drifts. Naming the canonical layouts is cheap; the cost of *not* naming them compounds over years.

### Why Topology D is new

The architecture doc's existing Topology C documents two-host deployment with no explicit handling of the orchestrator-coordinator's single-point-of-failure problem and no etcd quorum story (relies on an off-host arbiter). For a venue that wants single-host-loss survival without external dependencies, those gaps are real. Topology D adds the third host (mostly carrying etcd + agent) at modest cost.

### Why Topology E is asymmetric (DR, not active-active)

Active-active across regions is a different distributed-systems problem from anything else in the codebase. It would require:

- A global sequence-number authority with cross-region consensus (re-opens ADR-010).
- Active-active session-layer (re-opens ADR-025).
- A different network topology for participant connections (typically GSLB / DNS round-robin / anycast).
- Conflict-resolution semantics for orders received in both regions during a partition.

The venue's design has chosen a different point on the CAP triangle (consistency over partition-tolerance for the matching layer). Active-active would force a different choice. That's a strategic decision deferred until there's a concrete deployment requirement that justifies it.

Topology E gives DR coverage without forcing that choice.

### Why the orchestrator-coordinator is a single point of failure in C

It is — that's the trade-off accepted in Topology C. The coordinator is in the control plane, not the data plane, so its loss does not stop trading immediately. But it does stop *automated failover* of other roles. In Topology C, that means a host-1 loss requires operator intervention to bring the coordinator (and the session-layer cold-spare) back on host-2.

Topology D fixes this with a hot-standby coordinator. Operators who want C-level cost but with auto-coordinator-failover can deploy the orchestrator-coordinator on an off-venue arbiter VM (same machine as the off-venue etcd arbiter). The ADR doesn't make this canonical because at that point the operator is essentially building Topology D anyway, just with the third host elsewhere.

### Why no Topology F (e.g., active-active across regions)

Out of scope per the rationale above. If a venue ever needs it, this ADR is the natural place to extend; a Topology F section can be added with its own constraints and rationale.

## Open questions deferred to feature design

These are concrete and will surface in the orchestrator's feature folder (`docs/system-design/features/NNN-production-orchestration/`):

1. **Network topology assumptions.** L2 vs L3, single switch vs leaf-spine, SR-IOV vs standard NICs, MTU. Affects Aeron configuration and latency budgets.
2. **etcd version and tuning per topology.** Lease TTLs, heartbeat intervals, quorum-read defaults.
3. **Inter-region replication transport for Topology E.** Aeron over WAN? Chronicle Queue replication? Managed service?
4. **Cold-spare session-process resource footprint.** A JVM running with FIX acceptor unbound but the rest of the venue's Spring context warm has some non-trivial memory cost. Worth measuring; if it's too expensive, the cold-spare can be a fully-cold process started on demand instead.
5. **DR region's "warm" definition.** How far behind the primary can DR be before the orchestrator alerts? What's the failover budget if DR is N seconds behind?
6. **Single-region multi-AZ topologies** (e.g., a Topology D variant that spreads across availability zones in a cloud region rather than discrete physical hosts). Cloud-native deployment is out of scope per ADR-026's bare-metal-colo assumption, but if cloud becomes in scope this is the variant that's most likely to be needed.

## Related

- `architecture.md §2` — original definitions of Topology A / B / C, now extended by this ADR.
- ADR 010 — sequencer single-writer. Constrains active-active deployment options.
- ADR 024 — defer Artio migration. HA-topology axis is one re-open trigger; Topology D's session-layer cold-spare is the current ceiling on session RTO until Artio is adopted.
- ADR 025 — single-process session layer. Enforces "one active session process per region."
- ADR 026 — production orchestration. Establishes the orchestrator that enacts these topologies.
- ADR 028 — instrument migration. The execution path that the failover policy invokes per host-loss.
- Feature 012 — matching-layer failover. Per-module active-standby pattern reused across topologies.
- Feature 013 — market-data HA. Same pattern for market-data.
- Feature 014 — session-layer recovery. Defines the cold-spare → bind → accept-reconnects sequence.
- T-0076 — failover RTO measurement. Measures the timings codified per topology here.
- T-0079 — Topology B perf re-measurement. Uses Topology B's canonical layout pinned here.
- T-0080 — production orchestration umbrella. ADR-027 lands as one of its deliverables.
