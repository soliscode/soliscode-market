# Electronic Market — Observability

> Metrics, logging, tracing, and health checks. For language-agnostic quality requirements, see [../../design/system/quality-requirements.md](../../design/system/quality-requirements.md). For class locations, see [../reference/java-conventions.md](../reference/java-conventions.md).

---

## 1. Metrics

### Metric Categories

| Category | Examples | Collection Method | Module |
|----------|---------|------------------|--------|
| Latency | Order-to-fill round trip (p50/p99/p999), matching engine processing time | Agrona off-heap counters (min/max/mean per sliding window) | `market-matching`, `market-app` |
| Throughput | Orders/sec, fills/sec, commands/sec per matching thread | Agrona off-heap counters (monotonic increment) | `market-matching` |
| Queue health | Inbound MPSC queue depth, per-session SPSC queue depth, overflow counts | Agrona off-heap counters | `market-transport`, `market-matching` |
| Error rates | Rejections/sec by reason code, validation failures/sec | Agrona off-heap counters | `market-session`, `market-matching` |
| Book state | Resting order count per instrument, price level count per side | Agrona off-heap counters | `market-matching` |
| Recovery | Recovery duration, replay command count, snapshot load time | Micrometer timers (cold path only) | `market-matching`, `market-session` |
| RFQ | Active RFQ count, quote window durations, execution rates | Agrona off-heap counters | `market-rfq` |

### Hot-Path Metrics (Agrona CountersManager)

Metrics on the matching thread's critical path use Agrona `CountersManager` for zero-allocation writes. Counter slots are pre-allocated at startup; no runtime allocation occurs.

| Metric | Counter Slot | Writer Thread | Allocation-Free? |
|--------|-------------|---------------|-----------------|
| `matching.fills.total` | Pre-allocated at startup | Matching thread | Yes |
| `matching.latency.min.ns` | Pre-allocated at startup | Matching thread | Yes |
| `matching.latency.max.ns` | Pre-allocated at startup | Matching thread | Yes |
| `matching.orders.new` | Pre-allocated at startup | Matching thread | Yes |
| `matching.orders.cancelled` | Pre-allocated at startup | Matching thread | Yes |
| `matching.orders.rejected` | Pre-allocated at startup | Matching thread | Yes |
| `queue.inbound.overflow` | Pre-allocated at startup | Session thread | Yes |
| `queue.outbound.overflow` | Pre-allocated at startup | Matching thread | Yes |
| `queue.audit.overflow` | Pre-allocated at startup | Matching thread | Yes |
| `queue.rfq.overflow` | Pre-allocated at startup | RFQ session thread | Yes |

```java
// Allocate at startup (market-app wiring)
CountersManager countersManager = new CountersManager(
    new UnsafeBuffer(new byte[METADATA_LENGTH]),  // metadata buffer
    new UnsafeBuffer(new byte[VALUES_LENGTH])      // values buffer
);

// Claim a counter slot per metric (startup only -- no runtime allocation)
int fillCounterSlot = countersManager.allocate("matching.fills.total");
int latencyMinSlot  = countersManager.allocate("matching.latency.min.ns");

// Hot-path write (matching thread -- no allocation, no synchronisation)
countersManager.setCounterValue(fillCounterSlot, currentFillCount);

// Background read (MetricsReporter thread -- volatile-safe)
long fills = countersManager.getCounterValue(fillCounterSlot);
```

Single-writer per counter slot: the matching thread writes, the reporter thread reads. Agrona's volatile-safe protocol ensures the reader sees a consistent value without locks.

### MetricsReporter Bridge

`MetricsReporter` (in `market-app`) runs on a background thread at a configurable interval (`market.metrics.reporting-interval-seconds`, default 10). It bridges Agrona off-heap counters to Micrometer's registry:

1. Reads all off-heap counter slots (volatile-safe reads across all layers)
2. Computes rates, sliding-window latency min/max/mean
3. Updates the Micrometer `CompositeMeterRegistry`
4. Micrometer pushes or serves metrics to configured backends

```java
@Component
public class MetricsReporter {
    @Scheduled(fixedRateString = "${market.metrics.reporting-interval-seconds:10}000")
    public void report() { ... }  // reads Agrona counters, updates Micrometer
}
```

The reporter is not created when `market.metrics.enabled: false`.

### Export

| Backend | Protocol | Module | Configuration |
|---------|----------|--------|--------------|
| Prometheus | Pull `/actuator/prometheus` | `market-metrics-prometheus` | `@ConditionalOnClass(PrometheusMeterRegistry.class)` |
| StatsD | Push UDP datagrams | `market-metrics-statsd` | `@ConditionalOnClass(StatsdMeterRegistry.class)` |

Each metrics export backend lives in its own Maven module with a Spring Boot auto-configuration class. Only the module on the classpath is loaded -- no unused registry drivers are instantiated.

```yaml
market:
  metrics:
    enabled: true
    reporting-interval-seconds: 10
    export:
      types: [prometheus, statsd]   # activates all matching modules
```

Multiple backends can be active simultaneously. Each auto-configuration class creates a registry bean that Spring Boot Actuator's `CompositeMeterRegistry` automatically aggregates.

`MetricsConfiguration` in `market-app` owns only the Agrona `CountersManager` and `MetricsReporter` bridge -- it does not create any registry beans.

