# Electronic Market — Coding Conventions

> Java class names, package structure, data structure choices, and naming conventions. See [../../system-design/system/domain-model.md](../../system-design/system/domain-model.md) for language-agnostic concept definitions.

---

## 1. Naming Conventions

| Element | Convention | Example |
|---------|-----------|---------|
| Packages | `com.soliscode.market.{module}` | `com.soliscode.market.api`, `com.soliscode.market.session` |
| Modules | `market-{name}` | `market-api`, `market-session` |
| Classes | PascalCase | `ClobMatchingEngine`, `OrderContextStore` |
| Interfaces | PascalCase, no `I` prefix | `MatchingEngine`, `Transport<C,E>`, `Codec<C,E>` |
| Enums | PascalCase class, UPPER_SNAKE values | `Side.BUY`, `ExecType.PARTIAL_FILL` |
| Constants | UPPER_SNAKE_CASE, the logger too (Checkstyle `ConstantName`, T-0371) | `METADATA_LENGTH`, `private static final Logger LOG` |
| Classes with `main()` | named `*Main` or `*Application` (Checkstyle `UncommentedMain`, T-0371) | `OrchestratorMain`, `MarketApplication` |
| SBE field IDs | Numeric, sequential per message | `commandType=1`, `sessionId=2`, `instrumentId=3` |
| Methods, main and test code | camelCase, `^[a-z][a-zA-Z0-9]*$`, no underscores (Checkstyle `MethodName`) | `matchIncoming`, `shouldRejectOrderWhenPriceIsZero` |
| Test methods | camelCase name, with the readable sentence in `@DisplayName` | `@DisplayName("should reject order when price is zero")` on `shouldRejectOrderWhenPriceIsZero()` |

**Test method names (T-0370):** Checkstyle's `MethodName` holds in test code as well as main code, as soliscode-parent requires. A test method has a plain camelCase name, and the sentence it reads as goes in `@DisplayName`. A method marked `@Override` keeps the name of the method it overrides. Name a test by what it shows (`aCancelOfAFilledOrderIsTooLate`) or as `shouldXWhenY`; never `should_x_when_y`.

**orderId assignment:** upper 16 bits = `sessionId` (assigned at Logon); lower 48 bits = per-session monotonic counter.

**sessionId allocation and wrap-around:** `MarketAcceptor` maintains a global `AtomicInteger` counter. On each Logon, the low 16 bits of `getAndIncrement()` become the new `sessionId`. Value 0 is reserved (skipped). After 65,535 Logons the counter wraps; the allocator skips any value that is currently in use by an active session or present in the `PendingCancelAll` registry. This prevents sessionId collision with sessions that are still live or still draining cancel-on-disconnect events.

**instrumentId mapping:** symbols mapped to `int` IDs at startup from config. `FIXTranslator` looks up symbol from inbound FIX `Symbol` field.

## 2. Class Organization by Module

### market-api — Shared domain types and interfaces

