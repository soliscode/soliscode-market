# Low Latency — JVM Optimization Patterns

## The JVM Latency Problem

The JVM introduces latency sources not present in native code: garbage collection pauses, JIT compilation pauses, class loading, and abstraction overhead from virtual dispatch. Low-latency JVM design is the discipline of working *with* the JVM's optimizations rather than against them.

---

## Pattern 1: GC Tuning for Low Latency

### GC Fundamentals

Every heap allocation contributes to GC pressure. When GC runs, it pauses all application threads (stop-the-world) or competes for CPU (concurrent collectors). The hot path's latency target determines the acceptable GC pause budget.

| Collector | Max Pause Target | Throughput | When to Use |
|-----------|-----------------|------------|-------------|
| **ZGC** | <1ms (sub-millisecond) | ~95% of G1 | Ultra-low-latency systems. Concurrent, region-based, colored pointers. |
| **Shenandoah** | <10ms | ~95% of G1 | Low-latency systems on OpenJDK. Concurrent compaction. |
| **G1** | 10-200ms (configurable target) | High | General-purpose. `-XX:MaxGCPauseMillis` controls target. |
| **Parallel GC** | 100ms+ | Highest | Throughput-oriented batch systems. **Avoid for latency-sensitive.** |
| **Epsilon (No-Op GC)** | Zero pauses | N/A (no collection) | Testing, benchmarking, or systems with zero allocation rate. Heap fills and JVM exits. |

### GC Strategy for Matching Engines

**Primary approach:** Minimize allocation rate so GC rarely runs.

| Lever | Mechanism |
|-------|-----------|
| Zero allocation on hot path | Pre-allocation, pooling, flyweights (see Tactics reference) |
| Minimize session-thread allocation | Reuse FIX message buffers where possible. Accept some allocation for FIX parsing. |
| Large young generation | `-Xmn` — if young gen is large relative to allocation rate, minor GC is infrequent |
| Tenuring threshold | `-XX:MaxTenuringThreshold=1` — promote survivors quickly. Short-lived objects die in young gen. Long-lived (pools, books) promote once and stay. Reduce copying. |
| Heap sizing | `-Xms` = `-Xmx` — pre-allocate all heap at startup. No runtime expansion pauses. |

**Secondary approach:** Choose a low-pause collector as a safety net.

```
-XX:+UseZGC -XX:+ZGenerational
-Xms4g -Xmx4g
-Xmn2g
-XX:MaxTenuringThreshold=1
```

### Measuring GC Impact

| Metric | How to Measure | Target |
|--------|---------------|--------|
| GC pause frequency | `-Xlog:gc:file=gc.log:time,level,tags` | < 1 pause per minute under normal load |
| GC pause duration | GC log or `GarbageCollectorMXBean` | < 1ms p99 (with ZGC) |
| Allocation rate | `-Xlog:gc+alloc` or JFR `jdk.ObjectAllocationInNewTLAB` | < 100 MB/s for the entire JVM |
| Time in GC | `GarbageCollectorMXBean.getCollectionTime()` | < 1% of wall time |

---

## Pattern 2: JIT Compilation Patterns

The JIT compiler optimizes frequently-executed code ("hot" methods) at runtime. Low-latency design leverages JIT optimizations and avoids patterns that inhibit them.

### Inlining

The most impactful JIT optimization. The JIT replaces a method call with the method's body, eliminating call overhead and enabling further optimizations (constant folding, dead code elimination).

**Inlining requirements:**
- Method must be small enough (default: <325 bytecodes for hot methods, <35 for non-hot)
- Call site must be monomorphic or bimorphic (see below)
- Method must not be `native` or contain exception handlers that the JIT can't inline

**Design implications:** Keep hot-path methods small. If a method exceeds the inlining threshold, the JIT won't inline it even if it's hot. Split large methods into smaller helper methods that the JIT can individually inline.

### Monomorphic, Bimorphic, and Megamorphic Call Sites

When the JIT sees an interface or virtual method call, it profiles the receiver type:

| Profile | Types Seen | JIT Behavior | Call Cost |
|---------|-----------|-------------|-----------|
| **Monomorphic** | 1 type | Devirtualizes + inlines | ~0 (eliminated) |
| **Bimorphic** | 2 types | Type-check + inline both paths | ~2-5ns (branch) |
| **Megamorphic** | 3+ types | Virtual dispatch table lookup | ~5-15ns (cache miss possible) |

**Design implications for matching engines:**

