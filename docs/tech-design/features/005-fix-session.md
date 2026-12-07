# Feature Implementation Design: 005 — FIX Session

> Source: docs/system-design/features/005-fix-session/
> Status: Design complete (requirements.md + design.md present, no _index.md status field)

---

## Summary

Feature 005 implements the FIX 4.4 session layer: everything from TCP connection acceptance through FIX message parsing, order context management, and outbound execution report delivery. The feature is realized entirely within `market-session` (business logic) and `market-app` (Spring wiring and QFJ configuration). It introduces no new SBE schema changes — the existing `MatchingCommand` (templateId=1) and `MatchingEvent` (templateId=2) schemas are sufficient.

The core design follows the architecture described in the system design: QuickFIX/J owns the FIX protocol mechanics (TCP, sequence numbers, heartbeats, message store, gap-fill), while the session layer builds on QFJ's `Application` callback interface to handle business logic. `MarketAcceptor` is the QFJ `Application` implementation and session factory; `SessionHandler` is the per-session callback handler and event-drain loop; `FIXTranslator` performs FIX-to-domain translation; `ExecutionReportBuilder` performs domain-to-FIX translation on the response path.

---

## Affected Modules

| Module | Change Type | Reason |
|--------|------------|--------|
| `market-session` | New and modified classes | All session-layer business logic lives here |
| `market-app` | New wiring code | QFJ `SessionSettings` construction, `MarketAcceptor` bean creation, port A acceptor startup |
| `market-api` | None | All required interfaces and types (`MatchingCommand`, `MatchingEvent`, `OrderContext`, `Transport<C,E>`, enums) are already defined |
| `market-transport` | None | `InProcessTransport` and `SbeCodec` are already specified; no new transport primitives are required for this feature |

`market-session` depends only on `market-api` at compile time. QuickFIX/J is a runtime dependency of `market-session`. No Spring annotations appear in `market-session`; all wiring is in `market-app`.

---

## SBE Wire Format Changes

None. Feature 005 does not modify the SBE schema. The existing schemas are fully sufficient:

- **MatchingCommand (templateId=1, 72 bytes):** carries all fields needed for `NewOrder`, `Cancel`, `CancelReplace`, and `CancelAll` commands
- **MatchingEvent (templateId=2, 52 bytes):** carries `execType`, fill fields, `leavesQty`, `cumulativeQty`, and `eventSeqNo` for execution report construction
- **PriceReference (templateId=3, 24 bytes):** feeds `BestPriceCache` for pre-trade price-band validation

All SBE field values referenced in this feature use the existing field encodings:
- `commandType`: 1=NewOrder, 2=Cancel, 3=CancelReplace, 4=CancelAll
- `execType`: 0=New, 1=PartialFill, 2=Fill, 3=Cancelled, 4=Rejected, 5=Replace, 6=Expired
- `side`: 0=Buy, 1=Sell
- `orderType`: 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit

---

## New Classes

All new classes reside in `com.soliscode.market.session` unless noted.

### PasswordAuthenticator

Verifies FIX Logon `Password` (tag 554) against bcrypt hashes stored in the `market_sessions` JDBC table (Rule S-07).

```java
public final class PasswordAuthenticator {

    private final Map<SessionIdentity, String> passwordHashes;  // loaded at startup from JDBC

    /**
     * Verifies the plaintext password against the stored bcrypt hash.
     * The plaintext is discarded immediately after comparison (not stored, not logged).
     * @return true if password matches; false otherwise
     */
    public boolean authenticate(SessionIdentity session, String plaintextPassword) {
        String hash = passwordHashes.get(session);
        if (hash == null || plaintextPassword == null) return false;
        return BCrypt.checkpw(plaintextPassword, hash);  // min work factor 10
    }
}
```

Loaded at startup from `market_sessions.password_hash` column by `SessionConfiguration` in `market-app`. Immutable after construction (password rotation takes effect on next Logon via DB update).

### CertificateCompIdValidator

Validates that the client certificate CN matches the FIX `SenderCompID` when mTLS is enabled (Rule S-08).

```java
public final class CertificateCompIdValidator {

    private final boolean mtlsEnabled;  // market.tls.require-client-cert

    /**
     * Extracts CN from the client certificate's Subject DN and compares
     * to the SenderCompID from the FIX Logon message.
     * @return null if valid or mTLS disabled; error message string if mismatch
     */
    public String validate(quickfix.SessionID sessionID, SSLSession sslSession) {
        if (!mtlsEnabled) return null;
        X509Certificate cert = (X509Certificate) sslSession.getPeerCertificates()[0];
        String cn = extractCN(cert.getSubjectX500Principal());
        String senderCompId = sessionID.getTargetCompID();  // client's SenderCompID
        if (!cn.equals(senderCompId)) {
            return "Certificate CN does not match SenderCompID";
        }
        return null;
    }
}
```

### AuthFailureThrottler

Tracks consecutive authentication failures per `SenderCompID` and enforces lockout (Rule S-09).

```java
public final class AuthFailureThrottler {

    private final int maxFailures;           // market.sessions.max-auth-failures (default 5)
    private final int windowSeconds;         // market.sessions.auth-failure-window-seconds (default 60)
    private final int lockoutSeconds;        // market.sessions.auth-lockout-seconds (default 300)
    private final ConcurrentHashMap<String, FailureRecord> failures = new ConcurrentHashMap<>();

    /** Returns true if the CompID is currently locked out. */
    public boolean isLockedOut(String senderCompId) { ... }

    /** Records a failed authentication attempt. */
    public void recordFailure(String senderCompId) { ... }

    /** Resets failure count on successful authentication. */
    public void recordSuccess(String senderCompId) { failures.remove(senderCompId); }

    /** Clears lockout for a CompID (admin API unlock). */
    public void unlock(String senderCompId) { failures.remove(senderCompId); }
}
```

