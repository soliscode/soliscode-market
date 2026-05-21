# market-session Module Design

> Java design for the `market-session` module -- the FIX session layer. Owns the FIX session lifecycle, FIX-to-domain translation, pre-trade validation, order context management, GTD expiry monitoring, cancel-on-disconnect, drop copy fan-out, event-log catch-up on restart, quiescence-gated planned updates, and rate limiting.

**Package root:** `com.soliscode.market.session`

---

## 1. Module Constraints

| Constraint | Rationale |
|-----------|-----------|
| Annotation-free | No Spring, no framework annotations. All DI wiring happens in `market-app`. |
| Depends only on `market-api` at compile time | Layer isolation law: session layer never references transport, codec, matching, or sequencer internals. |
| No `Transport` or `Codec` implementation references | Transport and codec are injected by `market-app`; session code programs against `Transport<C, E>` only. |
| QuickFIX/J is a runtime dependency | QFJ provides FIX protocol parsing, session state, and sequence number management. The module compiles against QFJ APIs but contains no Spring annotations. |
| Chronicle Queue is a **compile-scope** dependency (Topology B/C) | Used by `EventLogCatchUpReader` (references `ExcerptTailer` at source level) and `OrderContextStore` persistence log. Not used in Topology A. This is a documented exception to the "depends only on `market-api`" constraint, analogous to ADR 010's exception for `market-sequencer`. The alternative — moving `EventLogCatchUpReader` to `market-transport` — would separate catch-up logic from the session state it rebuilds, increasing complexity without improving isolation. |

---

## 2. Package Structure

```
com.soliscode.market.session/
    MarketAcceptor.java
    SessionHandler.java
    FIXTranslator.java
    PreTradeValidator.java
    ExecutionReportBuilder.java
    TradeCaptureReportBuilder.java
    DropCopyDispatcher.java
    DropCopySessionState.java
    DropCopyConsumerThread.java
    CancelOnDisconnectHandler.java
    DuplicateEventFilter.java
    OrderContextStore.java
    SessionDispatcher.java
    LastTradePriceCache.java
    BestPriceCache.java
    MarketStateManager.java
    GtdExpiryMonitor.java
    SessionEventLogWatermark.java
    EventLogCatchUpReader.java
    QuiescenceMonitor.java
    ReferencePriceStore.java
    FileReferencePriceStore.java
    JdbcReferencePriceStore.java
    SessionTradingStateCache.java
    AccountRegistry.java
    ParticipantRegistry.java
    FirmRegistry.java
    FirmConfigLoader.java
    PendingCancelAllRegistry.java
    ExecIdGenerator.java
    TradeReportIdGenerator.java
    KillSwitchRegistry.java
    KillSwitchNotifier.java
    AdminCommandHandler.java
    ParticipantSuspensionRegistry.java
    SessionAdminCommandHandler.java
    PasswordAuthenticator.java
    CertificateCompIdValidator.java
    AuthFailureThrottler.java
    WeightedTokenBucket.java
    FirmTokenBucket.java
    FirmTokenBucketRegistry.java
    MessageWeightTable.java
    OrderToTradeMonitor.java
    RateLimitChecker.java
    SessionRateLimitContext.java
```

No sub-packages. All classes reside in the single flat package `com.soliscode.market.session`.

---

## 3. Class Inventory

| Class | Responsibility | Thread Affinity |
|-------|---------------|-----------------|
| `MarketAcceptor` | QFJ `Application` implementation; owns session factory, acceptor sockets (ports A, B, C); manages sessionId allocation; gates Logon (recovery, pending-cancel-all, auth lockout, CN binding, password auth) | QFJ acceptor thread |
| `PasswordAuthenticator` | Verifies FIX Password (tag 554) against bcrypt hashes from `market_sessions` JDBC table (Rule S-07). Plaintext discarded immediately after comparison | Shared-read (immutable hash map after startup) |
| `CertificateCompIdValidator` | Validates client certificate CN matches SenderCompID when mTLS enabled (Rule S-08) | Shared-read (stateless) |
| `AuthFailureThrottler` | Tracks consecutive auth failures per SenderCompID; enforces lockout after threshold (Rule S-09). Admin unlock via `POST /admin/sessions/{compId}/unlock` | Thread-safe (`ConcurrentHashMap`) |
| `SessionHandler` | Per-session QFJ callback handler; routes inbound FIX messages to `FIXTranslator`; drains per-session outbound SPSC queue to send FIX responses | One per FIX session thread |
| `FIXTranslator` | Translates FIX `Message` to `MatchingCommand` or `RfqCommand`; validates required fields; assigns `orderId`; invokes `PreTradeValidator`; maps FIX enums to domain enums | Session thread |
| `PreTradeValidator` | Applies pre-trade checks in defined order (step 0 kill switch + 29 rules); first failure produces rejection | Session thread |
| `ExecutionReportBuilder` | Translates `MatchingEvent` to FIX `ExecutionReport`; performs SBE-to-FIX ExecType mapping; assigns OrderID/ExecID; computes AvgPx; updates `OrderContext` fill tracking; feeds `LastTradePriceCache` and `BestPriceCache`; calls `OrderToTradeMonitor.recordTrade()` on fills | Session thread |
| `TradeCaptureReportBuilder` | Builds FIX `TradeCaptureReport` (MsgType=AE) from fill events for drop copy; constructs NoSides group with both counterparty sides | Session thread (triggered by `SessionHandler`) |
| `DropCopyDispatcher` | Routes `TradeCaptureReport` messages to all active drop copy sessions for the relevant firm(s) via per-session MPSC queues; `firmIndex` is `ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>>` | Session thread (fan-out); QFJ acceptor thread (registration) |
| `DropCopySessionState` | Plain-data holder for one registered drop copy session: `sessionId`, `firmId`, and per-session `MpscArrayQueue<quickfix.Message>` | Immutable after construction; queue written by session threads; read by `DropCopyConsumerThread` |
| `DropCopyConsumerThread` | Single daemon thread (T-DC) that drains all DC session MPSC queues in round-robin and calls `Session.sendToTarget()` for each `TradeCaptureReport`; only created when at least one `DROP_COPY` session is configured | `drop-copy-consumer` thread |
| `CancelOnDisconnectHandler` | Encapsulates cancel-on-disconnect logic triggered from `MarketAcceptor.onLogout()`; constructs `CancelAll` commands, dispatches to all shards, and registers in `PendingCancelAllRegistry` | QFJ acceptor thread |
| `DuplicateEventFilter` | Maintains per-shard `eventSeqNo` high-water mark array; discards duplicate `MatchingEvent`s after unplanned matching-layer failover; primed by `EventLogCatchUpReader` at end of catch-up (Feature 014) | Session thread |
| `OrderContextStore` | Thread-safe map of `orderId` to `OrderContext`; secondary index `clOrdId` to `orderId`; in Topology B/C backed by Chronicle Queue append log for crash recovery | Session thread (reads/writes); recovery thread (bulk rebuild) |
| `SessionDispatcher` | Routes `MatchingCommand`s to the correct sequencer `Transport` endpoint by `instrumentId`; holds one `Transport` per sequencer shard | Session thread |
| `LastTradePriceCache` | `LongHashMap<LastTradeEntry>` keyed on `instrumentId`; two venue-segmented price slots (`clobLastPx`, `rfqLastPx`) and `lastUpdateSource`; seeded at startup by `ReferencePriceStore` | Session thread (updates); `PreTradeValidator` (reads) |
| `BestPriceCache` | `LongHashMap<BestPrices>` keyed on `instrumentId`; updated from `PriceReference` events (eventType=3) | Session thread |
| `MarketStateManager` | Shared open/closed flag; set by `TradingScheduler` (in `market-app`); read by `PreTradeValidator` | Set: scheduler thread; Read: session threads |
| `GtdExpiryMonitor` | `PriorityQueue<GtdEntry>` sorted by `expireAt`; dedicated low-priority thread; synthesizes `Cancel` commands for expired GTD orders | Dedicated thread |
| `SessionEventLogWatermark` | Reads/writes durable watermark of last processed matching-layer event log position; updated after each event batch | Session thread |
| `EventLogCatchUpReader` | On startup: reads matching-layer event log from watermark to current tail; passes events to `ExecutionReportBuilder` for QFJ store population; primes `DuplicateEventFilter` at completion | Recovery thread |
| `QuiescenceMonitor` | Tracks command submission rate, active RFQ count, and outbound queue depths; fires when all conditions hold for `min-quiet-seconds`; handles max-wait timeout | Dedicated monitor thread |
| `ReferencePriceStore` | Interface: `loadInto(LastTradePriceCache)` / `persist(LastTradePriceCache)` | Startup / shutdown |
| `FileReferencePriceStore` | CSV-backed implementation of `ReferencePriceStore` | Startup / shutdown |
| `JdbcReferencePriceStore` | JDBC-backed implementation of `ReferencePriceStore` (reads/writes `market_reference_prices` table) | Startup / shutdown |
| `SessionTradingStateCache` | `ConcurrentHashMap<Integer, TradingState>` keyed on `instrumentId`; cross-session-readable cache of per-instrument trading state (phase and circuit breaker status); written by `TradingScheduler` and operator commands; read by `PreTradeValidator` step 3 | Set: scheduler/admin thread; Read: session threads (via `ConcurrentHashMap`) |
| `AccountRegistry` | Maps FIX `Account` string (tag 1) to compact int32 `accountId` for `MatchingCommand.accountId()`; backed by Agrona `Object2IntHashMap<String>`; populated at startup | Startup (immutable after init); read: session thread |
| `ParticipantRegistry` | Maps session `SenderCompID/TargetCompID` to `firmId` integer and session metadata (session type, allowed instruments, CoD config) | Startup (immutable after init) |
| `FirmRegistry` | Maps integer `firmId` to firm metadata (firm name, drop-copy session list, SMP enabled flag); populated by `FirmConfigLoader` at startup | Startup (immutable after init); read: session thread |
| `FirmConfigLoader` | Loads firm and participant configuration from JDBC or YAML source at startup; populates `FirmRegistry` and `ParticipantRegistry` | Startup only |
| `PendingCancelAllRegistry` | Tracks sessionIds with in-flight `CancelAll` commands; prevents Logon until all pending cancels are resolved; sessionId allocator skips active entries | Session thread / acceptor thread |
| `ExecIdGenerator` | Generates monotonically increasing `ExecID` (tag 17) as decimal strings; counter persisted across restarts | Session thread |
| `TradeReportIdGenerator` | Generates monotonically increasing `TradeReportID` (tag 571) for `TradeCaptureReport` messages | Session thread |
| `KillSwitchRegistry` | Thread-safe sets of blocked sessions, firms, and accounts; checked at `PreTradeValidator` step 0; written by `AdminCommandHandler`; initialized empty on every process start with a WARN | Multiple session threads (read); admin thread (write) |
| `KillSwitchNotifier` | Constructs and sends FIX `TradingSessionStatus` (35=h) for kill switch activation (TradSesStatus=3) and release (TradSesStatus=17) notifications | Admin thread |
| `AdminCommandHandler` | Handles session-layer admin commands from `AdminTransport`; processes `BLOCK_TARGET`, `UNBLOCK_TARGET`, `QUERY_BLOCKED`, halt/resume, and other session-layer admin types | Admin command listener thread |
| `ParticipantSuspensionRegistry` | Thread-safe set of suspended `SenderCompID` strings; checked by `PreTradeValidator` as a new pre-trade suspension rule (after kill switch step 0, before instrument authorization); written by `SessionAdminCommandHandler`; read by all session threads | Multiple session threads (read via `CopyOnWriteArraySet`); admin command listener thread (write) |
| `SessionAdminCommandHandler` | Implements `AdminCommandHandler`; handles `SUSPEND_PARTICIPANT`, `UNSUSPEND_PARTICIPANT`, `QUERY_ALL_SESSIONS`, `QUERY_SESSION_DETAIL`, `QUERY_PARTICIPANT`, `QUERY_SYSTEM_HEALTH` (session-process contribution); reads from `ParticipantSuspensionRegistry`, `OrderContextStore`, and session rate-limit state | Admin command listener thread |
| `WeightedTokenBucket` | Per-session continuous fractional token bucket with configurable capacity and refill rate; allocation-free after construction; single-threaded (session thread only); tracks `warningFiredThisCycle` flag for rate-limit warning notification | Session thread (T1) |
| `FirmTokenBucket` | Firm-level aggregate token bucket shared across all sessions for the same firm; `tryConsume()` and `refund()` are `synchronized` for thread safety | Multiple session threads (T1) |
| `FirmTokenBucketRegistry` | `ConcurrentHashMap<Integer, FirmTokenBucket>` keyed on `firmId`; populated at startup; returns `null` for firms with no rate limit configured | Read: session threads; Write: startup |
| `MessageWeightTable` | Immutable lookup table mapping FIX `MsgType` string to consumption weight; loaded from `market.rate-limit.weight.*` config at startup | Read-only; session threads |
| `OrderToTradeMonitor` | Per-session rolling-window order-to-trade ratio tracker using a pre-allocated circular buffer of second-granularity slots; `recordOrder()` / `recordTrade()` / `currentRatio()` | Session thread (T1) |
| `RateLimitChecker` | Orchestrates rate-limit logic at `PreTradeValidator` step 11: session bucket, firm bucket, session bucket refund on firm rejection, warning threshold notification, and OTR check | Session thread (T1) |
| `SessionRateLimitContext` | Per-session holder for `WeightedTokenBucket` (nullable if rate limiting disabled) and `OrderToTradeMonitor` (nullable if OTR disabled); created at Logon, discarded at Logout | Session thread (T1) |