```java
@Configuration
@ConditionalOnProperty(name = "market.metrics.enabled", havingValue = "true")
public class MetricsConfiguration {

    @Bean
    public CountersManager countersManager() {
        return new CountersManager(...);
    }

    // No registry beans here -- provided by market-metrics-* modules
}
```

### StatsD Flavor Configuration

| Config Key | Valid Values | Default |
|-----------|-------------|---------|
| `market.metrics.export.statsd.flavor` | `DATADOG`, `STATSD`, `TELEGRAF` | `STATSD` |

## 2. Logging

### Framework

Log4j2 with the LMAX Disruptor-backed async appender. The calling thread (including the matching thread) never blocks on I/O.

```xml
<!-- log4j2.xml -->
<Configuration>
  <Appenders>
    <Async name="AsyncFile">
      <AppenderRef ref="File"/>
    </Async>
  </Appenders>
  <Loggers>
    <Root level="info">
      <AppenderRef ref="AsyncFile"/>
    </Root>
  </Loggers>
</Configuration>
```

Log4j2's `Disruptor` dependency is separate from JCTools; both must be declared in the parent POM.

### Level Conventions

| Level | Usage | Hot-Path Safe? |
|-------|-------|---------------|
| ERROR | Infrastructure failures (Chronicle Queue I/O error, transport connection lost), programming errors (queue sizing bug -- fail-fast assertion) | Yes (async appender) |
| WARN | Degraded operation (BookChanged buffer pool exhausted, audit queue overflow, slow consumer backpressure) | Yes (async appender) |
| INFO | Lifecycle events (startup, shutdown, recovery milestones, FIX session Logon/Logout, snapshot completed, config loaded) | Not on hot path |
| DEBUG | Detailed operational data (individual order flow, FIX message dumps, queue depth readings) | No -- never enabled in production |
| TRACE | Wire-level dumps (SBE buffer hex, raw FIX message bytes) | No -- development only |

### Hot-Path Logging Rule

The matching thread must never call logging methods directly. Quality requirement N-09 mandates: "Logging must not allocate on the matching thread." The matching thread writes metrics to Agrona off-heap counters; the `MetricsReporter` and `AuditEventConsumer` (both on separate threads) handle all logging of matching activity.

If future development requires debug-level matching thread logging, it must use a pre-allocated message format with no string concatenation or varargs allocation.

### Structured Logging Fields

All log entries include:

| Field | Source | Example |
|-------|--------|---------|
| `timestamp` | Log4j2 | ISO-8601 |
| `level` | Log4j2 | `INFO` |
| `thread` | Log4j2 | `matching-0`, `session-CLIENT1` |
| `logger` | Log4j2 | `c.s.m.matching.InstrumentProcessor` |
| `topology` | MDC (set at startup) | `SINGLE_PROCESS` |
| `instrumentId` | MDC (where applicable) | `1` |
| `sessionId` | MDC (where applicable) | `42` |

## 3. Tracing

This system does not use distributed tracing in the traditional sense (OpenTelemetry spans). Instead, correlation is achieved through:

- **Sequence numbers:** Every command receives a monotonically increasing sequence number from the sequencer. This number is the primary correlation ID across the command log, matching layer, and event log.
- **orderId:** The 64-bit order identity (upper 16 bits = sessionId, lower 48 bits = per-session counter) correlates all events for a single order across the session and matching layers.
- **rfqId:** Correlates all events within an RFQ lifecycle.

In Topology A (single-process), all processing happens in one JVM -- no distributed trace propagation is needed. In Topology B/C, the sequencer log position serves as a causal ordering mechanism across processes.

## 4. Health Checks

| Check | Endpoint / Mechanism | Failure Behavior |
|-------|---------------------|-----------------|
| Recovery readiness | `/actuator/health` via `RecoveryHealthIndicator` | Reports `DOWN` until recovery complete; session layer gates FIX Logon until `UP` |
| Liveness | `/actuator/health/liveness` (Spring Boot Actuator default) | If process is unresponsive, orchestrator restarts it |
| Readiness | `/actuator/health/readiness` (Spring Boot Actuator default) | If not ready, load balancer stops routing traffic |

### RecoveryHealthIndicator

```java
@Component
public class RecoveryHealthIndicator implements HealthIndicator {
    @Override
    public Health health() {
        return recoveryComplete ? Health.up().build() : Health.down().build();
    }
}
// Surfaces on /actuator/health; session layer gates Logon until UP
```

**Recovery readiness flow:**

1. On startup, `RecoveryHealthIndicator` reports `DOWN`
2. Matching layer completes snapshot load and sequencer log replay
3. Session layer completes `OrderContextStore` replay and `EventLogCatchUpReader` catch-up
4. `RecoveryHealthIndicator` transitions to `UP`
5. FIX acceptor begins accepting Logon requests

In Topology A, `RecoveryHealthIndicator` reports `UP` immediately (no durable state to recover from).

### QuiescenceMonitor

`QuiescenceMonitor` in `market-session` tracks system quiescence for graceful shutdown:

| Condition | Metric |
|-----------|--------|
| Command submission rate | Must be zero for `min-quiet-seconds` |
| Active non-terminal RFQ sessions | Must be zero |
| Per-session outbound queue depths | Must all be zero |

Fires when all conditions are satisfied. Handles `max-wait-seconds` timeout with configurable `timeout-action` (`ALERT` or `FORCE`). Exposes blocking conditions as metrics.
