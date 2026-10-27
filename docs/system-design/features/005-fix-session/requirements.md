# Feature 005 — FIX Session: Requirements

> See [design.md](design.md) for design decisions and approach.
> For crash recovery and rolling update requirements, see [../014-session-ha/requirements.md](../014-session-ha/requirements.md).

---

## Rules

### Rule S-01 — Distinct FIX Sessions

Each participant connects with a distinct FIX session (SenderCompID / TargetCompID pair) over a TLS-encrypted TCP connection.

### Rule S-06 — TLS on All FIX Acceptor Ports

All FIX acceptor ports (port A: order entry, port B: market data, port C: drop copy) require TLS 1.2 minimum (TLS 1.3 preferred). Drop copy is transmitted over a FIX 4.4 session on port C.

- The acceptor loads a server certificate from a PKCS12 keystore configured via `market.tls.keystore-path` and `market.tls.keystore-password` (password injected via environment variable).
- For order-entry (port A) and drop-copy (port C), mTLS (client certificate required) is enabled by default (`market.tls.require-client-cert=true`). Operators may disable mTLS for development or testing by setting the flag to `false`; disabling mTLS in a production deployment requires explicit justification.
- FIX connections on plain TCP (without TLS) are rejected at the transport layer; no FIX-level message is delivered.
- QuickFIX/J TLS is configured via `SocketKeyStore`, `SocketKeyStorePassword`, `SocketTrustStore`, and `SocketTrustStorePassword` session settings; these must be set for all acceptor sessions.

### Rule S-08 — Certificate-to-CompID Binding (mTLS)

When mTLS is enabled (`market.tls.require-client-cert=true`), the acceptor must verify that the Common Name (CN) of the client certificate matches the `SenderCompID` (tag 49) presented in the FIX Logon message. A mismatch results in immediate session rejection (`RejectLogon`, Text="Certificate CN does not match SenderCompID"). This prevents a participant holding a valid CA-issued certificate from authenticating as a different CompID.

- The CN is extracted from the client certificate's Subject Distinguished Name after the TLS handshake completes, before the FIX Logon is processed.
- When mTLS is disabled, this check is skipped and authentication relies on CompID + password only.

### Rule S-07 — FIX Session Password Authentication

Every FIX Logon (MsgType=A) must include `Password` (tag 554). The acceptor verifies the presented password against the bcrypt hash stored in the `market_sessions` JDBC table for the session's `SenderCompID`.

- A Logon without tag 554, or with an incorrect password, is rejected with `RejectLogon` (Text="Authentication failed").
- Password comparison uses bcrypt with a minimum work factor of 10.
- The plaintext password is discarded immediately after comparison; it is never logged or stored.
- Admin FIX sessions (Feature 021 Rule AD-4) are subject to the same password requirement.

### Rule S-09 — Authentication Failure Throttling

After `market.sessions.max-auth-failures` (default 5) consecutive failed Logon attempts for a given `SenderCompID` within `market.sessions.auth-failure-window-seconds` (default 60), the acceptor blocks further Logon attempts from that CompID for `market.sessions.auth-lockout-seconds` (default 300 seconds / 5 minutes).

- Blocked Logon attempts receive `RejectLogon` (Text="Account temporarily locked").
- The lockout counter resets after a successful Logon.
- An operator can clear a lockout early via the admin API (`POST /admin/sessions/{compId}/unlock`).
- Authentication failure events (including lockout triggers) are logged with: timestamp, `SenderCompID`, source IP, and failure reason.

### Rule S-02 — Sequence Number Enforcement

Sessions enforce message sequence numbers; gaps trigger `ResendRequest`.

If a ResendRequest (35=2) cannot be resolved because the requested range falls outside the retained session log, the session sends a SequenceReset-GapFill (35=4, GapFillFlag=Y) to skip past the unresolvable range. The effective resolution timeout is the session's HeartBtInt + 10 seconds; if the gap is not resolved (peer does not retransmit the missing range or send SequenceReset-GapFill) within this window, the session terminates the connection.

### Rule S-03 — Heartbeats

Heartbeats are sent and expected on a configurable interval (default 30 s).