---

## 4. Interface Contracts

### 4.1 Interfaces Consumed from market-api

| Interface | Type Parameter | Usage |
|-----------|---------------|-------|
| `Transport<MatchingCommand, MatchingEvent>` | Commands to sequencer, events from matching | Injected per sequencer shard into `SessionDispatcher` |
| `Transport<RfqCommand, RfqEvent>` | Commands to RFQ engine, events from RFQ | Injected for RFQ session threads |
| `MatchingCommand` | — | Constructed by `FIXTranslator`; sent via `Transport.send()` |
| `MatchingEvent` | — | Received via `Transport.poll()` / `Transport.drain()` in session thread event loop |
| `PriceReference` | — | Received on same SPSC as `MatchingEvent` (eventType=3); feeds `BestPriceCache` |
| `RfqCommand` | — | Constructed by `FIXTranslator` for RFQ FIX messages |
| `RfqEvent` | — | Received on session SPSC from RFQ engine |
| `OrderContext` | — | Mutable POJO from `market-api`; stored in `OrderContextStore` |

### 4.2 Domain Enums Consumed from market-api

`Side`, `OrderType`, `TimeInForce`, `ExecType`, `CommandType`, `EventType`, `RfqCommandType`, `RfqEventType`, `TradingMode`, `TradingState`

### 4.3 Interfaces Provided (to market-app for wiring)

The module does not define formal interfaces for DI. Instead, `market-app` constructs each class via constructor injection and wires dependencies. Key construction signatures are documented in the class details below.

---

## 5. Class Details

### 5.1 MarketAcceptor

QuickFIX/J `Application` implementation. Entry point for the session layer.

**Responsibilities:**
- Owns the QFJ `SessionFactory` and `SocketAcceptor` for ports A (order-entry), B (market-data), and C (drop copy)
- Allocates `sessionId` from a wrapping `AtomicInteger` counter (low 16 bits); skips value 0, values in the live session map, and values in `PendingCancelAllRegistry`
- Creates a `SessionHandler` per FIX session on Logon
- Gates Logon until `recoveryComplete` flag is set (rejects with Logout)
- Gates Logon if the session's `SenderCompID/TargetCompID` has a pending `CancelAll` entry
- Enforces heartbeat negotiation policy (`SERVER_WINS` / `CLIENT_WINS`)
- Enforces sequence number reset policy (`CONTINUE` / `RESET_ON_LOGON` / `HONOR_RESET_FLAG`)
- Enforces double-logon policy (`FORCE_LOGOUT_OLD` / `REJECT_NEW`)
- On `onLogon()` for a `DROP_COPY` session: applies the recovery-complete gate; delegates to `dropCopyDispatcher.register(sessionId, firmId)`; does not create a `SessionHandler`
- On `onLogout()` / `onDisconnect()` for a `DROP_COPY` session: delegates to `dropCopyDispatcher.unregister(sessionId, firmId)`; no cancel-on-disconnect
- On `fromApp()` for a `DROP_COPY` session: rejects all application messages with `BusinessMessageReject(BusinessRejectReason=3)`

**Constructor dependencies:**
```java
public MarketAcceptor(
    ParticipantRegistry participantRegistry,
    InstrumentRegistry instrumentRegistry,
    OrderContextStore orderContextStore,
    SessionDispatcher sessionDispatcher,
    Transport<RfqCommand, RfqEvent> rfqTransport,
    MarketStateManager marketStateManager,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    GtdExpiryMonitor gtdExpiryMonitor,
    PendingCancelAllRegistry pendingCancelAllRegistry,
    DropCopyDispatcher dropCopyDispatcher,
    ExecIdGenerator execIdGenerator,
    /* QFJ SessionSettings loaded by market-app */
    SessionSettings sessionSettings
)
```

**Key behaviors:**
- `onCreate(SessionID)`: Initializes per-session state
- `onLogon(SessionID)`: Validates recovery status, pending CancelAll, heartbeat, sequence policy; creates `SessionHandler`; assigns sessionId
- `onLogout(SessionID)`: If `cancel-on-disconnect=true`, constructs `CancelAll` command (commandType=4, sessionId), sends via `SessionDispatcher`, registers in `PendingCancelAllRegistry`; tears down session SPSC queue

**sessionId allocation:**
```java
// Upper 16 bits of orderId = sessionId
// Lower 48 bits = per-session monotonic counter
private final AtomicInteger sessionIdCounter = new AtomicInteger(1);

int allocateSessionId() {
    while (true) {
        int candidate = sessionIdCounter.getAndIncrement() & 0xFFFF;
        if (candidate == 0) continue; // reserved
        if (activeSessions.containsKey(candidate)) continue;
        if (pendingCancelAllRegistry.contains(candidate)) continue;
        return candidate;
    }
}
```

### 5.2 SessionHandler

Per-session QFJ callback handler. One instance per active FIX order-entry session.

**Responsibilities:**
- Routes inbound FIX messages by MsgType to `FIXTranslator`
- Enforces session-type restrictions: rejects order-entry messages (D, F, G) on market-data and drop copy sessions with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3)
- Rejects `MarketDataRequest` (V) on order-entry and drop copy sessions
- Drains per-session outbound SPSC queue (`Transport.drain()`) to send FIX `ExecutionReport`, `OrderCancelReject`, `TradeCaptureReport`, and RFQ response messages
- Maintains per-session orderId counter (lower 48 bits)
- Generates `orderId` = `(sessionId << 48) | (counter++ & 0x0000_FFFF_FFFF_FFFFL)`
- Accumulates the aggressive-side fill data in a short-lived `pendingAggressorEvent` / `pendingAggressorCtx` holder (single-threaded; no synchronization); invokes `TradeCaptureReportBuilder.build()` and `DropCopyDispatcher.fanOut()` when the passive-side fill arrives (Feature 017)
- Holds `SessionRateLimitContext` (created at Logon, discarded at Logout); passes it to `PreTradeValidator.validate()` on each message (Feature 027)
- Calls `rateLimitCtx.otrMonitor().recordOrder()` after `validate()` returns null and just before encoding the `MatchingCommand`

**Event processing loop:**
```java
// Called periodically by the session thread (e.g. via QFJ timer or poll loop)
void drainEvents(int batchSize) {
    transport.drain(event -> {
        int eventType = event.eventType();
        if (eventType == EventType.EXEC_REPORT.wireValue()) {
            processExecReport(event);
        } else if (eventType == EventType.PRICE_REFERENCE.wireValue()) {
            bestPriceCache.update((PriceReference) event);
        } else if (eventType == EventType.KILL_SWITCH_RFQ.wireValue()) {
            forwardKillSwitchToRfqEngine(event);
        }
    }, batchSize);
}

void processExecReport(MatchingEvent event) {
    OrderContext ctx = orderContextStore.get(event.orderId());
    Message execReport = executionReportBuilder.build(event, ctx);
    sendToTarget(execReport, ctx.senderCompId(), ctx.targetCompId());

    if (isFillEvent(event) && ctx.firmId() != null) {
        if (pendingAggressorEvent == null) {
            // First fill of the pair — aggressive side
            pendingAggressorEvent = event;
            pendingAggressorCtx   = ctx;
        } else {
            // Second fill — passive side
            quickfix.Message tcr = tradeCaptureReportBuilder.build(
                pendingAggressorEvent, pendingAggressorCtx,
                event, ctx, System.currentTimeMillis(), 0 /* New */
            );
            dropCopyDispatcher.fanOut(
                pendingAggressorCtx.firmId(),
                ctx.firmId() != null ? ctx.firmId() : -1,
                tcr
            );
            pendingAggressorEvent = null;
            pendingAggressorCtx   = null;
        }
    }
}
```

### 5.3 FIXTranslator

Translates FIX `Message` objects into domain commands.

**Responsibilities:**
- Extracts and validates required FIX fields from `NewOrderSingle` (D), `OrderCancelRequest` (F), `OrderCancelReplaceRequest` (G)
- Maps FIX enum values to domain enum wire values:
  - FIX `Side` (1=Buy, 2=Sell) to SBE side (0=Buy, 1=Sell)
  - FIX `OrdType` (1=Market, 2=Limit, 3=Stop, 4=StopLimit) to SBE orderType; combined with `TimeInForce` to derive IOC/FOK
  - FIX `TimeInForce` (0=Day, 1=GTC, 3=IOC, 4=FOK, 6=GTD) to domain `TimeInForce`
- Maps FIX `Symbol` (tag 55) to `instrumentId` via `InstrumentRegistry`
- Maps FIX `Account` (tag 1) to `accountId` via `AccountRegistry`
- Assigns `orderId` for new orders via `SessionHandler.nextOrderId()`
- Invokes `PreTradeValidator.validate()` before constructing the command
- Validates `HandlInst` (tag 21) = 1; rejects otherwise
- Rejects Stop-IOC and Stop-FOK combinations (Rule F-12)
- Constructs `OrderContext` and inserts into `OrderContextStore`

**NewOrderSingle translation:**
```java
MatchingCommand translateNewOrder(Message nos, int sessionId, long orderId) {
    // 1. Extract and validate FIX fields
    String symbol = nos.getString(Symbol.FIELD);
    int instrumentId = instrumentRegistry.lookup(symbol);
    if (instrumentId < 0) {
        return rejectUnknownSymbol(nos, sessionId);
    }

    int fixSide = nos.getInt(Side.FIELD);
    int fixOrdType = nos.getInt(OrdType.FIELD);
    int fixTif = nos.getInt(TimeInForce.FIELD);
    long price = toFixedPoint(nos.getDecimal(Price.FIELD));
    long qty = nos.getLong(OrderQty.FIELD);

    // 2. Derive domain order type (combining OrdType + TIF)
    int orderType = deriveOrderType(fixOrdType, fixTif);

    // 3. Build OrderContext (session-level fields)
    OrderContext ctx = new OrderContext();
    ctx.setOrderId(orderId);
    ctx.setClOrdId(nos.getString(ClOrdID.FIELD));
    ctx.setSide(fixSide);
    ctx.setOrdType(fixOrdType);
    ctx.setTimeInForce(fixTif);
    ctx.setSymbol(symbol);
    ctx.setAccount(nos.isSetField(Account.FIELD) ? nos.getString(Account.FIELD) : null);
    ctx.setLeavesQty(qty);
    // ... additional session-level fields

    // 4. Pre-trade validation
    String rejection = preTradeValidator.validate(ctx, instrumentId,
        sessionHandler.sessionRateLimitCtx(), msgType, firmId);
    if (rejection != null) {
        return buildRejection(ctx, rejection);
    }

    // 5. Record accepted order in OTR monitor
    if (sessionHandler.sessionRateLimitCtx() != null
            && sessionHandler.sessionRateLimitCtx().otrMonitor() != null) {
        sessionHandler.sessionRateLimitCtx().otrMonitor().recordOrder();
    }

    // 6. Store context and build command
    orderContextStore.put(orderId, ctx);

    // Build MatchingCommand with only matching-critical fields
    return commandBuilder.newOrder()
        .commandType(CommandType.NEW_ORDER.wireValue())
        .sessionId(sessionId)
        .instrumentId(instrumentId)
        .orderId(orderId)
        .side(Side.fromFix(fixSide).wireValue())
        .orderType(orderType)
        .accountId(accountRegistry.lookup(ctx.account()))
        .firmId(participantRegistry.firmIdFor(sessionId))
        .price(price)
        .stopPrice(toFixedPoint(nos, StopPx.FIELD))
        .quantity(qty)
        .displayQuantity(extractDisplayQty(nos))
        .minQuantity(extractMinQty(nos))
        .build();
}
```

