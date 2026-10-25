# HOWTO: Concurrency

> Guide for the agent responsible for populating [concurrency.md](concurrency.md).

---

## 1. Purpose

Defines the system-wide threading model, inter-thread communication mechanisms, memory ordering guarantees, allocation strategy per execution path, and shutdown protocol. This is the single source of truth for how threads, queues, and memory interact.

**Consumers:** Module design agents use this to specify threading contracts for their classes. The assembly-and-config agent uses it to wire thread pools and queues. The test infrastructure agent uses it to design concurrency test harnesses. The traceability agent verifies that quality requirements for latency and throughput are addressed by the threading model.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Solution strategy | `system/solution-strategy.md` | High-level threading approach |
| Architecture (runtime view) | `system/runtime-view.md` | Data flows that imply thread boundaries |
| Quality requirements | `system/quality-requirements.md` | Latency, throughput, and allocation constraints |
| Building block view | `system/building-block-view.md` | Components that need separate threads |
| Tech stack | `tech/reference/tech-stack.md` | Queue and concurrency libraries available |
| System ADRs | `system/decisions/*.md` | Architectural decisions on threading |
| Human designer | Conversation | Thread count, shutdown ordering |

## 3. Process

1. **Identify threads.** From the runtime view and solution strategy, list every thread or thread pool. For each, identify the owning module, responsibility, and count.
2. **Define ownership rules.** For each piece of mutable state, assign exactly one owning thread. State the rule explicitly. Shared-nothing is the default; any sharing requires justification and a synchronization mechanism.
3. **Design inter-thread communication.** For each pair of threads that exchange data, specify the mechanism (SPSC queue, MPSC queue, shared memory with fences, etc.) and ordering guarantee.
4. **Specify memory ordering.** For any lock-free structures or fence-based communication, document the required ordering (acquire/release, sequentially consistent, etc.) and why it's sufficient.
5. **Define allocation strategy.** For each execution path (hot path, warm path, cold path), state the allocation policy and the mechanism that enforces it.
6. **Design the shutdown protocol.** Specify the order in which threads are stopped and how in-flight work is drained.

**When to involve the human designer:** Threading model decisions are architecturally significant. Present options with trade-offs and recommend. Never ask "How many threads should we use?" without analyzing the workload.

**How to present decisions:** "For the matching engine threading model, the options are: (1) Single global thread — simplest, used by LMAX Exchange, limits throughput to one core but guarantees total ordering of all operations. (2) Thread-per-instrument — maximum parallelism with no locking, used by most multi-instrument exchanges, but requires a dispatcher to route commands. (3) Thread pool with locks — standard concurrent programming, but locking on the hot path adds latency and jitter. Given the multi-instrument scope and the allocation-free constraint (Q-3), I recommend thread-per-instrument with SPSC queues from JCTools for inter-thread communication. Each instrument's OrderBook is owned exclusively by its thread, eliminating all locking on the hot path."

## 4. Section-by-Section Guidance

### Section 1: Threading Model

- **What it captures:** Every thread/pool with its owner, responsibility, and count.
- **How to populate:** Derive from the runtime view's data flow — each stage in the pipeline that needs isolation is a candidate for a separate thread. For each thread, identify the module that owns it and what it does. Count may be fixed or configurable. When count depends on the workload, propose a formula: "One InstrumentProcessor thread per instrument shard. Default shard count = number of available processors. This matches the standard approach for sharded matching engines."
- **Completeness check:** Every stage in the runtime data flow has an assigned thread. Every thread has an owning module.

### Section 2: Thread Ownership Rules

- **What it captures:** Which data is owned by which thread, and what sharing rules apply.
- **How to populate:** For each mutable data structure in the system (order books, session state, queues), assign exactly one owning thread. State the rule as a constraint: "Each instrument's OrderBook is owned by exactly one InstrumentProcessor thread — no other thread may read or write it." When data must be accessed by multiple threads, specify the synchronization mechanism and justify it: "Session state is accessed by the FIX acceptor thread (writes) and the matching result thread (reads for response routing). I recommend using a concurrent map with read-heavy optimization (e.g., `ConcurrentHashMap`) since session lookups are far more frequent than session creation."
- **Completeness check:** Every mutable data structure has a thread owner. No data is accessed by multiple threads without a documented synchronization mechanism.

### Section 3: Inter-Thread Communication

