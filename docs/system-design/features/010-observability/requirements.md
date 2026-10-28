# Feature 010 — Observability and Metrics: Requirements

> See [design.md](design.md) for design decisions and approach.
> See also: [../../system/decisions/006-observability.md](../../system/decisions/006-observability.md)

---

## Rules

### Rule O-01 — Metric Categories

Six metric categories are captured: (1) matching-layer latency, (2) throughput, (3) queue health, (4) JVM/GC, (5) business/book state, (6) error rates.

### Rule O-02 — Latency Measurement

Matching-layer latency is measured as a sliding window (min/max/mean) over a configurable window of recent samples; only every Nth command is sampled (configurable `latencySampleRate`); two `System.nanoTime()` calls are made only on sampled commands.

### Rule O-03 — Off-Heap Counters

All metric counters and gauges on the matching and session threads use off-heap counter slots; no heap allocation, no synchronisation, and no metrics registry calls on the hot path.

### Rule O-04 — MetricsReporter Thread

A dedicated background `MetricsReporter` thread wakes at a configurable interval, reads all off-heap counter slots, computes derived values (rates, window statistics), and updates a metrics registry.

### Rule O-05 — Export Backends

The metrics registry supports two simultaneously active export backends: Prometheus pull (served by the management server at `/actuator/prometheus`) and StatsD push (sends UDP datagrams at the reporting interval); each backend independently enabled via config.

### Rule O-06 — Metric Tags

All instrument-level metrics are tagged with `instrumentId`; thread-level metrics with `threadId`; session-level metrics with `sessionId`. **`sessionId` is defined as the FIX `SenderCompID` of the participant** — a stable string identity that persists across reconnects. It must not be a per-TCP-connection handle (e.g., a Netty channel ID), which would be ephemeral and would cause unbounded time-series growth in a Prometheus TSDB over the system's lifetime.

### Rule O-07 — Business/Book-State Gauges

Business/book-state gauges (open order count, stop order count, bid/ask price-level counts, cumulative trade volume and notional) are maintained as off-heap counters by each instrument processor and read by the reporter thread.

### Rule O-08 — Metrics Disabled Mode

When metrics are disabled in config the reporter thread is not started, no off-heap counter slots are allocated, and no metrics dependency is exercised at runtime; overhead is exactly zero.

### Rule N-09 — Structured Logging

Structured log output (one line per significant event) via an async appender; logging must not allocate on the matching thread.

## Metric Catalogue

### Latency (matching thread)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.command.latency.min.ns` | Gauge | `threadId` | Minimum latency in current window (ns) |
| `matching.command.latency.max.ns` | Gauge | `threadId` | Maximum latency in current window (ns) |
| `matching.command.latency.mean.ns` | Gauge | `threadId` | Mean latency in current window (ns) |
| `matching.command.latency.sample.count` | Counter | `threadId` | Total samples recorded since startup |

### Throughput (matching thread + session threads)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.commands.received.total` | Counter | `threadId` | Commands dequeued from MPSC since startup |
| `matching.orders.new.total` | Counter | `threadId` | NewOrder commands processed |
| `matching.orders.cancelled.total` | Counter | `threadId` | Cancel / CancelAll commands processed |
| `matching.fills.total` | Counter | `threadId` | Fill events produced (each side of a match counts once) |
| `matching.stop.triggered.total` | Counter | `threadId` | Stop orders triggered (price condition met and re-entered as limit orders) since startup |
| `matching.stop.cascade.depth.max` | Gauge | `threadId` | Maximum stop trigger cascade depth reached in a single `checkTriggers` call; updated each drain cycle; useful for detecting worst-case latency spikes caused by stop cascades |
| `session.messages.received.total` | Counter | `sessionId` | FIX messages received on this session |
| `session.messages.sent.total` | Counter | `sessionId` | FIX messages sent on this session |

### Queue Health (matching thread)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `queue.mpsc.depth` | Gauge | `threadId` | MPSC inbound queue depth at last drain cycle start |
| `queue.mpsc.highwater.total` | Counter | `threadId` | Maximum MPSC depth reached since startup (monotonically non-decreasing; Counter by Prometheus convention) |
| `queue.spsc.depth` | Gauge | `sessionId` | SPSC outbound queue depth sampled by the matching thread |
| `queue.outbound.overflow.total` | Counter | `sessionId` | SPSC outbound queue overflows since startup; session is terminated on each occurrence (see alert rules) |
| `queue.inbound.overflow.total` | Counter | `threadId` | MPSC inbound queue overflows (commands dropped) since startup; indicates matching layer undersized for order flow |
| `queue.rfq.overflow.total` | Counter | `threadId` | RFQ inbound queue overflows since startup |

### JVM / GC (Micrometer binders, no off-heap involvement)

Bound automatically by JVM binders. Key metrics:

| Metric name | Description |
|-------------|-------------|
| `jvm.gc.pause` | GC pause duration and count per GC cause |
| `jvm.memory.used` / `jvm.memory.max` | Heap and non-heap by memory pool |
| `jvm.threads.live` | Live thread count |
| `system.cpu.usage` / `process.cpu.usage` | CPU utilisation |

