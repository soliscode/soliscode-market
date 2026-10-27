# Electronic Market — Security

> Trust boundaries, authentication and authorization requirements, input validation, and audit. This document extracts security-relevant content from existing design documentation; it does not introduce new requirements.

---

## 1. Security Goals

| ID | Goal | Priority | Description |
|----|------|----------|-------------|
| S-1 | Participant identity assurance | Must | Only authenticated participants (validated by CompID + FIX Password) may submit orders or quotes |
| S-2 | Order integrity | Must | Invalid orders never reach the matching layer; all pre-trade validation is enforced at the session boundary ([ADR 008](decisions/008-session-layer-design.md)) |
| S-3 | Layer isolation | Must | No layer has a compile-time dependency on any other layer's internals; every boundary is crossed exclusively through the `Transport` interface or the sequencer log ([goals-and-constraints.md](goals-and-constraints.md) §3) |
| S-4 | Participant authorization | Must | Participants may only trade instruments they are authorized for; suspended or kill-switched participants are blocked from order entry |
| S-5 | Audit trail integrity | Must | Every command and event is durably logged; the audit layer catches up from its watermark on restart with no gaps |
| S-6 | Transport encryption | Must | All FIX connections (order entry, market data, drop copy) use TLS 1.2 minimum to prevent cleartext interception, CompID harvesting, and session hijacking |
| S-7 | Authenticated operator access | Must | The admin REST interface requires HTTP Basic Auth with bcrypt-hashed credentials; unauthenticated access to kill-switch and halt endpoints is not permitted |

## 2. Trust Boundaries

The system's primary trust boundary is the session layer. All external input enters through FIX connections and is validated before crossing into internal processing layers.

| Zone | Description | Trust Level |
|------|-------------|-------------|
| External client network | FIX connections from participants on port A (order entry) and port B (market data) | Untrusted |
| Session layer | FIX session management, pre-trade validation, order context store | Trust boundary (validates and translates) |
| Sequencer | Assigns monotonic sequence numbers, sole writer of command log | Trusted |
| Matching layer | Order book, matching engine, instrument processors | Trusted |
| Market data layer | Depth cache, snapshot publisher (port B) | Trusted (consumer of events only) |
| Audit layer | Trade records, async logging | Trusted (consumer of events only) |

```mermaid
graph TD
    subgraph "Untrusted"
        client["FIX Clients (Participants)"]
    end
    subgraph "Trust Boundary"
        session["Session Layer\nAuthentication (CompID)\nPre-trade validation\nSymbol authorization"]
    end
    subgraph "Trusted (internal)"
        sequencer["Sequencer"]
        matching["Matching Layer"]
        marketdata["Market Data"]
        audit["Audit"]
    end
    client -->|"FIX 4.4 over TLS"| session
    session -->|"validated MatchingCommand (~144 bytes SBE)"| sequencer
    sequencer -->|"sequenced log"| matching
    matching -->|"events"| marketdata
    matching -->|"events"| audit
```

**Layer isolation as security boundary:** The matching layer depends only on `market-api` and never on transport, codec, or protocol implementations. Session-context data (CompID, ClOrdID, FIX session fields) never crosses into the matching layer; it stays in `OrderContextStore`. This isolation ensures the matching engine cannot be influenced by malformed protocol data — only validated, minimal commands reach it ([building-block-view.md](building-block-view.md) §2-3, [goals-and-constraints.md](goals-and-constraints.md) §3).

## 3. Authentication

| Actor | Authentication Method | Credential Type |
|-------|----------------------|-----------------|
| Trading participant | FIX 4.4 Logon (MsgType=A) over TLS | SenderCompID / TargetCompID pair + FIX Password (tag 554) |
| Admin REST operator | HTTP Basic Auth over TLS | Username + bcrypt-hashed password |
| Admin FIX operator | FIX 4.4 Logon (MsgType=A) over TLS | Admin CompID pair (AD-5) + FIX Password (tag 554) |

### Requirements