- **What it captures:** Mechanisms for data exchange between threads.
- **How to populate:** For each pair of threads that need to exchange data, specify the producer, consumer, mechanism, and ordering guarantee. Common mechanisms: SPSC ring buffer (single producer, single consumer — fastest), MPSC queue (multiple producers, single consumer), shared atomic variable. Choose based on the cardinality: "Commands flow from the sequencer (single producer) to each InstrumentProcessor (single consumer), so SPSC queues from JCTools are ideal — they're the fastest inter-thread mechanism with proven use in LMAX and Aeron."
- **Completeness check:** Every data flow between threads has a mechanism. No data crosses thread boundaries without a documented channel.

### Section 4: Memory Ordering

- **What it captures:** Memory ordering constraints for lock-free operations.
- **How to populate:** Only needed if the design uses lock-free structures, fences, or relaxed atomics. For each operation, specify the ordering and why it's sufficient. Standard approach: "SPSC queues use release/acquire semantics on the sequence counter — the producer releases (making all prior writes visible) and the consumer acquires (seeing all prior writes). This is sufficient because data is written before the sequence is advanced." If the project uses standard concurrent collections with built-in guarantees, a simple statement suffices: "All inter-thread communication uses JCTools SPSC queues, which provide release/acquire semantics internally. No additional memory ordering is needed."
- **Completeness check:** Every lock-free operation has ordering specified. The ordering is justified as sufficient.

### Section 5: Allocation Strategy

- **What it captures:** Which execution paths allocate and which don't, with enforcement mechanisms.
- **How to populate:** Derive from quality requirements. Common tiering: hot path (zero allocation — object pools, flyweights, pre-allocated buffers), warm path (minimal allocation — reusable buffers), cold path (normal allocation). For each tier, name the mechanism: "Hot path: zero allocation enforced by — (a) pre-allocated MutableDirectBuffer for message encoding, (b) OrderBook uses a pool of Order objects recycled on cancel/fill, (c) MatchingResult is a flyweight over a pre-allocated buffer." Propose allocation testing: "I recommend JMH allocation tests (`-prof gc`) to verify zero-allocation claims. Most low-latency Java systems include these as CI gates."
- **Completeness check:** Every execution path has a named allocation policy. Zero-allocation claims specify the enforcement mechanism.

### Section 6: Shutdown Protocol

- **What it captures:** How threads are stopped and in what order.
- **How to populate:** Design the shutdown sequence to prevent data loss and deadlocks. Common approach: (1) stop accepting new work, (2) drain in-flight work through the pipeline, (3) shut down threads in reverse startup order. For each step, specify what happens: "Step 1: Close the FIX acceptor — no new connections or messages. Step 2: Send a poison pill through each SPSC queue — when the InstrumentProcessor sees it, it finishes its current command and stops. Step 3: Wait for all InstrumentProcessors to complete (with timeout). Step 4: Flush the audit log."
- **Completeness check:** Every thread from Section 1 has a shutdown step. The order prevents in-flight data loss. A timeout handles threads that don't stop cleanly.

## 5. Quality Criteria

- [ ] Every thread/pool has an owner, responsibility, and count
- [ ] Every mutable data structure has exactly one owning thread
- [ ] Inter-thread communication mechanisms are specified for every data flow between threads
- [ ] Lock-free operations have memory ordering specified and justified
- [ ] Allocation strategy is defined for hot, warm, and cold paths
- [ ] Zero-allocation claims specify enforcement mechanisms
- [ ] Shutdown protocol covers all threads with an ordered sequence
- [ ] Quality requirements for latency and throughput are addressed by the design

## 6. Common Pitfalls

- **Hidden sharing:** Data that appears thread-local but is actually accessed by multiple threads (e.g., a shared reference data map). Audit every data structure for cross-thread access.
- **Over-synchronizing:** Adding locks "just in case" destroys performance on the hot path. If the ownership model is correct, no locks are needed on the hot path.
- **Missing shutdown ordering:** Shutting down threads in arbitrary order can cause deadlocks (thread A waits for thread B's response, but B is already stopped). Design the shutdown sequence carefully.
- **Allocation claims without verification:** Saying "no allocation" without a test mechanism is hope, not engineering. Include allocation testing in the strategy.
- **Ignoring backpressure:** What happens when a producer is faster than a consumer? The queue fills up. Document the backpressure strategy for each inter-thread channel.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Threading contracts for their classes | Sections 1, 2 |
| Assembly-and-config agent | Thread pools and queues to wire | Sections 1, 3 |
| Test infrastructure agent | Concurrency test harnesses and helpers | Sections 2, 3 |
| Traceability agent | Mapping of quality requirements to threading design | All sections |
| Observability agent | Thread-level metrics to instrument | Section 1 |
