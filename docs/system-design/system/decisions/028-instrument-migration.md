# Decision 028 — Instrument migration: execution in orchestrator, policy in separate components

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the move of an instrument, which is made only while it is not trading, and after a shard is lost (step 8, T-0525). The note below on ADR 041's live move is replaced with it. Until that merges, this ADR describes the venue as it is.

> **Superseded in part by [ADR 041](041-aeron-cluster-matching.md) (2026-10-18, T-0092).** Where a
> shard's matching layer is an Aeron Cluster, the venue carries a move out itself: the source shard
> copies the instrument at a command in its log, the target applies the source's tapped commands
> (not events), and the fence is a command in the source's log, so the cut-over does not use the
> T-0081 handoff. The orchestrator's `InstrumentMigrator` keeps the phases, the record in etcd, Rules
> MIG-3 and MIG-5, the lag-abort rule and the audit, and follows the venue's progress. See ADR 041,
> "Migration".

## Decision

The venue's production orchestrator (per ADR-026) owns the **execution primitive** for moving an instrument's matching state from one matching process to another:

> Safely move instrument X's order book from process A to process B such that no order is lost, no order is double-accepted, and the new primary for X starts accepting at exactly fence + 1 — where fence is the last seq-num process A accepted for X.

This primitive is invoked by **multiple policy components** that decide *when* migration should happen. The policy components are explicitly separate from the orchestrator:

| Policy component | Triggers migration when… | Source of decision |
|---|---|---|
| Failure detector | matching primary loses its etcd lease (the existing Feature 012 path) | Lease state |
| Load balancer / capacity scheduler | per-shard CPU / queue / latency telemetry crosses a configured threshold | Operational telemetry |
| Engine pool manager (T-0017) | an instrument's first order arrives at a venue with sparse-engine activation, or an instrument idles past its eviction window | First-order detection, idle-timeout |
| Operator (manual) | direct `orchestrator migrate INSTRUMENT_X --to SHARD_5` invocation | CLI / REST |

All four route through the same orchestrator-side migration API and share the same execution primitive, audit trail, and observability surface. They differ only in their triggering logic.

This ADR explicitly does **not** apply to RFQ engines. RFQ flows are transient (timed window) — they complete on whichever engine they started on; they are not migrated mid-flow. The orchestrator owns RFQ *engine placement* (where engines run) but not flow-level migration. The orchestrator's `market-orchestrator` module gains a single `InstrumentMigrator` component owning the execution primitive; policy components live in their own packages and depend on `InstrumentMigrator`'s API.

## Context

### Why migration is the orchestrator's load-bearing capability beyond failover

ADR-026 established that the orchestrator owns process supervision and the venue state machine. Most of that work is process-level — start, stop, restart, fail over a *whole* matching shard. But several pending and future features need **instrument-level** state movement, which is materially different:

| Use case | What moves | Source / target relationship | Frequency |
|---|---|---|---|
| Failover (Feature 012, T-0081 protocol) | All instruments on the failed shard | Whole-shard, pre-paired hot standby | Rare (incidents) |
| Sparse-instrument activation (T-0017) | One instrument, cold target | Idle instrument's state lives in snapshot or audit log; cold engine claims it | On demand at first order |
| Sparse-instrument eviction (T-0017) | One instrument, target is "no engine" | Snapshot the book; release the engine slot back to the pool | Periodic (idle timeout) |
| Load-balancing rebalancing | One instrument, warm target on a different shard | Both source and target are running; only X moves | Periodic (operator-scheduled or automated) |
| Operator-triggered migration | One instrument, any target | Same as rebalancing | One-off |

The T-0081 protocol — sequence-number-fenced primary→standby handoff — only handles the *failover* case cleanly because it assumes:

1. The standby is **pre-paired** with the primary.
2. The standby is **already warm** (continuous replication has been running).
3. The standby holds **all** the instruments on the primary, not a subset.

For the other four use cases, none of those assumptions hold. The target shard does not have instrument X's book; it must receive it cold. This is materially harder than primary↔standby handoff and is the load-bearing technical problem this ADR addresses.

### Why split execution from policy

Each of the four policy components is making a different decision:

- **Failover** runs continuously against lease state; decision is "primary lost lease, promote standby."
- **Load balancing** runs periodically against telemetry; decision is "shard 2 is at 80% CPU while shard 5 is at 20%; move some instruments."
- **Sparse activation** runs on the inbound critical path; decision is "first order for instrument X arrived; claim a warm engine."
- **Operator** is human-driven; decision is whatever the operator decides.