- All FIX acceptor ports (order entry port A, market data port B, drop copy port C) require TLS 1.2 minimum (TLS 1.3 preferred). Server-side certificates are required at minimum; mTLS (client certificates bound to CompID) is required by default for order-entry (port A) and drop-copy (port C) sessions (`market.tls.require-client-cert=true`). Operators may disable mTLS for development/testing; disabling in production requires explicit justification (Rule S-06 — [Feature 005](../features/005-fix-session/requirements.md))
- Each participant connects with a distinct FIX session identified by a `SenderCompID` / `TargetCompID` pair (Rule S-01 — [Feature 005](../features/005-fix-session/requirements.md))
- When mTLS is enabled, the client certificate CN must match the `SenderCompID` presented in the FIX Logon. A mismatch triggers immediate `RejectLogon`. This binding makes CompID spoofing cryptographically infeasible (Rule S-08 — [Feature 005](../features/005-fix-session/requirements.md))
- FIX session Logon must include `Password` (tag 554); the acceptor verifies it against a bcrypt hash stored in the `market_sessions` JDBC table (Rule S-07 — [Feature 005](../features/005-fix-session/requirements.md)). Logon without a password, or with an incorrect password, is rejected with `RejectLogon`
- Logon is gated on two additional conditions: (1) system recovery must be complete, and (2) no `PendingCancelAll` entry exists for the session ([Feature 005 design](../features/005-fix-session/design.md))
- Double-logon handling is configurable: `FORCE_LOGOUT_OLD` (default) logs out the existing session to prevent indefinite lockout from stale TCP connections; `REJECT_NEW` rejects the new connection
- Sequence number reset policy is configurable: `CONTINUE` (default), `RESET_ON_LOGON`, or `HONOR_RESET_FLAG`
- `HeartBtInt` below `min-heartbeat-interval` (default 5 s) triggers `RejectLogon`, preventing denial-of-service via aggressive heartbeat intervals ([Feature 005 design](../features/005-fix-session/design.md))
- Maximum concurrent sessions: the FIX acceptor enforces a maximum of `market.session.max-sessions` (default 500) concurrent active sessions across all ports. When this limit is reached, new connection attempts are rejected with a Logout message (Text='Session limit reached'). This limit prevents resource exhaustion under connection floods. The limit applies across all FIX ports (A, B, C) combined
- **Per-CompID authentication failure throttling:** After `market.sessions.max-auth-failures` (default 5) consecutive failed Logon attempts for a given `SenderCompID` within `market.sessions.auth-failure-window-seconds` (default 60), the acceptor blocks further Logon attempts from that CompID for `market.sessions.auth-lockout-seconds` (default 300). Blocked Logon attempts receive `RejectLogon` (Text="Account temporarily locked"). The lockout counter resets after a successful Logon. An operator can clear a lockout via the admin API (`POST /admin/sessions/{compId}/unlock`)
- **Admin REST authentication failure lockout:** After `market.admin.rest.max-auth-failures` (default 5) consecutive failed HTTP Basic Auth attempts from the same source IP within 60 seconds, the admin REST endpoint returns HTTP 429 (Too Many Requests) for that IP for `market.admin.rest.auth-lockout-seconds` (default 900). This prevents credential enumeration on the management interface

## 4. Authorization

| Action | Required Entitlement | Enforcement Point |
|--------|---------------------|-------------------|
| Submit order on instrument X | Symbol in session's allowlist (or no allowlist configured) | Session layer — Rule A-2 |
| Submit order while suspended | `suspended=false` and `killSwitchActive=false` | Session layer — Rule A-1 |
| Cancel own order while suspended | Always permitted | Session layer — Rule A-1 exemption |
| Submit order on RFQ-only instrument | `tradingMode=ORDER` or `BOTH` | Session layer — Rule TM-1 |
| Send QuoteRequest | `REQUESTER` or `BOTH` role in `ParticipantRegistry` | Session layer — Rule RF-2 |
| Submit Quote | `DEALER` or `BOTH` role in `ParticipantRegistry` | Session layer — Rule RF-3 |
| Quote on instrument X | Appear in per-instrument dealer allowlist (if configured) | Session layer — Rule RF-4 |
| Cancel another firm's order | Not permitted | Session layer — orderId encodes sessionId |