Thread-safe via `ConcurrentHashMap`. The admin API `POST /admin/sessions/{compId}/unlock` calls `unlock()` to clear a lockout early. Locked CompIDs receive `RejectLogon` (Text="Account temporarily locked").

### MarketAcceptor

QuickFIX/J `Application` implementation. Entry point for the entire session layer.

**Key responsibilities:**
- Owns the QFJ `SocketAcceptor` for port A (order entry). A separate `MarketDataAcceptor` handles port B (Feature 006); port C (drop copy) is Feature 017.
- Maintains a `sessionId` allocator: `AtomicInteger` wrapping at 16 bits, skipping 0, active session IDs, and IDs present in `PendingCancelAllRegistry`
- Implements Logon gating in order:
  - Gate 1: `RecoveryHealthIndicator.isUp()` — reject if recovery incomplete
  - Gate 2: `PendingCancelAllRegistry.contains(senderCompId, targetCompId)` — reject if pending cancel-all
  - Gate 3: `AuthFailureThrottler.isLockedOut(senderCompId)` — reject with Text="Account temporarily locked" (Rule S-09)
  - Gate 4: `CertificateCompIdValidator.validate(sessionID, sslSession)` — reject if CN mismatch when mTLS enabled (Rule S-08)
  - Gate 5: `PasswordAuthenticator.authenticate(session, password)` — reject with Text="Authentication failed" if missing/incorrect (Rule S-07). On failure: `AuthFailureThrottler.recordFailure(senderCompId)`. On success: `AuthFailureThrottler.recordSuccess(senderCompId)`
- Applies heartbeat negotiation policy (`SERVER_WINS` or `CLIENT_WINS`) by overriding tag 108 in the outgoing Logon response
- Applies sequence number reset policy (`CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG`) by setting QFJ per-session `ResetOnLogon` and by inspecting tag 141 on incoming Logon
- Applies double-logon policy (`FORCE_LOGOUT_OLD`: force-logout existing session; `REJECT_NEW`: throw `RejectLogon`)
- On `onLogout`: if `cancel-on-disconnect=true` for the session, delegates to `CancelOnDisconnectHandler`; tears down the session's outbound SPSC transport reference
- On `fromApp`: routes to `SessionHandler.onMessage(message, sessionID)`

**Constructor (injected by `market-app`):**
```java
public MarketAcceptor(
    ParticipantRegistry participantRegistry,
    InstrumentRegistry instrumentRegistry,
    OrderContextStore orderContextStore,
    SessionDispatcher sessionDispatcher,
    MarketStateManager marketStateManager,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    GtdExpiryMonitor gtdExpiryMonitor,
    PendingCancelAllRegistry pendingCancelAllRegistry,
    ExecIdGenerator execIdGenerator,
    CancelOnDisconnectHandler cancelOnDisconnectHandler,
    PasswordAuthenticator passwordAuthenticator,         // Rule S-07
    CertificateCompIdValidator certificateCompIdValidator, // Rule S-08
    AuthFailureThrottler authFailureThrottler,           // Rule S-09
    SessionSettings sessionSettings,
    HeartbeatPolicy heartbeatPolicy,
    SeqNumResetPolicy seqNumResetPolicy,
    DoubleLogonPolicy doubleLogonPolicy,
    int minHeartbeatInterval
)
```

**sessionId allocation:**
```java
// Upper 16 bits of orderId = sessionId; value 0 reserved
private final AtomicInteger sessionIdCounter = new AtomicInteger(1);

int allocateSessionId() {
    while (true) {
        int candidate = sessionIdCounter.getAndIncrement() & 0xFFFF;
        if (candidate == 0) continue;
        if (activeSessions.containsKey(candidate)) continue;
        if (pendingCancelAllRegistry.contains(candidate)) continue;
        return candidate;
    }
}
```

---

### SessionHandler

Per-session QFJ callback handler. One instance per active FIX session, created by `MarketAcceptor.onLogon()`.

**Key responsibilities:**
- Maintains per-session `orderId` counter (lower 48 bits): `orderId = (sessionId << 48L) | (counter++ & 0x0000_FFFF_FFFF_FFFFL)`
- Routes inbound FIX messages by `MsgType` to `FIXTranslator`
- Enforces cross-port restrictions: `MarketDataRequest (V)` on an order-entry session → `BusinessMessageReject (j, BusinessRejectReason=3)`; order-entry messages `(D, F, G)` on a market data session → `BusinessMessageReject`
- Drains the per-session outbound SPSC via `transport.drain()` in the session thread event loop, dispatching to `ExecutionReportBuilder` (ExecReport events) or `BestPriceCache` (PriceReference events)
- Handles 48-bit orderId counter exhaustion: logs FATAL and stops accepting new orders for the session when `counter == 0x0000_FFFF_FFFF_FFFFL`

**Event processing loop (called from QFJ session thread):**
```java
void drainEvents(int batchSize) {
    transport.drain(event -> {
        switch (event.eventType()) {
            case EventType.EXEC_REPORT -> processExecReport(event);
            case EventType.PRICE_REFERENCE -> bestPriceCache.update(event);
        }
    }, batchSize);
}

void processExecReport(MatchingEvent event) {
    OrderContext ctx = orderContextStore.get(event.orderId());
    Message execReport = executionReportBuilder.build(event, ctx);
    Session.sendToTarget(execReport, sessionID);
    if (isFillEvent(event) && dropCopyDispatcher != null) {
        dropCopyDispatcher.dispatch(event, ctx);
    }
}
```

