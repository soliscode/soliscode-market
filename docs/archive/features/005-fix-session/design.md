# Feature 005 — FIX Session: Design

## Summary

The FIX session layer accepts FIX 4.4 connections from order-entry participants on a dedicated port (port A) and from market data subscribers on a separate port (port B). QuickFIX/J (QFJ) owns the FIX protocol mechanics — sequence numbers, heartbeats, message store, gap-fill, and transport. The session layer builds on top of QFJ's `Application` callback interface to handle business logic: message translation, pre-trade validation, order context management, and command dispatch to the matching layer.

## Scope

**In scope:**
- QuickFIX/J configuration (acceptor setup, session settings, data dictionary, message store)
- Logon gating (recovery completion, PendingCancelAll)
- HeartBtInt policy (configurable: server-wins or client-wins)
- Sequence number reset policy (configurable: continue, reset-on-logon, honor-reset-flag)
- Double-logon collision handling (configurable)
- Inbound message routing: NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, Reject
- Cross-port message handling (BusinessMessageReject)
- orderId assignment and sign-bit behaviour
- Symbol allowlist enforcement
- Outbound ExecutionReport construction from MatchingEvent
- FIX message store for gap-fill (ResendRequest)

**Out of scope:**
- Pre-trade validation rules (see [../004-pre-trade-checks/](../004-pre-trade-checks/))
- Cancel-on-disconnect dispatch protocol (see [../008-cancel-on-disconnect/](../008-cancel-on-disconnect/))
- OrderContextStore recovery on restart (see [../../system/decisions/005-persistence-recovery.md](../../system/decisions/005-persistence-recovery.md))
- Market data session FIX message handling (see [../006-market-data/](../006-market-data/))
- Session HA and planned updates (see [../014-session-ha/](../014-session-ha/))

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| HeartBtInt policy | Configurable: `SERVER_WINS` (default) or `CLIENT_WINS` | An exchange typically controls heartbeat timing; `SERVER_WINS` prevents denial-of-service via very low HeartBtInt values |
| Sequence number reset policy | Configurable: `CONTINUE` (default), `RESET_ON_LOGON`, or `HONOR_RESET_FLAG` | `CONTINUE` is the standard exchange behaviour and is required for the CoD gap-fill path (feature 008); `RESET_ON_LOGON` may be appropriate for simple test clients |
| Double-logon (same SenderCompID/TargetCompID reconnects while session active) | Configurable: `FORCE_LOGOUT_OLD` (default) or `REJECT_NEW` | `FORCE_LOGOUT_OLD` avoids indefinite lockout when old TCP connection is stale |
| Cross-port messages | BusinessMessageReject (MsgType=j), BusinessRejectReason=3 | Standard FIX application-level rejection for valid messages not supported on this session type |
| FIX version | FIX 4.4 | See [../../system/decisions/_index.md](../../system/decisions/_index.md) |
| Message store | QFJ FileStore | Required for ResendRequest replay of CoD Cancelled reports and any other gap-fill; Chronicle Queue is used for `OrderContextStore` persistence separately |
| useDataDictionary | Y (FIX44.xml) | Enables QFJ to validate tag presence and type before invoking application callbacks; malformed messages are rejected by QFJ before reaching business logic |

---

## QuickFIX/J Configuration

QFJ is configured programmatically via `SessionSettings` built from Spring config — no static `.cfg` file. The `MarketAcceptor` bean constructs the `SessionSettings` at startup from `MarketProperties`.

### Global (non-session) settings

| QFJ Setting | Value | Notes |
|-------------|-------|-------|
| `ConnectionType` | `acceptor` | |
| `SocketAcceptPort` | `market.order-entry.port` | Port A; separate acceptor for market data on port B |
| `UseDataDictionary` | `Y` | Validates tag presence and type |
| `DataDictionary` | `FIX44.xml` | Bundled with QFJ; on classpath |
| `FileStorePath` | `market.session.store-path` | For message store (gap-fill); required |
| `FileLogPath` | `market.session.log-path` | For QFJ's own session log |
| `LogHeartBeats` | `N` | Suppresses heartbeat spam from QFJ logs; application-level heartbeating is tracked separately |
| `ValidateUserDefinedFields` | `N` | Avoids rejection of any non-standard tags clients may send |
| `AllowUnknownMsgFields` | `Y` | Same — tolerant of extra tags |
| `RejectInvalidMessage` | `Y` | QFJ rejects structurally invalid messages before reaching the `Application` |

