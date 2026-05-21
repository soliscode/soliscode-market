# Dive: T1-3 — Subscriber I/O Thread Assignment Strategy Contradiction

> Review date: 2026-03-18
> Synthesis tag: T1-3
> Reviewers: market-data (Condition 3 / Inconsistency 2)
> Priority: Tier 1 — must resolve before `SubscriptionRegistry` and `IoThreadPool` implementation

---

## The Contradiction in Detail

Three places specify how a new FIX subscriber is assigned to an I/O thread:

| Source | Algorithm |
|--------|-----------|
| Feature 006 requirements.md **Rule D-07** | Least-loaded (fewest current subscribers); tie-break by lowest thread index |
| Feature 006 requirements.md **AC-MD-12** | Same as D-07: fewest current subscribers, lowest-index tie-break |
| Feature 006 design.md **§Subscriber Partitioning** | Round-robin by subscriber index: `subscriber i → thread (i % ioThreadCount)` |
| Feature 006 design.md **§Subscription Lifecycle step 4** | Round-robin by subscriber index |

The design also includes an architecture diagram that hard-wires the partition layout as `{0, K, 2K, …}` on thread 0, `{1, K+1, 2K+1, …}` on thread 1 — a purely static modular split that is consistent with round-robin but contradicts least-loaded.

Additionally, the design says: _"The assignment is stable for the lifetime of the subscription; it changes only on subscribe/unsubscribe (which triggers a rebalance of the index mapping)."_ This introduces a third concept — "rebalancing" — that appears in neither Rule D-07 nor AC-MD-12, and whose meaning is ambiguous when combined with round-robin.

> **Note:** AC-MD-16 ("I/O thread write order rotates per cycle — round-robin start offset") refers to the **write order within a single thread's partition**, not to the thread assignment algorithm. Both documents agree on this intra-partition fairness mechanism; it is not part of the contradiction.

---

## Why the "Rebalance" Language Makes Round-Robin More Complex Than It Appears

The design's round-robin formula is `thread = i % ioThreadCount` where `i` is the subscriber's position in a sequential index. When subscriber `j` (on thread `j % K`) disconnects, the index space must be handled in one of two ways:

**Option A — Tombstone (no reindex):** Subscriber `j`'s slot is marked vacant. The next new subscriber fills the lowest-available slot. Existing subscribers never change thread. However, vacant slots mean the formula `slot % K` no longer guarantees even distribution; over time, threads accumulate dead slots at uneven rates. The next new subscriber is assigned to the thread that happens to have the lowest vacant index — which approximates least-loaded only when churn is uniform.

**Option B — Full reindex:** The remaining subscribers are renumbered `0..N-2`. Subscribers formerly at indices `j+1, j+2, …` get new indices `j, j+1, …`, potentially changing their `i % K` thread assignment. This violates the "stable for the lifetime of the subscription" guarantee stated in the very next sentence of the design.

Neither interpretation produces a useful property beyond what least-loaded achieves without any rebalancing step. The "rebalance" language in the design reveals that the author was implicitly trying to solve the same load-maintenance problem that least-loaded solves at subscribe time.

---

## How Similar Systems Handle This

### Netty `NioEventLoopGroup` (closest analogue)

Assigns channels to `NioEventLoop`s via round-robin: `idx = Math.abs(idx.getAndIncrement() % executors.length)`. No rebalancing on channel close. Assignment is stable for the channel's lifetime. Over time, round-robin produces approximately even distribution assuming roughly equal channel lifetimes, but skews when channels close unevenly. Netty accepts this because channels are typically long-lived and the distribution bias is acceptable at small pool sizes (2–8 threads).

**Key difference from this system:** Netty serves general-purpose network I/O where channel lifetime varies widely. Market data subscribers in an institutional FIX environment are typically long-lived connections — the uneven-churn problem is less severe, but the "rebalance" language in the design suggests the author wanted a stronger guarantee than Netty provides.

### FIX engine acceptors (QuickFIX/J, Onix, CameronFIX)

Most use thread-per-session for session logic. Fan-out market data producers (where they exist) use a single writer thread per instrument class with multicast delivery. When unicast fan-out pools are implemented, assignment is round-robin at connection acceptance time with no rebalancing — the same as Netty.

### CME MDP 3.0 primary-to-relay fan-out

Single encoding step, then multicast to relay processes. Within a relay process, a small I/O thread pool writes to subscriber sockets. Assignment to a relay is via static network configuration (DNS/operator-assigned endpoint), not runtime load balancing. Within a relay, write order uses a round-robin start offset per cycle — exactly the `AC-MD-16` intra-partition fairness mechanism this system already agrees on.

### NYSE Pillar / NASDAQ INET market data gateways

Use multicast for broadcast. For unicast retransmission, session-to-handler assignment uses consistent hashing on session identity — deterministic from session ID, no runtime balancing. Avoids the rebalancing problem entirely by making assignment a pure function of the session identity.

### HTTP load balancers (NGINX, HAProxy, Envoy)

Use least-loaded (or least-connections) as the default for general-purpose workloads where request weight varies dramatically per request. Connections are short or medium-lived. Least-loaded is the standard for _request-level_ load balancing.

