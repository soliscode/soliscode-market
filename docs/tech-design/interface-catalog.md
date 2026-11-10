# Electronic Market — Interface Catalog

> Cross-module contracts. The single source of truth for interfaces shared between modules. Code generation agents use this to ensure independently built modules integrate correctly.

---

## 1. Interface Summary

| Interface | Providing Module | Consuming Module(s) | Description |
|-----------|-----------------|---------------------|-------------|
| `Transport<C,E>` | market-api | market-session, market-sequencer, market-matching, market-rfq, market-marketdata, market-audit | Inter-layer communication abstraction: send commands, poll events |
| `Codec<C,E>` | market-api | market-transport | Encoding/decoding of commands and events to/from byte buffers |
| `MatchingEngine` | market-api | market-matching | Pluggable order matching algorithm (CLOB, etc.) |
| `LeaseManager` | market-api | market-matching, market-rfq, market-marketdata | Active-passive lease acquisition and heartbeat for Topology B/C |
| `QuoteWindowStrategy` | market-api | market-rfq | Determines when an RFQ quote collection window closes |
| `QuoteSelectionStrategy` | market-api | market-rfq | Ranks collected quotes for presentation to the requester |
| `RfqDisclosure` | market-api | market-rfq, market-app | Enum: an RFQ's disclosure model, which messages name the other side (T-0313) |
| `PreTradeValidator` | market-session | market-session | Business-rule pre-trade checks applied before command encoding |
| `ReferencePriceStore` | market-session | market-session | Persistence interface for last-trade reference prices across restarts |
| `MarketConfigLoader` | market-app | market-app | Loads the per-subsystem `*Properties` records (T-0145) from YAML or JDBC at startup |
| `TimeSeriesSink` | market-marketdata | market-sink-questdb, market-sink-timescaledb, market-sink-influxdb | Writes market data points to a time-series database |

## 2. Interface Definitions

### Transport\<C, E\>

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-session, market-sequencer, market-matching, market-rfq, market-marketdata, market-audit |
| **Package** | `com.soliscode.market.api` |
| **Threading** | `send()` called on the sender's thread; `receive()` called on the consumer's thread |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `send` | `C command` | `void` | none | Sends a command to the downstream consumer. Must be non-blocking on the hot path (in-process and high-perf implementations). May block briefly for socket transport under back-pressure. |
| `receive` | (none) | `E` or `null` | none | Non-blocking poll for the next event. Returns null if no event is available. Callers spin or yield on null. |

#### Contract Rules

- Every boundary between layers is crossed exclusively through a `Transport` instance or the sequencer log
- `InProcessTransport` passes object references directly -- no serialisation, no copying, no encoding; suitable only when all layers share one process
- Multi-process topologies require a `Codec` to encode/decode messages
- Business logic has no direct dependency on the transport implementation; all injection happens in `market-app`
- Inbound MPSC transport: written by multiple session threads, read by one matching thread
- Per-session SPSC outbound transport: written by one matching thread, read by one session thread

---

### Codec\<C, E\>

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-transport |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the transport thread performing the encode/decode |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `encode` | `C command, DirectBuffer buffer` | `void` | none | Encodes the command into the provided pre-allocated buffer. Must be allocation-free for `SbeCodec`; allocation acceptable for `TextCodec` (dev only). |
| `decode` | `DirectBuffer buffer` | `E` | none | Decodes the buffer into an event object. `SbeCodec` returns a flyweight over the buffer (no allocation). `TextCodec` parses key=value pairs (allocation acceptable). |

#### Contract Rules

- Encoding is a separate concern from transport; codec and transport are independently configurable (T-10)
- Two codec implementations: binary (zero-copy, allocation-free, production default) and human-readable (for debugging and development) (T-11)
- In the single-process topology no codec is used; in-process transport passes object references directly (T-12)
- `TextCodec` covers `MatchingCommand`, `MatchingEvent`, `BookChanged`, and `PriceReference` only; `RfqCommand` and `RfqEvent` are not supported by `TextCodec`

