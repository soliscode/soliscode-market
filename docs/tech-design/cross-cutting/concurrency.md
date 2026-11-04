# Electronic Market — Concurrency

> Threading model, queues, memory ordering, and allocation strategy.

---

## 1. Threading Model

| Thread / Pool | Owner | Responsibility | Count |
|--------------|-------|---------------|-------|
| Session (order-entry) | `market-session` | One thread per FIX session; validates FIX, runs pre-trade checks, encodes command, enqueues; also drains per-session outbound queue to send FIX responses | 1 per session |
| Session (market-data) | `market-session` | Separate from order-entry; handles MarketDataRequest and sends snapshots | 1 per MD session |
| Sequencer | `market-sequencer` | Drains inbound MPSC queue from session threads; assigns monotonic sequence number; appends SequencedCommand to Chronicle Queue log; not created in Topology A | 1 per matching shard |
| Matching pool | `market-matching` | Each thread owns a set of instruments (`instrumentId % poolSize`); tails sequencer log; routes through InstrumentProcessor/OrderManager/MatchingEngine; no locking | Fixed size, configurable |
| Market Data Consumer | `market-marketdata` | Tails BookChanged log (Topology B/C) or in-memory queue (Topology A); updates DepthCache; triggers SnapshotPublisher | 1 |
| Audit Consumer | `market-audit` | T-0307: `AuditTradeRecorder`. Tails matching's event log (or transport events queue) and the RFQ journal with durable positions (Topology B), or drains the pollers' `AuditFeed` (Topologies A, C); writes trade records with each source's position | 1 |
| Snapshot Scheduler | `market-app` | Wakes at configured interval; serialises order book + stop list per instrument to disk; records command-log position | 1 (not in Topology A) |
| Metrics Reporter | `market-app` | Reads off-heap counter slots; computes rates and latency windows; updates Micrometer registry | 1 (not created if metrics disabled) |
| Async Log Appender | Log4j2 internal | LMAX Disruptor-backed; drains ring buffer; performs actual I/O | 1 |
| GTD Expiry Monitor | `market-session` | Low-priority; sleeps until next expiry; encodes Cancel commands for expired GTD orders | 1 (not created if no GTD orders accepted) |
| RFQ Command Consumer | `market-rfq` | Drains RfqCommand MPSC queue; dispatches to RfqProcessor by rfqId; single-threaded access to all RfqProcessor instances | 1 (not created if RFQ disabled) |
| RFQ Timer | `market-rfq` | Shared by QuoteWindowManager and PerQuoteExpiryMonitor; fires window-close and per-quote expiry signals | 1 (not created if RFQ disabled) |

## 2. Thread Ownership Rules

- Each instrument's `OrderBook` and `StopList` are owned by exactly one `InstrumentProcessor` thread -- no locking needed
- `OrderManager` (`LongHashMap<OrderState>`) is single-writer per instrument subset
- `OrderContextStore` is accessed only by the owning session thread
- All `RfqProcessor` instances are accessed only by the single RFQ Command Consumer thread
- Off-heap counter slots: single-writer per slot (the owning thread writes, the MetricsReporter reads)
- No locks on the hot path

## 3. Inter-Thread Communication

| Producer | Consumer | Mechanism | Ordering Guarantee |
|----------|----------|-----------|-------------------|
| Session threads (multiple) | Sequencer (Topo B/C) or Matching (Topo A) | `MpscArrayQueue<MatchingCommand>` (JCTools) | Total order per queue; FIFO within producer |
| Matching thread | Session layer's outbound-event poller | **Event journal** (ADR 045): the Chronicle event log where persistence is on, read by a tailer (or the event log relay, `ROLE_DRIVEN` `AERON`); in Topology A an in-memory ring of pre-allocated event slots with a position per reader; the cluster's output stream | Total order per shard; each reader reads every event once, from its own position |
| Matching thread | Market Data Consumer | Off-path queue (`SpscArrayQueue`) with pooled `DirectBuffer`s | FIFO |
| Matching thread | Audit Consumer | Off-path `SpscArrayQueue` (Topology A) or Chronicle Queue tailer (Topology B/C) | FIFO |
| RFQ session threads | RFQ Sequencer (Topo B/C) or RFQ Engine (Topo A) | `MpscArrayQueue<RfqCommand>` | Total order per queue |
| RFQ Engine | Session thread | `SpscArrayQueue<RfqEvent>` (per-session) | Total order per queue |

Both JCTools queue types are false-sharing-padded; no lock or CAS on the fast path. Pre-allocated with a power-of-two capacity.

```java
// Inbound: multiple session threads -> one matching thread
MpscArrayQueue<MatchingCommand> inbound = new MpscArrayQueue<>(4096);

// Outbound (ADR 045): matching appends to the event journal; the session poller reads it
long position = journal.append(event);          // matching thread; never waits on a Chronicle log
MatchingEvent next = reader.poll();             // session poller, from its own position

// Matching thread drain loop (non-blocking)
while (true) {
    MatchingCommand cmd = inbound.poll();
    if (cmd == null) { /* spin or yield */ continue; }
    process(cmd);
}
```

