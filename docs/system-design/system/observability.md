# Electronic Market — Observability

> What the system must make observable, why, and the constraints on how it does so.

---

## 1. Observability Goals

| ID | Goal | Priority | Example Question |
|----|------|----------|-----------------|
| O-1 | Latency diagnosis | Must | "Where is time spent in the order-to-fill path?" |
| O-2 | Capacity planning | Must | "How close are we to throughput limits on each matching thread?" |
| O-3 | Incident detection | Must | "Is the system degraded right now (queue backlog, pool exhaustion, disconnect storm)?" |
| O-4 | Order lifecycle audit | Must | "What happened to order X — accepted, filled, rejected, expired?" |
| O-5 | Book state visibility | Should | "How many resting orders and price levels exist per instrument?" |
| O-6 | Error attribution | Must | "Which session is generating rejections and why?" |

## 2. Observability Categories

### Metrics

| Requirement | Description |
|-------------|-------------|
| **What to measure** | Six categories: (1) matching-layer latency, (2) throughput, (3) queue health, (4) JVM/GC, (5) business/book state, (6) error rates (Rule O-01) |
| **Resolution** | Latency: sliding-window min/max/mean over configurable window of recent samples. Throughput/error: monotonic counters read at configurable reporting interval (default 1 s) |
| **Aggregation** | Instrument-level metrics tagged with `instrumentId`, thread-level with `threadId`, session-level with `sessionId` (Rule O-06) |
| **Export** | Prometheus pull (`/actuator/prometheus`) and StatsD push (UDP datagrams at reporting interval), independently enabled (Rule O-05) |

#### Hot-Path Metrics (off-heap counters)

All metric counters and gauges on the matching and session threads use off-heap counter slots (Agrona `AtomicCounter` backed by a shared `CountersManager`). No heap allocation, no synchronisation, and no metrics registry calls on the hot path (Rule O-03). Counters are updated via direct memory writes with single-writer-per-slot semantics.

Latency is sampled: only every Nth command (configurable `latencySampleRate`, default 100) incurs two `System.nanoTime()` calls. The delta is written to a ring buffer; the MetricsReporter computes min/max/mean over the window (Rule O-02).

#### MetricsReporter Thread

A dedicated background `MetricsReporter` thread wakes at a configurable interval (default 1 s), reads all off-heap counter slots via volatile-safe reads, computes derived values (rates, sliding-window statistics), and updates the Micrometer `MeterRegistry` (Rule O-04). JVM/GC metrics are bound directly to the registry by Micrometer binders and do not involve the off-heap counter mechanism.

#### Metric Catalogue

