# Electronic Market — Interface Catalog

> Cross-module contracts. The single source of truth for interfaces shared between modules. Code generation agents use this to ensure independently built modules integrate correctly.

---

## 1. Interface Summary

| Interface | Providing Module | Consuming Module(s) | Description |
|-----------|-----------------|---------------------|-------------|
| `Transport<C,E>` | `market-api` | `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-transport`, `market-app` | Generic interface for all inter-layer communication |
| `Codec<C,E>` | `market-api` | `market-transport`, `market-app` | Interface for encoding/decoding commands and events to/from wire format |
| `MatchingEngine` | `market-api` | `market-matching` | Interface for pluggable matching engine implementations |
| `LeaseManager` | `market-api` | `market-matching`, `market-rfq`, `market-marketdata` | Interface for distributed lease acquisition and heartbeating |
| `QuoteWindowStrategy` | `market-api` | `market-rfq` | Pluggable strategy governing when the RFQ quote window closes |
| `QuoteSelectionStrategy` | `market-api` | `market-rfq` | Pluggable strategy for ranking collected quotes |
| `AnonymizationStrategy` | `market-api` | `market-rfq` | Pluggable strategy for anonymizing dealer identities in quote presentations |
| `TimeSeriesSink` | `market-marketdata` | `market-sink-questdb`, `market-sink-timescaledb`, `market-sink-influxdb` | Interface for writing market data points to a time-series database |
| `ReferencePriceStore` | `market-session` | `market-session` (implementations: `FileReferencePriceStore`, `JdbcReferencePriceStore`) | Interface for persisting and loading per-instrument last-trade reference prices |
| `MarketConfigLoader` | `market-app` | `market-app` (implementations: `YamlMarketConfigLoader`, `JdbcMarketConfigLoader`) | Interface for loading `MarketProperties` from YAML or JDBC |
| `InProcessTransport` | `market-transport` | `market-app` | In-process queue-based transport for Topology A |
| `SocketTransport` | `market-transport` | `market-app` | NIO TCP transport with length-prefixed frames |
| `HighPerfTransport` | `market-transport` | `market-app` | Aeron IPC/UDP transport for Topology C |
| `SequencerLogTransport` | `market-transport` | `market-matching`, `market-rfq` | Chronicle Queue tailer for reading sequenced commands from the sequencer log |
| `BookChangedLogTransport` | `market-transport` | `market-marketdata` | Chronicle Queue tailer or Aeron subscriber for reading `BookChanged` events |
| `SbeCodec` | `market-transport` | `market-app` | Zero-allocation SBE binary codec |
| `TextCodec` | `market-transport` | `market-app` | Human-readable pipe-delimited codec for debugging |
| FIX 4.4 Order Entry (Port A) | `market-session` | External FIX clients | FIX acceptor for order entry messages |
| FIX 4.4 Market Data (Port B) | `market-marketdata` | External FIX clients | FIX acceptor for market data subscriptions |
| FIX 4.4 Drop Copy (Port C) | `market-session` | External FIX clients | FIX acceptor for post-trade fill reports |
| FIX 4.4 RFQ (Dedicated Port) | `market-session` | External FIX clients | FIX acceptor for RFQ lifecycle messages |

## 2. Interface Definitions

### Transport\<C,E\>

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit`, `market-transport` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Implementation-dependent; callers must not assume thread-safety unless the specific implementation guarantees it |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `send` | `C command` | `boolean` | none | Enqueues a command for delivery; returns `false` if the transport queue is full (backpressure signal) |
| `receive` | none | `E` | none | Polls for the next available event; returns `null` if no event is available |

#### Contract Rules

- `send()` must be non-blocking; returns immediately with a boolean success indicator
- Callers must not retain references to the returned event object beyond the current processing cycle (flyweight reuse)
- `InProcessTransport` passes object references directly (no encoding); `SocketTransport` and `HighPerfTransport` delegate to a configured `Codec`
- In Topology A, `Transport<MatchingCommand, MatchingEvent>` uses MPSC inbound and per-session SPSC outbound queues with no codec
- The concrete transport and codec are selected by topology configuration and wired in `market-app`

### Codec\<C,E\>

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-transport`, `market-app` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Implementations must be safe for single-thread access per encoder/decoder instance; not required to be thread-safe across threads |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `encode` | `C command, DirectBuffer buffer` | `int` | none | Encodes a command into the buffer; returns the number of bytes written |
| `decode` | `DirectBuffer buffer` | `E` | none | Decodes an event from the buffer; returns a flyweight view over the buffer data |