| Module | Class / Interface | Responsibility |
|--------|-------------------|---------------|
| market-api | `MatchingCommand` | Flyweight over a `DirectBuffer`; carries matching-critical fields |
| market-api | `MatchingEvent` | Flyweight over a `DirectBuffer`; carries fill/status fields |
| market-api | `OrderContext` | Plain Java record; holds all session-level fields |
| market-api | `MatchingEngine` | Interface: `submit(MatchingCommand) → List<MatchingEvent>`; the returned list is a pre-allocated reusable internal list — caller must consume it before the next `submit()` call and must not hold a reference beyond the current invocation |
| market-api | `Transport<C,E>` | Interface: `send(C)` / `receive() → E` |
| market-api | `Codec<C,E>` | Interface: `encode(C, DirectBuffer)` / `decode(DirectBuffer) → E` |
| market-api | `Side` | Enum: `BUY`, `SELL` |
| market-api | `OrderType` | Enum: `LIMIT`, `MARKET`, `IOC`, `FOK`, `STOP`, `STOP_LIMIT` |
| market-api | `ExecType` | Enum: `NEW`, `PARTIAL_FILL`, `FILL`, `CANCELLED`, `REJECTED`, `REPLACE`, `EXPIRED` |
| market-api | `SortedLongKeyMap<V>` | Allocation-free sorted map from `long` keys to values; backed by a pre-allocated parallel array pair (`long[]` keys, `V[]` values) with binary-search insert and `System.arraycopy` shift; O(log N) lookup, O(N) insert/remove (acceptable for N < ~500 active price levels), O(1) best-key access (`firstKey()`/`lastKey()`); cache-line-friendly sequential iteration for depth traversal; no heap allocation after construction; lives in `market-api` with no domain dependencies. Note: `SortedLongKeyMap` uses cursor/index-based iteration — no `Iterator` object is allocated during traversal. The iteration pattern uses a primitive index variable advancing over the backing arrays. The hot-path traversal (`checkTriggers`, depth snapshot, stop-list scan) is allocation-free. Callers must not share a cursor across threads; each traversal must use its own local index variable. |
| market-api | `TimeInForce` | Enum: `DAY`, `GTC`, `IOC`, `FOK`, `GTD` |
| market-api | `TradingMode` | Enum: `ORDER`, `RFQ`, `BOTH` — per-instrument execution mode (default `ORDER`) |
| market-api | `ParticipantRole` | Enum: `REQUESTER`, `DEALER`, `BOTH` — RFQ role for `DealerRouter` eligibility |
| market-api | `CommandType` | Enum: `NEW_ORDER(1)`, `CANCEL(2)`, `CANCEL_REPLACE(3)`, `CANCEL_ALL(4)`, `STATE_TRANSITION(5)`, `KILL_SWITCH_SESSION(6)`, `KILL_SWITCH_FIRM(7)`, `KILL_SWITCH_ACCOUNT(8)`, `CLOSE_DAY(9)` (T-0523; was `EOD_CUT`), `RESET(10)`, `CANCEL_ALL_DAY(11)`, `KILL_SWITCH_RELEASE(12)`, `BREACH_LEVEL(13)`, `BREACH_RELEASE(14)` |
| market-api | `EventType` | Enum: `EXEC_REPORT(1)`, `BOOK_CHANGED(2)`, `PRICE_REFERENCE(3)`, `BUST_CORRECTION(4)`, `PHASE_CHANGE(5)`, `KILL_SWITCH_ACK(6)`, `DAY_CLOSED(7)` (T-0523; was `EOD_CUT`), `BEST_PRICES(8)`, `BREACH_LEVEL_ACK(9)`, `BREACH_RELEASE_ACK(10)`, `STATE_ACK(11)` (T-0523) |
| market-api | `DayClose` | T-0523 (ADR 061): the outcomes of a `CLOSE_DAY` (`ALREADY`, `CLOSED`, `STARTED`, `ALREADY_AT_START`) and the reading of a `DAY_CLOSED` record; `endsDay` (closed only) |
| market-api | `VenueCommandIds` | T-0523 (ADR 061): a venue command id, `[0:1][producer:12][count:51]`, in the command's `orderId`; 0 is none |
| market-api | `AdminCommandType` | Enum: values 1–26 per Rule AD-9; helpers `isSequenced()`, `isStateMutating()`, `isRateLimited()`, `isKillSwitch()` |
| market-api | `AdminResponseStatus` | Enum: `OK(0)`, `ERROR(1)`, `INVALID_STATE(2)`, `NOT_FOUND(3)`, `TIMEOUT(4)`, `NOT_LEADER(5)`, `UNAUTHORIZED(6)`, `BAD_REQUEST(7)`, `RATE_LIMITED(8)` |
| market-api | `NanosecondClock` | Interface: `long nanoTime()` — abstraction for Feature 028 audit timestamps; `System.nanoTime()` default impl; `ControllableNanosecondClock` for testing |
| market-api | `AuditRejectionNotification` | Interface: session-layer rejection record for Feature 028 rejection log; carries `orderId`, `clOrdId`, `receiptTimestampNs`, `rejectReason` |
| market-api | `CancelReasonCode` | Enum: 12 values for Feature 028 audit trail cancel reason classification |
| market-api | `FillRecordStore` | Interface: lookup fill records by `TradeReportID` for Feature 022 bust/correction eligibility |
| market-api | `SequencerInjectionPort` | Interface: `InjectionResult inject(ByteBuffer frame)` — used by `market-eod` to inject `EOD_CUT` marker into the sequencer log (Feature 029). Not built: T-0247 removed it, and T-0523 replaced `EOD_CUT` by `CLOSE_DAY` |
| market-api | `InjectionResult` | Record: `sequenceNumber`, `status` — returned by `SequencerInjectionPort.inject()` |
| market-api | `PegType` | Enum: `BID_PEG`, `ASK_PEG`, `MID_PEG` — peg order reference side (Feature 025) |
| market-api | `LeaseManager` | Interface: `tryAcquire() → long` / `heartbeat(token)` / `release(token)` / `isHeld() → boolean` / `currentFencingToken() → long`; fencing token is monotonically increasing across all acquisitions |
| market-api (`com.soliscode.market.api.features`) | `MarketFeatureSet` | Immutable record holding 13 `EnumSet<*Feature>` fields; one `supports(...)` overload per enum type. Allocation-free, lock-free hot-path lookup. Spring bean produced by `FeatureCatalogConfiguration` (Feature 034) |
| market-api (`com.soliscode.market.api.features`) | `FeatureStatus` | Sealed interface with `Implemented` and `Unimplemented(String taskId)` records; identifies whether a catalog value is wired through to the runtime or merely declared (Feature 034) |
| market-api (`com.soliscode.market.api.features`) | `FeatureCategory` | Enum naming the 13 catalog categories: `ORDER_TYPES`, `TIME_IN_FORCE`, `SIDES`, `PEG_TYPES`, `EXEC_INST`, `MASS_OPERATIONS`, `QUOTE_MANAGEMENT`, `CROSS_AND_MULTILEG`, `POST_TRADE`, `MARKET_DATA`, `PRE_TRADE`, `SESSION_LAYER`, `AUXILIARY_CHANNELS` |
| market-api (`com.soliscode.market.api.features`) | `CatalogValue` | Marker interface implemented by every category enum; declares `status()`, `category()`, `name()` |
| market-api (`com.soliscode.market.api.features`) | `OrderTypeFeature` | Enum: `LIMIT`, `MARKET`, `STOP`, `STOP_LIMIT`, `ICEBERG`, `PEGGED` (implemented); `MOO`, `LOO`, `MOC`, `LOC` (unimplemented T-0025); `TRAILING_STOP`, `DISCRETIONARY`, `OCO`, `BRACKET` (unimplemented T-0030) |
| market-api (`com.soliscode.market.api.features`) | `TifFeature` | Enum: `DAY`, `GTC`, `IOC`, `FOK`, `GTD` (implemented); `OPG`, `CLO` (unimplemented T-0025); `GTX` (unimplemented, reserved) |
| market-api (`com.soliscode.market.api.features`) | `SideFeature` | Enum: `BUY`, `SELL` (implemented); `SELL_SHORT`, `SELL_SHORT_EXEMPT` (unimplemented T-0026). Distinct from the long-standing `Side` enum used on the matching path — `SideFeature` exists only to enumerate venue capability |
| market-api (`com.soliscode.market.api.features`) | `PegTypeFeature` | Enum: `PRIMARY`, `MIDPOINT`, `MARKET`, `BID_ASK` (implemented); `LAST` (unimplemented T-0030). Distinct from `PegType` (matching-engine reference side) |
| market-api (`com.soliscode.market.api.features`) | `ExecInstFeature` | Enum: `AON`, `PDI`, `DNI`, `DNR`, `SUSPEND`, `CINB` (all unimplemented T-0028) |
| market-api (`com.soliscode.market.api.features`) | `MassOpFeature` | Enum: `MASS_CANCEL`, `MASS_STATUS`, `MASS_ACTION` (all unimplemented T-0029) |
| market-api (`com.soliscode.market.api.features`) | `QuoteFeature` | Enum: `RFQ`, `QUOTE_STATUS_REQUEST` (T-0303) (implemented); `RFS` (unimplemented T-0018); `MASS_QUOTE` (unimplemented T-0032) |
| market-api (`com.soliscode.market.api.features`) | `CrossMultilegFeature` | Enum: `CROSS`, `MULTILEG`, `SECURITY_DEFINITION_REQUEST` (all unimplemented T-0031) |
| market-api (`com.soliscode.market.api.features`) | `PostTradeFeature` | Enum: `ALLOCATION`, `CONFIRMATION`, `MULTI_LEG_TRADE_CAPTURE` (all unimplemented T-0033) |
| market-api (`com.soliscode.market.api.features`) | `MarketDataFeature` | Enum: `SNAPSHOT` (implemented); `INCREMENTAL` (implemented Feature 026); `SECURITY_STATUS`, `TRADING_SESSION_STATUS`, `LULD_STATUS` (unimplemented T-0035) |
| market-api (`com.soliscode.market.api.features`) | `PreTradeFeature` | Enum: `SELF_MATCH_PREVENTION` (unimplemented T-0027); `SHORT_SALE_PRICE_TEST` (unimplemented T-0026); `PRICE_BAND`, `POSITION_LIMITS`, `DAILY_VOLUME_LIMITS`, `OPEN_EXPOSURE_LIMITS`, `RATE_LIMITING`, `DUPLICATE_CLORDID_CHECK` (implemented); `WASH_TRADE_PREVENTION` (unimplemented T-0027) |
| market-api (`com.soliscode.market.api.features`) | `SessionLayerFeature` | Enum: `RESEND_REQUEST`, `CANCEL_ON_DISCONNECT`, `MULTI_SESSION_PER_FIRM`, `OE_DIALECT_NEGOTIATION` (implemented); `PASSWORD_EXPIRY`, `TLS`, `FIXT_1_1` (unimplemented T-0034) |
| market-api (`com.soliscode.market.api.features`) | `AuxChannelFeature` | Enum: `DROP_COPY`, `ADMIN_FIX`, `ADMIN_REST` (all implemented; today's `market.drop-copy.enabled` / `market.admin.{fix,rest}.enabled` are deprecation aliases) |

### market-transport — Transport and codec implementations

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-transport | `InProcessTransport` | JCTools `MpscArrayQueue` (inbound) + per-session `SpscArrayQueue` (outbound); no codec |
| market-transport | `SocketTransport` | NIO TCP client/server; length-prefixed byte frames; delegates to configured `Codec` |
| market-transport | `HighPerfTransport` | Aeron IPC or UDP; delegates to configured `Codec`; text codec not supported |
| market-transport | `SequencerLogTransport` | Chronicle Queue tailer used by the matching layer (primary and standby) to read `SequencedCommand` frames from the sequencer's log; Topology B/C only |
| market-transport | `SbeCodec` | SBE-generated flyweight encoders/decoders over pre-allocated `DirectBuffer`s; zero allocation |
| market-transport | `TextCodec` | Jackson-based key=value encoder; for development and debugging |

### market-session — FIX session layer

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-session | `MarketAcceptor` | QFJ `Application` implementation; owns session factory, acceptor sockets (ports A, B, C); manages sessionId allocation; gates Logon until recovery is complete |
| market-session | `SessionHandler` | Per-session QFJ callback handler; routes inbound FIX messages to `FIXTranslator`; drains per-session outbound SPSC queue to send FIX responses |
| market-session | `FIXTranslator` | Translates FIX `Message` to `MatchingCommand` or `RfqCommand`; validates required fields; assigns `orderId`; invokes `PreTradeValidator`; maps FIX enums to domain enums; runs the feature-catalog field-level gates for `OrdType` / `TimeInForce` / `Side` / `PegPriceType` / `ExecInst` (Feature 034) |
| market-session (`com.soliscode.market.session.features`) | `SessionMsgTypeFeatureMap` | Static immutable `Map<String, CatalogValue>` from business-port FIX `MsgType` (e.g. `q`, `R`, `AB`, `J`) to its catalog entry; one `lookup()` method; consulted by `SessionHandler.onMessage` and `MarketDataRequestHandler` (Feature 034) |
| market-session | `PreTradeValidator` | Applies pre-trade checks in defined order (step 0 kill switch + 29 rules); first failure produces rejection; single-threaded per session |
| market-session | `ExecutionReportBuilder` | Translates `MatchingEvent` → FIX `ExecutionReport`; assigns OrderID/ExecID; computes AvgPx; updates `OrderContext`; feeds `LastTradePriceCache` and `BestPriceCache`; calls `OrderToTradeMonitor.recordTrade()` on fills |
| market-session | `TradeCaptureReportBuilder` | Builds FIX `TradeCaptureReport` (MsgType=AE) from fill events for drop copy; constructs NoSides group with both counterparty sides |
| market-session | `DropCopyDispatcher` | Routes `TradeCaptureReport` messages to all active drop copy sessions for the relevant firm(s) via per-session MPSC queues |
| market-session | `DropCopySessionState` | Per-registered drop copy session holder: `sessionId`, `firmId`, per-session `MpscArrayQueue<quickfix.Message>` |
| market-session | `DropCopyConsumerThread` | Single daemon thread (T-DC) drains all DC session MPSC queues in round-robin; calls `Session.sendToTarget()`; created only when at least one `DROP_COPY` session is configured |
| market-session | `CancelOnDisconnectHandler` | Encapsulates cancel-on-disconnect logic triggered from `onLogout()`; constructs `CancelAll` commands and dispatches to all shards |
| market-session | `DuplicateEventFilter` | Per-shard `eventSeqNo` high-water mark array; discards duplicate `MatchingEvent`s after matching-layer failover |
| market-session | `OrderContextStore` | Thread-safe map of `orderId → OrderContext`; secondary index `clOrdId → orderId`; in Topology B/C backed by Chronicle Queue log |
| market-session | `SessionDispatcher` | Routes `MatchingCommand`s to the correct sequencer `Transport` endpoint by `instrumentId`; holds one `Transport` per sequencer shard |
| market-session | `LastTradePriceCache` | `LongHashMap<LastTradeEntry>` keyed on `instrumentId`; two venue-segmented price slots (`clobLastPx`, `rfqLastPx`) and `lastUpdateSource`; per-session, lock-free |
| market-session | `BestPriceCache` | `LongHashMap<BestPrices>` keyed on `instrumentId`; updated from `PriceReference` events (eventType=3); per-session, lock-free |
| market-session | `MarketStateManager` | Shared open/closed flag; set by `TradingScheduler`; read by `PreTradeValidator` |
| market-session | `GtdExpiryMonitor` | `PriorityQueue<GtdEntry>` sorted by `expireAt`; dedicated low-priority thread; synthesizes `Cancel` commands for expired GTD orders |
| market-session | `SessionEventLogWatermark` | Reads/writes durable watermark of last processed matching-layer event log position |
| market-session | `EventLogCatchUpReader` | On startup: reads matching-layer event log from watermark to tail; passes events to `ExecutionReportBuilder`; primes `DuplicateEventFilter` at completion |
| market-session | `QuiescenceMonitor` | Tracks command submission rate, active RFQ count, and outbound queue depths; fires when all quiescence conditions hold for `min-quiet-seconds` |
| market-session | `ReferencePriceStore` | Interface: `loadInto(LastTradePriceCache)` / `persist(LastTradePriceCache)` |
| market-session | `FileReferencePriceStore` | CSV-backed `ReferencePriceStore` implementation |
| market-session | `JdbcReferencePriceStore` | JDBC-backed `ReferencePriceStore`; reads/writes `market_reference_prices` table |
| market-session | `SessionTradingStateCache` | `ConcurrentHashMap<Integer, PhaseSnapshot>` keyed on `instrumentId`, where `PhaseSnapshot` is an immutable record `(TradingState state, AuctionSubPhase subPhase, long auctionUncrossDeadlineNanos, long updatedNanos)`. Cross-session-readable cache of per-instrument trading state (phase, sub-phase, uncross deadline, circuit breaker). Updated by `SessionHandler` on receipt of the matching-emitted `PHASE_CHANGE` event (Feature 035, TD-20, TD-21); read by `PreTradeValidator`. API: `PhaseSnapshot snapshot(int instrumentId)`, `TradingState getState(int instrumentId)` (back-compat), `AuctionSubPhase getSubPhase(int instrumentId)`, `long getAuctionUncrossDeadlineNanos(int instrumentId)`, `void updateFromPhaseChange(int instrumentId, TradingState, AuctionSubPhase, long deadlineNanos, long transitionNanos)`. |
| market-session | `AccountRegistry` | Maps FIX `Account` (tag 1) to compact int32 `accountId`; backed by `Object2IntHashMap<String>`; immutable after startup |
| market-session | `ParticipantRegistry` | Maps `SenderCompID/TargetCompID` to `firmId` and session metadata; immutable after startup |
| market-session | `FirmRegistry` | Maps integer `firmId` to firm metadata; immutable after startup |
| market-session | `FirmConfigLoader` | Loads firm and participant config from JDBC or YAML at startup; populates `FirmRegistry` and `ParticipantRegistry` |
| market-session | `DealerListLoader` | Loads per-instrument RFQ dealer allowlists from YAML (`market.instruments[].rfq.dealers`) or JDBC (`rfq_dealer_allowlist` table); builds `DealerRouter` data |
| market-session | `MutableRfqCommand` | Mutable POJO implementing `RfqCommand`; used by `FIXTranslator` for FIX→domain translation of QuoteRequest/Quote/QuoteCancel/QuoteResponse |
| market-session | `TradePairingCoordinator` | Pairs aggressor + passive fill events for drop-copy `TradeCaptureReport` construction; runs on the `SessionResponsePoller` thread |
| market-session | `ExposureReleaseHandler` | Releases open-order exposure on terminal events (fill/cancel/reject); runs on the `SessionResponsePoller` thread |
| market-session | `RfqResponsePoller` | Drains the RFQ outbound `MpscArrayQueue`; builds FIX messages (QuoteStatusReport 35=AI, ExecutionReport 35=8) and delivers via `Session.sendToTarget` |
| market-session | `DropCopyFIXAcceptor` | Manages the QFJ `ThreadedSocketAcceptor` for the dedicated drop-copy FIX port (port C) |
| market-session | `SessionRateLimitContextFactory` | Creates per-session `WeightedTokenBucket` + `OrderToTradeMonitor` at logon; supports eager + lazy firm-bucket creation |
| market-session | `InstrumentRegistry` | Maps FIX `Symbol` (tag 55) to integer `instrumentId`; holds per-instrument config; immutable after startup |
| market-session | `PendingCancelAllRegistry` | Tracks sessionIds with in-flight `CancelAll` commands; prevents Logon until all pending cancels are resolved |
| market-session | `ExecIdGenerator` | Generates monotonically increasing `ExecID` (tag 17); counter persisted across restarts |
| market-session | `TradeReportIdGenerator` | Generates monotonically increasing `TradeReportID` (tag 571) for `TradeCaptureReport` messages |
| market-session | `KillSwitchRegistry` | Thread-safe sets of blocked sessions, firms, and accounts; checked at `PreTradeValidator` step 0; initialized empty on every process start |
| market-session | `KillSwitchNotifier` | Constructs and sends FIX `TradingSessionStatus` (35=h) for kill switch activation and release notifications |
| market-session | `AdminCommandHandler` | Handles session-layer admin commands from `AdminTransport`; processes `BLOCK_TARGET`, `UNBLOCK_TARGET`, halt/resume, and other session-layer admin types |
| market-session | `ParticipantSuspensionRegistry` | `CopyOnWriteArraySet<String>` of suspended `SenderCompID` strings; checked by `PreTradeValidator`; written by `SessionAdminCommandHandler` |
| market-session | `SessionAdminCommandHandler` | Handles `SUSPEND_PARTICIPANT`, `UNSUSPEND_PARTICIPANT`, `QUERY_ALL_SESSIONS`, `QUERY_SESSION_DETAIL`, `QUERY_PARTICIPANT`, `QUERY_SYSTEM_HEALTH`; reads `ParticipantSuspensionRegistry`, `OrderContextStore`, and session rate-limit state |
| market-session | `WeightedTokenBucket` | Per-session continuous fractional token bucket; allocation-free after construction; single-threaded (session thread only) |
| market-session | `ThrottleQueue` | Per-session ring of pre-allocated 2,048-byte slots holding over-limit messages in arrival order; single-threaded (session thread only) |
| market-session | `RateLimitSettings` | The throttle's venue defaults, `volatile` fields with one atomic generation per concern; written by the admin command thread, read by session threads |
| market-session | `MessageWeightTable` | Immutable lookup table mapping FIX `MsgType` to consumption weight; loaded from config at startup |
| market-session | `OrderToTradeMonitor` | Per-session rolling-window order-to-trade ratio tracker using a pre-allocated circular buffer of second-granularity slots |
| market-session | `RateLimitChecker` | The arrival-order gate and the step-11 check: bucket, throttle action, queue bounds, disconnection count, warning threshold, and OTR check |
| market-session | `SessionRateLimitContext` | Per-session throttle state (bucket, queue, breach counter, warning, `OrderToTradeMonitor` when OTR is on); created at Logon whatever the master switch says, discarded at Logout |
| market-session | `PasswordAuthenticator` | Verifies FIX Password (tag 554) against bcrypt hashes from `market_sessions` JDBC table (Rule S-07); immutable after startup |
| market-session | `CertificateCompIdValidator` | Validates client certificate CN matches SenderCompID when mTLS enabled (Rule S-08); stateless |
| market-session | `AuthFailureThrottler` | Tracks consecutive auth failures per SenderCompID; enforces lockout after threshold (Rule S-09); thread-safe (`ConcurrentHashMap`) |
| market-session | `MutableAuditRejection` | Mutable POJO implementing `AuditRejectionNotification`; written to the shared rejection MPSC log for Feature 028 session-layer rejection records |
| market-session | `InMemoryFillRecordStore` | `FillRecordStore` implementation for Topology A (in-memory `LongHashMap<FillRecord>`) used by Feature 022 bust/correction |
| market-session | `JdbcFillRecordStore` | `FillRecordStore` implementation for Topology B/C (JDBC-backed) |
| market-session | `BustCorrectionCommandHandler` | Handles bust/correction admin commands at the session layer: validates eligibility, adjusts risk accumulators, emits execution reports (Feature 022) |

### market-sequencer — Sequencer layer

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-sequencer | `SequencerProcessor` | Single-threaded event loop per shard; drains inbound `MpscArrayQueue`; assigns sequence numbers; delegates to `SequencerLogWriter` |
| market-sequencer | `SequencerLogWriter` | Appends `SequencedCommand` frames (8-byte sequence number header + original payload bytes verbatim) to Chronicle Queue; no-op in Topology A |
| market-sequencer | `SequenceNumberStore` | Reads/writes last-assigned sequence number to a metadata file; read on restart to resume from the correct position |
| market-sequencer | `SequencerAdminCommandHandler` | Processes AdminCommand frames after sequencing; validates fencing token on state-mutating commands; delivers synchronous AdminResponse |
| market-sequencer | `EmbeddedSequencer` | Topology A in-process counter assigning sequence numbers without separate thread or durable logging; uses same inbound interface as `SequencerProcessor` |
| market-sequencer | `SequencerMetrics` | Static constants defining Agrona counter slot names and helper methods to claim slots from `CountersManager` |
| market-sequencer | `FrameEnvelope` | Record wrapper for inbound MPSC queue elements: `frameType`, payload `ByteBuffer`, optional `AdminCommand`, and response callback |

### market-matching — Matching layer

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-matching | `ClobMatchingEngine` | `MatchingEngine` implementation; price-time priority CLOB with configurable SMP, collar, cancel-replace priority, no-liquidity mode |
| market-matching | `OrderBook` | Manages bid/ask `SortedLongKeyMap<ArrayDeque<OrderEntry>>` structures; provides sweep iteration, depth traversal, insert/remove |
| market-matching | `OrderEntry` | Value object: `orderId`, `price`, `quantity`, `entryNanos`, `accountId`, `firmId`, `displayQty`, `minQty`; pooled |
| market-matching | `OrderEntryPool` | Fixed-size array-backed pool; `claim()` / `release()`; no allocation after construction |
| market-matching | `OrderState` | Minimal lifecycle record: `status`, `leavesQty`, `cumQty`, `sessionId`, `side`, `orderType`, `firmId`, `accountId`; pooled |
| market-matching | `OrderStatePool` | Fixed-size array-backed pool sized by `market.matching.order-state-pool-size` |
| market-matching | `OrderManager` | `LongHashMap<OrderState>` keyed on `orderId`; session/firm/account-to-order indexes for CancelAll and kill switch; pool management; IOC/FOK residual handling; delegates matching to `MatchingEngine` |
| market-matching | `StopList` | `SortedLongKeyMap<ArrayDeque<StopEntry>>` for buy/sell stops; `checkTriggers(highPx, lowPx)` with cascade depth limit |
| market-matching | `StopEntry` | Value object: `orderId`, `stopPrice`, `orderType`, `limitPrice`, `side`, `quantity`, `accountId`, `firmId`, `sessionId`, `state`, `entryNanos`; pooled |
| market-matching | `StopEntryPool` | `StopEntry` objects are drawn from the same pre-allocated `OrderStatePool` as `OrderState` objects — this is a shared pool, not a separate pool. The pool is sized by `market.matching.order-state-pool-size`. No separate stop-list pool exists. |
| market-matching | `InstrumentProcessor` | Single-threaded owner; dispatches commands through `OrderManager` and `MatchingEngine`; handles `StateTransition` (commandType=5) and kill-switch (commandType=6/7/8) commands; emits events to transports; owns `StopList`, `BookChangedBufferPool`, `InstrumentStateStore`, `AuctionManager`, `CircuitBreakerMonitor`, `PostCloseManager`, `ClosingPriceStore` |
| market-matching | `MdSbeInstrumentRouter` | Strips sequence header from `SequencedCommand`; routes MatchingCommand payloads to owning `InstrumentProcessor` by `instrumentId % poolSize`; routes AdminCommand frames (templateId=7) to `AdminCommandProcessor`; broadcasts `CANCEL_ALL` and `KILL_SWITCH_*` to all processors |
| market-matching | `MatchingThreadPool` | Creates and manages matching threads; assigns instruments; lifecycle management |
| market-transport | `MutableMatchingCommand` | Mutable POJO implementing `MatchingCommand`; canonical location is `market-transport` (`com.soliscode.market.transport.inprocess`). Used by `InProcessTransport` as the object-reference exchange currency in Topology A, and by `InstrumentProcessor` for synthetic stop-trigger commands (injected by `market-app`) |
| market-transport | `MutableMatchingEvent` | Mutable POJO implementing `MatchingEvent`; pre-allocated and reused per `InstrumentProcessor` (injected by `market-app`). Canonical location is `market-transport` |
| market-transport | `MutableBookChanged` | Mutable POJO implementing `BookChanged`. Canonical location is `market-transport` |
| market-transport | `MutablePriceReference` | Mutable POJO implementing `PriceReference`. Canonical location is `market-transport` |
| market-matching | `BookChangedBufferPool` | Per-instrument `SpscArrayQueue` of pre-allocated buffers for BookChanged events |
| market-matching | `EventLogWriter` | Chronicle Queue appender for MatchingEvents; no-op in Topology A |
| market-matching | `WatermarkStore` | Metadata file read/write for last processed sequencer-log position |
| market-matching | `SnapshotWriter` | Serialises OrderBook + StopList per instrument to disk periodically |
| market-matching | `SnapshotLoader` | Reads snapshot files on startup; rebuilds OrderBook + StopList |
| market-matching | `SequencerLogReplayer` | Replays sequencer log from snapshot position; skips `seqNo <= lastApplied` |
| market-matching | `InMemoryLeaseManager` | `LeaseManager` for Topology A |
| market-matching | `EtcdLeaseManager` | `LeaseManager` for Topology B/C |
| market-matching | `LeaseHolder` | Background heartbeat thread; gates event routing and synthetic command submission |
| market-matching | `InstrumentStateStore` | `LongHashMap<TradingState>` keyed on `instrumentId`; per-instrument trading state, sub-phase, and daily intraday auction count; single-threaded (matching thread only); owns `transition(instrumentId, targetState)` called by `AdminCommandProcessor` |
| market-matching | `AuctionManager` | Orchestrates uncrossing for OPENING_AUCTION, CLOSING_AUCTION, and INTRADAY_AUCTION; calls `AuctionStrategy.uncross()` then synthesises fill commands |
| market-matching | `MaxVolumeAuctionStrategy` | Stateless `AuctionStrategy`: max-volume price selection with minimum-surplus / reference-price / high-price tie-breaking (Rule AU-2) |
| market-matching | `MaxVolumeMidpointAuctionStrategy` | Stateless `AuctionStrategy`: max-volume with midpoint tie-breaking (Rule AU-3) |
| market-matching | `CircuitBreakerMonitor` | Checks fill prices against the configured band after each sweep; sets circuit breaker flag; tracks cooldown and daily cap |
| market-matching | `PostCloseManager` | Validates orders in POST_CLOSE state against closing price rules; delegates to `ClosingPriceStore` |
| market-matching | `ClosingPriceStore` | Pre-allocated `long[]` indexed by `instrumentId`; records official closing price; reset at day start |
| market-matching | `AdminCommandProcessor` | Applies sequenced admin commands from `MdSbeInstrumentRouter`; handles instrument state transitions (`InstrumentStateStore.transition()`) and kill-switch commands (`OrderManager.cancelAllForSession/Firm/Account()`); runs on admin-designated matching thread (thread 0 by convention) |
| market-matching | `StandbyLagMonitor` | Periodically reads sequencer log tail and `InstrumentProcessor.lastAppliedSeqNo`; logs WARN and increments metric when lag exceeds threshold |
| market-matching | `MatchingHaMetrics` | Static constants for Agrona counter slot names related to HA |
| market-matching | `IcebergPriorityMode` | Enum: `SAME_PRIORITY` (immediate refill at tail) or `DISPLAY_FIRST` (defer refill until all displayed orders at price level consumed) |
| market-matching | `IcebergDisplayChangePriority` | Enum: `RESET` (re-insert at tail on display clip change) or `PRESERVE` (update in place) |
| market-matching | `IcebergHiddenChangePriority` | Enum: `RESET` or `PRESERVE` for hidden-reserve-only cancel/replace changes |
| market-matching | `DormantPegList` | Holds peg orders in dormant state (no opposing liquidity); re-activates on book change (Feature 025) |
| market-matching | `DormantEntry` | Value object: orderId, pegType, pegOffset; pooled in `DormantEntryPool` |
| market-matching | `DormantEntryPool` | Pre-allocated pool of `DormantEntry` instances; sized by `market.matching.order-state-pool-size` |
| market-matching | `FillEntry` | Per-fill record for bust/correction eligibility lookup (Feature 022); pooled in `FillEntryPool` |
| market-matching | `FillEntryPool` | Pre-allocated pool of `FillEntry` instances; sized by `market.matching.fill-entry-pool-size` |

### market-rfq — RFQ engine

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-rfq | `RfqEngine` | Top-level; owns the `RfqCommandConsumer` loop; dispatches each command to an `RfqProcessor` keyed on `rfqId` |
| market-rfq | `RfqProcessor` | Per-RFQ state machine: OPEN → QUOTES_PRESENTED → NEGOTIATING → EXECUTED \| EXPIRED \| CANCELLED. Instances are pre-allocated into `RfqProcessorPool` (a fixed-capacity `ArrayDeque`); claimed on `NEW_RFQ` command arrival and returned to the pool on terminal state. Pool size is `market.rfq.max-concurrent-rfqs` (default 1024). On pool exhaustion, the `NEW_RFQ` command is rejected with `QuoteRequestReject (35=AG)` — no heap allocation occurs |
| market-rfq | `RfqRegistry` | `LongHashMap<RfqProcessor>` mapping `rfqId → RfqProcessor`; entries removed on terminal state |
| market-rfq | `QuoteWindowManager` | Holds the active `QuoteWindowStrategy`; timer deadlines recorded as absolute epoch-millisecond timestamps (`System.currentTimeMillis()`); the timer thread calls `currentTimeMillis()` once per batch loop iteration — not `nanoTime()`, since quote-window granularity is seconds, not nanoseconds; fires window-close signals via `RfqTimerCommandPublisher` |
| market-rfq | `PerQuoteExpiryMonitor` | `PriorityQueue<(validUntilEpochMs, quoteId, rfqId)>` on the same timer thread; fires `QUOTE_EXPIRED` synthetic commands via `RfqTimerCommandPublisher` |
| market-rfq | `RfqTimerCommandPublisher` | In primary role: submits synthetic `RfqCommand` frames (`WINDOW_EXPIRED`, `QUOTE_EXPIRED`) to the RFQ sequencer when a timer fires; uses `PriorityBlockingQueue` for thread safety between engine thread (producer) and timer thread (consumer) |
| market-rfq | `RfqTimerThread` | Dedicated daemon thread calling `RfqTimerCommandPublisher.fireExpired` every 50ms; submits synthetic timer commands to the engine's inbound MPSC queue |
| market-rfq | `RfqTimerStateTracker` | In standby role: records timers as `FIRED_PENDING` when they fire; on lease acquisition submits all `FIRED_PENDING` timer commands before resuming log tailing |
| market-rfq | `RfqLeaseHolder` | In Topology B/C: owns a `LeaseManager` (lease key namespaced `market/rfq/lease/shard-N`); heartbeats on a background thread; exposes `isHeld()` and `currentFencingToken()` to `RfqEngine` |
| market-rfq | `RfqCommandConsumer` | Drains commands from the engine's inbound source via an injectable `DrainFunction`; in Topology A delegates to `InProcessTransport.drainCommands` |
| market-rfq | `RfqEventPublisher` | Offers `RfqEvent` messages to a shared `MpscArrayQueue` drained by `RfqResponsePoller`; checks `isHeld()` before each offer in Topology B/C |
| market-rfq | `QuoteTypeEnforcer` | Validates and normalises the `QuoteType` (tag 537) value on inbound `Quote` messages; applies the per-instrument or global configured default when the dealer omits the tag; rejects invalid values. |
| market-rfq | `QuoteCollector` | Per-RFQ quote set including per-dealer state; handles add, replace, withdraw, and pass |
| market-rfq | `QuoteSelector` | Applies the active `QuoteSelectionStrategy`; ranks `ACTIVE_TRADEABLE` quotes first |
| market-rfq | `DealerPolicy` | The engine's view of an instrument's dealer bounds and its disclosure model (`disclosure`, `anonymousMinDealers`); implemented in market-app (`RfqDealerPolicy`) |
| market-rfq | `DealerRouter` | Resolves eligible dealers from per-instrument allowlist or global DEALER set |
| market-rfq | `RfqTradeReporter` | On `TRADE_EXECUTED`, emits `RfqTradeEvent` to market data transport and `LastTradePriceUpdate` to session layer |
| market-rfq | `SelectionTimeoutMonitor` | Arms per-RFQ selection timer on entering QUOTES_PRESENTED; fires `SELECTION_TIMEOUT` synthetic command (dedicated thread T12) |
| market-rfq | `NegotiationTimeoutMonitor` | Arms per-RFQ negotiation timer on entering NEGOTIATING; fires `NEGOTIATION_TIMEOUT` synthetic command (dedicated thread T13) |
| market-rfq | `QuoteEntry` | Mutable value holder for single dealer quote within RFQ: quoteId, dealerSessionId, bidPrice, askPrice, quantity, quoteType, validUntilTime, state |

### market-marketdata — Market data broadcast

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-marketdata | `BookChangeConsumer` | Tails the `BookChanged` event stream via `BookChangedLogTransport`; updates `DepthCacheStore`; triggers `SnapshotPublisher`; runs in both primary and standby roles |
| market-marketdata | `BookChangedLogTransport` | Chronicle Queue tailer (Topology B) or Aeron subscriber (Topology C) used by `BookChangeConsumer` to receive `BookChanged` events; replaces the in-memory queue used in Topology A |
| market-marketdata | `DepthCacheStore` | `Int2ObjectHashMap<DepthCacheEntry>` (Agrona, int32 key = `instrumentId`); container for all per-instrument depth state; kept current in both primary and standby roles. `DepthCacheEntry` is the per-instrument object holding top-N bid and ask levels (N = `market.market-data.depth`). Use `Int2ObjectHashMap` — not `LongHashMap` — because `instrumentId` is int32 |
| market-marketdata | `MarketDataAcceptor` | Separate QFJ acceptor on port `market.market-data.port`; started only when the market data lease is held; manages subscriber sessions |
| market-marketdata | `SubscriptionRegistry` | Tracks which instruments each subscriber session has requested; rebuilt organically on reconnect — not replicated between primary and standby |
| market-marketdata | `SnapshotPublisher` | Sends `MarketDataSnapshotFullRefresh` (W) with up to `depth` bid and ask `NoMDEntries` groups to active subscribers; checks `isHeld()` before each write in Topology B/C |
| market-marketdata | `MarketDataLeaseHolder` | In Topology B/C: owns a `LeaseManager` (lease key `market/market-data/lease`); heartbeats on a background thread; exposes `isHeld()` to gate `MarketDataAcceptor` startup and `SnapshotPublisher` writes |
| market-marketdata | `SnapshotEncoder` | Encodes `MarketDataSnapshotFullRefresh` body once per book change using the composed writer chain; writes into a pre-allocated encode buffer |
| market-marketdata | `TimeSeriesSink` | Interface: `write(MarketDataPoint)` / `writeBatch(List<MarketDataPoint>)` / `flush()` / `close()`; implemented by database-specific sink modules |
| market-marketdata | `MarketDataPoint` | Record: `instrumentId`, `timestampNanos`, depth arrays, optional field-group fields |
| market-marketdata | `BatchingTimeSeriesSink` | Wraps any `TimeSeriesSink`; accumulates data points; flushes on count or time threshold |
| market-marketdata | `SinkThread` | Dedicated thread draining the SPSC queue between market-data thread and `TimeSeriesSink`; delegates to `BatchingTimeSeriesSink` |
| market-marketdata | `FieldWriter` | Functional interface: `int write(byte[] buffer, int offset, DepthCacheEntry entry)` for appending FIX tag-value pairs per field group |
| market-marketdata | `FieldGroup` | Enum: `DEPTH`, `ORDER_COUNT`, `LAST_TRADE`, `TRADING_STATUS`, `SESSION_STATS` |
| market-marketdata | `DepthCacheEntry` | Per-instrument depth state: pre-allocated `long[]` arrays for bid/ask prices/quantities and optional field group fields |
| market-marketdata | `TradingStatusWriter` | `FieldWriter` implementation writing `SecurityTradingStatus` (tag 326) when `TRADING_STATUS` field group enabled |
| market-marketdata | `SessionStatsWriter` | `FieldWriter` implementation appending `MDEntryType=7/8/4/5/B` entries for high/low/opening/closing/volume when `SESSION_STATS` enabled |
| market-marketdata | `OrderCountWriter` | `FieldWriter` implementation appending `NumberOfOrders` (tag 346) to each depth entry when `ORDER_COUNT` enabled |
| market-marketdata | `LastTradeWriter` | `FieldWriter` implementation appending `MDEntryType=2` (Trade) entry with last trade price and quantity when `LAST_TRADE` enabled |

### market-sink-questdb — QuestDB time-series sink

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-sink-questdb | `QuestDbTimeSeriesSink` | `TimeSeriesSink` implementation using QuestDB ILP (InfluxDB Line Protocol) client |
| market-sink-questdb | `QuestDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="questdb")`; creates `QuestDbTimeSeriesSink` bean |

### market-sink-timescaledb — TimescaleDB time-series sink

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-sink-timescaledb | `TimescaleDbTimeSeriesSink` | `TimeSeriesSink` implementation using JDBC batch inserts to a TimescaleDB hypertable |
| market-sink-timescaledb | `TimescaleDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="timescaledb")`; creates `TimescaleDbTimeSeriesSink` bean |

### market-sink-influxdb — InfluxDB time-series sink

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-sink-influxdb | `InfluxDbTimeSeriesSink` | `TimeSeriesSink` implementation using InfluxDB v2 HTTP API with Line Protocol |
| market-sink-influxdb | `InfluxDbSinkAutoConfiguration` | `@Configuration` + `@ConditionalOnProperty(name="market.market-data.sink.type", havingValue="influxdb")`; creates `InfluxDbTimeSeriesSink` bean |

### market-metrics-prometheus — Prometheus metrics export

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-metrics-prometheus | `PrometheusMetricsAutoConfiguration` | `@Configuration` + `@ConditionalOnClass(PrometheusMeterRegistry.class)`; creates `PrometheusMeterRegistry` bean; serves metrics at `/actuator/prometheus` |

### market-metrics-statsd — StatsD metrics export

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-metrics-statsd | `StatsdMetricsAutoConfiguration` | `@Configuration` + `@ConditionalOnClass(StatsdMeterRegistry.class)`; creates `StatsdMeterRegistry` bean; pushes UDP datagrams at reporting interval |

### market-audit — Off-critical-path services

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-audit | `AuditEventConsumer` | Top-level event loop draining events from source; filters fill events; writes trade records via `TradeRecordWriter`; advances watermark; single-threaded; per-shard round-robin in Topology B/C |
| market-audit | `AuditEventLogWatermark` | Interface: reads/writes durable watermark per matching shard tracking last event log position successfully committed to trade records |
| market-audit | `FileAuditEventLogWatermark` | File-based `AuditEventLogWatermark` using atomic write-to-temp + rename; for Topology A and embedded environments |
| market-audit | `JdbcAuditEventLogWatermark` | JDBC-backed `AuditEventLogWatermark` persisting watermark to `audit_watermarks` table transactionally with trade record INSERT (Topology B/C) |
| market-audit | `AuditRecoveryCoordinator` | Startup catch-up logic for Topology B/C: reads watermark, opens Chronicle Queue tailer, drains to tail before live-tail mode |
| market-audit | `ShardTailerState` | Record grouping per-shard objects: shardId, `ExcerptTailer`, `JdbcAuditEventLogWatermark`, and `consecutiveCorrupt` counter for round-robin loop |
| market-audit | `TradeRecordWriter` | Interface: writes fill records to durable output with transactional watermark update support; fully asynchronous, never called from matching thread |
| market-audit | `FileTradeRecordWriter` | `TradeRecordWriter` implementation appending records to rolling log file (Topology A) |
| market-audit | `JdbcTradeRecordWriter` | `TradeRecordWriter` implementation writing to `market_trade_records` table with `INSERT...ON CONFLICT` idempotency (Topology B/C) |
| market-audit | `TradeRecord` | Immutable record: orderId, instrumentId, side, fillPrice, fillQuantity, cumulativeQuantity, leavesQuantity, timestampNanos |
| market-audit | `TradeRecordFormatter` | Formats `TradeRecord` into output representation (CSV or JSON Lines); pre-allocates `StringBuilder` |
| market-audit | `AuditMetrics` | Holds references to off-heap counter slot IDs for audit-specific metrics and per-shard lag gauges |
| market-audit | `AuditRecordWriter` | Writes per-order audit records with nanosecond timestamps to the audit store (Feature 028) |
| market-audit | `AuditOrderEvent` | Immutable record: orderId, instrumentId, clOrdId, receiptTimestampNs, executionTimestampNs, execType, side, price, quantity |
| market-audit | `AuditOrderEventMapper` | Maps `MatchingEvent` + `OrderContext` to `AuditOrderEvent`; extracts audit fields from the 136-byte event |
| market-audit | `RejectionLogTailerState` | Per-shard state for tailing the session-layer rejection log (Feature 028 rejection path) |

### market-admin — Operator admin process

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-admin | `AdminCommandRouter` | Routes `AdminCommand` to correct `AdminTransport` target; enforces two-step kill switch protocol (BLOCK_TARGET → KILL_SWITCH_*); fans out QUERY_SYSTEM_HEALTH |
| market-admin | `AdminCommandRateLimiter` | Per-connection token-bucket rate limiter: `market.admin.command-rate-limit` commands/s (default 20); kill switch and read-only queries exempt (Rule AD-17) |
| market-admin | `AdminCorrelationIdGenerator` | Thread-safe monotonic `AtomicLong` counter for `AdminCommand.correlationId` (Rule AD-9) |
| market-admin | `AdminIdempotencyEnforcer` | Applies non-idempotent-by-default policy (Rule AD-16); returns INVALID_STATE when target already in requested state; kill switch and unblock are idempotent exceptions |
| market-admin | `AdminStartupChecker` | On startup queries session layer `QUERY_BLOCKED`; emits WARN per blocked target for partial kill switch detection (Rule KS-15) |
| market-admin | `AdminFIXHandler` | QFJ `MessageCracker` subclass; translates FIX admin messages to `AdminCommand` and dispatches via `AdminCommandRouter`; runs the feature-catalog admin-MsgType gate via `AdminMsgTypeFeatureMap` (Feature 034) |
| market-admin (`com.soliscode.market.admin.features`) | `AdminMsgTypeFeatureMap` | Static immutable `Map<String, CatalogValue>` from admin-port FIX `MsgType` (e.g. `CA` for `MASS_ACTION`) to its catalog entry; one `lookup()` method; consulted by `AdminFIXHandler.onMessage` (Feature 034) |
| market-admin | `AdminRestController` | Spring `@RestController` implementing all `/admin/**` REST endpoints |
| market-admin | `AdminApplication` | Topology B/C standalone entry point; starts QFJ acceptor + REST server |
| market-admin | `AdminProperties` | Typed config record for all `market.admin.*` keys |
| market-admin | `AdminCommandLogger` | Structured audit log writer for every admin command; captures FIX CompID or REST username + source IP (Rule AD-14) |
| market-admin | `AdminInstrumentResolver` | Symbol-to-instrumentId lookup; loaded from `MarketProperties.instruments` at startup; immutable |
| market-admin | `AdminHealthAggregator` | Issues QUERY_SYSTEM_HEALTH to all transports in parallel; joins responses into single payload |
| market-admin | `AdminResponseConverter` | Converts `AdminResponse` → `ResponseEntity`; maps status codes to HTTP (OK→200, INVALID_STATE→409, NOT_FOUND→404, UNAUTHORIZED→401, BAD_REQUEST→400) |
| market-admin | `AdminResponseBody` | Immutable JSON success body record: status, command, instrument, sequenceNumber, timestamp |
| market-admin | `AdminErrorBody` | Immutable JSON error body record: status, code, message |
| market-admin | `AdminFIXAcceptor` | QFJ `Application` + `ThreadedSocketAcceptor` lifecycle wrapper for admin FIX port |
| market-admin | `AdminCompIdValidator` | Validates FIX Logon CompIDs against `market.admin.fix.authorized-comp-ids`; rejects unknown sessions |
| market-admin | `AdminFIXTranslator` | Static translation: `SecurityTradingStatus` / `UserRequestType` values → `AdminCommandType` |

### market-eod — End-of-day processing

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-eod | `EodController` | Settles a business date once every settlement source has the record that ends it (`settle`; T-0599, ADR 062: no saved cuts), and says whether a date is settled (`isSettled`; T-0523). The end-of-day run itself is `EndOfDayRun` in `market-app`, which sends `CLOSE_DAY` (T-0523, ADR 061) |
| market-eod | `EodProcessor` | Accumulates settlement positions from audit store/event log; writes settlement file; manages watermark |
| market-eod | `ContinuousSettlementJob` | Independent scheduled job for T+N settlement; runs on separate wall-clock schedule from the end-of-day cut |
| market-eod | `SettlementPositionAccumulator` | Per-`(accountId, instrumentId)` net position and gross traded quantity computation from fill events |
| market-eod | `SettlementFormat` | Interface: `write(SettlementData, Path)` — pluggable file format (default CSV); atomic temp-then-rename |
| market-eod | `DayEnds` | Where a settlement source's dates end, found from its day-end records and never saved (T-0599, ADR 062) |

### market-app — Spring Boot application (entry point and wiring)

| Module | Class | Responsibility |
|--------|-------|---------------|
| market-app | `MarketApplication` | `@SpringBootApplication` entry point; sets active Spring profile from `market.topology` |
| market-app | `TopologyAConfiguration` | `@Configuration @Profile("topology-a")`; wires all layers with `InProcessTransport`; no codec |
| market-app | `TopologyBCConfiguration` | `@Configuration` for topology-b and topology-c; wires `SocketTransport`/`HighPerfTransport`, `DurableTransport`, `SbeCodec` |
| market-app | `MarketProperties` | Typed nested Java record; all `market.*` config; populated by `MarketConfigLoader` |
| market-app | `MarketConfigLoader` | Interface: `MarketProperties load()`; two implementations |
| market-app | `YamlMarketConfigLoader` | `@ConditionalOnProperty(name="market.config.source", havingValue="YAML", matchIfMissing=true)` |
| market-app | `JdbcMarketConfigLoader` | `@ConditionalOnProperty(name="market.config.source", havingValue="JDBC")`; uses `JdbcTemplate` |
| market-app | `MarketConfigRepository` | JDBC operations for the four config tables; not instantiated when source is YAML |
| market-app | `MetricsConfiguration` | Allocates Agrona `CountersManager`; does not create registry beans (those are provided by `market-metrics-*` modules) |
| market-app | `MetricsReporter` | `@Component`; `@Scheduled` driven by `market.metrics.reporting-interval-seconds`; not created when disabled |
| market-app | `SnapshotScheduler` | `@Component`; `@Scheduled` driven by `market.persistence.snapshot-interval-seconds`; conditional on persistence enabled |
| market-app | `TradingScheduler` | `@Component`; two `@Scheduled` cron tasks (open, close); not created when trading-hours not configured |
| market-app | `RecoveryHealthIndicator` | `@Component` implementing Spring Boot `HealthIndicator`; `DOWN` until recovery complete |
| market-app | `MarketConfigValidator` | `@Component`; validates all `MarketProperties` constraints at context refresh (width-bps ≥ 1, pool-size ≥ max-resting-orders, required paths present, feature catalog dependency rules D-01..D-24, legacy alias contradictions); fails startup with batch error report |
| market-app | `MarketProperties.FeaturesConfig` | Nested record under `MarketProperties`; carries 13 `List<String>` fields (one per catalog category); `@ConstructorBinding` mandatory (Feature 034) |
| market-app | `FeatureCatalogConfiguration` | `@Configuration`; `@Bean MarketFeatureSet marketFeatureSet(MarketProperties)`; converts `List<String>` → `EnumSet<*Feature>` with misspelt-value detection |
| market-app | `FeatureSetValidator` | Plain Java collaborator of `MarketConfigValidator`; runs the 24-rule dependency-rule table; returns `List<String>` of violation messages |
| market-app | `LegacyFeatureAliasResolver` | `EnvironmentPostProcessor` registered via `META-INF/spring.factories`; bidirectionally projects between deprecated single-concern toggles and `market.features.*` keys at the bootstrap phase so `@ConditionalOnProperty` predicates see consistent values regardless of which key the operator wrote |
| market-app | `FeatureCatalogStartupBanner` | `@Component`; eager singleton; logs one INFO line per category at startup (`FEATURE_CATALOG <category>: [VALUES]`) |

## 3. Data Structure Conventions

| Use Case | Structure | Rationale |
|----------|-----------|-----------|
| Bid price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=`Long.MAX_VALUE - price` | Pre-allocated sorted array; O(1) best-price; allocation-free; cache-friendly depth traversal |
| Ask price levels | `SortedLongKeyMap<ArrayDeque<OrderEntry>>` key=price | Same structure; natural ascending key order = ascending ask price order |
| FIFO within price level | `ArrayDeque<OrderEntry>` | O(1) head/tail; no boxing |
| Order state by orderId | `LongHashMap<OrderState>` (Agrona) | Off-heap-friendly; no boxing; allocation-free after warmup |
| OrderContext by orderId | `LongObjectHashMap<OrderContext>` (Agrona) | Session-thread-only; avoids boxed `Long` key; allocation-free after warmup |
| clOrdId → orderId index | `HashMap<String, Long>` | Session-thread-only. `ClOrdID` (tag 11) is held as a `String` in `OrderContext`; it is never parsed as a number. Cancel and cancel-replace requests look up the corresponding `orderId` via this map and then discard the `String` reference after lookup. No interning or pooling is applied — `ClOrdID` values arrive once per order and are not on the allocation-free hot path. **v2 optimization:** replace with `Object2LongHashMap<String>` (Eclipse Collections / Agrona) to eliminate `Long` boxing on each put and return a primitive `long` on lookup, reducing pressure on the session thread's young-gen heap. **Remediation milestone:** migration to `Object2LongHashMap<String>` is targeted for v1.1. **Topology A constraint:** in Topology A all threads share a single JVM; `HashMap` allocation on the session thread increases GC pressure on the shared heap and can lengthen stop-the-world pauses that stall the matching thread. Migration to `Object2LongHashMap<String>` is therefore a **prerequisite for operating Topology A under sustained order-entry load targets** (SC-10 / N-01). Topology B/C deployments are unaffected — the session thread runs in a separate JVM. |
| GTD expiry queue | `PriorityQueue<(expireAt, orderId, sessionId)>` sorted by `expireAt` | Efficient next-expiry lookup; GTD orders are rare |

## 4. Error Handling

Not yet documented.

## 5. Code Style

### Import statements vs. fully-qualified names

Always use `import` statements. Never use a fully-qualified class name in method bodies, type declarations, annotation positions, parameter types, or constructor calls.

**Wrong:**
```java
return new com.soliscode.market.session.ExposureReleaseHandler(store);

.map(com.soliscode.market.api.Instrument::symbol)

private boolean check(com.soliscode.market.api.Instrument cfg) { ... }

@org.jspecify.annotations.Nullable String name
```

**Right:**
```java
import com.soliscode.market.session.ExposureReleaseHandler;
import com.soliscode.market.api.Instrument;
import org.jspecify.annotations.Nullable;
// ...
return new ExposureReleaseHandler(store);
.map(Instrument::symbol)
private boolean check(Instrument cfg) { ... }
@Nullable String name
```

The only exception is when two classes share the same simple name and only one can be imported. In that case, import the more-frequently-used type and use the FQN for the other.

### Import order (Checkstyle `ImportOrder`)

Groups in order: `java`, `javax`, `org`, `com`. One blank line between groups. Within each group, alphabetical order. No blank lines within a group. Wildcard imports are forbidden (`AvoidStarImport`).

## 6. Documentation Standards

Not yet documented.

---

## Appendix: Allocation Contract

This section documents which allocations occur on each thread and the GC strategy required to satisfy NFR N-01 (≤1 ms round-trip) and N-03 (allocation-free hot path in Topology B/C).

### Matching thread (InstrumentProcessor)

**Zero allocations per order.** All structures used on the matching thread are pre-allocated:

| Structure | Pre-allocation mechanism |
|-----------|--------------------------|
| `OrderState` instances | `OrderStatePool` sized by `market.matching.order-state-pool-size` |
| `OrderBook` price levels | Pre-allocated `PriceLevelMap` using Agrona `Long2ObjectHashMap` |
| `StopList` entries | Reuse from `OrderState` pool. Note: stop list entries (`OrderState` objects in RESTING/TRIGGERED_PENDING state) are sourced from the same pre-allocated `OrderState` pool as book orders. No separate stop-list pool exists; the pool is shared between resting book orders and resting stop orders. This ensures stop list additions are allocation-free on the hot path. The pool is sized via `market.matching.order-state-pool-size` as documented in Feature 001 Rule 11. |

**`OrderState` byte footprint:** Each `OrderState` instance is approximately 120 bytes on the JVM heap (8 fields × 8 bytes for longs/doubles + 4 bytes for int ordType + 4 bytes for int side + 8 bytes for reference to `StopEntry` or null + 16 bytes object header + alignment padding). The heap sizing formula `order-state-pool-size × 120 bytes + stop-list-pool-size × 80 bytes + overhead` gives a conservative pre-allocated memory estimate for capacity planning.
| `MatchingEvent` output | SBE flyweight written directly into a pre-allocated `UnsafeBuffer`; no `MatchingEvent` object allocation |
| `AuctionResult` / `AuctionFill[]` | Pre-allocated once at `AuctionManager` construction (one instance per instrument); `reset()` + `uncross()` write in-place — zero allocation per uncross invocation |

**On pool exhaustion:** reject the order with `OrdRejReason=0`, `Text="Order pool exhausted"` (policy `REJECT`, default) or throw `PoolExhaustedException` (policy `THROW`). `ALLOCATE` (heap fallback) is explicitly prohibited — it would violate N-03 and silently degrade GC behaviour.

### Session thread (QFJ callback thread / `onMessage`)

**Allocations expected; not on the critical hot path:**

| Allocation | Source | Mitigation path |
|------------|--------|-----------------|
| FIX message parsing | QuickFIX/J `Message` object per inbound message | v2: replace QFJ parser with zero-allocation FIX codec |
| `ExecutionReport` construction | `ExecutionReportBuilder` allocates FIX `Message` per outbound report | v2: SBE → FIX direct byte encoding |
| `OrderContext` entries | Allocated on new order admission; kept for session lifetime | Bounded by `market.pre-trade.max-resting-orders` |

**Inbound queue full — never spin-wait:** if the inbound `MpscArrayQueue` from the session layer to the sequencer is full (capacity governed by `market.transport.inbound-queue-capacity`), the session thread emits `ExecType=Rejected` (`OrdRejReason=0`, `Text="Sequencer queue full"`) immediately and returns. It does **not** spin-wait or block. Blocking the QFJ callback thread would stall all other sessions sharing the same QFJ acceptor thread pool.

**Outbound queue full — drop and continue:** if `SpscArrayQueue.offer()` returns `false` (outbound event queue from matching thread to session thread is full), the matching thread drops the event, increments the `matchingOutboundDrops` Agrona counter, and continues processing. The matching thread does **not** spin, yield, or block waiting for space. A non-zero `matchingOutboundDrops` counter is a signal that the outbound queue capacity (`market.session.outbound-queue-size`) needs to be increased; see Queue Sizing Rationale in [build-and-test.md](build-and-test.md).

### RFQ consumer thread (RfqCommandConsumer)

**Zero allocations per RfqCommand in Topology B/C** (NFR N-10). `RfqProcessor` and `QuoteCollector` instances are pre-allocated into `RfqProcessorPool` (size: `market.rfq.max-concurrent-rfqs`). On pool exhaustion, the `NEW_RFQ` command is rejected; no heap allocation occurs. See Feature 011 design.md for the pool protocol.

### `System.nanoTime()` sampling cost

`System.nanoTime()` is called on the matching thread at up to three points per order (inbound queue dequeue, post-match, outbound queue enqueue) per Feature 028 (Order Audit Trail). On Linux x86-64, `System.nanoTime()` maps to `clock_gettime(CLOCK_MONOTONIC)` via vDSO — a non-kernel-crossing call costing approximately 20–40 ns per invocation. Three calls add ~60–120 ns per order, which is within the hot-path latency budget. No heap allocation occurs. On other platforms (macOS, Windows) the vDSO path is unavailable and the cost may be higher; Topology B/C deployments must be benchmarked on the target Linux kernel.

### Off-critical-path threads (logging, audit, market data)

Allocations are acceptable on these threads. They run on dedicated executor threads isolated from the matching and session threads. Chronicle Queue's `ExcerptAppender` appends to a memory-mapped file; no heap allocation occurs per event write.

### Required GC collector

ZGC (`-XX:+UseZGC -XX:+ZGenerational`) is required in Topology B/C to keep GC pause impact under 1 ms. See [build-and-test.md §6](build-and-test.md) for the full recommended JVM flag set and warm-up procedure.

**Topology A GC note:** In Topology A (single-process, in-process transport), all threads share one JVM. Session-thread allocations (QFJ `Message` objects, `OrderContext` entries, `ExecutionReportBuilder` output) are collected by ZGC alongside the allocation-free matching thread. ZGC concurrent phases add ~0.5–1% CPU overhead even with no pause; for latency-sensitive Topology A deployments monitor `jvm.gc.pause` and `jvm.gc.concurrent.phase.time` Micrometer metrics to confirm GC cycles remain sub-millisecond. If the session thread's allocation rate exceeds ~50 MB/s, GC frequency will increase; reduce with the v2 optimizations (zero-allocation FIX codec, `Object2LongHashMap` for `clOrdId→orderId`).

---

## Appendix: SBE Field Values

| Field | Values |
|-------|--------|
| `MatchingCommand.commandType` | 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll, 5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount, 9=CloseDay (T-0523; was EodCut), 10=Reset, 11=CancelAllDay, 12=KillSwitchRelease, 13=BreachLevel, 14=BreachRelease |
| `MatchingCommand.orderType` | 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit |
| `MatchingCommand.side` | 0=Buy, 1=Sell |
| `MatchingEvent.eventType` | 1=ExecReport, 2=BookChanged (off-path), 3=PriceReference, 4=BustCorrection, 5=PhaseChange, 6=KillSwitchAck, 7=DayClosed (T-0523; was EodCut), 8=BestPrices, 9=BreachLevelAck, 10=BreachReleaseAck, 11=StateAck (T-0523) |
| `MatchingEvent.execType` | 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired |
| SBE template IDs | 1=MatchingCommand, 2=MatchingEvent, 3=PriceReference, 4=BookChanged, 5=RfqCommand, 6=RfqEvent, 7=AdminCommand, 8=AdminResponse |

SBE schema lives in `market-transport/src/main/resources/`. Generated sources land in `market-transport/target/generated-sources/`.

---

## Open Design Items

### OD-1: Instrument Groups (Java implementation)

**System-design reference:** [architecture.md §8 OD-1](../../system-design/system/architecture.md#od-1-instrument-groups)

**Current state.** `InstrumentRegistry.InstrumentConfig` carries all
per-instrument config. There is no group concept. Per-instrument overrides
in `TradingSchedule.overrides` and `InstrumentConfig.rfq.dealers` simulate
groups but don't scale.

**Proposed implementation.**

| Component | Module | Description |
|-----------|--------|-------------|
| `InstrumentGroup` | `market-api` | Record: `int groupId`, `String name`, `TradingSchedule schedule`, `List<String> rfqDealers`, `CircuitBreakerConfig cb`, `PriceBandConfig priceBand` |
| `GroupRegistry` | `market-session` | Maps `groupId → InstrumentGroup`; immutable after startup |
| `InstrumentConfig.groupId` | `market-api` | New field linking each instrument to its group |
| `MarketProperties.InstrumentGroup` | `market-app` | YAML record for `market.instrument-groups[]` |
| `GroupConfigLoader` | `market-session` | Loads from YAML or JDBC (`instrument_groups` table) |

**Migration path.** The current per-instrument overrides continue to work
as the highest-priority source; the group provides the next fallback; the
global config is the final fallback. Resolution order:
`per-instrument → group → global`.

**Affected features.** Trading schedule (Feature 016), RFQ dealer lists
(Feature 011), circuit breakers (Feature 016), price bands (Feature 019),
risk limits (Feature 018).
