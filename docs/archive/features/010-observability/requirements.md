# Feature 010 — Observability and Metrics: Requirements

> Design, tasks, and progress are [MISSING - NEEDS AUTHORING].
> Source: requirements O-01..O-08 from `docs/archive/design/01-overview.md`; metric catalogue from `docs/archive/design/02-architecture.md` §9.
> See also: [../../system/decisions/006-observability.md](../../system/decisions/006-observability.md)

---

## Observability Requirements

| ID | Requirement |
|----|-------------|
| O-01 | Six metric categories are captured: (1) matching-layer latency, (2) throughput, (3) queue health, (4) JVM/GC, (5) business/book state, (6) error rates |
| O-02 | Matching-layer latency is measured as a sliding window (min/max/mean) over a configurable window of recent samples; only every Nth command is sampled (configurable `latencySampleRate`); two `System.nanoTime()` calls are made only on sampled commands |
| O-03 | All metric counters and gauges on the matching and session threads use off-heap counter slots; no heap allocation, no synchronisation, and no metrics registry calls on the hot path |
| O-04 | A dedicated background `MetricsReporter` thread wakes at a configurable interval, reads all off-heap counter slots, computes derived values (rates, window statistics), and updates a metrics registry |
| O-05 | The metrics registry supports two simultaneously active export backends: Prometheus pull (served by the management server at `/actuator/prometheus`) and StatsD push (sends UDP datagrams at the reporting interval); each backend independently enabled via config |
| O-06 | All instrument-level metrics are tagged with `instrumentId`; thread-level metrics with `threadId`; session-level metrics with `sessionId` |
| O-07 | Business/book-state gauges (open order count, stop order count, bid/ask price-level counts, cumulative trade volume and notional) are maintained as off-heap counters by each instrument processor and read by the reporter thread |
| O-08 | When metrics are disabled in config the reporter thread is not started, no off-heap counter slots are allocated, and no metrics dependency is exercised at runtime; overhead is exactly zero |
| N-09 | **Observability** — structured log output (one line per significant event) via an async appender; logging must not allocate on the matching thread |

---

## Metric Catalogue

### Latency (matching thread)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.command.latency.min.ns` | Gauge | `threadId` | Minimum latency in current window (ns) |
| `matching.command.latency.max.ns` | Gauge | `threadId` | Maximum latency in current window (ns) |
| `matching.command.latency.mean.ns` | Gauge | `threadId` | Mean latency in current window (ns) |
| `matching.command.latency.sample_count` | Counter | `threadId` | Total samples recorded since startup |

### Throughput (matching thread + session threads)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.commands.received.total` | Counter | `threadId` | Commands dequeued from MPSC since startup |
| `matching.orders.new.total` | Counter | `threadId` | NewOrder commands processed |
| `matching.orders.cancelled.total` | Counter | `threadId` | Cancel / CancelAll commands processed |
| `matching.fills.total` | Counter | `threadId` | Fill events produced (each side of a match counts once) |
| `session.messages.received.total` | Counter | `sessionId` | FIX messages received on this session |
| `session.messages.sent.total` | Counter | `sessionId` | FIX messages sent on this session |

### Queue Health (matching thread)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `queue.mpsc.depth` | Gauge | `threadId` | MPSC inbound queue depth at last drain cycle start |
| `queue.mpsc.highwater` | Gauge | `threadId` | Maximum depth seen since startup |
| `queue.spsc.depth` | Gauge | `sessionId` | SPSC outbound queue depth sampled by the matching thread |

### JVM / GC (Micrometer binders, no off-heap involvement)

Bound automatically by JVM binders. Key metrics:

| Metric name | Description |
|-------------|-------------|
| `jvm.gc.pause` | GC pause duration and count per GC cause |
| `jvm.memory.used` / `jvm.memory.max` | Heap and non-heap by memory pool |
| `jvm.threads.live` | Live thread count |
| `system.cpu.usage` / `process.cpu.usage` | CPU utilisation |

### Business / Book State (matching thread → MetricsReporter)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `book.open_orders` | Gauge | `instrumentId` | Resting limit orders in the book |
| `book.stop_orders` | Gauge | `instrumentId` | Resting stop / stop-limit orders |
| `book.bid_levels` | Gauge | `instrumentId` | Number of distinct bid price levels |
| `book.ask_levels` | Gauge | `instrumentId` | Number of distinct ask price levels |
| `book.trade_volume.total` | Counter | `instrumentId` | Cumulative fill quantity since startup |
| `book.trade_notional.total` | Counter | `instrumentId` | Cumulative fill notional (qty × price / 10,000) since startup |

### Error Rates (session threads → MetricsReporter)

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `session.orders.rejected.total` | Counter | `sessionId` | Orders rejected by the session layer |
| `session.messages.malformed.total` | Counter | `sessionId` | Inbound FIX messages that failed parsing |
| `session.disconnects.total` | Counter | `sessionId` | Unexpected disconnects (not a clean Logout) |
| `matching.errors.total` | Counter | `threadId` | Unexpected errors during command processing |