### Permission Model

- Permissions are per-participant, per-instrument via optional symbol allowlists (Rule A-2 — [Feature 004](../features/004-pre-trade-checks/requirements.md))
- If no authorization list is configured for a participant, all symbols are permitted
- Authorization revocation does not automatically cancel resting orders; operator must issue cancel-all if immediate removal is required
- Kill switch is operationally distinct from suspension: temporary, operator-initiated, may be scoped to a specific account or session; when deactivated, order entry resumes without reconnect (Rule A-1 — [Feature 004](../features/004-pre-trade-checks/requirements.md))
- RFQ participants have separate role-based authorization (`REQUESTER`, `DEALER`, or `BOTH`) enforced via `ParticipantRegistry` (Rules RF-2, RF-3 — [Feature 004](../features/004-pre-trade-checks/requirements.md))

## 5. Data Protection

### Data Classification

| Classification | Description | Examples |
|---------------|-------------|----------|
| Session-scoped | Retained only in the session layer; never sent to the matching layer | CompID, ClOrdID, FIX session fields, `OrderContext` |
| Matching-critical | Minimal payload (~144 bytes SBE) crossing the trust boundary | instrumentId, side, price, quantity, orderId, receiptTimestampNs, clOrdId |
| Operational | Internal system state | Metrics, configuration, instrument definitions |
| Public | Broadcast to all subscribers | Market data snapshots (depth-of-book on port B) |

### Transport Security

| Channel | Requirement |
|---------|-------------|
| Client FIX connections — order entry (port A) | TLS 1.2 minimum, TLS 1.3 preferred. Server certificate required. mTLS (client certificate CN bound to SenderCompID) required by default (`market.tls.require-client-cert=true`) |
| Client FIX connections — market data (port B) | TLS 1.2 minimum. Server certificate required. Market data is public broadcast; mTLS is optional |
| Client FIX connections — drop copy (port C) | TLS 1.2 minimum, TLS 1.3 preferred. Server certificate required. mTLS required by default; drop copy carries all firm fills and has equal or higher sensitivity than order entry |
| Admin REST port | TLS 1.2 minimum + HTTP Basic Auth (bcrypt-hashed credential). Must be bound to a management network interface via `market.admin.rest.bind-address`; binding to `0.0.0.0` or `::` is prohibited. `MarketConfigValidator` rejects startup if the bind-address resolves to a wildcard in Topology B/C |
| Internal component communication (Topology A) | In-process — objects passed by reference; no wire encoding |
| Internal component communication (Topology B) | Shared-memory or socket; same-machine boundary — no TLS required |
| Internal component communication (Topology C) | Socket or Aeron; cross-machine boundary — must be restricted to a private management VLAN with firewall ACLs. Mutual TLS on `AdminTransport` TCP sockets is required; `MarketConfigValidator` emits a startup WARN if Topology C is selected and `market.admin.transport.tls.enabled` is `false` |

**Deployment requirement (Topology C):** Internal admin transport ports must not be reachable from participant networks. Network-level firewall rules isolating inter-process ports to the management VLAN are a required pre-production control.

**MiFID II RTS 25 clock synchronization:** This system is subject to MiFID II RTS 25 requirements for timestamp accuracy. The deployment host must synchronize to a traceable UTC source using PTP (IEEE 1588) with a maximum timestamp accuracy of 1 microsecond for trading venues, or NTP with accuracy of 1 millisecond for OTF/SI. The system does not validate clock synchronization internally — this is a deployment prerequisite that must be verified by the operator.

**TLS handshake rate limiting:** TLS handshakes are computationally expensive. Under a connection flood attack, unthrottled TLS handshakes can exhaust CPU. Recommended controls: (1) limit TCP connection rate at the network layer (firewall or load balancer) to a maximum of 100 new connections per second per IP; (2) configure the FIX acceptor's `market.session.max-connect-rate` to reject connection attempts above the threshold with TCP RST; (3) consider deploying a TLS termination proxy (HAProxy, NGINX) to offload handshake processing.

