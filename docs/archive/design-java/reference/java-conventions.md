# Java Conventions

> Java class names, package structure, data structure choices, and naming conventions for the Electronic Market project. See [../design/system/domain-model.md](../design/system/domain-model.md) for language-agnostic concept definitions.

---

## 1. Package and Module Naming

- Base package: `com.soliscode`
- Module naming convention: `market-{name}` (e.g. `market-api`, `market-session`)
- Class packages follow module: `com.soliscode.market.api`, `com.soliscode.market.session`, etc.

---

## 2. Module Structure and Class Locations

### market-api — Shared domain types and interfaces

| Class / Interface | Description |
|-------------------|-------------|
| `MatchingCommand` | Flyweight over a `DirectBuffer`; carries matching-critical fields |
| `MatchingEvent` | Flyweight over a `DirectBuffer`; carries fill/status fields |
| `OrderContext` | Plain Java record; holds all session-level fields |
| `MatchingEngine` | Interface: `submit(MatchingCommand) → List<MatchingEvent>` |
| `Transport<C,E>` | Interface: `send(C)` / `receive() → E` |
| `Codec<C,E>` | Interface: `encode(C, DirectBuffer)` / `decode(DirectBuffer) → E` |
| `Side` | Enum: `BUY`, `SELL` |
| `OrderType` | Enum: `LIMIT`, `MARKET`, `IOC`, `FOK`, `STOP`, `STOP_LIMIT` |
| `ExecType` | Enum: `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REJECTED`, `REPLACE`, `EXPIRED` |
| `SortedLongKeyMap<V>` | Allocation-free sorted map from `long` keys to values; backed by a pre-allocated parallel array pair (`long[]` keys, `V[]` values) with binary-search insert and `System.arraycopy` shift; O(log N) lookup, O(N) insert/remove (acceptable for N < ~500 active price levels), O(1) best-key access (`firstKey()`/`lastKey()`); cache-line-friendly sequential iteration for depth traversal; no heap allocation after construction; lives in `market-api` with no domain dependencies |
| `LeaseManager` | Interface: `tryAcquire() → long` / `heartbeat(token)` / `release(token)` / `isHeld() → boolean` / `currentFencingToken() → long`; fencing token is monotonically increasing across all acquisitions |

### market-transport — Transport and codec implementations

| Class | Description |
|-------|-------------|
| `InProcessTransport` | JCTools `MpscArrayQueue` (inbound) + per-session `SpscArrayQueue` (outbound); no codec |
| `SocketTransport` | NIO TCP client/server; length-prefixed byte frames; delegates to configured `Codec` |
| `HighPerfTransport` | Aeron IPC or UDP; delegates to configured `Codec`; text codec not supported |
| `SequencerLogTransport` | Chronicle Queue tailer used by the matching layer (primary and standby) to read `SequencedCommand` frames from the sequencer's log; Topology B/C only |
| `SbeCodec` | SBE-generated flyweight encoders/decoders over pre-allocated `DirectBuffer`s; zero allocation |
| `TextCodec` | Jackson-based key=value encoder; for development and debugging |

### market-session — FIX session layer