---

### MatchingEngine

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-matching (implemented by `ClobMatchingEngine`) |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Must be called from the owning `InstrumentProcessor` thread -- single-threaded access only |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `submit` | `MatchingCommand command` | `List<MatchingEvent>` | `IllegalStateException` | Processes a command against the order book. Returns a pre-allocated reusable list of events (cleared on entry, populated during the sweep). Throws `IllegalStateException` immediately if the book is crossed after the operation. |

#### Contract Rules

- No heap allocation per order on the matching thread (pool pre-allocated at startup)
- The result list is a pre-allocated reusable field; cleared on entry, added to during the sweep
- After every `submit()` call, the engine verifies the book is not crossed
- Callers must not hold references to returned events beyond the current processing cycle (the list is reused on the next call)

---

### LeaseManager

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-matching (`InMemoryLeaseManager`, `EtcdLeaseManager`, `LeaseHolder`), market-rfq (`RfqLeaseHolder`), market-marketdata (`MarketDataLeaseHolder`) |
| **Package** | `com.soliscode.market.api` |
| **Threading** | `tryAcquire`, `heartbeat`, `release` called from a background heartbeat thread; `isHeld` and `currentFencingToken` called from the processing thread |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `tryAcquire` | (none) | `long` | none | Attempts to acquire the lease. Returns a fencing token on success, or a sentinel value on failure. |
| `heartbeat` | `long token` | `void` | none | Heartbeats the lease identified by the given fencing token. |
| `release` | `long token` | `void` | none | Releases the lease identified by the given fencing token. |
| `isHeld` | (none) | `boolean` | none | Returns whether this instance currently holds the lease. |
| `currentFencingToken` | (none) | `long` | none | Returns the current fencing token. Monotonically increasing across all acquisitions. |

#### Contract Rules

- Fencing token is monotonically increasing across all acquisitions
- `InMemoryLeaseManager` uses `AtomicBoolean` + `AtomicLong`; no external service (Topology A)
- `EtcdLeaseManager` wraps `jetcd` Client and Lease API; uses etcd TTL lease and etcd revision number as fencing token (Topology B/C)
- In Topology B/C, standby processes continuously tail the sequencer log; handoff is coordinated by the lease and does not require sequencer participation (T-15)
- On lease acquisition, synthetic commands are submitted for any stops still in `TRIGGERED_PENDING` state; duplicates are rejected idempotently by the `OrderManager` state machine

---

### QuoteWindowStrategy

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-rfq (`QuoteWindowManager`) |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the RFQ consumer thread -- single-threaded access |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| *(strategy-specific)* | *(strategy-specific)* | *(strategy-specific)* | none | Determines when the quote collection window for an RFQ should close. Implementations define the closing trigger (timer, min dealer count, requester signal, first response). |

#### Contract Rules

- Configured at startup; the active strategy applies to all RFQ sessions
- Four implementations: `TimerWindowStrategy`, `MinDealerWindowStrategy`, `RequesterControlledStrategy`, `FirstResponseStrategy`
- Timer-based strategies use a `PriorityQueue<(expiryTime, rfqId)>` on a dedicated timer thread

---

### QuoteSelectionStrategy

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api |
| **Consuming module(s)** | market-rfq (`QuoteSelector`) |
| **Package** | `com.soliscode.market.api` |
| **Threading** | Called on the RFQ consumer thread -- single-threaded access |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| *(strategy-specific)* | *(strategy-specific)* | *(strategy-specific)* | none | Ranks collected quotes when the window closes. `ACTIVE_TRADEABLE` quotes are ranked first. |

#### Contract Rules

- Configured at startup
- Three implementations: `BestPriceStrategy`, `BestPriceAndSizeStrategy`, `WeightedStrategy`
- Only `ACTIVE_TRADEABLE` quotes are eligible for ranking