**OrderCancelRequest translation:**
```java
MatchingCommand translateCancel(Message ocr, int sessionId) {
    String origClOrdId = ocr.getString(OrigClOrdID.FIELD);
    Long orderId = orderContextStore.lookupByClOrdId(origClOrdId);

    if (orderId == null) {
        return sendCancelReject(ocr, CxlRejReason.UNKNOWN_ORDER, 1);
    }

    OrderContext ctx = orderContextStore.get(orderId);
    if (isTerminal(ctx.status())) {
        return sendCancelReject(ocr, CxlRejReason.TOO_LATE, 1);
    }
    if (ctx.isPendingReplace()) {
        return sendCancelReject(ocr, CxlRejReason.ORDER_ALREADY_PENDING, 1);
    }

    // Validate symbol matches
    String symbol = ocr.getString(Symbol.FIELD);
    if (!symbol.equals(ctx.symbol())) {
        return sendCancelReject(ocr, CxlRejReason.UNKNOWN_ORDER, 1);
    }

    int instrumentId = instrumentRegistry.lookup(symbol);
    return commandBuilder.cancel()
        .commandType(CommandType.CANCEL.wireValue())
        .instrumentId(instrumentId)
        .orderId(orderId)
        .build();
}
```

### 5.4 PreTradeValidator

Applies business-rule pre-trade checks in the defined order. The first failure produces an `ExecutionReport` rejection or `OrderCancelReject`.

**Validation order (step 0 + 29 steps):**

| Step | Check | Description |
|------|-------|-------------|
| 0 | Kill switch block | Reject if session, firm, or account is in `KillSwitchRegistry`; pass `OrderCancelRequest` unconditionally (Feature 020) |
| 1 | TimeInForce supported | Reject unsupported TIF values |
| 2 | Instrument trading mode (TM-1) | Reject if instrument mode does not allow order entry |
| 3 | Instrument trading state (I-1) | Reject if `SessionTradingStateCache` shows instrument is HALTED, SUSPENDED, or CLOSED |
| 4 | Participant suspended (A-1) | Reject if `ParticipantSuspensionRegistry.isSuspended(session.getSenderCompID())` returns true (Feature 021); also rejects if session is otherwise restricted |
| 5 | Participant authorized for symbol (A-2) | Check instrument allowlist for session |
| 6 | TransactTime staleness/future (T-1, T-2) | Reject if `TransactTime` exceeds configured staleness threshold or is in the future beyond skew tolerance |
| 7 | Trading hours (T-3) | Reject if outside configured trading hours |
| 8 | GTD expiry (T-4) | Validate `ExpireDate`/`ExpireTime` is in the future and within bounds |
| 9 | Market phase / order type (I-2) | Reject order types incompatible with current market phase |
| 10 | Duplicate ClOrdID (D-1) | Reject if `clOrdId` already used for an active order in this session |
| 11 | Message rate limit (R-1, R-1F, OTR) | `RateLimitChecker.check()`: session token bucket, firm token bucket, OTR check (Feature 027) |
| 12 | Max concurrent resting orders (R-2) | Reject if session exceeds max resting order count |
| 13 | Positive price guard (P-4) | Price must be positive for priced order types |
| 14 | Tick-size conformance (P-1) | Price must be a multiple of instrument tick size |
| 15 | Absolute price bounds (P-2) | Price within `[minPrice, maxPrice]` for the instrument |
| 16 | Price band check (P-3) | Price within configured band of reference price (`LAST_TRADE` or `BEST_OPPOSITE`) |
| 17 | Stop price sanity (C-1) | Stop price on correct side of market for buy/sell stops |
| 18 | Minimum quantity (Q-1) | Quantity >= instrument minimum quantity |
| 19 | Maximum quantity (Q-2) | Quantity <= instrument maximum quantity |
| 20 | Lot-size conformance (Q-3) | Quantity is a multiple of instrument lot size |
| 21 | MinQty validation (Q-4) | `MinQty` (tag 110) validation for minimum-quantity orders |
| 22 | Iceberg DisplayQty (Q-5) | `DisplayQty` (tag 1138) >= instrument minimum display quantity |
| 23 | Per-order notional cap (N-1) | `price * qty` <= per-session or per-firm notional cap |
| 24 | Open exposure (N-2, N-2F) | Per-session and per-firm running notional cap checks |
| 25 | Position limit (N-3) | Per-participant net and gross position checks |
| 26 | Daily volume (N-4) | Per-participant daily volume cap (NOS only) |
| 27 | Short sell marking (SS-1) | Short sell locate check |
| 28 | Short sale price test (SS-2) | SSR enforcement |
| 29 | Wash trade (WT-1) | Firm-level wash trade check |

**Constructor dependencies:**
```java
public PreTradeValidator(
    InstrumentRegistry instrumentRegistry,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    MarketStateManager marketStateManager,
    SessionTradingStateCache sessionTradingStateCache,
    ParticipantRegistry participantRegistry,
    FirmRegistry firmRegistry,
    OpenOrderTracker openOrderTracker,
    FirmOpenOrderTracker firmOpenOrderTracker,
    PositionStore positionStore,
    DailyVolumeStore dailyVolumeStore,
    ShortSaleStateCache shortSaleStateCache,
    ActiveRfqSet activeRfqSet,
    KillSwitchRegistry killSwitchRegistry,
    ParticipantSuspensionRegistry participantSuspensionRegistry,
    RateLimitChecker rateLimitChecker,
    MarketProperties.PreTrade config
)
```

**Note on `FirmRateLimiter`:** There is no separate `FirmRateLimiter` class in this module. Firm-level rate limiting is encapsulated entirely inside `RateLimitChecker`, which holds a reference to `FirmTokenBucketRegistry`. The `PreTradeValidator` receives one injected `RateLimitChecker` that handles both session-level and firm-level bucket checks internally. `FirmTokenBucketRegistry` is injected into `RateLimitChecker` by `market-app` at startup; it is not injected directly into `PreTradeValidator`.

**Key method:**
```java
/**
 * Validates an order against all pre-trade rules.
 *
 * @param ctx           the order context with session-level fields
 * @param instrumentId  the target instrument
 * @param rateLimitCtx  per-session rate-limit state; null = rate limiting disabled
 * @param msgType       FIX MsgType string; used at step 11
 * @param firmId        integer firmId from ParticipantRegistry; 0 = none
 * @return null if valid; rejection reason string (for FIX tag 58) if invalid
 */
String validate(OrderContext ctx, int instrumentId,
                SessionRateLimitContext rateLimitCtx, String msgType, int firmId);
```

### 5.5 ExecutionReportBuilder

Translates `MatchingEvent` into FIX `ExecutionReport` (MsgType=8).

**Responsibilities:**
- Checks `DuplicateEventFilter.accept(event, shardId)` before processing; returns `null` for duplicates
- Maps SBE ExecType to FIX 4.4 wire values:
  - SBE 1 (PartialFill) and 2 (Fill) both map to FIX `ExecType=F` (Trade)
  - SBE 3 (Cancelled) maps to FIX `ExecType=4`
  - SBE 4 (Rejected) maps to FIX `ExecType=8`
  - SBE 5 (Replace) maps to FIX `ExecType=5`
  - SBE 6 (Expired) maps to FIX `ExecType=C`
- Derives `OrdStatus` from `leavesQty` and `execType` (not copied from event)
- Assigns `OrderID` (tag 37) = decimal string of internal `orderId`
- Assigns `ExecID` (tag 17) from `ExecIdGenerator` monotonic counter
- Computes `AvgPx` (tag 6) = `OrderContext.cumNotional / OrderContext.cumQty`
- Enriches with session-level fields from `OrderContext`: `ClOrdID`, `Symbol`, `Side`, `Account`
- Updates `OrderContext` fill tracking (`cumQty`, `cumNotional`, `leavesQty`)
- Feeds `LastTradePriceCache` on fill events (updates CLOB or RFQ slot based on source)
- Clears `OrderContext.pendingReplace` on resolution events (Replace, Fill, Cancelled, Rejected; NOT on PartialFill)
- Calls `sessionRateLimitCtx.otrMonitor().recordTrade()` when `event.execType()` is `PartialFill` or `Fill` and `otrMonitor != null` (Feature 027)

**SBE-to-FIX ExecType mapping table:**

| SBE wireValue | FIX 4.4 ExecType | Condition |
|--------------|-----------------|-----------|
| 0 (NEW) | `0` | |
| 1 (PARTIAL_FILL) | `F` (Trade) | `leavesQty > 0` |
| 2 (FILL) | `F` (Trade) | `leavesQty = 0` |
| 3 (CANCELLED) | `4` | |
| 4 (REJECTED) | `8` | |
| 5 (REPLACE) | `5` | |
| 6 (EXPIRED) | `C` | |

**Build method outline:**
```java
@Nullable Message build(MatchingEvent event, OrderContext ctx, int shardId) {
    // Dedup guard
    if (!duplicateEventFilter.accept(event, shardId)) {
        return null; // duplicate after matching-layer failover
    }

    // Update fill tracking
    if (event.fillQuantity() > 0) {
        ctx.setCumQty(ctx.cumQty() + event.fillQuantity());
        ctx.setCumNotional(ctx.cumNotional() + event.fillPrice() * event.fillQuantity());
        ctx.setLeavesQty(event.leavesQuantity());

        // Feed last trade price cache
        lastTradePriceCache.updateClob(
            instrumentRegistry.lookupById(ctx.instrumentId()),
            event.fillPrice()
        );

        // Update OTR monitor
        if (sessionRateLimitCtx != null && sessionRateLimitCtx.otrMonitor() != null) {
            sessionRateLimitCtx.otrMonitor().recordTrade();
        }
    }

    Message er = new Message();
    er.getHeader().setField(new MsgType("8"));
    er.setString(OrderID.FIELD, Long.toString(ctx.orderId()));
    er.setString(ExecID.FIELD, execIdGenerator.next());
    er.setChar(ExecType.FIELD, mapExecType(event.execType()));
    er.setChar(OrdStatus.FIELD, deriveOrdStatus(event));
    er.setString(ClOrdID.FIELD, ctx.clOrdId());
    er.setString(Symbol.FIELD, ctx.symbol());
    er.setChar(Side.FIELD, ctx.side());
    er.setDecimal(CumQty.FIELD, ctx.cumQty());
    er.setDecimal(LeavesQty.FIELD, event.leavesQuantity());

    if (event.fillQuantity() > 0) {
        er.setDecimal(LastPx.FIELD, fromFixedPoint(event.fillPrice()));
        er.setDecimal(LastQty.FIELD, event.fillQuantity());
        er.setDecimal(AvgPx.FIELD, computeAvgPx(ctx));
    } else {
        er.setDecimal(AvgPx.FIELD, BigDecimal.ZERO);
    }

    if (isResolutionEvent(event.execType())) {
        ctx.setPendingReplace(false);
    }

    return er;
}
```

### 5.6 TradeCaptureReportBuilder

Builds FIX `TradeCaptureReport` (MsgType=AE) for drop copy sessions.

**Responsibilities:**
- Constructs a `TradeCaptureReport` from two fill events and their `OrderContext` objects (aggressive side and passive side)
- Sets `TradeReportID` (tag 571) from `TradeReportIdGenerator`
- Sets `TradeReportTransType` (tag 487): 0=New, 1=Cancel (bust), 2=Replace (correction)
- Builds `NoSides` repeating group (tag 552 = 2) with buy-side and sell-side entries
- Each side entry includes: `Side`, `OrderID`, `ClOrdID`, `Account`, `CumQty`, `LeavesQty`, `OrdStatus`

**Key method:**
```java
quickfix.Message build(
    MatchingEvent aggressorEvent, OrderContext aggressorCtx,
    MatchingEvent restingEvent,   OrderContext restingCtx,
    long transactTime, int transType
)
```

### 5.7 DropCopyDispatcher

Routes `TradeCaptureReport` messages to all active drop copy sessions for each relevant firm.

