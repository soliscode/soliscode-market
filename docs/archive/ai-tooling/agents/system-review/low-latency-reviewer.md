# Agent: Low-Latency Design Reviewer

## Purpose

Review the design and specification documents for latency-correctness at the design level. Focus on allocation on the hot path, unbounded work on the matching thread, queue backpressure, JIT-hostile call patterns, timer precision, and data structure performance. This review operates on the specification and architecture documents — it does not read Java source code.

The system's stated latency target is in `docs/system-design/system/constitution.md` (success criterion #3/5). Every finding should be evaluated against the topology it affects: Topology A (in-process, single JVM) has different constraints than Topologies B/C (separate processes, socket or high-perf transport).

## Documents to Read (in order)

### Low Latency Reference

1. `.ai/skills/java-coding/references/tactics.md` — allocation-free design, pooling, flyweights, data structures, buffer ownership, bounded work
2. `.ai/skills/java-coding/references/threading-and-queues.md` — single-writer principle, lock-free queues, backpressure, wait strategies, thread-per-instrument
3. `.ai/skills/java-coding/references/jvm-optimization.md` — GC tuning, JIT patterns, off-heap memory, warm-up, benchmarking

### Design Documents

4. `docs/system-design/system/constitution.md` — NFRs §3, allocation-free constraint, success criteria
5. `docs/system-design/system/quality-requirements.md` — SC-10 (throughput benchmark criterion), SC-11 (benchmark methodology note cross-referenced from architecture); read alongside the architecture latency budget note
6. `docs/system-design/system/architecture.md` — threading model §4, data flows §3, transport matrix §6; latency budget note (SC-11 benchmark methodology cross-reference)
7. `docs/tech-design/reference/java-conventions.md` — data structure choices §3, class descriptions §2
8. `docs/tech-design/reference/framework-patterns.md` — Spring patterns, SBE/JCTools/Agrona usage
9. `docs/tech-design/reference/dependency-management.md` — tech stack and rationale
10. `docs/system-design/features/001-clob-matching-engine/design.md` — `submit()` design, data structures, TreeMap key encoding
11. `docs/system-design/features/003-ioc-fok-orders/requirements.md` — FOK dry-run traversal
12. `docs/system-design/features/007-stop-order-trigger/requirements.md` — cascading stop trigger
13. `docs/system-design/features/004-pre-trade-checks/design.md` — 25-step pipeline components
14. `docs/system-design/features/006-market-data/design.md` — BookChanged variable-depth format, buffer pre-allocation
15. `docs/system-design/features/011-rfq-engine/design.md` — RFQ timer thread, PerQuoteExpiryMonitor, QuoteWindowManager
16. `docs/system-design/features/009-persistence/design.md` — CommandLogWriter on the critical path
17. `docs/system-design/features/010-observability/design.md` — hot-path counter placement

## Reference: Critical Path Definition

The critical path is the sequence of operations from inbound FIX message receipt to outbound execution report:

```
FIX parse (session thread)
  → pre-trade validation (session thread)
  → encode MatchingCommand (session thread)
  → enqueue to MpscArrayQueue (session thread)
  → dequeue from MpscArrayQueue (matching thread)
  → OrderManager lookup (matching thread)
  → MatchingEngine.submit() (matching thread)
  → enqueue MatchingEvent to SpscArrayQueue (matching thread)
  → dequeue MatchingEvent (session thread)
  → build ExecutionReport (session thread)
  → FIX send (session thread)
```

Everything outside this sequence (market data, audit, persistence, metrics reporting) is off the critical path by design.

---

## Review Checklist

### 1. Hot-Path Object Allocation

The critical constraint: the matching thread must not allocate heap objects per order.

