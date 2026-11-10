# Electronic Market — Traceability

> Maps every system-level design element to its implementation counterpart. Ensures nothing is silently dropped during the system-to-tech transition.

---

## 1. Quality Requirements Traceability

| ID | Quality Scenario | Category | Tech Mechanism | Tech Location | Status |
|----|-----------------|----------|----------------|---------------|--------|
| N-01 | Order-to-execution-report round trip ≤ 1 ms on loopback | Latency | JCTools `MpscArrayQueue`/`SpscArrayQueue` for lock-free transport; SBE flyweight encoding (zero-copy); pre-allocated `DirectBuffer`s; single-threaded `InstrumentProcessor` | `market-transport` (`InProcessTransport`, `SbeCodec`), `market-matching` (`InstrumentProcessor`, `ClobMatchingEngine`) | Covered |
| N-02 | ≥ 10,000 matched orders/second per instrument | Throughput | `MatchingThreadPool` with fixed thread count; each instrument pinned to one thread (`instrumentId % poolSize`); `SortedLongKeyMap` with O(1) best-price access; JMH benchmarks | `market-matching` (`MatchingThreadPool`, `ClobMatchingEngine`), JMH in test scope | Covered |
| N-03 | Zero heap allocations per order on hot path (Topology B/C) | GC Impact (Hot Path) | Pre-allocated `OrderState` pool, `OrderEntry` pool, `ArrayDeque` pool in `ClobMatchingEngine`; `SortedLongKeyMap` (no allocation after construction); SBE flyweight over pre-allocated `UnsafeBuffer`; `MatchingCommand`/`MatchingEvent` as flyweights over `DirectBuffer` | `market-matching` (`OrderManager` pool, `ClobMatchingEngine` pools), `market-api` (`SortedLongKeyMap`, `MatchingCommand`, `MatchingEvent`), `market-transport` (`SbeCodec`) | Covered |
| N-04 | Non-critical tasks must not block matching thread | GC Impact (Off-Path) | `BookChanged` events sent via off-critical-path queue (`SpscArrayQueue` or Chronicle Queue); audit consumer tails event log independently; `TradeRecordWriter` is async | `market-matching` (`BookChangedLogWriter`), `market-audit` (`AuditEventConsumer`, `TradeRecordWriter`), `market-marketdata` (`BookChangeConsumer`) | Covered |
| N-05 | No crossed book after any operation | Correctness | `ClobMatchingEngine` crossed-book guard: O(1) `firstKey()` comparison on `SortedLongKeyMap` after every `submit()`; fail-fast throw on violation; property-based/fuzz tests | `market-matching` (`ClobMatchingEngine`) | Covered |
| N-06 | Matching engine, order book, session layer independently unit-testable | Testability | `MatchingEngine` interface in `market-api`; layer isolation enforced by Maven module boundaries; domain modules annotation-free; `InProcessTransport` for integration tests | `market-api` (`MatchingEngine`, `Transport<C,E>`), module dependency rules (session/matching depend only on `market-api`) | Covered |
| N-07 | Session, matching, market-data layers scale independently | Scalability | Topology B/C: separate processes per layer; instrument-to-process mapping in config; `SessionDispatcher` routes commands to correct sequencer shard; multiple matching processes own disjoint instrument sets | `market-app` (`TopologyBCConfiguration`), `market-session` (`SessionDispatcher`), `market-sequencer` (`SequencerProcessor`) | Covered |
| N-08 | New matching algorithm, transport, or RFQ strategy requires only a new implementation | Extensibility | `MatchingEngine` interface; `Transport<C,E>` interface; `Codec<C,E>` interface; `QuoteWindowStrategy`, `QuoteSelectionStrategy`, `AnonymizationStrategy` as pluggable strategies; all wiring in `market-app` | `market-api` (interfaces), `market-rfq` (strategy classes), `market-app` (DI wiring) | Covered |
| N-09 | Structured async log output; no allocation on matching thread | Observability | Log4j2 async appender (LMAX Disruptor-backed); Agrona `CountersManager` for off-heap metrics (single-writer per counter slot); `MetricsReporter` reads counters on background thread | `market-app` (`MetricsConfiguration`, `MetricsReporter`), Log4j2 config (`log4j2.xml`), Agrona `CountersManager` | Covered |
| N-10 | Zero heap allocations per RfqCommand on RFQ consumer thread (Topology B/C) | RFQ GC Impact | Pooled and reset `RfqProcessor` and `QuoteCollector` instances; SBE flyweight encoding for `RfqCommand`/`RfqEvent` | `market-rfq` (`RfqProcessor`, `QuoteCollector`), `market-transport` (`SbeCodec`) | Covered |
| N-11 | Sequencer failover within matching-layer lease TTL; no command lost on process crash; RPO exception for machine crash (up to 30s page-cache flush) | Sequencer HA | `SequenceNumberStore` (8-byte big-endian long, graceful-shutdown-only); log tail is authoritative restart position; standby tails same Chronicle Queue | `market-sequencer` (`SequencerProcessor`, `SequenceNumberStore`), `market-matching` (`EtcdLeaseManager`, `LeaseHolder`, Feature 012) | Covered |

### Notes