**State:**
```java
// firmId (int) -> list of active DropCopySessionState
private final ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>> firmIndex;

// All registered DC sessions — used by DropCopyConsumerThread
private final CopyOnWriteArrayList<DropCopySessionState> allSessions;
```

**Key methods:**
```java
/** Called from MarketAcceptor.onLogon() when a DROP_COPY session connects. */
void register(SessionID sessionId, int firmId);

/** Called from MarketAcceptor.onLogout() when a DROP_COPY session disconnects. */
void unregister(SessionID sessionId, int firmId);

/**
 * Called from SessionHandler after a fill event pair is processed.
 * Enqueues tradeCaptureReport to all active DC sessions for aggressiveFirmId
 * and passiveFirmId, deduplicating when both are the same firm (self-trade).
 * Non-blocking: uses MpscArrayQueue.offer().
 */
void fanOut(int aggressiveFirmId, int passiveFirmId, quickfix.Message tradeCaptureReport);

/** Returns an iterable snapshot of all registered DC sessions (for DropCopyConsumerThread). */
CopyOnWriteArrayList<DropCopySessionState> allSessions();
```

**Thread model:** `fanOut()` is called from session threads (T1); `register()` and `unregister()` are called from the QFJ acceptor thread. Multiple session threads may `offer()` to the same DC session's queue when a trade crosses sessions on different threads — hence each `DropCopySessionState` uses `MpscArrayQueue` (multiple producers, one consumer).

### 5.8 DropCopySessionState

Plain-data holder for one registered drop copy session.

```java
public record DropCopySessionState(
    quickfix.SessionID sessionId,           // QFJ session identity
    int firmId,                             // configured firm this session subscribes to
    MpscArrayQueue<quickfix.Message> queue  // MPSC: multiple session threads produce
) {}
```

Queue capacity is `market.drop-copy.queue-size` (default 4096). One `MpscArrayQueue` instance is allocated per `DropCopySessionState` at logon time. The MPSC type is required because multiple session threads (one per order-entry FIX session) may call `fanOut()` concurrently for the same DC session.

### 5.9 DropCopyConsumerThread

Single daemon thread (T-DC) that drains all DC session MPSC queues and delivers reports.

```java
public class DropCopyConsumerThread implements Runnable {
    private final DropCopyDispatcher dispatcher;
    private final CountersManager countersManager;
    private volatile boolean running = true;

    @Override
    public void run() {
        while (running) {
            boolean anyPolled = false;
            for (DropCopySessionState dc : dispatcher.allSessions()) {
                quickfix.Message msg = dc.queue().poll();
                if (msg != null) {
                    try {
                        Session.sendToTarget(msg, dc.sessionId());
                        deliveredCounter.increment(dc.firmId());
                    } catch (SessionNotFound e) {
                        // Session disconnected between offer() and poll();
                        // report is in QFJ FileStore for gap-fill on reconnect.
                    }
                    anyPolled = true;
                }
            }
            if (!anyPolled) {
                LockSupport.parkNanos(100_000L); // 100 µs park when idle
            }
        }
    }
}
```

Only created when at least one `DROP_COPY` session is configured. Daemon thread — does not prevent JVM shutdown.

### 5.10 OrderContextStore

Thread-safe map of `orderId` to `OrderContext` with a secondary `clOrdId` index.

**Data structures:**
```java
// Primary index: orderId -> OrderContext
// HashMap<Long, OrderContext> — session-thread-only; standard JDK map sufficient
private final HashMap<Long, OrderContext> byOrderId = new HashMap<>();

// Secondary index: clOrdId -> orderId
// Retained for session lifetime to detect clOrdId reuse for active orders
private final HashMap<String, Long> byClOrdId = new HashMap<>();
```

**Key operations:**
- `put(long orderId, OrderContext ctx)`: Inserts both indexes; in Topology B/C appends to Chronicle Queue log
- `get(long orderId)`: Returns `OrderContext` or `null`
- `lookupByClOrdId(String clOrdId)`: Returns `orderId` or `null`
- `updateClOrdId(long orderId, String oldClOrdId, String newClOrdId)`: Atomic update of both indexes on cancel/replace
- `isClOrdIdUsed(String clOrdId)`: Returns `true` if `clOrdId` has ever been used in this session (including terminal orders)
- `countNonTerminal(int sessionId)`: Returns count of non-terminal entries for the given sessionId; called by `CancelOnDisconnectHandler` at disconnect

**Topology B/C persistence:**
- Every `put()` and `updateClOrdId()` call appends to a Chronicle Queue log
- On restart: rebuilt by `replay()` from the entire log from the beginning (hard requirement SL-01)
- Partial recovery is not acceptable -- the log is replayed in full

**Invariants:**
- `clOrdId` to `orderId` index for terminal orders is retained for the session lifetime to detect reuse
- Index pruned on session teardown

### 5.11 SessionDispatcher

Routes encoded `MatchingCommand`s to the correct sequencer `Transport` endpoint.

**Responsibilities:**
- Holds one `Transport<MatchingCommand, MatchingEvent>` per sequencer shard
- Routes by `instrumentId`: `shard = instrumentToShardMap.get(instrumentId)`
- The `instrumentToShardMap` is populated at startup from the instrument-to-shard config mapping; mutable at runtime via the **migration cut-over update protocol** below
- `CancelAll` and `KillSwitch*` commands are broadcast to all shards

**Routing-map update protocol (ADR-028 instrument migration).**

The `instrumentToShardMap` is held as an `AtomicReference<int[]>` (or `AtomicReference<ImmutableMap<Integer,Integer>>` if instrument ids are sparse). The session dispatch thread reads it via a single volatile-get on every command — zero etcd I/O on the hot path. Updates happen as **immutable-snapshot swaps**:

1. A control-plane thread (notified by `InstrumentMigrator` via the cut-over completion signal) constructs a new immutable map reflecting the post-migration routing.
2. The control-plane thread invokes `instrumentToShardMap.set(newMap)` (atomic reference swap).
3. The next dispatch read on the session thread observes the new map; any in-flight dispatch using the old map completes against the (still-correct, pre-cut-over) source shard.

Correctness during cut-over relies on ADR-028's fence: between the old primary's `lastAcceptedSeqNum = F` and the new primary's `firstAcceptedAfterPromotion = F+1`, **either** shard accepts commands for the migrating instrument safely (the source still owns the book up to F; the target owns it from F+1). A session dispatch that reads the old map and sends to the source between cut-over advance and map-swap simply produces a command that the source will reject with `OrdStatus=Rejected` once it observes the cut-over fence has passed — the session-layer treats this exactly like a transient rejection and re-routes via the new map on retry.

The dispatch hot path therefore does **zero** orchestrator I/O. The session thread never reads etcd, never holds a lock against the control-plane update thread, and never blocks on migration state. This closes ADR-028 Open Question 8 ("Order routing during migration") via the volatile-swap mechanism captured here. Surfaced and codified by the F-036 independent design review (`docs/system-design/features/036-production-orchestration/design.md §10` — review finding G1).

**Key method:**
```java
boolean dispatch(MatchingCommand command) {
    int ct = command.commandType();
    boolean isBroadcast = ct == CommandType.CANCEL_ALL.wireValue()
        || ct == CommandType.KILL_SWITCH_SESSION.wireValue()
        || ct == CommandType.KILL_SWITCH_FIRM.wireValue()
        || ct == CommandType.KILL_SWITCH_ACCOUNT.wireValue();

    if (isBroadcast) {
        boolean allSent = true;
        for (Transport<MatchingCommand, MatchingEvent> shard : shards) {
            if (!shard.send(command)) allSent = false;
        }
        return allSent;
    }
    int shard = instrumentToShardMap.get(command.instrumentId());
    return shards[shard].send(command);
}
```

**Backpressure handling:** If `Transport.send()` returns `false` (queue full), the session thread sends `ExecutionReport(OrdStatus=Rejected, OrdRejReason=99, Text="Throttled -- internal queue full")` to the client and increments `queue.inbound.overflow` metric.

### 5.12 LastTradePriceCache

Per-instrument last-trade price cache for pre-trade price band checks.

**Structure:**
```java
// LongHashMap<LastTradeEntry> keyed on instrumentId (Agrona, off-heap-friendly)
class LastTradeEntry {
    long clobLastPx;        // Updated by CLOB fills
    long rfqLastPx;         // Updated by RFQ fills
    LastUpdateSource lastUpdateSource; // CLOB or RFQ
}
```

**Behavior:**
- `updateClob(int instrumentId, long fillPrice)`: Updates CLOB slot, sets source to CLOB
- `updateRfq(int instrumentId, long fillPrice)`: Updates RFQ slot, sets source to RFQ
- `getForStopTrigger(int instrumentId)`: Returns CLOB slot only (stop triggers use CLOB price)
- `getForPriceBand(int instrumentId)`: Returns most recently updated slot (whichever source updated last)
- Seeded at startup by `ReferencePriceStore.loadInto()`
- Persisted at market close and graceful shutdown by `ReferencePriceStore.persist()`

### 5.13 BestPriceCache

Per-instrument best bid/ask cache for `BEST_OPPOSITE` pre-trade price band checks.

**Structure:**
```java
// LongHashMap<BestPrices> keyed on instrumentId
class BestPrices {
    long bestBidPx;  // Fixed-point x 10,000; 0 if no bid
    long bestAskPx;  // Fixed-point x 10,000; 0 if no ask
}
```

**Updated from:** `PriceReference` events (eventType=3) received on the per-session SPSC queue.

### 5.14 GtdExpiryMonitor

Dedicated low-priority thread that monitors GTD order expiry times.

**Structure:**
```java
// PriorityQueue sorted by expireAt (ascending)
record GtdEntry(long expireAt, long orderId, int sessionId) {}
PriorityQueue<GtdEntry> expiryQueue;
```

**Behavior:**
- Session thread calls `register(long expireAt, long orderId, int sessionId)` when a GTD order is accepted
- Monitor thread sleeps until the next `expireAt` time
- On wake: synthesizes a `Cancel` command (commandType=2, orderId, instrumentId) and enqueues to `SessionDispatcher` (same MPSC path as FIX client cancels)
- On restart (Topology B/C): rebuilds the priority queue from `OrderContextStore` during event-log catch-up; orders whose `expireAt` has already passed are expired immediately

**Thread lifecycle:**
- Started after recovery is complete
- Stopped during graceful shutdown before session threads finish (to prevent new Cancel commands after MPSC drain)

### 5.15 MarketStateManager

Shared flag indicating whether the market is open for trading.

```java
public class MarketStateManager {
    private volatile boolean open;

    public boolean isOpen() { return open; }
    public void setOpen(boolean open) { this.open = open; }
}
```

Set by `TradingScheduler` (in `market-app`) via scheduled cron tasks. Read by `PreTradeValidator` for trading hours enforcement.

### 5.16 SessionTradingStateCache

Cross-session-readable cache of per-instrument trading state (phase and circuit breaker status).

**Naming note:** This class is named `SessionTradingStateCache` to distinguish it from `InstrumentStateStore` in `market-matching`. `InstrumentStateStore` is single-threaded and `LongHashMap`-based (matching thread only). `SessionTradingStateCache` is `ConcurrentHashMap`-based for safe cross-session reads — multiple session threads read it concurrently; the `TradingScheduler` and operator commands write to it.

```java
public class SessionTradingStateCache {
    // ConcurrentHashMap for safe cross-thread visibility (reads dominate; small map)
    private final ConcurrentHashMap<Integer, TradingState> states = new ConcurrentHashMap<>();

    public TradingState get(int instrumentId) { return states.getOrDefault(instrumentId, TradingState.CONTINUOUS); }
    public void set(int instrumentId, TradingState state) { states.put(instrumentId, state); }
}
```

**Thread affinity:** `set()` called from `TradingScheduler` (Spring scheduler thread) or operator admin command handler; `get()` called from session threads (T1) inside `PreTradeValidator` step 3.

### 5.17 SessionEventLogWatermark

Durable record of the last matching-layer event log position processed by the session layer.

**Behavior:**
- Updated after each event batch: `advance(long position)`
- Persisted to a metadata file (Topology B/C) via `FileChannel.force(true)`; `WatermarkFsyncException` on failure terminates the session process (SL-02)
- On restart: read to determine the starting position for event-log catch-up; absent or corrupt file returns 0 with a WARN log

### 5.18 EventLogCatchUpReader

