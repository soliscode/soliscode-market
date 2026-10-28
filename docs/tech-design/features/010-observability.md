# Feature Implementation Design: 010 — Observability and Metrics

> Source: docs/system-design/features/010-observability/
> Status: Design complete

---

## Summary

Feature 010 delivers two independent observability subsystems:

1. **Off-heap metrics** — Agrona `CountersManager` counter slots written by matching and session threads with zero heap allocation; a dedicated `MetricsReporter` background thread reads all slots at a configurable interval, computes derived statistics (rates, sliding-window latency), and updates a Micrometer `CompositeMeterRegistry`. Two export backends (`market-metrics-prometheus`, `market-metrics-statsd`) are conditionally loaded via Spring Boot auto-configuration.

2. **Structured async logging** — JSON Lines format via Log4j2 `AsyncLoggerContextSelector` (LMAX Disruptor ring buffer); one log event per significant business event; written only from off-hot-path threads (session threads, GTD monitor, RFQ engine, trading scheduler, audit consumer, snapshot scheduler, `MetricsReporter`). The matching thread is architecturally prohibited from calling any Log4j2 method.

When `market.metrics.enabled=false`, the `MetricsConfiguration` bean is not created, no off-heap slots are allocated, no reporter thread is started, and the Micrometer dependency is not exercised at runtime.

---

## Affected Modules

| Module | Change Type | Description |
|--------|-------------|-------------|
| `market-app` | Add classes | `MetricsConfiguration`, `MetricsReporter` (already listed in java-conventions.md); add `Log4j2` configuration files; add `MarketProperties.Metrics` nested record |
| `market-app` | Modify class | `MarketConfigValidator` — add latency-sample-rate topology check (WARN if `latency-sample-rate=1` and topology is not `single-process`) |
| `market-app` | Modify class | `TradingScheduler` — emit `AUCTION_OPEN`, `AUCTION_UNCROSS`, `AUCTION_NO_CROSS` structured log events at phase transitions |
| `market-app` | Modify class | `MatchingCoordinator` — emit `MATCHING_RECOVERED` structured log event after snapshot load and command log replay complete |
| `market-matching` | Modify class | `InstrumentProcessor` — allocate and write off-heap counter slots for book-state gauges (open orders, stop orders, bid/ask levels, trade volume, notional, fill count, command count, latency window); also write new slots: `stop.triggered.total`, `stop.cascade.depth.max`, `queue.rfq.overflow.total`, `standby.lag.sequences`, `snapshot.serialize.ns`, `snapshot.io.ns`, `snapshot.skips.total` |
| `market-matching` | Modify class | `OrderManager` — increment pool-exhausted counter slot on exhaustion event |
| `market-session` | Modify class | `SessionHandler` — allocate and write session-scoped off-heap counter slots (`session.messages.received.total`, `session.messages.sent.total`, `session.orders.rejected.total`, `session.messages.malformed.total`, `session.disconnects.total`); emit `STOP_TRIGGERED`, `SEQUENCER_DISCONNECTED`, `SEQUENCER_RECONNECTED`, `SESSION_ACCEPTOR_OPEN` structured log events |
| `market-session` | Modify class | `PreTradeValidator` — increment `session.orders.rejected.total` counter on every rejection |
| `market-session` | Modify class | `MarketAcceptor` — increment `session.disconnects.total` counter on unclean disconnect |
| `market-session` | Modify class | `ExecutionReportBuilder` — emit structured log events (`ORDER_FILL`, `ORDER_PARTIAL_FILL`, `ORDER_REPLACED`, `ORDER_CANCEL`) after building execution reports |
| `market-session` | Modify class | `FIXTranslator` — emit `ORDER_NEW`, `ORDER_REJECTED`, `ORDER_CANCEL_REJECTED` structured log events |
| `market-metrics-prometheus` | New module | `PrometheusMetricsAutoConfiguration` — creates `PrometheusMeterRegistry` bean; serves metrics at `/actuator/prometheus` |
| `market-metrics-statsd` | New module | `StatsdMetricsAutoConfiguration` — creates `StatsdMeterRegistry` bean; pushes UDP datagrams at reporting interval |