### Industry practice summary

| Scenario | Typical algorithm |
|----------|-----------------|
| Long-lived connections, uniform lifetimes, small pool | Round-robin at connect time, stable |
| Long-lived connections, non-uniform lifetimes, small pool | Least-loaded at connect time, stable |
| Short-lived requests, high variability | Least-loaded or least-connections per-request |
| Session affinity across restarts required | Consistent hashing |
| Broadcast market data | Multicast (assignment problem does not exist) |

This system's scenario: **long-lived FIX connections, non-uniform lifetimes, small pool (default 1, typical max 4)**. This maps to least-loaded at connect time with stable assignment.

---

## Analysis: Which Algorithm Is Better?

| Property | Least-loaded (D-07/AC-MD-12) | Round-robin (design) |
|----------|------------------------------|--------------------|
| Implementation complexity | O(K) scan at subscribe time; maintain per-thread subscriber count | O(1) modular increment at subscribe time |
| Load distribution — uniform arrivals | Perfect (same outcome as round-robin when starting from zero) | Perfect |
| Load distribution — non-uniform churn | Corrects automatically: next new subscriber goes to emptier thread | Drifts: thread with most departures stays under-loaded until new subscribers arrive |
| Stability guarantee (never move existing subscriber) | Trivially satisfied: assignment is one-way at subscribe time, never revisited | Claimed in prose but contradicted by "rebalance" language |
| Rebalancing complexity | None needed | Requires tombstoning or full reindex; both have correctness problems |
| Alignment with requirements | Required by D-07 and AC-MD-12 | Contradicts both |
| Hot-path impact | Zero — assignment happens in `onLogon()`, entirely off hot path | Zero |
| Debuggability | Requires observing per-thread counts at subscribe time | Partition layout is deterministic from subscribe order |

**Key insight:** At the default `io-threads=1`, the choice is irrelevant (all subscribers go to thread 0). At `io-threads=2` with 10 subscribers, both algorithms produce the same result if subscribers arrive uniformly. The algorithms diverge only with non-uniform churn at `io-threads ≥ 2`. In that narrow operating envelope, least-loaded is strictly better and simpler to implement correctly.

---

## Recommendation

**Adopt least-loaded. Update design.md to match D-07 and AC-MD-12. No changes to requirements.md.**

Least-loaded is what the requirements already specify. It is simpler to implement correctly than round-robin with rebalancing, produces better load distribution under non-uniform churn, and trivially satisfies the stability guarantee the design claims. The O(K) cost at subscribe time is negligible on the off-hot-path `onLogon()` call.

### Files to change

**Feature 006 design.md — four changes:**

1. **§Subscriber Partitioning** (currently line ~255):
   Replace:
   > "Subscribers are assigned to I/O threads by round-robin on subscriber index: subscriber `i` is owned by I/O thread `i % ioThreadCount`. The assignment is stable for the lifetime of the subscription; it changes only on subscribe/unsubscribe (which triggers a rebalance of the index mapping)."
   With:
   > "Subscribers are assigned to I/O threads using a least-loaded strategy: a new subscriber is assigned to the thread with the fewest current subscribers; ties are broken by lowest thread index. The assignment is stable for the lifetime of the subscription — a subscriber never moves to a different thread after being assigned. On subscribe, the chosen thread's subscriber count is incremented; on unsubscribe, it is decremented. No rebalancing of existing subscribers is performed."

2. **§Architecture diagram** (the ASCII diagram showing `0, K, 2K, …`):
   Remove the static partition numbering. Replace with a note: _"Subscriber-to-thread assignment is determined at subscribe time (least-loaded); the partition membership shown here is illustrative for a uniform-arrival scenario."_

3. **§Subscription Lifecycle step 4** (currently "Assign the subscriber to an I/O thread partition (round-robin by subscriber index)"):
   Replace with: _"Assign the subscriber to the least-loaded I/O thread (fewest current subscribers; lowest-index tie-break); increment that thread's subscriber count."_

4. **On-unsubscribe path** (wherever unsubscription is described):
   Add: _"Decrement the owning I/O thread's subscriber count."_

**No changes to requirements.md** — D-07 and AC-MD-12 are already correct.

### Implementation note

The `SubscriptionRegistry` needs a small additional field: `int[] threadSubscriberCount` of length `ioThreadCount`. This array is written only during `onLogon()` and `onLogout()` (both on the FIX session thread), which is off the hot path and not contended. No lock is needed if all `onLogon()`/`onLogout()` callbacks are serialised on the acceptor thread (which they are in QFJ). The assignment algorithm is:

```
int minCount = Integer.MAX_VALUE;
int assignedThread = 0;
for (int t = 0; t < ioThreadCount; t++) {
    if (threadSubscriberCount[t] < minCount) {
        minCount = threadSubscriberCount[t];
        assignedThread = t;
    }
}
threadSubscriberCount[assignedThread]++;
subscriber.ioThread = assignedThread;
```

This is 4–8 iterations at typical pool sizes — negligibly cheap on a connection path that also involves QFJ `FileStore` I/O and `OrderContextStore` rebuild.
