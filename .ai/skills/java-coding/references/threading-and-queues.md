# Low Latency — Threading and Queue Patterns

## The Threading Problem

In a latency-sensitive system, threading decisions determine whether the hot path runs uncontested or contends with other work. The goal: give the latency-critical thread exclusive, uninterrupted access to its data and CPU core.

---

## Pattern 1: Single-Writer Principle

The most important threading pattern for low-latency systems. Each mutable data structure is written by exactly one thread. No locks, no CAS, no contention.

```
Thread A (matching):    writes to OrderBook, StopList, OrderManager
Thread B (session 1):   writes to SessionState-1, reads from SPSC-out-1
Thread C (session 2):   writes to SessionState-2, reads from SPSC-out-2
Thread D (market data): reads from SPSC-bookchanged, writes to DepthCache
```

### How Data Crosses Thread Boundaries

If Thread A produces data that Thread B needs, the data must cross a thread boundary without shared mutable state:

| Mechanism | Contention | Allocation | Latency | When to Use |
|-----------|-----------|------------|---------|-------------|
| **Lock-free queue** (SPSC/MPSC) | None (single-writer per side) | Zero (ring buffer) | Sub-microsecond | Primary mechanism for all inter-thread data flow |
| **Volatile field** | Memory barrier on write | Zero | Nanoseconds | Single-value signals (flags, counters, timestamps) |
| **CAS (compare-and-swap)** | Retry on contention | Zero | Nanoseconds to microseconds | Atomic counters, sequence numbers |
| **Lock (`synchronized`, `ReentrantLock`)** | Blocks on contention | Zero (but may cause OS context switch) | Microseconds to milliseconds | **Avoid on hot path.** Acceptable for initialization, configuration changes. |
| **Copy** | None (each thread has its own copy) | One allocation per copy | Microseconds | When shared mutable state cannot be avoided and the data is small |

### Single-Writer Violations to Watch For

| Violation | Impact | Fix |
|-----------|--------|-----|
| Two threads updating the same counter | Lost updates, cache-line bouncing | Use atomic counter, or partition counter per thread and sum off-path |
| Session thread reading order state while matching thread writes | Torn reads, stale data | Route all order state reads through the matching thread's event output |
| Metrics thread reading matching thread's data structures | Stale reads at best, corruption at worst | Export metrics via off-heap counters, not direct struct access |
| Snapshot thread reading order book while matching thread writes | Inconsistent snapshot | Snapshot on the matching thread (cooperative), or use COW (fork-based) |

---

## Pattern 2: Lock-Free Queues

The primary inter-thread communication mechanism. No locks, no allocation, bounded latency.

### Queue Types by Cardinality

| Type | Producers | Consumers | Implementation | Use Case |
|------|-----------|-----------|----------------|----------|
| **SPSC** (Single Producer, Single Consumer) | 1 | 1 | Two atomic counters (head, tail) on separate cache lines | Matching → session outbound, matching → market data, matching → audit |
| **MPSC** (Multiple Producer, Single Consumer) | N | 1 | CAS on tail, single reader on head | Session threads → matching inbound |
| **MPMC** (Multiple Producer, Multiple Consumer) | N | N | CAS on both head and tail | Rare in latency-critical systems — higher contention |

### Ring Buffer Mechanics

```
Buffer: fixed-size array, power-of-2 length
Head:   read position (consumer advances)
Tail:   write position (producer advances)

Enqueue (producer):
  if (tail - head == capacity) → FULL (backpressure)
  buffer[tail & (capacity-1)] = item
  tail++  (volatile write / lazySet)

Dequeue (consumer):
  if (head == tail) → EMPTY (wait or return)
  item = buffer[head & (capacity-1)]
  head++  (volatile write / lazySet)
```

**Key properties:**
- No allocation (array pre-allocated, items written in place)
- No locks (single-writer on each counter)
- Bounded (fixed capacity, backpressure when full)
- Cache-friendly (sequential array access)

### Queue Sizing

| Factor | Guidance |
|--------|----------|
| **Capacity** | Power of 2 (enables bitwise modulo). Size for burst absorption, not average throughput. |
| **Too small** | Producer hits full queue frequently → backpressure or dropped messages |
| **Too large** | Wastes memory, increases worst-case drain latency, items may be stale by the time they're consumed |
| **Rule of thumb** | 2-4× the expected burst size. For a matching engine: inbound queue = 2× max concurrent sessions × burst depth per session. |

