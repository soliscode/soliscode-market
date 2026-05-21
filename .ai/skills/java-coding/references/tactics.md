# Low Latency — Tactics Catalog

## The Latency Problem

In latency-sensitive systems, the time budget per operation is measured in microseconds. At this scale, costs that are negligible in typical systems — a heap allocation, a hash map resize, a cache miss — become dominant. Low-latency design is the discipline of identifying and eliminating these costs on the critical path.

**Critical path** = the sequence of operations from input receipt to output emission that determines end-to-end latency. Everything not on this path is off-path and can tolerate higher latency.

---

## Tactic 1: Allocation-Free Hot Path

The single most impactful tactic. Every heap allocation on the hot path contributes to GC pressure, which eventually causes stop-the-world pauses affecting all threads — including the latency-critical one.

### The Allocation Budget

| Path | Allocation Target | Rationale |
|------|------------------|-----------|
| Matching thread (hot path) | Zero per operation | Any allocation eventually triggers GC, spiking tail latency |
| Session thread (warm path) | Minimal, acknowledged | GC from session threads still pauses matching threads (same JVM) |
| Off-path threads (audit, market data) | Acceptable | These threads do not contribute to critical-path latency directly, but share the GC |

### Techniques

#### Pre-allocation

Allocate all objects at startup. The hot path uses only pre-existing objects.

```
Startup:
  Allocate OrderEntry pool (N entries)
  Allocate MatchingEvent buffer
  Allocate BookChanged buffer per instrument
  Allocate DirectBuffer per codec

Hot path:
  Acquire OrderEntry from pool (no allocation)
  Write to pre-allocated buffer (no allocation)
  Return OrderEntry to pool on cancel/fill (no allocation)
```

**Pool sizing:** The pool must be large enough for the maximum concurrent resting orders. If the pool is exhausted, the system must reject new orders — never allocate a new object. Pool exhaustion is a capacity limit, not an error.

| Pool | Size Determined By | Exhaustion Policy |
|------|--------------------|-------------------|
| Order entry pool | Max resting orders per instrument × number of instruments | Reject with capacity error |
| Event buffer | Fixed (one per instrument processor) | Reused per operation |
| DirectBuffer | Fixed (one per codec direction) | Reused per message |

#### Flyweight Pattern

A flyweight is an object that does not own its data — it wraps a buffer and reads/writes at offsets. The same flyweight object is reused across messages by re-pointing it to a new buffer position.

```
// Conceptual — not language-specific
flyweight.wrap(buffer, offset)   // no allocation — just set pointer + offset
value = flyweight.readPrice()    // read from buffer at offset + field position
```

**Properties:**
- Zero allocation per use (the flyweight is allocated once at startup)
- The underlying buffer owns the data lifetime
- Multiple flyweights can point to the same buffer (read-only) or different buffers

**When to use:** Message encoding/decoding (SBE), reading from ring buffers, reading from memory-mapped files.

**Risk:** If two threads hold flyweights pointing to the same mutable buffer, one thread's write corrupts the other's read. Buffer ownership must be explicit.

#### Object Pooling

For objects that cannot be flyweights (they have identity, mutable state, lifecycle), use a pool.

| Pool Type | Thread Safety | Use Case |
|-----------|--------------|----------|
| **Thread-local pool** | None needed (single-thread access) | Objects used within one thread's processing loop |
| **Lock-free pool** | CAS-based acquire/release | Objects passed between threads |
| **Array-backed pool** | Index-based, no GC interaction | Fixed-capacity pools with ID-based lookup |

**Array-backed pool pattern:**

```
Pool:
  Object[] slots = new Object[capacity]   // allocated at startup

  acquire(id):
    return slots[id]                       // O(1), no allocation

  release(id):
    slots[id].reset()                      // clear state, keep object
```

This pattern is ideal for order books where each order has a unique numeric ID that can serve as the pool index.

**Anti-patterns:**
- Pool that allocates on exhaustion (defeats the purpose)
- Pool with `synchronized` acquire/release (contention on hot path)
- Pool with `Map<K,V>` backing (allocates Map.Entry nodes)

---

## Tactic 2: Data Structure Selection

On the hot path, data structure choice determines per-operation cost. The right structure depends on the access pattern.

### Lookup Structures

| Structure | Lookup | Insert | Remove | Allocation per Op | When to Use |
|-----------|--------|--------|--------|-------------------|-------------|
| **Array (index-based)** | O(1) | O(1) | O(1) | Zero | Fixed-size, integer-keyed (order pools, instrument arrays) |
| **Open-addressing hash map** | O(1) amortized | O(1) amortized | O(1) amortized | Zero (no Entry nodes) | Variable-size, integer-keyed (Agrona `Int2ObjectHashMap`, `Long2ObjectHashMap`) |
| **Chaining hash map** (`HashMap`) | O(1) amortized | O(1) amortized | O(1) amortized | One `Entry` node per insert | **Avoid on hot path** — allocates per insert |
| **Sorted tree** (`TreeMap`) | O(log n) | O(log n) | O(log n) | One `Entry` node per insert | Price-level ordering in order books — allocation is per new price level, not per order |

