# Concurrency, Threading, and Memory Design

> Thread inventory, ownership map, queue design, allocation-free critical path, object pools, off-heap structures, and GC impact analysis. Covers all deployment topologies (A, B, C).
>
> **Prerequisite reading:** [goals-and-constraints.md](../system-design/system/goals-and-constraints.md), [building-block-view.md](../system-design/system/building-block-view.md), [runtime-view.md](../system-design/system/runtime-view.md), [market-api.md](modules/market-api.md)

---

## 1. Thread Inventory

Every named thread in the system, grouped by module. Threads marked "(conditional)" are only created when the associated feature is enabled.

| # | Thread Name | Module | Count | Topology | Pinning | Purpose |
|---|-------------|--------|-------|----------|---------|---------|
| T1 | `session-oe-{N}` | market-session | 1 per FIX session | A, B, C | None | QuickFIX/J order-entry session thread. Translates FIX messages to `MatchingCommand`, runs pre-trade checks, drains per-session outbound SPSC queue, sends FIX responses. |
| T2 | `session-md-{N}` | market-session | 1 per MD subscriber | A, B, C | None | QuickFIX/J market-data session thread. Handles `MarketDataRequest` and sends snapshots. Separate acceptor from order entry. |
| T3 | `session-rfq-{N}` | market-session | 1 per RFQ FIX session | A, B, C | None (conditional) | QuickFIX/J RFQ session thread. Independent from order-entry sessions. |
| T4 | `sequencer-{shard}` | market-sequencer | 1 per matching shard | B, C | Optional CPU affinity | `SequencerProcessor` event loop. Drains MPSC inbound queue (pre-encoded `ByteBuffer` frames from session threads), assigns sequence numbers, appends to Chronicle Queue. Not created in Topology A (embedded counter). |
| T5 | `matching-{N}` | market-matching | `market.matching.thread-count` (configurable) | A, B, C | Recommended CPU affinity | Fixed pool. Each thread owns instruments assigned by `instrumentId % poolSize`. Tails `SequencerLogTransport`, routes through `MdSbeInstrumentRouter` to `InstrumentProcessor`. |
| T6 | `md-consumer` | market-marketdata | 1 | A, B, C | None | Tails `BookChanged` events (Chronicle Queue in B, Aeron in C, in-memory queue in A). Updates `DepthCacheStore` (per-instrument `DepthCacheEntry` objects), triggers `SnapshotPublisher`. Also routes events to `MdFixEventDispatcher` (F-038), which body-encodes per plugin and offers `FrameSlot`s onto per-`IoThread` SPSC frame queues for per-session framing (see F-038 §4.4 / §4.4.2). |
| T7 | `audit-consumer` | market-audit | 1 | A, B, C | None | T-0307: `AuditTradeRecorder`. Tails matching's queue and the RFQ journal (B), or drains `AuditFeed`, filled by the outbound and RFQ response pollers without waiting (A, C). Writes trade records and each durable source's position. |
| T8 | `snapshot-scheduler` | market-app | 1 | B, C | None (conditional) | Periodic background thread. Serializes order book + stop list per instrument. Not created in Topology A. |
| T9 | `metrics-reporter` | market-app | 1 | A, B, C | None (conditional) | Reads Agrona off-heap counters, computes rates and sliding-window stats, updates Micrometer registry. Not created if `market.metrics.enabled=false`. |
| T10 | `async-log-appender` | Log4j2 (internal) | 1 | A, B, C | None | LMAX Disruptor-backed log appender. Drains internal ring buffer, performs I/O. Calling thread never blocks. |
| T11 | `gtd-expiry-monitor` | market-session | 1 | A, B, C | None (conditional) | Low-priority daemon. Sleeps until next GTD expiry, enqueues Cancel commands. Not created if no GTD orders are accepted. |
| T12 | `rfq-consumer` | market-rfq | 1 | A, B, C | None (conditional) | Single-threaded RFQ command consumer. Drains `MpscArrayQueue`, dispatches to `RfqProcessor` by `rfqId`. Not created if `market.rfq.enabled=false`. On lease acquisition (Topology B/C), flushes `RfqTimerStateTracker` pending records as synthetic commands before resuming log tailing. |
| T13 | `rfq-timer` | market-rfq | 1 | A, B, C | None (conditional) | Shared by `QuoteWindowManager` and `PerQuoteExpiryMonitor`. In primary role: fires window-close and per-quote expiry signals via `RfqTimerCommandPublisher` to T12. In standby role: calls `RfqTimerStateTracker.record()` instead — no commands are published until the lease is acquired. Not created if `market.rfq.enabled=false`. |
| T14 | `lease-heartbeat` | market-matching | 1 | B, C | None (conditional) | `LeaseHolder` background thread. Heartbeats the etcd TTL lease at < TTL/2 interval. Not created in Topology A (`InMemoryLeaseManager`). |
| T15 | `rfq-lease-heartbeat` | market-rfq | 1 | B, C | None (conditional) | `RfqLeaseHolder` background thread. Same pattern as T14, namespaced `market/rfq/lease/shard-N`. |
| T16 | `md-lease-heartbeat` | market-marketdata | 1 | B, C | None (conditional) | `MarketDataLeaseHolder` background thread. Lease key `market/market-data/lease`. |
| T17 | `sink-thread` | market-marketdata | 1 | A, B, C | None (conditional) | Drains SPSC queue between market-data thread and `TimeSeriesSink`. Only created when a time-series sink is configured. |
| T18 | `drop-copy-consumer` | market-session | 1 | A, B, C (conditional) | None | Drains all drop copy session `MpscArrayQueue` instances in round-robin; calls `Session.sendToTarget()` for each `TradeCaptureReport`. Not created if no `DROP_COPY` sessions are configured. Never calls blocking operations. Uses `LockSupport.parkNanos(100_000L)` when all queues are empty. Owns `DropCopySessionState` per subscriber during its drain loop. |
| T19 | `md-fix-admin-writer` | market-marketdata | 1 | A, B, C (conditional) | None | Drains the MPSC `AdminEventQueue` populated by `SafePluginProxy` instances (F-038); calls `AdminBroadcastChannel.publish()` synchronously off the matching dispatch thread. Pre-allocated `AdminEvent` records are drained back to their owning proxy's free pool after publish. Low-priority daemon thread. Not created if `market.md-fix.enabled=false`. Started in Phase 3 alongside `MetricsReporter` (T9); stopped after the matching pipeline drains in shutdown (between T7 audit-consumer drain and final shutdown). See F-038 §5.1.1. |
| T20 | `md-io-thread-{N}` | market-marketdata | `market.market-data.io-thread-count` (configurable; F-026 writer pool) | A, B, C | None | Per-writer event loop (F-026). Existing responsibility: drains its per-subscriber pending-slot fan-out and writes framed `35=W` / `35=X` to session sockets. F-038 addition: also drains a per-writer JCTools `SpscArrayQueue<FrameSlot>` populated by `MdFixEventDispatcher` (F-038), calls `plugin.frameForSession` via `SafePluginProxy`, writes framed bytes to socket, returns the slot to its `FrameSlotPool`. On drop-on-overflow (frame queue full) the dispatcher increments `md.fix.plugin.missed-frames.total` and logs a rate-limited WARN. Transitions `SubscriberSnapshot.stateHolder.state` from `PENDING_SNAPSHOT` to `ACTIVE` after the initial `35=W` framing write completes (F-038 §4.4.2, §5.2.1). |

**Total thread count (typical Topology B production):** ~8 fixed threads + 1 per FIX session + 1 per MD subscriber + 1 if drop copy is configured + 1 if F-038 FIX MD plugin subsystem is enabled (T19) + N IoThreads (T20, F-026 writer pool).

---

## 2. Thread Lifecycle

### 2.1 Startup Order

Startup follows a strict dependency order. Each step gates on the previous one completing.

```
Phase 1 — Infrastructure
  1. Spring ApplicationContext initializes
  2. Spring binds the per-subsystem *Properties records (T-0145; YAML or JDBC)
  3. MarketConfigValidator validates all constraints (fail-fast)
  4. Agrona CountersManager allocated (off-heap metadata + values buffers)
  5. Log4j2 async appender started (T10)

Phase 2 — Recovery (Topology B/C only)
  6. SnapshotLoader loads latest valid snapshot per instrument
  7. SequencerLogReplayer replays from snapshot position (skips seqNo <= last-applied)
  8. OrderContextStore rebuilt from Chronicle Queue log
  9. EventLogCatchUpReader reads from SessionEventLogWatermark to current tail
  10. ReferencePriceStore.loadInto(LastTradePriceCache) seeds reference prices
  11. RecoveryHealthIndicator set to UP

Phase 3 — Core Threads
  12. MatchingThreadPool started (T5 threads), each begins tailing SequencerLogTransport
  13. SequencerProcessor started (T4) — begins draining MPSC, appending to log
  14. LeaseHolder started (T14) — attempts lease acquisition
  15. AuditTradeRecorder started (T7, a SmartLifecycle; T-0307)
  16. BookChangeConsumer started (T6)
  17. SnapshotScheduler started (T8, conditional)
  18. MetricsReporter started (T9, conditional)
  18a. AdminEventWriterThread `md-fix-admin-writer` (T19) started (conditional on `market.md-fix.enabled`)
  19. SinkThread started (T17, conditional)

Phase 4 — Session Layer
  20. GtdExpiryMonitor started (T11, conditional)
  21. RFQ engine started: RfqCommandConsumer (T12) + RfqTimer (T13), conditional
  22. DropCopyConsumerThread started (T18, conditional — only if DROP_COPY sessions configured)
  23. ArtioMarketAcceptor opens FIX acceptor port (T1 threads created on Logon)
  24. MarketDataAcceptor opens MD port (T2 threads created on subscribe)
  25. Drop copy acceptor opens port C (T18 drain loop begins; DC session T1 threads created on Logon)
```