### Data at Rest

| Data | Protection Requirement |
|------|----------------------|
| Command log (Chronicle Queue) | Sequencer is sole writer; matching layer reads only via `SequencerLogTransport`; integrity maintained by single-writer invariant |
| Event log (Chronicle Queue) | Written by matching layer; tailed by audit, market data, and session layers independently with durable watermarks |
| FIX message store (QFJ FileStore) | Persists messages for gap-fill (`ResendRequest`); directory configurable via `market.session.store-path` |
| Audit trade records | Append-only fill records written by `TradeRecordWriter`; no gaps guaranteed by watermark catch-up on restart |

## 6. Secrets Management

Database credentials, FIX session passwords, and TLS private keys must not be stored in plaintext configuration files. Supported injection methods: (1) environment variables (e.g., `MARKET_DB_PASSWORD`, `MARKET_FIX_PASSWORD`) read at startup via Spring Boot's environment abstraction; (2) HashiCorp Vault via Spring Cloud Vault with AppRole authentication; (3) Kubernetes Secrets mounted as environment variables (recommended for container deployments). Credentials must be rotated without restart where possible; the admin API `/admin/reload-config` endpoint triggers re-read of credential sources.

| Requirement | Description |
|-------------|-------------|
| **FIX session passwords** | Stored as bcrypt hashes in the `market_sessions` JDBC table (`password_hash` column). Plaintext passwords must never appear in YAML config or source control |
| **TLS private keys** | Loaded via `market.tls.keystore-path` (PKCS12 format). The keystore password must be injected via environment variable (`MARKET_TLS_KEYSTORE_PASSWORD`) or a secrets manager; it must not appear in YAML config |
| **Admin REST credentials** | Stored as bcrypt hashes in a config file (e.g., `market.admin.rest.credentials-path`). The file must not be committed to source control and must be readable only by the application user |
| **JDBC credentials** | Connection credentials must be injected via environment variables (`SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`) or a secrets manager (e.g., HashiCorp Vault, AWS Secrets Manager). Not in `application.yml` |
| **Certificate lifecycle** | TLS certificates must be monitored for expiry. Alert when certificate expiry is within 30 days. Renew before expiry using the standard PKI process. The application must support SIGHUP-triggered keystore reload so that certificate rotation does not require a full process restart. Revoked participant access: remove session from `market_sessions`, issue admin API CancelAll for the session, then reload config |
| **Credential rotation** | FIX session passwords: rotated by updating `password_hash` in `market_sessions`; takes effect on next Logon. TLS certificates: annually minimum or on CA directive. Admin REST credentials: operator policy; rotate after any personnel change |

## 7. Threat Scenarios

### Unauthorized Order Submission

| Element | Description |
|---------|-------------|
| **Threat** | Unauthenticated actor submits orders |
| **Attacker** | External actor with network access to port A |
| **Attack vector** | FIX connection without valid CompID |
| **Impact** | Fraudulent orders in the book |
| **Mitigation** | FIX Logon required before any business messages are accepted (QuickFIX/J enforces session-level authentication); unknown `SenderCompID`/`TargetCompID` pairs are rejected |

### Denial-of-Service via Aggressive Heartbeat

| Element | Description |
|---------|-------------|
| **Threat** | Client sets extremely low `HeartBtInt` to flood server with heartbeat processing |
| **Attacker** | Malicious or misconfigured participant |
| **Attack vector** | FIX Logon with `HeartBtInt` below acceptable threshold |
| **Impact** | Increased server CPU usage from heartbeat processing |
| **Mitigation** | `min-heartbeat-interval` (default 5 s) enforced at Logon; violations trigger `RejectLogon` |

### Message Flood / Rate Abuse

| Element | Description |
|---------|-------------|
| **Threat** | Participant submits orders at excessive rate to overwhelm the system |
| **Attacker** | Malicious or runaway trading algorithm |
| **Attack vector** | High-frequency `NewOrderSingle` or `OrderCancelReplaceRequest` messages |
| **Impact** | Queue saturation, increased latency for other participants |
| **Mitigation** | Per-session token-bucket rate limiting (Rule R-1), maximum concurrent resting orders (Rule R-2), capacity management / rate limiting at session and firm levels |