### Per-session settings

Each `[SESSION]` block is derived from a `SessionConfig` (from YAML or JDBC `market_sessions` table):

| QFJ Setting | Source | Notes |
|-------------|--------|-------|
| `BeginString` | hardcoded `FIX.4.4` | |
| `SenderCompID` | `market.sessions[].server-comp-id` | The exchange/server side |
| `TargetCompID` | `market.sessions[].client-comp-id` | The participant |
| `HeartBtInt` | `market.sessions[].heartbeat-interval` (default: 30) | Server's expected value; behaviour on mismatch governed by heartbeat policy |
| `ResetOnLogon` | `Y` if `seq-num-reset-policy=RESET_ON_LOGON`, else `N` | |
| `ResetOnLogout` | `N` | Always; preserve sequences for gap-fill |
| `ResetOnDisconnect` | `N` | Always; preserve sequences for gap-fill |
| `RefreshOnLogon` | `Y` | Reloads persisted sequence numbers from FileStore on each Logon |

### Configurable policies

These are global settings (apply to all sessions) declared in `MarketProperties`:

| Config key | Values | Default |
|------------|--------|---------|
| `market.sessions.heartbeat-policy` | `SERVER_WINS`, `CLIENT_WINS` | `SERVER_WINS` |
| `market.sessions.seq-num-reset-policy` | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` | `CONTINUE` |
| `market.sessions.double-logon-policy` | `FORCE_LOGOUT_OLD`, `REJECT_NEW` | `FORCE_LOGOUT_OLD` |

---

## Session Acceptor Setup — MarketAcceptor

`MarketAcceptor` implements QFJ's `Application` interface and owns the `SocketAcceptor`. The acceptor is started by the `market-app` Spring context after all other components are initialised.

```mermaid
graph TD
    Bean["@Bean (market-app)"]
    Bean --> MA["MarketAcceptor"]
    MA --> SA["SocketAcceptor"]
    SA --> SS["SessionSettings (built from MarketProperties)"]
    SA --> FSF["FileStoreFactory"]
    SA --> FLF["FileLogFactory"]
    SA --> DMF["DefaultMessageFactory"]
    SA --> DD["DataDictionary (FIX44.xml)"]