### Backpressure Policies

When the queue is full, the producer must do something. The choice defines the system's behavior under load.

| Policy | Producer Behavior | Latency Impact | Data Loss |
|--------|------------------|----------------|-----------|
| **Spin-wait** | Producer spins until space available | Producer thread blocked. If producer is a session thread, FIX client sees increased latency. | None |
| **Yield** | `Thread.yield()` then retry | Lower CPU usage than spin, higher latency | None |
| **Reject** | Return failure to caller | Immediate — no wait | Producer handles rejection (e.g., reject the order) |
| **Drop oldest** | Overwrite the oldest unread item | None for producer | Consumer misses items. Acceptable for market data (stale data is less useful than current data). |
| **Block** | `park()` or `wait()` | Unbounded — depends on consumer speed | None. **Avoid on hot path** — blocking can stall the matching thread. |

**Recommendation:**
- Inbound (session → matching): **Reject**. If the matching engine can't keep up, reject the order with a capacity error. Never stall the matching thread.
- Outbound (matching → session): **Spin-wait with bounded retry, then drop**. A slow FIX client should not stall the matching thread. If the outbound queue is full after N spins, log and drop the event.
- Off-path (matching → audit/market data): **Drop oldest** or **reject**. Off-path consumers must never backpressure the matching thread.

---

## Pattern 3: Wait Strategies

When a consumer's queue is empty, how does it wait for the next item?

| Strategy | CPU Usage | Wake Latency | When to Use |
|----------|----------|--------------|-------------|
| **Busy spin** | 100% of one core | Nanoseconds | Latency-critical consumers (matching thread). Requires dedicated core. |
| **Busy spin → yield** | High, then moderate | Nanoseconds → microseconds | Latency-sensitive with no dedicated core |
| **Busy spin → park** | High, then zero | Nanoseconds → microseconds to milliseconds | Moderate latency requirements. `LockSupport.park()` is OS-scheduled. |
| **Park immediately** | Zero when idle | Microseconds to milliseconds | Off-path consumers (audit, market data). Conserves CPU. |
| **Blocking wait** (`wait()`/`take()`) | Zero when idle | Milliseconds | **Avoid on hot path.** Acceptable for off-path batch consumers. |

### Busy Spin and Core Affinity

Busy spin is effective only when the thread has exclusive access to a CPU core. Without core affinity:
- The OS scheduler may preempt the spinning thread for another process
- Context switch adds 1-10µs of latency
- The thread may be scheduled on a different core, invalidating L1/L2 cache

**Core affinity configuration:**

| Level | Mechanism | Granularity |
|-------|-----------|-------------|
| **OS process** | `taskset` (Linux), processor affinity (Windows) | Pins process to core set |
| **JVM thread** | Agrona `ThreadAffinityStrategy`, JNA `sched_setaffinity` | Pins individual thread to core |
| **Isolated cores** | Linux `isolcpus` kernel parameter | Removes cores from OS scheduler entirely |

**Recommendation:** For the matching thread, pin to an isolated core. For session threads, pin to a core set. For off-path threads, let the OS schedule freely.

---

## Pattern 4: Thread-Per-Instrument (Shard-Nothing)

Each instrument's state is owned by a single thread. No sharing, no coordination, no contention.

```
InstrumentProcessor-1:  owns OrderBook(AAPL), StopList(AAPL), OrderManager(AAPL)
InstrumentProcessor-2:  owns OrderBook(GOOG), StopList(GOOG), OrderManager(GOOG)
InstrumentProcessor-3:  owns OrderBook(MSFT), StopList(MSFT), OrderManager(MSFT)
```

### Routing

Commands must be routed to the correct instrument processor. The router runs on the session thread.

| Routing | Mechanism | Latency |
|---------|-----------|---------|
| **Static hash** | `instrumentId % processorCount` | O(1), deterministic |
| **Lookup table** | `instrumentToProcessor[instrumentId]` | O(1), configurable |
| **Consistent hash** | Hash ring | O(log n) — unnecessary for fixed instrument sets |

**Static assignment** (lookup table) is standard for matching engines. The assignment is configured at startup and does not change during operation.

### Cross-Instrument Operations