**No new module dependencies are introduced.** `market-matching` and `market-session` receive their `CountersManager` (the slot IDs, not the `CountersManager` itself) via constructor injection from `market-app`. They remain annotation-free and depend only on `market-api`.

---

## SBE Wire Format Changes

None. Feature 010 is entirely within the JVM process. Off-heap counter slots use Agrona `CountersManager` backed by `UnsafeBuffer`; no new SBE messages are required. Latency samples use a plain `long[]` ring buffer held by `InstrumentProcessor`.

---

## New Classes

### `market-app`

#### `MetricsConfiguration`

```java
@Configuration
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true", matchIfMissing = true)
public class MetricsConfiguration {

    // Sizes the off-heap buffers based on the total number of counter slots required
    // across all instruments, sessions, and threads.  Constants declared here.
    public static final int METADATA_LENGTH = /* 4096 * metadata_entry_size */ ;
    public static final int VALUES_LENGTH   = /* 4096 * 8 bytes */ ;

    @Bean
    public CountersManager countersManager() {
        UnsafeBuffer metadata = new UnsafeBuffer(new byte[METADATA_LENGTH]);
        UnsafeBuffer values   = new UnsafeBuffer(new byte[VALUES_LENGTH]);
        return new CountersManager(metadata, values);
    }
}
```

Responsibilities:
- Allocates the single shared `CountersManager` at startup.
- Does **not** create any Micrometer registry beans — those are the responsibility of `market-metrics-*` modules.
- Not created when `market.metrics.enabled=false`.

#### `MetricsReporter`

```java
@Component
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true", matchIfMissing = true)
public class MetricsReporter {

    @Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")
    public void report() { /* read counters, compute rates, update registry */ }
}
```

Responsibilities:
- Runs on thread `T9` (`metrics-reporter`).
- Reads all off-heap counter slots via `countersManager.getCounterValue(slot)` (volatile-safe read).
- Computes derived values: per-interval rates (commands/second, fills/second), and sliding-window latency statistics (min/max/mean) from the per-thread `long[]` ring buffer.
- Updates Micrometer `Gauge` and `Counter` objects by calling `registry.gauge(...)` / `registry.counter(...).increment(...)` — heap allocation on this thread is acceptable.
- Logs `POOL_EXHAUSTED` structured log events when `pool.orderstate.exhausted` slot is non-zero since the last read.
- Logs `QUEUE_OVERFLOW` structured log events when `queue.outbound.overflow` or `queue.inbound.overflow` slot is non-zero since the last read.
- Not started when metrics disabled.

#### `MatchingCounterSlots`

A plain Java record (or POJO) carrying the pre-allocated counter slot IDs for one matching thread. Constructed by `market-app` and injected into each `InstrumentProcessor` at startup.

```java
public record MatchingCounterSlots(
    int commandsReceivedSlot,
    int ordersNewSlot,
    int ordersCancelledSlot,
    int fillsTotalSlot,
    int stopTriggeredTotalSlot,         // matching.stop.triggered.total
    int stopCascadeDepthMaxSlot,        // matching.stop.cascade.depth.max
    int latencySampleCountSlot,
    int queueMpscDepthSlot,
    int queueMpscHighwaterSlot,         // matching.queue.mpsc.highwater.total
    int queueRfqOverflowTotalSlot,      // queue.rfq.overflow.total
    int standbyLagSequencesSlot,        // matching.standby.lag.sequences (Topology B/C only; zero in A)
    int snapshotSerializeNsSlot,        // matching.snapshot.serialize.ns
    int snapshotIoNsSlot,               // matching.snapshot.io.ns
    int snapshotSkipsTotalSlot,         // matching.snapshot.skips.total
    int poolExhaustedSlot,
    int matchingErrorsSlot
) {}
```

#### `InstrumentCounterSlots`

Carries per-instrument counter slot IDs for book-state gauges.

```java
public record InstrumentCounterSlots(
    int instrumentId,
    int openOrdersSlot,
    int stopOrdersSlot,
    int bidLevelsSlot,
    int askLevelsSlot,
    int tradeVolumeTotalSlot,
    int tradeNotionalTotalSlot
) {}
```

