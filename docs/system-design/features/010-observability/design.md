# Feature 010 — Observability and Metrics: Design

## Summary

Observability is implemented through two independent subsystems:

1. **Off-heap metrics counters** -- counters and gauges updated on the hot path (matching thread, session threads) with no heap allocation; read and exported by a dedicated background `MetricsReporter` thread.
2. **Structured async logging** -- one JSON log line per significant business event; written by session and off-path threads only; never written on the matching thread; flushed to disk by a background `AsyncAppender` thread.

## Scope

**In scope:**
- Off-heap counter slot architecture for matching and session threads
- MetricsReporter thread design and wake cycle
- Prometheus pull and StatsD push export backends
- Structured JSON log format and field schema
- Event catalogue (all structured event types)
- Rejection code catalogue
- Thread constraint enforcement (no logging on matching thread)
- Log4j2 async logger configuration

**Out of scope:**
- Metric-specific alerting rules (operational concern)
- Dashboard definitions (Grafana, etc.)
- Log aggregation infrastructure (ELK, Loki, Datadog)

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Hot-path metrics mechanism | Off-heap counter slots; no metrics registry calls on hot path | Avoids heap allocation and synchronisation on the matching thread |
| Metrics registry update | Dedicated background MetricsReporter thread at configurable interval | Decouples hot-path counter updates from registry synchronisation and export |
| Export backends | Prometheus pull + StatsD push, independently enabled | Prometheus is the standard for pull-based monitoring; StatsD covers push-based environments; both simultaneously allows migration |
| Logging on matching thread | Prohibited; matching thread updates off-heap counters only | Logging involves heap allocation (even with async appender, the calling thread allocates the log event object) |
| Structured log format | JSON Lines (one JSON object per line) | Directly ingestible by ELK, Loki, Datadog; no custom parser needed |
| Log async mechanism | Log4j2 AsyncLoggerContextSelector (LMAX Disruptor ring buffer) | Calling thread writes to ring buffer; background thread flushes; ring buffer overflow: BLOCK for session threads, DISCARD for non-critical |
| Metrics disabled mode | No reporter thread, no off-heap slots, no metrics dependency | True zero overhead; not just suppressed reporting |

## Implementation Approach

### Off-Heap Metrics Architecture

- Each `InstrumentProcessor` and session thread owns a set of off-heap counter slots (Agrona `AtomicCounter` backed by a shared `CountersManager`)
- Counters are updated via direct memory writes with no CAS or synchronisation (single-writer per slot)
- The `MetricsReporter` thread reads all counter slots at its wake interval and updates the Micrometer `MeterRegistry`
- Latency sampling: on every Nth command (configurable `latencySampleRate`), two `System.nanoTime()` calls bracket the command processing; the delta is written to a ring buffer; the MetricsReporter computes min/max/mean over the window

### Structured Log Format

#### Encoding

JSON Lines: one JSON object per line, UTF-8 encoded. Each log entry is a complete, self-describing JSON object terminated by `\n`. This format is directly ingestible by ELK, Loki, Datadog, and any log aggregator that supports JSON-formatted records.

#### Common Fields (present on every log entry)

| Field | Type | Description |
|-------|------|-------------|
| `ts` | long | Wall-clock timestamp, epoch milliseconds UTC |
| `level` | string | Log level: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `thread` | string | Thread name (e.g. `session-FIRM1`, `matching-0`, `gtd-expiry-monitor`) |
| `logger` | string | Abbreviated class name (e.g. `PreTradeValidator`, `AuditEventConsumer`) |
| `event` | string | Event type token (see event catalogue below); absent on unstructured diagnostic entries |
| `msg` | string | Human-readable message; suitable for reading directly without parsing other fields |

#### Business Event Fields (present on structured events; absent when not applicable)