### 2.2 Shutdown Order (Graceful Drain)

Shutdown follows the reverse dependency order to ensure no in-flight commands or events are lost.

```
Phase 1 — Stop Inbound
  1. Close FIX acceptor ports (no new Logons), including drop copy port C
  2. Send FIX Logout to all sessions (order-entry and drop copy), trigger cancel-on-disconnect per order-entry session
  3. Stop GtdExpiryMonitor (T11) — no new Cancel commands injected

Phase 2 — Drain Command Path
  4. Wait for all session threads to finish encoding final commands (MPSC drained)
  5. Sequencer (T4) drains and flushes Chronicle Queue log, signals matching

Phase 3 — Drain Matching
  6. Matching threads (T5) process all remaining sequenced commands
  7. Wait for all outbound SPSC queues to drain (ExecutionReports delivered)

Phase 4 — Persist State
  8. ReferencePriceStore.persist(LastTradePriceCache)

Phase 5 — Drain Off-Path Consumers
  9. Market Data Consumer (T6) drains BookChanged queue, flushes DepthCacheStore
  10. Audit Consumer (T7) drains audit event queue, writes fill records, persists watermark
  10a. AdminEventWriterThread (T19) drains the MPSC `AdminEventQueue`; must continue running until all matching-pipeline-emitted `MD-PLUGIN-DEGRADED` events have been flushed via `AdminBroadcastChannel.publish()`. Bounded by `market.md-fix.admin-writer.drain-timeout-millis` (default 2000 ms); pending `AdminEvent`s left in the queue at timeout are abandoned. T19 stops after drain.
  11. SinkThread (T17) flushes time-series batches
  12. DropCopyConsumerThread (T18) drains all DC session MPSC queues, delivers remaining TradeCaptureReports

Phase 6 — Final Checkpoint
  13. Snapshot Scheduler (T8) takes final snapshot (clean checkpoint)
  14. Async Log Appender (T10) drains internal ring buffer, flushes all log entries
  15. Process exits
```

**Key invariants:**
- GTD Expiry Monitor stops before session threads finish (prevents late Cancel injection)
- Matching threads drain before off-path consumers stop (off-path queues may still hold events)
- DropCopyConsumerThread (T18) drains after session threads finish (session threads are the DC queue producers; T18 can only drain what has been enqueued)
- Snapshot Scheduler runs after matching drains (snapshot reflects fully settled book)
- Async Log Appender drains last (captures log entries from all prior steps)

---

## 3. Thread Ownership Map

Every piece of mutable state is owned by exactly one thread. No shared mutable state exists between any two threads.

| Mutable State | Owner Thread | Access Pattern | Locking |
|--------------|-------------|----------------|---------|
| `OrderBook` (bids + asks `SortedLongKeyMap`) | `matching-{N}` (T5) | Single-writer, single-reader | None |
| `StopList` (buy/sell indexes, `stopIndex`) | `matching-{N}` (T5) | Single-writer, single-reader | None |
| `OrderManager.orderStates` (`LongHashMap<OrderState>`) | `matching-{N}` (T5) | Single-writer, single-reader | None |
| `OrderManager.sessionOrderIndex` | `matching-{N}` (T5) | Single-writer, single-reader | None |
| `WatermarkStore` | `matching-{N}` (T5) | Single-writer | None |
| `OrderContextStore` | `session-oe-{N}` (T1) | Per-session thread access only | None |
| `LastTradePriceCache` | `session-oe-{N}` (T1) | Per-session thread reads/writes | None |
| `BestPriceCache` | `session-oe-{N}` (T1) | Per-session thread reads/writes | None |
| `DepthCacheStore` (`Int2ObjectHashMap<DepthCacheEntry>`) | `md-consumer` (T6) | Single-writer, single-reader | None |
| `AuditStore` positions (`audit_watermarks`, `position-<source>` files; T-0307) | `audit-consumer` (T7) | Single-writer | None |
| `RfqRegistry` (`LongHashMap<RfqProcessor>`) | `rfq-consumer` (T12) | Single-writer, single-reader | None |
| `QuoteWindowManager` timers | `rfq-timer` (T13) writes, `rfq-consumer` (T12) reads via queue | Producer/consumer via queue | None |
| `RfqTimerStateTracker` | `rfq-timer` (T13) writes (standby role only), `rfq-consumer` (T12) flushes on lease acquisition | Standby-only; handoff via lease transition | None |
| `RfqProcessor` (per-RFQ state machine) | `rfq-consumer` (T12) | Single-writer, single-reader | None |
| Agrona counter slots | One writer thread per slot | Single-writer, multi-reader (volatile) | None (volatile protocol) |
| `SequenceNumberStore` | `sequencer-{shard}` (T4) | Single-writer | None |
| Chronicle Queue appender | `sequencer-{shard}` (T4) | Single-writer (per appender) | None |
| `PendingCancelAll` registry | `session-oe-{N}` (T1) writes, `ArtioMarketAcceptor` reads | `ConcurrentHashMap` | CAS-based |
| `MarketStateManager` | `TradingScheduler` writes, `session-oe-{N}` reads | `AtomicBoolean` | Volatile |
| `sessionId` counter | `ArtioMarketAcceptor` | `AtomicInteger.getAndIncrement()` | CAS |
| `DropCopySessionState` (per DC subscriber) | `drop-copy-consumer` (T18) — drain loop reads; session thread (T1) — `offer()` writes to the embedded `MpscArrayQueue` | Producer: session thread; consumer: T18 | None (MPSC protocol) |

**Tombstone:** `SubscriptionRegistry` (formerly owned by T6) — promoted to §3.1 shared state in F-038; see §3.1 rows `SubscriptionRegistry.snapshot` and `SubscriberSnapshot.stateHolder.state`. The registry is no longer single-owner: session threads (T1/T2) are concurrent writers under a single-writer guard, and T6 reads via volatile reference.

### 3.1 Shared State Inventory

The system is designed with zero shared mutable state between hot-path threads. The following items are the only shared state in the entire system, and all are off the critical path:

| Shared State | Writers | Readers | Mechanism | Hot Path? |
|-------------|---------|---------|-----------|-----------|
| Agrona counter values buffer | Each matching thread writes its own slots | MetricsReporter (T9) | Volatile-safe single-writer protocol | No (reader is background) |
| `MarketStateManager` (`AtomicBoolean`) | `TradingScheduler` | Session threads (T1) | `AtomicBoolean` volatile read | Pre-trade only |
| `sessionId` counter (`AtomicInteger`) | `ArtioMarketAcceptor` | N/A (write-only) | CAS | Only at Logon |
| `PendingCancelAll` registry | Session threads (T1) | `ArtioMarketAcceptor` on Logon | `ConcurrentHashMap` | Only at Logon/disconnect |
| `LeaseManager.isHeld()` | Lease heartbeat (T14) | Matching threads (T5) | Cached volatile boolean | Read-only on hot path |
| `DropCopyDispatcher.firmIndex` (`ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>>`) | QFJ acceptor thread (mutates list on Logon/Logout) | Session threads (T1) iterate via `CopyOnWriteArrayList` snapshot for fan-out | `ConcurrentHashMap` + `CopyOnWriteArrayList` | Only at Logon/disconnect |
| `DropCopyDispatcher.allSessions` (`CopyOnWriteArrayList<DropCopySessionState>`) | QFJ acceptor thread (add/remove on Logon/Logout) | `drop-copy-consumer` (T18) iterates for drain loop | `CopyOnWriteArrayList` | Only at Logon/disconnect |
| `TradeReportIdGenerator.counter` | Session threads (T1) | N/A | `AtomicLong.getAndIncrement()` | Only on fill events |
| `EmbeddedSequencer.sequenceCounter` | All session threads (T1) in Topology A | N/A (write-only; consumer reads from MPSC queue) | `AtomicLong.getAndIncrement()` CAS | Yes (Topology A only; accepted contention — see §10.3) |
| `SubscriptionRegistry.snapshot` (`volatile Int2ObjectHashMap<SubscriberSnapshot[]>`) | Session threads (T1/T2) via single-writer guard (synchronized sentinel) on subscribe / unsubscribe / disconnect | `md-consumer` (T6) per-event volatile read | Copy-on-write — writer rebuilds the immutable per-instrument `SubscriberSnapshot[]` from the prior snapshot and volatile-writes a new reference | Yes (read side: one volatile-read + one `Int2ObjectHashMap.get` per matching dispatch event). Reference: F-038 §5.2.1; F-038 feature tech-design Decision D3 (CoW snapshot). |
| `SubscriberSnapshot.stateHolder.state` (`volatile SessionState`) | IoThread (T20, F-026 writer pool) — single volatile write after initial `35=W` framing | `md-consumer` (T6) per-event volatile read | Volatile primitive field; transitions `PENDING_SNAPSHOT → ACTIVE` once per subscriber lifetime | Yes (read side: T6 skips subscribers whose state is not `ACTIVE` per the SUB-7 ordering rule). Reference: F-038 §4.4.2; F-038 feature tech-design §5.2.1. |
| `AdminEventQueue` (Agrona `ManyToOneConcurrentArrayQueue<AdminEvent>`) | All `SafePluginProxy` instances — `offer` from whichever thread the failing SPI call ran on (matching dispatch T6, IoThread T20, QFJ session thread T1/T2) | `md-fix-admin-writer` (T19) `poll` | MPSC bounded queue; lock-free, allocation-free `offer` / `poll` | Yes (the offer path on the matching-thread proxy-exception branch). Reference: F-038 §5.1.1; F-038 feature tech-design §5.1.1. |