#### `SessionCounterSlots`

Carries per-session counter slot IDs.

```java
public record SessionCounterSlots(
    int sessionId,
    int messagesReceivedSlot,
    int messagesSentSlot,
    int ordersRejectedSlot,
    int messagesMalformedSlot,
    int disconnectsTotalSlot,
    int queueSpscDepthSlot
) {}
```

> **Rule O-06 — `sessionId` tag identity:** The `sessionId` tag applied to all session-level Micrometer meters **must** be the FIX `SenderCompID` of the participant (a stable string that persists across reconnects), never a per-TCP-connection handle such as a Netty channel ID. Using an ephemeral ID would create a new time-series label on every reconnect, causing unbounded series growth in a Prometheus TSDB over the system's lifetime. `MetricsConfiguration` must look up the `SenderCompID` from `ParticipantRegistry` when allocating `SessionCounterSlots` and pass it as the tag value.

#### `LatencyRingBuffer`

A pre-allocated `long[]` ring buffer owned by `InstrumentProcessor` (one per matching thread). Holds the last `latencyWindowSize` latency samples in nanoseconds.

```java
public final class LatencyRingBuffer {
    private final long[] samples;  // pre-allocated at startup
    private int head;              // index of next write position (wraps)
    private int count;             // number of valid samples (≤ capacity)

    public LatencyRingBuffer(int windowSize) { ... }

    // Called on sampled commands only (on matching thread -- no allocation)
    public void record(long latencyNs) { ... }

    // Called by MetricsReporter thread to compute statistics
    public long min() { ... }
    public long max() { ... }
    public long mean() { ... }
    public long sampleCount() { ... }
}
```

The ring buffer is written exclusively by one matching thread and read by `MetricsReporter`. Because the reader and writer access different fields (writer advances `head`; reader scans `samples[]`), and reads happen on a background thread at low frequency, a `volatile` write/read or `VarHandle` fence on `head` is sufficient to ensure the reader sees a consistent view. No synchronization is needed on the hot path for the `samples[]` writes themselves — a slightly stale window is acceptable for latency statistics.

### `market-metrics-prometheus`

#### `PrometheusMetricsAutoConfiguration`

```java
@Configuration
@ConditionalOnClass(PrometheusMeterRegistry.class)
@ConditionalOnProperty(name = "market.metrics.prometheus.enabled", havingValue = "true", matchIfMissing = true)
public class PrometheusMetricsAutoConfiguration {

    @Bean
    public PrometheusMeterRegistry prometheusMeterRegistry(PrometheusConfig config) {
        return new PrometheusMeterRegistry(config);
    }
}
```

Spring Boot Actuator auto-configures the `/actuator/prometheus` scrape endpoint when a `PrometheusMeterRegistry` bean is present. No additional endpoint registration is required.

### `market-metrics-statsd`

#### `StatsdMetricsAutoConfiguration`

```java
@Configuration
@ConditionalOnClass(StatsdMeterRegistry.class)
@ConditionalOnProperty(name = "market.metrics.statsd.enabled", havingValue = "true")
public class StatsdMetricsAutoConfiguration {

    @Bean
    public StatsdMeterRegistry statsdMeterRegistry(StatsdConfig config) {
        return new StatsdMeterRegistry(config, Clock.SYSTEM);
    }
}
```

Micrometer's `StatsdMeterRegistry` pushes UDP datagrams to the configured `host:port` at its configured step interval, which is mapped from `market.metrics.reporting-interval-seconds`.

---

## Modified Classes

### `InstrumentProcessor` (`market-matching`)

**Constructor additions:**
- `CountersManager countersManager` (for direct counter writes)
- `MatchingCounterSlots matchingCounterSlots`
- `InstrumentCounterSlots[] instrumentCounterSlots` (one entry per assigned instrument)
- `LatencyRingBuffer latencyRingBuffer` (pre-allocated, one per matching thread)
- `int latencySampleRate` (from config)
- `long sampleCounter` (primitive, tracks Nth-command sampling)

**Counter writes added to `process(MatchingCommand cmd)`:**