#### Contract Rules

- `SbeCodec` must not allocate heap objects during encode or decode (zero-allocation requirement for hot path)
- `TextCodec` may allocate; intended for development and debugging only
- Codec and transport are independently configurable (T-10)
- `TextCodec` covers `MatchingCommand`, `MatchingEvent`, `BookChanged`, and `PriceReference` only; `RfqCommand` and `RfqEvent` are not supported by `TextCodec`

### MatchingEngine

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-matching` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Must be called from the owning `InstrumentProcessor` thread only; not thread-safe |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `submit` | `MatchingCommand command` | `List<MatchingEvent>` | `IllegalStateException` | Applies the command to the order book; returns a list of resulting events (fills, status changes); throws if post-condition check detects a crossed book |

#### Contract Rules

- The result list is a pre-allocated reusable field; cleared on entry, populated during the sweep; callers must consume results before the next `submit()` call
- Must not allocate heap objects per order on the matching thread
- After every `submit()` call, the engine verifies the book is not crossed; throws `IllegalStateException` immediately if violated
- Single-threaded access guaranteed by `InstrumentProcessor`; no locking needed

### LeaseManager

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-matching`, `market-rfq`, `market-marketdata` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | `tryAcquire()` and `release()` may block briefly for network I/O (etcd); `isHeld()` and `currentFencingToken()` are non-blocking reads |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `tryAcquire` | none | `long` | none | Attempts to acquire the lease; returns a fencing token on success, or -1 on failure |
| `heartbeat` | `long token` | `void` | none | Renews the lease TTL; must be called periodically to prevent expiry |
| `release` | `long token` | `void` | none | Explicitly releases the lease |
| `isHeld` | none | `boolean` | none | Returns whether this instance currently holds the lease |
| `currentFencingToken` | none | `long` | none | Returns the current fencing token; monotonically increasing across all acquisitions |

#### Contract Rules

- Fencing token is monotonically increasing across all acquisitions; downstream consumers use it to reject stale writes from a demoted primary
- `InMemoryLeaseManager` (Topology A) uses `AtomicBoolean` + `AtomicLong`; no external service
- `EtcdLeaseManager` (Topology B/C) wraps `jetcd` `Client` and `Lease` API; uses etcd TTL lease and etcd revision as fencing token

### QuoteWindowStrategy

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-rfq` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the RFQ consumer thread; must not block |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `shouldClose` | `RfqSession session` | `boolean` | none | Evaluates whether the quote window should close for the given RFQ session |

#### Contract Rules

- Implementations: `TimerWindowStrategy`, `MinDealerWindowStrategy`, `RequesterControlledStrategy`, `FirstResponseStrategy`
- Must not allocate heap objects per invocation
- Timer-based strategies record deadlines as absolute epoch timestamps and fire via `RfqTimerCommandPublisher`

### QuoteSelectionStrategy

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-rfq` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the RFQ consumer thread; must not block |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `rank` | `List<Quote> quotes` | `List<Quote>` | none | Ranks the collected quotes; returns them in selection order (best first); ranks `ACTIVE_TRADEABLE` quotes first |

#### Contract Rules

- Implementations: `BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy`
- Must not modify the input list; returns a new ordered view

