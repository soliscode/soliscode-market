# High Availability — Consensus and Leader Election

## The Core Problem

When multiple instances exist for redundancy, they must agree on who is the leader (active instance). Without agreement, two scenarios arise:

- **Split-brain:** Two instances both believe they are active and serve conflicting responses.
- **No-brain:** No instance believes it is active, causing a full outage.

Both are worse than having no redundancy at all.

---

## Consensus Protocols

### Raft

The most widely-used consensus protocol for distributed systems. Designed for understandability.

**How it works:**
1. A cluster of N nodes (typically 3 or 5) elects a leader via majority vote.
2. The leader accepts all writes. It replicates each entry to a majority of followers before acknowledging.
3. If the leader fails, followers detect the missing heartbeat and start a new election.
4. A candidate needs votes from a majority (N/2 + 1) to become leader.

**Properties:**
- **Safety:** At most one leader per term. Committed entries are never lost.
- **Liveness:** The cluster makes progress as long as a majority of nodes are reachable.
- **Failure tolerance:** Tolerates (N-1)/2 failures. A 3-node cluster tolerates 1 failure. A 5-node cluster tolerates 2.

**Performance:**
- Write latency: 1 round-trip to a majority (typically 1-5ms on a LAN)
- Read latency: Zero additional cost if reads go to the leader. Follower reads may be stale.
- Throughput: Bounded by the leader's ability to replicate entries

**When to use:** Durable metadata stores, configuration management, leader election for stateful components.

**When NOT to use:** Hot-path data replication where microsecond latency matters. Raft's per-entry majority acknowledgment adds milliseconds.

**Implementations:**
| Product | Consensus | Notes |
|---------|-----------|-------|
| etcd | Raft | Kubernetes control plane. Well-tested. |
| Consul | Raft | Service discovery + KV store. |
| ZooKeeper | ZAB (Raft-like) | Older, battle-tested. Higher operational complexity. |
| CockroachDB | Raft | Per-range Raft groups. |
| TiKV | Raft | Distributed KV used by TiDB. |

### Paxos

The original consensus protocol. Theoretically elegant, operationally complex.

- Functionally equivalent to Raft in terms of safety guarantees.
- More flexible (Multi-Paxos, Cheap Paxos, Fast Paxos) but harder to implement correctly.
- **Recommendation:** Prefer Raft unless you have specific needs that Paxos variants address.

### Viewstamped Replication

- Used in some database systems (e.g., MIT research systems).
- Similar guarantees to Raft with different message patterns.
- Less commonly implemented in production systems.

---

## Leader Election Patterns

### Pattern 1: Consensus-Based Election

Use a consensus system (etcd, ZooKeeper, Consul) to elect a leader.

```
┌──────────┐     ┌──────────┐     ┌──────────┐
│ Instance A│     │ Instance B│     │ Instance C│
│ (leader?) │     │ (leader?) │     │ (leader?) │
└─────┬─────┘     └─────┬─────┘     └─────┬─────┘
      │                 │                 │
      └────────┬────────┘────────┬────────┘
               │                 │
         ┌─────┴─────┐   ┌──────┴─────┐
         │   etcd     │   │   etcd     │  ...
         │  node 1    │   │  node 2    │
         └───────────┘   └───────────┘
```

**How it works:**
1. Each instance attempts to create a key (or acquire a lock) in the consensus store.
2. The store guarantees that exactly one succeeds.
3. The winner is the leader. Others watch the key for changes.
4. If the leader fails, its session expires, the key is released, and a new election occurs.

**Pros:** Strong guarantees, well-tested, handles network partitions correctly.
**Cons:** Adds an external dependency (the consensus cluster). The consensus cluster itself must be highly available.

**Best for:** Systems that already use etcd/ZooKeeper/Consul, or systems where the leader election latency (seconds) is acceptable.

### Pattern 2: Lease-Based Election (No External Consensus)

Use a shared durable store (database, file system) with time-limited leases.

**How it works:**
1. Instances compete to acquire a lease by writing to a shared store with a compare-and-swap operation.
2. The lease has a TTL (time to live). The holder must renew before expiry.
3. If the holder fails to renew (crash, GC pause, network partition), the lease expires.
4. Other instances detect the expired lease and compete to acquire it.

**Implementation options:**

| Store | CAS Mechanism | Lease TTL | Notes |
|-------|-------------|-----------|-------|
| **Database (JDBC)** | `UPDATE ... WHERE holder = ? AND expiry > NOW()` | 5-30 seconds | Simple, uses existing infrastructure |
| **Chronicle Map** | CAS on off-heap memory | N/A (process-local) | For in-process coordination only |
| **File system** | `fcntl` advisory lock | OS-managed | Simple but not network-safe |
| **DynamoDB** | Conditional write | Configurable | AWS-native, well-documented lock client |
| **Redis** | `SET NX EX` (Redlock for multi-node) | Configurable | Fast but Redlock has known safety issues under clock skew |

**Pros:** No external consensus cluster needed. Simple to implement.
**Cons:** Relies on clock synchronization. Clock skew can cause split-brain.

**Clock skew mitigation:** Use a **fencing token** — a monotonically increasing number assigned with each lease acquisition. Downstream systems reject requests with a token older than the highest they've seen. This prevents a stale leader from causing damage even if it briefly believes it still holds the lease.

