# Electronic Market — Security

> Authentication, authorization, secrets management, transport security, and sensitive data handling. For system-level security design, see [../../system-design/system/security.md](../../system-design/system/security.md). For class locations, see [../reference/java-conventions.md](../reference/java-conventions.md).

---

## 1. Authentication

| Mechanism | Module | Description |
|-----------|--------|-------------|
| FIX 4.4 Logon (MsgType=A) | `market-session` (`MarketAcceptor`, `SessionHandler`) | Clients authenticate via the standard FIX Logon handshake; QuickFIX/J manages session establishment |
| FIX 4.4 Logon (RFQ port) | `market-session` | Same mechanism on the dedicated RFQ FIX port; dealers and requesters authenticate independently |
| FIX 4.4 Logon (Market Data port B) | `market-session` (`MarketDataAcceptor`) | Market data subscribers authenticate via a separate FIX acceptor |

### Credential Validation Flow

1. Client establishes TLS connection. When mTLS is enabled (`market.tls.require-client-cert=true`), the client must present a valid certificate signed by the configured CA
2. Client sends FIX Logon message with `SenderCompID` and `TargetCompID`
3. QuickFIX/J validates the session identity against the configured session list (`market_sessions` table or YAML session config)
4. When mTLS is enabled, `SessionHandler` extracts the CN from the client certificate's Subject DN and verifies it matches the `SenderCompID` (tag 49). A mismatch triggers `RejectLogon` (Text="Certificate CN does not match SenderCompID") — Rule S-08
5. `PasswordAuthenticator` verifies the FIX `Password` (tag 554) against the bcrypt hash stored in the `market_sessions` JDBC table (`password_hash` column). A Logon without tag 554 or with an incorrect password triggers `RejectLogon` (Text="Authentication failed"). Bcrypt minimum work factor: 10. The plaintext password is discarded immediately after comparison and never logged (Rule S-07)
6. `AuthFailureThrottler` checks whether the `SenderCompID` is locked out. After `market.sessions.max-auth-failures` (default 5) consecutive failures within `market.sessions.auth-failure-window-seconds` (default 60), the CompID is locked for `market.sessions.auth-lockout-seconds` (default 300). Locked CompIDs receive `RejectLogon` (Text="Account temporarily locked"). Lockouts can be cleared via admin API `POST /admin/sessions/{compId}/unlock` (Rule S-09). *As built (T-0280):* `OrderEntryAuthenticationStrategy` enforces the lockout on order-entry and drop-copy Logons; a refused Logon gets Artio's Logout with no Text, and no admin endpoint calls `AuthFailureThrottler.unlock` yet, so a lockout ends when it expires
7. `SessionHandler.onLogon()` fires; session is established with the matched `SenderCompID`/`TargetCompID` pair
8. `MarketAcceptor` assigns a `sessionId` (16-bit counter, atomically incremented, value 0 reserved and skipped)
9. On failure: QuickFIX/J sends Logout with reason text and closes the connection

### Session Lifecycle

| Event | Behavior |
|-------|----------|
| Logon accepted | Session established; `sessionId` assigned; outbound SPSC queue created; session thread starts draining inbound FIX messages and outbound events |
| Heartbeat timeout | QuickFIX/J detects missing heartbeats; sends TestRequest; if no response within timeout, forces Logout |
| Client Logout | `SessionHandler.onLogout()` fires; if `cancel-on-disconnect: true`, synthesises `CancelAll(sessionId)` command |
| Client disconnect (TCP drop) | QuickFIX/J detects connection loss; fires onLogout callback; cancel-on-disconnect triggered |
| Double Logon | Policy-driven: `FORCE_LOGOUT_OLD` sends Logout to existing session and accepts new; `REJECT_NEW` rejects the new Logon attempt |
| Forced admin logout | `MarketAcceptor` can terminate any session via internal command; sends FIX Logout with reason |

### sessionId Wrap-Around

`MarketAcceptor` maintains a global `AtomicInteger` counter. On each Logon, the low 16 bits of `getAndIncrement()` become the new `sessionId`. After 65,535 Logons the counter wraps; the allocator skips any value currently in use by an active session or present in the `PendingCancelAll` registry. This prevents collision with sessions that are still live or draining cancel-on-disconnect events.

### Sequence Number Management

| Policy | Config Key | Behavior |
|--------|-----------|----------|
| `CONTINUE` | `market.sessions.seq-num-reset-policy` | Sequence numbers persist across sessions (QFJ file store); Logon with `ResetSeqNumFlag=Y` is accepted but the flag is honoured |
| `RESET_ON_LOGON` | `market.sessions.seq-num-reset-policy` | Sequence numbers reset to 1 on each Logon |
| `HONOR_RESET_FLAG` | `market.sessions.seq-num-reset-policy` | Sequence numbers continue unless client sends `ResetSeqNumFlag=Y` |

## 2. Authorization