| Field | Type | Description |
|-------|------|-------------|
| `session` | string | FIX `SenderCompID` of the originating session |
| `instId` | long | Internal instrument identifier |
| `orderId` | long | Internal order identifier |
| `clOrdId` | string | Client-assigned `ClOrdID` (tag 11) |
| `origClOrdId` | string | `OrigClOrdID` (tag 41) on cancel/replace events |
| `side` | string | `BUY` or `SELL` |
| `orderType` | string | `LIMIT`, `MARKET`, `STOP`, `STOP_LIMIT` |
| `tif` | string | `DAY`, `GTC`, `IOC`, `FOK`, `GTD` |
| `px` | long | Price, fixed-point x 10,000 (e.g. `1230000` = 123.00) |
| `stopPx` | long | Stop trigger price, fixed-point x 10,000; absent for non-stop orders |
| `qty` | long | Order quantity |
| `lastPx` | long | Fill price for this event; `0` for non-fill events |
| `lastQty` | long | Fill quantity for this event; `0` for non-fill events |
| `cumQty` | long | Cumulative filled quantity at time of event |
| `leavesQty` | long | Remaining open quantity |
| `execType` | string | `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REPLACED`, `REJECTED` |
| `reason` | string | Rejection or cancellation reason (human-readable); present on REJECTED and CANCELLED events |
| `rejCode` | string | Structured rejection code token (see code catalogue); present on REJECTED events |
| `rfqId` | string | RFQ session identifier (`QuoteReqID`); present on RFQ-related events |
| `quoteId` | string | Dealer quote identifier (`QuoteID`); present on quote-related events |
| `firm` | string | Firm identifier (`firmId` from `ParticipantRegistry`); present on firm-level events |

### Event Catalogue

| `event` value | Level | Thread(s) | Description |
|---------------|-------|-----------|-------------|
| `ORDER_NEW` | INFO | session | Order accepted and forwarded to matching layer |
| `ORDER_FILL` | INFO | session | Fill execution report received from matching layer |
| `ORDER_PARTIAL_FILL` | INFO | session | Partial fill execution report received |
| `ORDER_CANCEL` | INFO | session | Order cancelled (client-requested or CoD) |
| `ORDER_REPLACED` | INFO | session | Order modified via cancel/replace |
| `ORDER_REJECTED` | WARN | session | Order rejected by pre-trade checks |
| `ORDER_CANCEL_REJECTED` | WARN | session | Cancel/replace rejected |
| `ORDER_GTD_EXPIRED` | INFO | gtd-expiry-monitor | GTD order expired by `GtdExpiryMonitor` |
| `RATE_LIMIT_HIT` | WARN | session | Session rate limit exceeded; order rejected |
| `MARKET_OPEN` | INFO | trading-scheduler | Market opened; instrument states set to CONTINUOUS |
| `MARKET_CLOSE` | INFO | trading-scheduler | Market closed; cancel-all broadcast for all sessions |
| `INSTRUMENT_HALTED` | WARN | trading-scheduler | Instrument trading halted |
| `INSTRUMENT_SUSPENDED` | WARN | trading-scheduler | Instrument trading suspended |
| `SESSION_LOGON` | INFO | session | FIX session established |
| `SESSION_LOGOUT` | INFO | session | FIX session closed (clean) |
| `SESSION_DISCONNECT` | WARN | session | FIX session TCP disconnect (unclean) |
| `COD_CANCEL_ALL` | INFO | session | Cancel-on-disconnect triggered; CancelAll enqueued |
| `RFQ_OPEN` | INFO | session (RFQ port) | QuoteRequest accepted; RFQ session created |
| `RFQ_REJECTED` | WARN | session (RFQ port) | QuoteRequest rejected by pre-trade checks |
| `RFQ_QUOTE_RECEIVED` | INFO | session (RFQ port) | Dealer quote received and accepted |
| `RFQ_WINDOW_CLOSED` | INFO | rfq-engine | Quote collection window closed |
| `RFQ_EXECUTED` | INFO | rfq-engine | RFQ trade executed |
| `RFQ_EXPIRED` | INFO | rfq-engine | RFQ session expired with no trade |
| `RFQ_CANCELLED` | INFO | rfq-engine | RFQ session cancelled by requester |
| `STOP_TRIGGERED` | INFO | session | Stop order trigger condition met; stop price crossed last-trade price; synthetic re-entry `ExecType=New` enqueued to matching layer. Fields: `instId`, `orderId`, `clOrdId`, `stopPx`, `side` |
| `AUCTION_OPEN` | INFO | trading-scheduler | Auction collection phase started for instrument; order book frozen for continuous matching. Fields: `instId`, `auctionType` (`OPENING`, `INTRADAY`, `CLOSING`) |
| `AUCTION_UNCROSS` | INFO | trading-scheduler | Auction uncrossing completed; indicative equilibrium price executed. Fields: `instId`, `lastPx`, `fillCount` |
| `AUCTION_NO_CROSS` | INFO | trading-scheduler | Auction uncrossing completed with no executable volume; no fills produced. Fields: `instId` |
| `SEQUENCER_DISCONNECTED` | WARN | session | Session layer's connection to the sequencer was lost; orders are being rejected until reconnect completes. Fields: `shardId` |
| `SEQUENCER_RECONNECTED` | INFO | session | Session layer reconnected to sequencer; order submission resumed. Fields: `shardId` |
| `MATCHING_RECOVERED` | INFO | matching-coordinator | Matching layer completed snapshot load and command log replay; `RecoveryHealthIndicator` set to RECOVERED. Fields: `snapshotSeqNo`, `replayCount` |
| `SESSION_ACCEPTOR_OPEN` | INFO | session | FIX acceptor gate opened; session layer ready to accept client Logon requests after completing recovery. |
| `SNAPSHOT_WRITTEN` | INFO | snapshot-scheduler | Periodic snapshot completed for all instruments |
| `AUDIT_WATERMARK_ADVANCED` | DEBUG | audit-consumer | Audit watermark advanced to new position |
| `POOL_EXHAUSTED` | ERROR | metrics-reporter | OrderState pool exhausted (incremented on matching thread, logged by reporter) |
| `QUEUE_OVERFLOW` | WARN | metrics-reporter | Off-path outbound queue full; event dropped (incremented on matching thread, logged by reporter) |