---

### FIXTranslator

Translates FIX `Message` objects into `MatchingCommand` domain commands.

**Key responsibilities:**
- Extracts and validates required FIX fields from `NewOrderSingle` (D), `OrderCancelRequest` (F), `OrderCancelReplaceRequest` (G)
- Validates `HandlInst` (tag 21) = 1 on every `NewOrderSingle`; rejects otherwise with `ExecType=Rejected, OrdRejReason=11, Text="Invalid HandlInst"`
- Rejects Stop-IOC and Stop-FOK combinations (Rule F-12) with `ExecType=Rejected, OrdRejReason=11, Text="Stop orders do not support IOC/FOK TimeInForce"`
- Maps FIX enum values to SBE wire values:
  - FIX `Side` 1→`0`(Buy), 2→`1`(Sell)
  - FIX `OrdType` combined with `TimeInForce` → SBE `orderType` (2+IOC→2, 2+FOK→3, etc.)
- Maps `Symbol` (tag 55) → `instrumentId` via `InstrumentRegistry`; rejects unknown symbols with `ExecType=Rejected`
- Maps `Account` (tag 1) → `accountId` via `AccountRegistry`
- Assigns `orderId` via `SessionHandler.nextOrderId()`
- Invokes `PreTradeValidator.validate()` before constructing the command; sends `ExecutionReport(ExecType=Rejected)` on failure
- Applies ClOrdID duplicate detection (Rule D-1): reject with `ExecType=Rejected, OrdRejReason=0, Text="Duplicate ClOrdID"` if the clOrdId already exists in `OrderContextStore`, unless `PossDupFlag=Y` (tag 43) is set
- Constructs `OrderContext` and inserts into `OrderContextStore` on successful validation
- For `OrderCancelRequest` (F) and `OrderCancelReplaceRequest` (G): looks up `orderId` via `OrderContextStore.lookupByClOrdId(origClOrdId)`; sends `OrderCancelReject (35=9)` on lookup failure, terminal-state order, or `pendingReplace=true`
- For `CancelReplaceRequest` (G): sets `OrderContext.pendingReplace=true` before dispatching the command

**FIX `OrdType` + `TimeInForce` → SBE `orderType` mapping:**

| FIX OrdType | FIX TIF | SBE orderType |
|------------|---------|--------------|
| 1 (Market) | any | 1 (Market) |
| 2 (Limit) | 3 (IOC) | 2 (IOC) |
| 2 (Limit) | 4 (FOK) | 3 (FOK) |
| 2 (Limit) | other | 0 (Limit) |
| 3 (Stop) | any | 4 (Stop) |
| 4 (StopLimit) | any | 5 (StopLimit) |

---

### ExecutionReportBuilder

Translates `MatchingEvent` → FIX `ExecutionReport` (MsgType=8).

**Key responsibilities:**
- Maps SBE `execType` to FIX 4.4 `ExecType` field:
  - 0 (New) → FIX `0`
  - 1 (PartialFill) → FIX `F` (Trade)
  - 2 (Fill) → FIX `F` (Trade)
  - 3 (Cancelled) → FIX `4`
  - 4 (Rejected) → FIX `8`
  - 5 (Replace) → FIX `5`
  - 6 (Expired) → FIX `C`
- Derives `OrdStatus` from `leavesQty` and `execType` (not copied directly from event)
- Assigns `OrderID` (tag 37) = `Long.toString(orderId)`
- Assigns `ExecID` (tag 17) from `ExecIdGenerator`
- Populates fill fields (`LastPx`, `LastQty`, `CumQty`, `LeavesQty`, `AvgPx`) per Rule E-02
- Computes `AvgPx` = `cumNotional / cumQty` (accumulated in `OrderContext`)
- Enriches from `OrderContext`: `ClOrdID` (tag 11), `Symbol` (tag 55), `Side` (tag 54), `Account` (tag 1), `OrdType` (tag 40)
- Updates `OrderContext` fill tracking: `cumQty += fillQty`, `cumNotional += fillPrice * fillQty`, `leavesQty = event.leavesQuantity()`
- Feeds `LastTradePriceCache.updateClob(instrumentId, fillPrice)` on fill events
- Clears `OrderContext.pendingReplace` on resolution events: Replace, Fill, Cancelled, Rejected; leaves flag set on PartialFill

Note: `OrdStatus=5 (Replaced)` is not used per the FIX 4.4 deviation documented in the system design. After a cancel/replace, `OrdStatus` transitions to the current working state; only `ExecType=5 (Replace)` signals the replace confirmation.

---

### OrderContextStore

Thread-safe map of `orderId → OrderContext`, with secondary index `clOrdId → orderId`.

**Key responsibilities:**
- `put(orderId, ctx)`: inserts a new `OrderContext`; also indexes `clOrdId → orderId`
- `get(orderId) → OrderContext`: primary lookup; returns null if not found
- `lookupByClOrdId(clOrdId) → Long`: secondary lookup; returns null if not found
- `remove(orderId)`: called on terminal events; removes from both indexes
- `resetClOrdIdIndex(sessionId)`: called on `ResetSeqNumFlag=Y` Logon; clears the `clOrdId → orderId` secondary index for the session without affecting resting orders (Rule S-05)
- In Topology B/C: appends each mutation to a Chronicle Queue log for crash recovery; rebuilt by replaying the log from the beginning on startup (P-08)

