# High Availability — Recovery Patterns

## The Recovery Problem

After a failure, the system must reconstruct its state and resume serving. The recovery pattern determines:
- How much state is lost (RPO)
- How long recovery takes (RTO)
- How complex the recovery code is (operational risk)

---

## Pattern 1: Write-Ahead Log (WAL)

The most fundamental recovery pattern. Every state change is written to a durable log *before* being applied.

```
Client request
  → Write to log (durable, sequential)
  → Apply to in-memory state
  → Acknowledge to client
```

### How Recovery Works

1. On startup, read the log from the beginning (or from a checkpoint).
2. Re-apply each entry to rebuild in-memory state.
3. State after replay is identical to state before crash.

### Properties

| Property | Value |
|----------|-------|
| RPO | Zero (every acknowledged operation is in the log) |
| RTO | Proportional to log size (mitigated by snapshots) |
| Complexity | Low — replay is deterministic if the log captures all inputs |
| Disk I/O | Sequential writes (fast). One write per operation on the critical path. |

### Key Design Decisions

**Synchronous vs. buffered writes:**

| Mode | Durability | Latency | When to Use |
|------|-----------|---------|-------------|
| `fsync` per entry | Guaranteed durable | 50-200µs per write (SSD) | Financial transactions, command logs |
| `fsync` per batch | Durable within batch window | Amortized, lower per-entry | High-throughput systems tolerating batch-window loss |
| OS page cache only | Durable on clean shutdown, lost on crash | Microseconds | Development/testing only |

**Log entry format:**

| Approach | Description | Trade-off |
|----------|-------------|-----------|
| **Command log** | Log the input command (what was requested) | Replay must re-execute business logic. Deterministic replay requires all inputs (timestamps, random seeds). |
| **State-change log** | Log the resulting state change (what changed) | Replay is simpler (just apply deltas). But log entries are larger and coupled to internal state representation. |
| **Hybrid** | Log the command plus a deterministic execution context | Best of both — command log with enough context for deterministic replay. Used by most event-sourced systems. |

**Recommendation for matching engines:** Command log with deterministic execution context. The matching engine replays commands through the same matching logic, producing the same fills. This is the pattern used by LMAX, Chronicle Queue-based systems, and most exchange architectures.

### Comparable Systems

| System | WAL Implementation | Notes |
|--------|-------------------|-------|
| PostgreSQL | WAL with `fsync`, configurable `synchronous_commit` | Foundation of crash recovery and replication |
| LMAX Disruptor | Ring buffer + journaler | Commands journaled before processing |
| Chronicle Queue | Memory-mapped append-only log | Sequential writes, kernel page cache, optional `fsync` |
| Apache Kafka | Append-only partitioned log | Replication factor controls durability |
| Event Store | Append-only event streams | Event-sourced systems |

---

## Pattern 2: Snapshot and Replay

Snapshots solve the WAL's RTO problem: instead of replaying the entire log from the beginning, start from a recent snapshot and replay only the log entries after the snapshot.

```
Recovery:
  1. Load latest snapshot (bulk state load)
  2. Find the snapshot's watermark (last log entry included in snapshot)
  3. Replay log entries from watermark to end
  4. State is now current
```

### Snapshot Strategies

#### Periodic Full Snapshot

- Take a complete snapshot of all state at regular intervals (time-based or command-count-based).
- **RTO:** Snapshot load time + replay of entries since the snapshot.
- **Snapshot interval trade-off:** Frequent snapshots = faster recovery but more snapshot overhead. Infrequent = slower recovery but less overhead.

| Interval | Log Gap to Replay | Snapshot Cost | Best For |
|----------|-------------------|---------------|----------|
| Every 1,000 commands | ≤1,000 entries | Low | Small state, fast matching |
| Every 60 seconds | ≤60s of commands | Moderate | Medium state |
| Every 10 minutes | ≤10min of commands | Low | Large state where snapshot is expensive |

#### Incremental Snapshot

- Snapshot only what changed since the last snapshot.
- **Benefit:** Smaller, faster snapshots.
- **Cost:** Recovery requires the base snapshot + all increments. Increment chain must not break.
- **When to use:** Large state where full snapshots are too expensive.

#### Copy-on-Write Snapshot

- Fork the process (or use OS-level COW) to create a point-in-time copy while the main process continues serving.
- **Benefit:** No pause during snapshot creation.
- **Cost:** Memory overhead (COW pages), OS support required.
- **Comparable system:** Redis `BGSAVE` uses `fork()` for COW snapshots.

### Snapshot Format

| Format | Pros | Cons |
|--------|------|------|
| **Serialized in-memory state** | Fast to load (deserialize and go) | Coupled to internal representation. Schema changes break old snapshots. |
| **Portable format (JSON, protobuf)** | Schema-evolvable, debuggable | Slower to load, larger on disk |
| **Memory-mapped file** | Instant load (mmap, no deserialization) | Coupled to memory layout. Platform-dependent. |

**Recommendation:** For matching engines, serialized in-memory state (binary) is standard. Schema evolution is handled by versioning the snapshot format and migrating on load.

### Watermark Management

The snapshot must record the exact log position it represents. This is the **watermark** (also called checkpoint, high-water mark, or committed offset).

```
Log:   [cmd-1] [cmd-2] [cmd-3] [cmd-4] [cmd-5] [cmd-6] [cmd-7]
                                   ↑
                              Snapshot watermark = cmd-4

Recovery: Load snapshot → replay cmd-5, cmd-6, cmd-7
```

**Critical invariant:** The watermark must be written atomically with the snapshot. If the snapshot is written but the watermark is not (or vice versa), recovery will either miss commands or replay duplicates.