```java
// Every command
countersManager.incrementCounter(matchingCounterSlots.commandsReceivedSlot());

// On NewOrder
countersManager.incrementCounter(matchingCounterSlots.ordersNewSlot());

// On Cancel or CancelAll
countersManager.incrementCounter(matchingCounterSlots.ordersCancelledSlot());

// On each fill event produced
countersManager.incrementCounter(matchingCounterSlots.fillsTotalSlot());

// Latency sampling (every Nth command)
if (++sampleCounter % latencySampleRate == 0) {
    long start = System.nanoTime();
    // ... process command ...
    long latencyNs = System.nanoTime() - start;
    latencyRingBuffer.record(latencyNs);
    countersManager.incrementCounter(matchingCounterSlots.latencySampleCountSlot());
} else {
    // process command (no nanoTime calls)
}
```

**Book-state gauge updates after each command:** After each `process()` call, `InstrumentProcessor` writes book-state gauges for the affected instrument:

```java
InstrumentCounterSlots slots = instrumentCounterSlotsById[instrumentId];
countersManager.setCounterValue(slots.openOrdersSlot(),   orderManager.activeOrderCount(instrumentId));
countersManager.setCounterValue(slots.stopOrdersSlot(),   stopList.count(instrumentId));
countersManager.setCounterValue(slots.bidLevelsSlot(),    orderBook.bidLevelCount());
countersManager.setCounterValue(slots.askLevelsSlot(),    orderBook.askLevelCount());
```

Trade volume and notional are accumulated counters:

```java
// After each fill event
countersManager.incrementCounterBy(slots.tradeVolumeTotalSlot(), fillQty);
// notional in currency × 10,000 (Feature 018 Rule NV-1): fillQty * fillPrice / 100_000 at the price scale of 10⁹
countersManager.incrementCounterBy(slots.tradeNotionalTotalSlot(), notional);
```

**Pool-exhausted counter:** In `OrderManager.claim()` when the pool returns null:

```java
countersManager.incrementCounter(matchingCounterSlots.poolExhaustedSlot());
```

**MPSC queue depth:** The MPSC inbound queue depth at each drain-cycle start is written as a gauge before the drain loop begins:

```java
countersManager.setCounterValue(matchingCounterSlots.queueMpscDepthSlot(), inboundQueue.size());
long current = inboundQueue.size();
long hw = countersManager.getCounterValue(matchingCounterSlots.queueMpscHighwaterSlot());
if (current > hw) {
    countersManager.setCounterValue(matchingCounterSlots.queueMpscHighwaterSlot(), current);
}
```

**No Log4j2 calls are added to `InstrumentProcessor` or any class on the matching hot path.** Pool exhaustion and queue overflow anomalies are communicated to operators exclusively through the `MetricsReporter`, which reads the counter slots and emits the structured log entries.

### `SessionHandler` (`market-session`)

**Constructor additions:**
- `CountersManager countersManager`
- `SessionCounterSlots sessionCounterSlots`

**Counter writes:**

```java
// On each inbound FIX message
countersManager.incrementCounter(sessionCounterSlots.messagesReceivedSlot());

// On each outbound FIX message sent
countersManager.incrementCounter(sessionCounterSlots.messagesSentSlot());

// SPSC depth gauge (sampled when draining the outbound queue)
countersManager.setCounterValue(sessionCounterSlots.queueSpscDepthSlot(), outboundQueue.size());
```

**Structured log events:** `SessionHandler.drainEvents()` calls the following after delegating to `ExecutionReportBuilder`:

- `ORDER_FILL` / `ORDER_PARTIAL_FILL` — on `ExecType.FILL` and `ExecType.PARTIAL_FILL` events
- `ORDER_CANCEL` — on `ExecType.CANCELLED` events
- `ORDER_REPLACED` — on `ExecType.REPLACE` events
- `SESSION_LOGON` — on successful Logon
- `SESSION_LOGOUT` / `SESSION_DISCONNECT` — on `onLogout()` (clean vs. unexpected)
- `COD_CANCEL_ALL` — when cancel-on-disconnect is triggered
- `STOP_TRIGGERED` — when a stop order's trigger condition is met and the order is re-entered as a limit order; fields: `instId`, `orderId`, `clOrdId`, `stopPx`, `side`
- `SEQUENCER_DISCONNECTED` / `SEQUENCER_RECONNECTED` — when the session layer loses or re-establishes its connection to the sequencer; field: `shardId`
- `SESSION_ACCEPTOR_OPEN` — after recovery completes and the FIX acceptor gate is opened to admit client Logon requests