On startup (Topology B/C): reads the matching-layer event log from the last watermark position to the current tail.

**Behavior:**
1. Read watermark from `SessionEventLogWatermark`
2. Open Chronicle Queue tailer at watermark position
3. For each `MatchingEvent`:
   - Look up `OrderContext` from `OrderContextStore`
   - Pass to `ExecutionReportBuilder.build()` to update fill tracking and generate `ExecutionReport`
   - Store generated `ExecutionReport` in QFJ message store for `ResendRequest` delivery
4. Advance watermark to current tail
5. Call `DuplicateEventFilter.primeFromCatchUp(shardId, highWaterEventSeqNo)` per shard
6. Set `recoveryComplete` flag on `MarketAcceptor`

### 5.19 QuiescenceMonitor

Tracks conditions for planned-update quiescence gating.

**Quiescence conditions (must all hold for `min-quiet-seconds`):**
1. Zero new `MatchingCommand`s submitted to the sequencer
2. Zero active non-terminal `RfqSession`s
3. All per-session outbound `MatchingEvent` queues empty

**Configuration:**
- `market.session.quiescence.min-quiet-seconds`: minimum quiet duration (required for Topology B/C)
- `market.session.quiescence.max-wait-seconds`: timeout (0 = unlimited)
- `market.session.quiescence.timeout-action`: `ALERT` or `FORCE`

**Behavior:**
- Reports blocking conditions as metrics and structured log entries
- On quiescence achieved: triggers graceful shutdown sequence
- On max-wait timeout with `FORCE`: proceeds with graceful logout regardless
- On max-wait timeout with `ALERT`: emits alert and continues waiting

### 5.20 ReferencePriceStore

Interface for persisting and loading per-instrument reference prices across restarts.

```java
public interface ReferencePriceStore {
    void loadInto(LastTradePriceCache cache);
    void persist(LastTradePriceCache cache);
}
```

**Implementations:**

| Class | Config value | Backend |
|-------|-------------|---------|
| `FileReferencePriceStore` | `FILE` | CSV file at `market.session.reference-price.file-path`; one line per instrument: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis` |
| `JdbcReferencePriceStore` | `JDBC` | `market_reference_prices` table via `JdbcTemplate` |

Selected by `market.session.reference-price.store-type` (`NONE`, `FILE`, `JDBC`).

### 5.21 AccountRegistry

Maps FIX `Account` string (tag 1) to compact int32 `accountId` for `MatchingCommand.accountId()`.

**Data structure:** `Object2IntHashMap<String>` (Agrona) — avoids `Integer` boxing on lookup, pre-sized to the expected number of configured accounts. Missing-value sentinel is `0` (no account / SMP disabled).

**Constructor dependencies:**
```java
public AccountRegistry(int initialCapacity)
```

**Key methods:**
```java
/**
 * Registers a (accountString, accountId) mapping at startup.
 * Must not be called after the registry is in use.
 */
void register(String account, int accountId);

/**
 * Returns the integer accountId for the given FIX Account string.
 * Returns 0 if the account string is null, empty, or not registered.
 */
int lookup(String account);
```

Populated at startup by `FirmConfigLoader` from JDBC or YAML configuration. Immutable after startup — no synchronization is required on the hot path.

### 5.22 InstrumentRegistry

Maps FIX `Symbol` to `instrumentId` and holds per-instrument configuration.

```java
public class InstrumentRegistry {
    // Populated at startup from instrument config
    record InstrumentConfig(
        int instrumentId,
        String symbol,
        int tickSize,
        long minPrice,
        long maxPrice,
        long minQty,
        long maxQty,
        int lotSize,
        boolean priceBandEnabled,
        String priceBandReference,   // "LAST_TRADE" or "BEST_OPPOSITE"
        int priceBandWidthBps,
        TradingMode tradingMode,
        long minDisplayQty,
        boolean aggressivenessEnabled,
        int aggressivenessMaxTicks,
        int aggressivenessMaxBps,
        boolean pegOrdersEnabled
    ) {}

    int lookup(String symbol);          // returns -1 if unknown
    InstrumentConfig configFor(int instrumentId);
}
```

### 5.23 PendingCancelAllRegistry

Tracks sessionIds with in-flight `CancelAll` commands.

```java
public class PendingCancelAllRegistry {
    // Key: (senderCompId + ":" + targetCompId)
    private final ConcurrentHashMap<String, AtomicInteger> pending = new ConcurrentHashMap<>();

    /** Register a new pending CancelAll with the given initial pending count. */
    void register(int sessionId, String senderCompId, String targetCompId, int pendingCount);

    /**
     * Decrement pending count for this session.
     * When count reaches zero, removes the entry (unblocks reconnect).
     */
    void decrementAndClearIfZero(String senderCompId, String targetCompId);

    /** Returns true if this FIX session identity has a pending CancelAll. */
    boolean contains(String senderCompId, String targetCompId);

    /**
     * Returns true if this sessionId integer value is still referenced.
     * Used by sessionId wrap-around safety check in allocateSessionId().
     */
    boolean containsSessionId(int sessionId);
}
```

- `register()` called when `CancelAll` is dispatched on disconnect
- `decrementAndClearIfZero()` called (via `CodCompletionNotifier`) for each Cancelled event processed by the audit consumer
- `contains()` checked at Logon time to gate reconnection
- `containsSessionId()` checked by `MarketAcceptor.allocateSessionId()` to skip in-use values on wrap

### 5.24 ExecIdGenerator

Generates monotonically increasing `ExecID` (tag 17) values.

```java
public class ExecIdGenerator {
    private final AtomicLong counter; // Persisted to file across restarts

    public String next() {
        return Long.toString(counter.incrementAndGet());
    }
}
```

Unique across all sessions and restarts. Counter persisted to a metadata file.

### 5.25 CancelOnDisconnectHandler

Encapsulates the cancel-on-disconnect (CoD) logic invoked by `MarketAcceptor.onLogout()`.

**Responsibilities:**
- Checks the `cancel-on-disconnect` configuration for the disconnecting session via `ParticipantRegistry`
- Counts non-terminal `OrderContext` entries for this `sessionId` in `OrderContextStore` (`pendingCount`)
- If `pendingCount == 0`: skips CancelAll; does not register in `PendingCancelAllRegistry`
- Otherwise: constructs a `CancelAll` command (commandType=4, sessionId) and dispatches to all shards via `SessionDispatcher`
- Removes the session's SPSC outbound queue reference from `SessionDispatcher`'s routing table before enqueuing (so subsequent Cancelled events route to the audit path only)
- Registers `(senderCompId, targetCompId, pendingCount)` in `PendingCancelAllRegistry`

**Constructor dependencies:**
```java
public CancelOnDisconnectHandler(
    ParticipantRegistry participantRegistry,
    OrderContextStore orderContextStore,
    SessionDispatcher sessionDispatcher,
    PendingCancelAllRegistry pendingCancelAllRegistry
)
```

**Key method:**
```java
/**
 * Invoked by MarketAcceptor.onLogout() for every disconnecting session.
 * No-op if cancel-on-disconnect is disabled for the session.
 *
 * @param sessionId    the integer sessionId of the disconnecting session
 * @param fixSessionId the QFJ session identity for registry keying
 */
void onDisconnect(int sessionId, quickfix.SessionID fixSessionId);
```

**Thread safety:** Called from the QFJ acceptor thread only. No shared mutable state beyond the injected dependencies (which are thread-safe by contract).

### 5.26 DuplicateEventFilter

Per-session duplicate event detection using `eventSeqNo` from `MatchingEvent`.

**Purpose:** In Topology B/C, after an unplanned matching-layer failover, the same `MatchingEvent`s may be replayed from the event log before the session layer has a chance to update its watermark. `DuplicateEventFilter` discards events whose `eventSeqNo` is not strictly greater than the last processed value, ensuring each event is acted on exactly once.

**Algorithm:**
1. Each `SessionHandler` owns one `DuplicateEventFilter` instance.
2. The filter maintains a `long[] lastProcessedEventSeqNo` array, one slot per matching shard.
3. On receiving a `MatchingEvent`, call `DuplicateEventFilter.accept(event, shardId)`.
4. If `event.eventSeqNo() > 0 && event.eventSeqNo() <= lastProcessedEventSeqNo[shardId]`, discard (return `false`).
5. Otherwise, update the high-water mark and return `true`.
6. In Topology A, `eventSeqNo()` is always `0` — the filter is a no-op (all events pass).

**Data structure:**
```java
public class DuplicateEventFilter {
    private final long[] lastProcessedEventSeqNo;

    public DuplicateEventFilter(int shardCount) {
        this.lastProcessedEventSeqNo = new long[shardCount];
    }

    public boolean accept(MatchingEvent event, int shardId) {
        long seqNo = event.eventSeqNo();
        if (seqNo > 0 && seqNo <= lastProcessedEventSeqNo[shardId]) return false;
        if (seqNo > lastProcessedEventSeqNo[shardId]) lastProcessedEventSeqNo[shardId] = seqNo;
        return true;
    }

    public void primeFromCatchUp(int shardId, long highWaterEventSeqNo) {
        if (highWaterEventSeqNo > lastProcessedEventSeqNo[shardId]) {
            lastProcessedEventSeqNo[shardId] = highWaterEventSeqNo;
        }
    }
}
```

**Thread safety:** Single-threaded. Each `SessionHandler` owns its own `DuplicateEventFilter` instance; no sharing across sessions. `EventLogCatchUpReader` calls `primeFromCatchUp()` before any session thread accesses the filter — no race.

**Scope:** `PriceReference` (eventType=3) and `KILL_SWITCH_RFQ` (eventType=4) events are idempotent or synthetic with `eventSeqNo=0` and are always passed through.

### 5.27 FirmRegistry

Maps integer `firmId` to firm metadata. Counterpart to `ParticipantRegistry` at the firm level.

**Responsibilities:**
- Provides firm name, drop-copy session list, and SMP enabled flag by `firmId`
- Consulted by `DropCopyDispatcher` to identify active drop-copy sessions for a given firm
- Consulted by `FIXTranslator` to determine whether firm-level SMP is enabled

**Data structure:**
```java
public class FirmRegistry {
    record FirmConfig(
        int firmId,
        String firmName,
        boolean smpEnabled,
        List<String> dropCopySenderCompIds   // SenderCompID values of DC sessions for this firm
    ) {}

    // Int2ObjectHashMap<FirmConfig> (Agrona) — avoids Integer boxing on lookup
    private final Int2ObjectHashMap<FirmConfig> byFirmId;

    public FirmConfig configFor(int firmId);     // returns null if not found
    void register(FirmConfig config);            // called by FirmConfigLoader at startup
}
```

**Thread safety:** Immutable after startup. Populated by `FirmConfigLoader` before any session threads start; no synchronization required on the read path.

### 5.28 FirmConfigLoader

Loads firm and participant configuration from JDBC or YAML at startup; populates `FirmRegistry` and `ParticipantRegistry`.

**Responsibilities:**
- Reads firm rows (firmId, firmName, smpEnabled, drop-copy session list) and populates `FirmRegistry`
- Reads participant rows (senderCompId, targetCompId, firmId, sessionType, allowed instruments, CoD config) and populates `ParticipantRegistry`
- Reads account rows (accountString, accountId, firmId) and populates `AccountRegistry`
- Supports two backends: JDBC (`FirmConfigLoader` queries named SQL views) and YAML (flat config file parsed at startup)

**Constructor dependencies:**
```java
public FirmConfigLoader(
    FirmRegistry firmRegistry,
    ParticipantRegistry participantRegistry,
    AccountRegistry accountRegistry,
    DataSource dataSource   // null for YAML mode; injected by market-app
)
```

**Key method:**
```java
/**
 * Loads all configuration from the configured backend.
 * Must be called once before any session threads are started.
 * Throws IllegalStateException if any required configuration is missing.
 */
void load();
```

**Thread safety:** Called once from the startup thread. Not thread-safe; must not be called concurrently.

### 5.29 KillSwitchRegistry

Holds the in-memory sets of blocked sessions, firms, and accounts. Checked at `PreTradeValidator` step 0 on every inbound order.

```java
public final class KillSwitchRegistry {
    private final Set<SessionIdentity> blockedSessions  = ConcurrentHashMap.newKeySet();
    private final Set<Integer>         blockedFirms      = ConcurrentHashMap.newKeySet();
    private final Set<Integer>         blockedAccounts   = ConcurrentHashMap.newKeySet();