**Idempotent replay:** Design the replay path to be idempotent (replaying the same command twice produces the same result). This makes watermark precision less critical — if in doubt, replay a few extra commands.

---

## Pattern 3: Event Sourcing

A specialization of WAL where the log *is* the primary source of truth, and in-memory state is a derived projection.

```
Command → Validate → Produce events → Append events to store → Update projection
                                                                       ↓
                                                               In-memory state
                                                            (rebuildable from events)
```

### Differences from WAL

| Aspect | WAL | Event Sourcing |
|--------|-----|---------------|
| Log content | Inputs (commands) | Outputs (events/facts) |
| State is... | The primary thing; log is for recovery | Derived; event store is primary |
| Can rebuild state? | Yes, by replaying commands | Yes, by replaying events |
| Can change business logic? | Replay with new logic produces different state | Replay always produces the same state (events are facts) |
| Audit trail | Implicit (log exists for recovery) | Explicit (events are the record of what happened) |

### When to Use Event Sourcing vs. Command Log

| Use Event Sourcing When... | Use Command Log When... |
|---------------------------|------------------------|
| Audit trail is a primary requirement | Recovery is the primary requirement |
| Multiple projections of the same events are needed | One canonical in-memory state is sufficient |
| Business events have independent value (reporting, analytics) | The log is purely an infrastructure concern |
| State can be rebuilt from events without business logic | Deterministic replay of commands is straightforward |

---

## Pattern 4: Crash Recovery Sequence

A concrete recovery sequence for a stateful system with WAL and snapshots:

```
1. DETECT failure (heartbeat timeout, process crash, health check failure)
2. ELECT new leader (if applicable — lease acquisition, consensus)
3. FENCE old leader (fencing token, STONITH)
4. LOAD latest snapshot into memory
5. LOCATE snapshot watermark in the command log
6. REPLAY log entries from watermark to end of log
7. VERIFY state consistency (checksums, invariants)
8. SIGNAL readiness (health check passes)
9. ACCEPT traffic (open listener, register with load balancer)
```

### Step-by-Step Design Decisions

| Step | Decision | Options |
|------|----------|---------|
| 1. Detect | Detection mechanism | Heartbeat, lease expiry, process monitor |
| 2. Elect | Election mechanism | Consensus, lease, static assignment |
| 3. Fence | Fencing mechanism | Fencing token, STONITH, quorum check |
| 4. Load | Snapshot location | Local disk, shared storage, replicated store |
| 5. Locate | Watermark storage | Embedded in snapshot, separate metadata store |
| 6. Replay | Replay mode | Full replay (deterministic), selective replay (idempotent) |
| 7. Verify | Verification checks | Checksum, invariant assertions, state comparison |
| 8. Signal | Readiness mechanism | Health endpoint, ZooKeeper ephemeral node |
| 9. Accept | Traffic switch | Load balancer health check, DNS update, direct connection |

### RTO Breakdown

| Phase | Typical Duration | Optimization |
|-------|-----------------|-------------|
| Failure detection | 5-30 seconds (lease TTL) | Shorter lease (more false positives) |
| Leader election | 1-5 seconds | Pre-warmed standby |
| Snapshot load | 100ms - 10s (depends on state size) | Smaller snapshots, memory-mapped files |
| Log replay | 1ms - 60s (depends on log gap) | Frequent snapshots reduce gap |
| Readiness signal | <1 second | — |
| **Total** | **~10s - 90s typical** | **Target: under 30s for most systems** |

---

## Pattern 5: Dual-Write Avoidance

A common recovery anti-pattern is the **dual write**: updating two stores (e.g., database + cache, or command log + external system) without atomicity.

```
ANTI-PATTERN:
  Write to command log  ← succeeds
  Write to database     ← fails (crash here)
  → Command log and database are now inconsistent
```

### Solutions

| Solution | How It Works | Complexity |
|----------|-------------|-----------|
| **Outbox pattern** | Write to one store. A separate process reads the store and propagates to the second. | Medium |
| **Change data capture (CDC)** | Write to one store. A CDC tool (Debezium) captures changes and propagates. | Medium |
| **Event-driven** | Write events to a log. All downstream stores consume from the log. | Higher upfront, simpler long-term |
| **2PC (two-phase commit)** | Coordinate atomic writes across stores. | High. Rarely justified outside databases. |

**Recommendation:** For systems with a command log, use the log as the single source of truth. All other state (in-memory, database, cache) is derived from the log. This eliminates dual writes entirely.

---

## Practical Recommendations by System Type

### Matching Engine / Order Book

| Concern | Recommendation |
|---------|---------------|
| State persistence | Command log (WAL) with periodic snapshots |
| Log format | Binary command log (SBE or similar), append-only |
| Snapshot format | Binary serialization of order book state |
| Snapshot trigger | Every N commands or every T seconds |
| Recovery sequence | Load snapshot → replay log → verify invariants → accept orders |
| RTO target | Under 30 seconds |
| RPO | Zero (all commands logged before matching) |

### Session Layer

| Concern | Recommendation |
|---------|---------------|
| State persistence | Minimal — session state reconstructed on client reconnect |
| Recovery | Restart process, clients reconnect, replay pending from sequencer log |
| RTO target | Client reconnection time (seconds) |
| RPO | Zero (commands already in sequencer log) |

### Market Data Distributor

| Concern | Recommendation |
|---------|---------------|
| State persistence | None — market data is a derived projection |
| Recovery | Rebuild from matching engine's current book state |
| RTO target | Seconds (rebuild and resend snapshot to subscribers) |
| RPO | N/A (no durable state) |
