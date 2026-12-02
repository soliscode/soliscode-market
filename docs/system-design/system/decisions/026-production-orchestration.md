# Decision 026 — Production orchestration: single-layer venue-specific custom orchestrator

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the promotion of a matching standby by its lease, which is retired (step 9, T-0526). Until that merges, this ADR describes the venue as it is.

## Decision

The venue's production deployment is supervised by a **single-layer venue-specific custom orchestrator** — a piece of software the venue owns and maintains, built atop the existing etcd lease (Feature 012) and admin command plane (`AdminCommandRouter` / `MarketStateManager` / `KillSwitchRegistry`). The orchestrator combines two responsibilities that elsewhere live in separate layers:

1. **Process orchestration**: starting / stopping / restarting JVMs on N hosts, multi-machine deploy, service discovery, health monitoring, rolling deploy with verification gates, failure recovery via lease-based promotion.
2. **Venue state machine**: trading-phase awareness, sequence-number-fenced failover, drop-copy / audit watermark coordination, EOD reset sequencing, regulatory audit trail, risk-aware fail-closed.

These are merged into one software artifact so that **venue invariants cannot be bypassed by going around the venue-aware layer directly to the underlying orchestrator**. An operator who tries `nomad job stop matching-primary` while continuous trading is open in a two-layer setup cannot do the equivalent here — there is no underlying orchestrator to bypass.

This ADR explicitly **rejects** Kubernetes, HashiCorp Nomad, Apache Mesos, and the `systemd + Ansible + Consul` hybrid as the production orchestrator. Each rejection has a specific reason recorded below.

The orchestrator is the `market-orchestrator` module already scaffolded in the T-0081 spike (`docs/spikes/T-0081-custom-orchestrator-spike.md`). The protocol primitive it depends on — sequence-number-fenced primary→standby handoff — has been validated; the remaining build is bounded (~8–12 weeks AI-agent-driven) and the work categories are well-scoped.

## Context

### Operational profile

The venue runs on tuned bare-metal / VM colo hardware — the same operational profile as tier-1 trading venues (NYSE Pillar, Nasdaq INET, Cboe BOE). This is set by `performance-targets.md §3` (hardware baselines) and is treated as a non-negotiable constraint of the platform: cloud-native and container-native deployment models are out of scope.

The headline latency budget (`performance-targets.md §4.3`: NewOrder → ER ack p99 < 500 µs on prod hardware) sets the constraint that any orchestrator must satisfy. Specifically:

- The orchestrator must not be on the **FIX → matching → market-data** hot path. Any per-hop overhead (CNI, service-mesh sidecar, proxy) is a non-starter at the p99 budget.
- The orchestrator's own lifecycle operations (start, restart, deploy, fail over) can be slow — that is acceptable. They just cannot intermediate the data plane.

### What the orchestrator must own

These responsibilities are unavoidable in a production multi-host deployment; the ADR pins which software does them, not whether they get done.

| Responsibility | Why it must exist | Current state |
|---|---|---|
| Process supervision (start, restart on crash, graceful stop, signal handling) | A crashed sequencer or matching primary must restart automatically. | Manual / ad-hoc today; nothing yet. |
| Multi-machine deployment (push artifact + config to N hosts, advance through hosts in a deploy) | Topology B / C span 2+ hosts; manual `scp` is not viable for a 24×5 venue. | Nothing yet. |
| Service discovery (session-layer finds matching processes; matching standby finds sequencer) | Spring Boot DI wires endpoints from config; that's a static binding. Dynamic discovery is needed when matching primary fails over to a standby on a different host. | Partial — Feature 012 etcd lease serves this for matching; nothing yet for session-to-matching routing. |
| Health monitoring (probe processes, detect slow / hung, propagate to dependents) | Liveness alone is insufficient — a process that's "up" but with backed-up queues can take down the venue. | Actuator `/health` exists per-process; no aggregation. |
| Rolling deploy (drain old, start new, verify, advance) | Non-stop rolling deploy is an explicit requirement of this platform (per session of 2026-05-12). Without coordinated drain + verify, every deploy is downtime. | Nothing yet. |
| Failover automation (etcd lease loss → standby promotion, coordination of dependent restarts) | The existing lease handles "who is primary" but does not coordinate the operational handshake (drain, fence, replay, promote). | Feature 012 owns the matching-side lease; the operational handshake is undefined. |
| Observability fan-out (logs + metrics from N hosts → one pane of glass) | Per-host stdout / Micrometer endpoints don't aggregate themselves. | Per-process Micrometer + Logback exists; no aggregation pipeline. |
| Secret management (FIX session creds, etcd certs, drop-copy keys) | Hard-coded YAML secrets do not survive an audit. | Nothing yet. |

