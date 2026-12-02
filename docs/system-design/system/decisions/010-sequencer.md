# Decision 010 — Sequencer Layer

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the sequencer and the command log of Topologies B and C, which are retired (step 9, T-0526). Until that merges, this ADR describes the venue as it is.

> **Superseded in part by [ADR 041](041-aeron-cluster-matching.md) (2026-10-17).** In the topologies
> that run a matching shard as an Aeron Cluster, the cluster log is the shard's single command order
> and journal: the separate sequencer process, and this ADR's rejection of a consensus-based log, no
> longer apply there. The principle stands: one order for every input to a shard, written once,
> which every replica applies.

## Decision

A dedicated **Sequencer** process sits between the session layer and the matching layer. It is the sole writer of the durable command log and the single authority on command ordering.

The matching layer becomes a pure log consumer: it tails the sequencer's log rather than owning its own command log. Both the active matching process and any warm standby tail the same log independently.

## Consequences

- **Command ordering**: every `MatchingCommand` is assigned a monotonically increasing sequence number by the sequencer before being written to the log. Sequence numbers are unique, gap-free, and globally ordered within a matching shard.
- **Command log ownership**: the durable command log is owned by the sequencer process (Topology B/C), not the matching layer. The matching layer holds no write path to the command log; it only reads.
- **Warm standby for zero-downtime updates**: a standby matching process continuously tails the sequencer's log and applies commands, staying within a bounded number of sequences of the primary. On planned or unplanned handoff, the standby applies any remaining entries and becomes primary with no gap in the sequence — no separate replication protocol is required.
- **Handoff protocol**: the sequencer is not involved in routing. Both primary and standby tail the same log; which one is "primary" (i.e., routes events back to session SPSC queues) is determined by a lease. On handoff, the old primary releases its lease at sequence N, the standby acquires the lease and starts producing events from N+1.
- **Natural buffering**: during handoff, new commands continue to accumulate in the sequencer's log. The new primary catches up from its current position without any session-visible back-pressure beyond normal queue depth.
- **Sequencer as SPOF mitigation**: the sequencer itself may have an active-passive standby. Because the sequencer has no order book state — only a monotonic counter and a log — its failover is simpler and faster than matching-layer failover. On sequencer restart, the new instance reads the `seqNo` field of the last Chronicle Queue entry (the log tail) to determine the authoritative last-assigned sequence number, and resumes from there. **Write order invariant:** the sequencer always appends to the Chronicle Queue before updating `SequenceNumberStore`; this guarantees the log tail is always ≥ the stored value, making the log tail safe to use as the sole restart source. `SequenceNumberStore` is updated after each successful append as a fast-startup cache and consistency sentinel. `SequenceNumberStore` uses page-cache-only writes (no fsync per write); on machine crash it may be stale, but the startup log-tail read is always authoritative. See [sequencer/overview.md §5](../../components/sequencer/overview.md) for the file format, flush policy, and full RPO breakdown.
- **Fencing-on-write invariant (Topology B/C):** `SequencerProcessor` verifies its etcd lease is still valid (current revision has not been superseded) before each `appender.writeDocument()` call. If the lease check fails, the sequencer terminates immediately without writing. This is the only mechanism that prevents a paused former-primary from writing duplicate sequence numbers after a new sequencer primary has acquired the lease. Without this check, a formerly-paused process that resumes could write command N again; because the standby may not yet have applied command N, the duplicate reaches the matching layer and bypasses the idempotency guard (P-02). Controlled by `market.sequencer.lease-check-on-write` (default `true`; set `false` only in non-production single-node environments).
- **Single-process topology**: in Topology A the sequencer is embedded in-process as a trivial counter with no separate thread and no durable log. The `InProcessTransport` passes `MatchingCommand` references directly; no encoding or log write occurs.
- **New Maven module**: `market-sequencer` — annotation-free; depends only on `market-api` and `market-transport`.

## Rationale

The two hardest problems in zero-downtime matching-layer updates are:

1. **Fencing** — preventing the old primary from emitting events after the standby takes over. With a shared sequencer log, fencing is resolved by lease handoff at a known sequence number, with no direct coordination between the two matching processes.
2. **Warm standby without a separate replication protocol** — because the sequencer log is the total order of commands, any process that tails it produces identical order book state. There is no need for matching-layer-level replication; the log is the replica.

Additionally, extracting command-log ownership from the matching layer gives a clean separation of responsibilities: the sequencer is concerned with ordering and durability; the matching layer is concerned purely with execution.

The sequencer is intentionally minimal and schema-agnostic — it treats every command payload as an opaque byte blob. It reads nothing from the payload; it only prepends a sequence number and appends the frame to the log. This makes the sequencer fully tolerant of changes to the `MatchingCommand` schema: adding, removing, or reordering fields requires no change to the sequencer.

Shard routing (directing a command to the correct sequencer instance) is performed by the session layer's `SessionDispatcher`, which already knows the target instrument and maps it to the correct sequencer endpoint at startup from config. By the time a command reaches a sequencer, it is already on the correct shard.

### Alternatives Considered

- **Active-passive matching with direct state replication**: requires synchronous acknowledgement from the standby before the primary can respond, adding latency on every order. Rejected.
- **Keeping the command log in the matching layer and adding a replication channel**: requires a separate replication protocol between primary and standby. The sequencer log eliminates this entirely.
- **Consensus-based log (Raft/Paxos)**: significantly higher complexity. The sequencer is single-threaded and single-primary by design; a simple active-passive failover is sufficient and far simpler.
- **Outbound event router (symmetric with the sequencer on the inbound side)**: placing a router between the matching layer and session layer would let both primary and standby pre-connect and eliminate promotion-time setup, but it adds a permanent extra hop to every fill notification, cancel ack, and new ack — the most latency-sensitive path in the system (NFR N-01). Unlike the sequencer, it provides no durability or ordering benefit to justify the overhead. Rejected in favour of pre-establishing outbound connections at standby startup: the standby connects to all session layer endpoints when it starts, so promotion-time setup delay is zero and the hot path is unaffected.

## Implementation

- Sequencer process: `market-sequencer` module; single `SequencerProcessor` thread per shard
- Inbound: `MpscArrayQueue` (one per session thread posting commands); same as current matching-layer inbound
- Log: Chronicle Queue — sequencer appends `SequencedCommand` (original command fields + sequence number) to a memory-mapped log segment
- Matching layer inbound: `SequencerLogTransport` — a `Transport` implementation that wraps a Chronicle Queue tailer; both primary and standby instantiate one independently
- Lease: governed by `LeaseManager` interface; `InMemoryLeaseManager` in Topology A, `EtcdLeaseManager` (etcd TTL lease + revision fencing token) in Topology B/C; see [011-lease-management.md](011-lease-management.md)
- See [../../components/sequencer/overview.md](../../components/sequencer/overview.md) for component breakdown.
