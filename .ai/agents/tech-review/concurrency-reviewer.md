# Agent: Concurrency and Allocation Reviewer

## Purpose

Verify that the tech design's threading model is safe and that the allocation-free hot path is genuinely allocation-free. This reviewer checks for race conditions, incorrect queue types, missing ownership protocols, accidental heap allocation on the matching thread, and thread lifecycle gaps.

The system's core constraint: the matching thread must not allocate heap objects per order. This reviewer enforces that constraint at the tech design level and verifies that the threading model documented in the system architecture is faithfully realized.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__references` to confirm single-writer invariants on shared fields, `mcp__jdtls__definition` to inspect queue/lock types in use, `mcp__jdtls__hover` to verify thread-safety annotations on reviewed classes
- `.ai/skills/static-analysis/static-analysis.md` — flag ErrorProne concurrency findings (GuardedBy, DoubleCheckedLocking, etc.), missing nullness annotations on shared state, and suppressed NullAway warnings on hot-path code

## Documents to Read (in order)

### System Design (constraints to enforce)

1. `docs/system-design/system/constitution.md` — NFRs N-01 through N-04 (latency, throughput, allocation-free, off-path offloading)
2. `docs/system-design/system/architecture.md` — threading model §4, queue types, thread lifecycle, shutdown sequence

### Tech Design (target to verify)

3. `docs/tech-design/reference/java-conventions.md` — data structure choices (JCTools queues, Agrona maps, pools)
4. `docs/tech-design/reference/framework-patterns.md` — SBE/JCTools/Agrona usage patterns
5. `docs/tech-design/reference/dependency-management.md` — concurrency libraries (JCTools, Agrona, Chronicle)
6. `docs/tech-design/concurrency.md` — threading design (if present)
7. All `docs/tech-design/modules/*.md` — per-module threading and data structure details (if present)

### Feature Designs (domain-specific threading)

8. `docs/system-design/features/001-clob-matching-engine/design.md` — `submit()` data structures, TreeMap, ArrayDeque
9. `docs/system-design/features/007-stop-order-trigger/requirements.md` — cascade triggers on matching thread
10. `docs/system-design/features/009-persistence/design.md` — CommandLogWriter on critical path
11. `docs/system-design/features/011-rfq-engine/design.md` — RFQ timer threads

---

## Review Checklist

### 1. Thread Ownership and Single-Writer Guarantee

The system architecture specifies single-threaded ownership per instrument: each `OrderBook` and `StopList` is owned by one `InstrumentProcessor`.

- [ ] Is it documented that no two threads ever write to the same `OrderBook`?
- [ ] Is the instrument-to-thread assignment static (configured at startup) or dynamic? If dynamic, is the reassignment protocol thread-safe?
- [ ] Does the `InstrumentProcessor` own all mutable state for its instruments (book, stop list, order manager entries)?
- [ ] Are there any shared mutable data structures accessed by multiple matching threads? If so, what synchronization mechanism is used?
- [ ] Is the `OrderManager` (order state tracking) per-instrument or global? If global, is access from multiple matching threads synchronized?

### 2. Queue Type Correctness

For each queue in the design:

| Queue | Expected Type | Writers | Reader | Verify |
|-------|--------------|---------|--------|--------|
| Session → Matching | `MpscArrayQueue` | Multiple session threads | Single matching thread | Multi-producer safe? |
| Matching → Session | `SpscArrayQueue` | Single matching thread | Single session thread | Single-producer only? |
| Matching → Market Data | `SpscArrayQueue` | Single matching thread | Market data consumer | Single-producer only? |
| Matching → Audit | `SpscArrayQueue` | Single matching thread | Audit consumer | Single-producer only? |
| Session → RFQ | `MpscArrayQueue` | Multiple session threads | RFQ engine thread | Multi-producer safe? |
| Session → Sequencer | `MpscArrayQueue` | Multiple session threads | Sequencer thread | Multi-producer safe? |

- [ ] For each queue, verify the type matches the producer/consumer cardinality.
- [ ] An `SpscArrayQueue` used with multiple producers is a data race. Flag any such mismatch.
- [ ] An `MpscArrayQueue` used with multiple consumers is a data race. Flag any such mismatch.

### 3. Queue Overflow Policy

For each queue:

- [ ] Is the queue bounded? What is the configured size?
- [ ] What happens when the queue is full?
  - Session → Matching: does the session thread spin-wait, yield, or reject the order?
  - Matching → Session: does the matching thread block or drop events?
  - Off-critical-path queues (market data, audit): can overflow ever stall the matching thread?
- [ ] Is the overflow policy explicitly documented, or left to the JCTools default (return false on `offer()`)?
- [ ] Are queue sizes configurable via the config schema?

### 4. Allocation-Free Hot Path Verification

The critical path (inbound queue → matching → outbound queue) must not allocate heap objects per order.

For each operation on the matching thread:

- [ ] `MatchingCommand` decoding: flyweight over `DirectBuffer`, no heap allocation?
- [ ] `OrderBook` lookup/modification: `TreeMap.get/put` — `TreeMap.Entry` allocation on new price level is per-arrival, not per-fill. Is this acknowledged?
- [ ] `ArrayDeque` per price level: is the deque pre-allocated or created on first order at that price? If created, is this acknowledged as a per-price-level allocation (not per-order)?
- [ ] `OrderState` / `OrderEntry`: pooled or heap-allocated per order?
- [ ] `StopList` entries: pooled or heap-allocated per stop order?
- [ ] `MatchingEvent` encoding: flyweight over `DirectBuffer`, no heap allocation?
- [ ] `BookChanged` event construction: uses a pre-allocated buffer per `InstrumentProcessor`?
- [ ] No autoboxing: `int`/`long` primitives are not passed to generic methods that would box them?
- [ ] No `String` creation: no `String.format()`, `toString()`, or string concatenation on the matching thread?
- [ ] No iterator allocation: `TreeMap` traversal for `BookChanged` does not allocate an `Iterator` on each call?
- [ ] No logging with string interpolation on the matching thread?

### 5. Buffer Ownership Protocol

When objects are passed by reference between threads (especially in `InProcessTransport`):

- [ ] `MatchingCommand` buffer: after the session thread enqueues a command, does it retain the buffer reference? If the session thread reuses the buffer for the next command before the matching thread reads the previous one, there is a data race. Is ownership transfer documented?
- [ ] `MatchingEvent` buffer: same question in reverse — matching thread writes, session thread reads.
- [ ] `BookChanged` buffer: the matching thread writes it, the market data consumer reads it. If the matching thread overwrites it on the next book change before the consumer reads the previous one, is there a double-buffer or copy-on-enqueue design?
- [ ] Is the ownership protocol different per topology? (InProcess = reference passing; Socket/IPC = serialized copy, no ownership issue)

### 6. Thread Lifecycle and Shutdown

For each thread/thread pool in the design:

- [ ] Is the startup order documented? (e.g., matching threads start before session acceptors open)
- [ ] Is the shutdown sequence documented? (e.g., stop accepting connections → drain inbound → stop matching → drain outbound)
- [ ] Are shutdown hooks registered? Is `Thread.interrupt()` used, or does each thread check a volatile shutdown flag?
- [ ] Is the drain policy defined? (e.g., "matching thread drains all remaining commands before exiting")
- [ ] What happens to in-flight commands during shutdown? Are they completed, rejected, or lost?

### 7. RFQ Threading Safety

The RFQ engine has its own thread pool with timer threads.

- [ ] Is the RFQ engine single-threaded per RFQ session, or can multiple threads process the same RFQ?
- [ ] Are `QuoteWindowManager` and `PerQuoteExpiryMonitor` thread-safe? Do they share mutable state with the main RFQ processing thread?
- [ ] When a timer fires and submits a synthetic command (e.g., window expiry), which queue does it use? Is it the same `MpscArrayQueue` as session threads?
- [ ] Is there a race between a dealer quote arriving and the window timer firing simultaneously?

### 8. GTD Expiry and Stop Trigger Threading

- [ ] `GtdExpiryMonitor` submits synthetic cancel commands. Does it write to the session → matching queue (safe if MPSC) or directly modify matching state (unsafe)?
- [ ] Stop trigger cascades run on the matching thread. Is there a bound on cascade depth to prevent unbounded matching-thread occupation?
- [ ] If a GTD expiry and an incoming cancel for the same order are in the queue simultaneously, is the resolution deterministic?

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All queue types match producer/consumer cardinality. No heap allocation on the matching thread's per-order path. Buffer ownership is documented. Thread lifecycle is complete. No data races identified.

**APPROVED WITH CONDITIONS** — Risks exist but have a clear mitigation path. Immediately follow with:

```
## Conditions
1. [Component, risk, recommended mitigation]
```

**BLOCKED** — A data race exists (wrong queue type, missing buffer ownership protocol, shared mutable state without synchronization), or the matching thread has unacknowledged per-order heap allocation, or an unbounded operation on the matching thread has no documented bound. Immediately follow with:

```
## Blocking Issues
1. [Component, issue, why blocking, recommended fix]
```

An issue is **blocking** if: a queue type does not match its producer/consumer cardinality (data race); the matching thread allocates a heap object per order with no pool or flyweight; shared mutable state is accessed from multiple threads without synchronization; or an off-critical-path consumer overflow could stall the matching thread.

An issue is a **condition** if: an allocation exists per price level (not per order) and is acknowledged; a queue size is not configured but has a reasonable default; or a thread lifecycle step is implied but not explicitly documented.

### Detail Sections

**Thread Inventory** — For each thread: name, owner module, input, output, lifecycle status (documented / undocumented).

**Queue Audit** — For each queue: type, size, producers, consumer, overflow policy, correctness assessment.

**Allocation Audit** — For each operation on the matching thread: allocation status (none / per-price-level / per-order / pooled), assessment.

**Buffer Ownership Audit** — For each shared buffer: ownership protocol, topology-specific behaviour, assessment.

**Data Race Assessment** — Any identified race conditions with thread names, shared state, and recommended synchronization.

**Design-Level Recommendations** — Changes to tech design documents to close identified gaps.