### AnonymizationStrategy

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-api` |
| **Consuming module(s)** | `market-rfq` |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the RFQ consumer thread; must not block |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `anonymize` | `long dealerSessionId, long quoteId` | `long` | none | Returns the anonymized identifier to use in place of the dealer session identity; behaviour depends on strategy |

#### Contract Rules

- `FullDisclosureStrategy`: returns the real `dealerSessionId` (no anonymization)
- `AnonymousStrategy`: returns the `quoteId` as an opaque substitute
- `PostTradeDisclosureStrategy`: returns the `quoteId` pre-trade; real dealer identity disclosed after execution
- `AnonymizationFilter` maintains a `quoteId` to `dealerSessionId` mapping (Agrona `LongHashMap`) for post-trade disclosure

### TimeSeriesSink

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-marketdata` |
| **Consuming module(s)** | `market-sink-questdb`, `market-sink-timescaledb`, `market-sink-influxdb` |
| **Package** | `com.soliscode.market.marketdata` |
| **Threading** | Called on the dedicated `SinkThread`; single-thread access only |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `write` | `MarketDataPoint point` | `void` | none | Writes a single market data point to the time-series database |
| `writeBatch` | `List<MarketDataPoint> points` | `void` | none | Writes a batch of market data points |
| `flush` | none | `void` | none | Flushes any buffered data to the underlying store |
| `close` | none | `void` | none | Releases resources and closes the connection |

#### Contract Rules

- Implementations must handle connection failures gracefully and attempt reconnection
- `BatchingTimeSeriesSink` wraps any `TimeSeriesSink` and accumulates data points, flushing on count or time threshold
- The `SinkThread` drains an SPSC queue between the market-data thread and the sink