**Data structures:**
- Primary index: `LongObjectHashMap<OrderContext>` (Agrona; avoids boxed `Long` keys)
- Secondary index: `HashMap<String, Long>` (ClOrdID → orderId; String keys are never parsed as numbers)

**Single-writer invariant:** accessed exclusively from the single session-thread (`session-oe-{N}`) for that session. No locking required.

**Terminal context aging:** `OrderContext` entries for orders in Filled, Cancelled, Rejected, or Expired state from expired sessions age out within `clordid-dedup-window-hours` (default 24h) during the next `OrderContextStore` compaction cycle.

---

### SessionDispatcher

Routes `MatchingCommand`s to the correct sequencer `Transport` endpoint by `instrumentId`.

**Key responsibilities:**
- Holds one `Transport<MatchingCommand, MatchingEvent>` per sequencer shard (injected by `market-app`)
- `dispatch(command)`: selects the transport for `command.instrumentId()` using the instrument-to-shard mapping from `InstrumentRegistry`, calls `transport.send(command)`
- On `send()` returning `false` (inbound queue full): sends `ExecutionReport(ExecType=Rejected, OrdRejReason=0, Text="Sequencer queue full")` immediately; does not spin-wait or block (QFJ callback thread must never block)

---

### InstrumentRegistry

Maps FIX `Symbol` string (tag 55) to integer `instrumentId`, and carries per-instrument configuration.

**Key responsibilities:**
- `lookup(symbol) → int`: returns `instrumentId` or -1 for unknown symbols
- `lookupById(instrumentId) → InstrumentConfig`: returns per-instrument config
- Holds immutable state after startup: tick size, min/max price, min/max qty, lot size, price band settings, trading mode, session allowlist
- Populated from `MarketProperties.instruments` at startup

---

### PendingCancelAllRegistry

Tracks sessions with in-flight `CancelAll` commands.

**Key responsibilities:**
- `register(sessionId, senderCompId, targetCompId)`: called by `CancelOnDisconnectHandler` when a `CancelAll` is dispatched
- `clearForSession(sessionId)`: called when the matching layer's `CancelAll` response confirms all orders are cancelled
- `contains(sessionId)`: checked by `MarketAcceptor.allocateSessionId()` to skip IDs still draining
- `contains(senderCompId, targetCompId)`: checked by Logon gating (Gate 2); prevents the same participant reconnecting before their prior cancellation is complete

**Thread safety:** `ConcurrentHashMap`-backed; `MarketAcceptor` (QFJ acceptor thread) reads; `session-oe-{N}` writes on disconnect.

---

### ExecIdGenerator

Monotonically increasing `ExecID` (tag 17) string generator.

- `next() → String`: returns the next `ExecID` as a decimal string
- Counter is persisted across restarts (written to a small file alongside the QFJ FileStore) to prevent `ExecID` reuse

---

### AccountRegistry

Maps FIX `Account` string (tag 1) to a compact `int32` account ID for `MatchingCommand.accountId`.

- Backed by `Object2IntHashMap<String>` (Agrona)
- Populated on first use (lazy); immutable from the matching layer's perspective
- 0 is reserved to mean "no account"

---

### ParticipantRegistry

Maps `SenderCompID/TargetCompID` pair to session metadata: `firmId`, session type (order-entry/market-data/drop-copy), `cancel-on-disconnect` flag, and instrument allowlist.

- Populated by `FirmConfigLoader` at startup from YAML or JDBC source
- Immutable after initialization; read from multiple session threads without locking

---

## Modified Classes

### MarketProperties (in `market-app`)

Adds new nested records for session configuration:

```java
record Sessions(
    HeartbeatPolicy heartbeatPolicy,    // SERVER_WINS | CLIENT_WINS
    SeqNumResetPolicy seqNumResetPolicy, // CONTINUE | RESET_ON_LOGON | HONOR_RESET_FLAG
    DoubleLogonPolicy doubleLogonPolicy, // FORCE_LOGOUT_OLD | REJECT_NEW
    int minHeartbeatInterval,           // default 5
    String storeType,                   // FILE | MEMORY
    String storePath,                   // default ./data/sessions
    String logPath                      // default ./logs/sessions
)

record SessionConfig(
    String serverCompId,
    String clientCompId,
    int heartbeatInterval,              // default 30
    boolean cancelOnDisconnect,         // default true
    List<String> allowedInstruments     // empty list = all; "*" = all
)
```

### TopologyAConfiguration (in `market-app`)

Adds `MarketAcceptor` bean creation and QFJ `SessionSettings` construction from `MarketProperties`. The acceptor is started via `@PostConstruct` after all dependencies are initialized.

The `SocketAcceptor` is started last (Phase 4, step 22 in the startup sequence) to guarantee that the matching layer and recovery are complete before any client can log on.

### RecoveryHealthIndicator (in `market-app`)

Already defined; `MarketAcceptor.onLogon()` checks `recoveryComplete` gate. No modification needed — the existing `HealthIndicator` pattern gates Logon until `UP`.

---

## Data Flow

### New Order (happy path)