```
Lease acquisition:
  Instance A acquires lease with token=42
  Instance A crashes, lease expires
  Instance B acquires lease with token=43

  If Instance A wakes up and sends a request with token=42,
  downstream systems reject it because they've seen token=43.
```

**Best for:** Systems with moderate availability requirements (RTO in seconds), where adding an external consensus cluster is not justified.

### Pattern 3: Static Assignment (No Election)

- A configuration file or environment variable designates the active instance.
- Failover is operator-initiated: change the config, restart.
- **RTO:** Minutes (operator response time)
- **Best for:** Development, testing, or systems where automated failover is more risky than brief manual downtime.

---

## Split-Brain Prevention

Split-brain occurs when two instances both believe they are the leader. This is the most dangerous failure mode in an HA system.

### Causes

| Cause | Mechanism |
|-------|-----------|
| **Network partition** | Leader and standby can't communicate. Standby assumes leader is dead. |
| **GC pause** | Leader pauses for GC. Standby assumes leader is dead. Leader resumes and still thinks it's leader. |
| **Clock skew** | Lease-based systems: leader's clock is slow, it thinks the lease is still valid. Standby's clock is fast, it thinks the lease expired. |
| **Slow disk** | Leader can't renew its lease in time because disk I/O is slow. |

### Prevention Strategies

#### Fencing Tokens (Strongest)

Every leader election produces a monotonically increasing fencing token. All state-modifying operations carry the token. State stores reject operations with a stale token.

- **Guarantee:** Even if two instances believe they are leader, only the one with the higher token can modify state.
- **Requirement:** All state stores must enforce token ordering. This is a protocol-level requirement that must be designed into the system.

#### STONITH (Shoot The Other Node In The Head)

When a new leader is elected, it forcibly terminates the old leader's process before taking over.

- **Mechanism:** SSH kill, IPMI power cycle, cloud API instance termination
- **Guarantee:** The old leader's process is definitely not running.
- **Risk:** If STONITH fails (network to the old leader is partitioned), you're back to split-brain.
- **When to use:** Infrastructure-level HA (Pacemaker/Corosync, VMware HA)

#### Quorum Reads/Writes

Before modifying state, the leader confirms it still holds the lease by reading from a majority of the consensus cluster.

- **Guarantee:** If the leader has been superseded, the quorum read will reveal a newer leader.
- **Cost:** Adds a round-trip per state modification. Acceptable for metadata operations, not for hot-path data.

#### Self-Fencing

The leader monitors its own health. If it detects a condition that might cause it to lose the lease (long GC pause, slow disk), it voluntarily steps down before the lease expires.

- **Mechanism:** Check `System.nanoTime()` drift, monitor GC pause duration, check lease renewal latency.
- **Limitation:** Cannot protect against sudden crashes or kernel panics.

---

## Practical Recommendations

### For Single-Writer Components (Sequencer, Command Log Writer)

| Requirement | Recommendation |
|-------------|---------------|
| **Election** | Lease-based with fencing tokens (simplest). Graduate to consensus-based if the system already runs etcd/ZK. |
| **Lease TTL** | 10-30 seconds. Shorter = faster failover but higher false-positive risk. |
| **Fencing** | Mandatory. Use the sequence number itself as the fencing token — downstream consumers reject commands with sequence numbers lower than the highest they've processed. |
| **State sync** | Synchronous replication of the command log. The standby tails the same durable log. |
| **Failover RTO** | Lease TTL + standby promotion time. Typically 15-45 seconds. |
| **RPO** | Zero (if the command log is synchronously durable). |

### For Stateful Processing Components (Matching Engine)

| Requirement | Recommendation |
|-------------|---------------|
| **Redundancy model** | Snapshot-and-replay recovery (not real-time replication). Matching engine state is derived from the command log. |
| **Recovery** | Load latest snapshot, replay command log from snapshot watermark, resume. |
| **RTO** | Snapshot load time + replay time. Depends on state size and log gap. |
| **RPO** | Zero (all commands are in the durable log before matching). |
| **Why not active-passive replication?** | Matching engine state is complex (order books, stop lists, position tracking). Replicating it in real time is expensive and error-prone. Replay from the command log is simpler and provably correct. |

### For Stateless Components (Session Handlers, Market Data Distributors)

| Requirement | Recommendation |
|-------------|---------------|
| **Redundancy model** | N+1 with load balancing. |
| **Failover** | Automatic — load balancer detects failed instance and reroutes. |
| **State** | None (or reconstructable from upstream). Session state can be reconnected by the client. |
| **RTO** | Client reconnection time (typically seconds). |

---

## Anti-Patterns

| Anti-Pattern | Why It's Wrong | What to Do Instead |
|-------------|---------------|-------------------|
| **HA without failure testing** | Failover code is rarely exercised and often broken when needed | Test failover regularly in non-production environments |
| **Synchronous replication everywhere** | Adds latency to every operation, even non-critical ones | Use synchronous replication only for data that must not be lost |
| **Automatic failover without fencing** | Risks split-brain, which is worse than brief downtime | Always implement fencing tokens or equivalent |
| **Sub-second lease TTL** | Causes false failovers during normal GC pauses | Use 10+ second leases with self-fencing for early detection |
| **Treating all components equally** | Not everything needs HA — audit logs and metrics can tolerate minutes of downtime | Classify components by impact and apply appropriate tactics |
| **HA without graceful degradation** | System is either fully up or fully down — no middle ground | Design partial-service modes for each failure scenario |
