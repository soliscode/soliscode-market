# Tech Review: Concurrency and Allocation — 2026-04-04

> Reviewer: .ai/agents/tech-review/concurrency-reviewer.md

## Review Status: APPROVED WITH CONDITIONS

No blocking issues. 6 conditions must be resolved before implementation.

---

## Conditions

**C-1 (High): SPSC outbound queue producer-count invariant ambiguous for CancelAll**

`CancelAll` is broadcast to all `InstrumentProcessor`s via `MdSbeInstrumentRouter`. If a session has orders on instruments owned by threads T5-0 and T5-1, both threads write `ExecType=Cancelled` events. This is safe only if they write to different SPSC queues (one per matching-thread/session pair, not one per session). The design implies this but does not state it unambiguously in the CancelAll data flow.

**Required action:** Add note to `concurrency.md §4.2` and `architecture.md §3.5` confirming each `InstrumentProcessor` writes only to its own per-(matching-thread, session) SPSC queue. No two matching threads ever write to the same `SpscArrayQueue`.

---

**C-2 (High): ArrayDeque pool exhaustion fallback allocates on hot path**

`concurrency.md §6.1` says the price-level deque pool falls back to "allocate on demand (rare, non-hot-path)." This contradicts the N-03 allocation-free guarantee. Since `max-price-levels-per-instrument` caps price levels and rejects orders beyond the cap (Rule 12), the pool should be pre-sized to that cap with no fallback allocation.

**Required action:** Size the `ArrayDeque` pool to `max-price-levels-per-instrument`. Remove "allocate on demand" fallback. Add startup validation check.

---

**C-3 (Medium): Topology A `EmbeddedSequencer` AtomicLong CAS not in shared-state inventory**

`concurrency.md §10.3` documents the `EmbeddedSequencer` `AtomicLong` as "accepted contention." But §3.1 "Shared State Inventory" claims "zero shared mutable state between hot-path threads" without listing this counter.

**Required action:** Add `EmbeddedSequencer.sequenceCounter` to §3.1 Shared State Inventory with writers, mechanism, and hot-path note.

---

**C-4 (Medium): Outbound SPSC overflow teardown path not specified**

The matching thread calls `offer()` which returns false → fail-fast assertion. But the matching thread cannot send a FIX Logout (no protocol dependency). The design does not specify which thread sends the Logout, how the session is marked dead, or how the SPSC is cleaned up.

**Required action:** Document the teardown protocol: matching thread sets a dead flag + drops event; session thread detects on next drain and initiates Logout.

---

**C-5 (Medium): `RfqTimerStateTracker` handoff memory ordering not specified**

In standby mode, T13 writes to `RfqTimerStateTracker`; on lease acquisition, T12 reads from it. The design says "None (no locking)" and "handoff via lease transition" — neither is a concurrency mechanism. Visibility of T13 writes from T12 is not guaranteed without an explicit memory-ordering mechanism.

**Required action:** Specify a `volatile` flag or atomic collection for the handoff in `concurrency.md §3` and `market-rfq.md §3`.

---

**C-6 (Low): Invalid JVM flag in §8.3**

`-Djava.lang.Thread.virtual=false` is not a recognized JVM system property. Platform threads are guaranteed by using `new Thread()` directly, not by a flag.

**Required action:** Remove the flag or replace with an inline comment.

---

## Thread Inventory

All threads documented in `concurrency.md §2` — 19 thread types across 3 topologies. Lifecycle (startup/shutdown order) is complete and correctly sequenced. No undocumented threads found.

## Queue Audit

| Queue | Type | Producers | Consumer | Overflow | Correct? |
|-------|------|-----------|----------|----------|----------|
| Session → Matching | `MpscArrayQueue` | T1 (multiple) + T11 | T4/T5 | Reject to client | Yes |
| Matching → Session | `SpscArrayQueue` | T5 (one per thread) | T1 | Fail-fast (see C-4) | Yes (see C-1) |
| Matching → Market Data | `SpscArrayQueue` (pool) | T5 | T6 | Drop + counter | Yes |
| Matching → Audit | `SpscArrayQueue` | T5 | T8 | Drop + counter | Yes |
| Session → RFQ | `MpscArrayQueue` | T1 (multiple) | T12 | BusinessMessageReject | Yes |
| RFQ timer signal | `SpscArrayQueue` | T13 | T12 | Fail-fast | Yes |
| Drop copy delivery | `MpscArrayQueue` | T1 (multiple) | T-DC | Drop + gap-fill | Yes |

## Allocation Audit (Matching Thread)

| Operation | Allocation | Assessment |
|-----------|-----------|------------|
| MatchingCommand decode | Flyweight over DirectBuffer | None — correct |
| SortedLongKeyMap lookup/insert | No per-insert allocation | None — correct |
| ArrayDeque per price level | Pool-backed (see C-2) | Per-level if pool exhausted — **fix required** |
| OrderState / OrderEntry | Pool-backed (OrderStatePool, OrderEntryPool) | None — correct |
| StopEntry | Pool-backed (StopEntryPool) | None — correct |
| MatchingEvent encode | Flyweight MutableMatchingEvent | None — correct |
| BookChanged construction | Pre-allocated buffer from pool | None — correct |
| Autoboxing | Agrona primitives throughout | None — correct |
| String creation | No toString()/format() on matching thread | None — correct |
| Iterator allocation | SortedLongKeyMap internal iteration | None — correct |
| Log4j2 | asyncQueueFullPolicy=Discard | None — correct |

## Buffer Ownership Audit

| Buffer | Protocol | Assessment |
|--------|----------|------------|
| BookChanged | Pool-based ownership transfer: matching→pool→consumer→pool→matching | Correct |
| Snapshot | Volatile flag handoff: matching writes → IO thread reads | Correct (JMM analysis sound) |
| InProcessTransport commands | Reference passing; SPSC ensures single-consumer | Correct |

## Data Race Assessment

No data races identified. All shared mutable state is either:
- Single-writer (matching thread owns instrument state)
- Correctly synchronized (ConcurrentHashMap for cross-thread caches)
- Atomic (AtomicLong for EmbeddedSequencer, AtomicInteger for sessionId)
- Queue-mediated (MPSC/SPSC queues for all cross-thread communication)

The C-1 condition could be a race if the one-SPSC-per-(thread, session) invariant is violated — but the design implies it is not.