```
FIX Client
  --(NewOrderSingle D)-->
QFJ (MarketAcceptor.fromApp)
  --> SessionHandler.onMessage
  --> FIXTranslator.translateNewOrder
        extract fields, validate HandlInst, ClOrdID dedup
        map Symbol → instrumentId (InstrumentRegistry)
        map Account → accountId (AccountRegistry)
        assign orderId = (sessionId << 48) | counter++
        invoke PreTradeValidator.validate
        build OrderContext, insert into OrderContextStore
        build MatchingCommand (commandType=1)
  --> SessionDispatcher.dispatch(command)
        select Transport shard by instrumentId
        transport.send(command)  -- MPSC offer to sequencer/matching
  [later: matching thread produces MatchingEvent on SPSC]
  <-- SessionHandler.drainEvents
        transport.drain(event -> processExecReport)
        ExecutionReportBuilder.build(event, ctx)
              update OrderContext fill tracking
              feed LastTradePriceCache on fill
  --> Session.sendToTarget(ExecutionReport)
  --(ExecutionReport 8)-->
FIX Client
```

### Cancel Request

```
FIX Client
  --(OrderCancelRequest F)-->
FIXTranslator.translateCancel
  lookupByClOrdId(origClOrdId) → orderId
  if not found or terminal → OrderCancelReject (35=9)
  if pendingReplace=true → OrderCancelReject (CxlRejReason=3)
  build MatchingCommand (commandType=2, instrumentId, orderId)
SessionDispatcher.dispatch(command)
  [matching produces ExecType=Cancelled]
ExecutionReportBuilder.build → ExecutionReport ExecType=4
Session.sendToTarget
  --(ExecutionReport 8 ExecType=Cancelled)-->
FIX Client
```

### Cancel/Replace Request

```
FIX Client
  --(OrderCancelReplaceRequest G)-->
FIXTranslator.translateCancelReplace
  lookup orderId, validate not terminal, not pendingReplace
  set OrderContext.pendingReplace = true
  build MatchingCommand (commandType=3, new price, qty)
SessionDispatcher.dispatch
  [matching produces ExecType=Replace or ExecType=Fill or ExecType=Cancelled]
ExecutionReportBuilder.build
  clears pendingReplace on resolution event
```

### Logon — HeartBtInt Negotiation (SERVER_WINS)

```
FIX Client
  --(Logon A, tag 108=clientValue)-->
MarketAcceptor.onLogon
  Gate 1: recoveryComplete? else RejectLogon
  Gate 2: pendingCancelAll? else RejectLogon
  SERVER_WINS: if clientValue < minHeartbeatInterval → RejectLogon
               else ignore clientValue, respond with serverConfig.heartbeatInterval
  assign sessionId, create SessionHandler
  --(Logon A, tag 108=serverValue)-->
FIX Client
```

### Logon — Sequence Number Reset (HONOR_RESET_FLAG)

```
FIX Client
  --(Logon A, tag 141=Y)-->
MarketAcceptor.onLogon
  detect ResetSeqNumFlag=Y on message
  call OrderContextStore.resetClOrdIdIndex(sessionId)
  QFJ ResetOnLogon=Y applied for this session (both sides reset to seq 1)
```

### Cross-Port Rejection

```
FIX Client (connected to port A)
  --(MarketDataRequest V)-->
SessionHandler.onMessage
  MsgType == V on an order-entry session
  send BusinessMessageReject (j)
    RefMsgType=V, BusinessRejectReason=3
    Text="Message type not supported on this session"
```

---

## Configuration

All configuration lives in `MarketProperties` (YAML or JDBC source).