| Action | Required Permission | Enforcement Point |
|--------|-------------------|-------------------|
| Submit order (NewOrderSingle) | Valid session + instrument in allowed set | `FIXTranslator` in `market-session` |
| Cancel order (OrderCancelRequest) | Valid session + order ownership (orderId encodes sessionId) | `FIXTranslator` in `market-session` |
| Cancel/replace order | Valid session + order ownership | `FIXTranslator` in `market-session` |
| Subscribe to market data | Valid market data session | `MarketDataAcceptor` in `market-session` |
| Submit RFQ (QuoteRequest) | Valid RFQ session + instrument allowed | `FIXTranslator` (RFQ port) in `market-session` |
| Submit quote (Quote) | Valid dealer session + invited to RFQ | `FIXTranslator` (RFQ port) + RFQ engine validation |

### Permission Model

| Element | Implementation | Notes |
|---------|---------------|-------|
| Session identity | `SenderCompID`/`TargetCompID` pair from FIX Logon | Established at session setup; immutable for session lifetime |
| Instrument allowlist | `market_session_instruments` table (JDBC) or `allowed-instruments` config (YAML) | Per-session; empty allowlist = all instruments permitted |
| Order ownership | `orderId` upper 16 bits encode `sessionId` | Enforced at session layer; matching layer trusts validated commands |
| Dealer eligibility | Per-instrument allowlist or global DEALER role set | `DealerRouter` resolves eligible dealers for each RFQ |

### Instrument Entitlement Check

```
SessionHandler receives NewOrderSingle
  → FIXTranslator looks up instrumentId from Symbol (tag 55)
  → If session has instrument allowlist AND instrumentId not in allowlist:
      → Reject with OrdRejReason=1 (Unknown symbol)
  → If no allowlist rows for this session: all instruments permitted
```

### Admin REST Authentication

The admin REST port (`market.admin.rest.port`) requires HTTP Basic Auth over TLS. `AdminRestAuthFilter` validates credentials against bcrypt hashes loaded from `market.admin.rest.credentials-path`.

- `AdminRestAuthFailureThrottler` enforces a per-source-IP lockout: after `market.admin.rest.max-auth-failures` (default 5) consecutive failures within 60 seconds, the IP is locked for `market.admin.rest.auth-lockout-seconds` (default 900). Locked IPs receive `HTTP 429 Too Many Requests`.
- Failed authentication attempts are logged as structured audit entries with source IP, timestamp, and attempted username.
- `MarketConfigValidator` rejects startup if `market.admin.rest.bind-address` resolves to a wildcard (`0.0.0.0` or `::`) in Topology B/C.

## 3. Secrets Management

| Secret | Source | Rotation Strategy |
|--------|--------|------------------|
| FIX session passwords | Stored as bcrypt hashes in `market_sessions` JDBC table (`password_hash` column). Plaintext never in YAML or source control | Update `password_hash` in DB; takes effect on next Logon |
| TLS keystore password | Environment variable (`MARKET_TLS_KEYSTORE_PASSWORD`) | SIGHUP triggers keystore reload (no restart required) |
| TLS truststore password | Environment variable (`MARKET_TLS_TRUSTSTORE_PASSWORD`) | SIGHUP triggers truststore reload (no restart required) |
| Admin REST credentials | Stored as bcrypt hashes in file at `market.admin.rest.credentials-path` (mode 0600, not in source control) | Rotate after personnel change |
| JDBC credentials | Environment variables (`SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`) or secrets manager (HashiCorp Vault, AWS Secrets Manager). Not in `application.yml` | Restart required (or Vault dynamic credentials) |

### Loading Strategy

| Phase | Mechanism | Module |
|-------|-----------|--------|
| Startup | Spring Boot property resolution (YAML, environment variables, system properties). HashiCorp Vault via Spring Cloud Vault with AppRole authentication (optional). Kubernetes Secrets mounted as environment variables (optional) | `market-app` |
| Runtime (TLS only) | `TlsKeystoreReloader` registers a SIGHUP handler (`sun.misc.Signal`) that re-reads `market.tls.keystore-path` and `market.tls.truststore-path`, rebuilds the QuickFIX/J `SSLContext`, and logs the new certificate expiry date. Existing sessions are unaffected; new TLS handshakes use the updated certificate | `market-app` |
| Runtime (config reload) | Admin API `POST /admin/reload-config` triggers re-read of credential sources for FIX session passwords and admin REST credentials. General configuration is loaded once at startup (C-04) | `market-admin` |

## 4. Transport Security