### Venue-specific operational invariants

Three classes of invariants are unique to a trading venue and not enforceable as first-class actions in a general-purpose orchestrator:

**Hot-side invariants** — must hold during continuous trading; their violation produces regulatory incidents or mis-priced fills:

- No double-primary window for the matching layer during failover or rolling deploy (the protocol validated in T-0081).
- No order-book discontinuity across a primary→standby handoff (drain inbound → flush audit → confirm replay watermark → promote → resume; the standby must replay to the exact fence the old primary stopped at).
- No duplicate trade reports across drop-copy / audit boundaries when a standby promotes (watermark coordination).
- No deploy that bypasses risk gates: if `RiskService` is degraded, the orchestrator must fail-closed (refuse to advance) rather than fail-open.

**Phase invariants** — must hold across the trading day's phase transitions:

- No rolling deploy during continuous-trading hours unless explicitly fenced-out by the protocol (which is the *point* of non-stop deploys — they are allowed *because* they are safe, not waived through).
- EOD reset is an atomic checkpointed sequence (drain → book snapshot → EOD reports → audit dump → log rotate → next-day open); not a cron job racing other admin actions.
- Phase transitions (`STATE_TRANSITION`, kill-switch, halt) propagate to all processes within the SLO from `performance-targets.md §4.8`.

**Audit invariants** — must hold for regulatory compliance:

- Every deploy / failover / phase-transition action has an audit record naming the operator, the preconditions checked, and the post-conditions verified.
- Audit records survive process crashes (they are appended to the same durable command log the matching layer uses).
- Audit records are sequenced — Reg-SCI / MiFID II both expect deterministic ordering of operational events.

A general-purpose orchestrator does not enforce these invariants. They live in scattered pieces of the existing codebase (`MarketStateManager`, `KillSwitchRegistry`, `TradingScheduler`, `AdminCommandRouter`, Feature 012 lease) — but those pieces do not compose into a single guard you can rely on from outside. A two-layer setup (e.g. Nomad supervises processes, a separate venue admin layer owns invariants) gives an operator at least one way to bypass the venue layer by going to Nomad directly. A single-layer venue-specific orchestrator forecloses that path by being the orchestrator.

### What the T-0081 spike established

The load-bearing primitive — sequence-number-fenced primary→standby handoff — was built and validated in `~95 min` / `1,195 LoC`:

- **50 trial handoffs** ran in `3.6 s` end-to-end; max submitter-visible pause `10.84 ms` against a `50 ms` budget (4.6× headroom).
- All four protocol properties hold: exactly-once acceptance across the handoff, strictly monotonic seq-num, sub-50 ms pause, atomic lease+fence transition.
- Three race conditions surfaced and fixed during the spike (TOCTOU on fence supplier, publish-ordering race, Testcontainers Docker hang).
- Twelve hardening edge cases enumerated with per-case effort estimates; total revised build estimate **~8–12 weeks** for production-ready coordinator + agent + venue integration + operational maturity.

This replaces the original paper estimate (~4–8 weeks happy-path + 4–8 weeks hardening = 8–16 weeks) with measured evidence. Spike report: `docs/spikes/T-0081-custom-orchestrator-spike.md`.

## Options considered

Each option scored against the eight decision dimensions: hot-path latency neutrality, lifecycle ops cost, failover automation fidelity, rolling-deploy fidelity, observability story, operational maturity, licence posture, etcd-lease integration.

### Option A — Kubernetes (rejected)