- [ ] `ClobMatchingEngine.submit()`: the design says the return value is a pre-allocated reusable list field. Is this field typed as `List<MatchingEvent>` (interface, could be wrapped) or a concrete `ArrayList` field? Is the reference itself re-used across calls, or is a new list returned?
- [ ] `OrderEntry` (resting order in the book): is it a value-type record (Java 16+ `record`, stack-allocated in loops) or a heap-allocated object? If heap-allocated, is there an `OrderEntry` object pool, or is a new instance created for each order submitted?
- [ ] `OrderState` in `OrderManager`: described as "pre-populated pool." Is the pool size configurable? What happens when the pool is exhausted (all slots occupied by resting orders)? Is the pool exhaustion condition documented?
- [ ] `StopList` entries: are they allocated from a pool, or heap-allocated per stop order submission?
- [ ] `ArrayDeque<OrderEntry>` per price level: `ArrayDeque` itself is a heap object. Is there a pool of `ArrayDeque`s? Or is a new `ArrayDeque` created when a new price level is first populated?
- [ ] `TreeMap.Entry` objects: each `TreeMap.put()` allocates a `TreeMap.Entry` node. When a new price level is added to the bid or ask book, is this allocation acceptable? (It is an order-arrival event, not per-fill.) Is this explicitly acknowledged in the design?
- [ ] `MatchingCommand` and `MatchingEvent` are flyweights over `DirectBuffer`. In `InProcessTransport`, objects are passed by reference. If the session thread reuses the same `DirectBuffer` for the next command while the matching thread is still reading the previous one, is there a race? Is the buffer ownership transfer documented?
- [ ] `BookChanged` event: the design states a single pre-allocated buffer per `InstrumentProcessor` sized to `8 + depth × 32` bytes. If this buffer is enqueued to the off-critical-path market-data queue as a reference, can the matching thread overwrite it before the market-data consumer reads it? Is there a double-buffer or copy-on-enqueue design?

### 2. Session Thread Allocation

The session thread is not on the matching thread's critical path, but its allocation affects GC pause frequency, which causes stop-the-world pauses that halt all threads including the matching thread.

- [ ] QuickFIX/J `Message` parsing: QFJ allocates a `Message` object and `StringField` instances for each inbound FIX message. Is this allocation acknowledged and accepted for the session thread? Is there a plan to replace QFJ parsing with a zero-allocation FIX parser in a future version?
- [ ] `FIXTranslator`: FIX `Symbol` (tag 55) is a String. Is it converted to `int instrumentId` before entering the pre-trade pipeline to avoid String operations in subsequent checks?
- [ ] `OrderContextStore`: uses `HashMap<Long, OrderContext>` and `HashMap<String, Long>` (clOrdId → orderId). The String key in the second map comes from a FIX field. Is the same String object reused from FIX parsing, or is a new String created for the map key?
- [ ] `ExecutionReportBuilder`: building a QFJ `ExecutionReport` allocates a FIX `Message` object. This is on the session thread's outbound path — is this allocation accepted?

### 3. Pre-Trade Validation Pipeline (25 steps)

Each check runs on the session thread before the command is enqueued. Evaluate time complexity:

| Step | Component | Expected Complexity | Verify |
|------|-----------|--------------------|----|
| Instrument existence | Instrument config map | O(1) hash | Is it a `HashMap` or `LongHashMap`? |
| Instrument trading state (I-1) | `InstrumentStateStore` | O(1) hash | Keyed on int instrumentId? |
| Participant suspended (A-1) | `ParticipantRegistry` | O(1) hash | |
| Participant authorization (A-2) | `ParticipantRegistry` | O(1) hash | |
| Duplicate ClOrdID (D-1) | `ClOrdIdRegistry` | O(1) hash | String key — is it interned? |
| Rate limit (R-1) | `RateLimiter` | O(1) token bucket | Is it per-session or per-participant? If per-participant, shared across session threads — atomic operation? |
| Max resting orders (R-2) | `OrderManager` count | O(1) atomic counter? | Or O(n) scan? |
| Notional / risk (N-1..N-4) | `PositionStore`, `DailyVolumeStore` | O(1) hash? | Any DB or file I/O? |
| Short sell (SS-1) | `ShortSaleStateCache` | O(1) hash | |
| Wash trade (WT-1) | `FirmRegistry` | O(1) hash | |
| RFQ active (RF-6) | `ActiveRfqSet` | O(1) hash | |