### `FIXTranslator` (`market-session`)

**Structured log events added:**
- `ORDER_NEW` — after a command is successfully forwarded to the sequencer transport
- `ORDER_REJECTED` — after `PreTradeValidator` returns a rejection (with `rejCode` and `reason` fields)
- `ORDER_CANCEL_REJECTED` — after an `OrderCancelReject` is constructed

### `PreTradeValidator` (`market-session`)

**Counter writes:**

```java
// On every rejection
countersManager.incrementCounter(sessionCounterSlots.ordersRejectedSlot());
```

`PreTradeValidator` does not emit structured log events directly — those are emitted by `FIXTranslator` which calls `PreTradeValidator` and then handles the result.

### `MarketAcceptor` (`market-session`)

**Counter writes:**

```java
// In onLogout() when session.disconnected = UNEXPECTED
countersManager.incrementCounter(sessionCounterSlots.disconnectsTotalSlot());
```

**Structured log events:**
- `SESSION_LOGON` on successful Logon
- `SESSION_LOGOUT` on clean Logout
- `SESSION_DISCONNECT` on TCP disconnect (`onLogout` with reason indicating unclean close)

### `TradingScheduler` (`market-app`)

**Structured log events added:**
- `AUCTION_OPEN` — when the auction collection phase starts for an instrument; fields: `instId`, `auctionType` (`OPENING`, `INTRADAY`, `CLOSING`)
- `AUCTION_UNCROSS` — when the auction uncrossing completes with fills; fields: `instId`, `lastPx`, `fillCount`
- `AUCTION_NO_CROSS` — when the auction uncrossing completes with no executable volume; field: `instId`

### `MatchingCoordinator` (`market-app`)

**Structured log events added:**
- `MATCHING_RECOVERED` — after snapshot load and command log replay complete, before `RecoveryHealthIndicator` transitions to RECOVERED; fields: `snapshotSeqNo`, `replayCount`

### `MarketConfigValidator` (`market-app`)

**New validation rule:**

```java
// Warn if latency-sample-rate=1 in non-single-process topology
if (metrics.latencySampleRate() == 1
        && topology != Topology.SINGLE_PROCESS) {
    warnings.add("market.metrics.latency-sample-rate=1 adds per-order System.nanoTime() "
               + "overhead; prohibited in Topology B/C production deployments. "
               + "Use a value >= 100 for production.");
}
```

This is a WARN (logged), not a startup failure.

### `MarketProperties` (`market-app`)

**New nested record:**

```java
public record Metrics(
    boolean enabled,
    int reportingIntervalSeconds,   // market.metrics.reporting-interval-seconds (alias: reporting-interval-ms, deprecated, removed in v2.0)
    int latencySampleRate,
    int latencyWindowSize,
    Prometheus prometheus,
    Statsd statsd
) {
    public record Prometheus(boolean enabled) {}
    public record Statsd(boolean enabled, String host, int port) {}
}
```

---

## Data Flow

### Metrics Data Flow

```
Matching Thread (T5)
  InstrumentProcessor.process()
    countersManager.incrementCounter(slot)          [off-heap write, no alloc]
    countersManager.setCounterValue(slot, value)    [off-heap write, no alloc]
    latencyRingBuffer.record(latencyNs)             [array write, no alloc]
        |
        | (Agrona volatile protocol -- no lock)
        v
MetricsReporter Thread (T9)  [wakes every reporting-interval-seconds]
    countersManager.getCounterValue(slot)           [off-heap volatile read]
    latencyRingBuffer.min() / max() / mean()        [array scan, no alloc]
    registry.gauge(...).set(value)                  [Micrometer update, may alloc]
    registry.counter(...).increment(delta)
        |
        v
Prometheus pull endpoint  (/actuator/prometheus)
    Scraper reads PrometheusMeterRegistry snapshot

StatsD push
    StatsdMeterRegistry sends UDP datagrams at step interval
```