---

## 4. Queue Design

### 4.1 Matching Inbound Queue

The inbound queue design differs between Topology A and Topology B/C because the payload type and consumer differ.

#### 4.1a Topology B/C — Session to Sequencer (pre-encoded byte frames)

| Property | Value |
|----------|-------|
| **Direction** | Session threads (T1) + GTD monitor (T11) → Sequencer thread (T4) |
| **Type** | `MpscArrayQueue<java.nio.ByteBuffer>` (JCTools) |
| **Payload** | Pre-encoded SBE byte frames. Each session thread encodes the `MatchingCommand` onto a pre-allocated `UnsafeBuffer` and wraps it as a `ByteBuffer` before enqueuing. The sequencer thread treats the payload as an opaque byte blob: it prepends a sequence number header and appends the frame to Chronicle Queue verbatim — it does not decode the command payload. |
| **Capacity** | Power-of-two, configurable. Default: 4096 |
| **Producers** | Multiple session threads (MPSC) |
| **Consumer** | Single sequencer thread (T4) |
| **Backpressure** | `offer()` returns `false` on full. Session thread rejects with `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled -- internal queue full")` |
| **Drain pattern** | Busy-spin poll loop |
| **Metric** | `queue.inbound.overflow` counter |

```java
// Producer side (session thread, Topology B/C) — pre-encode then enqueue
encoder.wrap(encodeBuffer, 0);
encoder.orderId(cmd.orderId());
// ... set remaining SBE fields
ByteBuffer frame = encodeBuffer.byteBuffer();  // pre-allocated, no copy
if (!inboundQueue.offer(frame)) {
    sendReject(session, "Throttled -- internal queue full");
    countersManager.incrementCounter(inboundOverflowSlot);
    return;
}

// Consumer side (sequencer thread, Topology B/C) — assign seq# and append
ByteBuffer frame;
while ((frame = inboundQueue.poll()) != null) {
    long seqNo = sequenceCounter.incrementAndGet();  // monotonic counter
    sequencerLogWriter.append(seqNo, frame);         // Chronicle Queue append
}
```

#### 4.1b Topology A — Session to Matching (object references via InProcessTransport)

| Property | Value |
|----------|-------|
| **Direction** | Session threads (T1) + GTD monitor (T11) → Matching dispatcher (T5) |
| **Type** | `MpscArrayQueue<MatchingCommand>` (JCTools) — `MatchingCommand` objects are passed by reference; no encoding occurs |
| **Payload** | `MatchingCommand` flyweight references. `InProcessTransport` passes object references directly — no SBE encoding, no byte copying. The embedded sequencer assigns a monotonic sequence number via `AtomicLong.incrementAndGet()` inline on the session thread before enqueuing (see §10.3 note on Topology A contention). |
| **Capacity** | Power-of-two, configurable. Default: 4096 |
| **Producers** | Multiple session threads (MPSC) |
| **Consumer** | Matching dispatcher / `MdSbeInstrumentRouter` (T5) |
| **Backpressure** | Same as Topology B/C: `offer()` returns `false` → reject to client |
| **Drain pattern** | Busy-spin poll loop: `while ((cmd = inboundQueue.poll()) != null) { process(cmd); }` then `Thread.onSpinWait()` or yield |
| **Metric** | `queue.inbound.overflow` counter |

```java
// Producer side (session thread, Topology A)
if (!inboundQueue.offer(command)) {
    sendReject(session, "Throttled -- internal queue full");
    countersManager.incrementCounter(inboundOverflowSlot);
    return;
}

// Consumer side (matching thread, Topology A)
MatchingCommand cmd;
while ((cmd = inboundQueue.poll()) != null) {
    instrumentRouter.route(cmd);
}
```

### 4.2 Per-Session Outbound Queue