    public KillSwitchRegistry(MeterRegistry meterRegistry) { ... }

    public void block(KillSwitchScope scope, SessionIdentity sessionId, int firmId, int accountId) { ... }
    public void unblock(KillSwitchScope scope, SessionIdentity sessionId, int firmId, int accountId) { ... }
    public BlockResult isBlocked(SessionIdentity sessionId, int firmId, int accountId) { ... }
    public BlockedTargets queryBlocked() { ... }
}
```

Initialized empty on every process start with an unconditional WARN (blocks do not survive restart). `isBlocked()` performs three O(1) `contains()` calls — no allocation, no locking. `block()` and `unblock()` use `ConcurrentHashMap.newKeySet()` CAS operations.

**Micrometer gauges:** `kill-switch.blocked.sessions`, `kill-switch.blocked.firms`, `kill-switch.blocked.accounts` — registered at construction.

### 5.30 KillSwitchNotifier

Constructs and sends FIX `TradingSessionStatus` (35=h) for kill switch events.

```java
public final class KillSwitchNotifier {
    public void notifyKillSwitchActivated(SessionIdentity target, KillSwitchScope scope,
                                          String scopeLabel, quickfix.SessionID fixSessionId) { ... }
    // TradSesStatus=3, Text="Kill switch activated — order entry blocked for {scopeLabel}"

    public void notifyKillSwitchReleased(SessionIdentity target, KillSwitchScope scope,
                                         String scopeLabel, quickfix.SessionID fixSessionId) { ... }
    // TradSesStatus=17, Text="Kill switch released — order entry resumed for {scopeLabel}"
}
```

Called only from `AdminCommandHandler` on the admin command listener thread.

### 5.31 ParticipantSuspensionRegistry

Thread-safe registry of suspended participants, checked by `PreTradeValidator` at step 4. Written by `SessionAdminCommandHandler` in response to `SUSPEND_PARTICIPANT` and `UNSUSPEND_PARTICIPANT` admin commands (Feature 021).

**Package:** `com.soliscode.market.session`

**Thread safety:** Written from the admin command listener thread (in Topology B/C via `AdminCommandListener`; in Topology A via `InProcessAdminTransport` calling thread). Read from all session threads (T1) via `PreTradeValidator`. Implemented as a `CopyOnWriteArraySet<String>` for read-heavy access patterns — suspension and unsuspension are rare operator actions.

**Constructor dependencies:**
```java
public ParticipantSuspensionRegistry()
```
No external dependencies. Initialized empty.

**Key methods:**
```java
/**
 * Marks a participant as suspended. Subsequent NOS/CancelReplace from this
 * SenderCompID will be rejected at PreTradeValidator step 4.
 * Thread-safe: CopyOnWriteArraySet.add() is atomic.
 */
public void suspend(String senderCompId);

/**
 * Removes a participant's suspension. Subsequent orders are accepted (subject
 * to other pre-trade checks).
 * Thread-safe: CopyOnWriteArraySet.remove() is atomic.
 */
public void unsuspend(String senderCompId);

/**
 * Returns true if the given SenderCompID is currently suspended.
 * Called from PreTradeValidator on every inbound order.
 * Thread-safe: CopyOnWriteArraySet.contains() is lock-free on the read side.
 */
public boolean isSuspended(String senderCompId);

/**
 * Returns an immutable snapshot of all currently suspended SenderCompID strings.
 * Used by SessionAdminCommandHandler to populate QUERY_ALL_SESSIONS and
 * QUERY_PARTICIPANT responses.
 */
public Set<String> snapshot();
```

**`PreTradeValidator` integration:**
```java
// Step 4 in PreTradeValidator.validate():
if (participantSuspensionRegistry.isSuspended(session.getSenderCompID())) {
    return reject(command, OrdRejReason.BROKER_OPTION, "Participant suspended");
}
```

`OrderCancelRequest` (35=F) bypasses this check: cancels are always forwarded regardless of suspension state, consistent with the kill switch exemption at step 0 and Feature 021 Rule AD-12.

---

### 5.32 SessionAdminCommandHandler

Implements `AdminCommandHandler` (from `market-api`) for the session process. Handles admin commands directed to the session layer via `AdminTransport`. In Topology A, `market-app` wires this as the target of an `InProcessAdminTransport`. In Topology B/C, `AdminCommandListener` receives TCP frames and calls `handle()` on its dedicated listener thread.

**Package:** `com.soliscode.market.session`

**Thread safety:** `handle()` is called from the admin command listener thread (single dedicated thread in Topology B/C). All reads of session-layer state that are normally session-thread-only (e.g., `OrderContextStore` open order counts) are accessed via synchronized snapshot methods rather than direct field access.

**Constructor dependencies:**
```java
public SessionAdminCommandHandler(
    ParticipantSuspensionRegistry participantSuspensionRegistry,
    ParticipantRegistry participantRegistry,
    OrderContextStore orderContextStore,
    KillSwitchNotifier killSwitchNotifier,
    /* map of sessionId -> SessionRateLimitContext, maintained by MarketAcceptor */
    Map<Integer, SessionRateLimitContext> sessionRateLimitContexts
)
```

**Handled command types:**

| `AdminCommandType` | Action |
|--------------------|--------|
| `SUSPEND_PARTICIPANT` (10) | Calls `participantSuspensionRegistry.suspend(compId)` where `compId` is resolved from `command.sessionId()` via `ParticipantRegistry`; sends FIX `TradingSessionStatus` notification via `KillSwitchNotifier` |
| `UNSUSPEND_PARTICIPANT` (11) | Calls `participantSuspensionRegistry.unsuspend(compId)`; sends FIX `TradingSessionStatus` notification |
| `QUERY_ALL_SESSIONS` (23) | Returns a JSON payload of all connected sessions with their state, order counts (via `orderContextStore.snapshotOpenOrderCount()`), and suspended status |
| `QUERY_SESSION_DETAIL` (24) | Returns session-level detail: open order count, rate limit utilization (`WeightedTokenBucket.utilizationPct()`), OTR current ratio, suspended flag |
| `QUERY_PARTICIPANT` (25) | Returns participant metadata from `ParticipantRegistry` plus current suspension status |
| `QUERY_SYSTEM_HEALTH` (26) | Returns session-process contribution: `{ "process": "session", "status": "UP", "suspendedParticipants": N, "activeSessions": M }` |

Commands not in the above list return `AdminResponse(status=NOT_FOUND, correlationId=cmd.correlationId())`.

**Key method:**
```java
/**
 * Dispatches the admin command to the appropriate handler method.
 * Called from the admin command listener thread.
 *
 * @param command  the decoded AdminCommand from market-api
 * @return AdminResponse (never null); status=OK on success, ERROR/NOT_FOUND on failure
 */
@Override
public AdminResponse handle(AdminCommand command);
```

**`QUERY_SESSION_DETAIL` rate-limit integration:** Until Feature 027 is fully wired, rate limit utilization fields in the response are populated from `sessionRateLimitContexts` if present, or return `-1` as a placeholder. This follows the Feature 021 design note (AC-AD-18).

---

### 5.33 WeightedTokenBucket

Per-session continuous fractional token bucket (Feature 027).

```java
public class WeightedTokenBucket {
    private final double capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;
    private boolean warningFiredThisCycle = false;

    public boolean tryConsume(double weight) { ... }
    public void refund(double weight) { ... }
    public double utilizationPct() { ... }
    public boolean shouldFireWarning(double thresholdPct) { ... }

    private void refill() {
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        double toAdd = elapsed * refillPerSecond / 1_000_000_000.0;
        tokens = Math.min(capacity, tokens + toAdd);
        lastRefillNanos = now;
    }
}
```

Created at Logon (filled to capacity), discarded at Logout. Single-threaded (session QFJ thread T1) — no synchronization. `warningFiredThisCycle` is reset when `utilizationPct()` returns >= `warningThresholdPct`.

### 5.34 FirmTokenBucket

Firm-level aggregate token bucket shared across sessions belonging to the same firm.

```java
public class FirmTokenBucket {
    private final double capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;

    /** Thread-safe: synchronized on this. Returns true and deducts if tokens >= weight. */
    public synchronized boolean tryConsume(double weight) { ... }

    /** Thread-safe: synchronized on this. Refunds weight tokens. */
    public synchronized void refund(double weight) { ... }
}
```

The critical section is sub-microsecond (two arithmetic operations + one `System.nanoTime()` call). `synchronized` is used over CAS retry loops for simplicity, consistent with `PositionStore` and `DailyVolumeStore`.

### 5.35 FirmTokenBucketRegistry

Registry of per-firm token buckets. Created once at startup; entries never removed.

```java
public class FirmTokenBucketRegistry {
    private final ConcurrentHashMap<Integer, FirmTokenBucket> buckets = new ConcurrentHashMap<>();

    public FirmTokenBucket bucketFor(int firmId) { ... }
    public void register(int firmId, FirmTokenBucket bucket) { ... }
}
```

Populated before any session threads start. Session threads read via non-blocking `ConcurrentHashMap.get()`.

### 5.36 MessageWeightTable

Immutable lookup table mapping FIX `MsgType` to consumption weight.

```java
public class MessageWeightTable {
    private final Map<String, Double> weights;

    public double weightFor(String msgType) {
        return weights.getOrDefault(msgType, 0.0);
    }
}
```

Loaded at startup from `market.rate-limit.weight.*` config. Session-level FIX messages (Logon, Logout, Heartbeat, ResendRequest, SequenceReset) are never passed to `RateLimitChecker` and therefore are never in this table.

### 5.37 OrderToTradeMonitor

Per-session rolling-window order-to-trade ratio tracker using a circular buffer.

```java
public class OrderToTradeMonitor {
    private final int windowSeconds;
    private final long[] orderSlots;   // pre-allocated; size = windowSeconds
    private final long[] tradeSlots;   // pre-allocated; size = windowSeconds
    private int currentSlotIndex;
    private long lastSlotEpochSecond;

    public OrderToTradeMonitor(int windowSeconds) { ... }

    /** Called when an order passes all pre-trade checks and is forwarded. */
    public void recordOrder() { ... }

    /** Called from ExecutionReportBuilder on ExecType=Fill or PartialFill. */
    public void recordTrade() { ... }

    /** Returns Double.POSITIVE_INFINITY when tradeCount == 0. */
    public double currentRatio() { ... }
}
```

Pre-allocated at session Logon; no per-message allocation. Both `recordOrder()` and `recordTrade()` run on the session thread (T1) — no synchronization needed. `advanceSlots()` zeroes expired slots using `System.currentTimeMillis() / 1000`.

### 5.38 RateLimitChecker

Orchestrates all rate-limit logic at `PreTradeValidator` step 11.

```java
public class RateLimitChecker {
    private final MessageWeightTable weightTable;
    private final FirmTokenBucketRegistry firmBucketRegistry;
    private final boolean firmBucketEnabled;
    private final Double warningThresholdPct;   // null = disabled
    private final Double otrMaxRatio;           // null = disabled
    private final OtrAction otrAction;          // MONITOR or REJECT

    /**
     * @param msgType     FIX MsgType string (e.g. "D", "F", "G")
     * @param sessionCtx  per-session rate-limit state; null = rate limiting disabled
     * @param firmId      integer firmId; 0 = no firm
     * @return null if check passes; rejection reason string if rejected
     */
    public String check(String msgType, SessionRateLimitContext sessionCtx, int firmId) { ... }
}
```

Flow: `weightFor(msgType)` → session `tryConsume(weight)` → firm `tryConsume(weight)` (with session refund on rejection) → warning threshold check → OTR check. Returns `null` on pass or a rejection string on failure.

### 5.39 SessionRateLimitContext

Per-session rate-limit state holder.

```java
public class SessionRateLimitContext {
    private final WeightedTokenBucket tokenBucket;   // null if no rate limit configured
    private final OrderToTradeMonitor otrMonitor;    // null if OTR not configured