| Interface | On Hot Path? | How to Keep Monomorphic |
|-----------|-------------|------------------------|
| `MatchingEngine` | Yes | Only one implementation loaded per instrument processor. If `ClobMatchingEngine` is the only impl, the call is monomorphic. |
| `Transport<C,E>` | Yes (session thread) | Topology selection loads only one transport implementation per JVM. Don't load `InProcessTransport` and `SocketTransport` simultaneously. |
| `Codec<C,E>` | Yes (session thread) | Same — load only one codec per JVM. |
| `PreTradeValidator` steps | Yes (session thread) | If 25 validators share a common interface and are called through the same call site, the site is megamorphic. Use a flat array of concrete types with direct method calls, or hand-unroll the chain. |

### Escape Analysis

The JIT can eliminate heap allocation for objects that don't "escape" the method — they're used locally and then discarded.

**What escapes:**
- Assigned to a field
- Passed to a method that stores it
- Returned from the method
- Enqueued to a collection

**What doesn't escape:**
- Created, used, and discarded within one method (or inlined method chain)
- Iterators over small arrays (if the loop is inlined)

**Design implication:** If the JIT can prove an object doesn't escape, it allocates it on the stack (or eliminates it entirely). This means some "allocations" in source code are free at runtime — but only if the JIT can prove non-escape. Don't rely on escape analysis for correctness; treat it as a bonus.

### Warm-Up

The JIT compiles methods after they're executed a threshold number of times (C1: ~1,500, C2: ~10,000 invocations). Before compilation, methods run in the interpreter — 10-100× slower.

| Strategy | How It Works | When to Use |
|----------|-------------|-------------|
| **Warm-up period** | Process synthetic traffic before accepting real traffic. Delays readiness. | Standard for latency-sensitive systems. |
| **ReadyNow / CDS** | Azul Zing ReadyNow saves JIT profiles from previous runs. OpenJDK CDS shares class metadata. | Production systems with fast restart requirements. |
| **Tiered compilation** | `-XX:+TieredCompilation` (default). C1 compiles quickly, C2 optimizes aggressively later. | Always on. No reason to disable. |
| **AOT (GraalVM native-image)** | Pre-compiles to native code. No warm-up. | Trades peak performance (no profile-guided optimization) for instant readiness. Not recommended for matching engines that benefit from PGO. |

**Warm-up procedure for matching engines:**

```
1. Start JVM with production heap/GC settings
2. Load all classes (class loading triggers JIT)
3. Process 50,000-100,000 synthetic orders per instrument
4. Trigger full GC to promote surviving objects to old gen
5. Verify GC log shows no further minor GCs
6. Open FIX acceptors for real traffic
```

---

## Pattern 3: Off-Heap Memory

Data stored outside the Java heap is invisible to GC. No scanning, no compaction, no pauses.

### Off-Heap Mechanisms

| Mechanism | API | Use Case |
|-----------|-----|----------|
| **`DirectByteBuffer`** | `ByteBuffer.allocateDirect()` | Network I/O buffers, SBE message encoding/decoding |
| **`Unsafe.allocateMemory()`** | `sun.misc.Unsafe` | Low-level off-heap data structures (Agrona maps, counters) |
| **Memory-mapped files** | `FileChannel.map()` / `MappedByteBuffer` | Chronicle Queue, Chronicle Map, persistent data structures |
| **Foreign Memory API** | `MemorySegment` (Java 22+, Panama) | Modern replacement for Unsafe. Bounds-checked, safer. |

### Off-Heap Data Structures

| Structure | Library | Mechanism |
|-----------|---------|-----------|
| `Long2ObjectHashMap` | Agrona | Open-addressing hash map, keys stored off-heap |
| `CountersManager` | Agrona | Off-heap atomic counters for metrics |
| Chronicle Map | Chronicle | Persistent off-heap hash map, memory-mapped |
| Chronicle Queue | Chronicle | Persistent off-heap append-only log, memory-mapped |

### Off-Heap Trade-Offs

| Benefit | Cost |
|---------|------|
| Invisible to GC | Manual lifecycle management (must free memory) |
| No compaction pauses | No bounds checking (Unsafe) — buffer overrun = JVM crash |
| Predictable access latency | More complex code (offsets, manual serialization) |
| Persistent (memory-mapped) | Platform-dependent behavior (page faults, OS page cache) |

### GC Interaction with Off-Heap

Off-heap memory is not *completely* free from GC interaction:

- `DirectByteBuffer` objects are GC-managed (the buffer *reference* is on-heap, the data is off-heap). When the `DirectByteBuffer` is collected, the off-heap memory is freed via `Cleaner`.
- If many `DirectByteBuffer`s are allocated and discarded, GC must run to free them. Pre-allocate and reuse.
- Agrona `Long2ObjectHashMap` stores *values* as on-heap object references. The values are still GC-scanned. Only the keys and hash table structure are off-heap.

---