**Latency (matching thread)**

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.command.latency.min.ns` | Gauge | `threadId` | Minimum latency in current window (ns) |
| `matching.command.latency.max.ns` | Gauge | `threadId` | Maximum latency in current window (ns) |
| `matching.command.latency.mean.ns` | Gauge | `threadId` | Mean latency in current window (ns) |
| `matching.command.latency.sample_count` | Counter | `threadId` | Total samples recorded since startup |

**Throughput (matching thread + session threads)**

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `matching.commands.received.total` | Counter | `threadId` | Commands dequeued from MPSC since startup |
| `matching.orders.new.total` | Counter | `threadId` | NewOrder commands processed |
| `matching.orders.cancelled.total` | Counter | `threadId` | Cancel / CancelAll commands processed |
| `matching.fills.total` | Counter | `threadId` | Fill events produced (each side counts once) |
| `session.messages.received.total` | Counter | `sessionId` | FIX messages received on this session |
| `session.messages.sent.total` | Counter | `sessionId` | FIX messages sent on this session |

**Queue Health (matching thread)**

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `queue.mpsc.depth` | Gauge | `threadId` | MPSC inbound queue depth at last drain cycle start |
| `queue.mpsc.highwater` | Gauge | `threadId` | Maximum depth seen since startup |
| `queue.spsc.depth` | Gauge | `sessionId` | SPSC outbound queue depth sampled by the matching thread |

**JVM / GC (Micrometer binders)**

| Metric name | Description |
|-------------|-------------|
| `jvm.gc.pause` | GC pause duration and count per GC cause |
| `jvm.memory.used` / `jvm.memory.max` | Heap and non-heap by memory pool |
| `jvm.threads.live` | Live thread count |
| `system.cpu.usage` / `process.cpu.usage` | CPU utilisation |

**Business / Book State (matching thread -> MetricsReporter)**

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `book.open_orders` | Gauge | `instrumentId` | Resting limit orders in the book |
| `book.stop_orders` | Gauge | `instrumentId` | Resting stop / stop-limit orders |
| `book.bid_levels` | Gauge | `instrumentId` | Number of distinct bid price levels |
| `book.ask_levels` | Gauge | `instrumentId` | Number of distinct ask price levels |
| `book.trade_volume.total` | Counter | `instrumentId` | Cumulative fill quantity since startup |
| `book.trade_notional.total` | Counter | `instrumentId` | Cumulative fill notional, in currency × 10,000 (Feature 018 Rule NV-1), since startup |

**Error Rates (session threads -> MetricsReporter)**

| Metric name | Type | Tags | Description |
|-------------|------|------|-------------|
| `session.orders.rejected.total` | Counter | `sessionId` | Orders rejected by the session layer |
| `session.messages.malformed.total` | Counter | `sessionId` | Inbound FIX messages that failed parsing |
| `session.disconnects.total` | Counter | `sessionId` | Unexpected disconnects (not a clean Logout) |
| `matching.errors.total` | Counter | `threadId` | Unexpected errors during command processing |

#### Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.metrics.enabled` | boolean | `true` | Enable/disable metrics subsystem |
| `market.metrics.reporting-interval-seconds` | positive integer | 10 | MetricsReporter wake interval. Unit: seconds (integer). Deprecated alias `reporting-interval-ms` (milliseconds) is accepted for backward compatibility but will be removed in v2.0. |
| `market.metrics.latency-sample-rate` | positive integer | 100 | Sample every Nth command for latency measurement |
| `market.metrics.latency-window-size` | positive integer | 1000 | Sliding window size for latency statistics |
| `market.metrics.prometheus.enabled` | boolean | `true` | Enable Prometheus pull endpoint |
| `market.metrics.statsd.enabled` | boolean | `false` | Enable StatsD push |
| `market.metrics.statsd.host` | string | `localhost` | StatsD server host |
| `market.metrics.statsd.port` | integer | 8125 | StatsD server port |

### Logging

| Requirement | Description |
|-------------|-------------|
| **What to log** | Session events, order lifecycle (new, fill, cancel, reject, expire), market state changes (open, close, halt, suspend), RFQ lifecycle, snapshot completion, matching-thread anomalies (pool exhaustion, queue overflow) |
| **Structured vs. unstructured** | Structured JSON Lines (one JSON object per line, UTF-8 encoded) for machine parsing, directly ingestible by ELK, Loki, Datadog. Separate unstructured diagnostic log for DEBUG/TRACE development use |
| **Correlation** | `session` (SenderCompID), `instId`, `orderId`, `clOrdId`, `rfqId`, `quoteId` threaded through log entries |
| **Async mechanism** | Log4j2 `AsyncLoggerContextSelector` (LMAX Disruptor ring buffer, 262,144 entries). Calling thread writes to ring buffer, background appender thread flushes to disk. Ring buffer overflow: BLOCK for session threads, DISCARD for non-critical threads |
| **Output files** | Rolling file appender rotating daily and at 100 MB. Two separate files: `structured.log` (JSON events at INFO+) and `diagnostic.log` (unstructured DEBUG/TRACE) |
| **JSON layout** | Log4j2 `JsonTemplateLayout` with custom template (`log4j2-json-template.json`). All field names are fixed compile-time strings, no reflection |

#### Common Log Fields