| Dimension | K8s |
|---|---|
| Hot-path latency neutrality | ✗ Default CNI adds 20–100 µs per hop. `hostNetwork: true` workarounds defeat much of K8s's value. |
| Lifecycle ops cost | ✓ Native deployments, ReplicaSets, rolling updates |
| Failover automation fidelity | ✓ Pod restart, ✗ no venue-aware fencing |
| Rolling-deploy fidelity | ✓ Native, ✗ not venue-aware |
| Observability story | ✓ Mature ecosystem |
| Operational maturity | ✓ Mature; lots of operators know it |
| Licence posture | ✓ Apache 2.0 |
| Etcd-lease integration | ✗ K8s has its own etcd; coexisting two etcd clusters is awkward |

**Rejected** because production runs bare-metal colo; K8s is the wrong tool for the latency profile. Even with `hostNetwork: true` and pinned pods, the operational model (declarative YAML, kubelet probes, controller reconciliation) doesn't match how this venue actually deploys.

### Option B — HashiCorp Nomad (`raw_exec`) + Consul (rejected)

| Dimension | Nomad |
|---|---|
| Hot-path latency neutrality | ✓ `raw_exec` runs JVMs directly; orchestrator in control plane only |
| Lifecycle ops cost | ✓ Native rolling deploys, restart policies, multi-region |
| Failover automation fidelity | ✓ Allocation reschedule on node failure; ✗ no venue-aware fencing |
| Rolling-deploy fidelity | ✓ Canary + verify; ✗ not venue-aware |
| Observability story | ✓ Built-in metrics; ecosystem mature |
| Operational maturity | △ Smaller ecosystem than K8s; Cloudflare uses it for similar profile |
| Licence posture | ✗ BSL 1.1 (since 2023) — free for internal use but not OSI-OSS |
| Etcd-lease integration | △ Consul KV is functionally equivalent to etcd but parallel — we'd run both, or migrate the existing matching-lease design from etcd to Consul |

**Rejected** for two reasons:

1. **Venue invariants can't be enforced**. A Nomad-managed venue still needs a second layer to own trading-phase awareness, fenced failover, EOD coordination, regulatory audit. That two-layer setup has the bypass-Nomad-directly problem.
2. **Licence drift risk**. BSL 1.1 is fine *today* — internal venue use is unambiguously permitted — but the precedent (Elasticsearch, MongoDB, Redis, HashiCorp itself) is licence-tightening over time. Building the venue's deployment foundation on software that may relicense further is a real risk for a 10-year-horizon platform. OpenTofu (Terraform fork) is the cautionary tale.

If the venue invariant problem were the only issue, Nomad would still be a reasonable choice with a thin venue layer above it. The licence dimension pushes it out.

### Option C — Apache Mesos + Marathon (rejected)

| Dimension | Mesos |
|---|---|
| Hot-path latency neutrality | ✓ Tasks run as bare processes |
| Lifecycle ops cost | ✓ Native lifecycle |
| Failover automation fidelity | ✓ Native; ✗ not venue-aware |
| Rolling-deploy fidelity | ✓ Native; ✗ not venue-aware |
| Observability story | △ Less ecosystem coverage post-DC/OS |
| Operational maturity | ✗ Declining ecosystem since DC/OS folded |
| Licence posture | ✓ Apache 2.0 |
| Etcd-lease integration | △ Mesos has its own ZooKeeper-based coordination |

**Rejected** because the ecosystem trajectory is wrong. Apache Mesos is technically maintained but the surrounding tooling has hollowed out since Mesosphere / DC/OS folded in 2020. Building on a declining ecosystem creates carry-cost that compounds over time.

### Option D — systemd + Ansible/Salt + Consul (rejected)

| Dimension | systemd + Ansible + Consul |
|---|---|
| Hot-path latency neutrality | ✓ Zero — systemd is `init(8)`, not on any data path |
| Lifecycle ops cost | △ Heavy — every venue-specific behavior needs custom playbook + systemd unit logic |
| Failover automation fidelity | △ Manual playbook coordination; no native cross-machine failover state machine |
| Rolling-deploy fidelity | △ Playbook-driven; "non-stop rolling deploy" requires custom logic to coordinate the drain / fence / promote sequence |
| Observability story | △ Bring-your-own — Prometheus + Loki + Grafana stack to assemble |
| Operational maturity | ✓ Industry standard for tier-1 venues; most ops people know it |
| Licence posture | ✓ Apache 2.0 / GPL throughout |
| Etcd-lease integration | ✓ Consul KV is the discovery layer; etcd stays for matching lease |