These have different cadences, different inputs, different failure modes, and different review processes. Bundling them all into the orchestrator would conflate four independent decision loops into one bloated state machine. They each deserve to own their own decision boundary, in their own component, with their own tests.

The execution primitive, in contrast, is the **same** across all four — same protocol invariants (no double-primary, no double-accept, fenced cut-over), same audit, same observability. Sharing the execution preserves ADR-026's single-layer principle for invariants while letting policy components vary independently.

The pattern mirrors raft / etcd (consensus primitive vs application using consensus), K8s (kubelet vs scheduler), or Kafka (partition reassignment protocol vs the controller that decides reassignments). The shape is the standard one for systems where one piece of code must own invariants and many pieces of code want to trigger work under those invariants.

### The asymmetric migration problem

The migration primitive must handle the **cold-target** case where shard B has no replication for instrument X and must build that state from scratch while shard A continues accepting orders for X. This is qualitatively harder than failover.

A naive synchronous approach — pause A, ship snapshot, target loads, resume on B — produces:

- Submitter-visible pause = (snapshot size / network bandwidth) + (snapshot load time on target).
- For an active instrument with 1 000 resting orders + stop list + auction queue entries, snapshot size is on the order of tens to hundreds of KB. Ship + load is likely 10–50 ms.
- That violates the `performance-targets.md §4.3` p99 budget (5 ms dev / 500 µs prod for the NewOrder ack) — by an order of magnitude on dev hardware and two orders on prod hardware.

So the migration primitive must keep the submitter-visible pause **bounded by the same 50 ms threshold the T-0081 handoff hit**, even when the snapshot is non-trivial. This requires a live-migration design rather than stop-the-world.

The proven pattern (hypervisor live VM migration, online schema migration, Kafka partition reassignment, online index rebuild in RDBMSes) is **incremental shipping + cut-over at a fence**:

1. **Subscribe phase**: target shard subscribes to instrument X's event stream from the source. New events for X (orders, fills, cancels) start being shipped to the target as they happen. The target buffers them but does not yet hold authoritative book state — source is still primary for X.
2. **Initial snapshot phase**: source shard takes a point-in-time snapshot of X's book at a known seq-num S_0, ships it to the target. Source continues accepting; new events past S_0 stream via the subscribe channel.
3. **Catch-up phase**: target loads the snapshot at S_0, then replays buffered events from S_0 through the current head of the subscribe channel. Target reports its current applied seq-num.
4. **Sync phase**: orchestrator polls target's applied seq-num vs source's head; once the gap is below a small threshold (configurable, default ~10 events), proceed.
5. **Cut-over phase**: orchestrator invokes the T-0081 handoff protocol parameterized for instrument X only. Source drains X (refuses new orders for X at fence F); target waits to be caught up to F; orchestrator transitions; target becomes primary for X at F+1; routing tables update; source releases X's book state.

Total submitter-visible pause is the cut-over phase only — phases 1-4 run with source still accepting orders normally. Cut-over pause is bounded by the same ~10 ms envelope T-0081 measured for the matching-shard handoff, plus the small `gap < threshold` value chosen in phase 4.

### Snapshot format and replication channel

The orchestrator depends on two artifacts that don't fully exist yet:

- **Per-instrument book snapshot**. The matching layer can today snapshot all its instruments at process shutdown (via the Chronicle Queue command-log replay → matched state). It cannot today snapshot one instrument independently of the others. ADR-028's design phase must address this — likely a per-instrument `BookSnapshotWriter` that serializes the relevant `OrderManager` and `OrderBook` state for instrument X only.
- **Per-instrument event subscription**. The matching layer publishes events through the existing `Transport<MatchingCommand, MatchingEvent>` pipeline. A new replication channel needs to expose those events keyed by instrument-id so the target can subscribe to just X's stream without receiving the whole shard's traffic.

Both are non-trivial extensions of existing surfaces. They are tracked as design deliverables in T-0080's umbrella but their detailed designs live elsewhere (likely a feature folder under `docs/system-design/features/NNN-instrument-migration/`).

### Subscribe-channel hot-path neutrality rule