**Operator-tunable session timeout parameters:** The key QFJ session configuration parameters operators may tune are:
- `HeartBtInt` (tag 108, typically 30 seconds): the interval at which each side sends a `Heartbeat` message.
- A `TestRequest` is sent after one missed heartbeat (i.e., after one `HeartBtInt` interval elapses without a message from the peer).
- The session is disconnected after the second consecutive missed heartbeat (i.e., after `2 × HeartBtInt` without a response to the `TestRequest`).
- `ReconnectInterval`: how long (in seconds) the initiator waits between reconnection attempts after a disconnect.
- `SocketConnectTimeout`: how long (in seconds) to wait for a TCP connection to be established.

**HeartBtInt negotiation and echo:** The acceptor's `Logon` response must include `HeartBtInt` (tag 108) carrying the negotiated value:

- Under `SERVER_WINS`: the acceptor echoes its own server-configured value (`market.sessions[].heartbeat-interval`), ignoring the client's tag 108. If the client's `HeartBtInt` is below `market.sessions.min-heartbeat-interval`, the acceptor sends `RejectLogon` before echoing.
- Under `CLIENT_WINS`: the acceptor echoes the client's `HeartBtInt` value from tag 108 back unchanged in its `Logon` response. The client's value is used for all subsequent heartbeat timing on both sides. If the client omits tag 108, the server's default is used.

This is required by FIX 4.4 §5.2.1: the acceptor's `Logon` response must echo the negotiated `HeartBtInt` so both sides agree on the interval.

### Rule S-04 — Logout and Cancel-on-Disconnect

On `Logout`, the session is cleanly torn down and the participant's open orders are cancelled (cancel-on-disconnect).

### Rule S-05 — Sequence Number Reset and ClOrdID Registry

A `Logon` message with `ResetSeqNumFlag=Y` (tag 141) resets the per-session `ClOrdID` registry (the `clOrdId → orderId` secondary index in `OrderContextStore`), allowing previously used `ClOrdID` values to be reused in the new sequence. All other session state (open orders) is unaffected by this reset.

### Rule D-1 — ClOrdID Duplicate Detection

Each `NewOrderSingle` is checked for duplicate `ClOrdID` (tag 11) within the session. A `NewOrderSingle` bearing a `ClOrdID` already present in the session's `OrderContextStore` is rejected with `ExecType=Rejected, OrdRejReason=0, Text="Duplicate ClOrdID"`.

**PossDupFlag bypass:** When `PossDupFlag=Y` (tag 43) is set on an incoming `NewOrderSingle`, the D-1 ClOrdID dedup check is bypassed — the message is a replay from a `ResendRequest`, not a new submission, and the duplicate `ClOrdID` is expected.

### Rule F-01 — NewOrderSingle Acceptance

Accept `NewOrderSingle` (MsgType=D) for limit, market, IOC, FOK, stop, and stop-limit orders; supported `TimeInForce` (tag 59) values: Day (0), GTC (1), IOC (3), FOK (4), GTD (6). `HandlInst` (tag 21) is required on every `NewOrderSingle`; accepted value: `1` (Automated, no intervention). Missing or unsupported values produce `ExecType=Rejected, OrdRejReason=11 (UnsupportedOrderCharacteristic), Text="Invalid HandlInst"`.

### Rule F-02 — OrderCancelRequest

Accept `OrderCancelRequest` (MsgType=F) to cancel a resting order.

### Rule F-03 — OrderCancelReplaceRequest

Accept `OrderCancelReplaceRequest` (MsgType=G) to modify price or quantity; time-priority behaviour on modification is configurable.

### Rule F-04 — Malformed Message Rejection

Reject malformed or unrecognised messages with a `Reject` (MsgType=3).

### Rule F-05 — Unknown Symbol Rejection

Reject order entry for unknown symbols with an `ExecutionReport` OrdStatus=Rejected.

### Rule F-06 — Cross-Port Message Rejection

Messages that belong to a different port's protocol are rejected with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) when received on the wrong port. The following message types are rejected at the order-entry port (port A):

- `35=V` (MarketDataRequest)
- `35=x` (SecurityListRequest)
- `35=a` (QuoteStatusRequest)

Symmetrically, order-entry messages (e.g., `35=D`, `35=F`, `35=G`) received on the market data port (port B) are rejected with `BusinessMessageReject`, BusinessRejectReason=3.

Order-entry messages (`35=D`, `35=F`, `35=G`) received on the RFQ port are also rejected with `BusinessMessageReject (35=j, BusinessRejectReason=3)`.

### Rule F-12 — Stop-IOC/FOK Rejection

Stop-IOC and Stop-FOK order combinations are rejected at entry.