### Queue Structures

| Structure | Producers | Consumers | Bounded | Allocation | When to Use |
|-----------|-----------|-----------|---------|------------|-------------|
| **SPSC ring buffer** | 1 | 1 | Yes | Zero | Matching → session outbound, matching → market data |
| **MPSC ring buffer** | N | 1 | Yes | Zero | Session threads → matching inbound |
| **Unbounded queue** (`ConcurrentLinkedQueue`) | N | N | No | One node per enqueue | **Avoid on hot path** — allocates per enqueue |

### Key Design Decisions

**Primitive vs. boxed keys:** `HashMap<Long, V>` boxes the `long` key into a `Long` object on every `get()` and `put()`. Use `LongHashMap<V>` or `Long2ObjectHashMap<V>` (Agrona) for zero-boxing lookups.

**String keys on hot path:** String hashing is O(length) and String creation allocates. Convert String identifiers (symbols, ClOrdIDs) to integer IDs at the system boundary (session layer). The hot path uses only integer lookups.

**TreeMap for order books:** `TreeMap` allocates a node per `put()`. In an order book, `put()` occurs when a new price level is created — not on every order. Orders at the same price level are appended to a queue at that level. This makes `TreeMap` allocation proportional to the number of distinct price levels, not the number of orders.

---

## Tactic 3: Buffer Ownership Protocol

When data crosses thread boundaries without copying, ownership must be explicit.

### The Problem

```
Thread A writes to buffer → enqueues reference → Thread B reads from buffer
                                                      ↕
Thread A writes next message to same buffer    ← RACE CONDITION
```

### Ownership Models

| Model | How It Works | Latency Cost | Safety |
|-------|-------------|--------------|--------|
| **Transfer** | Writer relinquishes buffer after enqueue. Reader owns it until done. | Zero copy. Lowest latency. | Safe if protocol is followed. Violation = silent corruption. |
| **Copy-on-enqueue** | Writer copies data into queue's internal buffer. Writer retains original. | One `memcpy` per message. Adds microseconds. | Always safe. |
| **Double buffer** | Writer alternates between two buffers. Enqueues reference to the "done" buffer while writing to the other. | Zero copy. Requires two buffers per channel. | Safe by construction. |
| **Immutable message** | Writer creates an immutable snapshot. Reader reads freely. | One allocation per message. | Always safe. **Avoid on hot path.** |

**Recommendation for matching engines:** Transfer ownership for the critical path (command and event buffers). Double buffer for off-path channels (BookChanged to market data). Copy-on-enqueue for cross-process communication (serialization is already a copy).

---

## Tactic 4: Bounded Work on the Hot Path

Every operation on the hot path must have a documented worst-case time that does not grow with system state.

### Common Sources of Unbounded Work

| Source | Why It's Unbounded | Mitigation |
|--------|-------------------|------------|
| **Cascade triggers** (stop orders) | One fill triggers N stops, each producing more fills | Document maximum cascade depth. Reject or defer beyond limit. |
| **Book traversal for depth** | Building a depth-N snapshot traverses N price levels after every fill | Use iterator (amortized O(1) per level), not repeated `higherEntry()` (O(log n) per level). Consider emitting only when top-of-book changes. |
| **Queue drain loops** | Draining all pending items from a queue before processing | Limit drain batch size. Process up to K items per loop iteration. |
| **Hash map resize** | When load factor exceeds threshold, the map rehashes all entries | Pre-size maps to expected capacity. Use open-addressing maps that resize less aggressively. |
| **Log writes** | Synchronous log write on critical path | Move logging off critical path (enqueue to async log consumer). |

### Documenting Bounds

For each hot-path operation, the design should state:

```
Operation: StopList.checkTriggers(lastPx)
Best case: O(1) — no stops at this price
Worst case: O(k) where k = number of stops triggered at this price
Bound: k ≤ MAX_CASCADE_DEPTH (configurable, default 10)
On bound exceeded: remaining stops deferred to next drain cycle
```

---

## Tactic 5: Mechanical Sympathy

Design with awareness of the hardware the software runs on.

### Cache-Line Awareness

| Concept | Detail | Impact |
|---------|--------|--------|
| **Cache line size** | 64 bytes on x86 | Data accessed together should fit in the same cache line |
| **False sharing** | Two threads write to different fields in the same cache line → both cores invalidate | Pad hot fields to cache-line boundaries |
| **Sequential access** | Arrays are cache-friendly (prefetcher predicts next access). Linked structures are not. | Prefer arrays and array-backed structures on hot path |

**False sharing example:**