### Rejection Code Catalogue (`rejCode` field)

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
| `POSITIVE_PRICE` | Price is not strictly positive (Rule P-4) |
| `GTD_EXPIRY` | GTD expiry time is in the past at time of submission (Rule T-4) |
| `AGGRESSIVENESS` | Order price exceeds the instrument's aggressiveness limit (Rule P-AGG-1) |
| `PEG_NOT_SUPPORTED` | Peg orders not supported for this instrument (Rule P-PEG-1) |
| `PEG_TYPE_INVALID` | Peg offset type not valid for this order (Rule P-PEG-2) |
| `PEG_OFFSET_TICK` | Peg offset is not a multiple of tick size (Rule P-PEG-3) |
| `PEG_TIF_INVALID` | TIF not permitted for peg orders (Rule P-PEG-4) |
| `MIN_FILL_QTY` | MinQty modifier exceeds order quantity (Rule Q-4) |
| `DISPLAY_QTY` | DisplayQty invalid for iceberg order (Rule Q-5; below `min-display-qty` or invalid combination) |

### Example Log Lines

```json
{"ts":1741132800123,"level":"INFO","thread":"session-FIRMABC","logger":"PreTradeValidator","event":"ORDER_NEW","msg":"Order accepted","session":"FIRMABC","instId":1,"orderId":100042,"clOrdId":"ORD-20260305-001","side":"BUY","orderType":"LIMIT","tif":"DAY","px":1230000,"qty":100}
{"ts":1741132800456,"level":"INFO","thread":"session-FIRMABC","logger":"ExecutionReportBuilder","event":"ORDER_FILL","msg":"Fill: 100 @ 123.00","session":"FIRMABC","instId":1,"orderId":100042,"execType":"FILL","lastPx":1230000,"lastQty":100,"cumQty":100,"leavesQty":0}
{"ts":1741132800789,"level":"WARN","thread":"session-FIRMXYZ","logger":"PreTradeValidator","event":"ORDER_REJECTED","msg":"Price outside tick size","session":"FIRMXYZ","instId":1,"clOrdId":"ORD-20260305-002","rejCode":"TICK_SIZE","reason":"Price 1230100 is not a multiple of tick size 500"}
{"ts":1741132801000,"level":"INFO","thread":"gtd-expiry-monitor","logger":"GtdExpiryMonitor","event":"ORDER_GTD_EXPIRED","msg":"GTD order expired","session":"FIRMABC","instId":1,"orderId":100043,"clOrdId":"ORD-20260305-003"}
{"ts":1741132900000,"level":"INFO","thread":"trading-scheduler","logger":"TradingScheduler","event":"MARKET_CLOSE","msg":"Market closed; cancel-all broadcast"}
```

### Thread Constraint -- No Logging on Matching Thread

The matching thread must not call any Log4j2 logging method. This is enforced architecturally: all structured events originate from off-hot-path threads only:

| Thread | Events logged |
|--------|---------------|
| Session threads | Pre-trade validation, order accept/reject, ExecutionReport delivery |
| GTD Expiry Monitor | GTD expiry events |
| Trading Scheduler | Market open/close, instrument state changes |
| Audit Consumer | Watermark advancement |
| RFQ engine thread | RFQ lifecycle events (open, quote received, executed, expired) |
| Snapshot Scheduler | Snapshot completion |
| MetricsReporter | Matching-thread anomalies (pool exhaustion, queue overflow) -- incremented as off-heap counters by the matching thread; read and logged by the reporter |