| Channel | Protocol | Configuration |
|---------|----------|--------------|
| Client FIX sessions (order-entry, port A) | TLS required (QuickFIX/J `SocketUseSSL=Y`). mTLS required by default (`market.tls.require-client-cert=true`); client certificate CN must match SenderCompID | Keystore path, keystore password via QFJ settings; truststore for mTLS |
| Client FIX sessions (RFQ port) | TLS required. mTLS required by default | Same QFJ TLS configuration |
| Client FIX sessions (market data, port B) | TLS required. mTLS optional (market data is public broadcast) | Same QFJ TLS configuration |
| Client FIX sessions (drop copy, port C) | TLS required. mTLS required by default | Same QFJ TLS configuration |
| Internal transport (Topology A) | None (in-process) | N/A |
| Internal transport (Topology B, Socket) | No TLS; assumes trusted network | Socket transport between processes on same machine |
| Internal transport (Topology C, Aeron) | No TLS; Aeron IPC/UDP | Assumes trusted network or VPN |
| Admin transport (Topology C) | Mutual TLS required (`market.admin.transport.tls.enabled=true`) | Uses same keystore/truststore as FIX acceptors; startup WARN if disabled |

### Certificate Management

| Certificate | Format | Storage | Renewal |
|-------------|--------|---------|---------|
| Server TLS certificate | PKCS12 or JKS keystore | File path configured via QFJ `SocketKeyStore` | Replace keystore file, then send SIGHUP to reload (no restart required) |
| Client TLS certificate (mutual TLS) | PKCS12 or JKS truststore | File path configured via QFJ `SocketTrustStore` | Replace truststore file, then send SIGHUP to reload (no restart required) |

TLS configuration follows QuickFIX/J conventions. When `SocketUseSSL=Y` is set in the QFJ session configuration, all FIX connections on that port require TLS.

## 5. Sensitive Data Handling

### Logging and Observability

| Data | Classification | Redaction Rule |
|------|---------------|----------------|
| Client credentials (Logon fields) | Secret | Never logged; QuickFIX/J password fields are not included in message logs |
| Database credentials | Secret | Never logged; Spring Boot masks `password` properties in actuator endpoints |
| Order details (price, quantity, side) | Business | Logged at DEBUG level only; not on hot path |
| Account ID (FIX tag 1) | Internal | Logged at DEBUG level; masked in production structured logs |
| Client IP addresses | Internal | Logged at INFO on Logon/Logout; not included in matching-layer logs |
| `ClOrdID` (FIX tag 11) | Internal | Logged at DEBUG level; stays in session layer |

### Memory Handling

- FIX Logon message password fields are not retained beyond the authentication callback
- `OrderContext` does not store client credentials; only the `sessionId` and order-related fields are retained
- Pre-allocated `DirectBuffer`s on the hot path do not carry sensitive data beyond the session layer boundary; `MatchingCommand` contains only matching-critical fields (no account names, no client identifiers beyond integer IDs)

## 6. Security Boundaries

| Zone | Modules | Trust Level |
|------|---------|-------------|
| Untrusted (external input) | `market-session` (FIX message ingress from clients) | All input validated; field types checked, ranges verified, enum values confirmed |
| Trusted (internal commands) | `market-matching`, `market-rfq`, `market-marketdata`, `market-audit` | Assume validated commands; no re-validation |
| Configuration boundary | `market-app` | Config validated by `MarketConfigValidator` at startup; fails fast on any constraint violation |

The session layer is the sole trust boundary between external clients and the internal system. All FIX messages pass through `FIXTranslator` which:

1. Validates required fields are present and of the correct type
2. Validates enum values (Side, OrdType, TimeInForce) are within allowed ranges
3. Validates instrument symbol exists in config
4. Checks instrument allowlist for the session
5. Runs pre-trade validation checks (`PreTradeValidator`) including price band checks, quantity limits, and market state checks
6. Assigns internal `orderId` and maps string identifiers to integer IDs

### Input Validation

| Boundary | Validation | Rejection Behavior |
|----------|-----------|-------------------|
| FIX message ingress | QuickFIX/J validates FIX protocol structure (checksum, body length, required header/trailer fields) | FIX Reject (MsgType=3) for malformed messages |
| `FIXTranslator` | Required business fields present, valid enum values, symbol exists, instrument allowed for session | FIX ExecutionReport with `ExecType=Rejected` and `OrdRejReason` |
| `PreTradeValidator` | Price within bands, quantity within limits, market open, duplicate `ClOrdID` check, GTD expiry valid | FIX ExecutionReport with `ExecType=Rejected` and `OrdRejReason=3` (Order exceeds limit) |
| Matching layer | No re-validation of business fields; only checks order existence for Cancel/CancelReplace | `ExecType=Rejected` with appropriate reason for unknown orders |
| Config ingress | `MarketConfigValidator` checks all constraints at startup | Process fails to start with descriptive batch error report |

### Self-Match Prevention

Self-match prevention (SMP) operates at the matching layer, not the session layer. However, the session layer prepares the data:

- `FIXTranslator` maps the FIX `Account` field (tag 1) to an integer `accountId` on the `MatchingCommand`
- `FIXTranslator` maps the session's configured `firmId` to the `MatchingCommand`
- The matching engine checks for self-match based on `accountId` or `firmId` depending on the SMP policy (`NONE`, `CANCEL_AGGRESSIVE`, `CANCEL_RESTING`, `CANCEL_BOTH`)