**Rejected** because the *failover automation* and *rolling deploy* boxes get checked only by writing a large body of custom playbook code. That custom code is functionally a venue-specific orchestrator — but built in Ansible / Salt instead of Java, with no IDE support, no type system, no unit testability, and no ability to share data structures with the rest of the codebase.

The systemd + Ansible path is the choice if you want to *look* like you picked off-the-shelf software but actually have to build the venue layer anyway. Better to do that build in the same language and tooling as the rest of the venue.

This was a close call. Tier-1 venues run this stack; it works. The reason the venue isn't picking it is **integration cost**: every piece of the venue's existing admin plane (`AdminCommandRouter`, `MarketStateManager`, `KillSwitchRegistry`, Feature 012 lease) would need a corresponding playbook wrapper for the orchestrator to interact with it. That bridge is expensive to build and expensive to keep in sync. Owning the orchestrator in Java means it reads the same admin types directly.

### Option E — Single-layer venue-specific custom orchestrator (chosen)

| Dimension | Custom |
|---|---|
| Hot-path latency neutrality | ✓ Zero — bare JVM processes, host networking, no proxy |
| Lifecycle ops cost | △ All custom; bounded by ~8–12 week initial build (T-0081 evidence) |
| Failover automation fidelity | ✓ Native — sequence-number-fenced handoff validated, owns the drain / replay / promote state machine |
| Rolling-deploy fidelity | ✓ Native non-stop rolling deploy, venue-aware preconditions (refuse during open unless protocol-safe), drop-copy / audit watermark coordination |
| Observability story | △ Build it — Micrometer + Logback already wired per-process, fan-out to Prometheus + Loki to assemble |
| Operational maturity | ✗ Zero — starts cold; carry-cost is real |
| Licence posture | ✓ Owned, no external licence |
| Etcd-lease integration | ✓ Reuses Feature 012 etcd lease directly; no parallel KV store |

**Chosen.** The licence is clean (we own it), the integration with the existing admin plane is direct (it imports the same Java types), the venue-specific invariants are enforced by construction (no bypass-the-layer escape hatch), and the build cost is now measured rather than projected.

The operational-maturity gap is the dominant risk and is addressed below.

## Architectural framing — why one layer and not two