The matching thread updates off-heap counter slots only (no heap allocation, no Log4j2 calls). The `MetricsReporter` thread reads these slots at its reporting interval and emits the corresponding `POOL_EXHAUSTED` / `QUEUE_OVERFLOW` structured log entries.

### Log4j2 Configuration

- **Log4j2 async logger**: enabled via `-DLog4jContextSelector=org.apache.logging.log4j.core.async.AsyncLoggerContextSelector` JVM argument; the calling thread writes to Log4j2's internal LMAX Disruptor ring buffer; the background appender thread drains and writes to disk. Ring buffer size: 262,144 entries (configurable). On overflow, the calling thread blocks briefly (`BLOCK` wait strategy for session threads; `DISCARD` acceptable for non-critical threads).
- **JSON layout**: Log4j2 `JsonTemplateLayout` with a custom template (`log4j2-json-template.json` in classpath) that maps to the field schema above. All field names are fixed compile-time strings; no reflection.
- **Output**: rolling file appender rotating daily and at 100 MB; two separate log files -- `structured.log` (JSON events at INFO+) and `diagnostic.log` (unstructured DEBUG/TRACE for development). Retention controlled by `log4j2.xml`.
- **Configuration**: `log4j2.xml` in `market-app` resources; per-environment overrides via system properties.

## Data Flow

```mermaid
sequenceDiagram
    participant MT as Matching Thread
    participant OHC as Off-Heap Counters
    participant MR as MetricsReporter
    participant REG as MeterRegistry
    participant PROM as Prometheus Endpoint
    participant SD as StatsD

    MT->>OHC: increment counter (direct memory write)
    MR->>OHC: read all counter slots
    MR->>REG: update gauges and counters
    PROM->>REG: scrape metrics
    MR->>SD: push UDP datagrams
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Metrics disabled | No reporter thread, no off-heap slots, zero overhead | True zero-cost when not needed |
| Log ring buffer overflow (session thread) | Calling thread blocks briefly (BLOCK wait strategy) | Session threads can tolerate brief blocking; ensures no log loss |
| Log ring buffer overflow (non-critical thread) | Event discarded (DISCARD strategy) | Non-critical threads should not block |
| MetricsReporter encounters read error | Logs warning; continues at next interval | Reporter failure must not affect hot path |
| StatsD send failure | Logged; retried at next interval | UDP is fire-and-forget; transient failures are expected |

## Alert Rules

The following counters should trigger an immediate on-call page when non-zero in steady state (i.e., outside of controlled load tests or warm-up phases):

| Metric | Threshold | Rationale |
|--------|-----------|-----------|
| `queue.outbound.overflow` | > 0 | Any non-zero value indicates either a queue sizing bug (increase `market.session.outbound-queue-size`) or a persistently slow FIX client that is stressing the matching thread. The affected session is terminated on each occurrence; repeated overflows may indicate a misconfigured or malfunctioning participant. See architecture §4.1. |
| `queue.inbound.overflow.total` | > 0 for ≥ 3 consecutive reporting intervals | Sustained inbound overflow indicates the matching layer is undersized for the order flow rate. The 3-interval gate (default: 30 s at the 10 s reporting interval) avoids false positives during market-open bursts while catching genuine sustained saturation. |
| `pool.exhausted` | > 0 | `OrderState` pool exhaustion means the rejection path or pool size needs tuning; orders are being dropped. |
| `matching.snapshot.skips.total` | > `market.persistence.snapshot-max-consecutive-skips` | Consecutive snapshot skips indicate the background I/O thread cannot keep up with the snapshot interval; risk of unbounded recovery time. |
| `matching.standby.lag.sequences` | > `market.matching.ha.standby-lag-warn-threshold` (warn page) or > `market.matching.ha.standby-lag-critical-threshold` (immediate page) | Sustained standby lag in Topology B/C indicates the standby is falling behind the primary's command log. If lag exceeds one lease-TTL's worth of replay throughput, an unplanned failover may leave the new primary behind the old primary's last state. Not applicable in Topology A. |

## Open Questions

None

> Requirements: [requirements.md](requirements.md) | ADR: [../../system/decisions/006-observability.md](../../system/decisions/006-observability.md) | Implementation patterns: [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) S4 and S7
