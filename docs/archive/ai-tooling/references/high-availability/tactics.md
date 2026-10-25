# High Availability — Tactics Catalog

## Availability Metrics

| Metric | Definition | Typical Target |
|--------|-----------|----------------|
| **Availability %** | `(total_time - downtime) / total_time × 100` | 99.9% = 8.7h/year, 99.95% = 4.4h/year, 99.99% = 52min/year |
| **RTO** (Recovery Time Objective) | Maximum acceptable time from failure to recovery | Seconds (hot standby) to minutes (cold restart) |
| **RPO** (Recovery Point Objective) | Maximum acceptable data loss measured in time | Zero (synchronous replication) to seconds (async replication) |
| **MTBF** (Mean Time Between Failures) | Average time between failure events | Measured, not designed |
| **MTTR** (Mean Time To Repair) | Average time to restore after failure | Designed — this is what HA tactics reduce |

### The Nines Table

| Availability | Annual Downtime | Monthly Downtime | Typical Systems |
|-------------|-----------------|------------------|-----------------|
| 99% | 3.65 days | 7.3 hours | Batch systems, internal tools |
| 99.9% | 8.7 hours | 43.8 minutes | Standard business applications |
| 99.95% | 4.4 hours | 21.9 minutes | Trading platforms, payment systems |
| 99.99% | 52.6 minutes | 4.4 minutes | Core banking, telecom switching |
| 99.999% | 5.3 minutes | 26.3 seconds | Air traffic control, nuclear safety |

---

## Tactic Categories

### 1. Redundancy

Eliminate single points of failure by running multiple instances of a component.

#### Active-Passive (Hot Standby)

```
┌──────────┐         ┌──────────┐
│  Active   │ ──────> │ Passive  │
│ (serving) │  state  │ (idle)   │
└──────────┘  sync    └──────────┘
      │                     │
      └─── shared storage ──┘
```

- **How it works:** One instance handles all traffic. A second instance receives state updates and is ready to take over. On failure detection, the passive promotes to active.
- **Failover time:** Seconds (depends on failure detection + promotion)
- **Data loss risk:** Depends on state sync mechanism — synchronous = zero loss, asynchronous = loss of in-flight updates
- **Cost:** 2x hardware, but passive instance is idle (can serve read traffic in some designs)
- **When to use:** Single-writer components where only one instance may be active (e.g., sequencer, command log writer, matching engine coordinator)
- **Comparable systems:** Most exchange matching engines use active-passive for the sequencer. Chronicle Queue's replication uses active-passive with synchronous replication.

#### Active-Active

```
┌──────────┐         ┌──────────┐
│ Active-1  │ <─────> │ Active-2  │
│ (serving) │  state  │ (serving) │
└──────────┘  sync    └──────────┘
```

- **How it works:** Multiple instances all serve traffic simultaneously. State must be partitioned or replicated with conflict resolution.
- **Failover time:** Near-zero (other instances absorb traffic)
- **Data loss risk:** Conflict resolution may lose or reorder updates
- **Complexity:** High — requires partitioning strategy or conflict-free data structures
- **When to use:** Stateless or partitioned-state components (e.g., session handlers, read replicas, market data distributors)
- **When to avoid:** Single-writer components, components with strict ordering requirements

#### N+1 / N+M Redundancy

- **How it works:** Run N active instances plus M spares. On failure, a spare replaces the failed instance.
- **When to use:** Homogeneous worker pools where any instance can handle any request (e.g., session thread pools)

### 2. Failure Detection

You cannot recover from a failure you haven't detected. Detection speed directly affects RTO.

#### Heartbeat-Based Detection

| Pattern | Detection Time | False Positive Risk |
|---------|---------------|-------------------|
| **Fixed-interval heartbeat** | `interval + timeout` (typically 2-10s) | Low if timeout > 2× interval |
| **Adaptive heartbeat** | Adjusts interval based on observed latency | Lower false positive rate, slower detection |
| **Phi accrual detector** | Statistical model of heartbeat intervals | Best accuracy, most complex |

- **Key trade-off:** Faster detection = more false positives. A false positive causes unnecessary failover, which is itself a disruption.
- **Recommendation:** For most systems, fixed-interval heartbeat with `timeout = 3× interval` provides a good balance. For systems where false failovers are expensive, use phi accrual.

#### Lease-Based Detection

- **How it works:** The active instance holds a time-limited lease. It must renew before expiry. If it fails to renew (crash, network partition, GC pause), the lease expires and a standby can acquire it.
- **Detection time:** Lease duration (typically 5-30 seconds)
- **Guarantee:** At most one active instance at any time (if clocks are synchronized within the lease margin)
- **Risk:** Clock skew can cause split-brain (two instances think they hold the lease). Mitigate with fencing tokens.
- **When to use:** Single-writer components where exactly-once semantics matter (sequencer, command log writer)
- **Comparable systems:** ZooKeeper ephemeral nodes, etcd leases, DynamoDB lock client

#### Health Check Probes