| Field | Type | Description |
|-------|------|-------------|
| `ts` | long | Wall-clock timestamp, epoch milliseconds UTC |
| `level` | string | `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `thread` | string | Thread name (e.g. `session-FIRM1`, `matching-0`) |
| `logger` | string | Abbreviated class name |
| `event` | string | Event type token (see event catalogue) |
| `msg` | string | Human-readable message |

#### Thread Constraint -- No Logging on Matching Thread

The matching thread must not call any Log4j2 logging method (N-09). Even with an async appender, the calling thread allocates the log event object on the heap. All structured events originate from off-hot-path threads only:

| Thread | Events logged |
|--------|---------------|
| Session threads | Pre-trade validation, order accept/reject, ExecutionReport delivery |
| GTD Expiry Monitor | GTD expiry events |
| Trading Scheduler | Market open/close, instrument state changes |
| Audit Consumer | Watermark advancement |
| RFQ engine thread | RFQ lifecycle events |
| Snapshot Scheduler | Snapshot completion |
| MetricsReporter | Matching-thread anomalies (pool exhaustion, queue overflow) -- incremented as off-heap counters by matching thread, read and logged by reporter |

#### Event Catalogue

| `event` value | Level | Thread(s) | Description |
|---------------|-------|-----------|-------------|
| `ORDER_NEW` | INFO | session | Order accepted and forwarded to matching layer |
| `ORDER_FILL` | INFO | session | Fill execution report received from matching layer |
| `ORDER_PARTIAL_FILL` | INFO | session | Partial fill execution report received |
| `ORDER_CANCEL` | INFO | session | Order cancelled (client-requested or CoD) |
| `ORDER_REPLACED` | INFO | session | Order modified via cancel/replace |
| `ORDER_REJECTED` | WARN | session | Order rejected by pre-trade checks |
| `ORDER_CANCEL_REJECTED` | WARN | session | Cancel/replace rejected |
| `ORDER_GTD_EXPIRED` | INFO | gtd-expiry-monitor | GTD order expired |
| `RATE_LIMIT_HIT` | WARN | session | Session rate limit exceeded |
| `MARKET_OPEN` | INFO | trading-scheduler | Market opened |
| `MARKET_CLOSE` | INFO | trading-scheduler | Market closed, cancel-all broadcast |
| `INSTRUMENT_HALTED` | WARN | trading-scheduler | Instrument trading halted |
| `INSTRUMENT_SUSPENDED` | WARN | trading-scheduler | Instrument trading suspended |
| `SESSION_LOGON` | INFO | session | FIX session established |
| `SESSION_LOGOUT` | INFO | session | FIX session closed (clean) |
| `SESSION_DISCONNECT` | WARN | session | FIX session TCP disconnect (unclean) |
| `COD_CANCEL_ALL` | INFO | session | Cancel-on-disconnect triggered |
| `RFQ_OPEN` | INFO | session (RFQ port) | QuoteRequest accepted |
| `RFQ_REJECTED` | WARN | session (RFQ port) | QuoteRequest rejected |
| `RFQ_QUOTE_RECEIVED` | INFO | session (RFQ port) | Dealer quote received and accepted |
| `RFQ_WINDOW_CLOSED` | INFO | rfq-engine | Quote collection window closed |
| `RFQ_EXECUTED` | INFO | rfq-engine | RFQ trade executed |
| `RFQ_EXPIRED` | INFO | rfq-engine | RFQ session expired with no trade |
| `RFQ_CANCELLED` | INFO | rfq-engine | RFQ session cancelled by requester |
| `SNAPSHOT_WRITTEN` | INFO | snapshot-scheduler | Periodic snapshot completed |
| `AUDIT_WATERMARK_ADVANCED` | DEBUG | audit-consumer | Audit watermark advanced |
| `POOL_EXHAUSTED` | ERROR | metrics-reporter | OrderState pool exhausted |
| `QUEUE_OVERFLOW` | WARN | metrics-reporter | Off-path outbound queue full, event dropped |

#### Rejection Code Catalogue (`rejCode` field)

| Code | Meaning |
|------|---------|
| `TICK_SIZE` | Price not a multiple of tick size |
| `PRICE_BOUNDS` | Price outside min/max absolute bounds |
| `PRICE_BAND` | Price outside price-band relative to reference |
| `QTY_MIN` | Quantity below minimum |
| `QTY_MAX` | Quantity above maximum |
| `LOT_SIZE` | Quantity not a multiple of lot size |
| `TRANSACT_TIME` | TransactTime too stale or too far in future |
| `TRADING_HOURS` | Order received outside trading hours |
| `TRADING_PHASE` | Order type not permitted in current trading phase |
| `INSTRUMENT_STATE` | Instrument not in a tradeable state |
| `PARTICIPANT_SUSPENDED` | Participant is suspended |
| `SYMBOL_NOT_AUTHORIZED` | Participant not authorized for this symbol |
| `DUPLICATE_CLORDID` | ClOrdID already used in this session |
| `RATE_LIMIT` | Per-session message rate limit exceeded |
| `MAX_RESTING_ORDERS` | Resting order count cap reached |
| `NOTIONAL_CAP` | Per-order notional exceeds cap |
| `OPEN_EXPOSURE` | Cumulative open exposure cap reached |
| `POSITION_LIMIT` | Firm position limit would be exceeded |
| `DAILY_VOLUME` | Daily traded quantity limit reached |
| `DAILY_NOTIONAL` | Daily traded notional limit reached |
| `STOP_PRICE_SANITY` | Stop price on wrong side of last-trade price |
| `SHORT_SELL_LOCATE` | Short sell without required locate |
| `SSR_RESTRICTION` | Short sale price test failed (uptick rule) |
| `WASH_TRADE` | Firm-level wash trade prevention triggered |
| `UNKNOWN_ORDER` | Order not found (for cancel/replace) |
| `POOL_EXHAUSTED` | Internal pool exhausted |

### Tracing

Not yet documented. No distributed tracing requirements have been specified.

### Profiling

Not yet documented. No continuous or on-demand profiling requirements have been specified.

### Health and Liveness

| Requirement | Description |
|-------------|-------------|
| **Health signals** | `RecoveryHealthIndicator` implements Spring Boot `HealthIndicator`: reports `DOWN` until recovery is complete, then `UP`. Exposed on `/actuator/health` |
| **Dependency checks** | Session layer gates FIX Logon acceptance until health is `UP` (recovery complete) |
| **Consumers** | Spring Boot Actuator management server, monitoring infrastructure |

## 3. Design Considerations

### Performance Impact

| Constraint | Description |
|------------|-------------|
| **Hot-path budget** | Off-heap counter updates are direct memory writes with no CAS or synchronisation -- effectively zero overhead per command. Latency sampling adds two `System.nanoTime()` calls only on every Nth command (default N=100), adding zero overhead to non-sampled commands |
| **Allocation policy** | No heap allocation for hot-path metrics. All counters and gauges on matching and session threads use off-heap slots (Agrona `AtomicCounter`). No metrics registry calls on the hot path |
| **Batching** | MetricsReporter thread reads all counter slots at configurable interval and batch-updates the registry. Log writes buffered by Log4j2 LMAX Disruptor ring buffer, flushed by background appender thread |
| **Metrics disabled mode** | When metrics disabled: no reporter thread started, no off-heap slots allocated, zero runtime overhead (Rule O-08) |

### Failure Independence

- MetricsReporter encountering a read error logs a warning and continues at the next interval -- reporter failure never affects the hot path
- StatsD send failure is logged and retried at the next interval (UDP fire-and-forget)
- Log ring buffer overflow on session threads: calling thread blocks briefly (BLOCK wait strategy) to ensure no log loss
- Log ring buffer overflow on non-critical threads: event discarded (DISCARD strategy) to prevent blocking
- Audit layer is a consumer of events only and cannot affect the matching hot path. On restart it catches up from its durable watermark -- no fills are silently omitted

### Sensitive Data

No specific sensitive-data redaction requirements have been documented. Business event fields (prices, quantities, order identifiers) appear in structured log entries at INFO level and above.

## 4. Key Scenarios

### Matching Latency Spike

| Element | Description |
|---------|-------------|
| **Stimulus** | Matching latency p99 exceeds expected threshold |
| **Response** | `matching.command.latency.max.ns` gauge spikes visible in Prometheus/StatsD, broken down per `threadId` |
| **Measure** | Per-thread, per-instrument breakdown available via tagged metrics to isolate the affected instrument |

### Queue Backlog Build-Up

| Element | Description |
|---------|-------------|
| **Stimulus** | Inbound command rate exceeds matching throughput |
| **Response** | `queue.mpsc.depth` gauge rises, `queue.mpsc.highwater` records peak. If queue overflows, `queue.inbound.overflow` counter increments and session rejects with "Throttled" |
| **Measure** | Queue depth and high-water mark metrics identify the bottleneck before overflow occurs |

### Pool Exhaustion

| Element | Description |
|---------|-------------|
| **Stimulus** | OrderState pool runs out of pre-allocated entries |
| **Response** | Matching thread increments off-heap `POOL_EXHAUSTED` counter. MetricsReporter reads it at next interval and emits a `POOL_EXHAUSTED` structured log entry at ERROR level |
| **Measure** | ERROR-level structured log entry and counter increment trigger alerting (alerting rules are an operational concern, out of scope) |

### Session Disconnect Storm

| Element | Description |
|---------|-------------|
| **Stimulus** | Multiple FIX sessions disconnect unexpectedly |
| **Response** | `session.disconnects.total` counter increments per session. `SESSION_DISCONNECT` structured log entries (WARN level) emitted per session. Cancel-on-disconnect triggers `COD_CANCEL_ALL` events |
| **Measure** | Per-session disconnect count and structured log entries enable rapid identification of affected participants |

### Recovery Gating

| Element | Description |
|---------|-------------|
| **Stimulus** | Process starts after a crash (Topology B/C) |
| **Response** | `RecoveryHealthIndicator` reports `DOWN` on `/actuator/health`. Session layer refuses FIX Logon until recovery completes and health becomes `UP` |
| **Measure** | No client orders accepted until the order book is fully recovered from snapshot + command log replay |

## 5. Startup SLA

Startup SLA: the system must be ready to accept FIX connections within 90 seconds of process start in Topology A/B, and within 120 seconds in Topology C. 'Ready' is defined as: all InstrumentProcessors initialized, event log catch-up complete, and the FIX acceptor port open. The startup latency metric `market.startup.ready-time-ms` is emitted at startup completion.

## 6. Alert Thresholds

### Recommended Alert Threshold Table

Thresholds are tied to the SLOs in [performance-targets.md](performance-targets.md); warning typically fires at ~80% of the SLO budget so an operator has headroom to react before an SLO breach. Where a metric is a capacity bound rather than an SLI, the warning is sized to the configured pool limit.

| Metric | Warning Threshold | Critical Threshold | SLO basis (see [performance-targets.md](performance-targets.md)) |
|--------|-------------------|-------------------|------------------------------------------------------------------|
| `market.matching.p99-latency-us` | >400 µs (prod) | >500 µs (prod) | §4.3 — `p99 NewOrder → ack < 500 µs` prod. (Dev hardware: warn >4 ms, critical >5 ms.) |
| `market.sequencer.queue-depth` | >1 000 | >5 000 | §5 — capacity bound; sized to the inbound MPSC queue capacity for headroom |
| `market.session.active-sessions` | >900 | >980 | §5 — `≥ 1 000 active sessions` prod. Pre-ADR-025 thresholds (400/490) reflected an earlier capacity assumption and are superseded |
| `market.audit.queue-depth` | >50 000 | >60 000 | §5 — sized to the audit-channel buffer (300 k entry catch-up window per Feature 015) |
| `market.marketdata.buffer-pool-available` | <20% | <5% | §5 — pool exhaustion is back-pressure on MD subscribers |
| `market.matching.standby-lag-ms` | >500 | >2 000 | §4.9 — keeps unplanned matching-layer failover RTO under 15 s |
| `market.matching.p99.9-latency-us` | >1 600 µs (prod) | >2 000 µs (prod) | §4.3 — `p99.9 NewOrder → ack < 2 ms` prod; catches GC pauses / JIT events / scheduler quanta before they appear in the p99 alarm |

### GC Pause Alert Thresholds

GC pause alert thresholds: WARNING if any GC pause exceeds **5 ms** (all topologies); CRITICAL if any GC pause exceeds **20 ms** (Topology A/B) or **10 ms** (Topology C — tighter bound due to HA failover timing). These thresholds are sized to the venue's `p99.9 NewOrder → ack < 2 ms` prod SLO (see [performance-targets.md §4.3](performance-targets.md)): a 50 ms GC pause would itself blow the p99.9 budget, so the previous 50 ms / 200 ms thresholds were too loose to be actionable for latency. Operators that disable ZGC and accept a different latency profile should override these thresholds in config. GC pauses are measured via JVM GC log analysis; the `market.jvm.gc-pause-max-ms` gauge reports the maximum pause in the last collection interval.

## 7. Additional Metrics

### Active FIX Session Count

Active FIX session count: `market.session.active-sessions` (gauge) — number of currently connected and authenticated FIX sessions across all ports (A, B, C combined). Updated on each Logon and Logout event.

### Pre-Trade Rejection Breakdown

Pre-trade rejection breakdown: `market.pretrade.rejections.total` (counter) with label `rejCode` (values: N1_NOTIONAL, N2_QUANTITY, N3_FAT_FINGER, N4_VOLUME, A1_UNKNOWN_INSTRUMENT, A2_NOT_AUTHORIZED, R1_RATE_LIMIT, R2_ORDER_RATE, KS_KILL_SWITCH) — enables per-rule rejection rate analysis for compliance reporting.

### Matching Cluster: Command Range, Log Incarnations, Requests Of Another Format (T-0511)

A member of a matching cluster reports four gauges for each shard that it is a member of (label `shard`):

- `matching.cluster.command-range.used`: the share, 0 to 1, of the command numbers that a fill id holds (2^39 − 1) that the shard has used. **Alert well before 1:** at 1 the shard takes no more orders (every order is rejected, every cancel and replace refused), and only new directories take it on. The member also logs a warning once after each start, at the first command number at or past 0.9. T-0535 widens the range.
- `matching.cluster.log.incarnations`: how many incarnations the shard's log has had: 1 for a log that was never restored, and one more for each fork (ADR 041, "The output's identity and the log incarnation"). 0 means that no client has connected to a new log yet. A change is an operator's fork: alert on one that nobody ran.
- `matching.cluster.requests.other-version`: requests refused because they were of another release's format. Above 0, a client of another release reached the log: stop it. (A client of an earlier release is refused when it connects, and writes nothing.)
- `matching.cluster.requests.malformed` (T-0520): requests that the shard did not read because their length is not one that their kind can have: shorter than a header or than the kind's fixed part, or longer than a log entry holds (2,048 bytes). A numbered one is acknowledged as refused, and any other is dropped; the member logs the first. No process of this release sends one. Above 0, something else writes to the shard's log: find it and stop it.

The incarnation itself is in the member's log lines: at start, when it is set, and at a fork.

### Matching Cluster: Epochs, Fences And Refused Replays (T-0543)

- `matching.cluster.replays.refused` (a member, for each shard, label `shard`): replay requests that the member refused as the leader, because its ring (`market.cluster.output-ring`) no longer held the first record asked for (ADR 056, section 4). The consumer that asked has a hole in the output that the leader cannot fill: it says so in its own log and reads no further. Above 0, find that consumer (a gateway or a market-data process that was away for longer than the ring holds) and restart it. A gateway that starts against a shard whose ring has moved past its first record is such a consumer until gateways read their state back (T-0513).
- `matching.cluster.producer.fenced` (a session or admin process on a matching cluster): 1 once the process's producer is fenced in a shard: another process with its producer id has been given a newer epoch there (a takeover), or a shard's log was restored and forked under a gateway. The process serves nothing more and is stopping, with **exit status 71**. After a takeover this is the old gateway's expected end; without one, two processes run with one producer id.
- Each grant of an epoch is a line in the leader's log (`producer N was given epoch E at command C (fence record R)`), and in the producer's (`the shard gave epoch E`).

### Matching Cluster: The Output Recording (T-0533)

A member of a matching cluster records its shard's output in its own archive (ADR 041, "The output on disk"), and reports seven gauges for each shard that it is a member of (label `shard`), and an eighth below:

- `matching.cluster.output.recording.state`: 0 the service writes the recording; 1 the recorder has it, at the member's start or while it fills a gap from the log; 2 a fill, or opening or extending the recording, failed and is tried again every second; 3 the recording is refused and the member of that shard is stopped. **Alert on 2 and on 3.** At 2 the member goes on matching, and the recording falls behind until the cause is removed (the member's log says what failed). At 3 the member's log says what was found: the recording is of another log, or holds a record that the log did not make. Restore the member's whole directory from a copy taken while a member was stopped.
- `matching.cluster.output.recording.checked`: 1 once the recording's last record has been compared with the log's, 0 before. After a restore and its fork, start the gateways and the readers only when the shard has a leader and every member that is up reports 1 here and the fork's incarnation.
- `matching.cluster.output.recording.lag-bytes`: the bytes that the service has given to the recording and the archive has not written yet. It is a few kilobytes at most when the archive keeps up.
- `matching.cluster.output.recording.behind`: the records that the service has made and the recording lacks. While a gap is filled it is the size of the gap.
- `matching.cluster.output.recording.fills`: gaps filled since the member started. Each one means that the archive fell behind the service by more than `market.cluster.output-ring` records, or that the member started behind its recording. A fill builds a second matching venue in the member's heap for as long as it lasts.
- `matching.cluster.output.recording.unfilled-seconds`: how long the recording has been out of the service's hands, 0 while the service writes it. **Alert when it stays above 0:** nothing is pruned meanwhile, and the member's disk grows.
- `matching.cluster.log.kept-before-snapshot-bytes`: the log that the member keeps before its newest snapshot. With no pruning (`market.cluster.log-prune-interval` unset) it is the whole log up to that snapshot.

A member also reports `matching.cluster.log.name-failures` (T-0539, label `shard`): how often it failed to name its log's recording in its archive. A reader on another host (an aggregation replica) passes a member by until its log is named; the member tries again every 5 seconds, and its recording of the output is not affected. **Alert when it keeps rising.**

### Aggregation Replica (T-0539)

A replica of the aggregation cluster (ADR 055) reports nine gauges of its own, and seven for each shard that it reads (label `shard`: the shard's number in the replica's settings):

- `aggregation.replica.ready`: 1 once every shard has been caught up with, and only while no shard's reader waits. It is what the readiness file says.
- `aggregation.replica.stopped`: 1 after a reader's error stopped the reading of every shard and the checkpoints (a refused entry, another log, a place ahead of a fork, an order id that two open records have). The process stays up, and its log says why. **Alert on 1:** an operator decides.
- `aggregation.replica.waiting`: 1 while a shard's reader has no member that can serve it (no leader is known, no follower answers or names its log's recording, or the place is behind every follower), or while a replica with no checkpoint waits for a peer. **Alert when it stays at 1.** The log names what is waited for.
- `aggregation.replica.incomplete`: 1 for a replica that started with no checkpoint at a recording that does not start at its log's first record: orders older than that have no record. It stays.
- `aggregation.replica.records`: the open records.
- `aggregation.replica.moved-instruments`: the instruments whose records ended at a move between shards (ADR 055, section 6).
- `aggregation.replica.used-clordids` (T-0543, ADR 056): the used `ClOrdID`s that the replica keeps: those of open orders, and of orders that closed within `market.aggregation.clordid-retention` of the shard's log time. `aggregation.replica.sessions`: the sessions that it keeps a state and a report tail for, counted once for each shard. Both are in the heap and in every checkpoint. `aggregation.replica.gateway-requests`: the gateways' requests answered since the start, whatever the answer (0 on a replica with no `market.aggregation.gateway-endpoint`).
- `aggregation.replica.checkpoints`: checkpoints written since the replica started. `aggregation.replica.checkpoint.bytes` and `aggregation.replica.checkpoint.write-millis`: the last one's size, and how long reading stopped while it was written.
- `aggregation.replica.shard.member`: the member that the shard is read from, -1 while it is not read. It is never the leader of a shard with several members, and it is the same on every replica.
- `aggregation.replica.shard.record`: the number of the last output record applied. `aggregation.replica.shard.entry-time`: the time, in the shard's log, of that record's entry; the venue's time less this is how far the replica is behind.
- `aggregation.replica.shard.held`: output records that wait for their entries (at most one read of the log each `market.aggregation.log-read-interval`).
- `aggregation.replica.shard.moves`: how often the reader moved to another member.
- `aggregation.replica.shard.reports-passed-by`: reports that named an order without a record: the resting side of an order older than the replica's start, the reports of an order that has ended, and those of a moved instrument. `aggregation.replica.shard.clashes`: orders that had the key or the order id of an open record when they were met; both records are kept.
- `aggregation.replica.rfq.record` (T-0617, ADR 067): the number of the last record of RFQ's output applied, 0 before any (and on a replica that reads no RFQ). `aggregation.replica.rfq.stopped`: 1 after an error stopped the reader of RFQ's output (a refused record, another log, a place ahead of a fork); the shards' reading and the checkpoints go on, and the log says why. **Alert on 1:** RFQ trades no longer reach the replica's totals.

### The Deciding Replica (T-0588)

A replica whose `market.aggregation.decider.mode` is `lease` or `always` (ADR 060) also registers:

- `aggregation.decider.holder`: 1 while this replica holds the deciding lease, has opened its epochs in every shard and decides; else 0. **Alert when no replica of a venue with breach levels reports 1 for longer than a few lease times to live:** no level is set or released meanwhile.
- `aggregation.decider.fenced`: holdings this replica ended: a shard fenced it (a later holder opened its epochs), it lost the lease, or its connections to the shards failed. Each is one log line at WARN or ERROR.
- `aggregation.decider.take-ups`: times it took up the shards' states as the decider.
- `aggregation.decider.wrong-version`: 1 once a shard answered `WRONG_VERSION` (it runs another release of the cluster protocol): the replica gave the lease up and decides no more until restarted. **Alert on 1.**
- `aggregation.decider.decided{action,change}`: the levels it set and released while it decided, by the level's action (`change` is `set` or `released`); on a gateway off a cluster the same counter is `session.breach-levels.decided`.

### Gateway's Copy of the Published Totals (T-0584)

On a matching cluster with more than one gateway, each gateway keeps a copy of the other gateways' totals (ADR 058) and registers:

- `session.firm-totals.age`: the copy's age in milliseconds (ADR 058 section 5), -1 while it holds no copy.
- `session.firm-totals.stale`: 1 while the age is past `market.session.firm-totals.max-age`, else 0. The gateway's totals thread takes it about every millisecond, so it follows the age with no order; each change is also one log line (WARN when stale, INFO when fresh again).
- `session.firm-totals.stale-rejections`: the orders rejected for a stale copy (`when-stale=reject`).

### Event Feed: Its Sources (T-0617)

The event feed's gauges `market.event.feed.source.lag` and `market.event.feed.source.position` are tagged by source. RFQ's source is `shard-15` (RFQ's recorded output; its position a record number), in place of `rfq-events` (the RFQ journal, gone with ADR 067). A feed that reads no RFQ (no `market.rfq.output.hosts`) reports NaN under `shard-15`, as for any source it does not read.

### Stop-List Depth

Stop-list depth: `market.matching.stop-list-depth` (gauge, per-instrument label) — total number of resting stop orders in the StopList for each instrument. Useful for capacity planning and detecting stop-order accumulation near key price levels.

### Matching Standby Lag

Matching standby lag: `market.matching.standby-lag-ms` (gauge) — number of milliseconds the standby's last processed event timestamp lags behind the primary. Threshold: WARNING >500 ms, CRITICAL >2000 ms. If standby lag exceeds the critical threshold, the HA controller should alert before automatic failover to prevent state divergence.

## 8. Operational Procedures

### Escalation Path

Escalation path: (1) L1 — exchange operations team: initial alert triage, standard runbook procedures; (2) L2 — market technology team: non-standard incidents, component restart, config changes; (3) L3 — core engineering: production defects, data corruption, HA failover; (4) L4 — exchange management: regulatory notifications (e.g., outage affecting MiFID II reporting), participant communication. All incidents affecting trading availability must be escalated to L4 within 15 minutes.

### KillSwitch Post-Restart Checklist

KillSwitch post-restart checklist: after restarting a participant or firm that had an active kill switch: (1) verify kill switch is explicitly cleared via admin API `/admin/kill-switch/clear` before accepting reconnection; (2) verify participant's resting order count is zero (kill switch does not cancel resting orders — see Feature 020); (3) confirm participant has acknowledged the incident before allowing new order submission; (4) monitor first 100 orders after reinstatement for anomalous patterns.

### Corrupt Chronicle Queue Snapshot Recovery

Corrupt Chronicle Queue snapshot recovery: if the Chronicle Queue snapshot file is corrupt (detected at startup by a CRC mismatch or deserialization failure): (1) halt the affected process immediately; (2) identify the last known-good snapshot from backup; (3) restore the snapshot from backup to the configured snapshot path; (4) verify the restored snapshot's sequence number against the command log; (5) restart the process — it will replay events from the restored snapshot forward. If no backup snapshot is available, perform a full cold-start recovery from the command log (significantly slower; may take minutes for large books).

### Participant Provisioning

Participant provisioning: to add a new participant: (1) insert participant record into the JDBC participant table with CompID, firm-id, and risk limits; (2) reload config via `/admin/reload-config`; (3) provide participant with CompID credentials and FIX endpoint details; (4) verify connection in audit log before market open.

### Rolling Restart (Topology B/C)

Rolling restart (Topology B/C): (1) drain the standby's event log consumer to current position; (2) promote standby to primary; (3) restart the old primary as the new standby; (4) verify standby replication lag drops below 500 ms before next rolling step.

### Disk Full Recovery

Disk full recovery: if the event log or audit log disk fills: (1) halt new order acceptance via kill switch; (2) archive and delete the oldest Chronicle Queue segment (verify standby has consumed it); (3) clear audit log archives to a separate volume; (4) resume via kill switch clear.

### Database Failure

Database failure: if the JDBC configuration database becomes unavailable: (1) the system continues processing with in-memory config (config is loaded at startup, not on every order); (2) new participant provisioning and config reload are blocked until DB is restored; (3) alert L3 immediately.

## 9. Non-Requirements

- **Metric-specific alerting rules** -- operational concern, not defined in this system
- **Dashboard definitions** (Grafana, etc.) -- operational concern
- **Log aggregation infrastructure** (ELK, Loki, Datadog) -- external to the system, though JSON Lines format ensures direct ingestibility
- **Business analytics and reporting** -- handled separately from operational observability
- **Distributed tracing** -- not yet documented
- **Continuous profiling** -- not yet documented