- [ ] Are any of the 25 steps documented as potentially blocking on I/O (database, file system, network)?
- [ ] Is the `RateLimiter` (R-1) shared across session threads for the same participant? If yes, is the counter update a `CAS` or `synchronized`? Either introduces contention on the session thread.
- [ ] Is `DailyVolumeStore` updated on every fill? If so, is the update from the matching thread (on fill) or the session thread (on order acknowledgement)? Cross-thread update without a lock would require `LongAdder` or similar.

### 4. Queue Sizing and Backpressure

- [ ] `MpscArrayQueue` (inbound from session to matching): what is the configured size? Is it documented? What happens when the queue is full — does the session thread spin-wait (busy spin), back off with `Thread.yield()`, or throw?
- [ ] `SpscArrayQueue` per session (outbound from matching to session): what is the configured size? If a slow FIX client causes the outbound queue to fill, does the matching thread block or drop events?
- [ ] Off-critical-path `BookChanged` queue (matching → market data consumer): bounded? What happens on overflow — drop oldest, drop newest, or block matching thread?
- [ ] Off-critical-path audit queue (matching → audit consumer): same question.
- [ ] RFQ `MpscArrayQueue` (session → RFQ engine): same question as the matching inbound queue.
- [ ] Is there a documented backpressure policy that prevents a slow consumer (market data, audit) from ever stalling the matching thread?

### 5. Chronicle Queue Write Latency

`DurableTransport` wraps the `CommandLogWriter` which appends each `MatchingCommand` to Chronicle Queue **before** processing. This is on the critical path in Topologies B/C.

- [ ] Is the Chronicle Queue write synchronous (returns after the append) or asynchronous (batched with background flush)?
- [ ] Does Chronicle Queue guarantee write ordering without `fsync` per write (memory-mapped append)? Is the `fsync` policy documented?
- [ ] Is there a latency budget allocated to the Chronicle Queue write step? (e.g., "Chronicle Queue appends should be < X µs p99")
- [ ] Is `CommandLogWriter` a no-op in Topology A? Is this explicit in the design?

### 6. Stop Order Trigger Cascade

After every fill, `StopList.checkTriggers(lastPx)` runs on the matching thread. Each triggered stop is re-submitted as a synthetic `MatchingCommand` on the same thread, which may produce further fills, which may trigger more stops.

- [ ] Is there a documented maximum cascade depth? (Unbounded cascades could spike matching latency arbitrarily.)
- [ ] If N stops trigger simultaneously (e.g., a market order sweeps 5 price levels and each level has a stop), are all N stops re-submitted and matched before the next inbound command is dequeued?
- [ ] Is the stop trigger check O(1) (checking a single price point) or O(k) (iterating all triggered stops)? If O(k), what is k in the worst case?
- [ ] Are triggered stop orders subject to the crossed-book invariant check? If a cascade of stops produces a crossed book, does the engine throw mid-cascade?

### 7. BookChanged Depth Traversal on Matching Thread

After each book-changing operation, `InstrumentProcessor` traverses the top `depth` entries from both `TreeMap`s to build the `BookChanged` event.