### Fat-Finger / Erroneous Order

| Element | Description |
|---------|-------------|
| **Threat** | Participant submits order with extreme price or quantity |
| **Attacker** | Human error or software bug (not adversarial) |
| **Attack vector** | `NewOrderSingle` with price far from market or excessive notional |
| **Impact** | Unintended fills at extreme prices, market disruption |
| **Mitigation** | Absolute price bounds (Rule P-2), price band check (Rule P-3), notional value cap (Rule N-1), quantity bounds (Rules Q-1, Q-2) |

### Wash Trading

| Element | Description |
|---------|-------------|
| **Threat** | Participant's orders match against their own firm's resting orders |
| **Attacker** | Multiple sessions belonging to the same firm |
| **Attack vector** | Simultaneous buy and sell orders from different accounts within the same firm |
| **Impact** | Regulatory violation, artificial volume |
| **Mitigation** | Firm-level wash trade prevention (Rule WT-1) in addition to account-level self-match prevention in the matching layer (Feature 001, Rule 6) |

### Stale or Replayed Messages

| Element | Description |
|---------|-------------|
| **Threat** | Old or future-dated messages accepted as valid |
| **Attacker** | Replay attack or clock-skew exploitation |
| **Attack vector** | FIX message with stale or future `TransactTime` |
| **Impact** | Stale orders entered into the book |
| **Mitigation** | `TransactTime` staleness check (Rule T-1) and future skew check (Rule T-2) — configurable via `transact-time-max-age-seconds`; FIX sequence number enforcement detects message replay |

### Cross-Port Message Injection

| Element | Description |
|---------|-------------|
| **Threat** | Trading messages sent to market data port or vice versa |
| **Attacker** | Misconfigured or malicious client |
| **Attack vector** | `NewOrderSingle` on port B or `MarketDataRequest` on port A |
| **Impact** | Unexpected message processing |
| **Mitigation** | Cross-port messages rejected with `BusinessMessageReject` (MsgType=j, BusinessRejectReason=3) |

## 8. Input Validation

All pre-trade validation is applied in the session layer before the matching command is encoded. Invalid orders never reach the matching layer ([ADR 008](decisions/008-session-layer-design.md)).

| Boundary | Validation Rules |
|----------|-----------------|
| FIX protocol layer (QuickFIX/J) | Structural validation: required tags present, field types correct, data dictionary conformance (`UseDataDictionary=Y`); malformed messages rejected with `Reject` (MsgType=3) before reaching application code |
| Session layer (`PreTradeValidator`) | 28 ordered business-rule checks (see [Feature 004](../features/004-pre-trade-checks/requirements.md) Rule 1): TimeInForce support, instrument trading mode/state, participant status, symbol authorization, TransactTime staleness, trading hours, GTD expiry, market phase compatibility, duplicate ClOrdID, rate limiting, resting order limits, tick-size, price bounds, price band, stop price sanity, quantity bounds, lot-size, notional cap, exposure limits, position limits, daily volume limits, short sell rules, wash trade check |
| Session layer (symbol resolution) | Unknown symbols rejected with `ExecutionReport ExecType=Rejected` (Rule F-05) |
| Cross-port boundary | Unsupported message types rejected with `BusinessMessageReject` |

### Rejection Behavior

- The first failing pre-trade check produces an `ExecutionReport` rejection (`ExecType=Rejected, OrdStatus=Rejected`) or `OrderCancelReject`, and processing stops — no partial validation
- Structurally invalid messages are rejected by QuickFIX/J with `Reject` (MsgType=3) before reaching application callbacks
- Repeated invalid messages are subject to per-session rate limiting (Rule R-1)
- `OrderCancelRequest` is exempt from most checks (only instrument state, participant suspension, and duplicate ClOrdID apply) — participants must be able to cancel resting orders even when suspended or during trading halts

## 9. Audit Requirements