### Queue Overflow / Backpressure Policies

| Queue | Type | Overflow Policy |
|-------|------|-----------------|
| Inbound command queue | `MpscArrayQueue` | **Reject**: session thread receives `false` from `offer()`; sends `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled -- internal queue full")` |
| Event journal (matching → session poller) | Chronicle event log / in-memory ring / cluster stream | **Never dropped; matching never waits on the session layer.** Only the in-memory journal (Topology A) can make its writer wait: when the slowest reader is a whole ring behind (`matching.journal.writer.waits`). The poller's lag is `session.journal.lag.*`. See ADR 045 |
| Session → client (Artio) | Library publication + the engine's per-connection buffer | **Never dropped.** A refused send is retried; a disconnected client's message goes to its held offline session; a slow client is disconnected alone by Artio's engine past `market.artio.engine.slow-consumer.*` (4 MiB or 30 s) and recovers by resend. See ADR 045 |
| Audit queue (Topology A) | `SpscArrayQueue` | **Drop + increment counter**: event dropped, `queue.audit.overflow` incremented; audit consumer recovers from event log on restart |
| RFQ command queue | `MpscArrayQueue` | **Reject**: session thread sends `BusinessMessageReject (35=j)` with `BusinessRejectReason=4` and `Text="RFQ queue full"` |
| BookChanged buffer pool | Per-instrument `SpscArrayQueue` | **Drop + increment counter**: if pool exhausted, event dropped, overflow counter incremented (slow-consumer backpressure) |

## 4. Memory Ordering

| Operation | Ordering | Notes |
|-----------|----------|-------|
| JCTools queue `offer()`/`poll()` | Release/Acquire on internal sequence counters | Ensures visibility of all fields written before enqueue |
| Agrona off-heap counter writes | Volatile-safe (Agrona protocol) | Single-writer per slot; reporter thread reads with volatile semantics |
| Chronicle Queue append/read | Memory-mapped file with Agrona barriers | OS page-cache backed; process-crash safe |

## 5. Allocation Strategy

| Path | Allocation Policy | Mechanism |
|------|------------------|-----------|
| Hot path (inbound queue -> matching -> outbound queue) | Zero allocation | Pre-allocated `DirectBuffer`s, SBE flyweight encoders/decoders, pre-populated `OrderState` pool (`LongHashMap`), `SortedLongKeyMap` with pre-allocated parallel arrays |
| BookChanged emission | Zero allocation | Per-instrument pool of pre-allocated `DirectBuffer`s; claimed before write, released after read |
| Off-heap metrics | Zero allocation | Agrona `CountersManager` with pre-allocated counter slots; direct memory writes |
| Session layer (cold path) | Normal allocation | Standard JDK `HashMap`, FIX message construction via QuickFIX/J |
| Logging | Minimized | Log4j2 async appender via LMAX Disruptor ring buffer; matching thread never calls logging methods |

### Key Data Structures (Allocation-Free on Hot Path)

| Use Case | Structure | Rationale |
|----------|-----------|-----------|
| Bid price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=`Long.MAX_VALUE - price` | Pre-allocated sorted array; O(1) best-price; cache-friendly depth traversal |
| Ask price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=price | Same structure; natural ascending key order |
| FIFO within price level | `ArrayDeque<OrderEntry>` | O(1) head/tail; no boxing |
| Order state by orderId | `LongHashMap<OrderState>` (Agrona) | Off-heap-friendly; no boxing; allocation-free after warmup |

## 6. Shutdown Protocol

Threads are signaled to stop in strict dependency order to ensure no in-flight commands or events are lost:

1. **Close FIX acceptor port** -- no new Logons
2. **Logout all sessions** -- trigger cancel-on-disconnect for each
3. **Stop GTD Expiry Monitor** -- no new Cancel commands injected after MPSC queue declared drained
4. **Drain session threads** -- wait for all session threads to finish encoding final commands
5. **Drain sequencer** -- sequencer processes all remaining MPSC entries, flushes Chronicle Queue (Topology B/C)
6. **Drain matching threads** -- process all remaining sequenced commands; enqueue final events
7. **Drain the event journal** -- the session poller reads the journal to its tail; every ExecutionReport is sent (ADR 045)
8. **Drain off-path consumers** -- Market Data Consumer and Audit Consumer drain their respective queues
9. **Final snapshot** -- Snapshot Scheduler takes a final snapshot after matching threads have drained
10. **Drain async log appender** -- Log4j2 ring buffer flushed; all structured log entries written to disk

Topology A (single process): all layers share one JVM; steps 5 and 9 are no-ops.
Topology B/C (multi-process): each process shuts down independently following its respective subset of this sequence.
