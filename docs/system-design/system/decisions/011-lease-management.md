# Decision 011 — Lease Management

> **To be changed by [ADR 054](054-shard-log-only-truth.md) (accepted 2026-12-01, not built).** It changes the matching lease, which is retired (step 9, T-0526), and RFQ's lease, which its cluster replaces (step 7, T-0310). Until that merges, this ADR describes the venue as it is.

## Decision

The matching-layer and RFQ-layer leases (which determine which process is primary and routes events) are first-class architectural concerns with a pluggable `LeaseManager` interface. Two implementations are provided, selected by topology:

| Topology | Implementation | Mechanism |
|----------|---------------|-----------|
| A (single process) | `InMemoryLeaseManager` | `AtomicBoolean` + monotonic counter; no external service |
| B / C (multi-process or multi-machine) | `EtcdLeaseManager` | etcd TTL lease; etcd revision number as fencing token |

The coordination service for Topology B/C is **etcd**, accessed via the **jetcd** Java client (`io.etcd:jetcd-core`).

## Consequences

- The `LeaseManager` interface exposes five operations:

  ```
  LeaseManager
    tryAcquire() → long          // returns fencing token if acquired, -1 if not
    heartbeat(fencingToken)      // must be called at interval < ttl / 2
    release(fencingToken)        // voluntary release; no-op if token is stale
    isHeld() → boolean           // non-blocking; uses cached state
    currentFencingToken() → long // current token; valid only when isHeld() == true
  ```

- The fencing token is a monotonically increasing integer that increases each time the lease changes hands. Any operation that must be guarded against split-brain (e.g. writing to a session SPSC queue, submitting a synthetic stop command) passes the current fencing token. A stale token from a previous primary is rejected.
- **Topology A:** `InMemoryLeaseManager` is wired by `market-app`. The primary matching process holds the lease by construction (there is only one process). The fencing token is a local `AtomicLong`. No etcd dependency is loaded.
- **Topology B (multi-process, single machine):** `EtcdLeaseManager` connects to a single-node etcd instance running on the same machine. The matching primary and standby both connect to the same etcd endpoint. The lease key is namespaced by shard identifier (e.g. `market/matching/lease/shard-0`).
- **Topology C (multi-machine):** `EtcdLeaseManager` connects to a three-node etcd cluster. All other behaviour is identical to Topology B. The standby's `EtcdLeaseManager` monitors the lease key; on TTL expiry (primary crash) or explicit release (planned handoff), the standby acquires the lease and begins producing events.
- **Lease timeout trade-off:** The etcd lease TTL governs how long a crashed primary's lease remains held before the standby can take over. TTL too long means slow unplanned failover (standby waits for TTL expiry). TTL too short means false failovers under GC pause or transient network hiccup. The heartbeat interval must be ≤ TTL / 2 to ensure the lease is reliably renewed under load. Recommended defaults: TTL = 10 s, heartbeat interval = 3 s. These are configurable (see config schema). For planned handoffs, the TTL is irrelevant: the primary calls `release()` immediately after applying commands through the handoff sequence number, and the standby acquires within one round trip to etcd.
- **Fencing protocol:** Both the outbound event transport and the synthetic stop command submission check `isHeld()` and pass `currentFencingToken()` with every write. If the lease has been lost (GC pause caused heartbeat miss, network partition), the primary stops producing events before the standby takes over. The fencing token ensures that a late-arriving write from a previous primary is discarded.

## Rationale

**Why etcd:**

- **TTL-based leases are a first-class etcd concept** — the etcd API has an explicit `LeaseGrant` / `LeaseKeepAlive` / `LeaseRevoke` model that maps directly to the `LeaseManager` interface.
- **Revision numbers are native fencing tokens** — etcd's global revision counter increases monotonically on every write; it serves as an authoritative fencing token with no additional implementation.
- **Lightweight to operate** — a single-node etcd instance suffices for Topology B (same machine as the matching processes); a three-node cluster is appropriate for Topology C.
- **jetcd** (`io.etcd:jetcd-core`) is the official Java client: actively maintained, gRPC-based, and production-proven.
- Significantly simpler to operate than ZooKeeper (no separate ensemble, no ZNode trees, no Curator recipe layer).

### Alternatives Considered

- **Apache ZooKeeper + Curator**: battle-tested but operationally heavier (JVM process, ensemble minimum of 3 nodes). Curator's `LeaderLatch` recipe is more complex than etcd's native lease API. Rejected in favour of etcd.
- **Memory-mapped heartbeat file (single-machine only)**: very fast (sub-microsecond reads), no external service, but cannot serve Topology C. Would require two implementations (file + etcd) to cover all topologies; using etcd for both B and C is simpler.
- **Redis with Redlock**: Redlock has known correctness issues under clock skew and network partition. Rejected.
- **Hazelcast**: full distributed data-structure library; significantly heavier than needed for a single lease. Rejected.

## Implementation

- Interface: `LeaseManager` in `market-api`
- `InMemoryLeaseManager`: `market-matching` (or `market-app`); `AtomicBoolean` + `AtomicLong`
- `EtcdLeaseManager`: `market-matching`; wraps `io.etcd:jetcd-core` `Client` and `io.etcd.jetcd.Lease`
- Wiring: `market-app` selects implementation via Spring `@Profile` / `@ConditionalOnProperty`
- etcd is an optional runtime dependency; not loaded in Topology A
- See [../../../tech-design/reference/dependency-management.md](../../../tech-design/reference/dependency-management.md) for jetcd version and rationale.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class locations.