- **Liveness:** "Is the process alive?" — restart if not
- **Readiness:** "Can the process serve traffic?" — stop routing to it if not
- **Startup:** "Has the process finished initialization?" — don't check liveness until startup completes
- **Best practice:** Separate liveness from readiness. A process may be alive but not ready (loading snapshot, replaying log).

### 3. Failover Strategies

#### Cold Failover

- Start a new instance from scratch. Load configuration, replay state from durable storage.
- **RTO:** Minutes (depends on state size and replay speed)
- **RPO:** Zero if state is fully durable
- **When to use:** Systems with small state or infrequent failures where minutes of downtime is acceptable

#### Warm Failover

- Standby instance is running but not serving. It may have partial state (periodic snapshots).
- **RTO:** Seconds to tens of seconds (catch up from last snapshot)
- **RPO:** Depends on snapshot frequency
- **When to use:** Systems where cold restart is too slow but full state replication is too expensive

#### Hot Failover

- Standby receives all state updates in real time. On failure, it is immediately ready to serve.
- **RTO:** Sub-second (just needs to detect failure and reroute)
- **RPO:** Zero (if replication is synchronous) to milliseconds (if asynchronous)
- **When to use:** Systems that cannot tolerate more than seconds of downtime
- **Cost:** Requires real-time state replication infrastructure

### 4. State Replication

#### Synchronous Replication

- Every state change is confirmed by the replica before the primary acknowledges it.
- **RPO:** Zero
- **Latency cost:** Adds round-trip time to every operation
- **When to use:** When data loss is unacceptable (financial transactions, command logs)
- **Risk:** If the replica is slow or partitioned, the primary blocks — this trades availability for consistency

#### Asynchronous Replication

- The primary acknowledges immediately. State changes are replicated in the background.
- **RPO:** > 0 (the replication lag window)
- **Latency cost:** None on the primary path
- **When to use:** When some data loss is acceptable, or when latency is critical
- **Risk:** On failover, the replica may be behind — the gap is lost

#### Semi-Synchronous Replication

- The primary waits for at least one replica (of N) to acknowledge.
- **RPO:** Zero (if at least one replica is current)
- **Latency cost:** One round-trip, but only to the fastest replica
- **When to use:** Balance between durability and latency

### 5. Partitioning for Availability

#### Shard Isolation

- Partition the system's state space (e.g., by instrument, by client) so that each shard is independent.
- **Benefit:** A failure in shard A does not affect shard B.
- **When to use:** When the domain naturally partitions (instruments in a matching engine, tenants in a SaaS platform)
- **Limitation:** Cross-shard operations require coordination, which reintroduces coupling.

#### Bulkheading

- Isolate components into failure domains so that a failure in one does not cascade.
- **Patterns:** Separate thread pools per component, separate processes per shard, circuit breakers between services
- **When to use:** Always — bulkheading is a universal HA tactic. The question is the granularity.

### 6. Graceful Degradation

When full service is impossible, serve a reduced level rather than failing completely.

| Strategy | Description | Example |
|----------|-------------|---------|
| **Load shedding** | Reject excess requests to protect core functionality | Rate-limit new orders to protect matching engine |
| **Feature flagging** | Disable non-essential features under stress | Disable market data during recovery, keep order entry active |
| **Read-only mode** | Accept reads but reject writes | Serve market data but reject new orders during failover |
| **Stale data tolerance** | Serve slightly stale data rather than no data | Market data with 1-second delay rather than no market data |

---

## Decision Framework for the Architect

When the quality requirements include availability targets, use this framework to select tactics:

### Step 1: Classify the availability requirement

| RTO | RPO | Category | Typical Tactics |
|-----|-----|----------|-----------------|
| Minutes | Minutes | Standard | Cold failover, periodic snapshots |
| Seconds | Zero | Durable | Warm failover, synchronous command log, snapshot-and-replay |
| Sub-second | Zero | High | Hot failover, real-time replication, lease-based coordination |
| Near-zero | Zero | Extreme | Active-active, multi-site replication |

### Step 2: Identify single points of failure

For each building block, ask: "If this component fails, what happens?" If the answer is "the system is unavailable," it's a single point of failure and needs a redundancy tactic.

### Step 3: Choose tactics per component

Not every component needs the same HA level. Prioritize based on impact:

| Component Type | Typical HA Approach |
|---------------|-------------------|
| Stateless request handler (session) | N+1 redundancy, load balancing |
| Single-writer with ordering (sequencer, log writer) | Active-passive with lease, synchronous replication |
| Matching engine (stateful, performance-critical) | Snapshot-and-replay recovery, shard isolation |
| Read-path components (market data) | Active-active, stale data tolerance |
| Off-path components (audit, metrics) | Restart-on-failure, no HA needed for v1 |

### Step 4: Design the failure detection and failover path

For each redundant component:
1. How is failure detected? (heartbeat, lease, health check)
2. How is failover triggered? (automatic, operator-initiated)
3. How long does failover take? (RTO)
4. How much data is lost? (RPO)
5. What happens to in-flight requests during failover?