## Pattern 4: Cache-Line Optimization in the JVM

### Object Layout

The JVM lays out object fields with alignment padding. On 64-bit JVMs with compressed oops:

```
Object header:    12 bytes (mark word + klass pointer)
Fields:           laid out by the JVM (not necessarily in source order)
Padding:          to 8-byte alignment

Total for a simple object with one long field:
  12 (header) + 4 (padding) + 8 (long) = 24 bytes
```

### False Sharing Prevention

Use `@Contended` (JDK internal) or manual padding to separate fields that are written by different threads.

```
// Conceptual — separate hot fields into different cache lines
class QueueCounters {
    volatile long producerSequence;
    // 56 bytes of padding (7 longs) to fill the rest of the 64-byte cache line
    long p1, p2, p3, p4, p5, p6, p7;

    volatile long consumerSequence;
    long c1, c2, c3, c4, c5, c6, c7;
}
```

**Note:** The JVM may reorder fields. To guarantee layout, use `Unsafe` with explicit offsets, or use Agrona's `AbstractConcurrentSequence` which handles padding correctly.

### Array of Structs vs. Struct of Arrays

```
// Array of Structs (AoS) — standard Java: Object[] with fields per object
OrderEntry[] orders;  // orders[i].price, orders[i].qty, orders[i].side

// Struct of Arrays (SoA) — parallel arrays
long[] prices;        // prices[i]
long[] quantities;    // quantities[i]
byte[] sides;         // sides[i]
```

| Layout | Cache Behavior | When to Use |
|--------|---------------|-------------|
| **AoS** | Accesses all fields of one item (cache-friendly for per-item operations) | Standard OOP. Use when processing one item at a time. |
| **SoA** | Accesses one field across all items (cache-friendly for columnar scans) | Use when scanning one field across many items (e.g., checking all prices for a trigger). |

For matching engines, AoS (object per order) is standard because the common operation is processing one order (match, cancel, replace).

---

## Pattern 5: Benchmarking

### JMH (Java Microbenchmark Harness)

The standard framework for JVM microbenchmarking. Handles warm-up, dead-code elimination, and compiler optimization pitfalls.

| Pitfall | JMH Mitigation |
|---------|---------------|
| Dead code elimination (JIT removes code whose result is unused) | `Blackhole.consume()` |
| Constant folding (JIT pre-computes results of constant inputs) | `@State` objects with non-constant fields |
| Loop optimization (JIT optimizes benchmark loop differently than real code) | JMH's `@Benchmark` method runs per invocation |
| Warm-up variance | `@Warmup(iterations=N)` before measurement |

### What to Benchmark

| Benchmark | What It Measures | Expected Range |
|-----------|-----------------|----------------|
| Single order submit (no match) | OrderBook.insert + book update | 100-500ns |
| Single order match (one fill) | OrderBook.match + fill event | 200-1000ns |
| Queue enqueue/dequeue round-trip | MPSC enqueue + SPSC dequeue | 50-200ns |
| SBE encode/decode | Flyweight wrap + field read/write | 20-100ns |
| Chronicle Queue append | Memory-mapped write | 100ns-1µs |
| Pre-trade validation (all checks) | 25 O(1) checks | 500ns-2µs |

### Coordinated Omission in System-Level Benchmarks

See the Tactics reference for coordinated omission. In JMH, use `@BenchmarkMode(Mode.SampleTime)` to measure per-invocation latency distribution, and HDR Histogram for system-level tests.

---

## Practical Checklist for JVM Low-Latency Design

### Hot Path

- [ ] Zero allocation per operation (pre-allocated pools, flyweights, reused buffers)
- [ ] All call sites are monomorphic (one implementation per interface on the hot path)
- [ ] No locks, no synchronized blocks, no CAS contention
- [ ] All inter-thread communication via lock-free queues
- [ ] Bounded work per operation (documented worst case)
- [ ] Off-heap counters for metrics (no on-heap allocation for measurement)

### GC

- [ ] ZGC or Shenandoah selected
- [ ] Heap pre-allocated (`-Xms` = `-Xmx`)
- [ ] Young generation sized for allocation rate
- [ ] Tenuring threshold set low (1-2)
- [ ] GC log enabled and monitored

### JIT

- [ ] Warm-up procedure processes synthetic traffic before accepting real traffic
- [ ] Hot methods are small enough to inline (<325 bytecodes)
- [ ] No megamorphic call sites on the hot path
- [ ] Tiered compilation enabled (default)

### Threading

- [ ] Matching thread pinned to isolated core
- [ ] Busy-spin wait strategy for matching thread
- [ ] Thread-per-instrument with no shared mutable state
- [ ] Shutdown sequence drains all queues before stopping consumers