- [ ] `TreeMap.firstEntry()` is O(1) (cached in the TreeMap node). But iterating to the 2nd, 3rd, ... Nth entry requires in-order TreeMap traversal. Is this done via `TreeMap.entrySet().iterator()` (efficient) or repeated `higherEntry()` calls (O(log n) per call)?
- [ ] For `depth=1` (top of book only), is there a fast-path that reads only `bids.firstEntry()` and `asks.firstEntry()`, avoiding iterator allocation?
- [ ] Does building the `BookChanged` event occur on every fill (including fills that don't change the top-of-book), or only when the depth-N view actually changes?
- [ ] Is the `BookChanged` event also emitted when an order rests in the book (no fill, but the book depth changes)?

### 8. JIT Optimisation Risks

- [ ] `MatchingEngine` interface: `ClobMatchingEngine` is the only implementation per `InstrumentProcessor`. The JIT can devirtualise this call site (monomorphic). Is this explicitly noted in the design as a requirement (i.e., "only one `MatchingEngine` implementation may be loaded per instrument processor")?
- [ ] `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy`: these are configured once at startup and injected. If only one implementation of each is loaded in a given JVM, calls will be monomorphic and inlineable. If multiple implementations exist as classes in the classpath (even unused), the JIT may not devirtualise. Is this risk documented?
- [ ] `PreTradeValidator` pipeline: is each check implemented as a separate class behind a common interface? If so, a chain of 25 interface calls is megamorphic if more than 2 checker implementations share the same call site type. Are all checks statically dispatched (concrete class) or interface-dispatched?
- [ ] `Transport<C,E>` call site in the session thread: if both `InProcessTransport` and `SocketTransport` are loaded (e.g., in tests), the call site becomes bimorphic and inlining is inhibited. Is the topology selection documented to ensure only one implementation is ever loaded per JVM?

### 9. Timer Precision and Jitter

- [ ] `GtdExpiryMonitor`: uses `Thread.sleep` until the next expiry. What is the effective timer resolution? On Linux with a default 4ms tick, sleep granularity may be 1–4ms. Is this acceptable for GTD orders?
- [ ] `QuoteWindowManager` (RFQ window timer) and `PerQuoteExpiryMonitor` (per-quote ValidUntilTime): same timer thread. For a 30-second RFQ window, is 1–4ms jitter acceptable? For dealer-specified `ValidUntilTime` in a competitive RFQ, does jitter affect fairness?
- [ ] Is `System.nanoTime()` used for timer comparisons (JVM monotonic clock) or `System.currentTimeMillis()` (wall clock, subject to NTP adjustments)?
- [ ] If `PerQuoteExpiryMonitor` and `QuoteWindowManager` share a single timer thread, and 100 quotes expire simultaneously, does the timer thread process all expirations before sleeping again? Is there a documented maximum batch size?

### 10. Metrics on the Hot Path

- [ ] Agrona `CountersManager` uses off-heap memory with volatile writes. A volatile write involves a store-store memory barrier. Is this on the matching thread's critical path for every command?
- [ ] `market.metrics.latency-sample-rate`: sampling every N-th command means the counter update runs 1/N of the time on the matching thread. What is the default N? Is the non-sampled path truly allocation-free (just a modulo check)?
- [ ] `LastTradePriceCache` and `BestPriceCache` in the session layer: updated by a `PriceReference` event arriving on a session SPSC. If multiple session threads read these caches during pre-trade validation and a matching thread is writing to them, is there a race? Are updates to these caches volatile-safe?

### 11. Off-Heap / On-Heap Boundary

- [ ] `LongHashMap<OrderState>`: Agrona's `LongHashMap` stores keys off-heap but values are Java object references (on-heap). If `OrderState` is a heap object, GC still sees it. Is `OrderState` described as a pre-allocated, pooled, long-lived object (GC-stable) or a short-lived allocation per order?
- [ ] `LongHashMap<RfqProcessor>`: each `RfqProcessor` is a per-RFQ state machine. RFQs are shorter-lived than resting orders — is the GC impact of creating and discarding `RfqProcessor` objects documented?
- [ ] `SbeCodec`: SBE flyweights wrap pre-allocated `DirectBuffer`s with no heap allocation. Is the `DirectBuffer` lifecycle (allocation at startup, reuse per message) documented?

### 12. Topology A Relaxed Constraints

- [ ] The design notes that Topology A relaxes GC allocation constraints "because pauses affect all layers equally." Is there a clear design document delineating which allocation rules apply only to Topology B/C and which apply universally?
- [ ] In Topology A, `InProcessTransport` passes object references directly. If the same `MatchingCommand` object is enqueued and the session thread immediately reuses the buffer for the next command, the matching thread reads stale data. Is object-reference passing explicitly limited to immutable objects, or is there a documented ownership protocol?

### 13. Benchmark Methodology

The SC-10 success criterion requires a throughput benchmark reporting ≥ 10,000 matched orders/second on a single matching thread. The architecture note cross-references a benchmark methodology in `quality-requirements.md`. Verify that the benchmark design is sufficient to produce a meaningful, reproducible measurement.

#### 13a. Benchmark Harness and JVM Validity

- [ ] Is the benchmark implemented with JMH (`@Benchmark`, `@Warmup`, `@Measurement`)? A hand-rolled loop-based benchmark will not correctly account for dead-code elimination, constant folding, or loop-unrolling by the JIT. If JMH is not used, is there a documented reason and an equivalent mitigation for each JMH pitfall (see `.ai/skills/java-coding/references/jvm-optimization.md` §Pattern 5)?
- [ ] Is a warm-up phase explicitly specified (e.g., `@Warmup(iterations=5, time=2, timeUnit=SECONDS)`)? Without warm-up, the benchmark measures interpreted or partially-compiled code, not steady-state JIT-compiled performance. The number of warm-up iterations must be sufficient for the JIT to reach tier-4 compilation on the hot matching methods.
- [ ] Does the benchmark use `@BenchmarkMode(Mode.SampleTime)` (measures per-invocation latency distribution) rather than `Mode.Throughput` alone? Throughput mode averages over the measurement window and hides tail latency. For a latency-target system, p50/p99/p999 distribution matters as much as mean throughput.
- [ ] Are results recorded with HDR Histogram or an equivalent percentile-preserving histogram? Simple mean/stdev discards tail information. The benchmark should report at minimum: p50, p99, p999, and max.
- [ ] Does the benchmark use `Blackhole.consume()` or equivalent to prevent the JIT from eliminating the result of `MatchingEngine.submit()` as dead code? If the return value (fill list) is unused, the JIT may eliminate the entire matching computation.

#### 13b. Coordinated Omission

- [ ] Is the benchmark protected against coordinated omission? A benchmark that only issues the next command after the previous one completes measures throughput under zero queue depth — it cannot observe queuing latency under load. The SC-10 criterion is a throughput number (10,000 orders/second), but if the benchmark is used to validate the 1 ms p99 latency NFR it must use a fixed-rate load generator (e.g., scheduled sends at target rate) rather than a closed-loop issuer. Is the distinction between throughput-only and latency-distribution benchmark modes documented?
- [ ] If the benchmark drives the matching engine via the `MpscArrayQueue` (end-to-end path including queue enqueue/dequeue), does the producer thread issue at a pre-determined rate independent of consumer completion? If not, the measured latency under 10,000 orders/second load will be systematically underestimated.

#### 13c. Order-Type Mix

- [ ] Does the benchmark specify the order-type mix (Limit, Market, IOC, FOK, Stop)? A benchmark consisting entirely of resting limit orders that never match avoids the matching engine's fill path entirely and is not representative. A benchmark of only market orders against a pre-loaded book avoids the insert path.
- [ ] Is there a documented "realistic mix" — e.g., 60% resting limit, 20% aggressive limit (crosses), 10% market, 5% IOC/FOK, 5% cancel? Without a specified mix, benchmark results are not comparable across runs or reviewers.
- [ ] For the throughput criterion (≥ 10,000 matched orders/second), is "matched" defined precisely? Does it mean: (a) 10,000 `submit()` calls per second regardless of fill, or (b) 10,000 orders that produce at least one fill per second? The distinction matters: a fill-producing order triggers the fill path, `BookChanged` emission, and `StopList.checkTriggers()` — all absent from a resting-only submit.

#### 13d. Hardware Profile and Reproducibility

- [ ] Is the target hardware profile documented (CPU model, core count, NUMA topology, memory bandwidth, NVMe vs spinning disk for Chronicle Queue)? A benchmark result is only meaningful relative to a specified hardware class. The SC-10 criterion "≥ 10,000 matched orders/second on a single thread" should state the minimum hardware spec it was validated against.
- [ ] Is the benchmark run with process affinity (`taskset` on Linux) to pin the matching thread to a dedicated physical core, isolated from OS scheduler interrupts? Without affinity, OS scheduler jitter will appear as spurious latency spikes and inflate p999/max measurements.
- [ ] Is the GC configuration used in the benchmark documented (heap size `-Xms`/`-Xmx`, GC algorithm: ZGC/Shenandoah/G1)? A benchmark run with G1 will show different tail latency than one run with ZGC. The production GC configuration must match the benchmark configuration, or both must be documented.
- [ ] Is the Chronicle Queue path (Topology B/C benchmark) pointed at a `tmpfs` or RAM disk to isolate the matching-engine contribution from storage I/O variance? Or is the measured latency intentionally end-to-end including Chronicle Queue write? The benchmark must be explicit about what is and is not on the measured path.

#### 13e. SC-10 / NFR Traceability

- [ ] Is there a clear mapping from the benchmark output to the SC-10 pass/fail criterion ("reports ≥ 10,000 matched orders/second")? The benchmark report should state: test configuration → measured throughput → pass/fail against SC-10.
- [ ] Is the 1 ms p99 latency NFR (N-01, constitution §3) validated by a separate latency benchmark, or does the SC-10 throughput benchmark also capture latency? If the same benchmark validates both, is this explicit?
- [ ] Does the benchmark design document specify how often it must be re-run — e.g., on every change to the matching engine, on every dependency upgrade, or only before releases? A one-time baseline is insufficient if the matching engine continues to evolve.

---

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — No unacknowledged allocations on the matching thread, no unbounded work, and all backpressure policies are defined. Ready for implementation.

**APPROVED WITH CONDITIONS** — Latency risks exist but have a clear mitigation path that does not require redesign. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [File, section, risk description, recommended mitigation]
```

**BLOCKED** — One or more issues would cause unbounded latency spikes on the matching thread, unacknowledged heap allocation in the hot path, or undefined queue overflow behaviour that could stall the matching thread. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [File, section, why blocking, recommended fix]
```

An issue is **blocking** if: the matching thread has an allocation with no pool or flyweight mitigation; the matching thread has work that grows without a documented bound (cascade depth, traversal depth, queue drain loop); or a queue overflow policy is absent and the default behaviour could stall the matching thread.

An issue is a **condition** if: an allocation exists on the session thread and is acknowledged as acceptable; a risk is present only in Topology A where the latency constraint is relaxed; or a bounded operation has a bound that is not explicitly stated in the spec.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Clean** — hot-path decisions that are correctly specified as allocation-free, bounded, and latency-safe, with a brief rationale for each.

**Allocation Risks** — for each allocation risk found:
- Location (file and section)
- The object type and where it is allocated
- Whether it affects the matching thread, session thread, or both
- Recommended mitigation (pool, flyweight, pre-allocation, or acknowledge as acceptable)

**Unbounded Work Risks** — operations with latency that depends on runtime state (book depth, stop cascade depth, queue size, etc.) that are not bounded in the spec:
- Location and operation
- The runtime variable that makes it unbounded
- Recommended bound or documented worst-case

**Design-Level Recommendations** — structural changes to the design documents (not code) that would close identified gaps, such as adding pool-exhaustion behaviour, documenting ownership protocol for shared buffers, or adding a maximum cascade depth to the stop trigger spec.