- N-01 is specified for Topology A (loopback, single process). Topology B/C adds IPC transport hops and Chronicle Queue writes but estimated p99 remains well under 1 ms on loopback (see Feature 009 latency budget analysis).
- N-03 and N-10 do not apply in Topology A, where the critical path inherits normal Java GC behaviour. Allocation-free optimizations are retained on a best-effort basis.

## 2. Domain Model Traceability

### 2.1 Entities and Aggregates

| Domain Concept | Type | Tech Class | Module | Notes |
|---------------|------|-----------|--------|-------|
| Order | Entity | `OrderState` (matching-layer mutable state), `OrderEntry` (resting-order record in book) | `market-matching` | `OrderState` held in `LongHashMap<OrderState>` in `OrderManager`; `OrderEntry` stored in `ArrayDeque` per price level |
| Instrument | Entity | Config-loaded; `InstrumentConfig` record in `InstrumentsProperties` (T-0145 split) | `market-app` | `instrumentId` mapped from symbol at startup; no dedicated runtime entity class |
| Order Book | Aggregate | `ClobMatchingEngine` (bids: `SortedLongKeyMap<ArrayDeque<OrderEntry>>`, asks: same) | `market-matching` | One instance per instrument, owned by `InstrumentProcessor` |
| Stop List | Entity | `StopList` | `market-matching` | Indexed by trigger price; owned by `InstrumentProcessor` |
| Session | Entity | Artio `Session` + `ArtioMarketAcceptor` registration; `sessionId` (16-bit) assigned at logon | `market-session` | Stateful FIX connection managed by Artio |
| Fill / Trade | Value Object | Fields within `MatchingEvent` flyweight (fill price, fill quantity, buy/sell order identity) | `market-api` | No dedicated Fill class; fill data carried in `MatchingEvent` |
| Execution Report | Event | `MatchingEvent` (internal), FIX `ExecutionReport` (external, built by `ArtioExecutionReportBuilder`) | `market-api`, `market-session` | `ArtioExecutionReportBuilder` translates SBE event to FIX message |
| RFQ | Entity | `RfqProcessor` (per-RFQ state machine) | `market-rfq` | Keyed by `rfqId` in `RfqRegistry` |
| Quote | Value Object | Managed within `QuoteCollector` per-RFQ | `market-rfq` | Per-dealer state within the quote set |
| RfqSession | Aggregate | `RfqProcessor` (state machine: OPEN -> QUOTES_PRESENTED -> NEGOTIATING -> EXECUTED/EXPIRED/CANCELLED) | `market-rfq` | One `RfqProcessor` per active RFQ |
| OrderContext | Entity | `OrderContext` (plain Java record) | `market-api` (type), `market-session` (`OrderContextStore`) | Holds all session-level fields for FIX execution report construction |
| OrderContext Store | Aggregate | `OrderContextStore` (thread-safe map `orderId -> OrderContext`, secondary index `clOrdId -> orderId`) | `market-session` | In Topology B/C, appended to Chronicle Queue log for persistence |
| AccountRegistry | Entity | `AccountRegistry` (map: FIX Account string -> int32 account ID) | `market-session` | Populated on first use; int32 ID encoded in `MatchingCommand.accountId` |
| InstrumentProcessor | Aggregate | `InstrumentProcessor` | `market-matching` | Single-threaded owner of OrderManager, OrderBook, StopList per instrument |
| OrderManager | Entity | `OrderManager` (`LongHashMap<OrderState>`, pre-populated pool) | `market-matching` | Tracks order lifecycle, session->orders index for cancel-on-disconnect |
| TradingState | Entity | TBD (referenced in domain model; implementation deferred to Feature 016) | `market-matching` | Per-instrument lifecycle state; not yet implemented |
| AuctionStrategy | Interface | TBD (deferred to Feature 016) | `market-matching` | Pluggable uncrossing price computation |
| CircuitBreakerMonitor | Entity | TBD (deferred to Feature 016) | `market-matching` | Monitors fill prices against volatility band |
| CommandLog | Entity | `SequencerLogWriter` (Chronicle Queue appender) | `market-sequencer` | Monotonic sequence numbers assigned before processing |
| EventLog | Entity | `EventLogWriter` (Chronicle Queue appender) | `market-matching` | Every `MatchingEvent` appended after processing |
| Snapshot | Entity | `SnapshotWriter` / `SnapshotLoader` | `market-matching` | SBE-encoded binary snapshot files: `{instrumentId}_{seqNo}.snap` |
| Watermark | Entity | `WatermarkStore` (matching), `SessionEventLogWatermark` (session), `AuditEventLogWatermark` (audit) | `market-matching`, `market-session`, `market-audit` | Small metadata file per layer recording last processed log position |
| DurableTransport | Entity | `SequencerLogTransport` (Chronicle Queue tailer) | `market-transport` | Used by matching layer to tail sequencer log in Topology B/C |

### 2.2 Enumerations