A two-layer design splits this between a generic Layer 1 (Nomad or systemd handling process lifecycle) and a Layer 2 above it (Java code in the existing `market-admin` module owning venue invariants). That has two real advantages: (a) smaller blast radius for orchestrator bugs (a Layer 1 bug doesn't take down the venue logic and vice versa), and (b) clean separation of concerns.

It also has one fatal weakness for a trading venue: **the venue layer can be bypassed**. An operator with shell access to a venue host can:

```
nomad job stop matching-primary        # or: systemctl stop matching
```

…regardless of what Layer 2 thinks the venue's state should be. The bypass might be legitimate (operator believes the venue layer is itself buggy and needs to act manually) or illegitimate (operator under pressure, time-of-day judgment error). Either way, the *invariants Layer 2 was supposed to enforce no longer hold*.

For most software, that's acceptable — operators have agency; tools should not be a straitjacket. For a trading venue, the invariants Layer 2 enforces are *correctness conditions*. A bypassed venue layer during continuous trading produces double-fills, mis-priced trades, or missing audit records — outcomes that translate directly into regulatory incidents and operator-PnL impact.

The single-layer venue-specific orchestrator forecloses the bypass by being the *only* control plane. Operators can still stop processes — they `kill -9` a PID, or pull the power cord. But those actions are unmistakably manual override, not "use the supported tool to bypass the supported safety."

This is the same logic that puts the kill-switch into the matching layer rather than the session layer. The thing that has to fire under pressure is the thing that must not be bypassable.

### Trade-off acknowledged

Smaller blast radius is a real loss. A bug in the single-layer orchestrator can take down both process supervision *and* venue invariants in one stroke. The mitigation is **the orchestrator's failure mode must be "venue is halted"**, not "venue runs without invariants." Concretely: if the orchestrator crashes or loses quorum, the venue stops accepting new business (the existing pre-trade gates already enforce this on lease loss). The orchestrator's failure does not silently degrade safety.

That mitigation requires the lease-loss → trading-halt path to be the orchestrator's primary failure mode by design. It is — Feature 012 already does this for the matching layer's lease, and the single-layer orchestrator builds on that lease.

## Open design questions resolved by this ADR

The seven questions surfaced in T-0080's scoping:

### 1. Single tool vs split — **single tool** (decided here)

The single-layer custom orchestrator owns process supervision + service discovery + deploy + venue state machine + audit. Justified above.

### 2. Licence posture — **OSI-OSS for all third-party components**

The orchestrator code is owned. Third-party dependencies must be OSI-OSS:

- **etcd** (Apache 2.0) for the lease and the state store — already in use, no change.
- **Spring Boot** (Apache 2.0) for the orchestrator's DI / config / actuator — already in use throughout the codebase.
- **Micrometer** (Apache 2.0) for metrics — already in use.

No BSL components anywhere on the orchestration path. Nomad / Vault / Consul are all excluded by this rule.

### 3. Container or not — **bare processes, no containers**

Containers (Podman / runc) add 5–20 µs of cgroup overhead per syscall on the hot path. That overhead is unjustifiable when:

- The deployment model is bare-metal colo (single tenant; isolation arguments don't apply).
- The artifact is a single fat JAR; "immutable image" benefits are achievable via versioned JAR paths + symlinks (the systemd-unit pattern).
- The orchestrator owns process lifecycle directly via `ProcessBuilder` / `ProcessHandle` — adding a container engine in between is an extra failure mode.

If filesystem isolation is needed for compliance or multi-tenant reasons later, this decision can be revisited. Today it isn't.

### 4. Where does the lease live — **etcd (existing)**

Feature 012 already runs etcd for the matching lease. The orchestrator reuses the same etcd cluster for:

- The handoff record (T-0081 protocol).
- Service discovery (per-host agent publishes "I'm serving role X at endpoint Y").
- Configuration (versioned config snapshots, watched by hosts for live updates of non-hot-path knobs).

No Consul. No second KV store. The integration is direct: jetcd is already a managed dependency (`${jetcd.version}` in the root POM) and `EtcdHandoffStore` / `EtcdWorkerReportStore` already exist (T-0081's spike).

### 5. Rolling-deploy granularity — **per-process**

The smallest unit a rolling deploy advances is one OS process. Deploys advance one process at a time:

1. The current target process is in role R (e.g., matching standby).
2. Orchestrator stops the process, gracefully if possible.
3. New version is started in the same role.
4. Process reports ready via Actuator `/health`; orchestrator verifies via the existing `LatencyTaps` budgets (not just liveness).
5. If the process was a standby being upgraded for a primary→standby→upgrade→promote cycle, the orchestrator then triggers the T-0081 handoff protocol to promote it.
6. Repeat with the next process.

Per-host granularity is too coarse — a host typically runs multiple roles, and we want to deploy each role independently. Per-zone is irrelevant for single-region operation.

### 6. Observability sink — **Prometheus pull + Loki + Grafana**

The orchestrator's observability fan-out (separate from the production-data observability):

- **Metrics**: Each process exposes `/actuator/prometheus`. A Prometheus instance (run by the orchestrator) scrapes all process endpoints. Grafana dashboards visualize.
- **Logs**: Per-process Logback writes structured JSON to local files. A local Vector (or fluent-bit) agent forwards to Loki.
- **Traces**: Out of scope for the orchestrator itself. The hot path does not run OpenTelemetry — adding it would consume budget. Operational events (deploy, failover, phase transition) are audit records, not traces.

All three components are OSI-OSS. The choice is conventional, not novel, and matches what most low-latency systems use when they're not on a tier-1 backend.

### 7. Secret management — **file-based with restricted permissions; HSM for production keys**

For the orchestrator's spike-to-MVP phase:

- Configuration secrets (etcd certs, FIX session passwords) live in `0400`-permissioned files under `/etc/market/secrets/`, owned by the venue's service user.
- Distribution is via the orchestrator's deploy pipeline (encrypted at rest in the artifact store; decrypted at deploy time with a host key).

For production:

- Production-grade key material (drop-copy signing keys, regulatory submission keys) lives in an HSM accessed via PKCS#11. The orchestrator does not see plaintext key material.
- This is a separate concern from the orchestrator and tracked elsewhere; the orchestrator just needs to know how to pass HSM credentials through to processes that need them.

Vault is **not** used (BSL). OpenBao (the Apache-2.0 Vault fork) is a future option if file-based secrets become operationally limiting, but the inflection point is not now.

## Consequences

### For developers

- The `market-orchestrator` module already exists (T-0081 spike). Future orchestrator work lands there; no further module creation for the agent / CLI / venue-state-machine integration (they are sub-packages of the same module — single-layer).
- Java types in `market-api` and `market-admin` (e.g. `AdminCommand`, `SimpleAdminCommand`) are imported directly by the orchestrator. Changes to those types must continue to honor backward compatibility, since the orchestrator depends on them.
- The orchestrator must remain a thin layer above the existing contracts — no entanglement with session / matching internals. (Mirrors ADR 025's discipline rule about not adding session-internal state.)
- New venue invariants discovered later get added to the orchestrator, not to `market-app` or scattered admin paths. The orchestrator is the canonical home for "things that must hold across the venue."

### For operators

- One orchestrator, one control plane. To deploy, fail over, halt, kill-switch, or trigger EOD, an operator uses the orchestrator's CLI / REST. There is no `nomad job` / `systemctl` / `kubectl` alternative — those tools are not installed.
- Process lifecycle still works via standard signals (`SIGTERM`, `SIGKILL`); the orchestrator observes process state via `ProcessHandle` / `/actuator/health`. Manual `kill -9` of a process still works as a last resort, and the orchestrator will detect the loss and react.
- Audit records for every operational action survive process crashes. This satisfies the regulatory baseline for Reg-SCI / MiFID II operational records.

### For planned feature work

- **T-0079** (Topology B perf re-measurement) uses a ProcessBuilder harness in tests — does not depend on the production orchestrator's design.
- **T-0076** (failover RTO) requires the orchestrator to be at least partially built — it measures the very state machine the orchestrator implements. The measurement task should not block this ADR.
- **T-0082** (bare-process etcd test harness) is unchanged — provides a real etcd for the orchestrator's own integration tests once the production bindings are validated.
- **ADR-027** (multi-machine topology layout) is the follow-on. It pins which roles run on which hosts in canonical Topology B / C / D / E deployments, given the orchestrator chosen here.
- **Feature 014** (session-layer recovery) — the orchestrator owns the operational drain / restart sequence for the session layer.
- **Future RFS, OCO, Bracket, etc.** — none require orchestrator changes; they integrate at the matching layer.

## Rationale

### Why not just systemd + Ansible like everyone else

Tier-1 venues that pre-date the modern Java ecosystem built their orchestration in Ansible / Chef / SaltStack because those were the only tools available. The cost of that choice for them was a permanent split between "venue logic in Java/C++" and "ops logic in YAML/scripts", with all the brittleness that comes with cross-language type / contract drift.

A modern venue gets to skip that split. We can have one piece of Java code that owns both. The cost is the carry-cost of operational maturity (no community of Java-orchestrator operators to draw from). The benefit is a venue layer with full type safety, IDE support, refactoring, unit tests, and direct imports of the same domain types the matching layer uses.

The benefit looks small in steady state and very large during incident response. When a deploy goes wrong at 3:47 AM EST and the operator needs to understand exactly which preconditions failed, having the answer in Java code that imports `AdminCommand` is dramatically less ambiguous than having it in a 400-line Ansible playbook that wraps a shell script.

### Why now, vs. defer to systemd + Ansible for v1 and rebuild later

Two reasons.

First, **the integration cost compounds**. Every venue invariant added to the codebase between now and a hypothetical future rebuild needs a corresponding Ansible playbook hook. The longer we run on the playbook-based plumbing, the more rewrites future-us inherits. Building the single-layer orchestrator now means every new invariant gets added once, in Java, in the right place.

Second, **the T-0081 spike makes the build cost knowable**. The historical reason teams don't build custom orchestrators is that the build estimate is "quarters to years" and the carry-cost is unbounded. The spike showed both numbers are smaller than the projection — `~8–12 weeks` for the build, and the carry-cost is bounded by the same `market-orchestrator` module's surface area, not the unbounded surface of "Ansible playbooks all over the venue."

### Why the operational-maturity risk is acceptable

Operational maturity is the dominant risk and deserves explicit acknowledgement. A custom orchestrator starts cold on incident-response knowledge: the first time a partition-induced handoff bug fires during continuous trading, nobody has seen it before.

Three mitigations bring the risk into the acceptable range:

1. **The orchestrator's failure mode is "halt the venue."** Not "run with invariants degraded." A bug in the orchestrator surfaces as a venue halt (via the lease-loss → pre-trade-gates path) rather than as silently-wrong fills. Loud failure mode is much easier to incident-respond to than silent degradation.
2. **The single-layer design means every operational action is in code.** A bug in a deploy precondition lives in a Java file that can be `git blame`d, unit-tested, and incrementally fixed. A bug in an Ansible playbook lives in a 400-line YAML that's harder to reason about and harder to test in isolation.
3. **AI-agent-driven incident response is now a real option.** The build estimate halved because agents can write the protocol from a clear specification. The same agents can read incident state, propose fixes, and validate them against unit tests — the operational equivalent. This is not a hypothetical: T-0081 was built end-to-end this way.

If the 3 AM incident still benefits from human judgment (it does), the human operator reading a Java stack trace inside an `AdminCommandRouter` invocation has a meaningfully better debugging experience than reading the corresponding Ansible task output. The maturity gap closes faster than it would for an arbitrary new system.

### Open risk to track

The single largest open risk this ADR accepts is **the orchestrator becoming an attractive nuisance for non-orchestration concerns**. Once it owns audit records, lease state, deploy state, phase transitions — the temptation is to also put rate limiting, risk-aggregate state, halt rules, and so on into it. That path leads to a monolith.

The discipline: **the orchestrator owns operational invariants, not business invariants**. A check is operational if it gates a *deploy or lifecycle action*. A check is business if it gates a *trade*. Business invariants stay in their layer (`PreTradeValidator`, `RiskService`, etc.). The orchestrator can observe them via `AdminCommandRouter` events, but it does not own them.

This rule needs to be enforced via design review on every feature that touches the orchestrator module. Mark it explicitly in the orchestrator's `package-info.java` when the production code lands.

## Related

- ADR 010 — sequencer single-writer design. The orchestrator's fencing token (T-0081 protocol) uses the sequencer's monotonic seq-num.
- ADR 011 — lease management. Feature 012's etcd lease is what the orchestrator builds on.
- ADR 024 — defer QuickFIX/J → Artio migration. Sibling deferral on a different axis; HA-topology was one of the three Artio re-open triggers, and the orchestrator chosen here is what would enact a future HA topology if Artio is ever migrated.
- ADR 025 — single-process session layer. The orchestrator respects this — it does not enable session-layer multi-process; that's a separate decision.
- Feature 012 — matching-layer failover. The protocol the orchestrator coordinates.
- Feature 014 — session-layer recovery. The orchestrator owns the operational drain / restart sequence.
- T-0081 — spike that validated the load-bearing protocol primitive. Build estimate evidence.
- T-0079 — Topology B perf re-measurement. Independent of this ADR (uses test harness, not production orchestrator).
- T-0082 — bare-process etcd test harness. Validates the orchestrator's production etcd bindings.
- ADR 027 (planned) — multi-machine deployment topology. Follow-on to this ADR; pins role-to-host layouts.