### Structured Logging Data Flow

```
Session Thread (T1)
  FIXTranslator / ExecutionReportBuilder / SessionHandler
    logger.info("{...}", structuredFields)         [JSON event to Disruptor ring buffer]
        |
        | (LMAX Disruptor -- BLOCK wait strategy on session threads)
        v
Log4j2 Async Appender Thread (T10)
    Drain ring buffer
    JsonTemplateLayout formats JSON object
    RollingFileAppender writes to structured.log
```

Matching thread (T5) never calls any logger. Anomalies on T5 (pool exhaustion, queue overflow) are communicated exclusively via off-heap counter slots to `MetricsReporter` (T9), which then emits `POOL_EXHAUSTED` / `QUEUE_OVERFLOW` structured log events.

---

## Configuration

All new configuration properties live under `market.metrics.*`:

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `market.metrics.enabled` | boolean | `true` | Master on/off switch. When false: no counters allocated, no reporter thread, no metrics dependency exercised |
| `market.metrics.reporting-interval-seconds` | int | `10` | `MetricsReporter` wake interval in seconds. Deprecated alias `reporting-interval-ms` (milliseconds) is accepted for backward compatibility but will be removed in v2.0. |
| `market.metrics.latency-sample-rate` | int | `1000` | Sample every Nth command for latency measurement. Value of 1 triggers WARN when topology is not `single-process` |
| `market.metrics.latency-window-size` | int | `1000` | Sliding window size (number of samples) for min/max/mean computation |
| `market.metrics.prometheus.enabled` | boolean | `true` | Enable Prometheus pull endpoint at `/actuator/prometheus` |
| `market.metrics.statsd.enabled` | boolean | `false` | Enable StatsD push backend |
| `market.metrics.statsd.host` | string | `localhost` | StatsD server hostname |
| `market.metrics.statsd.port` | int | `8125` | StatsD server UDP port |

**Log4j2 configuration** lives in `market-app/src/main/resources/log4j2.xml`. Key settings:

- `Log4jContextSelector=org.apache.logging.log4j.core.async.AsyncLoggerContextSelector` — set as JVM argument in startup scripts
- Ring buffer size: `262144` entries (configurable via `log4j2.asyncQueueFullPolicy`)
- Session threads: `BLOCK` wait strategy on ring buffer full
- Non-critical threads (audit, snapshot): `DISCARD` wait strategy
- Two output files: `structured.log` (INFO+, `JsonTemplateLayout`) and `diagnostic.log` (DEBUG/TRACE, pattern layout)
- Daily rotation + size rotation at 100 MB

**Example `application.yml` snippet:**

```yaml
market:
  metrics:
    enabled: true
    reporting-interval-seconds: 10
    latency-sample-rate: 1000
    latency-window-size: 1000
    prometheus:
      enabled: true
    statsd:
      enabled: false
      host: localhost
      port: 8125
```

> **Migration note (v2.0):** The `reporting-interval-ms` property is a deprecated alias accepted for backward compatibility. Migrate to `reporting-interval-seconds` before upgrading to v2.0.

---

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `market.metrics.enabled=false` | `MetricsConfiguration` bean not created; no off-heap slots; no reporter thread; no Micrometer calls at runtime | True zero overhead, not just suppressed reporting |
| Pool exhaustion on matching thread | `OrderManager` increments `poolExhaustedSlot`; no logging, no exception on the hot path (under `REJECT` policy) | Matching thread never blocks or allocates; `MetricsReporter` reads the slot and emits `POOL_EXHAUSTED` log event |
| Outbound queue full (matching thread) | `InstrumentProcessor` increments `queueOutboundOverflowSlot`; event dropped; no logging | Same; `MetricsReporter` reads and logs `QUEUE_OVERFLOW` |
| Log4j2 ring buffer full (session thread) | Calling session thread blocks briefly (`BLOCK` strategy) | Session threads can tolerate brief blocking; ensures no structured log loss for compliance-relevant order events |
| Log4j2 ring buffer full (non-critical thread) | Event discarded (`DISCARD` strategy) | Non-critical threads must not block; operational diagnostic loss is acceptable |
| `MetricsReporter` read error or exception | Log WARN; continue at next interval | Reporter failure must not affect hot path; failure is self-healing on next wake |
| StatsD UDP send failure | Micrometer logs internally; retried at next step interval | UDP is fire-and-forget; transient failures are expected and non-fatal |
| `CountersManager` buffer too small | `countersManager.allocate()` throws at startup | Caught during application startup; SIZE constants in `MetricsConfiguration` are computed from the maximum number of instruments and sessions to prevent this |