The subscribe channel **must be publish-and-forget from the matching thread's perspective**. A naive implementation that publishes synchronously from the matching thread to the target shard would back-pressure the source's hot path whenever the target shard is slower than the source — which is exactly what happens during a cold-target migration. That back-pressure would violate ADR-026's hot-path neutrality.

The required pattern:

- The matching thread writes its events to its primary event log (Chronicle Queue / Aeron) as it does today. Hot path is unchanged.
- A **separate subscribe-forwarder thread** tails the primary event log filtered by `instrumentId` and republishes matching events for the migrating instrument(s) to the subscribe channel.
- The forwarder is decoupled from the matching thread. If the forwarder lags beyond a configured threshold (`migration.subscribe-forwarder-lag-events`, default `10 000`), the **migration is aborted** via `InstrumentMigrator.cancel(handle)`. The matching thread is never blocked.
- An aborted migration leaves the source shard as the authoritative owner of the instrument; an audit record names the lag-induced abort and the operator can retry once the target shard catches up.

This makes the orchestrator's worst-case impact on the matching thread during migration **zero**: the matching thread writes to its log as it always does; the forwarder runs on a different thread; if the forwarder can't keep up, the *migration* is aborted, not the *trading*. Surfaced by the F-036 design review (`docs/system-design/features/036-production-orchestration/design.md §10.2`).

**Drain mechanism is also a single volatile read.** When the source enters the DRAINING phase, the matching thread's per-instrument acceptance check becomes a single `volatile` read of a per-instrument `drainingPastFence` flag (set by the cut-over coordinator thread via an atomic write before the fence is published). Reads cost one memory barrier on the matching thread; there is no lock acquisition, no cross-thread coordination, and no etcd access on the per-order path. Matches the volatile-swap pattern used by the session-dispatch routing-map update (`docs/tech-design/modules/market-session.md §5.11`).

**Order routing during migration (closes Open Question 8 below).** Session-layer routing uses a volatile `AtomicReference<int[]>`/`ImmutableMap` of `instrumentId → shard` updated by an atomic immutable-snapshot swap at cut-over completion. The session dispatch path reads the reference once per command (zero etcd I/O). Between cut-over advance and the routing-map swap, an in-flight command may reach the source shard; the source rejects it because the fence has passed; the session layer treats this as a transient rejection and re-dispatches against the post-swap map. The fence guarantees safety; the volatile swap guarantees performance.

### What we are explicitly not doing

- **Migrating RFQ flows mid-window.** RFQ flow lifetime is < 60 s; if the engine fails, the flow fails (timeout to requester) and clients retry. Building flow-level migration for transient state is not worth the complexity.
- **Migrating instrument groups atomically.** Each instrument migrates independently; if a load balancer wants to move ten instruments to a less-loaded shard, it issues ten sequential migrations. The migrations themselves are not transactional across instruments.
- **Migration during halted state.** Instruments in `HALTED` / `SUSPENDED` cannot be migrated. The orchestrator refuses the migration; the operator must resume or wait. Open question: what about `AUCTION` phase? — deferred to feature design.
- **Cross-venue migration.** This is single-venue only. Multi-venue routing is a separate problem.

## Options considered

Three execution approaches were considered for the asymmetric (cold-target) case. The symmetric (failover) case is already handled by the T-0081 protocol and is not in scope here.

### Option A — Stop-the-world per-instrument migration

Pause source's acceptance for X, ship the snapshot, target loads, target resumes.

**Rejected.** Submitter-visible pause is unbounded relative to snapshot size — for a 1 000-resting-order instrument the pause is 10–50 ms, blowing through the `performance-targets.md` budget. Even for sparse instruments (small books) the pause is dominated by network and snapshot-load latency, not by book size. No way to keep p99 within budget while supporting migration of any instrument heavier than a handful of resting orders.

### Option B — Live migration with incremental shipping + cut-over at fence (chosen)

The five-phase protocol described in the context section.

**Chosen.** Submitter-visible pause is bounded by the cut-over phase only (~10 ms), independent of snapshot size. The cost is implementation complexity — the subscribe channel and incremental replication are new infrastructure. Pattern is industry-standard for the same problem in different domains.

### Option C — Distributed shared state (e.g., move the book to an external store)

Run instrument books on a distributed KV / database and let any shard read them.

**Rejected.** Hot-path latency cost is prohibitive — every order match becomes a network round trip to the external store. Existing CLOB design (ADR 003) is single-threaded per instrument with all state in-process precisely to avoid this cost. Moving books out would invalidate the whole platform's latency story.