| Domain Enum | Values | Tech Type | Module | Notes |
|-------------|--------|----------|--------|-------|
| Side | Buy, Sell | `Side` enum: `BUY`, `SELL` | `market-api` | SBE wire: 0=Buy, 1=Sell |
| Order Type | Limit, Market, IOC, FOK, Stop, StopLimit | `OrderType` enum: `LIMIT`, `MARKET`, `IOC`, `FOK`, `STOP`, `STOP_LIMIT` | `market-api` | SBE wire: 0-5 |
| ExecType | New, PartialFill, Fill, Cancelled, Rejected, Replace, Expired | `ExecType` enum: `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REJECTED`, `REPLACE`, `EXPIRED` | `market-api` | SBE wire: 0-6; FIX 4.4 maps PartialFill/Fill both to `F` (Trade) |
| TimeInForce | Day, GTC, IOC, FOK, GTD | TBD (domain enum defined; Java enum expected in `market-api`) | `market-api` | FIX tag 59 values: 0, 1, 3, 4, 6 |
| Order Status | Working, Filled, Cancelled | TBD (matching-layer internal state in `OrderState`) | `market-matching` | Maintained by matching layer |
| RfqSession State | OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED | State machine in `RfqProcessor` | `market-rfq` | Terminal states: EXECUTED, EXPIRED, CANCELLED |
| RfqCommand Type | NEW_RFQ, SUBMIT_QUOTE, CANCEL_RFQ, WITHDRAW_QUOTE, ACCEPT_QUOTE, COUNTER_QUOTE, TIMER_EXPIRY | SBE wire codes: 1=QuoteRequest, 2=Quote, 3=QuoteCancel, 4=QuoteResponse, 5=TimerExpiry | `market-api`, `market-transport` | Domain names differ from wire codes |
| Trading Mode | ORDER, RFQ, BOTH | TBD (per-instrument config enum) | `market-api` | Controls which execution paths accept orders |
| Participant Role | REQUESTER, DEALER, BOTH | TBD (per-SenderCompID config) | `market-rfq` | Controls RFQ participation |
| TradingState | CLOSED, PRE_OPEN, OPENING_AUCTION, CONTINUOUS, etc. | TBD (deferred to Feature 016) | `market-matching` | 10 states defined in domain model |

### 2.3 State Machines

| State Machine | States | Tech Class | Module | Notes |
|--------------|--------|-----------|--------|-------|
| Order Lifecycle | New, PartiallyFilled, Filled, Cancelled, Rejected | `OrderManager` (state transitions), `OrderState` (mutable state) | `market-matching` | No intermediate pending states; single-threaded per instrument |
| Stop Order Trigger | RestingInStopList, TriggeredAsMarket, TriggeredAsLimit, Cancelled | `StopList` (resting), `InstrumentProcessor` (trigger dispatch) | `market-matching` | `checkTriggers(highPx, lowPx)` called after each sweep |
| RfqSession Lifecycle | OPEN, QUOTES_PRESENTED, NEGOTIATING, EXECUTED, EXPIRED, CANCELLED | `RfqProcessor` | `market-rfq` | Timer-driven transitions via `QuoteWindowManager` and `RfqTimerCommandPublisher` |

## 3. API Contract Traceability

### 3.1 Inbound Messages

| Message | Fields | Codec | Handler | Module | Notes |
|---------|--------|-------|---------|--------|-------|
| MatchingCommand (NewOrder) | 14 fields, 144 bytes | `SbeCodec` / `MatchingCommandEncoder` | `InstrumentProcessor` -> `OrderManager` -> `ClobMatchingEngine` | `market-transport` (codec), `market-matching` (handler) | templateId=1 |
| MatchingCommand (Cancel) | 3 key fields (type, instId, orderId) | `SbeCodec` / `MatchingCommandEncoder` | `InstrumentProcessor` -> `OrderManager` | `market-transport`, `market-matching` | templateId=2 |
| MatchingCommand (CancelReplace) | 6 key fields | `SbeCodec` / `MatchingCommandEncoder` | `InstrumentProcessor` -> `OrderManager` -> `ClobMatchingEngine` | `market-transport`, `market-matching` | templateId=3 |
| MatchingCommand (CancelAll) | 2 fields (type, sessId) | `SbeCodec` / `MatchingCommandEncoder` | `InstrumentProcessor` -> `OrderManager` (session->orders index) | `market-transport`, `market-matching` | templateId=4 |
| RfqCommand (QuoteRequest) | 72 bytes total | `SbeCodec` | `RfqEngine` -> `RfqProcessor` | `market-transport`, `market-rfq` | Wire code=1 |
| RfqCommand (Quote) | 72 bytes total | `SbeCodec` | `RfqEngine` -> `RfqProcessor` -> `QuoteCollector` | `market-transport`, `market-rfq` | Wire code=2 |
| RfqCommand (QuoteCancel) | 72 bytes total | `SbeCodec` | `RfqEngine` -> `RfqProcessor` | `market-transport`, `market-rfq` | Wire code=3 |
| RfqCommand (QuoteResponse) | 72 bytes total | `SbeCodec` | `RfqEngine` -> `RfqProcessor` | `market-transport`, `market-rfq` | Wire code=4 |
| RfqCommand (TimerExpiry) | 72 bytes total | `SbeCodec` | `RfqEngine` -> `RfqProcessor` | `market-transport`, `market-rfq` | Wire code=5; synthetic, no FIX origin |
| FIX NewOrderSingle (D) | ClOrdID, Side, OrdType, Price, Qty, TIF, Symbol, Account | Artio decoders (`artiogen`) | `ArtioMarketAcceptor` -> `ArtioFixTranslator` | `market-session` | Translated to MatchingCommand |
| FIX OrderCancelRequest (F) | ClOrdID, OrigClOrdID, Side, Symbol | Artio decoders (`artiogen`) | `ArtioMarketAcceptor` -> `ArtioFixTranslator` | `market-session` | Translated to MatchingCommand (Cancel) |
| FIX OrderCancelReplaceRequest (G) | ClOrdID, OrigClOrdID, Side, OrdType, Price, Qty, Symbol | Artio decoders (`artiogen`) | `ArtioMarketAcceptor` -> `ArtioFixTranslator` | `market-session` | Translated to MatchingCommand (CancelReplace) |
| FIX MarketDataRequest (V) | Symbol | Artio decoders (`artiogen`) | `MarketDataAcceptor` -> `SubscriptionRegistry` | `market-marketdata` | Port B only |

