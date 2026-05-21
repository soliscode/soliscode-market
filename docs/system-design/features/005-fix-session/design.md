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

<!-- Key decisions made during design, captured as a table. -->

| Question | Answer | Rationale |
|----------|--------|-----------|
| HeartBtInt policy | Configurable: `SERVER_WINS` (default) or `CLIENT_WINS` | An exchange typically controls heartbeat timing; `SERVER_WINS` prevents denial-of-service via very low HeartBtInt values |
| Sequence number reset policy | Configurable: `CONTINUE` (default), `RESET_ON_LOGON`, or `HONOR_RESET_FLAG` | `CONTINUE` is the standard exchange behaviour and is required for the CoD gap-fill path (feature 008); `RESET_ON_LOGON` may be appropriate for simple test clients |
| Double-logon (same SenderCompID/TargetCompID reconnects while session active) | Configurable: `FORCE_LOGOUT_OLD` (default) or `REJECT_NEW` | `FORCE_LOGOUT_OLD` avoids indefinite lockout when old TCP connection is stale |
| Cross-port messages | BusinessMessageReject (MsgType=j), BusinessRejectReason=3 | Standard FIX application-level rejection for valid messages not supported on this session type |
| FIX version | FIX 4.4 | See [../../system/decisions/_index.md](../../system/decisions/_index.md) |
| Message store | QFJ FileStore | Required for ResendRequest replay of CoD Cancelled reports and any other gap-fill; Chronicle Queue is used for `OrderContextStore` persistence separately |
| useDataDictionary | Y (FIX44.xml) | Enables QFJ to validate tag presence and type before invoking application callbacks; malformed messages are rejected by QFJ before reaching business logic |

## Implementation Approach