---

## Alert Rules

The following counters must be monitored by the operations team. Thresholds and escalation paths are defined here to give implementers the full operational picture alongside the counter definitions.

| Metric | Threshold | Action | Rationale |
|--------|-----------|--------|-----------|
| `queue.outbound.overflow` | > 0 | Immediate page | Any non-zero value indicates either a queue sizing bug or a persistently slow FIX client stressing the matching thread. The affected session is terminated on each occurrence. Increase `market.session.outbound-queue-size` or investigate the participant's network path. |
| `queue.inbound.overflow.total` | > 0 for ≥ 3 consecutive reporting intervals | Alert | The 3-interval gate (default: 30 s at 10 s reporting interval) avoids false positives during market-open bursts while catching genuine sustained saturation. Indicates the matching layer is undersized for the order flow rate. |
| `pool.exhausted` | > 0 | Alert | `OrderState` pool exhaustion means orders are being dropped. Increase pool size or tune the rejection path. |
| `matching.snapshot.skips.total` | > `market.persistence.snapshot-max-consecutive-skips` | Alert | Consecutive snapshot skips mean the background I/O thread cannot keep up with the snapshot interval, risking unbounded recovery time on restart. |
| `matching.standby.lag.sequences` | > `market.matching.ha.standby-lag-warn-threshold` | Warn page | Standby is falling behind in Topology B/C. Not applicable in Topology A (`single-process`). |
| `matching.standby.lag.sequences` | > `market.matching.ha.standby-lag-critical-threshold` | Immediate page | If lag exceeds one lease-TTL's worth of replay throughput, an unplanned failover may leave the new primary behind the old primary's last state. |

> **Implementation note:** `MetricsReporter` does not evaluate these thresholds itself — they are operational guidelines for Prometheus alert rules or equivalent. `MetricsReporter` is responsible only for keeping the counter values current in the `MeterRegistry`.

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation |
|-------|-----------|----------------|
| AC-OB-01 | Latency metrics (min/max/mean) over configurable sliding window; only sampled commands incur `nanoTime` calls | `LatencyRingBuffer` (windowSize = `latency-window-size`); `sampleCounter % latencySampleRate` guard in `InstrumentProcessor.process()` |
| AC-OB-02 | Off-heap counters updated on matching thread with no heap allocation | `CountersManager.incrementCounter()` / `setCounterValue()` — direct off-heap writes via Agrona `UnsafeBuffer`; `MatchingCounterSlots` / `InstrumentCounterSlots` are plain primitives (int slot IDs) |
| AC-OB-03 | `MetricsReporter` reads slots and updates registry at configurable interval | `@Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")` in `MetricsReporter` |
| AC-OB-04 | Prometheus endpoint exposes all configured metrics | `PrometheusMetricsAutoConfiguration` creates `PrometheusMeterRegistry`; Spring Boot Actuator exposes `/actuator/prometheus` |
| AC-OB-05 | StatsD push sends UDP datagrams at reporting interval when enabled | `StatsdMetricsAutoConfiguration` creates `StatsdMeterRegistry` with `step` = `reporting-interval-seconds` |
| AC-OB-06 | Instrument-level metrics tagged `instrumentId`; thread-level tagged `threadId`; session-level tagged `sessionId` (FIX `SenderCompID`, not a per-connection handle — see Rule O-06) | `MetricsReporter` applies `Tags.of("instrumentId", ...)` / `Tags.of("threadId", ...)` / `Tags.of("sessionId", senderCompId)` when registering Micrometer meters; `MetricsConfiguration` resolves `SenderCompID` from `ParticipantRegistry` at slot allocation time |
| AC-OB-07 | Book-state gauges (open orders, stop orders, bid/ask levels, volume, notional) readable from `MetricsReporter` | `InstrumentProcessor` writes `InstrumentCounterSlots` after each command; `MetricsReporter` reads them |
| AC-OB-08 | Metrics disabled: no reporter thread, no off-heap slots, zero overhead | `@ConditionalOnProperty(name="market.metrics.enabled", havingValue="true")` on both `MetricsConfiguration` and `MetricsReporter` |
| AC-OB-09 | Structured log output in JSON Lines format via async appender; no logging on matching thread | Log4j2 `AsyncLoggerContextSelector` + `JsonTemplateLayout`; no logger calls added to `InstrumentProcessor` or any class in the matching hot path |