    public WeightedTokenBucket tokenBucket() { return tokenBucket; }
    public OrderToTradeMonitor otrMonitor() { return otrMonitor; }
}
```

Created at Logon via `SessionHandler.onLogon()` using per-session override config or global config. If neither is configured, the token bucket is `null` and `RateLimitChecker` returns `null` immediately (rate limiting disabled for this session). Discarded at Logout.

---

## 6. Configuration

### 6.1 FIX Session Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.order-entry.port` | int | required | FIX order-entry acceptor port (port A) |
| `market.market-data.port` | int | required | FIX market-data acceptor port (port B) |
| `market.drop-copy.port` | int | required (if DC configured) | FIX drop copy acceptor port (port C) |
| `market.sessions.heartbeat-policy` | enum | `SERVER_WINS` | `SERVER_WINS` or `CLIENT_WINS` |
| `market.sessions.seq-num-reset-policy` | enum | `CONTINUE` | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` |
| `market.sessions.double-logon-policy` | enum | `FORCE_LOGOUT_OLD` | `FORCE_LOGOUT_OLD` or `REJECT_NEW` |
| `market.sessions.min-heartbeat-interval` | int (s) | 5 | Minimum acceptable HeartBtInt from clients |
| `market.session.store-type` | enum | `FILE` | `FILE` or `MEMORY` (QFJ message store type) |
| `market.session.store-path` | path | `./data/sessions` | FileStore directory for QFJ |
| `market.session.log-path` | path | `./logs/sessions` | QFJ session log directory |

### 6.2 Per-Session Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.sessions[].server-comp-id` | string | required | Server-side SenderCompID |
| `market.sessions[].client-comp-id` | string | required | Client-side TargetCompID |
| `market.sessions[].heartbeat-interval` | int (s) | 30 | Server's expected HeartBtInt |
| `market.sessions[].cancel-on-disconnect` | boolean | `true` | Whether disconnect triggers CancelAll |
| `market.sessions[].session-type` | enum | `ORDER_ENTRY` | `ORDER_ENTRY`, `DROP_COPY`, `MARKET_DATA` |
| `market.sessions[].firm-id` | string | null | Firm identifier; required for DROP_COPY sessions |
| `market.sessions[].allowed-instruments` | list or `*` | `*` | Instrument allowlist; `*` = all |
| `market.sessions[*].rate-limit.capacity` | int | none | Session-specific bucket capacity override |
| `market.sessions[*].rate-limit.refill-per-second` | int | none | Session-specific refill rate override |

### 6.3 Pre-Trade Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.pre-trade.transact-time-staleness-ms` | long | 30000 | Max age of TransactTime before rejection |
| `market.pre-trade.transact-time-future-skew-ms` | long | 5000 | Max future skew tolerance |
| `market.pre-trade.max-resting-orders` | int | 10000 | Max concurrent resting orders per session |

### 6.4 Reference Price Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.session.reference-price.store-type` | enum | `NONE` | `NONE`, `FILE`, `JDBC` |
| `market.session.reference-price.file-path` | path | — | Required when store-type=FILE |

### 6.5 Quiescence Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.session.quiescence.min-quiet-seconds` | int | required (Topology B/C) | Minimum seconds all conditions must hold |
| `market.session.quiescence.max-wait-seconds` | int | 0 | Max wait; 0 = unlimited |
| `market.session.quiescence.timeout-action` | enum | `ALERT` | `ALERT` or `FORCE` |

### 6.6 Drop Copy Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.drop-copy.port` | int | required (if DC sessions configured) | Dedicated FIX acceptor port |
| `market.drop-copy.queue-size` | int | 4096 | Per-session MPSC queue capacity |
| `market.drop-copy.store-path` | path | `./data/drop-copy-sessions` | FileStore path for DC sessions |

### 6.7 Firm Configuration

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.session.firm-config.source` | enum | `YAML` | `JDBC` or `YAML`; selects `FirmConfigLoader` backend |
| `market.session.firm-config.yaml-path` | path | — | Required when source=YAML; path to firm/participant config file |
| `market.session.firm-config.jdbc-url` | string | — | Required when source=JDBC; JDBC URL for firm config database |

### 6.8 Rate Limiting Configuration (Feature 027)

| Parameter | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.rate-limit.session.capacity` | int | none (disabled) | Session bucket token capacity; also initial fill |
| `market.rate-limit.session.refill-per-second` | int | none (disabled) | Session bucket refill rate |
| `market.rate-limit.weight.new-order` | double | `1.0` | Weight for NewOrderSingle (35=D) |
| `market.rate-limit.weight.cancel` | double | `1.0` | Weight for OrderCancelRequest (35=F) |
| `market.rate-limit.weight.cancel-replace` | double | `1.0` | Weight for OrderCancelReplaceRequest (35=G) |
| `market.rate-limit.weight.quote-request` | double | `1.0` | Weight for QuoteRequest (35=R) |
| `market.rate-limit.weight.quote` | double | `1.0` | Weight for Quote (35=S) |
| `market.rate-limit.weight.quote-response` | double | `1.0` | Weight for QuoteResponse (35=AJ) |
| `market.rate-limit.weight.quote-cancel` | double | `1.0` | Weight for QuoteCancel (35=Z) |
| `market.rate-limit.firm.enabled` | boolean | `false` | Enable firm-level aggregate bucket |
| `market.rate-limit.firm.capacity` | int | required if firm.enabled | Max firm bucket tokens |
| `market.rate-limit.firm.refill-per-second` | int | required if firm.enabled | Firm bucket refill rate |
| `market.rate-limit.warning-threshold-pct` | int 1–99 | none | Send TradingSessionStatus warning below this % of session capacity |
| `market.rate-limit.otr.window-seconds` | int >= 1 | `300` | OTR rolling window duration in seconds |
| `market.rate-limit.otr.max-ratio` | double >= 0 | none (disabled) | Maximum OTR before action |
| `market.rate-limit.otr.action` | enum | `MONITOR` | `MONITOR` or `REJECT` |

---

## 7. Metrics

| Metric | Type | Description |
|--------|------|-------------|
| `session.messages.inbound` | Counter | Inbound FIX messages per session |
| `session.messages.outbound` | Counter | Outbound FIX messages per session |
| `session.orders.submitted` | Counter | Orders submitted to matching per session |
| `session.orders.rejected` | Counter | Orders rejected by pre-trade validation |
| `session.pretrade.rejection.{rule}` | Counter | Rejections by pre-trade rule (e.g., tick_size, price_band) |
| `queue.inbound.overflow` | Counter | Rejected due to inbound MPSC queue full |
| `queue.outbound.overflow` | Counter | SPSC outbound queue full (assertion failure) |
| `queue.rfq.overflow` | Counter | RFQ MPSC queue full |
| `session.gtd.expired` | Counter | GTD orders expired by GtdExpiryMonitor |
| `session.cancel_on_disconnect` | Counter | CancelAll commands sent on disconnect |
| `session.recovery.duration_ms` | Gauge | Time to complete crash recovery |
| `session.quiescence.blocking` | Gauge | Number of blocking conditions for quiescence |
| `session.quiescence.command.rate` | Gauge | Current 1-second command submission rate (QuiescenceMonitor) |
| `session.quiescence.active.rfqs` | Gauge | Current active RFQ count (QuiescenceMonitor) |
| `session.quiescence.outbound.depth` | Gauge | Total outbound queue depth across all sessions (QuiescenceMonitor) |
| `session.quiescence.timeout.total` | Counter | Times max-wait timeout fired in ALERT mode |
| `session.event.duplicate.total` | Counter | MatchingEvents discarded by DuplicateEventFilter (non-zero only after matching-layer failover) |
| `session.event.log.gap.total` | Counter | Event log gaps detected during catch-up |
| `drop_copy_reports_delivered_total` | Counter | TradeCaptureReports delivered per firm |
| `drop_copy_reports_queued` | Gauge | Reports queued per DC session |
| `drop_copy_queue_full_total` | Counter | DC queue full events per session |
| `kill-switch.blocked.sessions` | Gauge | Current count of blocked sessions |
| `kill-switch.blocked.firms` | Gauge | Current count of blocked firms |
| `kill-switch.blocked.accounts` | Gauge | Current count of blocked accounts |
| `rate-limit.session.rejected` | Counter | Orders rejected by session token bucket per session |
| `rate-limit.firm.rejected` | Counter | Orders rejected by firm token bucket per firm |
| `rate-limit.otr.breach` | Counter | OTR breaches in MONITOR mode per session |
| `rate-limit.otr.current` | Gauge | Current OTR per session (bridged into Micrometer by MetricsReporter) |

---

## 8. Module Dependencies

### 8.1 Compile-Time Dependencies

| Dependency | Module | Purpose |
|-----------|--------|---------|
| `market-api` | `com.soliscode.market.api` | All domain types, interfaces, and enums |

### 8.2 Runtime Dependencies

| Dependency | Version | Purpose |
|-----------|---------|---------|
| QuickFIX/J | 2.x | FIX 4.4 session state, sequence numbers, heartbeats, message parsing |
| Chronicle Queue | latest | `OrderContextStore` persistence log and event-log catch-up (Topology B/C only) |
| SLF4J + Log4j2 | latest | Logging (async appender for allocation-free hot-path logging) |

### 8.3 Not Dependencies (enforced by Maven)

- No `market-transport` dependency -- Transport and Codec injected by `market-app`
- No `market-matching` dependency -- layer isolation
- No `market-sequencer` dependency -- session sends to sequencer via Transport
- No Spring or Spring Boot -- annotation-free module
- No Agrona (directly) -- Agrona types used via `market-api` utility classes only; `LastTradePriceCache` uses Agrona `LongHashMap` as a runtime convenience, not a compile-time module dependency on `market-transport`

---

## 9. Design Notes

### 9.1 orderId Encoding

The internal `orderId` is a 64-bit signed long:
- Upper 16 bits: `sessionId` (allocated from wrapping counter)
- Lower 48 bits: per-session monotonic counter

This encoding allows the matching layer to recover the originating session from any `orderId` without extra metadata. The FIX wire `OrderID` (tag 37) is the decimal string representation of this value.

High sessionId values (>= 32768) produce negative `orderId` values. This is by design; `orderId` is an opaque token. `HashMap<Long, OrderContext>` and Agrona `LongHashMap<OrderState>` both handle negative keys correctly.

### 9.2 pendingReplace Flag Protocol

The `pendingReplace` flag on `OrderContext` prevents forwarding concurrent cancel/replace or cancel requests for the same order:

1. Set to `true` when `FIXTranslator` forwards a `CancelReplace` command
2. Any subsequent `CancelReplaceRequest` or `CancelRequest` while `pendingReplace=true` is immediately rejected with `OrderCancelReject (CxlRejReason=3, OrderAlreadyInPendingStatus)`
3. Cleared on resolution events: `ExecType=Replace`, `ExecType=Fill`, `ExecType=Cancelled`, `ExecType=Rejected`
4. `ExecType=PartialFill` does NOT clear the flag (a partial fill does not resolve the pending replace)

### 9.3 Session-Type Port Separation

Three FIX acceptor ports serve different session types:
- **Port A** (order-entry): Accepts NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest
- **Port B** (market-data): Accepts MarketDataRequest only
- **Port C** (drop copy): Read-only; receives TradeCaptureReport only

Cross-port messages are rejected with `BusinessMessageReject (MsgType=j, BusinessRejectReason=3)`.

### 9.4 CancelAll and PendingCancelAll Flow

1. FIX client disconnects or sends Logout
2. `MarketAcceptor.onLogout()` delegates to `CancelOnDisconnectHandler.onDisconnect(sessionId, fixSessionId)`
3. If CoD=true and `pendingCount > 0`: removes SPSC routing, constructs `CancelAll(commandType=4, sessionId)` and dispatches to all shards
4. Registers `(senderCompId, targetCompId, pendingCount)` in `PendingCancelAllRegistry`
5. Matching layer processes CancelAll: cancels all orders for the sessionId, emits Cancelled events to audit path
6. `AuditEventConsumer` calls `CodCompletionNotifier.onCodComplete()` for each Cancelled event, decrementing `pendingCount`
7. When `pendingCount` reaches zero, `PendingCancelAllRegistry` entry is removed
8. Reconnecting client is gated until the entry is cleared

### 9.5 Crash Recovery Sequence (Topology B/C)

1. Load QFJ session state (sequence numbers, sent message store) from file store
2. Replay `OrderContextStore` Chronicle Queue log from the beginning to rebuild all order contexts
3. Read `SessionEventLogWatermark` from metadata file
4. Wait for matching-layer `RecoveryHealthIndicator` to reach `RECOVERED`
5. Open matching-layer event log at watermark position
6. `EventLogCatchUpReader` processes all `MatchingEvent`s from watermark to current tail:
   - Update `OrderContext` fill tracking
   - Generate `ExecutionReport` and store in QFJ message store