## Architectural framing — orchestrator API surface for migration

The orchestrator exposes a single migration API consumed by all four policy components:

```java
// Orchestrator-side; conceptual signature
public interface InstrumentMigrator {

    /// Initiates a migration of instrument X from sourceShard to targetShard.
    /// Returns a handle the caller can poll for progress, or block on for
    /// completion. Implementation runs the five-phase live-migration
    /// protocol; throws if preconditions (instrument tradable, target
    /// shard healthy, no migration in flight for X) are not met.
    MigrationHandle migrate(int instrumentId,
                             ShardId source,
                             ShardId target,
                             MigrationReason reason);

    /// Cancels an in-flight migration. Safe at any phase before cut-over;
    /// returns false if cut-over has already started.
    boolean cancel(MigrationHandle handle);

    /// Returns the current migration (if any) for the given instrument.
    Optional<MigrationHandle> currentMigration(int instrumentId);
}

public enum MigrationReason {
    FAILOVER,           // failure detector
    LOAD_BALANCING,     // load balancer
    ACTIVATION,         // engine pool manager (T-0017)
    EVICTION,           // engine pool manager
    OPERATOR            // CLI / REST
}
```

The `MigrationReason` flows into the audit record and the observability metric labels. It does **not** affect the execution protocol — every reason runs through the same five-phase live-migration sequence. This is what keeps invariants enforced uniformly.

Policy components are simple users of this API:

```java
// Failure detector
public class FailoverPolicy {
    private final InstrumentMigrator migrator;
    private final LeaseManager leaseManager;
    // ...
    void onPrimaryLeaseLost(ShardId failedShard, ShardId standbyShard) {
        // Migrate all instruments on the failed shard
        for (int instrumentId : failedShard.instruments()) {
            migrator.migrate(instrumentId, failedShard, standbyShard,
                MigrationReason.FAILOVER);
        }
    }
}

// Load balancer (conceptual)
public class LoadBalancingPolicy {
    private final InstrumentMigrator migrator;
    private final ShardLoadObserver loadObserver;
    // periodic; chooses victims based on load asymmetry
    void rebalanceTick() {
        List<Move> moves = computeMoves(loadObserver.currentLoad());
        for (Move m : moves) {
            migrator.migrate(m.instrumentId(), m.source(), m.target(),
                MigrationReason.LOAD_BALANCING);
        }
    }
}
```

Each policy component is independently developed, tested, and reasoned about. The orchestrator's `InstrumentMigrator` is the choke point through which all migration flows.

## Open design questions deferred to feature design

These are real and will need to be answered in `docs/system-design/features/NNN-instrument-migration/`. The ADR records them so they aren't lost.