| Event | Required Detail | Source |
|-------|----------------|--------|
| Order lifecycle (New, Partially Filled, Filled, Cancelled, Rejected) | `ExecutionReport` with LastPx, LastQty, CumQty, LeavesQty, AvgPx | Session layer (Rules E-01, E-02) |
| Fill records (both sides) | Both counterparties recorded by `TradeRecordWriter` | Audit layer |
| Order audit trail | Nanosecond-precision timestamps at each stage of the order lifecycle | Order audit trail feature (CAT / MiFID II RTS 25 compliance) |
| Short sell exempt orders | `SellShortExempt` (Side=6) logged for regulatory audit | Session layer (Rule SS-1) |
| Command log | Every command durably logged before processing | Sequencer (Chronicle Queue) |
| Event log | Every matching event durably logged | Matching layer (Chronicle Queue) |
| Audit watermark | Durable per-shard watermark ensuring no fill record is lost across restarts | Audit layer (`AuditEventLogWatermark`) |

The audit layer is a consumer of events only and cannot affect the matching hot path ([building-block-view.md](building-block-view.md) §2). The Chronicle Queue event log is the authoritative audit source — it buffers all events during any audit process downtime, and on restart the audit layer catches up from its watermark before entering live-tail mode ([audit overview](../components/audit/overview.md)).

### Logon/Logout Audit Fields

Each Logon and Logout event in the audit log must include the following structured fields: `timestamp` (ISO-8601), `event_type` (LOGON/LOGOUT), `comp_id` (SenderCompID tag 49), `source_ip` (TCP remote address at time of connection), `session_id` (internal session UUID), and `reason` (for LOGOUT: reason text or 'normal'). Source IP is required for MiFID II Article 25 audit trail completeness.

### Audit Log Tamper-Evidence Controls

The audit log relies on OS-level append-only mode (`O_APPEND`) for software-enforced write protection. This is not cryptographically tamper-evident. For regulatory environments requiring cryptographic tamper-evidence: (1) forward the audit log stream to an immutable log service (e.g., AWS CloudTrail, Azure Monitor) in real-time; (2) apply daily hash-chain signatures using a HSM or code-signing key; (3) store audit log files on WORM (Write Once Read Many) storage. These controls are operational requirements not enforced by the application.

### Audit Log Retention (MiFID II RTS 10)

Audit log data and order records must be retained for a minimum of five years under MiFID II RTS 10. The system does not enforce retention automatically — operators must configure backup and archival processes to meet this requirement. The audit log writer (Feature 028) produces daily files that are suitable for long-term archival.

## 10. Non-Requirements

The following security capabilities are explicitly out of scope for v1.

| Non-Requirement | Reference |
|-----------------|-----------|
| Multi-factor authentication | Not in scope for v1 |
| Certificate-to-CompID binding (mTLS) on order-entry port | Now required by default (Rule S-08). When mTLS is enabled, client certificate CN must match SenderCompID |
| GUI or web-based admin interface | No GUI in v1; admin access is via FIX admin port and REST API |
| Live configuration reload (general) | General configuration reload is out of scope; however, TLS keystore reload via SIGHUP is required (see §6 Certificate lifecycle). Other configuration is loaded once at startup (see [building-block-view.md](building-block-view.md) §C-04) |
| End-to-end encryption of market data content | Market data (port B) is broadcast public information; TLS protects transport but content is not treated as confidential |
| Multi-venue routing or cross-venue security | [goals-and-constraints.md](goals-and-constraints.md) §2 — Out of Scope |
| Automated STOR (Suspicious Transaction and Order Report) generation | Out of scope; data substrate exists via audit layer |
| Participant LEI / National Client Identifier capture | Out of scope for v1; transaction reporting (MiFID II Article 26) is a future requirement |

**MiFID II Article 26 (LEI):** Article 26 requires transaction reports to include Legal Entity Identifiers (LEIs) for participants. LEI management and transaction reporting are out of scope for v1. The system stores CompID as the participant identifier; LEI mapping must be performed by the operator's post-trade reporting layer.