### 3.2 Outbound Messages

| Message | Fields | Codec | Producer | Module | Notes |
|---------|--------|-------|----------|--------|-------|
| MatchingEvent (ExecReport) | 7 fields, 44 bytes | `SbeCodec` / `MatchingEventEncoder` | `InstrumentProcessor` (after `ClobMatchingEngine.submit()`) | `market-transport` (codec), `market-matching` (producer) | templateId=1 |
| MatchingEvent (BookChanged) | Variable (8 + depth x 32 bytes) | `SbeCodec` | `InstrumentProcessor` -> `BookChangedLogWriter` | `market-matching` | templateId=2; off-critical-path; pooled `DirectBuffer`s |
| MatchingEvent (PriceReference) | 4 fields, 24 bytes | `SbeCodec` | `InstrumentProcessor` | `market-matching` | templateId=3; per-session SPSC |
| RfqEvent | 10 fields, 48 bytes | `SbeCodec` | `RfqEventPublisher` | `market-rfq`, `market-transport` | 6 event types |
| FIX ExecutionReport (8) | OrderID, ExecID, ExecType, OrdStatus, ClOrdID, Symbol, Side, LeavesQty, CumQty, AvgPx | Artio encoder (`artiogen`) | `ArtioExecutionReportBuilder` | `market-session` | Built from MatchingEvent + OrderContext |
| FIX OrderCancelReject (9) | OrderID, ClOrdID, OrigClOrdID, CxlRejReason, CxlRejResponseTo | Artio encoder (`artiogen`) | `ArtioExecutionReportBuilder` | `market-session` | For failed cancel/replace |
| FIX MarketDataSnapshotFullRefresh (W) | Symbol, bid/ask levels | Artio encoder (`artiogen`) | `SnapshotPublisher` (via `SnapshotEncoder`) | `market-marketdata` | Up to `depth` levels per side |
| FIX TradeCaptureReport (AE) | TradeReportID, Symbol, LastQty, LastPx, NoSides | Artio encoder (`artiogen`) | TBD (Feature 017) | `market-session` | Drop copy; port C |
| FIX BusinessMessageReject (j) | RefMsgType, BusinessRejectReason | Artio encoder (`artiogen`) | `ArtioMarketAcceptor` / `MarketDataAcceptor` | `market-session`, `market-marketdata` | Cross-port rejection |

### 3.3 Field Mapping

| System Field | System Type | Tech Field | Tech Type | Notes |
|-------------|-------------|-----------|-----------|-------|
| Command type | Enum (NewOrder, Cancel, CancelReplace, CancelAll) | `templateId` | `uint8` (1-4) | SBE uses numeric templateId, not symbolic name |
| Side (matching) | Enum (Buy, Sell) | `side` | `uint8` (0=Buy, 1=Sell) | FIX uses 1=Buy, 2=Sell; SBE uses 0/1 |
| Side (RFQ) | Enum (Buy, Sell, TwoWay) | `side` | `uint8` (0=Buy, 1=Sell, 2=TwoWay) | Extended for RFQ |
| ExecType | Enum (New, PartialFill, Fill, Cancelled, Rejected, Replace, Expired) | `execType` | `uint8` (0-6) | FIX 4.4 uses symbolic values (0, F, 4, 5, 8, C); SBE retains FIX 4.2 numeric values for partial vs full fill distinction |
| Price | 64-bit fixed-point (× 10⁹, ADR 046) | `price` | `int64` | Identical representation |
| Order identity | Signed 64-bit (upper 16 = sessionId, lower 48 = counter) | `orderId` | `int64` | Identical representation; FIX wire OrderID is decimal string of this value |

## 4. Feature Traceability