- **QuickFIX/J Configuration:** QFJ is configured programmatically via `SessionSettings` built from Spring config — no static `.cfg` file. The `MarketAcceptor` bean constructs the `SessionSettings` at startup from `MarketProperties`.
- **Session Acceptor Setup:** `MarketAcceptor` implements QFJ's `Application` interface and owns the `SocketAcceptor`. The acceptor is started by the `market-app` Spring context after all other components are initialised. One `SessionHandler` instance is created per configured `[SESSION]` and registered in `MarketAcceptor`'s session map, keyed on `SessionID (SenderCompID/TargetCompID)`.
- **Logon Gating:** Gate 1 — Recovery complete (throws `RejectLogon` if system still replaying). Gate 2 — PendingCancelAll (throws `RejectLogon` if previous session's CancelAll still processing). If both pass, a fresh 16-bit `sessionId` is assigned.
- **HeartBtInt Policy:** SERVER_WINS overwrites tag 108 in outgoing Logon; CLIENT_WINS accepts client's proposed value. Minimum enforced via `min-heartbeat-interval`.
- **Sequence Number Reset:** CONTINUE preserves sequences for gap-fill; RESET_ON_LOGON resets to 1; HONOR_RESET_FLAG checks tag 141 in client Logon.
- **Double-Logon:** FORCE_LOGOUT_OLD logs out existing session; REJECT_NEW rejects new connection.
- **Inbound Message Routing:** `MarketAcceptor.fromApp()` delegates to `SessionHandler` per `SessionID`. NewOrderSingle (D), OrderCancelRequest (F), OrderCancelReplaceRequest (G) each have dedicated handling paths through `FIXTranslator` and `PreTradeValidator`.
- **orderId Assignment:** `orderId (int64) = (sessionId_as_long << 48) | perSessionCounter`. Negative values when `sessionId ≥ 32768` are by design and acceptable.
- **Symbol Allowlist:** Checked via `OrderContextStore`'s session allowlist derived from `market_session_instruments` table.
- **Outbound ExecutionReport:** `ExecutionReportBuilder` invoked from session SPSC consumer loop; updates `OrderContext`, computes `AvgPx`, builds QFJ message, sends via `Session.sendToTarget()`.
- **FIX Message Store:** QFJ FileStore for gap-fill; supports CoD Cancelled report replay via ResendRequest.
- **OrderContext Lifecycle:** Terminal `OrderContext` entries (for orders in Filled, Cancelled, Rejected, or Expired state) from expired sessions age out within `clordid-dedup-window-hours` (default 24h) and are removed during the next `OrderContextStore` compaction cycle.

## QuickFIX/J Configuration Details

### Global Settings

| QFJ Setting | Value | Notes |
|-------------|-------|-------|
| `ConnectionType` | `acceptor` | |
| `SocketAcceptPort` | `market.order-entry.port` | Port A; separate acceptor for market data on port B |
| `UseDataDictionary` | `Y` | Validates tag presence and type |
| `DataDictionary` | `FIX44.xml` | Bundled with QFJ; on classpath |
| `FileStorePath` | `market.session.store-path` | For message store (gap-fill); required |
| `FileLogPath` | `market.session.log-path` | For QFJ's own session log |
| `LogHeartBeats` | `N` | Suppresses heartbeat spam from QFJ logs |
| `ValidateUserDefinedFields` | `N` | Avoids rejection of non-standard tags |
| `AllowUnknownMsgFields` | `Y` | Tolerant of extra tags |
| `RejectInvalidMessage` | `Y` | QFJ rejects structurally invalid messages before reaching `Application` |

### Per-Session Settings

Each `[SESSION]` block is derived from a `SessionConfig`:

| QFJ Setting | Source | Notes |
|-------------|--------|-------|
| `BeginString` | hardcoded `FIX.4.4` | |
| `SenderCompID` | `market.sessions[].server-comp-id` | The exchange/server side |
| `TargetCompID` | `market.sessions[].client-comp-id` | The participant |
| `HeartBtInt` | `market.sessions[].heartbeat-interval` (default: 30) | Server's expected value |
| `ResetOnLogon` | `Y` if `seq-num-reset-policy=RESET_ON_LOGON`, else `N` | |
| `ResetOnLogout` | `N` | Always; preserve sequences for gap-fill |
| `ResetOnDisconnect` | `N` | Always; preserve sequences for gap-fill |
| `RefreshOnLogon` | `Y` | Reloads persisted sequence numbers from FileStore |

## Session Acceptor Architecture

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

## Cross-Port Message Handling

When `MarketAcceptor` (port A) receives a `MarketDataRequest` (V), or when `MarketDataAcceptor` (port B) receives a `NewOrderSingle` (D), `fromApp()` sends a `BusinessMessageReject` (MsgType=j):

| FIX Tag | Field | Value |
|---------|-------|-------|
| 372 | RefMsgType | MsgType of the rejected message (e.g. `D`, `V`) |
| 379 | BusinessRejectRefID | `ClOrdID` (tag 11) if present, else empty string |
| 380 | BusinessRejectReason | 3 (Unsupported Message Type) |
| 58 | Text | "Message type not supported on this session" |

## Sequence Gap Timeout

QuickFIX/J handles sequence gap detection and `ResendRequest` generation internally. When a gap is detected, QFJ sends a `ResendRequest` immediately and queues incoming messages until the gap is filled. There is no configurable timeout for gap resolution — QFJ relies on the heartbeat/`TestRequest` cycle to detect a dead connection. In practice, the `HeartBtInt` value (default 30 s) plus one missed heartbeat cycle (~2x `HeartBtInt`) determines the effective gap timeout (subject to QuickFIX/J defaults; see QFJ documentation for precise timing).

**Manual sequence number reset procedure:** To break a persistent irresolvable gap (e.g., after a FileStore wipe), the operator initiates a sequence number reset by sending a Logon (35=A) with `ResetSeqNumFlag=Y` (tag 141=Y). Both sides reset to sequence number 1. This procedure is documented in the QuickFIX/J operator guide.

## Data Flow

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant QFJ as QuickFIX/J
    participant MA as MarketAcceptor
    participant SH as SessionHandler
    participant FT as FIXTranslator
    participant ML as Matching Layer

    C->>QFJ: NewOrderSingle (D)
    QFJ->>MA: fromApp(message, sessionID)
    MA->>SH: handle(message)
    SH->>FT: translate(message)
    FT->>FT: validate + assign orderId
    FT->>ML: dispatch(MatchingCommand)
    ML-->>SH: MatchingEvent (via SPSC)
    SH->>QFJ: Session.sendToTarget(ExecutionReport)
    QFJ-->>C: ExecutionReport (8)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Logon during recovery | RejectLogon; client receives Logout | System not yet ready to accept orders |
| Logon with PendingCancelAll | RejectLogon; client retries | Previous session's cancellation must complete first |
| Malformed required tag | QFJ sends Reject (MsgType=3) | QFJ handles structural validation before application |
| Unknown symbol | ExecutionReport ExecType=Rejected | Application-level rejection for unknown instrument |
| Cross-port message | BusinessMessageReject (j) | Standard FIX rejection for unsupported message type on port |
| Client HeartBtInt below minimum | RejectLogon | Prevents denial-of-service via aggressive heartbeat |

## FIX 4.4 Deviations

### OrdStatus=5 (Replaced) — not used

This system does not use `OrdStatus=5`; after a successful cancel/replace, `OrdStatus` transitions directly from the pre-replace fill state (`0`=New, `1`=PartiallyFilled, `2`=Filled) to the new working state — the intermediate Replaced status is skipped. The replace confirmation is signalled solely by `ExecType=Replace (5)`. Counterparty OMS systems that expect `OrdStatus=5` after a replace must be configured to treat `ExecType=5` as the replace confirmation signal regardless of `OrdStatus`. This deviation must be disclosed during FIX client certification.

### PendingReplace (ExecType=E) — not used

`ExecType=E` (PendingReplace) is not used. The design uses synchronous replace semantics: the session layer tracks replace-in-flight state internally via the `pendingReplace` flag and no pending state is emitted on the wire. PendingReplace adds a transient state that requires special handling in the session layer state machine and in counterparty OMS implementations; the internal `pendingReplace` flag achieves the same protection without adding a wire-visible transient state. This deviation must be disclosed during FIX client certification.

### IOC/FOK market orders rejected on empty book

For IOC/FOK market orders rejected immediately because the book is empty (`market-order-no-liquidity=REJECT_IF_EMPTY`), `ExecType=Rejected` is emitted without a preceding `ExecType=New` acknowledgement. This is a deviation from the standard IOC/FOK execution report sequence and should be disclosed in FIX certification. This is the only order type for which `ExecType=New` is not emitted before a terminal report.

### BusinessMessageReject (35=j) vs ExecType=8 (Rejected)

`35=j` (BusinessMessageReject) is used for port-mismatched or session-layer-rejected messages — for example, messages received on the wrong port, or messages of an unsupported type for this session. `ExecType=8 (Rejected)` / `OrdStatus=8` is used for application-level order rejections. The boundary is: if the message was accepted by the FIX session layer and forwarded to the application layer, application-level rejection uses `ExecType=8`.

## Open Questions

None