---

## Concurrency Notes

### Counter Slot Ownership

Each Agrona counter slot has exactly one writer thread:

| Counter Group | Writer Thread | Reader Thread |
|--------------|--------------|--------------|
| Matching throughput + latency + queue depth counters | `matching-{N}` (T5), one set per thread | `MetricsReporter` (T9) |
| Per-instrument book-state gauges | `matching-{N}` (T5) owning that instrument | `MetricsReporter` (T9) |
| Session message + error counters | `session-oe-{N}` (T1), one set per session | `MetricsReporter` (T9) |

Agrona's `CountersManager` uses a volatile-safe single-writer protocol: the writer performs a plain 64-bit write via `Unsafe.putLong`; the reader performs a volatile read via `Unsafe.getLongVolatile`. This gives the reader a sequentially consistent view of each slot without CAS or locks.

### `LatencyRingBuffer` Thread Safety

`LatencyRingBuffer` is written exclusively by one matching thread and read infrequently by `MetricsReporter`. The design relies on:
- `head` field declared `volatile` — guarantees that the reader sees the latest write index
- `samples[]` writes happen-before the `head` volatile write (happens-before ordering)
- The reader sees a consistent window (possibly 1-2 slots stale), which is acceptable for latency statistics

No synchronization object (`synchronized` block, `Lock`, or `AtomicReference`) is used. This preserves the allocation-free invariant on the matching thread.

### Latency Sampling Guard

The sampling check `++sampleCounter % latencySampleRate` uses a plain `long` field on `InstrumentProcessor` (single-threaded, no visibility concern). The `System.nanoTime()` call bracket is added only when the guard is true. In the non-sampled case (the common path), the code path through `process()` is identical to the pre-feature code.

### Log4j2 Ring Buffer Overflow Policy

The `BLOCK` wait strategy on session threads (T1) is intentional: session threads can tolerate brief blocking without violating any latency NFR. The matching thread (T5) never calls Log4j2. Non-critical threads (`snapshot-scheduler`, `audit-consumer`) use `DISCARD` to prevent them from blocking on a busy logging system.

### `MetricsReporter` Does Not Hold a Lock

`MetricsReporter` reads Agrona counter slots without acquiring any lock. It then calls Micrometer `MeterRegistry.gauge().set(...)` and `counter().increment(...)`. Micrometer's meter objects are thread-safe internally. The reporter does not synchronize with matching threads.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| 001 — CLOB Matching Engine | `InstrumentProcessor` is the instrumentation point for book-state gauges (open orders, stop orders, bid/ask levels) and matching throughput counters. Gauges are updated after each `OrderManager`/`ClobMatchingEngine` call. |
| 004 — Pre-Trade Checks | `PreTradeValidator` increments `session.orders.rejected.total` counter; `FIXTranslator` emits `ORDER_REJECTED` structured log event with `rejCode` from the rejection catalogue. |
| 005 — FIX Session | `SessionHandler` and `MarketAcceptor` are the instrumentation points for session-level message counts, disconnect events, and session lifecycle structured log events. |
| 009 — Persistence | `SnapshotScheduler` (in `market-app`) emits `SNAPSHOT_WRITTEN` structured log event after each periodic snapshot completes (off matching thread). |

Feature 010 has no runtime dependency on features 011–029. Counter slot allocation and Log4j2 configuration are independent of all later features.