### Rule E-01 — Execution Reports

Send `ExecutionReport` (MsgType=8) for every order state change: New, Partially Filled, Filled, Cancelled, Rejected.

### Rule E-02 — Fill Report Fields

Fill reports must include LastPx, LastQty, CumQty, LeavesQty, and AvgPx.

### Rule E-03 — Both Sides Receive Reports

Both sides of a match receive their own execution report.

**Cross-reference:** PendingCancel and PendingReplace intermediate states are not used; see [Feature 002 Rule 1](../002-order-lifecycle/requirements.md#rule-1--order-states) for the rationale (single-threaded matching layer processes cancel and cancel/replace synchronously in FIFO order).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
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
| AC-FS-21 | Plain TCP connection to any FIX acceptor port is rejected at the transport layer with no FIX-level response | Integration |
| AC-FS-22 | TLS 1.1 or earlier connection attempt is rejected by the acceptor | Integration |
| AC-FS-23 | Logon without Password (tag 554) is rejected with RejectLogon Text="Authentication failed" | Integration |
| AC-FS-24 | Logon with incorrect Password is rejected with RejectLogon Text="Authentication failed" | Integration |
| AC-FS-25 | Logon with correct CompID pair and correct Password proceeds to recovery and PendingCancelAll checks | Integration |
| AC-FS-26 | Password comparison uses bcrypt; plaintext password does not appear in any log entry | Unit |
| AC-FS-27 | An application MsgType other than `D` (NewOrderSingle), `F` (OrderCancelRequest), or `G` (OrderCancelReplaceRequest) on an order-entry session causes `SessionHandler.onMessage` to throw `quickfix.UnsupportedMessageType`; QFJ then emits a `BusinessMessageReject` (35=j) per FIX 4.4 to the sending session | Unit |
| AC-FS-28 | An inbound application message with no `MsgType` (35) header is logged at WARN and silently dropped (no exception thrown out of `SessionHandler.onMessage`) | Unit |

## Configuration

> **Cross-feature note (added 2026-05-18, updated 2026-05-20):** Per-session FIX MD plugin dialect mapping (`market.md-fix.dialects.<senderCompId>`) is configured under a distinct namespace owned by [Feature 038 — FIX Market Data Plugins, Rule DIA-1](../038-fix-market-data-plugins/requirements.md). The `market.md-fix.dialects.*` namespace is separate from `market.sessions.*` / `market.firms.*.sessions.*`; the trees are consulted independently at session establishment. Validation order is normative: F-005's session structural validation runs first; F-038's `SessionDialectResolver` validation (DIA-3, DIA-7) runs second, after the F-038 plugin registry is fully populated.

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.order-entry.port` | integer | required | FIX order-entry acceptor port (port A) |
| `market.sessions.heartbeat-policy` | `SERVER_WINS`, `CLIENT_WINS` | `SERVER_WINS` | HeartBtInt negotiation policy |
| `market.sessions.seq-num-reset-policy` | `CONTINUE`, `RESET_ON_LOGON`, `HONOR_RESET_FLAG` | `CONTINUE` | Sequence number reset policy |
| `market.sessions.double-logon-policy` | `FORCE_LOGOUT_OLD`, `REJECT_NEW` | `FORCE_LOGOUT_OLD` | Double-logon collision handling |
| `market.sessions.min-heartbeat-interval` | integer (seconds) | 5 | Minimum acceptable HeartBtInt from clients |
| `market.sessions[].server-comp-id` | string | required | Server-side SenderCompID |
| `market.sessions[].client-comp-id` | string | required | Client-side TargetCompID |
| `market.sessions[].heartbeat-interval` | integer (seconds) | 30 | Server's expected HeartBtInt |
| `market.session.store-type` | `FILE`, `MEMORY` | `FILE` | FIX message store type |
| `market.session.store-path` | directory path | `./data/sessions` | FileStore directory |
| `market.session.log-path` | directory path | `./logs/sessions` | QFJ session log directory |
| `market.tls.keystore-path` | file path | required | PKCS12 keystore containing the server TLS certificate and private key |
| `market.tls.keystore-password` | string (env var) | required | Keystore password; must be set via `MARKET_TLS_KEYSTORE_PASSWORD` environment variable |
| `market.tls.truststore-path` | file path | — | PKCS12 truststore for mTLS; required when `market.tls.require-client-cert=true` |
| `market.tls.truststore-password` | string (env var) | — | Truststore password; set via `MARKET_TLS_TRUSTSTORE_PASSWORD` environment variable |
| `market.tls.require-client-cert` | boolean | `true` | Require client certificate (mTLS) on order-entry and drop-copy ports. Disable only for development/testing; production deployments should leave this enabled |
| `market.tls.min-protocol` | `TLSv1.2`, `TLSv1.3` | `TLSv1.2` | Minimum TLS protocol version accepted |
| `market.sessions.max-auth-failures` | integer | 5 | Consecutive failed Logon attempts before CompID lockout |
| `market.sessions.auth-failure-window-seconds` | integer (seconds) | 60 | Sliding window for counting authentication failures |
| `market.sessions.auth-lockout-seconds` | integer (seconds) | 300 | Duration of CompID lockout after exceeding max-auth-failures |

## Edge Cases

**FIX session reset policy on failover (Topology B/C):** `ResetOnLogon=N` must be configured (do not reset sequence numbers on Logon). After a matching-layer or session-layer failover, the client reconnects using the existing FIX session with its accumulated sequence numbers. The QFJ FileStore retains all sequence numbers and messages; clients recover missed messages via `ResendRequest`. Setting `ResetOnLogon=Y` would discard the FIX sequence number history, preventing recovery of fills that occurred during the outage.

- Logon during recovery: Client receives Logout; must retry after recovery completes
- Logon with PendingCancelAll: Client receives Logout; retries until CancelAll completes
- Double-logon with stale TCP: FORCE_LOGOUT_OLD prevents indefinite lockout
- Cross-port messages: BusinessMessageReject with BusinessRejectReason=3
- **Drop copy rate limiting:** Rules R-1 (message rate limit) and R-2 (order entry rate limit) do not apply to drop copy sessions on port C. Drop copy is a server-initiated push channel; the rate limit rules govern client-initiated inbound messages only.
- High sessionId (≥32768) produces negative orderId: By design; orderId is opaque 64-bit token
- Session with RESET_ON_LOGON: CoD gap-fill unavailable (sequence history discarded)
- **48-bit orderId counter exhaustion:** When the per-session 48-bit orderId counter reaches its maximum value (2^48 − 1 = 281,474,976,710,655), the matching layer logs FATAL and halts order acceptance for that session. Operators must restart and recycle orderId space (e.g., via a daily rollover that resets the counter at market open). The 48-bit space (~281 trillion IDs) makes exhaustion unreachable in normal operation, but the guard must exist to prevent silent wrap-around.
- **OrderContextStore single-writer invariant:** `OrderContextStore` is accessed exclusively from the single session-layer consumer thread for that session. No cross-session or cross-thread access occurs. This single-writer invariant eliminates the need for locking in `OrderContextStore` read/write paths.
- **Stop trigger reports during session disconnect:** Stop trigger execution reports generated while a session is disconnected are stored in the QFJ FileStore alongside fill reports. On reconnect, the client recovers them via the standard `ResendRequest` mechanism — stop trigger reports use the same routing path as fill reports.

## v1 Limitations

The following go-live artifacts are out of scope for v1 and deferred to v2:

**FIX certification test plan (v2):** No formal FIX certification test plan exists for v1. The FIX reviewer has verified protocol correctness against FIX 4.4, but the test plan document — specifying the certification authority, test session configuration, message sequence scripts, and pass/fail criteria — has not been produced. This must exist before client-facing production go-live. v2 deliverable: a structured certification test plan covering all message types in scope (NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest, ExecutionReport, MarketDataRequest, TradeCaptureReport), paired with a conformance test harness.

**Counterparty onboarding guide (v2):** No counterparty onboarding guide exists for v1. This document would cover: FIX session setup (SenderCompID / TargetCompID assignment, TLS certificate exchange, password provisioning), supported message types and fields, market data subscription setup, and connectivity test procedures. v2 deliverable: a structured onboarding guide distributed to each new participant prior to connectivity testing.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [004 — Pre-Trade Checks](../004-pre-trade-checks/) | PreTradeValidator runs within the FIX session layer pipeline |
| [006 — Market Data](../006-market-data/) | Market data served on separate port B; cross-port messages rejected |
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/) | CoD dispatch triggered from session layer on Logout/disconnect |
| [009 — Persistence](../009-persistence/) | OrderContextStore persistence for crash recovery |