---

### RfqDisclosure and the DealerPolicy disclosure methods

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-api (`RfqDisclosure`), market-rfq (`DealerPolicy`) |
| **Consuming module(s)** | market-rfq (`RfqProcessor`, `RfqEngine`); market-app implements `DealerPolicy` (`RfqDealerPolicy`) |
| **Package** | `com.soliscode.market.api`, `com.soliscode.market.rfq` |
| **Threading** | Read on the RFQ engine thread when an RFQ opens (`prepare`) |

`RfqDisclosure` is an enum: `FULL_DISCLOSURE`, `ANONYMOUS` (the default), `POST_TRADE` (T-0313, RQ-13).

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `RfqDisclosure.namesWhileQuoting()` | none | `boolean` | none | `true` under `FULL_DISCLOSURE`: the invitation, the quotes shown and the status answers restating them name the other side |
| `RfqDisclosure.namesOnTheFill()` | none | `boolean` | none | `true` under `FULL_DISCLOSURE` and `POST_TRADE`: the fills name the other side |
| `DealerPolicy.disclosure(instrumentId)` | `int instrumentId` | `RfqDisclosure` | none | The instrument's model, resolved from the instrument, its group, then the venue. Default `ANONYMOUS`. |
| `DealerPolicy.anonymousMinDealers(instrumentId)` | `int instrumentId` | `int` | none | The fewest dealer firms an anonymous request must reach, resolved the same way. Default 1. |

#### Contract Rules

- The RFQ keeps its model and minimum from `prepare` for its life. A change applies to the next RFQ.
- The engine decides who is named; `RfqEvent.counterpartyId()` carries the other side's participant id when the model names it, else 0. The session layer turns it into Parties (453).
- No per-RFQ allocation: the model is one enum read, the counterparty one int on the event.

---

### PreTradeValidator

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-session |
| **Consuming module(s)** | market-session (`FIXTranslator` invokes it) |
| **Package** | `com.soliscode.market.session` |
| **Threading** | Called on the FIX session thread |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| *(validation pipeline)* | *(MatchingCommand fields)* | *(validation result)* | none | Applies business-rule pre-trade checks: tick size, price bounds, price band, quantity bounds, lot size, staleness, trading hours, GTD expiry. Invalid orders are rejected before reaching the matching layer. |

#### Contract Rules

- Invalid orders must never reach the matching layer
- Price band checks use `LastTradePriceCache` (LAST_TRADE mode) and `BestPriceCache` (BEST_OPPOSITE mode)
- Trading hours enforced via `MarketStateManager`
- Checks are applied in the order defined in the feature spec

---

### ReferencePriceStore

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-session |
| **Consuming module(s)** | market-session (`FileReferencePriceStore`, `JdbcReferencePriceStore`) |
| **Package** | `com.soliscode.market.session` |
| **Threading** | Called at startup (load) and at market close / shutdown (persist) |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `loadInto` | `LastTradePriceCache cache` | `void` | none | Loads persisted reference prices into the cache at startup, before event-log catch-up |
| `persist` | `LastTradePriceCache cache` | `void` | none | Writes current reference prices from the cache to durable storage at market close and graceful shutdown |

#### Contract Rules