| Parameter | Type | Default | Enum Values | Description |
|-----------|------|---------|-------------|-------------|
| `market.order-entry.port` | int | required | — | FIX order-entry acceptor port (port A) |
| `market.sessions.heartbeat-policy` | enum | `SERVER_WINS` | `SERVER_WINS`, `CLIENT_WINS` | HeartBtInt negotiation policy |
| `market.sessions.seq-num-reset-policy` | enum | `CONTINUE` | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` | Sequence number reset policy |
| `market.sessions.double-logon-policy` | enum | `FORCE_LOGOUT_OLD` | `FORCE_LOGOUT_OLD`, `REJECT_NEW` | Double-logon collision handling |
| `market.sessions.min-heartbeat-interval` | int (seconds) | 5 | — | Minimum acceptable `HeartBtInt` from clients |
| `market.session.store-type` | enum | `FILE` | `FILE`, `MEMORY` | QFJ message store type |
| `market.session.store-path` | string | `./data/sessions` | — | QFJ FileStore directory path |
| `market.session.log-path` | string | `./logs/sessions` | — | QFJ session log directory path |
| `market.sessions[].server-comp-id` | string | required | — | Server-side `SenderCompID` |
| `market.sessions[].client-comp-id` | string | required | — | Client-side `TargetCompID` |
| `market.sessions[].heartbeat-interval` | int (seconds) | 30 | — | Server's expected `HeartBtInt` |
| `market.sessions[].cancel-on-disconnect` | boolean | `true` | — | Whether cancel-on-disconnect is enabled for this session |
| `market.sessions[].allowed-instruments` | string list | `["*"]` | — | Instrument allowlist; `["*"]` or empty = all instruments |
| `market.tls.keystore-path` | string | required | — | PKCS12 keystore containing server TLS certificate and private key |
| `market.tls.keystore-password` | string (env var) | required | — | Keystore password; must be set via `MARKET_TLS_KEYSTORE_PASSWORD` |
| `market.tls.truststore-path` | string | — | — | PKCS12 truststore for mTLS; required when `require-client-cert=true` |
| `market.tls.truststore-password` | string (env var) | — | — | Truststore password; set via `MARKET_TLS_TRUSTSTORE_PASSWORD` |
| `market.tls.require-client-cert` | boolean | `true` | — | Require client certificate (mTLS) on order-entry (A) and drop-copy (C). Market data (B) is optional |
| `market.tls.min-protocol` | enum | `TLSv1.2` | `TLSv1.2`, `TLSv1.3` | Minimum TLS protocol version |
| `market.sessions.max-auth-failures` | int | 5 | — | Consecutive failed Logon attempts before CompID lockout (Rule S-09) |
| `market.sessions.auth-failure-window-seconds` | int (seconds) | 60 | — | Sliding window for counting authentication failures (Rule S-09) |
| `market.sessions.auth-lockout-seconds` | int (seconds) | 300 | — | Duration of CompID lockout after exceeding max-auth-failures (Rule S-09) |

**QFJ global settings constructed programmatically from config:**

| QFJ Setting | Value | Source |
|-------------|-------|--------|
| `ConnectionType` | `acceptor` | hardcoded |
| `SocketAcceptPort` | port A value | `market.order-entry.port` |
| `UseDataDictionary` | `Y` | hardcoded |
| `DataDictionary` | `FIX44.xml` | hardcoded |
| `FileStorePath` | path | `market.session.store-path` |
| `FileLogPath` | path | `market.session.log-path` |
| `LogHeartBeats` | `N` | hardcoded |
| `ValidateUserDefinedFields` | `N` | hardcoded |
| `AllowUnknownMsgFields` | `Y` | hardcoded |
| `RejectInvalidMessage` | `Y` | hardcoded |
| `SocketUseSSL` | `Y` | hardcoded (TLS required on all FIX ports) |
| `SocketKeyStore` | path | `market.tls.keystore-path` |
| `SocketKeyStorePassword` | password | `market.tls.keystore-password` (env var) |
| `SocketTrustStore` | path | `market.tls.truststore-path` (when mTLS enabled) |
| `SocketTrustStorePassword` | password | `market.tls.truststore-password` (env var) |
| `NeedClientAuth` | `Y` or `N` | `market.tls.require-client-cert` (default `Y` for ports A/C; `N` for port B) |

**Per-session QFJ settings:**

| QFJ Setting | Value | Source |
|-------------|-------|--------|
| `BeginString` | `FIX.4.4` | hardcoded |
| `SenderCompID` | server-comp-id | `market.sessions[].server-comp-id` |
| `TargetCompID` | client-comp-id | `market.sessions[].client-comp-id` |
| `HeartBtInt` | heartbeat-interval | `market.sessions[].heartbeat-interval` |
| `ResetOnLogon` | `Y` if `RESET_ON_LOGON`, else `N` | derived from `seq-num-reset-policy` |
| `ResetOnLogout` | `N` | hardcoded |
| `ResetOnDisconnect` | `N` | hardcoded |
| `RefreshOnLogon` | `Y` | hardcoded |

---

## Error Handling

| Condition | Class | Behavior |
|-----------|-------|---------|
| Logon during recovery | `MarketAcceptor.onLogon` | Throw `RejectLogon`; QFJ sends `Logout` to client |
| Logon with pending CancelAll | `MarketAcceptor.onLogon` | Throw `RejectLogon`; client must retry |
| Client `HeartBtInt` below minimum (SERVER_WINS) | `MarketAcceptor.onLogon` | Throw `RejectLogon` |
| Double-logon, FORCE_LOGOUT_OLD | `MarketAcceptor.onLogon` | Force-logout existing session via `Session.logout()`; proceed with new |
| Double-logon, REJECT_NEW | `MarketAcceptor.onLogon` | Throw `RejectLogon` for new connection |
| Logon without Password (tag 554) | `PasswordAuthenticator` | Throw `RejectLogon` (Text="Authentication failed"); `AuthFailureThrottler.recordFailure()` |
| Logon with incorrect Password | `PasswordAuthenticator` | Throw `RejectLogon` (Text="Authentication failed"); `AuthFailureThrottler.recordFailure()` |
| CompID locked out (Rule S-09) | `AuthFailureThrottler` | Throw `RejectLogon` (Text="Account temporarily locked") without attempting auth |
| mTLS certificate CN mismatch (Rule S-08) | `CertificateCompIdValidator` | Throw `RejectLogon` (Text="Certificate CN does not match SenderCompID") |
| Plain TCP connection (no TLS) | QFJ `SocketUseSSL=Y` | Connection rejected at transport layer; no FIX-level response delivered |
| TLS 1.1 or earlier | QFJ TLS settings | TLS handshake rejected by JVM SSLContext (min protocol enforced) |
| Malformed required FIX tag | QFJ (before `fromApp`) | QFJ sends `Reject (MsgType=3)` automatically |
| Unknown symbol | `FIXTranslator` | `ExecutionReport` ExecType=Rejected, `Text="Unknown symbol"` |
| Invalid `HandlInst` | `FIXTranslator` | `ExecutionReport` ExecType=Rejected, `OrdRejReason=11`, `Text="Invalid HandlInst"` |
| Stop-IOC/FOK combination | `FIXTranslator` | `ExecutionReport` ExecType=Rejected, `OrdRejReason=11` |
| Duplicate ClOrdID (without PossDupFlag) | `FIXTranslator` | `ExecutionReport` ExecType=Rejected, `OrdRejReason=0`, `Text="Duplicate ClOrdID"` |
| `OrderCancelRequest` for unknown orderId | `FIXTranslator` | `OrderCancelReject (35=9)`, `CxlRejReason=1 (UnknownOrder)` |
| `OrderCancelRequest` for terminal order | `FIXTranslator` | `OrderCancelReject (35=9)`, `CxlRejReason=1` |
| `OrderCancelReplaceRequest` while `pendingReplace=true` | `FIXTranslator` | `OrderCancelReject (35=9)`, `CxlRejReason=3 (OrderAlreadyInPendingStatus)` |
| Cross-port message (e.g., V on port A) | `SessionHandler` | `BusinessMessageReject (35=j)`, `BusinessRejectReason=3`, `Text="Message type not supported on this session"` |
| Inbound MPSC queue full | `SessionDispatcher` | `ExecutionReport` ExecType=Rejected, `OrdRejReason=0`, `Text="Sequencer queue full"`; never blocks |
| 48-bit orderId counter exhaustion | `SessionHandler` | Log FATAL; stop accepting new orders for session; operator must restart and recycle |

**FIX 4.4 deviations (documented, must be disclosed in client certification):**
- `OrdStatus=5 (Replaced)` is not used; `ExecType=5 (Replace)` is the sole replace confirmation signal
- `ExecType=E (PendingReplace)` is not emitted; replace-in-flight state tracked internally via `pendingReplace` flag
- For IOC/FOK market orders rejected on empty book: `ExecType=Rejected` emitted without a preceding `ExecType=New`

---

## Acceptance Criteria Mapping

| AC ID | Implementation Path |
|-------|-------------------|
| AC-FS-01 | `MarketAcceptor.onLogon` Gate 1: checks `recoveryComplete`; throws `RejectLogon` if false |
| AC-FS-02 | `MarketAcceptor.onLogon` Gate 2: checks `PendingCancelAllRegistry.contains(senderCompId, targetCompId)`; throws `RejectLogon` if present |
| AC-FS-03 | `MarketAcceptor.onLogon` SERVER_WINS: set tag 108 in outgoing Logon response to server's `heartbeat-interval`; ignore client's value |
| AC-FS-04 | `MarketAcceptor.onLogon` CLIENT_WINS: echo client's tag 108 in outgoing Logon response; use client's value for session timing |
| AC-FS-05 | `MarketAcceptor.onLogon` SERVER_WINS + min check: if client's tag 108 < `min-heartbeat-interval`, throw `RejectLogon` |
| AC-FS-06 | QFJ `RefreshOnLogon=Y` + `ResetOnLogon=N`: FileStore provides persisted sequence numbers; reconnect with correct next seq proceeds without gap-fill |
| AC-FS-07 | QFJ `RefreshOnLogon=Y` handles gap detection and `ResendRequest` automatically when client reconnects with sequence gap |
| AC-FS-08 | QFJ per-session `ResetOnLogon=Y` when `seq-num-reset-policy=RESET_ON_LOGON`; both sides reset to seq 1 |
| AC-FS-09 | `MarketAcceptor.onLogon` detects tag 141=Y on HONOR_RESET_FLAG policy; calls `OrderContextStore.resetClOrdIdIndex(sessionId)`; QFJ resets sequences |
| AC-FS-10 | `MarketAcceptor.onLogon` FORCE_LOGOUT_OLD: calls `Session.logout(existingSessionId)` before proceeding |
| AC-FS-11 | `MarketAcceptor.onLogon` REJECT_NEW: throws `RejectLogon` for the new connection |
| AC-FS-12 | `FIXTranslator.translateNewOrder`: unknown symbol → `ExecutionReport ExecType=Rejected` |
| AC-FS-13 | QFJ `RejectInvalidMessage=Y`: QFJ itself rejects malformed messages with `Reject (35=3)` before `fromApp` is called |
| AC-FS-14 | `SessionHandler.onMessage`: MarketDataRequest (V) on port A session → `BusinessMessageReject (j)`, `BusinessRejectReason=3` |
| AC-FS-15 | `MarketDataAcceptor.onMessage` (Feature 006): NewOrderSingle (D) on port B → `BusinessMessageReject (j)`, `BusinessRejectReason=3` |
| AC-FS-16 | `SessionHandler.nextOrderId()`: `orderId = (sessionId << 48L) \| counter++`; negative orderId when `sessionId >= 32768` is by design; `LongObjectHashMap` in `OrderContextStore` handles all `long` key values correctly |
| AC-FS-17 | `PreTradeValidator` step 5: checks `ParticipantRegistry.allowedInstruments(sessionId)` against `instrumentId`; rejects if not in list |
| AC-FS-18 | `ParticipantRegistry`: session with empty allowlist treated as "all instruments permitted" (null allowlist = no restriction) |
| AC-FS-19 | QFJ FileStore retains CoD Cancelled execution reports; `ResendRequest` causes QFJ to replay them from the FileStore on reconnect |
| AC-FS-20 | QFJ `FileStoreFactory` vs `MemoryStoreFactory` selected based on `market.session.store-type`; `market-app` wiring constructs the appropriate factory |
| AC-FS-21 | QFJ `SocketUseSSL=Y`: plain TCP connections rejected at transport layer; no FIX-level response |
| AC-FS-22 | QFJ TLS settings enforce `market.tls.min-protocol`; TLS 1.1 or earlier rejected by SSLContext |
| AC-FS-23 | `MarketAcceptor.onLogon` Gate 5: `PasswordAuthenticator.authenticate()` returns false when tag 554 absent → `RejectLogon` |
| AC-FS-24 | `MarketAcceptor.onLogon` Gate 5: `PasswordAuthenticator.authenticate()` returns false when password incorrect → `RejectLogon` |
| AC-FS-25 | `MarketAcceptor.onLogon` Gate 5: correct CompID + correct password → proceeds past auth gates to session establishment |
| AC-FS-26 | `PasswordAuthenticator`: uses `BCrypt.checkpw()`; plaintext discarded after comparison; never appears in any log appender output |
| AC-FS-27 | `SessionHandler.onMessage` switch default branch throws `quickfix.UnsupportedMessageType`; `MarketAcceptor.fromApp` re-throws so QFJ generates the FIX 4.4 `BusinessMessageReject (35=j)` for the sending session |
| AC-FS-28 | `SessionHandler.onMessage` catches `FieldNotFound` reading the `MsgType` header and returns silently after logging at WARN; QFJ would already have rejected truly malformed messages before they reach `fromApp`, so this branch only fires on engineered/test messages |

---

## Concurrency Notes

Feature 005 is entirely session-layer logic. The threading model is:

**QFJ acceptor thread:** `MarketAcceptor.onCreate`, `onLogon`, `onLogout` callbacks. Uses `AtomicInteger` for `sessionId` allocation; uses `ConcurrentHashMap`-backed `PendingCancelAllRegistry`. No hot-path allocation concerns — Logon/logout are rare events.

**Session thread (`session-oe-{N}`, one per FIX session, T1):** `SessionHandler.onMessage`, `FIXTranslator`, `PreTradeValidator`, `OrderContextStore`, `ExecutionReportBuilder`. All state owned by this single thread — `OrderContextStore`, `LastTradePriceCache`, `BestPriceCache`, per-session orderId counter. No locking on the hot path. QFJ allocates `Message` objects per inbound message (acceptable on the session thread per the allocation contract; the allocation-free constraint applies only to the matching thread).

**Inbound queue full:** `SessionDispatcher.dispatch()` calls `transport.send()`; if it returns `false`, the session thread sends a rejection `ExecutionReport` immediately and returns. It never spins, yields, or blocks — blocking the QFJ callback thread would stall all sessions sharing the acceptor thread pool.

**Outbound queue drain:** `SessionHandler.drainEvents()` is called from the session thread's QFJ poll loop. Each event is dispatched to `ExecutionReportBuilder` and sent via `Session.sendToTarget()`. The SPSC `SpscArrayQueue` between the matching thread (single writer) and session thread (single reader) requires no synchronization.

**Single-writer invariant on `OrderContextStore`:** the per-session `OrderContextStore` is always accessed from the one session thread for that session. `GtdExpiryMonitor` (T11) does not access `OrderContextStore` directly — it synthesizes `Cancel` commands via the MPSC transport and the session thread processes the resulting `ExecType=Cancelled` event to clean up context. Cross-session access never occurs.

**`MarketStateManager`:** `AtomicBoolean`; written by `TradingScheduler` (background thread, T from `market-app`); read by `PreTradeValidator` in each session thread. Volatile read on the pre-trade check path — acceptable, not on the matching hot path.

**Sequence number reset (`HONOR_RESET_FLAG`):** `OrderContextStore.resetClOrdIdIndex(sessionId)` is called only from `onLogon` on the QFJ acceptor thread. Since the prior session is fully torn down before `onLogon` fires for the reconnect (QFJ sequences Logon callbacks serially), there is no race with a concurrent session thread for the same `sessionId`.

---

## Dependencies on Other Features

| Feature | Relationship |
|---------|-------------|
| Feature 004 — Pre-Trade Checks | `PreTradeValidator` runs within `FIXTranslator` on each `NewOrderSingle`. Feature 005 provides the call site and the supporting caches (`LastTradePriceCache`, `BestPriceCache`); Feature 004 specifies the validation rules. The 19-step validation chain in `PreTradeValidator` is the concrete realization of Feature 004's rules. |
| Feature 006 — Market Data | Port B acceptor (`MarketDataAcceptor`) is a sibling to `MarketAcceptor`. Feature 005 handles cross-port rejection for V messages on port A; Feature 006 handles cross-port rejection for D/F/G messages on port B. |
| Feature 008 — Cancel-on-Disconnect | `MarketAcceptor.onLogout` delegates CoD dispatch to `CancelOnDisconnectHandler` (Feature 008). Feature 005 provides the Logon/logout lifecycle callbacks and `PendingCancelAllRegistry` gating. |
| Feature 009 — Persistence | In Topology B/C, `OrderContextStore` appends mutations to Chronicle Queue for crash recovery. Feature 005 defines the store contract and mutation interface; Feature 009 specifies the durable log and recovery replay protocol. `EventLogCatchUpReader` and `SessionEventLogWatermark` (also in `market-session`) are part of the session-layer recovery path defined in Feature 009. |
| Feature 014 — Session HA | `DuplicateEventFilter` (dedup by `eventSeqNo`) and `SessionEventLogWatermark`/`EventLogCatchUpReader` are defined in `market-session` to support session-HA recovery; their existence is noted here because they interact with the same SPSC drain loop as Feature 005's event processing. |
| Feature 017 — Drop Copy | `DropCopyDispatcher` is triggered from `SessionHandler.processExecReport` on fill events (*T-0606:* replaced by `DropCopyPairer` and `DropCopyService`, fed with the fill records by the outbound poller off a cluster, or by the `drop-copy` role's reader on one; ADR 064). Feature 005 provides the fill routing call site; Feature 017 specifies the drop copy session management and `TradeCaptureReport` construction. |