```
// BAD: producer_counter and consumer_counter in same cache line
struct QueueState {
    long producer_counter;    // written by producer thread
    long consumer_counter;    // written by consumer thread
}

// GOOD: padded to separate cache lines
struct QueueState {
    long producer_counter;
    long[7] _pad1;            // 56 bytes padding → next field in new cache line
    long consumer_counter;
    long[7] _pad2;
}
```

### Memory Access Patterns

| Pattern | Cache Behavior | Example |
|---------|---------------|---------|
| **Sequential scan** | Prefetcher effective, cache warm | Array iteration, ring buffer drain |
| **Random access** | Cache misses likely | HashMap lookup (chasing pointers), TreeMap traversal |
| **Strided access** | Prefetcher partially effective | Struct-of-arrays access patterns |

**Implication for order books:** The `TreeMap` backing an order book has pointer-chasing access (tree nodes are scattered in memory). This is acceptable because order book operations are O(log n) with small n (number of price levels), keeping the working set in L2/L3 cache. If the number of price levels grows large (thousands), consider a cache-friendlier sorted structure.

### Branch Prediction

| Pattern | Prediction | Latency Impact |
|---------|-----------|----------------|
| **Consistent branches** (always taken or never taken) | Predicted correctly after first few iterations | Negligible |
| **Data-dependent branches** (taken based on runtime data) | Mispredicted frequently | 10-20 cycles per mispredict |
| **Polymorphic dispatch** (virtual method call) | Predicted if monomorphic at the call site | See JVM Optimization reference for JIT implications |

---

## Tactic 6: Latency Measurement

You cannot optimize what you don't measure. But measurement itself has a cost.

### Measurement Points

| Point | What to Measure | Mechanism |
|-------|----------------|-----------|
| **End-to-end** | FIX message in → ExecutionReport out | Timestamped at network layer (kernel bypass) or FIX layer |
| **Per-stage** | Each stage of the critical path | Off-heap counters (Agrona `CountersManager`), sampled |
| **Queue depth** | Items pending in each queue | Polled by metrics thread (off-path) |
| **GC pauses** | Duration and frequency of stop-the-world pauses | JVM flags (`-Xlog:gc`), Agrona `EpochClock` drift detection |

### Sampling to Reduce Overhead

Measuring every operation adds overhead to every operation. Sample instead:

| Strategy | Overhead | Accuracy |
|----------|----------|----------|
| Every Nth operation | 1/N of full overhead | Misses short-lived spikes between samples |
| Random sampling (p=0.01) | ~1% of full overhead | Statistically representative, misses nothing systematically |
| HDR Histogram (off-path) | One volatile write per op (counter increment) | Full distribution (p50, p99, p99.9). Histogram maintenance is off-path. |

**Recommendation:** Use HDR Histogram for latency distribution. Record timestamps in the hot path (one volatile write to an off-heap counter). Compute histogram buckets in an off-path metrics thread.

### Coordinated Omission

A common benchmarking error: if the system is slow, the benchmark sends fewer requests, making the slow period appear shorter in the results.

**Mitigation:** Record the *intended* send time, not the *actual* send time. Measure latency as `response_time - intended_send_time`. This captures the full impact of slow periods.

---

## Practical Recommendations by Component Type

### Matching Engine (Hot Path)

| Concern | Recommendation |
|---------|---------------|
| Allocation | Zero per operation. Pre-allocate all objects at startup. Pool for orders. Flyweight for messages. |
| Data structures | `TreeMap` for price levels (allocation only on new level). Array-backed pool for orders. Agrona `Long2ObjectHashMap` for lookups. |
| Buffer ownership | Transfer ownership for command/event buffers. Double buffer for BookChanged. |
| Work bounds | Document worst case for: stop cascade, book depth traversal, queue drain batch. |
| Measurement | Off-heap counters, sampled. HDR Histogram computed off-path. |

### Session Layer (Warm Path)

| Concern | Recommendation |
|---------|---------------|
| Allocation | Tolerated but minimized. FIX parsing allocates (acknowledged). Convert Strings to integer IDs at boundary. |
| Data structures | Standard `HashMap` acceptable for session-scoped lookups. Avoid on shared cross-thread structures. |
| Pre-trade validation | Every check must be O(1). No I/O. No blocking. No cross-thread contention (use thread-local or sharded stores). |
| Queue interaction | Non-blocking enqueue to matching queue. Defined behavior on queue-full (reject order, not spin-wait). |

### Off-Path Components (Audit, Market Data, Metrics)

| Concern | Recommendation |
|---------|---------------|
| Allocation | Acceptable. GC impact is shared — keep total allocation rate low. |
| Queue overflow | Must never block the matching thread. Drop or apply backpressure to the off-path consumer, not the producer. |
| Batching | Batch operations for throughput (aggregate market data snapshots, batch audit writes). |