| Property | Value |
|----------|-------|
| **Direction** | Matching thread (T5) -> Session thread (T1) |
| **Type** | `SpscArrayQueue<MatchingEvent>` (JCTools) |
| **Capacity** | Power-of-two. Must hold max events from single matching cycle (bounded by book depth x sessions). Configurable. |
| **Producers** | Single matching thread (SPSC guarantee: instrument pinning ensures one matching thread per session's instruments) |
| **Consumer** | Single session thread |
| **Backpressure** | `offer()` returns `false` -> **fail-fast assertion**. Log ERROR, increment `queue.outbound.overflow`, terminate session with FIX Logout. This indicates a sizing bug; it must never occur in correctly sized deployments. |
| **Drain pattern** | Session thread polls between FIX message processing |
| **Metric** | `queue.outbound.overflow` counter |

**Note on SPSC guarantee:** A session may have orders on multiple instruments owned by different matching threads. However, the SPSC property is maintained because each matching thread writes to the session's outbound queue independently and JCTools `SpscArrayQueue` supports a single producer. In practice, the system uses one SPSC queue per (matching thread, session) pair, not one per session. Each matching thread writes only to queues for sessions that have active orders on its instruments.

**CancelAll broadcast invariant:** When `MdSbeInstrumentRouter` broadcasts a `CancelAll` or `KILL_SWITCH_*` command to all `InstrumentProcessor` instances, each processor cancels orders for its own instruments and writes `ExecType=Cancelled` events to its own per-(matching-thread, session) SPSC queue. **No two matching threads ever write to the same `SpscArrayQueue` instance**, even during CancelAll fan-out. Each processor writes only to the SPSC queue it owns for that session. The session thread drains all of its per-thread SPSC queues in round-robin; the cancelled events from different processors arrive on separate queues and are interleaved by the session thread's drain loop.

**Overflow teardown protocol:** If `offer()` returns `false` on a per-(matching-thread, session) outbound SPSC:
1. **Matching thread:** Sets a `volatile boolean sessionDead` flag on the session's `SessionOutboundState` (shared between matching thread and session thread). Drops the event. Increments `queue.outbound.overflow` counter. Continues processing other commands — the matching thread never blocks or halts.
2. **Session thread:** On its next drain cycle, checks `sessionDead` before polling each SPSC. If true, initiates `FIX Logout` (Text="Outbound queue overflow — session terminated") and tears down the session. The SPSC queue and `SessionOutboundState` are eligible for GC after the session thread completes teardown.
3. **No FIX Logout from matching thread:** The matching thread has no FIX protocol dependency and never sends FIX messages directly. All protocol interaction is via the session thread.

### 4.3 Market Data (BookChanged) Off-Path Queue

| Property | Value |
|----------|-------|
| **Direction** | Matching thread (T5) -> Market Data Consumer (T6) |
| **Type** | `SpscArrayQueue<DirectBuffer>` (Topology A); Chronicle Queue log (Topology B); Aeron IPC/multicast (Topology C) |
| **Capacity** | Topology A: power-of-two ring buffer. Topology B/C: unbounded (Chronicle Queue / Aeron) |
| **Backpressure** | Pool exhaustion: if per-instrument `DirectBuffer` pool is empty, event is dropped, `queue.bookchanged.overflow` incremented. Slow-consumer backpressure. |
| **Buffer ownership protocol** | Matching thread claims buffer from per-instrument pool (`SpscArrayQueue`), writes depth snapshot, enqueues reference. Market data consumer reads, updates `DepthCacheStore` (per-instrument `DepthCacheEntry`), releases buffer back to pool. |

```java
// Matching thread (producer)
DirectBuffer buffer = bufferPool.poll();  // per-instrument SpscArrayQueue
if (buffer == null) {
    countersManager.incrementCounter(bookChangedOverflowSlot);
    return;  // drop event -- slow consumer
}
writeDepthSnapshot(buffer, orderBook);
bookChangedQueue.offer(buffer);

// Market data consumer (consumer)
DirectBuffer buffer;
while ((buffer = bookChangedQueue.poll()) != null) {
    DepthCacheEntry entry = depthCacheStore.get(instrumentId);
    entry.update(buffer);
    snapshotPublisher.publish(entry);
    bufferPool.offer(buffer);  // return to pool
}
```

### 4.4 Audit Off-Path Queue (Topology A)

| Property | Value |
|----------|-------|
| **Direction** | Matching thread (T5) -> Audit Consumer (T7) |
| **Type** | `SpscArrayQueue<MatchingEvent>` |
| **Capacity** | Power-of-two, configurable |
| **Backpressure** | **Drop + increment counter**. Audit is off-critical-path. Dropped events are recoverable from matching-layer event log on restart (watermark-based catch-up). |
| **Metric** | `queue.audit.overflow` counter |

### 4.5 RFQ Inbound Queue

| Property | Value |
|----------|-------|
| **Direction** | RFQ session threads (T3) -> RFQ Sequencer (B/C) or RFQ Engine (A) |
| **Type** | `MpscArrayQueue<RfqCommand>` |
| **Capacity** | Power-of-two, configurable |
| **Backpressure** | `offer()` returns `false` -> session thread sends `BusinessMessageReject (35=j, BusinessRejectReason=4, Text="RFQ queue full")` |
| **Metric** | `queue.rfq.overflow` counter |

### 4.6 RFQ Timer Signal Queue

| Property | Value |
|----------|-------|
| **Direction** | RFQ Timer thread (T13) -> RFQ Consumer thread (T12) |
| **Type** | `SpscArrayQueue<RfqCommand>` (pre-allocated timer command objects) |
| **Capacity** | Power-of-two. Bounded by `market.rfq.max-concurrent-rfqs`. |
| **Backpressure** | Should never overflow if sized correctly. Fail-fast on overflow. |

**Note on standby role:** In Topology B/C when `isHeld()` is false (standby), T13 does **not** enqueue to this queue. Instead, `QuoteWindowManager` and `PerQuoteExpiryMonitor` call `RfqTimerStateTracker.record()`, which stores the timer event as `FIRED_PENDING`. The queue is only used in the primary role. On lease acquisition, T12 (the `rfq-consumer`) flushes all `FIRED_PENDING` records from `RfqTimerStateTracker` as synthetic commands before resuming normal log tailing.

### 4.8 Drop Copy Delivery Queue (per DC session)

Each active drop copy `DropCopySessionState` holds one bounded queue that shuttles `TradeCaptureReport` QFJ `Message` objects from session threads to the single `DropCopyConsumerThread`.

| Property | Value |
|----------|-------|
| **Direction** | Session threads (T1) → Drop Copy Consumer (T18) |
| **Type** | `MpscArrayQueue<quickfix.Message>` (JCTools) — one queue per configured `DROP_COPY` session |
| **Payload** | Pre-built QFJ `TradeCaptureReport` (`Message`) objects. Constructed by `TradeCaptureReportBuilder` on the session thread (T1); allocation is acceptable because the session thread is outside the allocation-free hot path. |
| **Capacity** | `market.drop-copy.queue-size` (default 4096, must be power-of-two) |
| **Producers** | Multiple session threads (MPSC) — a trade between two orders on different sessions causes both the aggressive-side session thread and the passive-side session thread to call `DropCopyDispatcher.fanOut()`. Because both threads may enqueue to the same DC session's queue simultaneously, the queue **must** be MPSC, not SPSC. |
| **Consumer** | Single `drop-copy-consumer` thread (T18) drains all DC session queues in round-robin |
| **Backpressure** | `offer()` returns `false` on full → drop the message, increment `drop_copy_queue_full_total` counter. The `TradeCaptureReport` is **not** lost: QFJ `FileStore` (port C) has already stored the message and will deliver it to the DC client via `ResendRequest` on reconnect. |
| **Idle behavior** | When all queues are empty in a drain pass, T18 calls `LockSupport.parkNanos(100_000L)` (100 µs) before retrying. This avoids busy-spinning on an idle drop copy feed. Blocking operations (including `Object.wait()`, `Thread.sleep()`, I/O system calls that can block) are prohibited; `parkNanos` is the only permitted wait. |
| **Sizing rationale** | Default 4096 matches the order-entry outbound queue capacity. At 10,000 fills/second the queue fills in ~410 ms under a completely stalled `drop-copy-consumer`. In practice the consumer calls `Session.sendToTarget()` which is non-blocking (enqueues to QFJ's internal writer); the queue should rarely exceed single-digit occupancy. |
| **Metric** | `drop_copy_queue_full_total` (per DC session), `drop_copy_delivered_total` (per firm) |

**Queue lifecycle:** The `MpscArrayQueue` is allocated when `ArtioMarketAcceptor.onLogon()` creates a `DropCopySessionState` for a new DC connection. It is discarded (GC-eligible) when `ArtioMarketAcceptor.onLogout()` removes the `DropCopySessionState` from `DropCopyDispatcher.allSessions`. *As built (T-0307, Rule DC-7): every configured drop-copy session's state and queue are created at start-up (`DropCopyDispatcher.hold`), a logon binds them and a clean logout only unbinds them, keeping the queue.* No pool is used for DC messages because they are produced at most once per fill pair (well below the hot-path allocation budget).

### 4.9 F-038 FIX MD Frame Queue (matching dispatch → IoThread writer)

| Property | Value |
|----------|-------|
| **Direction** | Matching dispatch thread (T6) → IoThread writer (T20, one writer's queue per writer) |
| **Type** | JCTools `SpscArrayQueue<FrameSlot>` — one queue per `IoThread` |
| **Producer** | Matching dispatch thread (T6) via `MdFixEventDispatcher`. Single-producer per queue because each `FrameSlot` is routed by `writerIndex(subscriberSessionId)` to exactly one IoThread's queue. |
| **Consumer** | The owning IoThread (T20), in its main drain loop. |
| **Capacity** | `market.md-fix.frame-queue.capacity` (default 1024). Sized for ~1 s of typical event rate per writer (F-038 §4.5.1). |
| **Slot type** | `FrameSlot` record (pre-allocated, pooled per IoThread). Fields: `byte[] bodyBuf`, `int bodyOffset`, `int bodyLength`, `SubscriberSnapshot subscriber`, `int pluginIndex`, `boolean initialSnapshot`, `long rptSeq`, `long sendingTimeNanos`. |
| **Overflow policy** | Drop the frame (do NOT block); increment `md.fix.plugin.missed-frames.total{formatId}`; rate-limited WARN log. Subscriber observes an `RptSeq` gap and re-subscribes per F-026's existing recovery protocol. |
| **Why SPSC** | Each writer thread is the sole consumer of its own queue; the dispatcher is the sole producer per queue (each subscriber's session is bound to exactly one writer thread). Lock-free, CAS-free, false-sharing-padded by JCTools. |
| **Hand-off ordering** | Dispatcher writes body bytes into the per-plugin `byte[]` buffer before `offer`. The queue's `offer` provides happens-before for the writer's `poll`; no additional fence required. The writer copies the bytes out of `bodyBuf` into its own per-session framing scratch *before* returning the slot to the pool, bounding the buffer-reuse window (F-038 §4.4.1). |
| **Metric** | `md.fix.plugin.missed-frames.total{formatId}` |

### 4.10 F-038 Admin-Event MPSC Queue

| Property | Value |
|----------|-------|
| **Direction** | All `SafePluginProxy` instances → `md-fix-admin-writer` (T19) |
| **Type** | Agrona `ManyToOneConcurrentArrayQueue<AdminEvent>` (single shared queue) |
| **Producers** | Every `SafePluginProxy` — they `offer` from whichever thread the failing SPI call ran on (matching dispatch T6, IoThread writer T20, QFJ session thread T1/T2). |
| **Consumer** | `md-fix-admin-writer` (T19) |
| **Capacity** | `market.md-fix.admin-event-queue.capacity` (default 256). Sized for a burst of degraded-plugin notifications; not on the hot critical path. |
| **Slot type** | `AdminEvent` record — per-proxy pool of 16 records (Decision 5 of the F-038 feature tech-design). Drained by the writer thread after `AdminBroadcastChannel.publish()` returns and the record is offered back to its owning proxy's free pool. |
| **Overflow policy** | Drop the admin event; increment `md.fix.plugin.admin-events.dropped.total`; WARN log. Admin events are operational — losing one is acceptable, but a sustained drop rate indicates the writer thread is starved or `AdminBroadcastChannel.publish()` is too slow. |
| **Why MPSC** (not "SPMC" as the F-038 system-design §5.1.1 loosely terms it) | Producers can run on multiple threads simultaneously (matching + writer pool + session threads all run SPI calls through the proxy); the consumer is single. MPSC (`ManyToOneConcurrentArrayQueue`) is the correct Java primitive. The F-038 feature tech-design self-corrected this terminology. |
| **Metric** | `md.fix.plugin.admin-events.dropped.total` |

### 4.7 Queue Summary Table

| Queue | JCTools Type | Capacity | Overflow Policy | On Hot Path? |
|-------|-------------|----------|-----------------|-------------|
| Matching inbound (Topo B/C) | `MpscArrayQueue<ByteBuffer>` | 4096 (default) | Reject to client | Yes (write side) |
| Matching inbound (Topo A) | `MpscArrayQueue<MatchingCommand>` | 4096 (default) | Reject to client | Yes (write side) |
| Session outbound | `SpscArrayQueue` | Configurable | Fail-fast assertion | Yes (write side) |
| BookChanged buffer pool | `SpscArrayQueue` | Per-instrument pool | Drop + counter | No |
| Audit (Topo A) | `SpscArrayQueue` | Configurable | Drop + counter | No |
| RFQ inbound | `MpscArrayQueue` | Configurable | Reject to client | No |
| RFQ timer signals | `SpscArrayQueue` | max-concurrent-rfqs | Fail-fast | No |
| Drop copy delivery (per DC session) | `MpscArrayQueue<quickfix.Message>` | `market.drop-copy.queue-size` (default 4096) | Drop + counter (gap-fill via QFJ FileStore on reconnect) | No |
| F-038 FIX MD frame queue (per IoThread) | `SpscArrayQueue<FrameSlot>` | `market.md-fix.frame-queue.capacity` (default 1024) | Drop + `missed-frames.total` counter (subscriber recovers via F-026 RptSeq gap protocol) | Yes (write side: matching dispatch thread) |
| F-038 Admin-event queue | Agrona `ManyToOneConcurrentArrayQueue<AdminEvent>` | `market.md-fix.admin-event-queue.capacity` (default 256) | Drop + `admin-events.dropped.total` counter | Yes (write side: `SafePluginProxy.onFailure` from any thread, including matching) |

---

## 5. Critical Path Trace (Allocation-Free)

The execution critical path is: inbound queue -> matching -> outbound queue. In Topology B/C, this path must allocate **zero heap objects per order**. Every object on this path is pre-allocated at startup.

### 5.1 Path Trace

```
FIX message received on session thread
  |
  v
[session thread -- NOT allocation-free, but irrelevant to matching hot path]
  FIXTranslator: decode FIX fields
  PreTradeValidator: validate (reads caches, no allocation)
  OrderContextStore: put(orderId, OrderContext)  -- pre-allocated in Topology A
  Encode MatchingCommand onto pre-allocated DirectBuffer (SBE flyweight)
  MPSC offer(commandBuffer)
  |
  v
[sequencer thread (T4) -- Topology B/C only]
  MPSC poll() -> commandBuffer (ByteBuffer)
  Assign sequence number (monotonic counter increment)
  SequencerLogWriter: Chronicle Queue append (memory-mapped, no heap alloc)
  |
  v
[matching thread (T5) -- ALLOCATION-FREE ZONE BEGINS]
  SequencerLogTransport: tail Chronicle Queue (memory-mapped read)
  MdSbeInstrumentRouter: read instrumentId from buffer, route to InstrumentProcessor
  |
  InstrumentProcessor.process(command):
    OrderManager:
      OrderState state = orderStatePool.claim()    // pool claim, no alloc
      state.reset(orderId, sessionId, ...)         // reuse existing object
      orderStates.put(orderId, state)              // Agrona LongHashMap, no boxing
    |
    ClobMatchingEngine.submit(command):
      OrderEntry entry = orderEntryPool.claim()    // pool claim, no alloc
      entry.reset(orderId, price, qty, nanos)      // reuse
      SortedLongKeyMap.put(priceKey, deque)         // pre-allocated arrays, arraycopy
      deque.addLast(entry)                         // ArrayDeque, no alloc (pre-sized)
      |
      [if match found]:
        aggressorFill: read from entry, compute fill
        passiveFill: update resting entry
        MatchingEvent event = eventPool.claim()     // pool claim, no alloc
        event.reset(orderId, execType, fillPx, ...) // reuse
        sessionSpscQueue.offer(event)               // SPSC offer, no alloc
      |
      [if book changed]:
        DirectBuffer buf = bookChangedPool.poll()   // per-instrument buffer pool
        writeDepthSnapshot(buf)                     // write into pre-allocated buffer
        bookChangedQueue.offer(buf)                 // off-path, no alloc
    |
    StopList.checkTriggers(highPx, lowPx):
      [if triggered]:
        MatchingCommand synthetic = syntheticPool.claim()  // pool claim
        ClobMatchingEngine.submit(synthetic)               // recursive, same thread
  |
  [ALLOCATION-FREE ZONE ENDS]
```

### 5.2 Allocation-Free Guarantees

| Operation | Mechanism | Allocation Cost |
|-----------|-----------|----------------|
| Command decode | SBE flyweight over pre-allocated `DirectBuffer` | Zero |
| Order state tracking | Pre-allocated `OrderState` pool (`LongHashMap<OrderState>`) | Zero after warmup |
| Book entry insertion | Pre-allocated `OrderEntry` pool; `SortedLongKeyMap` uses pre-allocated arrays | Zero |
| FIFO queue at price level | `ArrayDeque` pre-sized; level pools recycle empties | Zero after warmup |
| Event production | Pre-allocated `MatchingEvent` pool; flyweight over `DirectBuffer` | Zero |
| SPSC enqueue | `SpscArrayQueue.offer()` -- stores a reference, no copy | Zero |
| BookChanged write | Pre-allocated `DirectBuffer` pool per instrument | Zero |
| Counter update | Agrona `CountersManager.setCounterValue()` -- off-heap write | Zero |
| Stop trigger check | Iterates pre-allocated `SortedLongKeyMap`; no allocation | Zero |
| Logging | Log4j2 async appender: message composed into pre-allocated Disruptor ring buffer slot | Zero on calling thread |
| F-038 dispatcher fan-out (matching dispatch thread) | `MdFixEventDispatcher.dispatch` is allocation-free for body-encode + frame-enqueue: plugin body encoders write into pre-allocated per-plugin `byte[]` buffers; `FrameSlot`s are claimed from per-IoThread pre-allocated pools; registry read is one volatile-read + one Agrona `Int2ObjectHashMap.get` returning an immutable `SubscriberSnapshot[]`. | Zero |
| F-038 `SafePluginProxy` exception path (matching dispatch thread) | Ring-write to a primitive `long[] failureTimestamps`, threshold check via two index reads + one subtraction, on-breach an `AdminEvent` is claimed from the per-proxy pool (no allocation), fields populated by primitive writes + one `System.arraycopy` into the record's pre-allocated `messageBytes`, then `ManyToOneConcurrentArrayQueue.offer` onto the `AdminEventQueue`. `AdminBroadcastChannel.publish()` runs on T19, never on the matching thread. | Zero |

### 5.3 What Is NOT Allocation-Free

The following are explicitly outside the allocation-free zone:

| Component | Why Allocation Is Acceptable |
|-----------|----------------------------|
| Session thread (T1) | Not on matching hot path. FIX message parsing, `OrderContext` creation, `HashMap` operations all allocate. |
| Market data consumer (T6) | Off-path consumer. FIX message construction for snapshots allocates. |
| Audit consumer (T7) | Off-path consumer. Trade record string formatting allocates. |
| Metrics reporter (T9) | Background thread. Micrometer gauge/counter registration allocates. |
| Snapshot writer (T8) | Background thread. Serialization allocates buffers. |
| Topology A (single process) | TC-1 does not apply. `InProcessTransport` passes objects by reference. Allocation-free optimizations retained best-effort. |
| Drop copy consumer thread (T18) | Off-path. `Session.sendToTarget()` and QFJ `FileStore` write allocate. |
| QFJ session thread (T1/T2) `parseDialectMdReqExtensions` (F-038) | Off matching hot path. May allocate per F-038 design §4.6 (plugin-supplied opaque dialect-state record returned to the acceptor). |

### 5.4 F-038 FIX MD Outbound Path

The matching dispatch thread (T6) `BookChanged` handler is extended by F-038 with an allocation-free fan-out step. The complete sequence for a `BookChanged` event:

1. Dequeue the event from the per-instrument off-path queue (existing F-026 step — `SpscArrayQueue` poll, no alloc).
2. Update the `DepthCacheStore` entry (existing F-026 step).
3. `MdFixEventDispatcher.dispatch(event)`:
    a. For each loaded FIX MD plugin: call `safeProxy.encodeSnapshotFullRefreshBody(event, plugin.bodyBuf, 0)`. Allocation-free; populates the per-plugin body buffer in place.
    b. Read `SubscriptionRegistry.snapshot` (one volatile reference read); index by `instrumentId` via Agrona `Int2ObjectHashMap.get` returning an immutable `SubscriberSnapshot[]`.
    c. For each subscriber whose `stateHolder.state == ACTIVE`: claim a `FrameSlot` from the writer's per-IoThread `FrameSlotPool` (`SpscArrayQueue` pop); populate slot fields `(bodyBuf, bodyOffset, bodyLength, subscriber, pluginIndex, initialSnapshot=false, rptSeq, sendingTimeNanos)`; `offer` onto the writer's frame queue.
4. Matching dispatch thread returns to its main drain loop.

Per-event work on the matching dispatch thread: O(N plugins) body-encodes + O(N subscribers) `FrameSlot` enqueues — both allocation-free. Subsequent framing + socket write happens on the IoThread (T20), off the matching hot path.

Reference: F-038 §4.4.1, §4.4.2, §5.1.1; F-038 feature tech-design `MdFixEventDispatcher` and `SafePluginProxy` sections.

---

## 6. Object Pools

All pools are allocated at startup and never resized. Pool exhaustion policies are configurable.

### 6.1 Pool Inventory

| Pool | Object Type | Owner | Size | Exhaustion Policy | Return Trigger |
|------|------------|-------|------|-------------------|---------------|
| Order state pool | `OrderState` | `OrderManager` per matching thread | `market.matching.order-state-pool-size` (default = `max-resting-orders`) | `REJECT` (default) or `THROW` | Order reaches terminal state (Filled, Cancelled, Rejected, Expired) |
| Order entry pool | `OrderEntry` | `ClobMatchingEngine` per thread | Same as order state pool | Same as above | Order removed from book |
| Stop entry pool | `StopEntry` | `StopList` per instrument | Shared with order state pool bound | Same as above | Stop reaches `REMOVED` state |
| Price-level deque pool | `ArrayDeque<OrderEntry>` | `ClobMatchingEngine` per thread | `market.matching.max-price-levels-per-instrument` (default 500) | **Never exhausted** — pool pre-sized to cap; orders beyond cap rejected by Rule 12 before a new level is created. No fallback allocation on the hot path. `MarketConfigValidator` rejects startup if pool size < 1. | Price level emptied (all orders consumed/cancelled) |
| Matching event pool | `MatchingEvent` (POJO or flyweight) | `InstrumentProcessor` per thread | Bounded by max events per matching cycle | Should never exhaust (cycle-scoped reuse) | After SPSC offer completes |
| BookChanged buffer pool | `DirectBuffer` | Per instrument per matching thread | Configurable (small, e.g. 8-16) | Drop event + increment counter | Market data consumer returns after reading |
| SBE encode buffer | `UnsafeBuffer` | Per session thread | 1 per thread (thread-local) | N/A (single reusable buffer) | Reused on each encode call |
| RfqProcessor pool | `RfqProcessor` | `RfqEngine` | `market.rfq.max-concurrent-rfqs` (default 1024) | Reject with `QuoteRequestReject` | RFQ reaches terminal state |
| Synthetic command pool | `MatchingCommand` (POJO) | `StopList` per matching thread | Small fixed pool (e.g. 32) | Should never exhaust (cascade depth-limited) | After synthetic command processed |
| F-038 `FrameSlotPool` | `FrameSlot` | Per IoThread (T20) | `market.md-fix.frame-queue.capacity` (default 1024) per pool | Drop frame + `missed-frames.total`; matching dispatch thread continues immediately | IoThread writer releases the slot after `frameForSession` + socket write returns |
| F-038 `AdminEventPool` | `AdminEvent` | Per `SafePluginProxy` (one pool per loaded plugin) | 16 per proxy (F-038 feature tech-design §5.1.1) | Drop admin event; `admin-events.dropped.total` counter | `md-fix-admin-writer` (T19) releases after `AdminBroadcastChannel.publish()` returns |
| F-038 per-plugin body buffer | `byte[]` | `MdFixEventDispatcher` (one slot per loaded plugin) | `manifest.maxBodyBytes` (default 8 KB) | N/A — single buffer per plugin, overwritten in place each event; reuse bounded by frame-queue capacity per F-038 §4.4.1 | Implicit — overwritten on next event for the same plugin |

### 6.2 Pool Sizing Validation

`MarketConfigValidator` enforces at startup:

```
order-state-pool-size >= max-resting-orders
```

If this constraint is violated, the application fails to start with a descriptive error. This guarantees that under normal operation (pre-trade Rule R-2 limits resting orders), the pool is never exhausted.

F-038 pool sizing constraints validated at startup by `MdFixPropertiesValidator`:

- `FrameSlotPool` cardinality is `market.md-fix.frame-queue.capacity × ioThreadCount` — this is the worst-case in-flight slot count and bounds the dispatcher's body-buffer reuse window (F-038 §4.4.1, §4.5.1).
- `AdminEventPool` is fixed at 16 records per loaded plugin (one burst-window's worth of degraded events). Sized independently of the `AdminEventQueue` capacity because the queue may hold events from multiple plugins simultaneously.
- Per-plugin body buffer is sized by `manifest.maxBodyBytes` declared by each plugin (default 8 KB). Validation rejects boot if any plugin reports `maxBodyBytes` below the minimum required by its declared message templates.

### 6.3 Pool Claim/Release Pattern

```java
// Claim (on matching thread, no allocation)
OrderState state = orderStatePool.claim();
if (state == null) {
    // Pool exhausted -- REJECT policy
    enqueueRejectedEvent(command, "Order pool exhausted");
    countersManager.incrementCounter(poolExhaustedSlot);
    return;
}
state.reset(command.orderId(), command.sessionId());

// Release (on matching thread, same thread that claimed)
orderStatePool.release(state);
```

Pools are implemented as simple array-backed free lists. `claim()` pops from the free list head; `release()` pushes to the free list head. Both are O(1) with zero allocation. Single-threaded access eliminates the need for CAS or locking.

---

## 7. Off-Heap Structures

### 7.1 Agrona CountersManager

```java
CountersManager countersManager = new CountersManager(
    new UnsafeBuffer(new byte[METADATA_LENGTH]),   // off-heap metadata
    new UnsafeBuffer(new byte[VALUES_LENGTH])       // off-heap counter values
);
```

| Property | Value |
|----------|-------|
| Allocation | Once at startup in `MetricsConfiguration` |
| Writer | Each matching thread writes to its own pre-allocated counter slots |
| Reader | `MetricsReporter` (T9) reads all slots via volatile-safe reads |
| Thread safety | Single-writer per slot; reader sees consistent values via Agrona's volatile protocol |
| GC impact | Zero -- buffers are off-heap byte arrays; `UnsafeBuffer` wraps without allocation |

Counter slots are allocated at startup by `countersManager.allocate(name)` and never freed. Example slots:

```
matching.fills.total          (per matching thread)
matching.latency.min.ns       (per matching thread)
matching.latency.max.ns       (per matching thread)
queue.inbound.overflow        (per sequencer shard)
queue.outbound.overflow       (per session)
queue.audit.overflow          (singleton)
queue.bookchanged.overflow    (per instrument)
queue.rfq.overflow            (singleton)
pool.orderstate.exhausted     (per matching thread)
stop.cascade.deferred         (per instrument)
```

### 7.2 Agrona LongHashMap

Used for `OrderManager.orderStates` (keyed on `orderId`) and `RfqRegistry` (keyed on `rfqId`). Agrona's `LongHashMap` avoids boxing `long` keys to `Long` objects, eliminating per-lookup allocation.

### 7.3 Chronicle Queue (Topology B/C)

| Queue | Owner | Purpose | Writer Thread | Reader Thread(s) |
|-------|-------|---------|--------------|-----------------|
| Command log | Sequencer | Durable command record | `sequencer-{shard}` (T4) | `matching-{N}` (T5) primary + standby |
| Event log | Matching layer | Durable event record + audit source | `matching-{N}` (T5) | `audit-consumer` (T7), `EventLogCatchUpReader` |
| BookChanged log | Matching layer | Market data distribution (Topology B) | `matching-{N}` (T5) | `md-consumer` (T6) |
| OrderContext log | Session layer | `OrderContextStore` persistence | `session-oe-{N}` (T1) | Recovery reader (startup only) |

All Chronicle Queue operations are memory-mapped. The appender writes to a memory-mapped file; the tailer reads from it. No heap allocation occurs per append/read. The JVM page cache handles disk I/O transparently.

**Critical constraint:** Chronicle Queue appenders are single-threaded. Each log has exactly one writer thread. Multiple tailers can read concurrently without coordination.

### 7.4 SBE DirectBuffers

Pre-allocated `UnsafeBuffer` instances (one per session thread, one per matching thread) serve as encode/decode targets. SBE flyweight encoders/decoders wrap these buffers without allocating intermediate objects.

```java
// Per-thread pre-allocated buffer (set up at thread start)
private final UnsafeBuffer encodeBuffer = new UnsafeBuffer(new byte[72]);
private final MatchingCommandEncoder encoder = new MatchingCommandEncoder();

// Hot-path encode (zero allocation)
encoder.wrap(encodeBuffer, 0);
encoder.templateId(1);
encoder.orderId(cmd.orderId());
// ... set remaining fields
transport.send(encodeBuffer, 0, encoder.encodedLength());
```

---

## 8. GC Impact Analysis

### 8.1 GC-Free Zones

| Zone | GC Activity | Mechanism |
|------|------------|-----------|
| Matching thread (T5) hot path | **Zero GC** | All objects pre-allocated; no `new` on hot path; Agrona off-heap maps; SBE flyweights |
| Sequencer thread (T4) | **Near-zero GC** | Chronicle Queue append is memory-mapped; sequence counter is a primitive; MPSC poll returns pre-existing references |
| Agrona counter writes | **Zero GC** | Off-heap byte buffer; no object creation |
| Log4j2 hot-path logging | **Zero GC on caller** | Message text composed into pre-allocated Disruptor ring buffer slot; I/O happens on async appender thread |
| F-038 FIX MD outbound fan-out (matching dispatch thread T6) | **Zero GC** | Plugin body encode into per-plugin `byte[]`, registry volatile-read, `FrameSlot` claim from pre-allocated per-IoThread pool, `SpscArrayQueue.offer`. Per F-038 §4.4.1 and §5.1.1. |

### 8.2 GC-Active Zones (Acceptable)

| Zone | GC Activity | Impact on Hot Path |
|------|------------|-------------------|
| Session threads (T1) | FIX message parsing (`String` fields, `Message` objects) | None -- different thread, different CPU |
| Market data consumer (T6) | FIX snapshot message construction | None -- off-path |
| Audit consumer (T7) | Trade record formatting | None -- off-path |
| Metrics reporter (T9) | Micrometer gauge registration, rate computation | None -- background |
| Snapshot writer (T8) | Serialization buffers | None -- background, infrequent |
| F-038 subscribe / unsubscribe / disconnect (session threads T1/T2) | CoW snapshot rebuild allocates a new `SubscriberSnapshot[]` per write; `parseDialectMdReqExtensions` may allocate a plugin-private dialect-state record | None -- session-thread allocation accepted (FMP-5); writes are infrequent (one per `35=V` / logout) |
| F-038 admin-event writer (T19) | `AdminBroadcastChannel.publish()` invocation; may allocate inside the channel implementation | None -- off the matching hot path entirely |

### 8.3 JVM Configuration Recommendations

```
# Minimize GC pauses on matching threads
-XX:+UseZGC                     # Sub-millisecond pauses
-XX:+ZGenerational              # Java 21+ generational ZGC
-Xmx4g -Xms4g                  # Fixed heap size (no resize pauses)
-XX:+AlwaysPreTouch             # Commit pages at startup

# Thread affinity (matching + sequencer threads)
# Platform threads guaranteed by using new Thread() directly in MatchingThreadPool.java (not Thread.ofVirtual())

# Agrona / Chronicle Queue
-XX:MaxDirectMemorySize=2g     # Off-heap for memory-mapped files
--add-opens java.base/sun.nio.ch=ALL-UNNAMED  # Chronicle Queue requirement
```

For Topology B/C production, ZGC is recommended because:
- Sub-millisecond pause times regardless of heap size
- Concurrent marking and relocation do not stop matching threads
- The matching thread's allocation rate is effectively zero, so ZGC has minimal work

### 8.4 GC Metrics

The metrics reporter bridges JVM GC stats into the Micrometer registry:

| Metric | Source |
|--------|--------|
| `jvm.gc.pause.count` | JVM MXBean |
| `jvm.gc.pause.max.ms` | JVM MXBean |
| `jvm.gc.pause.total.ms` | JVM MXBean |
| `jvm.memory.heap.used` | JVM MXBean |
| `jvm.memory.direct.used` | JVM MXBean |

---

## 9. Configuration

All concurrency-related configuration lives under `market.*` in YAML or JDBC config.

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.matching.thread-count` | int | 4 | Number of matching threads in the fixed pool |
| `market.matching.order-state-pool-size` | int | = `max-resting-orders` | Pre-allocated pool size for `OrderState` + `OrderEntry` + `StopEntry` |
| `market.matching.pool-exhaustion-policy` | enum | `REJECT` | `REJECT` returns reject event; `THROW` fails fast |
| `market.matching.stop-cascade-depth-limit` | int | 8 | Max recursive `checkTriggers` calls per original fill |
| `market.pre-trade.max-resting-orders` | int | Configurable | Per-session resting order limit; bounds pool usage |
| `market.transport.type` | enum | `IN_PROCESS` | `IN_PROCESS`, `SOCKET`, `HIGH_PERF` |
| `market.transport.inbound-queue-capacity` | int | 4096 | MPSC inbound queue capacity (must be power-of-two) |
| `market.transport.outbound-queue-capacity` | int | 4096 | SPSC outbound queue capacity per session (must be power-of-two) |
| `market.market-data.depth` | int | 1 | Book depth for `BookChanged` events; determines buffer pool buffer size |
| `market.persistence.enabled` | boolean | false | Enables Chronicle Queue logs, snapshots, watermarks |
| `market.persistence.snapshot-interval-seconds` | int | 300 | Interval between periodic snapshots |
| `market.metrics.enabled` | boolean | true | Enables off-heap counters and MetricsReporter thread |
| `market.metrics.reporting-interval-seconds` | int | 10 | MetricsReporter wake interval |
| `market.rfq.enabled` | boolean | false | Enables RFQ consumer and timer threads |
| `market.rfq.max-concurrent-rfqs` | int | 1024 | RfqProcessor pool size |
| `market.rfq.max-dealers` | int | Configurable | Pre-allocated array size in `QuoteCollector` |
| `market.drop-copy.port` | int | Required if DROP_COPY sessions configured | Port C: QFJ acceptor port for drop copy sessions |
| `market.drop-copy.queue-size` | int | 4096 | Per-DC-session `MpscArrayQueue` capacity (must be power-of-two) |
| `market.drop-copy.store-path` | path | `./data/drop-copy-sessions` | QFJ `FileStore` root directory for port C sessions |
| `market.md-fix.frame-queue.capacity` | int | 1024 | Per-IoThread SPSC frame-queue capacity (F-038 §4.5.1). Must be ≥64. |
| `market.md-fix.admin-event-queue.capacity` | int | 256 | MPSC `AdminEventQueue` capacity (F-038 feature tech-design §5.1.1). |
| `market.md-fix.admin-writer.drain-timeout-millis` | int | 2000 | Shutdown drain timeout for `md-fix-admin-writer` (T19). |
| `market.md-fix.max-subscribers-per-plugin` | int | 200 | Bounds the dispatcher's fan-out iteration on the matching dispatch thread (F-038 design §10). |

Note: the broader `market.md-fix.*` configuration namespace (plugin enablement, dialect bindings, dictionary timeouts, plugin-degraded thresholds) is documented in the F-038 feature tech-design Configuration section. The keys above are the concurrency-relevant subset.

---

## 10. Design Notes

### 10.1 Why MPSC Inbound, SPSC Outbound

The inbound queue is MPSC because multiple session threads (one per FIX session) plus the GTD expiry monitor all post commands to the same sequencer/matching consumer. MPSC queues use an atomic CAS on the producer side but are lock-free on the consumer side. JCTools `MpscArrayQueue` is the industry-standard choice.

The outbound queue is SPSC because each matching thread sends results to each session thread independently. The SPSC invariant holds because instrument pinning (`instrumentId % poolSize`) guarantees that a given matching thread is the sole writer for events concerning its assigned instruments. `SpscArrayQueue` is entirely lock-free and CAS-free on both sides.

### 10.2 Why Single-Threaded Per Instrument

Pinning each instrument to exactly one matching thread eliminates all lock contention on the order book:

- `OrderBook` (bids/asks `SortedLongKeyMap`, `ArrayDeque` at each level) is never shared
- `StopList` is never shared
- `OrderState` per-order records are never shared
- No `synchronized`, no `ReentrantLock`, no CAS on any matching data structure

The alternative -- shared order books with fine-grained locking -- would add contention, complexity, and unpredictable latency. Single-threaded design with a fixed pool avoids over-provisioning (multiple instruments share one thread) while preserving deterministic latency.

### 10.3 Topology A vs B/C Threading Differences

| Aspect | Topology A | Topology B/C |
|--------|-----------|-------------|
| Sequencer thread | Not created. `EmbeddedSequencer` uses `AtomicLong.incrementAndGet()` inline on the session thread — no separate thread, no durable log. | Dedicated `SequencerProcessor` thread per shard. |
| Sequence number assignment | `AtomicLong.incrementAndGet()` CAS on the session thread. This is an accepted contention point in Topology A: multiple session threads compete on a single `AtomicLong`. Acceptable for development and testing; **not suitable for high-throughput load testing** where Topology B/C should be used instead. | `sequencer-{shard}` thread (T4) is the sole writer of the `AtomicLong` counter; no CAS contention. |
| Inbound queue payload | `MatchingCommand` object references (no encoding) | Pre-encoded `java.nio.ByteBuffer` SBE frames |
| Inbound queue consumer | Matching dispatcher / `MdSbeInstrumentRouter` (T5) | `SequencerProcessor` (T4) — appends to Chronicle Queue; matching tails the log |
| Snapshot scheduler | Not created | Periodic background thread |
| Lease heartbeat | Not created (`InMemoryLeaseManager`) | etcd TTL lease heartbeat thread |
| Allocation-free guarantee | Best-effort (TC-1 explicitly does not apply) | Mandatory (TC-1) |
| Chronicle Queue | Not used | Command log, event log, BookChanged log, OrderContext log |

### 10.4 Cascade Depth Limiting

Stop order triggers can cascade: a triggered stop fills, which triggers more stops. The cascade depth is bounded by `market.matching.stop-cascade-depth-limit` (default 8). This counts recursive `checkTriggers` calls, not individual stop submissions. Stops deferred by the limit remain in `RESTING` state and trigger naturally on the next qualifying fill.

This is the only mechanism in the system where matching thread hold time is bounded by configuration rather than by data structure size.

### 10.5 Buffer Pool Ownership Protocol (BookChanged)

The matching thread and market data consumer share `DirectBuffer` references through a pool, but never access the same buffer simultaneously:

1. Matching thread **claims** buffer from pool (removes from `SpscArrayQueue`)
2. Matching thread **writes** depth snapshot into the buffer
3. Matching thread **enqueues** buffer reference to `bookChangedQueue`
4. Market data consumer **dequeues** buffer reference
5. Market data consumer **reads** buffer, updates `DepthCacheStore` (per-instrument `DepthCacheEntry`), publishes
6. Market data consumer **returns** buffer to pool (adds back to `SpscArrayQueue`)

At no point do two threads access the same buffer contents. Ownership is transferred via queue operations. This is a single-writer/single-reader pattern with explicit handoff.

### 10.6 Warm Standby Pre-Connection (Topology B/C)

The standby matching process pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints at startup, before acquiring the lease. On promotion (lease acquisition), these connections are already open. This eliminates setup delay on the hot path during failover.

The standby applies all commands from the sequencer log, maintains an up-to-date order book, and writes all produced events to its local event log — but routes events to a null SPSC sink (no session-layer delivery) until `isHeld()` returns true. On lease acquisition:

1. Any stops in `TRIGGERED_PENDING` state get their synthetic commands submitted
2. SPSC event routing switches from `NullSpscSink` to live session SPSC queues (event log writes continue unchanged)
3. The fencing token is passed with each SPSC write to guard against split-brain

### 10.7 False-Sharing Prevention

JCTools `MpscArrayQueue` and `SpscArrayQueue` are internally padded to prevent false sharing on cache lines. The queue's internal head/tail pointers reside on separate cache lines (64-byte padding). No additional padding is required by application code.

Agrona `CountersManager` allocates counter values at offsets that align to cache lines, ensuring that adjacent counter slots written by different threads do not share a cache line.

### 10.8 F-038 SafePluginProxy Hot-Path Discipline

`SafePluginProxy` (F-038 §5.1.1) wraps every `MdFixFormatPlugin` call in try/catch. The exception path is designed to be allocation-free on the matching dispatch thread:

- The failure ring is a primitive `long[] failureTimestamps`; no boxing.
- Threshold detection is two index reads + one subtraction against `windowNanos`; no allocation.
- On a breach, an `AdminEvent` is claimed from the per-proxy `AdminEventPool` (16-slot pool); fields are populated by primitive writes plus one `System.arraycopy` of the exception message bytes into the record's pre-allocated `messageBytes` buffer (truncated at 512 bytes per OBS-2).
- `AdminEventQueue.offer` (`ManyToOneConcurrentArrayQueue`) is lock-free and allocation-free on success.
- `AdminBroadcastChannel.publish()` — which may allocate — runs on `md-fix-admin-writer` (T19), never on the matching thread.
- `onSuccess()` clears `suppressDegradedUntilSuccess` (one volatile write) on every non-throwing call, re-arming the degraded-event emitter without re-firing for the same fault episode.

The OBS-2 contract only requires *eventual* threshold detection, so `ringHead` and `suppressDegradedUntilSuccess` are volatile primitives — no CAS, no locks. Cross-reference F-038 §5.1.1 and F-038 feature tech-design `SafePluginProxy` section.

### 10.9 F-038 CoW SubscriptionRegistry Semantics

`SubscriptionRegistry` (F-038 §5.2.1) holds a `volatile Int2ObjectHashMap<SubscriberSnapshot[]> snapshot`. Subscribe / unsubscribe / disconnect on session threads (T1/T2) each:

1. Acquire the single-writer guard (synchronized block on a sentinel object).
2. Read the current snapshot reference.
3. Build a new immutable `SubscriberSnapshot[]` for the affected instrument by copying the prior array and appending / removing the relevant element.
4. Allocate a new `Int2ObjectHashMap<SubscriberSnapshot[]>` shallow-copy with the updated array swapped in.
5. Volatile-write the new map into the `snapshot` field.
6. Release the guard.

The matching dispatch thread (T6) read path is one volatile-read + one `Int2ObjectHashMap.get` returning the immutable `SubscriberSnapshot[]` — allocation-free.

The `state` field on each `SubscriberSnapshot.stateHolder` is independently volatile and transitions `PENDING_SNAPSHOT → ACTIVE` on the IoThread (T20) after the initial `35=W` framing write completes. This is a separate happens-before chain from the snapshot CoW: the dispatcher's stale read of `state` simply causes the subscriber to be skipped one extra event, which is correct per Rule SUB-7 (no `35=X` may reach the wire before the corresponding `35=W`). Cross-reference F-038 §4.4.2, §5.2.1.

### 10.10 F-038 Admin-Event Queue Is MPSC, Not SPMC

The F-038 system-design §5.1.1 uses the label "SPMC" for the admin-event queue, but the actual concurrency shape is many-producers / one-consumer (MPSC): every `SafePluginProxy` may `offer` from whichever thread the failing SPI call ran on (matching dispatch T6, IoThread writer T20, QFJ session thread T1/T2), while the sole consumer is `md-fix-admin-writer` (T19). The F-038 feature tech-design self-corrected this terminology; the implementation uses Agrona's `ManyToOneConcurrentArrayQueue`. concurrency.md uses MPSC consistently.

---

## Change Log

| Version | Date | Issue | Change | Reason |
|---------|------|-------|--------|--------|
| 2 | 2026-03-18 | AL-01, AL-02 | §4.1 split into §4.1a (Topology B/C: `MpscArrayQueue<java.nio.ByteBuffer>`, consumer = sequencer thread T4) and §4.1b (Topology A: `MpscArrayQueue<MatchingCommand>` via `InProcessTransport`, consumer = matching dispatcher T5). Updated §4.7 queue summary table to show two rows. Updated §4.1a drain loop pseudocode to show `ByteBuffer` dequeue and Chronicle Queue append. | Prior §4.1 incorrectly showed `MpscArrayQueue<MatchingCommand>` as the single type and mixed sequencer/matching drain loops. In Topology B/C, session threads enqueue pre-encoded SBE byte frames, not decoded `MatchingCommand` objects. |
| 2 | 2026-03-18 | CM-04 | §10.3 Topology A vs B/C table: expanded "Sequencer thread" and added "Sequence number assignment" row noting that `EmbeddedSequencer` uses `AtomicLong.incrementAndGet()` CAS inline on the session thread; documented this as an accepted contention point in Topology A not suitable for high-throughput load testing. | Concurrency model lacked documentation of the Topology A CAS contention point, which is important for users choosing a topology for performance benchmarking. |
| 2 | 2026-03-18 | CM-12 | §1 Thread Inventory: expanded T12 description to note that on lease acquisition (Topology B/C) the rfq-consumer flushes `RfqTimerStateTracker` pending records before resuming log tailing. Expanded T13 description to explicitly document the standby vs. primary behavior (`RfqTimerStateTracker.record()` vs. `RfqTimerCommandPublisher.publish()`). §3 Thread Ownership Map: added `RfqTimerStateTracker` row. §4.6 RFQ Timer Signal Queue: added standby-role note explaining when the queue is bypassed and `RfqTimerStateTracker` is used instead. | `RfqTimerStateTracker` was defined in market-rfq.md and java-conventions.md but not reflected in the concurrency model; omitting it would leave the standby timer behavior undocumented. |
| 2 | 2026-03-18 | CM-02 | §3 Thread Ownership Map: replaced `DepthCache` with `DepthCacheStore` (`Int2ObjectHashMap<DepthCacheEntry>`) as the owned structure. §2.2 Shutdown Order step 9: updated "flushes DepthCache" to "flushes DepthCacheStore". §4.3 buffer ownership protocol text and §10.5 updated to reference `DepthCacheStore` (container) and `DepthCacheEntry` (per-instrument state). §1 T6 thread description updated to name both classes. | `DepthCache` was the legacy name; `market-marketdata.md` defines `DepthCacheStore` as the container and `DepthCacheEntry` as the per-instrument state. Using the correct names prevents confusion during implementation. |
| 3 | 2026-03-18 | CF-10 | §1 Thread Inventory: added T18 `drop-copy-consumer` (market-session, 1 thread, all topologies conditional, no pinning). §2.1 Startup Order: added step 22 for T18 start and step 25 for drop copy port C acceptor open. §2.2 Shutdown Order: updated step 1 to close port C; added step 12 for T18 drain; renumbered Phase 6 steps; added T18 to key invariants. §3 Thread Ownership Map: added `DropCopySessionState` row (T18 owns drain, T1 produces). §3.1 Shared State Inventory: added `DropCopyDispatcher.firmIndex`, `DropCopyDispatcher.allSessions`, and `TradeReportIdGenerator.counter` rows. §4.8 new section: per-DC-session `MpscArrayQueue<quickfix.Message>` with sizing rationale, producer/consumer roles, MPSC justification (cross-session trades), backpressure policy (drop + QFJ FileStore gap-fill), idle behavior (`parkNanos` 100 µs), and metrics. §4.7 Queue Summary Table: added drop copy delivery row. §5.3 What Is NOT Allocation-Free: added T18 row. §9 Configuration: added `market.drop-copy.port`, `market.drop-copy.queue-size`, and `market.drop-copy.store-path`. | Feature 017 (drop copy) introduces `DropCopyConsumerThread` (T18) and per-DC-session `MpscArrayQueue` instances. These were absent from the thread inventory and ownership map. |

### 2026-05-18 — F-038 FIX Market Data Plugins concurrency contributions

Records the concurrency primitives introduced by F-038 (FIX Market Data Plugins). Source feature tech-design at `docs/tech-design/features/038-fix-market-data-plugins.md`; system-design at `docs/system-design/features/038-fix-market-data-plugins/`.

- **§1 Thread Inventory**: added T19 `md-fix-admin-writer` thread (market-marketdata, conditional, 1); added T20 `md-io-thread-{N}` row to surface F-026's existing writer pool (which was previously implicit in concurrency.md) with the F-038 frame-queue additions; expanded T6 `md-consumer` Purpose cell to note F-038 dispatcher routing.
- **§2 Thread Lifecycle**: inserted T19 startup as step 18a (Phase 3 alongside T9); inserted T19 shutdown drain as step 10a (Phase 5, between T7 audit-consumer drain and T17 sink flush) with a `market.md-fix.admin-writer.drain-timeout-millis` bound.
- **§3 Ownership Map**: removed `SubscriptionRegistry` row (promoted to §3.1); tombstone reference added explaining the new shared-state representation.
- **§3.1 Shared State**: added `SubscriptionRegistry.snapshot` (CoW under single-writer guard), `SubscriberSnapshot.stateHolder.state` (volatile primitive; PENDING_SNAPSHOT → ACTIVE), and `AdminEventQueue` (MPSC) rows — three distinct happens-before chains independently auditable.
- **§4 Queue Design**: added §4.9 FIX MD Frame Queue (per-IoThread SPSC, default capacity 1024, drop-on-overflow) and §4.10 Admin-Event Queue (MPSC, default capacity 256, drop-on-overflow); updated §4.7 summary table with both rows.
- **§5 Critical Path**: added §5.4 F-038 FIX MD outbound path (matching dispatch thread); added two rows to §5.2 Allocation-Free Guarantees (dispatcher fan-out and SafePluginProxy exception path); added one row to §5.3 What Is NOT Allocation-Free (`parseDialectMdReqExtensions` session-thread allocation accepted).
- **§6 Object Pools**: added `FrameSlotPool` (per-IoThread, 1024 slots default), `AdminEventPool` (per-proxy, 16 records), per-plugin body buffer; added §6.2 F-038 pool sizing validation paragraph.
- **§7 Off-Heap**: no changes (F-038 body buffer is heap `byte[]` per F-038 Decision 8, preserving byte-identity with F-026 `DeltaEncoder.encodeBuffer`).
- **§8 GC**: updated §8.1 GC-Free Zones to include the F-038 outbound path (matching dispatch thread T6); updated §8.2 GC-Active Zones to include session-thread subscribe / unsubscribe CoW rebuilds and the T19 admin-writer publish path (both off the matching hot path).
- **§9 Configuration**: added four `market.md-fix.*` concurrency-relevant keys (`frame-queue.capacity`, `admin-event-queue.capacity`, `admin-writer.drain-timeout-millis`, `max-subscribers-per-plugin`) with a note that the broader `market.md-fix.*` namespace lives in the F-038 feature tech-design.
- **§10 Design Notes**: added §10.8 F-038 SafePluginProxy hot-path discipline, §10.9 F-038 CoW SubscriptionRegistry semantics, §10.10 F-038 admin-event queue is MPSC, not SPMC (terminology clarification).

Drive-by: corrected a doc-bug in F-038's source docs. The admin-event queue is MPSC (many producers, one consumer), not "SPMC" as the system-design's §5.1.1 wording loosely suggests. The F-038 feature tech-design self-corrected this; concurrency.md is consistent with the correction (Agrona `ManyToOneConcurrentArrayQueue`).

Cross-feature follow-ups (NOT in this pass, tracked):

- `architecture.md` §4 threading model and §3.14 shutdown drain need T19 + F-038 dispatcher updates (deferred from F-038 Tier 1 T1-4).
- `architecture.md` §5 needs the `market.md-fix.*` config keys integrated into the venue-wide schema.
- The F-038 system-design §5.1.1's "SPMC" wording should be cleaned up in a Tier 3 doc-pass.