7. Advance watermark to current tail; prime `DuplicateEventFilter` per shard
8. Rebuild `GtdExpiryMonitor` priority queue from non-terminal GTD orders in `OrderContextStore`
9. Expire any GTD orders whose `expireAt` has already passed
10. Set `recoveryComplete` flag -- start accepting Logon requests

### 9.6 Drop Copy Architecture

Drop copy fan-out is off the critical path:
1. `SessionHandler` accumulates the aggressive-side fill in `pendingAggressorEvent`/`pendingAggressorCtx`
2. When the passive-side fill arrives, `TradeCaptureReportBuilder` constructs the `TradeCaptureReport`
3. `DropCopyDispatcher.fanOut()` enqueues the report to each DC session's `MpscArrayQueue` (non-blocking)
4. `DropCopyConsumerThread` (T-DC) drains all DC queues in round-robin and calls `Session.sendToTarget()`

The DC queue uses `MpscArrayQueue` because the aggressive and passive sessions may be on different session threads — both call `fanOut()` concurrently. If the DC session is disconnected, the report is stored in the QFJ FileStore and delivered via ResendRequest on reconnect. If the queue is full, `drop_copy_queue_full_total` is incremented and the enqueue is skipped; the report is still in the QFJ FileStore.

### 9.7 ClOrdID Lifecycle

- `clOrdId` must be unique within a session among all orders (including terminal)
- On cancel/replace: `origClOrdId` is used to find the order; `OrderContext.clOrdId` is updated to the new value on confirmation
- The `clOrdId -> orderId` secondary index retains terminal entries for the session lifetime
- Index cleared only on: session teardown, or `Logon` with `ResetSeqNumFlag=Y` (Rule S-05)

### 9.8 Price Representation

All prices in the session layer use the same 64-bit fixed-point representation as the matching layer: `price x 10,000`. FIX decimal prices are converted to/from fixed-point at the FIX boundary:

```java
// FIX decimal -> fixed-point
long toFixedPoint(BigDecimal fixPrice) {
    return fixPrice.movePointRight(4).longValueExact();
}

// Fixed-point -> FIX decimal
BigDecimal fromFixedPoint(long fixedPoint) {
    return BigDecimal.valueOf(fixedPoint, 4);
}
```

### 9.9 Stop Order Trigger Reporting

FIX 4.4 has no `ExecType=Triggered (W)`. Stop triggers are reported as two `ExecType=New` reports:

1. **At acceptance:** `ExecType=0 (New)`, `OrdType=3 (Stop)` or `OrdType=4 (StopLimit)`, `OrdStatus=0 (New)`
2. **At trigger:** `ExecType=0 (New)`, `OrdType=1 (Market)` or `OrdType=2 (Limit)`, `OrdStatus=0 (New)`

The `OrdType` change from Stop/StopLimit to Market/Limit signals the trigger to the client. Both reports share the same `OrderID`. The trigger report is emitted before the converted order's matching sweep begins.

### 9.10 Duplicate Event Detection via eventSeqNo (Feature 014 — Session HA)

In Topology B/C, after an unplanned matching-layer failover, the matching layer may replay events from the event log that were already processed by the session layer before the failover. The `eventSeqNo` field on `MatchingEvent` (a Chronicle Queue append index, monotonically increasing per matching shard) is the correctness mechanism for detecting these duplicates.

Each `SessionHandler` owns one `DuplicateEventFilter` with a `long[]` array indexed by shard. The filter is primed by `EventLogCatchUpReader.primeFromCatchUp()` before the FIX acceptor opens, so events processed during catch-up do not need to be re-evaluated by the live drain loop.

`PriceReference` (eventType=3) and `KILL_SWITCH_RFQ` (eventType=4) events have `eventSeqNo=0` and are always passed through; `eventSeqNo=0` is treated as a pass-through sentinel.

### 9.11 Rate Limiting Architecture (Feature 027)

Rate limiting runs entirely on the session thread (T1) — not on the matching hot path — so standard Java objects and `System.nanoTime()` are acceptable. The design provides two levels:

- **Session bucket (`WeightedTokenBucket`):** per-session, single-threaded, no synchronization. Created at Logon; discarded at Logout. Session reconnect resets the bucket to full capacity (Rule AC-RL-25).
- **Firm bucket (`FirmTokenBucket`):** shared across all sessions for the same firm; `synchronized` for thread safety. Persists across session reconnects (Rule AC-RL-26).

The `RateLimitChecker` is injected into `PreTradeValidator` at step 11. A null `tokenBucket` in `SessionRateLimitContext` disables all rate limiting for that session (Rule RL-3). When firm limiting is enabled, the session bucket is checked first; if the session passes but the firm rejects, the consumed session tokens are refunded.

The `OrderToTradeMonitor` uses a pre-allocated circular buffer of `windowSeconds` slots (default 300). `recordOrder()` is called after `validate()` returns null (only accepted orders count); `recordTrade()` is called from `ExecutionReportBuilder.build()` on fills. Both calls are on the session thread — no synchronization needed.

### 9.12 SessionTradingStateCache vs InstrumentStateStore

`SessionTradingStateCache` (this module) is distinct from `InstrumentStateStore` in `market-matching`:

| | `SessionTradingStateCache` | `InstrumentStateStore` (market-matching) |
|--|---------------------------|------------------------------------------|
| Location | `market-session` | `market-matching` |
| Data structure | `ConcurrentHashMap<Integer, TradingState>` | `LongHashMap<TradingState>` (Agrona) |
| Thread model | Multiple session threads read; scheduler writes | Single matching thread; no synchronization |
| Purpose | Pre-trade check step 3 (I-1): reject orders for halted/closed instruments | Matching logic: governs which order types are accepted into the book |

Both are populated from the same `TradingScheduler` and operator commands via their respective transports, but are independent objects on independent threads.

---

## Change Log

| Date | Issue | Change | Reason |
|------|-------|--------|--------|
| 2026-03-18 | CM-05 | Added `CancelOnDisconnectHandler.java` to §2 package structure and §3 class inventory | Missing from package tree despite being a discrete responsibility; extracted from `MarketAcceptor.onLogout()` for clarity |
| 2026-03-18 | CM-05 | Added `FirmConfigLoader.java` to §2 package structure and §3 class inventory | Missing from package tree; required to populate `FirmRegistry`, `ParticipantRegistry`, and `AccountRegistry` at startup |
| 2026-03-18 | CM-10 | Updated §3 `AccountRegistry` description and §5.17 class detail to specify `Object2IntHashMap<String>` (Agrona) | Original used `HashMap<String, Integer>` which boxes `Integer`; Agrona `Object2IntHashMap` avoids boxing and is consistent with the allocation-free hot-path constraint |
| 2026-03-18 | CM-11 | Added `FirmRegistry.java` to §2 package structure, §3 class inventory, and §5.23 class detail | Firm-level metadata (drop-copy session lists, SMP enabled flag) was undocumented; `ParticipantRegistry` is session-level, `FirmRegistry` is firm-level |
| 2026-03-18 | CM-11 | Added `FirmConfigLoader.java` to §2 package structure, §3 class inventory, §5.24 class detail, and §6.7 configuration | Missing loader class that populates `FirmRegistry`, `ParticipantRegistry`, and `AccountRegistry` from JDBC or YAML at startup |
| 2026-03-18 | AL-09 | Added `DuplicateEventFilter.java` to §2 package structure, §3 class inventory, §5.22 class detail (with algorithm and data structure), §7 metrics, and §9.10 design note | Correctness mechanism for Feature 014 (Session HA) Rule P-17: per-session `eventSeqNo` tracking ensures duplicate events from matching-layer failover replay are discarded before reaching `ExecutionReportBuilder` |
| 2026-03-18 | AL-13 | Added `DropCopySessionState` and `DropCopyConsumerThread` to §2, §3, §5.8, §5.9, updated `DropCopyDispatcher` detail in §5.7, updated drop copy queue type to `MpscArrayQueue`, updated §9.6, and extended §7 metrics | Feature 017 drop copy: `DropCopySessionState` holds per-session DC configuration; `DropCopyConsumerThread` (T-DC) drains MPSC queues and forwards reports to subscribers. MPSC required because multiple session threads may produce to the same DC session queue |
| 2026-03-18 | CF-09 | Added `WeightedTokenBucket`, `FirmTokenBucket`, `FirmTokenBucketRegistry`, `MessageWeightTable`, `OrderToTradeMonitor`, `RateLimitChecker`, `SessionRateLimitContext` to §2, §3, §5.31–§5.37, §6.8 configuration, §7 metrics, and §9.11 design note | Feature 027 rate limiting: weighted token-bucket rate limiting per session and per firm; OTR circular buffer design; all enforcement at `PreTradeValidator` step 11 |
| 2026-03-18 | CM-16 | Renamed `InstrumentStateStore` to `SessionTradingStateCache` throughout; added §5.16 class detail; updated §5.4 `PreTradeValidator` step 3 and constructor; added §9.12 design note comparing `SessionTradingStateCache` vs `InstrumentStateStore` (market-matching) | The market-session module uses `SessionTradingStateCache` (ConcurrentHashMap-based, cross-session-readable) to distinguish it from `InstrumentStateStore` in market-matching (single-threaded, LongHashMap-based). Updated all references |
| 2026-03-18 | AL-17 | Verified `DuplicateEventFilter` present (AL-09 prior change); updated §5.26 class detail with per-shard `long[]` array design, `primeFromCatchUp()` method, and scope note (Topology A pass-through, eventType=0 and =4 always pass) | Feature 014 Session HA: `DuplicateEventFilter` uses per-shard high-water mark array (not a single long) to correctly handle events from multiple matching shards; `EventLogCatchUpReader.primeFromCatchUp()` initializes the filter before acceptor opens |
| 2026-03-18 | AL-13 | Added `KillSwitchRegistry`, `KillSwitchNotifier`, `AdminCommandHandler` to §2, §3, §5.29, §5.30; added kill switch step 0 to `PreTradeValidator` validation table §5.4; extended `SessionDispatcher` to broadcast `KILL_SWITCH_*` commands in §5.11; added §7 kill switch metrics | Feature 020 kill switch: session-layer blocking registry, FIX notification, and admin command handling |
| 2026-03-18 | AL-13 | Updated `PreTradeValidator` validation table from 19 steps to step 0 + 29 steps per Features 004, 020, 027; updated constructor signature to include all Feature 004 dependencies plus `KillSwitchRegistry` and `RateLimitChecker` | Feature 004 expanded the validation pipeline; Feature 020 added step 0; Feature 027 replaced step 11 with `RateLimitChecker` |
| 2026-03-18 | AL-13 | Updated `PendingCancelAllRegistry` §5.23 to use `ConcurrentHashMap<String, AtomicInteger>` with `decrementAndClearIfZero()` and FIX session identity keying | Feature 008 cancel-on-disconnect design: `pendingCount` per session and audit-thread decrement via `CodCompletionNotifier`; keyed on `(senderCompId, targetCompId)` pair per feature design |
| 2026-03-19 | CM-24 | Added `ParticipantSuspensionRegistry.java` and `SessionAdminCommandHandler.java` to §2 package structure, §3 class inventory, and §5.31–§5.32 class details; updated `PreTradeValidator` step 4 to reference `ParticipantSuspensionRegistry`; added `ParticipantSuspensionRegistry` to `PreTradeValidator` constructor; renumbered §5.33–§5.39 (previously §5.31–§5.37) | Feature 021 (operator admin API) adds these two classes to `market-session`: `ParticipantSuspensionRegistry` tracks which participants are currently suspended (checked at step 4 of `PreTradeValidator`); `SessionAdminCommandHandler` implements `AdminCommandHandler` to receive and process admin commands (SUSPEND/UNSUSPEND/QUERY) directed at the session process |
| 2026-03-19 | CM-25 | Removed `FirmRateLimiter firmRateLimiter` from `PreTradeValidator` constructor; added clarifying note that no separate `FirmRateLimiter` class exists in this module | `FirmRateLimiter` is not a class; firm-level rate limiting is encapsulated inside `RateLimitChecker` which holds `FirmTokenBucketRegistry` internally. The constructor was inconsistent with the class inventory (which only contains `FirmTokenBucketRegistry`) and with the Feature 027 design (`RateLimitChecker` is the single injection point for all rate-limit logic in `PreTradeValidator`) |