| Class | Description |
|-------|-------------|
| `MarketAcceptor` | QuickFIX/J `Application` implementation; owns QFJ session factory and acceptor socket |
| `SessionHandler` | Per-session QFJ callback handler; invoked by QFJ on each inbound FIX message |
| `FIXTranslator` | Translates `Message` → `MatchingCommand`; validates required fields; assigns `orderId`; invokes `PreTradeValidator` |
| `PreTradeValidator` | Applies business-rule pre-trade checks in the order defined in feature spec §4 |
| `LastTradePriceCache` | `LongHashMap<LastTradeEntry>` (keyed on `instrumentId`); each entry holds two venue-segmented price slots (`clobLastPx`, `rfqLastPx`) and a `lastUpdateSource` enum (`CLOB` or `RFQ`); CLOB fills update the CLOB slot, RFQ fills update the RFQ slot; `checkTriggers` reads only the CLOB slot; pre-trade price band checks read the most recently updated slot |
| `BestPriceCache` | `LongHashMap<BestPrices>` (keyed on `instrumentId`); updated from `PriceReference` events (templateId=3) |
| `MarketStateManager` | `AtomicBoolean` tracking whether the market is currently open |
| `GtdExpiryMonitor` | `PriorityQueue<(expireAt, orderId, sessionId)>`; dedicated low-priority thread; sends `Cancel` commands for expired GTD orders |
| `OrderContextStore` | Thread-safe map of `orderId → OrderContext`; also indexes `clOrdId → orderId`; in Topology B/C appended to Chronicle Queue log |
| `ExecutionReportBuilder` | Translates `MatchingEvent` → FIX `ExecutionReport`; looks up `OrderContext`; feeds `LastTradePriceCache` and `BestPriceCache` |
| `SessionDispatcher` | Routes encoded `MatchingCommand`s to the correct sequencer `Transport` endpoint by `instrumentId`; holds one `Transport` per sequencer shard, selected at startup from the instrument-to-shard config mapping; each sequencer is paired one-to-one with a logical matching engine |
| `SessionEventLogWatermark` | Reads/writes a durable watermark recording the last matching-layer event log position successfully processed by the session layer; analogous to `WatermarkStore` in the matching layer; updated after each event batch |
| `EventLogCatchUpReader` | On startup: reads the matching-layer event log from the last-known `SessionEventLogWatermark` position; passes each `MatchingEvent` to `ExecutionReportBuilder` for storage in the QFJ message store; advances the watermark to the current tail when complete |
| `QuiescenceMonitor` | Tracks command submission rate, active non-terminal `RfqSession` count, and per-session outbound queue depths; fires when all quiescence conditions are satisfied for `min-quiet-seconds`; handles `max-wait-seconds` timeout and `timeout-action` (`ALERT` or `FORCE`); exposes blocking conditions as metrics |
| `ReferencePriceStore` | Interface: `loadInto(LastTradePriceCache)` / `persist(LastTradePriceCache)`; implementations selected by `market.session.reference-price.store-type` |
| `FileReferencePriceStore` | Reads/writes reference prices to a CSV file at `market.session.reference-price.file-path`; one line per instrument: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis` |
| `JdbcReferencePriceStore` | Reads/writes reference prices to `market_reference_prices` table via `JdbcTemplate`; reuses existing `market.config.datasource.*` connection |

**orderId assignment:** upper 16 bits = `sessionId` (assigned at Logon); lower 48 bits = per-session monotonic counter.

**sessionId allocation and wrap-around:** `MarketAcceptor` maintains a global `AtomicInteger` counter. On each Logon, the low 16 bits of `getAndIncrement()` become the new `sessionId`. Value 0 is reserved (skipped). After 65,535 Logons the counter wraps; the allocator skips any value that is currently in use by an active session or present in the `PendingCancelAll` registry. This prevents sessionId collision with sessions that are still live or still draining cancel-on-disconnect events.

**instrumentId mapping:** symbols mapped to `int` IDs at startup from config. `FIXTranslator` looks up symbol from inbound FIX `Symbol` field.

### market-sequencer — Sequencer layer

| Class | Description |
|-------|-------------|
| `SequencerProcessor` | Single-threaded event loop per shard; drains inbound `MpscArrayQueue`; assigns sequence numbers; delegates to `SequencerLogWriter` |
| `SequencerLogWriter` | Appends `SequencedCommand` frames (8-byte sequence number header + original payload bytes verbatim) to Chronicle Queue; no-op in Topology A |
| `SequenceNumberStore` | Reads/writes last-assigned sequence number to a metadata file; read on restart to resume from the correct position |

### market-matching — Matching layer

| Class | Description |
|-------|-------------|
| `MatchingThreadPool` | Fixed-size pool; assigns each instrument to one thread: `instrumentId % poolSize` |
| `MdSbeInstrumentRouter` | Receives `SequencedCommand`s from `SequencerLogTransport`; strips the sequence header; routes the command payload to the owning thread's `InstrumentProcessor` |
| `InstrumentProcessor` | Runs on a single thread; owns all mutable state for one or more instruments; calls `OrderManager` then `MatchingEngine`; writes `BookChanged` events to `BookChangedLogWriter` (Topology B/C) or in-memory queue (Topology A) off the critical path |
| `BookChangedLogWriter` | Appends `BookChanged` events to the Chronicle Queue log co-located with the matching process (Topology B); no-op in Topology A; replaced by Aeron publication in Topology C |
| `OrderManager` | `LongHashMap<OrderState>` (keyed on `orderId`); pre-populated pool of `OrderState` objects sized by `market.matching.order-state-pool-size` (default = `market.pre-trade.max-resting-orders`); pool exhaustion policy configured by `market.matching.pool-exhaustion-policy` (`REJECT` \| `THROW`); tracks `sessionId → [orderId]` for cancel-on-disconnect; startup validates pool-size ≥ max-resting-orders |
| `ClobMatchingEngine` | First `MatchingEngine` implementation; bids: `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=`Long.MAX_VALUE - price`; asks: `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=price; tracks `sweepHighPx`/`sweepLowPx` during multi-level sweeps for stop trigger evaluation |
| `StopList` | Resting stop and stop-limit orders indexed by trigger price; `checkTriggers(highPx, lowPx)` called once per sweep — buy stops use `highPx`, sell stops use `lowPx`; activated stops re-submitted as `MatchingCommand`s to the sequencer on the same shard |
| `EventLogWriter` | Appends each outgoing `MatchingEvent` to Chronicle Queue; no-op in Topology A |
| `WatermarkStore` | Reads/writes a small metadata file with the last successfully processed sequencer-log position |
| `SnapshotWriter` | Periodically serialises `OrderBook` and `StopList` per instrument; records sequencer-log position in snapshot header |
| `SnapshotLoader` | On startup: scans snapshot directory, loads latest valid snapshot per instrument |
| `SequencerLogReplayer` | On startup: replays sequencer log from snapshot position via `SequencerLogTransport`; skips `seqNo ≤ last-applied` |
| `InMemoryLeaseManager` | `LeaseManager` for Topology A; `AtomicBoolean` + `AtomicLong` fencing token; no external service |
| `EtcdLeaseManager` | `LeaseManager` for Topology B/C; wraps `jetcd` `Client` and `Lease` API; uses etcd TTL lease and etcd revision number as fencing token |
| `LeaseHolder` | In Topology B/C: owns a `LeaseManager`; heartbeats on a background thread; exposes `isHeld()` and `currentFencingToken()` to `InstrumentProcessor` for gating event routing and synthetic command submission |

### market-rfq — RFQ engine

| Class | Description |
|-------|-------------|
| `RfqEngine` | Top-level; owns the `RfqCommandConsumer` loop; dispatches each command to an `RfqProcessor` keyed on `rfqId` |
| `RfqProcessor` | Per-RFQ state machine: OPEN → QUOTES_PRESENTED → NEGOTIATING → EXECUTED \| EXPIRED \| CANCELLED |
| `RfqRegistry` | `LongHashMap<RfqProcessor>` mapping `rfqId → RfqProcessor`; entries removed on terminal state |
| `QuoteWindowManager` | Holds the active `QuoteWindowStrategy`; timer deadlines recorded as absolute epoch timestamps; fires window-close signals via `RfqTimerCommandPublisher` |
| `PerQuoteExpiryMonitor` | `PriorityQueue<(validUntilEpochMs, quoteId, rfqId)>` on the same timer thread; fires `QUOTE_EXPIRED` synthetic commands via `RfqTimerCommandPublisher` |
| `RfqTimerCommandPublisher` | In primary role: submits synthetic `RfqCommand` frames (`WINDOW_EXPIRED`, `QUOTE_EXPIRED`) to the RFQ sequencer when a timer fires |
| `RfqTimerStateTracker` | In standby role: records timers as `FIRED_PENDING` when they fire; on lease acquisition submits all `FIRED_PENDING` timer commands before resuming log tailing |
| `RfqLeaseHolder` | In Topology B/C: owns a `LeaseManager` (lease key namespaced `market/rfq/lease/shard-N`); heartbeats on a background thread; exposes `isHeld()` and `currentFencingToken()` to `RfqEngine` |
| `RfqCommandConsumer` | `MpscArrayQueue` consumer from the session layer transport (or `SequencerLogTransport` in Topology B/C) |
| `RfqEventPublisher` | Sends `RfqEvent` messages back to session layer via per-session `SpscArrayQueue`; checks `isHeld()` before each write in Topology B/C |
| `QuoteCollector` | Per-RFQ quote set including per-dealer state; handles add, replace, withdraw, and pass |
| `QuoteSelector` | Applies the active `QuoteSelectionStrategy`; ranks `ACTIVE_TRADEABLE` quotes first |
| `AnonymizationFilter` | Applies the active `AnonymizationStrategy`; maintains `quoteId → dealerSessionId` for post-trade disclosure |
| `DealerRouter` | Resolves eligible dealers from per-instrument allowlist or global DEALER set |
| `RfqTradeReporter` | On `TRADE_EXECUTED`, emits `RfqTradeEvent` to market data transport and `LastTradePriceUpdate` to session layer |

### market-marketdata — Market data broadcast

| Class | Description |
|-------|-------------|
| `BookChangeConsumer` | Tails the `BookChanged` event stream via `BookChangedLogTransport`; updates `DepthCache`; triggers `SnapshotPublisher`; runs in both primary and standby roles |
| `BookChangedLogTransport` | Chronicle Queue tailer (Topology B) or Aeron subscriber (Topology C) used by `BookChangeConsumer` to receive `BookChanged` events; replaces the in-memory queue used in Topology A |
| `DepthCache` | `LongHashMap<DepthCache>` keyed on `instrumentId`; maintains top-N bid and ask levels (N = `market.market-data.depth`); kept current in both primary and standby roles |
| `MarketDataAcceptor` | Separate QFJ acceptor on port `market.market-data.port`; started only when the market data lease is held; manages subscriber sessions |
| `SubscriptionRegistry` | Tracks which instruments each subscriber session has requested; rebuilt organically on reconnect — not replicated between primary and standby |
| `SnapshotPublisher` | Sends `MarketDataSnapshotFullRefresh` (W) with up to `depth` bid and ask `NoMDEntries` groups to active subscribers; checks `isHeld()` before each write in Topology B/C |
| `MarketDataLeaseHolder` | In Topology B/C: owns a `LeaseManager` (lease key `market/marketdata/lease`); heartbeats on a background thread; exposes `isHeld()` to gate `MarketDataAcceptor` startup and `SnapshotPublisher` writes |
| `SnapshotEncoder` | Encodes `MarketDataSnapshotFullRefresh` body once per book change using the composed writer chain; writes into a pre-allocated encode buffer |
| `TimeSeriesSink` | Interface: `write(MarketDataPoint)` / `writeBatch(List<MarketDataPoint>)` / `flush()` / `close()`; implemented by database-specific sink modules |
| `MarketDataPoint` | Record: `instrumentId`, `timestampNanos`, depth arrays, optional field-group fields |
| `BatchingTimeSeriesSink` | Wraps any `TimeSeriesSink`; accumulates data points; flushes on count or time threshold |
| `SinkThread` | Dedicated thread draining the SPSC queue between market-data thread and `TimeSeriesSink`; delegates to `BatchingTimeSeriesSink` |

### market-sink-questdb — QuestDB time-series sink

| Class | Description |
|-------|-------------|
| `QuestDbTimeSeriesSink` | `TimeSeriesSink` implementation using QuestDB ILP (InfluxDB Line Protocol) client |
| `QuestDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="questdb")`; creates `QuestDbTimeSeriesSink` bean |

### market-sink-timescaledb — TimescaleDB time-series sink

| Class | Description |
|-------|-------------|
| `TimescaleDbTimeSeriesSink` | `TimeSeriesSink` implementation using JDBC batch inserts to a TimescaleDB hypertable |
| `TimescaleDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="timescaledb")`; creates `TimescaleDbTimeSeriesSink` bean |

### market-sink-influxdb — InfluxDB time-series sink

| Class | Description |
|-------|-------------|
| `InfluxDbTimeSeriesSink` | `TimeSeriesSink` implementation using InfluxDB v2 HTTP API with Line Protocol |
| `InfluxDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="influxdb")`; creates `InfluxDbTimeSeriesSink` bean |

### market-metrics-prometheus — Prometheus metrics export

| Class | Description |
|-------|-------------|
| `PrometheusMetricsAutoConfiguration` | `@Configuration` + `@ConditionalOnClass(PrometheusMeterRegistry.class)`; creates `PrometheusMeterRegistry` bean; serves metrics at `/actuator/prometheus` |

### market-metrics-statsd — StatsD metrics export

| Class | Description |
|-------|-------------|
| `StatsdMetricsAutoConfiguration` | `@Configuration` + `@ConditionalOnClass(StatsdMeterRegistry.class)`; creates `StatsdMeterRegistry` bean; pushes UDP datagrams at reporting interval |

### market-audit — Off-critical-path services

| Class | Description |
|-------|-------------|
| `AuditEventConsumer` | In Topology B/C: tails the matching-layer Chronicle Queue event log via one independent tailer per shard; in Topology A: drains an in-memory `SpscArrayQueue`; never blocks the matching thread |
| `AuditEventLogWatermark` | In Topology B/C: reads/writes a durable watermark per matching shard recording the last event log position successfully committed to the trade record; used to resume from the correct position on restart |
| `TradeRecordWriter` | Writes fill records (both sides) to a log file or output stream; async, off the matching thread |

### market-app — Spring Boot application (entry point and wiring)

| Class | Description |
|-------|-------------|
| `MarketApplication` | `@SpringBootApplication` entry point; sets active Spring profile from `market.topology` |
| `TopologyAConfiguration` | `@Configuration @Profile("topology-a")`; wires all layers with `InProcessTransport`; no codec |
| `TopologyBCConfiguration` | `@Configuration` for topology-b and topology-c; wires `SocketTransport`/`HighPerfTransport`, `DurableTransport`, `SbeCodec` |
| `MarketProperties` | Typed nested Java record; all `market.*` config; populated by `MarketConfigLoader` |
| `MarketConfigLoader` | Interface: `MarketProperties load()`; two implementations |
| `YamlMarketConfigLoader` | `@ConditionalOnProperty(name="market.config.source", havingValue="YAML", matchIfMissing=true)` |
| `JdbcMarketConfigLoader` | `@ConditionalOnProperty(name="market.config.source", havingValue="JDBC")`; uses `JdbcTemplate` |
| `MarketConfigRepository` | JDBC operations for the four config tables; not instantiated when source is YAML |
| `MetricsConfiguration` | Allocates Agrona `CountersManager`; does not create registry beans (those are provided by `market-metrics-*` modules) |
| `MetricsReporter` | `@Component`; `@Scheduled` driven by `market.metrics.reporting-interval-seconds`; not created when disabled |
| `SnapshotScheduler` | `@Component`; `@Scheduled` driven by `market.persistence.snapshot-interval-seconds`; conditional on persistence enabled |
| `TradingScheduler` | `@Component`; two `@Scheduled` cron tasks (open, close); not created when trading-hours not configured |
| `RecoveryHealthIndicator` | `@Component` implementing Spring Boot `HealthIndicator`; `DOWN` until recovery complete |
| `MarketConfigValidator` | `@Component`; validates all `MarketProperties` constraints at context refresh (width-bps ≥ 1, pool-size ≥ max-resting-orders, required paths present); fails startup with batch error report |

---

## 3. Data Structure Choices

| Purpose | Data Structure | Rationale |
|---------|---------------|-----------|
| Bid price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=`Long.MAX_VALUE - price` | Pre-allocated sorted array; O(1) best-price; allocation-free; cache-friendly depth traversal |
| Ask price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=price | Same structure; natural ascending key order = ascending ask price order |
| FIFO within price level | `ArrayDeque<OrderEntry>` | O(1) head/tail; no boxing |
| Order state by orderId | `LongHashMap<OrderState>` (Agrona) | Off-heap-friendly; no boxing; allocation-free after warmup |
| OrderContext by orderId | `HashMap<Long, OrderContext>` | Session-thread-only; standard JDK map sufficient |
| clOrdId → orderId index | `HashMap<String, Long>` | Session-thread-only |
| GTD expiry queue | `PriorityQueue<(expireAt, orderId, sessionId)>` sorted by `expireAt` | Efficient next-expiry lookup; GTD orders are rare |

---

## 4. SBE Field Values

| Field | Values |
|-------|--------|
| `MatchingCommand.templateId` | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll |
| `MatchingCommand.orderType` | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit |
| `MatchingCommand.side` | 0=Buy, 1=Sell |
| `MatchingEvent.templateId` | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference (session SPSC) |
| `MatchingEvent.execType` | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired |

SBE schema lives in `market-transport/src/main/resources/`. Generated sources land in `market-transport/target/generated-sources/`.
