# Decision 005 — Persistence and Recovery

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the command log, event log and snapshots of Topologies B and C and the warm standby, which are retired (step 9, T-0526), and the order-context log, which goes (step 3, T-0513). Until that merges, this ADR describes the venue as it is.

## Decision

Persistence is active only in multi-process topologies (Topology B and C). The single-process topology is fully in-memory. Both recovery scopes require full correctness: the matching layer and the session layer both reconstruct their state completely on restart.

Mechanism: the sequencer owns a durable command log; the matching layer owns a durable event log and periodic order book snapshots.

## Consequences

- **Command log ownership:** the sequencer is the sole writer of the durable command log. It appends every `SequencedCommand` (original command fields + assigned sequence number) before the matching layer receives it. The matching layer reads from this log via `SequencerLogTransport`; it does not write to it.
- **Matching layer (full correctness):** the matching layer reads commands from the sequencer log, applies them, and appends every produced event to the event log. On restart, the latest snapshot is loaded and commands are replayed from the sequencer log starting at the snapshot's recorded sequence position. The book is exactly reconstructed.
- **Sequencer recovery:** the sequencer always writes to the Chronicle Queue log **before** updating `SequenceNumberStore` (WAL ordering). On restart, the sequencer reads the `seqNo` field of the last appended Chronicle Queue entry as the authoritative last-assigned sequence number N, and resumes from N+1. `SequenceNumberStore` is a cache used as a consistency check: if the store value exceeds the log-tail value, a prior partial failure occurred — log WARN and use the log-tail value. Because the log is durable for process crashes (page-cache survives), no commands are lost on a normal process restart. Machine-crash RPO is bounded by the OS page-cache flush interval (accepted risk R-006).
- **Session layer (full correctness, P-08):** the order-context store is persisted as a Chronicle Queue append log. On restart, the store is fully rebuilt by replaying the log from the beginning — partial recovery is not acceptable, because an incomplete store would break clOrdId uniqueness checks, pendingReplace tracking, and CoD cancel accounting. After the store is rebuilt, the session layer reads the matching layer's event log from its last-known watermark position and processes all `MatchingEvent`s that arrived during the outage; the resulting `ExecutionReport` messages are stored in the QFJ message store so reconnecting clients can retrieve fills via `ResendRequest`. Logon requests are gated until both replay steps complete.
- **Idempotency:** every command carries a monotonic sequence number assigned by the sequencer. The matching layer tracks the last-applied sequence number and skips already-applied commands on replay.
- **Warm standby (Topology B/C):** the standby matching process tails the same sequencer log continuously. Because the sequencer log is the total order of all commands, no separate replication protocol is needed — the standby's order book state is identical to the primary's up to its current tail position.
- **Log retention:** after a snapshot is confirmed valid, sequencer log segments whose end position precedes the snapshot position are eligible for deletion. The audit/event log has an independent configurable retention period.
- **Recovery time:** a snapshot bounds worst-case replay time independent of log age. The session layer gates new logon requests until the matching layer signals recovery is complete.
- Topology A adds no persistence dependency; adding a persistence dependency there would increase complexity with no benefit.

## Rationale

Moving command log ownership to the sequencer cleanly separates ordering (sequencer's concern) from execution (matching layer's concern). It also eliminates the need for a separate replication protocol in Topology B/C: the sequencer log is simultaneously the durable record, the recovery source, and the replication channel for the standby. Matching correctness is non-negotiable — the order book must be exactly right after recovery. Session layer correctness is equally non-negotiable: an incomplete OrderContextStore would cause the session layer to accept duplicate clOrdIds, misfire pendingReplace guards, and under-count CoD cancels. Both layers must fully reconstruct before accepting new traffic.

## Implementation

- Command log (sequencer-owned) and event log (matching-owned): Chronicle Queue (memory-mapped persisted ring buffer)
- Command log files co-located with the sequencer process; event log files co-located with the matching process
- Snapshot files: one per instrument, named with instrument identity and sequencer log position
- Matching layer inbound in Topology B/C: `SequencerLogTransport` — Chronicle Queue tailer; both primary and standby instantiate independently
- See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for Chronicle Queue usage patterns.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class names.
- See [010-sequencer.md](010-sequencer.md) for the sequencer design decision.