- Implementation selected by `market.session.reference-price.store-type` config (`FILE` or `JDBC`)
- `FileReferencePriceStore` uses CSV format: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis`
- `JdbcReferencePriceStore` uses the `market_reference_prices` table via `JdbcTemplate`

---

### MarketConfigLoader

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-app |
| **Consuming module(s)** | market-app (`YamlMarketConfigLoader`, `JdbcMarketConfigLoader`) |
| **Package** | `com.soliscode.market.app` |
| **Threading** | Called once at startup on the main thread |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `load` | (none) | per-subsystem `*Properties` records | none | Loads all `market.*` configuration (T-0145 split). Source selected by `market.config.source` (YAML or JDBC). |

#### Contract Rules

- Configuration is loaded once at startup; live reload is out of scope for v1 (C-04)
- All `market.*` configuration is loadable from either a file or a SQL database; runtime behaviour is identical regardless of source (C-01)
- When JDBC source is selected, scalar properties from key-value table, instruments from dedicated table, per-session configuration from session tables (C-02)

---

### TimeSeriesSink

| Attribute | Value |
|-----------|-------|
| **Providing module** | market-marketdata |
| **Consuming module(s)** | market-sink-questdb, market-sink-timescaledb, market-sink-influxdb |
| **Package** | `com.soliscode.market.marketdata` |
| **Threading** | Called on the dedicated `SinkThread` -- single-threaded access |

#### Methods

| Method | Parameters | Returns | Throws | Description |
|--------|-----------|---------|--------|-------------|
| `write` | `MarketDataPoint point` | `void` | none | Writes a single market data point to the time-series database |
| `writeBatch` | `List<MarketDataPoint> points` | `void` | none | Writes a batch of market data points |
| `flush` | (none) | `void` | none | Flushes any buffered data to the underlying store |
| `close` | (none) | `void` | none | Releases resources and closes the connection |

#### Contract Rules

- Always accessed from a single `SinkThread` that drains the SPSC queue between the market-data thread and the sink
- `BatchingTimeSeriesSink` wraps any `TimeSeriesSink` and accumulates data points, flushing on count or time threshold
- Implementation selected by `market.market-data.sink.type` config property

## 3. Callback / Listener Interfaces

### SequencerLogTransport (Chronicle Queue Tailer)

| Attribute | Value |
|-----------|-------|
| **Defined in** | market-transport |
| **Implemented by** | market-transport |
| **Invoked by** | market-matching, market-rfq |
| **Threading** | Tailed on the matching/RFQ consumer thread |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| *(tailer poll)* | (none) | `SequencedCommand` or null | Non-blocking poll of the next sequenced command from the durable log. Returns null if no new entry. |

**Notes:** The matching layer (primary and standby) reads `SequencedCommand` frames from the sequencer's log exclusively via `SequencerLogTransport` (T-14). Used for both normal operation and crash-recovery replay.

---

### BookChangedLogTransport (Chronicle Queue / Aeron)

| Attribute | Value |
|-----------|-------|
| **Defined in** | market-transport |
| **Implemented by** | market-transport |
| **Invoked by** | market-marketdata (`BookChangeConsumer`) |
| **Threading** | Tailed on the market-data consumer thread |

#### Methods

| Method | Parameters | Returns | Description |
|--------|-----------|---------|-------------|
| *(tailer poll)* | (none) | `BookChanged` or null | Non-blocking poll for the next book-changed event. Chronicle Queue tailer in Topology B, Aeron subscriber in Topology C. |

**Notes:** Replaces the in-memory queue used in Topology A.

## 4. Shared Data Types

| Type | Kind | Defined In | Used By | Description |
|------|------|-----------|---------|-------------|
| `MatchingCommand` | Flyweight over `DirectBuffer` | market-api | market-session, market-sequencer, market-matching | Command message (~144 bytes SBE) carrying matching-critical fields only |
| `MatchingEvent` | Flyweight over `DirectBuffer` | market-api | market-matching, market-session, market-audit | Event message (~44 bytes) carrying fill/status fields |
| `BookChanged` | Flyweight over `DirectBuffer` | market-api | market-matching, market-marketdata | Depth snapshot (variable size: 8 + levels x 16 bytes) sent off-critical-path |
| `PriceReference` | Flyweight over `DirectBuffer` | market-api | market-matching, market-session | Best bid/ask update (~24 bytes) for price band checks |
| `RfqCommand` | Flyweight over `DirectBuffer` | market-api | market-session, market-rfq | RFQ command message (~72 bytes): QuoteRequest, Quote, QuoteCancel, QuoteResponse, TimerExpiry |
| `RfqEvent` | Flyweight over `DirectBuffer` | market-api | market-rfq, market-session | RFQ event message (~48 bytes): QuoteRequestBroadcast, QuoteStatusUpdate, QuotePresented, TradeExecuted, RfqCancelled, QuoteExpired |
| `OrderContext` | Plain Java record | market-api | market-session | Session-level order state: clOrdId, account, symbol, cumQty, cumNotional, leavesQty, avgPx |
| `Side` | Enum | market-api | all modules | `BUY`, `SELL` |
| `OrderType` | Enum | market-api | market-session, market-matching | `LIMIT`, `MARKET`, `IOC`, `FOK`, `STOP`, `STOP_LIMIT` |
| `ExecType` | Enum | market-api | market-matching, market-session | `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REJECTED`, `REPLACE`, `EXPIRED` |
| `SortedLongKeyMap<V>` | Allocation-free sorted map | market-api | market-matching | Pre-allocated parallel array pair with binary-search insert; O(log N) lookup, O(1) best-key access |
| `MarketProperties` | Typed nested Java record | market-app | market-app, all modules at startup | All `market.*` configuration |
| `MarketDataPoint` | Record | market-marketdata | market-marketdata, market-sink-* | `instrumentId`, `timestampNanos`, depth arrays, optional field-group fields |

## 5. Dependency Matrix

| Module | Provides | Consumes |
|--------|----------|----------|
| market-api | `Transport<C,E>`, `Codec<C,E>`, `MatchingEngine`, `LeaseManager`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `RfqDisclosure`, `MatchingCommand`, `MatchingEvent`, `RfqCommand`, `RfqEvent`, `BookChanged`, `PriceReference`, `OrderContext`, `Side`, `OrderType`, `ExecType`, `SortedLongKeyMap` | (none) |
| market-transport | `InProcessTransport`, `SocketTransport`, `HighPerfTransport`, `DurableTransport`, `SequencerLogTransport`, `BookChangedLogTransport`, `SbeCodec`, `TextCodec` | `Transport<C,E>`, `Codec<C,E>` |
| market-session | `PreTradeValidator`, `ReferencePriceStore`, `OrderContextStore`, `ExecutionReportBuilder`, `SessionDispatcher` | `Transport<C,E>`, `MatchingCommand`, `MatchingEvent`, `PriceReference`, `OrderContext` |
| market-sequencer | `SequencerProcessor`, `SequencerLogWriter` | `Transport<C,E>`, `MatchingCommand` |
| market-matching | `ClobMatchingEngine`, `OrderManager`, `StopList`, `LeaseHolder` | `MatchingEngine`, `LeaseManager`, `SequencerLogTransport`, `MatchingCommand`, `MatchingEvent`, `BookChanged`, `PriceReference` |
| market-rfq | `RfqEngine`, `RfqProcessor`, `QuoteCollector`, `QuoteSelector`, `DealerPolicy` | `Transport<C,E>`, `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `RfqDisclosure`, `LeaseManager`, `RfqCommand`, `RfqEvent` |
| market-marketdata | `DepthCache`, `SnapshotPublisher`, `TimeSeriesSink` | `LeaseManager`, `BookChanged`, `BookChangedLogTransport` |
| market-audit | `AuditEventConsumer`, `TradeRecordWriter` | `MatchingEvent` |
| market-app | `MarketConfigLoader`, `TopologyAConfiguration`, `TopologyBCConfiguration`, `MarketProperties` | All interfaces (wires everything via DI) |
| market-sink-questdb | `QuestDbTimeSeriesSink` | `TimeSeriesSink` |
| market-sink-timescaledb | `TimescaleDbTimeSeriesSink` | `TimeSeriesSink` |
| market-sink-influxdb | `InfluxDbTimeSeriesSink` | `TimeSeriesSink` |