```

One `SessionHandler` instance is created per configured `[SESSION]` and registered in `MarketAcceptor`'s session map, keyed on `SessionID (SenderCompID/TargetCompID)`.

---

## Logon Gating

`MarketAcceptor.onLogon()` (called by QFJ after a successful Logon exchange) applies two gates in order before admitting the session:

**Gate 1 — Recovery complete.** If the system is still replaying `OrderContextStore` or the event log catch-up (feature 005 startup path), `onLogon()` throws `RejectLogon`. The client receives a Logout and must retry. `RecoveryHealthIndicator` surfaces the state on `/actuator/health`; the Logon gate checks the same flag.

**Gate 2 — PendingCancelAll.** If the `PendingCancelAll` registry contains an entry for this `(SenderCompID, TargetCompID)` pair (a previous session's CancelAll is still being processed), `onLogon()` throws `RejectLogon`. The client retries until the registry entry is cleared (feature 008).

If both gates pass, a fresh 16-bit `sessionId` is assigned (monotonically incrementing, wraps at 65535 and skips 0 to avoid `orderId = 0`).

---

## HeartBtInt Policy

QFJ delivers the client's Logon message via `fromAdmin(Message, SessionID)`. The `HeartBtInt` field (tag 108) in the client's Logon is read and compared to the server's configured value.

**SERVER_WINS (default):**
`MarketAcceptor.toAdmin()` is called by QFJ before the server sends its Logon response. The implementation overwrites tag 108 in the outgoing Logon with the session's configured `heartbeat-interval`. QFJ then uses this value for its heartbeat timer. If the client's `HeartBtInt` in its own Logon is less than `market.sessions.min-heartbeat-interval` (default: 5), `fromAdmin()` throws `RejectLogon` (prevents denial-of-service via 1-second heartbeat).

**CLIENT_WINS:**
`toAdmin()` does not override tag 108. QFJ accepts the client's proposed value and uses it for the heartbeat timer. The session's configured value is used only as the initial default before the client's Logon is received.

---

## Sequence Number Reset Policy

**CONTINUE (default):**
`ResetOnLogon=N`, `ResetOnLogout=N`, `ResetOnDisconnect=N`. The client must present the next expected inbound sequence number on reconnect. QFJ's gap-detection handles any mismatch with a `ResendRequest`. This is required for the CoD gap-fill path: Cancelled ExecutionReports generated while the session was down are stored in the FileStore and delivered on the client's `ResendRequest`.

**RESET_ON_LOGON:**
`ResetOnLogon=Y`. Both sides reset to sequence number 1 on every Logon. Simpler for clients, but `ResendRequest` gap-fill for CoD-cancelled orders is not available (sequence history is discarded). Only appropriate for test/development environments.

**HONOR_RESET_FLAG:**
`ResetOnLogon=N` globally, but `fromAdmin()` checks tag 141 (`ResetSeqNumFlag`) in the client's Logon. If `ResetSeqNumFlag=Y`, `MarketAcceptor` calls `Session.resetState()` for this session before QFJ processes the Logon, then continues normally. If the flag is absent or `N`, sequences continue. Note: when the client resets sequences, any CoD reports stored in the FileStore for previous sequences are no longer retrievable via ResendRequest — the client accepts this by setting the flag.

---

## Double-Logon Policy

A double-logon occurs when QFJ receives a Logon for a `SessionID` that already has an active TCP connection. `fromAdmin()` detects this by checking `Session.lookupSession(sessionID).isLoggedOn()` before the new Logon is processed.

**FORCE_LOGOUT_OLD (default):**
`MarketAcceptor` calls `Session.lookupSession(sessionID).logout("Session replaced by new connection")` on the existing session. QFJ sends a Logout to the old connection and closes it. The new Logon proceeds through normal gating. This prevents indefinite lock-out caused by stale TCP connections that have not yet been detected as dead.

**REJECT_NEW:**
`fromAdmin()` throws `RejectLogon` for the new connection. The old session remains active. The client must wait for the old TCP connection to be detected as dead (via heartbeat timeout) before the new Logon will succeed.

---

## Inbound Message Routing

QFJ calls `MarketAcceptor.fromApp(Message, SessionID)` for each inbound application-level message. `MarketAcceptor` delegates to the `SessionHandler` for that `SessionID`.

### NewOrderSingle (D)

1. `SessionHandler` calls `FIXTranslator.translate(message)`.
2. `FIXTranslator` extracts and validates required FIX fields (tag presence, type, enum values). Missing or malformed required tags → QFJ's `Reject` (MsgType=3) via `throw new FieldNotFound` / `InvalidMessage`.
3. `FIXTranslator` looks up `instrumentId` from `Symbol` (tag 55) via `InstrumentRegistry`. Unknown symbol → `ExecutionReport` ExecType=Rejected, OrdRejReason=0 (Broker option), Text="Unknown symbol".
4. `PreTradeValidator` applies business rules in order (feature 004). First failure → `ExecutionReport` ExecType=Rejected with appropriate reason code.
5. `FIXTranslator` assigns `orderId` (see orderId Assignment below) and allocates an `OrderContext`.
6. `OrderContextStore.put(orderId, context)` — persisted in Topology B/C.
7. `FIXTranslator` encodes the `MatchingCommand` into the pre-allocated `UnsafeBuffer`.
8. `SessionDispatcher.dispatch(command, instrumentId)` — puts onto the MPSC queue to the sequencer.
9. QFJ's `ExecutionReport` ExecType=New is **not** sent here; it is sent when the matching layer confirms via `MatchingEvent` ExecType=New (the matching layer is authoritative for order state).

### OrderCancelRequest (F)

1. `FIXTranslator` extracts `OrigClOrdID` (tag 41). Missing → `OrderCancelReject` CxlRejReason=1.
2. `OrderContextStore` lookup by `clOrdId → orderId`. Not found → `OrderCancelReject` CxlRejReason=1 (Unknown Order).
3. `OrderContext.status` checked. Already terminal → `OrderCancelReject` CxlRejReason=0 (Too Late to Cancel).
4. `OrderContext.pendingReplace` checked. If `true` → `OrderCancelReject` CxlRejReason=3 (OrderAlreadyInPendingStatus), CxlRejResponseTo=1.
5. `Symbol` (tag 55) match verified. Mismatch → `OrderCancelReject`.
6. Encodes `Cancel` command; dispatches via `SessionDispatcher`.

### OrderCancelReplaceRequest (G)

1. `FIXTranslator` validates `OrigClOrdID`, new `ClOrdID`, `Symbol`, new `OrderQty` ≥ `cumQty`, `Price` or `Qty` actually changes. Failures → `OrderCancelReject` CxlRejResponseTo=2 per feature 002.
2. `OrderContext.pendingReplace` checked. If `true` → `OrderCancelReject` CxlRejReason=3, CxlRejResponseTo=2.
3. Encodes `CancelReplace` command; dispatches.
4. Sets `OrderContext.pendingReplace = true`.

### Session-Level Messages

QFJ handles Logon (A), Logout (5), Heartbeat (0), TestRequest (1), ResendRequest (2), SequenceReset (4) internally. `MarketAcceptor.fromAdmin()` is invoked for visibility (HeartBtInt policy, double-logon detection, reset-flag handling) but does not forward these to the matching layer.

### Malformed Messages

QFJ validates tag presence and type against FIX44.xml before calling `fromApp`. Structurally invalid messages cause QFJ to send a `Reject` (MsgType=3) directly. `RejectInvalidMessage=Y` enforces this. The application's `fromApp()` is not invoked for rejected messages.

---

## Cross-Port Message Handling

The order-entry acceptor (port A) and market data acceptor (port B) are separate QFJ `SocketAcceptor` instances with separate `Application` implementations.

When `MarketAcceptor` (port A) receives a `MarketDataRequest` (V), or when `MarketDataAcceptor` (port B) receives a `NewOrderSingle` (D), `fromApp()` sends a `BusinessMessageReject` (MsgType=j):

| FIX Tag | Field | Value |
|---------|-------|-------|
| 372 | RefMsgType | MsgType of the rejected message (e.g. `D`, `V`) |
| 379 | BusinessRejectRefID | `ClOrdID` (tag 11) if present, else empty string |
| 380 | BusinessRejectReason | 3 (Unsupported Message Type) |
| 58 | Text | "Message type not supported on this session" |

---

## orderId Assignment

```
orderId (int64) = (sessionId_as_long << 48) | perSessionCounter
```

- `sessionId` is a uint16 (0–65535, assigned at Logon; 0 is reserved and skipped).
- `perSessionCounter` is a per-session monotonic uint48 (lower 48 bits); starts at 1 on first Logon and never resets (even across reconnects).
- `sessionId_as_long` is the uint16 value cast to long (unsigned — `sessionId & 0xFFFFL`).

**Sign-bit behaviour:** when `sessionId ≥ 32768` (bit 15 set), `sessionId_as_long << 48` sets bit 63 of the int64, producing a negative value. This is **by design and acceptable**: `orderId` is never exposed to FIX clients; it is used only as a key in `LongHashMap` (which handles negative keys correctly) and in the internal wire format. The matching layer and session layer treat it as an opaque 64-bit token.

**sessionId assignment:** `MarketAcceptor` maintains a global `AtomicInteger` counter starting at 1. On each successful Logon (after both gates pass), the counter is incremented and the low 16 bits are taken as the `sessionId`. The counter never wraps in practice for any reasonable session lifetime.

---

## Symbol Allowlist Enforcement

Per feature 004, step 4 (Participant authorized for symbol): `FIXTranslator` checks `OrderContextStore`'s session allowlist (derived from the `market_session_instruments` table) for the `(SenderCompID, TargetCompID)` pair.

- If the session has **no entries** in `market_session_instruments` → all instruments are permitted.
- If the session has **one or more entries** → only the listed instrument IDs are permitted; any other symbol → `ExecutionReport` ExecType=Rejected, OrdRejReason=0, Text="Instrument not authorised for this session".

---

## Outbound ExecutionReport Construction

`ExecutionReportBuilder` is invoked from the session SPSC consumer loop (on the QFJ session thread) for each `MatchingEvent`:

1. Look up `OrderContext` by `orderId`.
2. Update `OrderContext` fields (cumQty, leavesQty, cumNotional, status, clOrdId on replace).
3. Compute `AvgPx = cumNotional / cumQty` (fixed-point division; 0 if cumQty = 0).
4. Build QFJ `ExecutionReport` message with all required fields.
5. Call `Session.sendToTarget(report, sessionID)` — QFJ appends to FileStore and sends.

Additionally:
- `ExecType=Trade` events update `LastTradePriceCache`.
- `PriceReference` events (templateId=3) update `BestPriceCache`.
- `ExecType=Replace` clears `OrderContext.pendingReplace` and updates `clOrdId`.

---

## FIX Message Store (Gap-Fill)

QFJ's **FileStore** (`FileStoreFactory`) is used for all order-entry sessions. FileStore writes each outbound message to a flat file keyed by sequence number, enabling replay via `ResendRequest`.

Key uses:
- **CoD gap-fill:** `AuditConsumer` writes Cancelled `ExecutionReport`s directly into the FileStore (by calling `Session.sendToTarget()` with `PossDupFlag=Y` on behalf of the disconnected session). When the client reconnects and sends `ResendRequest`, QFJ replays them from the store.
- **Normal gap-fill:** any reconnect with a sequence gap triggers QFJ's standard `ResendRequest` / SequenceReset flow automatically.

The FileStore path (`market.session.store-path`) must be on a durable filesystem in Topology B/C. In Topology A, the in-memory `MemoryStore` may be substituted (via `market.session.store-type=MEMORY`) since persistence is not required.

### Sequence Gap Timeout

QuickFIX/J handles sequence gap detection and `ResendRequest` generation internally. When a gap is detected, QFJ sends a `ResendRequest` immediately and queues incoming messages until the gap is filled. There is no configurable timeout for gap resolution — QFJ relies on the heartbeat/`TestRequest` cycle to detect a dead connection if the counterparty never responds to the `ResendRequest`. In practice, the `HeartBtInt` value (default 30 s) plus one missed heartbeat cycle (~2× `HeartBtInt`) determines the effective gap timeout before QFJ declares the session disconnected.

| Config key | Values | Default |
|------------|--------|---------|
| `market.session.store-type` | `FILE`, `MEMORY` | `FILE` |
| `market.session.store-path` | directory path | `./data/sessions` |
| `market.session.log-path` | directory path | `./logs/sessions` |

---

## Acceptance Criteria

| ID | Description | Type |
|----|-------------|------|
| AC-FS-01 | Logon rejected (RejectLogon) when recovery is incomplete; client receives Logout | Integration |
| AC-FS-02 | Logon rejected when PendingCancelAll entry exists for session; proceeds after entry is cleared | Integration |
| AC-FS-03 | SERVER_WINS: server's configured HeartBtInt overrides client's tag 108 in Logon response | Unit |
| AC-FS-04 | CLIENT_WINS: server uses client's HeartBtInt from tag 108 | Unit |
| AC-FS-05 | SERVER_WINS: client HeartBtInt below min-heartbeat-interval triggers RejectLogon | Unit |
| AC-FS-06 | CONTINUE policy: client reconnect with correct next sequence number proceeds without gap-fill | Integration |
| AC-FS-07 | CONTINUE policy: client reconnect with sequence gap triggers QFJ ResendRequest | Integration |
| AC-FS-08 | RESET_ON_LOGON policy: both sides reset to 1 on every Logon | Integration |
| AC-FS-09 | HONOR_RESET_FLAG policy: client Logon with ResetSeqNumFlag=Y triggers sequence reset | Integration |
| AC-FS-10 | FORCE_LOGOUT_OLD: double-logon sends Logout to existing session; new session proceeds | Integration |
| AC-FS-11 | REJECT_NEW: double-logon rejects new connection; existing session undisturbed | Integration |
| AC-FS-12 | NewOrderSingle with unknown symbol produces ExecutionReport ExecType=Rejected | Unit |
| AC-FS-13 | NewOrderSingle with malformed required tag produces Reject (MsgType=3) | Unit |
| AC-FS-14 | MarketDataRequest on order-entry port produces BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-FS-15 | NewOrderSingle on market data port produces BusinessMessageReject (j), BusinessRejectReason=3 | Unit |
| AC-FS-16 | orderId upper 16 bits encode sessionId; lower 48 bits encode per-session counter; negative orderId (high sessionId) handled correctly by LongHashMap | Unit |
| AC-FS-17 | Session with instrument allowlist entries rejects orders for unlisted symbols with ExecType=Rejected | Unit |
| AC-FS-18 | Session with no allowlist entries accepts orders for all configured symbols | Unit |
| AC-FS-19 | CoD Cancelled ExecutionReports stored in FileStore are replayed on ResendRequest after reconnect | Integration |
| AC-FS-20 | FILE store type persists messages across restart; MEMORY store type starts fresh | Integration |