### SequencerLogTransport

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-transport` |
| **Consuming module(s)** | `market-matching`, `market-rfq` |
| **Package** | `com.soliscode.market.transport` |
| **Threading** | Each consumer (primary matching, standby matching, RFQ engine) instantiates its own independent tailer; single-thread access per tailer |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `receive` | none | `SequencedCommand` | none | Polls the next sequenced command from the Chronicle Queue log; returns `null` if no new command is available |

#### Contract Rules

- The sequencer is the sole writer of the durable command log (T-14)
- Both primary and standby matching processes tail the same log independently
- The sequencer does not inspect command payloads; bytes are copied verbatim into the log frame
- In Topology A, this transport is not used; `InProcessTransport` passes command references directly
- Consumers must track their last-processed sequence number and skip already-applied commands on restart

### BookChangedLogTransport

| Attribute | Value |
|-----------|-------|
| **Providing module** | `market-transport` |
| **Consuming module(s)** | `market-marketdata` |
| **Package** | `com.soliscode.market.transport` |
| **Threading** | Single-thread access on the `BookChangeConsumer` thread |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `receive` | none | `BookChanged` | none | Polls the next `BookChanged` event; Chronicle Queue tailer in Topology B, Aeron subscriber in Topology C |

#### Contract Rules

- In Topology A, `BookChanged` events are delivered via in-memory off-critical-path `SpscArrayQueue` instead of this transport
- Buffer ownership: the matching thread claims a pre-allocated `DirectBuffer` from a per-instrument pool, writes the depth snapshot, and enqueues the reference; `BookChangeConsumer` releases the buffer back to the pool after reading

## 3. Callback / Listener Interfaces

### MatchingEvent Dispatch (Session Layer Inbound)

| Attribute | Value |
|-----------|-------|
| **Defined in** | `market-api` |
| **Implemented by** | `market-session` (`ExecutionReportBuilder`) |
| **Invoked by** | `market-matching` (via per-session SPSC queue) |
| **Threading** | Written on the matching thread; read on the owning session thread. The session thread polls the SPSC queue and processes events. |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| (SPSC queue poll) | `MatchingEvent event` | `void` | Session thread dequeues each `MatchingEvent`, looks up `OrderContext`, and builds a FIX `ExecutionReport` |

### RfqEvent Dispatch (Session Layer Inbound)

| Attribute | Value |
|-----------|-------|
| **Defined in** | `market-api` |
| **Implemented by** | `market-session` (RFQ session handler) |
| **Invoked by** | `market-rfq` (`RfqEventPublisher` via per-session SPSC queue) |
| **Threading** | Written on the RFQ consumer thread; read on the owning session thread |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| (SPSC queue poll) | `RfqEvent event` | `void` | Session thread dequeues each `RfqEvent` and translates it to the appropriate FIX message (`QuoteStatusReport`, `ExecutionReport`, etc.) |

### BookChanged Dispatch (Market Data Inbound)

| Attribute | Value |
|-----------|-------|
| **Defined in** | `market-api` |
| **Implemented by** | `market-marketdata` (`BookChangeConsumer`) |
| **Invoked by** | `market-matching` (via off-critical-path queue or Chronicle Queue log) |
| **Threading** | Written on the matching thread (off critical path); read on the `BookChangeConsumer` thread. Must not block the matching thread. |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| (queue poll / log tail) | `BookChanged event` | `void` | `BookChangeConsumer` reads the event, updates `DepthCache`, and triggers `SnapshotPublisher` to send `MarketDataSnapshotFullRefresh` to subscribers |

### PriceReference Dispatch (Session Layer Inbound)

| Attribute | Value |
|-----------|-------|
| **Defined in** | `market-api` |
| **Implemented by** | `market-session` (`BestPriceCache`) |
| **Invoked by** | `market-matching` (via per-session SPSC queue, same channel as `MatchingEvent`) |
| **Threading** | Written on the matching thread; read on the owning session thread |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| (SPSC queue poll) | `PriceReference event` | `void` | Session thread dequeues the event and updates `BestPriceCache` with the latest best bid and best ask for the instrument; used by `PreTradeValidator` for `BEST_OPPOSITE` price band checks |

### Audit Event Dispatch

| Attribute | Value |
|-----------|-------|
| **Defined in** | `market-api` |
| **Implemented by** | `market-audit` (`AuditEventConsumer`) |
| **Invoked by** | `market-matching` (via off-critical-path queue or Chronicle Queue event log) |
| **Threading** | Written on the matching thread; read on the `AuditEventConsumer` thread. Must never block the matching thread. |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| (queue poll / log tail) | `MatchingEvent event` | `void` | `AuditEventConsumer` reads fill events and writes trade records via `TradeRecordWriter`; advances `AuditEventLogWatermark` after each commit |

## 4. Shared Data Types

| Type | Kind | Defined In | Used By | Description |
|------|------|-----------|---------|-------------|
| `MatchingCommand` | Flyweight (DirectBuffer) | `market-api` | `market-session`, `market-sequencer`, `market-matching`, `market-rfq`, `market-transport` | Minimal command message (~144 bytes SBE) carrying only matching-critical fields |
| `MatchingEvent` | Flyweight (DirectBuffer) | `market-api` | `market-matching`, `market-session`, `market-audit`, `market-transport` | Event message (~44 bytes SBE) carrying fill/status fields |
| `RfqCommand` | Flyweight (DirectBuffer) | `market-api` | `market-session`, `market-rfq`, `market-transport` | Command message (72 bytes SBE) for the RFQ engine |
| `RfqEvent` | Flyweight (DirectBuffer) | `market-api` | `market-rfq`, `market-session`, `market-transport` | Event message (48 bytes SBE) from the RFQ engine to session layer |
| `BookChanged` | Flyweight (DirectBuffer) | `market-api` | `market-matching`, `market-marketdata`, `market-transport` | Variable-size depth snapshot event (8 + depth x 32 bytes max) |
| `PriceReference` | Flyweight (DirectBuffer) | `market-api` | `market-matching`, `market-session`, `market-transport` | Best bid/ask change notification (24 bytes) for session price-band validation |
| `OrderContext` | Record | `market-api` | `market-session` | Holds all session-level fields (clOrdId, account, symbol, etc.) not sent to matching layer |
| `Side` | Enum | `market-api` | `market-session`, `market-matching`, `market-rfq`, `market-marketdata` | `BUY`, `SELL` (matching layer); `BUY`, `SELL`, `TWO_WAY` (RFQ layer) |
| `OrderType` | Enum | `market-api` | `market-session`, `market-matching` | `LIMIT`, `MARKET`, `IOC`, `FOK`, `STOP`, `STOP_LIMIT` |
| `ExecType` | Enum | `market-api` | `market-session`, `market-matching`, `market-audit` | `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REJECTED`, `REPLACE`, `EXPIRED` |
| `TimeInForce` | Enum | `market-api` | `market-session` | `DAY`, `GTC`, `IOC`, `FOK`, `GTD` |
| `TradingState` | Enum | `market-api` | `market-matching`, `market-session` | `CLOSED`, `PRE_OPEN`, `OPENING_AUCTION`, `CONTINUOUS`, `INTRADAY_AUCTION`, `PRE_CLOSE`, `CLOSING_AUCTION`, `POST_CLOSE`, `HALTED`, `SUSPENDED` |
| `MarketDataPoint` | Record | `market-marketdata` | `market-marketdata`, `market-sink-*` | Instrument identity, timestamp, depth arrays for time-series persistence |
| `SortedLongKeyMap<V>` | Data structure | `market-api` | `market-matching` | Allocation-free sorted map from long keys to values; backed by pre-allocated parallel arrays with binary search |
| `MarketProperties` | Record | `market-app` | `market-app`, all modules (via injection) | Typed nested Java record holding all `market.*` configuration |
| Price | Value (long) | `market-api` | All modules | Signed 64-bit integer fixed-point (price × 10⁹); e.g. $1.23 = 1,230,000,000 |
| Order identity | Value (long) | `market-api` | All modules | Upper 16 bits = session identity, lower 48 bits = per-session counter |
| Session identity | Value (int) | `market-api` | All modules | Unsigned 16-bit integer assigned at logon |
| Instrument identity | Value (int) | `market-api` | All modules | Signed 32-bit integer mapped from symbol at startup |
| Account identity | Value (int) | `market-api` | `market-session`, `market-matching` | Signed 32-bit integer mapped from FIX Account string; 0 = no account |

## 5. Dependency Matrix

| Module | Provides | Consumes |
|--------|----------|----------|
| `market-api` | `Transport<C,E>`, `Codec<C,E>`, `MatchingEngine`, `LeaseManager`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy`, all shared data types and enums | (none) |
| `market-transport` | `InProcessTransport`, `SocketTransport`, `HighPerfTransport`, `SequencerLogTransport`, `BookChangedLogTransport`, `SbeCodec`, `TextCodec` | `Transport<C,E>`, `Codec<C,E>` |
| `market-session` | FIX 4.4 Order Entry (Port A), FIX 4.4 RFQ (Dedicated Port), FIX 4.4 Drop Copy (Port C), `ReferencePriceStore` | `Transport<MatchingCommand, MatchingEvent>`, `MatchingEvent`, `PriceReference`, `RfqEvent` |
| `market-sequencer` | `SequencedCommand` log, sequence number assignment | Inbound MPSC queue (from session layer), `Transport<C,E>`, `SequencerLogTransport` |
| `market-matching` | `MatchingEngine` (impl: `ClobMatchingEngine`), `MatchingEvent` producer, `BookChanged` producer, `PriceReference` producer | `SequencerLogTransport`, `LeaseManager` |
| `market-rfq` | `RfqEngine`, `RfqEvent` producer, `RfqTradeEvent` producer | `Transport<RfqCommand, RfqEvent>`, `SequencerLogTransport`, `LeaseManager`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy` |
| `market-marketdata` | FIX 4.4 Market Data (Port B), `TimeSeriesSink` | `BookChangedLogTransport`, `LeaseManager` |
| `market-audit` | Fill record output, async logging bridge | Chronicle Queue event log (matching layer), in-memory `SpscArrayQueue` (Topology A) |
| `market-sink-questdb` | `QuestDbTimeSeriesSink` | `TimeSeriesSink` |
| `market-sink-timescaledb` | `TimescaleDbTimeSeriesSink` | `TimeSeriesSink` |
| `market-sink-influxdb` | `InfluxDbTimeSeriesSink` | `TimeSeriesSink` |
| `market-app` | Spring Boot entry point, topology wiring, configuration loading, health/metrics endpoints | All module beans, `Transport` implementations, `Codec` implementations, `MarketConfigLoader` |