### Business / Book State (matching thread -> MetricsReporter)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `book.open.orders` | Gauge | `instrumentId` | Resting limit orders in the book |
| `book.stop.orders` | Gauge | `instrumentId` | Resting stop / stop-limit orders |
| `book.bid.levels` | Gauge | `instrumentId` | Number of distinct bid price levels |
| `book.ask.levels` | Gauge | `instrumentId` | Number of distinct ask price levels |
| `book.trade.volume.total` | Counter | `instrumentId` | Cumulative fill quantity since startup |
| `book.trade.notional.total` | Counter | `instrumentId` | Cumulative fill notional, in currency × 10,000 (Feature 018 Rule NV-1), since startup |

### HA / Replication (Topology B/C only)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.standby.lag.sequences` | Gauge | `shardId` | Number of sequencer log entries the standby is behind the primary's current tail. Zero in Topology A (single-process). Used by the alert rule for standby lag and by the operator tooling's handoff readiness check. |

### Persistence (snapshot I/O thread + matching thread)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.snapshot.serialize.ns` | Gauge | `threadId` | Duration of the matching-thread serialization phase for the most recently triggered snapshot (nanoseconds) |
| `matching.snapshot.io.ns` | Gauge | `threadId` | Duration of the background I/O flush phase for the most recently completed snapshot write (nanoseconds) |
| `matching.snapshot.skips.total` | Counter | `threadId` | Snapshot trigger skips since startup; a skip occurs when the I/O thread has not finished the previous snapshot when the next trigger fires (see alert rules) |

### Error Rates (session threads -> MetricsReporter)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `session.orders.rejected.total` | Counter | `sessionId` | Orders rejected by the session layer |
| `session.messages.malformed.total` | Counter | `sessionId` | Inbound FIX messages that failed parsing |
| `session.disconnects.total` | Counter | `sessionId` | Unexpected disconnects (not a clean Logout) |
| `matching.errors.total` | Counter | `threadId` | Unexpected errors during command processing |

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-OB-01 | Latency metrics (min/max/mean) computed over configurable sliding window; only sampled commands incur nanoTime calls | Unit |
| AC-OB-02 | Off-heap counters updated on matching thread with no heap allocation | Unit |
| AC-OB-03 | MetricsReporter thread reads off-heap slots and updates metrics registry at configurable interval | Unit |
| AC-OB-04 | Prometheus endpoint (`/actuator/prometheus`) exposes all configured metrics | Integration |
| AC-OB-05 | StatsD push sends UDP datagrams at reporting interval when enabled | Integration |
| AC-OB-06 | All instrument-level metrics tagged with `instrumentId`; thread-level with `threadId`; session-level with `sessionId` | Unit |
| AC-OB-07 | Business/book-state gauges (open orders, stop orders, bid/ask levels, trade volume/notional) readable from MetricsReporter | Unit |
| AC-OB-08 | When metrics disabled: no reporter thread started, no off-heap slots allocated, zero runtime overhead | Unit |
| AC-OB-09 | Structured log output in JSON Lines format via async appender; no logging on matching thread | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.metrics.enabled` | boolean | `true` | Enable/disable metrics subsystem |
| `market.metrics.reporting-interval-seconds` | positive integer | 10 | MetricsReporter wake interval. Unit: seconds (integer). Deprecated alias `reporting-interval-ms` (milliseconds) is accepted for backward compatibility but will be removed in v2.0. |
| `market.metrics.latency-sample-rate` | positive integer | 1000 | Controls the sampling rate for order-to-acknowledgement and sweep latency histograms; every Nth order is measured. A value of 1 (measure every order) is prohibited in Topology B/C production deployments as it adds per-order allocation overhead from histogram recording. `MarketConfigValidator` emits a WARN if `latency-sample-rate=1` and `market.topology` is not `single-process` |
| `market.metrics.latency-window-size` | positive integer | 1000 | Sliding window size for latency statistics |
| `market.metrics.prometheus.enabled` | boolean | `true` | Enable Prometheus pull endpoint |
| `market.metrics.statsd.enabled` | boolean | `false` | Enable StatsD push |
| `market.metrics.statsd.host` | string | `localhost` | StatsD server host |
| `market.metrics.statsd.port` | integer | 8125 | StatsD server port |

## Edge Cases

- Metrics disabled: no reporter thread, no off-heap slots, no metrics dependency exercised; zero overhead
- Matching thread anomalies (pool exhaustion, queue overflow): incremented as off-heap counters by matching thread; read and logged by MetricsReporter (matching thread never calls logging)
- Structured log ring buffer overflow: session threads block briefly (`BLOCK` wait strategy); non-critical threads may use `DISCARD`
- Very high throughput: latency sampling rate limits nanoTime overhead to 1/N commands

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [001 -- CLOB Matching Engine](../001-clob-matching-engine/) | Book-state gauges maintained by InstrumentProcessor |
| [004 -- Pre-Trade Checks](../004-pre-trade-checks/) | Rejection counts tracked per session |
| [005 -- FIX Session](../005-fix-session/) | Session message counts and disconnect metrics |
| [009 -- Persistence](../009-persistence/) | Snapshot completion events logged as structured events |
