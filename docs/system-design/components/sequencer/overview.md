# Sequencer (market-sequencer) — Overview

> Responsibilities, boundaries, and interfaces for the Sequencer.

---

## 1. Responsibility

Sole authority on command ordering and durable command log ownership. Single-threaded per matching shard. No business logic — purely ordering, durability, and routing.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| `SequencedCommand` log | Durable Chronicle Queue log of sequenced commands; tailed by matching layer (both primary and standby) |
| `SequencerLogTransport` | `Transport` implementation used by the matching layer to tail the sequencer log |
| Sequence number assignment | Assigns a monotonically increasing sequence number to each command |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| Inbound MPSC queue | Session layer | Receives `MatchingCommand`s from the session layer |

## 3. Boundaries

- **Owns:** Command ordering, monotonic sequence number assignment, durable command log (Chronicle Queue), `SequenceNumberStore`
- **Does not own:** Command payload inspection (schema-agnostic; bytes copied verbatim), shard routing (done by session layer's `SessionDispatcher` at send time), event routing back to session threads, matching-layer handoff protocol (not involved in lease acquisition or transfer), in-memory command buffering beyond the log

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `SequencerProcessor` | Single-threaded event loop; drains inbound MPSC queue; assigns sequence numbers; appends to log |
| `SequencerLogWriter` | Wraps Chronicle Queue appender; writes `SequencedCommand` frames (header + original payload) |
| `SequencerLogTransport` | `Transport` implementation used by the matching layer to tail the sequencer log; both primary and standby instantiate one independently |
| `SequenceNumberStore` | Persists last-assigned sequence number to a metadata file; read on restart to resume from the correct position |

## 5. Key Invariants

- The sequencer does not inspect the command payload; command bytes are copied verbatim into the log frame; no field is read or interpreted; changes to the `MatchingCommand` schema require no change to the sequencer
- In Topology A: embedded in-process; acts as a trivial counter with no separate thread and no durable log; `InProcessTransport` passes command references directly
- In Topology B/C: runs as a dedicated process; the log is the sole durable record of commands in arrival order
- The sequencer does not buffer commands in memory beyond the log — the log itself is the buffer during handoff
- **Fencing-on-write invariant (Topology B/C):** Before each `appender.writeDocument()` call, `SequencerProcessor` must verify that its etcd lease is still valid (revision has not been superseded). If the lease check fails, the sequencer must stop appending immediately and terminate. This prevents a paused former-primary sequencer from writing duplicate sequence numbers after a new primary has acquired the lease. A process that cannot verify its lease must not write. This invariant is the sole guarantee against split-brain writes to the command log. If `market.sequencer.lease-check-on-write=false`, this check is skipped — this setting must only be used in non-production environments where split-brain is not a concern (e.g. single-node Topology B development).

### Handoff Protocol (Topology B/C)

The sequencer is not involved in routing decisions. Both the active matching process and the standby tail `SequencerLogTransport` continuously. Which process is "active" (routes events to session SPSC queues) is determined by an external lease:

1. Operator (or watchdog) signals handoff at sequence N
2. Active matching process applies commands through N, releases lease, stops producing events
3. Standby matching process acquires lease, begins producing events from N+1
4. Old process restarts (after update) and resumes as standby from its log position

The sequencer continues appending during the entire handoff; there is no pause in command acceptance from the session layer's perspective beyond normal queue depth.

### Sequencer HA (Topology B/C)

If the sequencer process itself fails, its active-passive standby:
1. Reads the `seqNo` field of the last Chronicle Queue entry to find the authoritative last-assigned sequence number N (the log tail is always the definitive source)
2. Reads `SequenceNumberStore` as a consistency check — if `store > log_tail`, a partial failure occurred (store was written but log append did not complete); log WARN and use the log-tail value
3. Resumes appending from N+1
4. Matching processes resume tailing from their last confirmed position

**Write order invariant:** `SequencerLogWriter` appends to Chronicle Queue **before** `SequenceNumberStore` is updated. This guarantees the store can never lead the log, making the log tail safe to trust unconditionally as the restart position.

**`SequenceNumberStore` file format:** a single fixed-size binary record — one 8-byte big-endian `long` holding the last-assigned sequence number, written at a fixed offset (byte 0) in a dedicated metadata file (path: `${market.persistence.command-log-dir}/seqno.bin`). The record is overwritten in-place on every append; no rotation, no multi-record history.

**`SequenceNumberStore` flush policy:** `FileChannel.force(false)` (data-only fsync, no metadata sync) is **not** called after each write. The store uses page-cache-only writes for the same reason as Chronicle Queue: calling `force()` on every command append would add a full fsync to the sequencer hot path, violating NFR N-01. The consequence is that on a machine crash the store may reflect a sequence number up to one page-cache flush interval (≤30s) behind the last successful log append. This is safe because the log tail is always authoritative (see write order invariant above): the startup logic reads the log tail first and uses it as the definitive restart position; the store is only consulted as a fast-path sanity check. A stale store on restart means only a slightly slower tail scan — no data loss and no duplicate sequence numbers.

**Fsync policy and RPO (Chronicle Queue command log):** Chronicle Queue uses page-cache-only writes. On a process crash the page-cache is intact; on a machine crash (kernel panic, power loss) up to one OS page-cache flush interval (≤30s) of writes may be lost. This is accepted risk R-006. Operators requiring hardware-crash durability should configure synchronous OS writes or persistent memory.

**RPO summary:**

| Crash type | Command log (Chronicle Queue) | SequenceNumberStore | Net effect |
|------------|-------------------------------|---------------------|------------|
| Process crash | Zero loss (page-cache survives) | Zero loss (page-cache survives) | Clean restart from exact log tail |
| Machine crash | ≤30s of commands lost (R-006) | Store may be stale | Restart from log tail (always safe); store staleness adds no additional RPO |

Because the sequencer has no order book state, failover is fast and straightforward.

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types and interfaces |
| `market-transport` | Compile | `SequencerLogTransport` implementation; sole exception to the rule that components depend only on `market-api` |
| Chronicle Queue | Runtime | Durable command log |

---

**Key Classes:**

| Class | Package |
|-------|---------|
| `SequencerProcessor` | `com.soliscode.market.sequencer` |
| `SequencerLogWriter` | `com.soliscode.market.sequencer` |
| `SequencerLogTransport` | `com.soliscode.market.transport` |
| `SequenceNumberStore` | `com.soliscode.market.sequencer` |

**Module Dependencies:** `market-sequencer` depends on `market-api` and `market-transport` only. It has no dependency on `market-session`, `market-matching`, or any Spring annotation. All Spring wiring is in `market-app`.