| Feature ID | Feature Name | System Requirements Doc | Tech Design Doc | Key Tech Modules | Status |
|-----------|-------------|------------------------|----------------|-------------------|--------|
| 001 | CLOB Matching Engine | `docs/system-design/features/001-clob-matching-engine/` | TBD | `market-matching` (`ClobMatchingEngine`, `InstrumentProcessor`, `OrderManager`), `market-api` (`SortedLongKeyMap`, `MatchingEngine`) | Partial |
| 002 | Order Lifecycle | `docs/system-design/features/002-order-lifecycle/` | TBD | `market-matching` (`OrderManager`, `OrderState`) | Partial |
| 003 | IOC/FOK Orders | `docs/system-design/features/003-ioc-fok-orders/` | TBD | `market-matching` (`ClobMatchingEngine`) | Partial |
| 004 | Pre-Trade Checks | `docs/system-design/features/004-pre-trade-checks/` | TBD | `market-session` (`PreTradeValidator`, `LastTradePriceCache`, `BestPriceCache`) | Partial |
| 005 | FIX Session | `docs/system-design/features/005-fix-session/` | TBD | `market-session` (`ArtioMarketAcceptor`, `ArtioMarketAcceptor` , `ArtioFixTranslator`, `ArtioExecutionReportBuilder`, `OrderContextStore`) | Partial |
| 006 | Market Data | `docs/system-design/features/006-market-data/` | TBD | `market-marketdata` (`BookChangeConsumer`, `DepthCache`, `SnapshotPublisher`, `MarketDataAcceptor`) | Partial |
| 007 | Stop Order Trigger | `docs/system-design/features/007-stop-order-trigger/` | TBD | `market-matching` (`StopList`, `InstrumentProcessor`) | Partial |
| 008 | Cancel on Disconnect | `docs/system-design/features/008-cancel-on-disconnect/` | TBD | `market-session` (`ArtioMarketAcceptor` ), `market-matching` (`OrderManager` session->orders index) | Partial |
| 009 | Persistence & Recovery | `docs/system-design/features/009-persistence/` | TBD | `market-matching` (`EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore`, `SequencerLogReplayer`), `market-sequencer` (`SequencerLogWriter`), `market-session` (`OrderContextStore`, `SessionEventLogWatermark`), `market-app` (`RecoveryHealthIndicator`, `SnapshotScheduler`) | Partial |
| 010 | Observability | `docs/system-design/features/010-observability/` | TBD | `market-app` (`MetricsConfiguration`, `MetricsReporter`), `market-metrics-prometheus`, `market-metrics-statsd` | Partial |
| 011 | RFQ Engine | `docs/system-design/features/011-rfq-engine/` | TBD | `market-rfq` (`RfqEngine`, `RfqProcessor`, `QuoteCollector`, `QuoteSelector`, `AnonymizationFilter`, `DealerRouter`) | Partial |
| 012 | Matching HA | `docs/system-design/features/012-matching-ha/` | TBD | `market-matching` (`LeaseHolder`, `EtcdLeaseManager`, `InMemoryLeaseManager`) | Partial |
| 013 | Market Data HA | `docs/system-design/features/013-marketdata-ha/` | TBD | `market-marketdata` (`MarketDataLeaseHolder`) | Partial |
| 014 | Session HA | `docs/system-design/features/014-session-ha/` | TBD | `market-session` (`QuiescenceMonitor`, `EventLogCatchUpReader`) | Partial |
| 015 | Audit HA | `docs/system-design/features/015-audit-ha/` | TBD | `market-audit` (`AuditEventConsumer`, `AuditEventLogWatermark`) | Partial |
| 016 | Market Phases & Auctions | `docs/system-design/features/016-market-phases-auctions/` | TBD | `market-matching` (`TradingState`, `AuctionStrategy`, `CircuitBreakerMonitor`) | Partial |
| 017 | Drop Copy | `docs/system-design/features/017-drop-copy/` | TBD | `market-session` (TradeCaptureReport builder) | Partial |
| 018 | Pre-Trade Risk Limits | `docs/system-design/features/018-pre-trade-risk-limits/` | TBD | `market-session` (`PreTradeValidator`) | Partial |
| 019 | Fat Finger Protection | `docs/system-design/features/019-fat-finger-protection/` | TBD | `market-session` (`PreTradeValidator`) | Partial |
| 020 | Kill Switch | `docs/system-design/features/020-kill-switch/` | TBD | TBD | Partial |
| 021 | Operator Admin API | `docs/system-design/features/021-operator-admin-api/` | TBD | `market-app` (Spring Boot Actuator endpoints) | Partial |
| 022 | Trade Bust/Correction | `docs/system-design/features/022-trade-bust-correction/` | TBD | TBD | Partial |
| 023 | Iceberg Orders | `docs/system-design/features/023-iceberg-orders/` | TBD | `market-matching` (`ClobMatchingEngine` display quantity handling) | Partial |
| 024 | Minimum Quantity Orders | `docs/system-design/features/024-minimum-quantity-orders/` | TBD | `market-matching` (`ClobMatchingEngine` min quantity check) | Partial |
| 025 | Peg Orders | `docs/system-design/features/025-peg-orders/` | TBD | TBD | Missing |
| 026 | Incremental Market Data | `docs/system-design/features/026-incremental-market-data/` | TBD | `market-marketdata` | Missing |
| 027 | Rate Limiting | `docs/system-design/features/027-rate-limiting/` | T-0375 | `market-session`, `market-app` | Partial (throttle extension #376, OTR gaps #377) |
| 028 | Order Audit Trail | `docs/system-design/features/028-order-audit-trail/` | TBD | `market-audit` | Missing |
| 029 | End of Day Processing | `docs/system-design/features/029-end-of-day-processing/` | TBD | `market-app` (`TradingScheduler`) | Missing |

### Requirement-Level Detail

#### Feature 001: CLOB Matching Engine

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| — | Price-time priority matching | `ClobMatchingEngine.submit()` with `SortedLongKeyMap` bid/ask structures | Covered |
| — | Multi-level sweep | Single `submit()` call sweeps all available levels | Covered |
| — | Cancel/replace priority (configurable) | Constructor parameter on `ClobMatchingEngine` | Covered |
| — | Self-match prevention (configurable) | Constructor parameter; `account`/`firmId` field in `MatchingCommand` | Covered |
| — | Market order no-liquidity (configurable) | Constructor parameter: `CANCEL`, `HOLD`, `REJECT_IF_EMPTY` | Covered |
| — | Crossed-book invariant | O(1) `firstKey()` check after every `submit()` | Covered |
| — | Zero allocation on hot path | `OrderEntry` pool, `ArrayDeque` pool, `OrderState` pool, `SortedLongKeyMap` | Covered |

#### Feature 005: FIX Session

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| — | Artio acceptor setup | `ArtioMarketAcceptor` + engine/library configuration from the per-subsystem `*Properties` records (T-0145) | Covered |
| — | Logon gating (recovery, PendingCancelAll, auth) | `ArtioMarketAcceptor` 5-gate logon callback (recovery, pending-cancel-all, lockout, CN, password) | Covered |
| S-07 | FIX password authentication (bcrypt) | `PasswordAuthenticator` verifying against `market_sessions.password_hash` | Covered |
| S-08 | Certificate CN-to-CompID binding (mTLS) | `CertificateCompIdValidator` extracting CN from client cert Subject DN | Covered |
| S-09 | Authentication failure throttling | `AuthFailureThrottler` per-CompID lockout with configurable threshold/window/duration | Covered |
| — | HeartBtInt policy | Configurable `SERVER_WINS`/`CLIENT_WINS` in `ArtioMarketAcceptor`  | Covered |
| — | orderId assignment | `(sessionId << 48) | counter` in `ArtioFixTranslator` | Covered |
| — | ExecutionReport construction | `ArtioExecutionReportBuilder` (SBE-to-FIX translation) | Covered |
| — | Symbol allowlist | `OrderContextStore` session allowlist from `market_session_instruments` | Covered |

#### Feature 016: Market Phases/Auctions

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| PH-1 | 10-state trading state machine | `InstrumentStateStore` with validated `transition()` method and full transition table | Covered |
| PH-5 | Intraday auction CONTINUOUS-only restriction | `InstrumentStateStore.transition()` rejects non-CONTINUOUS triggers; `CircuitBreakerMonitor` and `TradingScheduler` gate on state | Covered |
| AU-1 | Pluggable auction strategy | `AuctionStrategy` interface + `MaxVolumeAuctionStrategy` + `MaxVolumeMidpointAuctionStrategy` | Covered |
| CB-1 | Volatility circuit breaker | `CircuitBreakerMonitor` with fill-price band check, cooldown, and daily cap | Covered |

#### Feature 020: Kill Switch

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| KS-1 | Kill switch overview (cancel + block) | `KillSwitchRegistry` + `KillSwitchNotifier` + two-step protocol in `AdminCommandRouter` | Covered |
| KS-14 | Registry and kill switch synchronization | `AdminCommandRouter.route()` sends BLOCK_TARGET before KILL_SWITCH_* | Covered |
| KS-15 | Partial kill switch recovery | `AdminStartupChecker` queries QUERY_BLOCKED on startup; emits WARN per blocked target | Covered |

#### Feature 021: Operator Admin API

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| AD-9 | correlationId generation | `AdminCorrelationIdGenerator` (monotonic AtomicLong); admin process owns counter, callers never provide | Covered |
| AD-10 | Error taxonomy (8 status codes) | `AdminResponseStatus` enum + `AdminResponseConverter` HTTP mapping including UNAUTHORIZED/BAD_REQUEST | Covered |
| AD-16 | Idempotency policy | `AdminIdempotencyEnforcer` (non-idempotent by default; kill switch and unblock are idempotent exceptions) | Covered |
| AD-17 | Admin command rate limiting | `AdminCommandRateLimiter` (per-connection token bucket; kill switch exempt) | Covered |

#### Feature 027: Rate Limiting

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| RL-1 | Every order-entry type reaches the throttle; the session is its only key | `RateLimitChecker`, `ArtioThrottle`, step 11 per type (T-0375) | Covered |
| RL-2 | Cancel, mass cancel and quote cancel exempt by default (weight=0) | `MessageWeightTable` with `weights.cancel`, `weights.mass-cancel`, `weights.quote-cancel` defaulting to 0 | Covered |
| RL-3 | Per-session overrides, field by field | `SessionRateLimitOverride`, `SessionThrottleSettings`, `RateLimitSettingsValidator` | Covered |
| RL-4, RL-5 | Firm bucket removed; `market.rate-limit.firm.*` refused at boot | `RateLimitSettingsValidator` (T-0375) | Covered |
| RL-8 | Warning `TradingSessionStatus` 101 | `SessionRateLimitContext.checkWarning`, `ArtioThrottle` | Covered |
| RL-9 | Rate limit metrics | `RateLimitMetrics`, `MicrometerRateLimitMetrics` (tagged `session`) | Covered |
| RL-10 | Interaction with Feature 004 R-1 | Feature 027 supersedes R-1; R-2 unchanged | Covered |
| RL-11 | Master switch read on each message, runtime-adjustable | `RateLimitSettings`, `SessionRateLimitContext.sync` | Covered |
| RL-12 to RL-18 | Reject, drop, queue, arrival order, release, logouts, disconnection | `RateLimitChecker`, `ThrottleQueue`, `BreachCounter`, `ArtioThrottle` | Covered |
| RL-19 | Runtime adjustment, venue and per session | `RateLimitKeys`, `RateLimitConfigReloader`, per-concern generations | Covered |
| TX-1 to TX-8 | FIX 5.0 SP2 throttle extension | Not built (#376, after T-0182) | Missing |
| OTR-1 | OTR window per participant, survives reconnect; counts D, F, G | `OrderToTradeMonitor`, one per session context, counting 35=D only (#377) | Partial |
| OTR-3 | Market-maker exemption | Not built (#377); cancels are never OTR-rejected | Partial |

#### Feature 009: Persistence and Crash Recovery

| Req ID | Requirement Summary | Tech Task / Class | Status |
|--------|--------------------|--------------------|--------|
| — | Command log (Chronicle Queue) | `SequencerLogWriter` in `market-sequencer` | Covered |
| — | Event log (Chronicle Queue) | `EventLogWriter` in `market-matching` | Covered |
| — | OrderContext log | `OrderContextStore` Chronicle Queue append in `market-session` | Covered |
| — | Snapshot write/load | `SnapshotWriter` / `SnapshotLoader` in `market-matching` | Covered |
| — | Recovery orchestration | `SequencerLogReplayer` + `SnapshotLoader` + `RecoveryHealthIndicator` | Covered |
| — | Topology A no-op | `NoOpEventLogWriter`, `InProcessSequencerTransport`, in-memory `WatermarkStore` | Covered |

## 5. Building Block Traceability

| Building Block | Responsibility | Tech Module | Key Classes | Notes |
|---------------|---------------|-------------|-------------|-------|
| Session Layer | FIX 4.4 acceptor; translates FIX <-> domain commands/events; pre-trade checks; order context store | `market-session` | `ArtioMarketAcceptor`, `ArtioMarketAcceptor` , `ArtioFixTranslator`, `PreTradeValidator`, `OrderContextStore`, `ArtioExecutionReportBuilder`, `SessionDispatcher` | Annotation-free; no Spring imports |
| Sequencer | Assigns monotonic sequence numbers; sole writer of command log | `market-sequencer` | `SequencerProcessor`, `SequencerLogWriter`, `SequenceNumberStore` | Depends on `market-api` + `market-transport` (ADR 010 exception) |
| Matching Layer | Tails sequencer log; order manager + pluggable matching engine; single-threaded per instrument | `market-matching` | `MatchingThreadPool`, `MdSbeInstrumentRouter`, `InstrumentProcessor`, `OrderManager`, `ClobMatchingEngine`, `StopList`, `EventLogWriter`, `SnapshotWriter`, `SnapshotLoader`, `WatermarkStore` | Annotation-free; depends only on `market-api` |
| Market Data Layer | Depth cache + snapshot publisher; port B | `market-marketdata` | `BookChangeConsumer`, `DepthCache`, `SnapshotPublisher`, `MarketDataAcceptor`, `SubscriptionRegistry`, `SnapshotEncoder` | Depends only on `market-api` |
| Audit / Reporting Layer | Trade records, async logging (off critical path) | `market-audit` | `AuditEventConsumer`, `AuditEventLogWatermark`, `TradeRecordWriter` | Depends only on `market-api` |
| RFQ Engine | RFQ lifecycle: quote collection, selection, anonymization, execution | `market-rfq` | `RfqEngine`, `RfqProcessor`, `RfqRegistry`, `QuoteWindowManager`, `QuoteCollector`, `QuoteSelector`, `AnonymizationFilter`, `DealerRouter`, `RfqEventPublisher` | Depends only on `market-api` |
| — (Shared types) | Domain types, interfaces, data structures | `market-api` | `MatchingCommand`, `MatchingEvent`, `OrderContext`, `MatchingEngine`, `Transport<C,E>`, `Codec<C,E>`, `Side`, `OrderType`, `ExecType`, `SortedLongKeyMap`, `LeaseManager` | No dependencies; annotation-free |
| — (Transport/Codec) | Transport and codec implementations | `market-transport` | `InProcessTransport`, `SocketTransport`, `HighPerfTransport`, `SequencerLogTransport`, `SbeCodec`, `TextCodec` | Implements `market-api` interfaces |
| — (Application) | Spring Boot entry point; DI wiring; config | `market-app` | `MarketApplication`, `TopologyAConfiguration`, `TopologyBCConfiguration`, per-subsystem `*Properties` records (T-0145), `MetricsConfiguration`, `SnapshotScheduler`, `TradingScheduler`, `RecoveryHealthIndicator`, `MarketConfigValidator` | Spring wiring annotations confined here (admin REST/JMX surface and orchestrator are the sanctioned exceptions — see build-and-test.md §2) |

### Interface Mapping

| System Interface | From | To | Tech Type | Tech Location | Notes |
|-----------------|------|-----|----------|---------------|-------|
| Transport<MatchingCommand> (session -> sequencer) | Session Layer | Sequencer | `MpscArrayQueue` (Topology A), `SocketTransport`/`HighPerfTransport` (B/C) | `market-transport` | `SessionDispatcher` routes by instrumentId to correct shard |
| SequencerLog (sequencer -> matching) | Sequencer | Matching Layer | `SequencerLogTransport` (Chronicle Queue tailer, Topology B/C), embedded counter (Topology A) | `market-transport` | Tailed independently by primary and standby |
| Transport<Event> (matching -> session) | Matching Layer | Session Layer | Per-session `SpscArrayQueue` (Topology A), SPSC transport (B/C) | `market-transport` | One SPSC per session |
| Transport<Event> (matching -> market data) | Matching Layer | Market Data Layer | Off-critical-path `SpscArrayQueue` (Topology A), `BookChangedLogTransport` via Chronicle Queue (B) or Aeron (C) | `market-transport`, `market-marketdata` | BookChanged events only |
| Transport<Event> (matching -> audit) | Matching Layer | Audit Layer | `SpscArrayQueue` (Topology A), Chronicle Queue event log tailer (B/C) | `market-transport`, `market-audit` | Audit consumer tails independently |
| FIX 4.4 Port A | External Clients | Session Layer | Artio `FixEngine` acceptor | `market-session` (`ArtioMarketAcceptor`) | Order entry |
| FIX 4.4 Port B | External Clients | Market Data Layer | Artio `FixEngine` acceptor | `market-marketdata` (`MarketDataAcceptor`) | Market data subscriptions |
| RfqCommand MPSC | Session Layer | RFQ Engine | `MpscArrayQueue` or `SequencerLogTransport` | `market-transport` | Same pattern as matching command dispatch |
| RfqEvent SPSC | RFQ Engine | Session Layer | Per-session `SpscArrayQueue` | `market-transport` | Same routing as MatchingEvent |

## 6. Coverage Summary

| Category | Total Items | Covered | Partial | Missing | Coverage |
|----------|------------|---------|---------|---------|----------|
| Quality Requirements | 11 | 11 | 0 | 0 | 100% |
| Domain Model (Entities) | 21 | 18 | 0 | 3 | 86% |
| Domain Model (Enums) | 10 | 6 | 1 | 3 | 60% |
| Domain Model (State Machines) | 3 | 3 | 0 | 0 | 100% |
| API Contracts (Inbound) | 13 | 13 | 0 | 0 | 100% |
| API Contracts (Outbound) | 9 | 9 | 0 | 0 | 100% |
| Features | 29 | 0 | 24 | 5 | 0% |
| Building Blocks | 6 | 6 | 0 | 0 | 100% |
| **Overall** | **101** | **65** | **25** | **11** | **64%** |

### Notes on Coverage Calculation

- **Quality Requirements**: All 11 NFRs (N-01 through N-11) have clear tech mechanisms identified. Full coverage.
- **Domain Model Entities**: TradingState, AuctionStrategy, and CircuitBreakerMonitor are deferred to Feature 016; tech classes not yet designed.
- **Domain Model Enums**: TimeInForce, TradingState, and Participant Role Java enums are expected but not yet documented in java-conventions.md. Trading Mode is partially covered (referenced in config but no explicit enum class documented).
- **Features**: All features have system-level design documents and identifiable tech modules, but no dedicated tech feature design docs (`docs/tech-design/features/`) have been created yet. Each feature is marked "Partial" (module mappings known from java-conventions.md) or "Missing" (no tech design work apparent).
- **Building Blocks**: All 6 system building blocks map directly to Maven modules with documented class inventories.

### Open Gaps

| ID | Category | Item | Gap Description | Priority | Action |
|----|----------|------|----------------|----------|--------|
| T-1 | Features | All features (001-029) | ~~No dedicated tech feature design docs~~ **RESOLVED 2026-04-04:** All 29 features have complete tech designs in `docs/tech-design/features/`. All features updated through Phase 1-7 tech design update cycle. | None | — |
| T-2 | Domain Model | TradingState, AuctionStrategy, CircuitBreakerMonitor | ~~Feature 016 domain concepts have no Java class mappings yet~~ **RESOLVED 2026-04-03:** All three classes fully designed in Feature 016 tech-design and listed in java-conventions.md | None | — |
| T-3 | Domain Model | TimeInForce enum | Java enum expected in `market-api` but not listed in java-conventions.md | Medium | Add `TimeInForce` enum to java-conventions.md class table |
| T-4 | Domain Model | TradingMode, ParticipantRole enums | Referenced in domain model and config but no explicit Java enum classes documented | Low | Add to java-conventions.md when RFQ and market phases features are implemented |
| T-5 | Features | 025, 026, 027, 028, 029 | ~~No tech module mapping~~ **RESOLVED 2026-04-04:** All five features have complete tech designs with class inventories, AC mappings, and concurrency notes | None | — |
| T-6 | API Contracts | TradeCaptureReport (AE) | Producer class for drop copy not yet identified | Medium | Design as part of Feature 017 implementation |