1. **Snapshot format.** Binary (SBE) for performance, or text/JSON for debuggability? Same answer as the existing book-snapshot logic (ADR 005 said Chronicle Queue replay; this case is different since it's per-instrument and explicit). Probably SBE with a versioned schema.
2. **Replication channel transport.** Aeron channel parallel to the main matching pipeline, or piggy-back on the existing event log? Trade-off is performance vs. simplicity.
3. **Snapshot trigger.** Does the source shard's `InstrumentProcessor` produce snapshots on demand (potentially pausing the matching thread for tens of µs), or is there a separate snapshot-producer thread reading book state via memory snapshots / persistent data structures?
4. **Audit fence value across multiple instruments.** When failover migrates 50 instruments in a single shard failure, do they each get an independent fence, or one shard-wide fence? Independent is the natural answer but increases audit-record cardinality.
5. **Cancellation semantics.** A migration in progress can be cancelled before cut-over. What happens to the buffered events on the target? Discard. What if the orchestrator itself crashes mid-migration? Recovery logic — probably "next orchestrator instance reads state from etcd, finds in-flight migration, decides to retry or abort based on the phase."
6. **Concurrent migrations of the same instrument.** Disallowed (the API explicitly errors). But what about overlapping migrations of *different* instruments to the same target shard? Allowed; the target shard's accept loop is per-instrument anyway.
7. **Load balancer policy itself.** What signals does it consume, what algorithm does it use? Out of scope for this ADR; it's a separate design that will land alongside the load balancer component.
8. **Order routing during migration.** ~~Session layer routes orders to shards based on a routing table. When instrument X is mid-migration, where does a new order for X go?~~ **Resolved 2026-05-13** by the F-036 independent review (finding G1): volatile-swap of an immutable routing map updated by the cut-over coordinator thread; session dispatch reads via a single volatile-get with zero etcd I/O. See `docs/tech-design/modules/market-session.md §5.11` (routing-map update protocol) and this ADR's "Subscribe-channel hot-path neutrality rule" above for the matching-side drain mechanism. The "what if source is mid-failover during a migration" concurrency question remains — only one migration in flight per instrument is enforced by the migrator (Rule MIG-3); coordinated cross-event sequencing during multi-event scenarios is tracked in F-036 implementation phase 5.

These questions matter for the build but do not change the ADR-grade decision recorded here.

## Consequences

### For developers

- The `market-orchestrator` module gains an `InstrumentMigrator` component owning the execution primitive. New sub-package `com.soliscode.market.orchestrator.migration`.
- New module dependency: `market-orchestrator` now needs to read matching-layer book state (for snapshots). The cleanest path is to define a `BookSnapshotProvider` interface in `market-api` that matching implements; the orchestrator depends only on the API. No layer-isolation violation.
- Each policy component lives in its own module or sub-package:
  - Failover policy: stays in `market-matching` (it's an extension of the existing lease handler) but invokes `InstrumentMigrator` via the API.
  - Load balancer: new sub-package in `market-orchestrator` (it's an orchestrator-side policy).
  - Engine pool manager (T-0017): part of T-0017's design.
  - Operator CLI: part of the orchestrator's CLI surface.
- Matching layer gains per-instrument snapshot/restore capability. This is a non-trivial extension of `OrderManager` and `OrderBook`. Probably ~1–2 weeks of work to land safely with tests.
- Matching layer gains a per-instrument event subscription channel. Currently events flow through one pipeline per shard; selective subscription per-instrument is new. Probably ~1 week of work.

### For operators

- A new CLI command: `orchestrator migrate INSTRUMENT_X --to SHARD_5 --reason "rebalancing high CPU on shard 2"`. Returns a handle; can be polled or blocked on.
- A new dashboard panel: in-flight migrations, per-instrument migration counters, time spent in each phase, cut-over pause distributions.
- An audit record per migration: instrument, source, target, reason, operator (or policy component), start time, cut-over time, completion time, fence value, any errors.

### For planned feature work

- **T-0017 (sparse instruments)** integrates here. Its activation and eviction logic become the engine pool manager policy component; the actual move uses `InstrumentMigrator`.
- **T-0076 (failover RTO)** measurement timing changes: the failure detector triggers N migrations (one per instrument on the failed shard), not a single shard-promotion. Measurement should capture both the time to first instrument resumed and the time to all instruments resumed.
- **T-0079 (Topology B perf re-measurement)** is unaffected — migration is not on the steady-state hot path.
- **Future load-balancing feature** is now well-scoped: build the policy component, it's a clear set of telemetry inputs → decision → orchestrator calls.

### For the existing T-0081 protocol

The T-0081 sequence-number-fenced handoff protocol is **subsumed** by the migration protocol's cut-over phase. The cut-over of a migration with `MigrationReason.FAILOVER` and target = pre-paired standby reduces to exactly the T-0081 protocol (no subscribe/snapshot phases needed because replication is already running). The other migration reasons additionally use the subscribe/snapshot phases.

This is the right hierarchy: T-0081 validated the cut-over, and ADR-028 builds the surrounding live-migration phases. The protocol that runs in steady-state failover is unchanged.

## Related

- ADR 003 — matching engine design. In-process CLOB. Migration must preserve this property — the book runs in-process on the target shard exactly as it ran on the source.
- ADR 005 — persistence and recovery. Existing whole-shard snapshot logic; per-instrument snapshot is a parallel addition, not a replacement.
- ADR 011 — lease management. Failover policy uses the lease; migration uses the orchestrator API.
- ADR 026 — production orchestration. Establishes single-layer custom orchestrator; this ADR pins one of its load-bearing capabilities.
- Feature 012 — matching-layer failover. Provides the lease; the new failover policy component will be its operational client.
- T-0017 — sparse instruments and on-demand engine pool. Uses migration for activation / eviction.
- T-0081 — custom orchestrator spike. Validated the cut-over primitive that migration reuses.
- T-0080 — production orchestration umbrella task. ADR-028 lands here as a deliverable alongside ADR-026 and ADR-027.
