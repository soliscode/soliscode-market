# Feature 010 — Observability and Metrics: Design

## Summary

Observability is implemented through two independent subsystems:

1. **Off-heap metrics counters** — counters and gauges updated on the hot path (matching thread, session threads) with no heap allocation; read and exported by a dedicated background `MetricsReporter` thread.
2. **Structured async logging** — one JSON log line per significant business event; written by session and off-path threads only; never written on the matching thread; flushed to disk by a background `AsyncAppender` thread.

## Structured Log Format

### Encoding

JSON Lines: one JSON object per line, UTF-8 encoded. Each log entry is a complete, self-describing JSON object terminated by `\n`. This format is directly ingestible by ELK, Loki, Datadog, and any log aggregator that supports JSON-formatted records.

### Common Fields (present on every log entry)

| Field | Type | Description |
|-------|------|-------------|
| `ts` | long | Wall-clock timestamp, epoch milliseconds UTC |
| `level` | string | Log level: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR` |
| `thread` | string | Thread name (e.g. `session-FIRM1`, `matching-0`, `gtd-expiry-monitor`) |
| `logger` | string | Abbreviated class name (e.g. `PreTradeValidator`, `AuditEventConsumer`) |
| `event` | string | Event type token (see event catalogue below); absent on unstructured diagnostic entries |
| `msg` | string | Human-readable message; suitable for reading directly without parsing other fields |

### Business Event Fields (present on structured events; absent when not applicable)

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
| `px` | long | Price, fixed-point × 10,000 (e.g. `1230000` = 123.00) |
| `stopPx` | long | Stop trigger price, fixed-point × 10,000; absent for non-stop orders |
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

### Example Log Lines

```json
{"ts":1741132800123,"level":"INFO","thread":"session-FIRMABC","logger":"PreTradeValidator","event":"ORDER_NEW","msg":"Order accepted","session":"FIRMABC","instId":1,"orderId":100042,"clOrdId":"ORD-20260305-001","side":"BUY","orderType":"LIMIT","tif":"DAY","px":1230000,"qty":100}
{"ts":1741132800456,"level":"INFO","thread":"session-FIRMABC","logger":"ExecutionReportBuilder","event":"ORDER_FILL","msg":"Fill: 100 @ 123.00","session":"FIRMABC","instId":1,"orderId":100042,"execType":"FILL","lastPx":1230000,"lastQty":100,"cumQty":100,"leavesQty":0}
{"ts":1741132800789,"level":"WARN","thread":"session-FIRMXYZ","logger":"PreTradeValidator","event":"ORDER_REJECTED","msg":"Price outside tick size","session":"FIRMXYZ","instId":1,"clOrdId":"ORD-20260305-002","rejCode":"TICK_SIZE","reason":"Price 1230100 is not a multiple of tick size 500"}
{"ts":1741132801000,"level":"INFO","thread":"gtd-expiry-monitor","logger":"GtdExpiryMonitor","event":"ORDER_GTD_EXPIRED","msg":"GTD order expired","session":"FIRMABC","instId":1,"orderId":100043,"clOrdId":"ORD-20260305-003"}
{"ts":1741132900000,"level":"INFO","thread":"trading-scheduler","logger":"TradingScheduler","event":"MARKET_CLOSE","msg":"Market closed; cancel-all broadcast"}
```

## Thread Constraint — No Logging on Matching Thread

The matching thread must not call any Log4j2 logging method. This is enforced architecturally: all structured events originate from off-hot-path threads only:

| Thread | Events logged |
|--------|---------------|
| Session threads | Pre-trade validation, order accept/reject, ExecutionReport delivery |
| GTD Expiry Monitor | GTD expiry events |
| Trading Scheduler | Market open/close, instrument state changes |
| Audit Consumer | Watermark advancement |
| RFQ engine thread | RFQ lifecycle events (open, quote received, executed, expired) |
| Snapshot Scheduler | Snapshot completion |
| MetricsReporter | Matching-thread anomalies (pool exhaustion, queue overflow) — incremented as off-heap counters by the matching thread; read and logged by the reporter |

The matching thread updates off-heap counter slots only (no heap allocation, no Log4j2 calls). The `MetricsReporter` thread reads these slots at its reporting interval and emits the corresponding `POOL_EXHAUSTED` / `QUEUE_OVERFLOW` structured log entries.

## Implementation

- **Log4j2 async logger**: enabled via `-DLog4jContextSelector=org.apache.logging.log4j.core.async.AsyncLoggerContextSelector` JVM argument; the calling thread writes to Log4j2's internal LMAX Disruptor ring buffer; the background appender thread drains and writes to disk. Ring buffer size: 262,144 entries (configurable). On overflow, the calling thread blocks briefly (`BLOCK` wait strategy for session threads; `DISCARD` acceptable for non-critical threads).
- **JSON layout**: Log4j2 `JsonTemplateLayout` with a custom template (`log4j2-json-template.json` in classpath) that maps to the field schema above. All field names are fixed compile-time strings; no reflection.
- **Output**: rolling file appender rotating daily and at 100 MB; two separate log files — `structured.log` (JSON events at INFO+) and `diagnostic.log` (unstructured DEBUG/TRACE for development). Retention controlled by `log4j2.xml`.
- **Configuration**: `log4j2.xml` in `market-app` resources; per-environment overrides via system properties.

> Requirements: [requirements.md](requirements.md) | ADR: [../../system/decisions/006-observability.md](../../system/decisions/006-observability.md) | Implementation patterns: [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) §4 and §7