Operations that span instruments (portfolio-level risk, cross-instrument orders) cannot run on a single instrument thread.

| Approach | How It Works | Latency |
|----------|-------------|---------|
| **Disallow** | System does not support cross-instrument operations | Zero — simplest |
| **Coordinator thread** | A separate thread gathers results from instrument threads via queues | Adds round-trips — not suitable for hot path |
| **Pre-compute on off-path** | Off-path thread aggregates instrument state periodically | Stale by definition — acceptable for risk checks, not for matching |

**Recommendation:** Matching is always per-instrument (disallow cross-instrument matching). Pre-trade risk checks that need cross-instrument state (portfolio risk) should use pre-computed, periodically-updated snapshots — never query the matching thread synchronously.

---

## Pattern 5: Sequencer Pattern

A single-threaded sequencer assigns monotonic sequence numbers to all commands before they reach the matching engine. This provides total ordering and a durable replay log.

```
Session threads (N) → MPSC queue → Sequencer (1 thread) → Command log → Matching threads (M)
```

### Why a Single Sequencer Thread

| Concern | Single Thread | Multi-Thread |
|---------|--------------|-------------|
| Ordering | Total order guaranteed | Requires distributed coordination |
| Sequence gaps | Impossible | Possible if a thread fails mid-assign |
| Throughput | Bounded by one core | Higher aggregate, but ordering is lost |
| Complexity | Minimal | Significant |

The sequencer is the serialization point. Its throughput determines the system's maximum command rate. On modern hardware, a single-threaded sequencer can process 1-10 million commands per second (depending on persistence overhead).

### Sequencer Latency Budget

| Step | Typical Latency |
|------|----------------|
| Dequeue from MPSC | 50-200ns |
| Assign sequence number | <10ns |
| Append to log (memory-mapped, no fsync) | 100-500ns |
| Append to log (with fsync) | 50-200µs (SSD) |
| Total (no fsync) | **200ns - 1µs** |
| Total (with fsync) | **50-200µs** |

The fsync policy is the dominant latency factor. See the Recovery Patterns reference for fsync trade-offs.

---

## Pattern 6: Thread Lifecycle Management

### Startup Order

Threads must start in dependency order. A consumer thread that starts before its producer's queue is initialized will fail or spin on a null reference.

```
1. Allocate all queues and buffers
2. Start consumers (they will spin on empty queues — this is safe)
3. Start producers (consumers are ready to receive)
4. Start acceptors (external connections — only after internal pipeline is ready)
```

### Shutdown Order

Shutdown is the reverse of startup, with drain semantics.

```
1. Stop acceptors (no new external connections)
2. Drain inbound queues (process all pending commands)
3. Stop producers (session threads)
4. Drain outbound queues (send all pending responses)
5. Stop consumers (matching threads, market data, audit)
6. Flush persistence (fsync command log, write final snapshot)
7. Close resources (files, sockets)
```

**Critical invariant:** Never stop a consumer before its producer's queue is drained. Items left in the queue are lost (unless the queue is persisted, e.g., command log).

### Liveness Monitoring

| Mechanism | What It Detects | Response |
|-----------|----------------|----------|
| **Heartbeat counter** | Thread increments a counter each iteration. Monitor checks periodically. | If counter hasn't advanced, thread is stuck (deadlock, infinite loop, blocking I/O). |
| **Drain-rate counter** | Items processed per second per thread | If drain rate drops to zero and queue is non-empty, thread is stuck. |
| **GC pause detection** | Compare `System.nanoTime()` before and after a sleep/yield | If delta >> expected, a GC pause or OS preemption occurred. |

---

## Comparable Systems

| System | Threading Model | Queue Type | Wait Strategy |
|--------|----------------|------------|---------------|
| LMAX Disruptor | Single-writer per consumer, ring buffer | Ring buffer (SPSC/MPSC) | Busy spin → yield → sleep |
| Aeron | Conductor thread + sender/receiver threads | Ring buffer (SPSC/MPSC) | Busy spin with idle strategy |
| Chronicle Queue | Single-writer appender, tailing readers | Memory-mapped file (append-only) | Busy spin on tailer |
| Agrona | Provides `ManyToOneRingBuffer`, `OneToOneRingBuffer` | Ring buffer | Configurable idle strategy |
| QuestDB | Per-table writer thread | Lock-free queues | Busy spin on ingestion |
