# Feature 021 — Operator Admin API: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Depends on: Feature 016 (market phases/auctions), Feature 020 (kill switch), Feature 027 (rate limiting).

---

## Rules

### Rule AD-1 — Dedicated Admin Process

The admin API runs as a separate process (`market-admin`). It exposes:
- A FIX 4.4 acceptor on a dedicated admin port (separate from order-entry and market-data ports)
- REST endpoints via Spring Boot Actuator on a management HTTP port

Both interfaces translate operator requests into `AdminCommand` messages and dispatch them to the appropriate market process via `AdminTransport`.

### Rule AD-2 — Admin Transport

`AdminTransport` is a dedicated communication channel between the admin process and each target market process.

| Topology | Implementation |
|----------|---------------|
| Topology A (single process) | Direct method calls (in-process) |
| Topology B (single machine) | TCP socket |
| Topology C (multi-machine) | TCP socket with mutual TLS required (`market.admin.transport.tls.enabled=true`). Uses the same keystore and truststore as the FIX acceptors. `MarketConfigValidator` emits a startup WARN if Topology C is selected and admin transport TLS is disabled |

`AdminCommand` and `AdminResponse` messages are SBE-encoded using admin-specific schemas defined in `market-transport`.

Each target process (session, sequencer, matching, market data) runs an `AdminCommandHandler` that listens on a configured admin port, receives `AdminCommand` messages, executes them, and returns `AdminResponse` messages. The admin transport is request/response: the admin process sends a command and blocks (with a configurable timeout) until it receives a response.

### Rule AD-3 — Command Routing

| Command type | Route | Rationale |
|-------------|-------|-----------|
| State-changing (affects matching) | Admin → Sequencer → Matching (via sequencer log) | Guarantees deterministic ordering relative to order flow; primary and standby apply at the same sequence position |
| State-changing (session layer only) | Admin → Session | Participant suspension, rate limit changes apply immediately in the session layer |
| Read-only queries | Admin → Target process directly | No ordering requirement; immediate response |

State-changing commands routed through the sequencer are assigned a sequence number like any other command. The admin process receives a response only after the command has been sequenced (not after it has been applied by matching — the sequencer acknowledgement is sufficient).

### Rule AD-4 — FIX Admin Port

The admin process runs a QuickFIX/J acceptor on a dedicated port (`market.admin.fix.port`). Only sessions with CompIDs listed in `market.admin.fix.authorized-comp-ids` are accepted. All other Logon attempts are rejected.

### Rule AD-5 — FIX Admin CompIDs

Admin CompIDs are configured separately from order-entry and market-data CompIDs:

```yaml
market:
  admin:
    fix:
      port: 9878
      authorized-comp-ids:
        - sender-comp-id: ADMIN
          target-comp-id: MARKET_ADMIN
```

Admin CompIDs must not overlap with order-entry or market-data CompIDs.

### Rule AD-6 — FIX Message Mapping

| Operation | Inbound FIX Message | Response FIX Message |
|-----------|-------------------|---------------------|
| Query trading session status | `TradingSessionStatusRequest` (35=g) | `TradingSessionStatus` (35=h) |
| Halt instrument | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=2` (HaltTrading) | `SecurityStatus` (35=f) with updated status |
| Resume instrument (to CONTINUOUS) | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=17` (ReadyToTrade) | `SecurityStatus` (35=f) |
| Resume instrument (via auction) | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=21` (vendor: ResumeViaAuction) | `SecurityStatus` (35=f) |
| Suspend instrument | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=3` (Suspended) | `SecurityStatus` (35=f) |
| Unsuspend instrument | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=17` (ReadyToTrade) | `SecurityStatus` (35=f) |
| Trigger intraday auction | `SecurityStatusRequest` (35=e), `SecurityTradingStatus=21` (vendor: TriggerAuction) | `SecurityStatus` (35=f) |
| Kill switch (cancel all) | `UserRequest` (35=BE), `UserRequestType=4` (vendor: KillSwitch) | `UserResponse` (35=BF) |
| Suspend participant | `UserRequest` (35=BE), `UserRequestType=5` (vendor: SuspendParticipant) | `UserResponse` (35=BF) |
| Unsuspend participant | `UserRequest` (35=BE), `UserRequestType=6` (vendor: UnsuspendParticipant) | `UserResponse` (35=BF) |
| Query instrument state | `SecurityStatusRequest` (35=e), `SubscriptionRequestType=1` (Snapshot) | `SecurityStatus` (35=f) |
| Query session info     | `UserRequest` (35=BE), `UserRequestType=7` (vendor: QuerySession)    | `UserResponse` (35=BF) |
| Unblock session        | `UserRequest` (35=BE), `UserRequestType=8` (vendor: UnblockSession)  | `UserResponse` (35=BF) |
| Unblock firm           | `UserRequest` (35=BE), `UserRequestType=9` (vendor: UnblockFirm)     | `UserResponse` (35=BF) |
| Unblock account        | `UserRequest` (35=BE), `UserRequestType=10` (vendor: UnblockAccount) | `UserResponse` (35=BF) |
| Query blocked targets  | `UserRequest` (35=BE), `UserRequestType=11` (vendor: QueryBlocked)   | `UserResponse` (35=BF) |
| Release a firm's breach levels (T-0587) | `UserRequest` (35=BE), `UserRequestType=14` (vendor: BreachRelease), `Username (553)` = `firmId:limit` | `UserResponse` (35=BF) |

Vendor-defined `SecurityTradingStatus` and `UserRequestType` values are documented in the admin API specification and assigned values above 20 to avoid conflict with standard FIX values.

### Rule AD-7 — REST Endpoints

All REST endpoints are served on the management HTTP port (`market.admin.rest.port`). Responses are JSON.

#### State-Changing Endpoints

| Method | Path | Description | Routed via |
|--------|------|-------------|-----------|
| `POST` | `/admin/instruments/{symbol}/halt` | Halt instrument | Sequencer |
| `POST` | `/admin/instruments/{symbol}/resume` | Resume: to CONTINUOUS in the session, otherwise to the state the schedule gives (Feature 016 Rule PH-9, T-0250) | Sequencer |
| `POST` | `/admin/instruments/{symbol}/resume-auction` | Resume via intraday auction (outside the session: as a resume) | Sequencer |
| `POST` | `/admin/instruments/{symbol}/suspend` | Suspend instrument | Sequencer |
| `POST` | `/admin/instruments/{symbol}/unsuspend` | Unsuspend instrument: as a resume | Sequencer |
| `POST` | `/admin/instruments/{symbol}/trigger-auction` | Trigger intraday auction | Sequencer |
| `POST` | `/admin/kill-switch/session/{compId}` | Cancel all orders for session | Sequencer |
| `POST` | `/admin/kill-switch/firm/{firmId}` | Cancel all orders for firm | Sequencer |
| `POST` | `/admin/kill-switch/account/{accountId}` | Cancel all orders for account | Sequencer |
| `POST` | `/admin/kill-switch/session/{compId}/unblock` | Unblock session | Session |
| `POST` | `/admin/kill-switch/firm/{firmId}/unblock` | Unblock firm | Session |
| `POST` | `/admin/kill-switch/account/{accountId}/unblock` | Unblock account | Session |
| `POST` | `/admin/breach-levels/firm/{firmId}/{limit}/release` | Release every `operator` breach level of a firm's limit (`firm-open-exposure` or `firm-resting-orders`; T-0587, ADR 059). Served by the deciding gateway only; 409 elsewhere | Session |
| `POST` | `/admin/participants/{compId}/suspend` | Suspend participant | Session |
| `POST` | `/admin/participants/{compId}/unsuspend` | Unsuspend participant | Session |

#### Read-Only Endpoints

| Method | Path | Description | Target | FIX equivalent |
|--------|------|-------------|--------|----------------|
| `GET` | `/admin/instruments/{symbol}/state` | Current trading state | Matching | `SecurityStatusRequest` (35=e), `SubscriptionRequestType=1` |
| `GET` | `/admin/instruments/{symbol}/book` | Resting order count, top-of-book | Matching | REST-only |
| `GET` | `/admin/instruments` | All instruments with current states; prices (`tick`, `lowestPrice`, `highestPrice`) are decimal strings (ADR 046) | Matching | REST-only |
| `GET` | `/admin/sessions` | All connected sessions with status | Session | REST-only |
| `GET` | `/admin/sessions/{compId}` | Session detail (rate limit, open orders, OTR) | Session | `UserRequest` (35=BE), `UserRequestType=7` |
| `GET` | `/admin/participants/{compId}` | Participant state (suspended, authorized symbols) | Session | REST-only |
| `GET` | `/admin/kill-switch/blocked` | List all blocked sessions, firms, and accounts | Session | `UserRequest` (35=BE), `UserRequestType=11` |
| `GET` | `/admin/health` | All process statuses, sequencer lag, standby lag | All | REST-only |

**REST-only queries:** Five endpoints (`/admin/instruments`, `/admin/instruments/{symbol}/book`, `/admin/sessions`, `/admin/participants/{compId}`, `/admin/health`) have no FIX equivalent. This is intentional — FIX 4.4 is a single-entity request/response protocol with no standard message type for multi-record enumeration or system health queries. REST is the preferred interface for these operations. Single-entity queries (`/admin/instruments/{symbol}/state`, `/admin/sessions/{compId}`, `/admin/kill-switch/blocked`) have FIX equivalents as documented in Rule AD-6.

#### Response Format

Success:
```json
{
  "status": "ok",
  "command": "halt",
  "instrument": "AAPL",
  "sequenceNumber": 12345,
  "timestamp": "2026-03-07T14:30:00.000Z"
}
```

Error:
```json
{
  "status": "error",
  "code": "INVALID_STATE_TRANSITION",
  "message": "Cannot halt instrument AAPL: already in HALTED state"
}
```

### Rule AD-8 — REST Authentication

The admin REST port requires HTTP Basic Authentication. All requests to state-changing endpoints (`POST` and `DELETE` methods) and read-only endpoints must include a valid `Authorization: Basic <credentials>` header.

- Credentials are verified against bcrypt-hashed username/password pairs stored in the file at `market.admin.rest.credentials-path`.
- The credentials file must not be committed to source control and must be readable only by the application user (mode 0600).
- Requests without valid credentials receive `HTTP 401 Unauthorized` with `WWW-Authenticate: Basic realm="Market Admin"`.
- The REST port must be served over TLS; HTTP (plaintext) is not permitted. TLS uses the same keystore as the FIX acceptors (`market.tls.keystore-path`).
- `market.admin.rest.bind-address` (default `127.0.0.1`) restricts the listening interface. Binding to `0.0.0.0` is permitted only when network-level firewall ACLs restrict access to the management VLAN; this must be verified as a pre-production deployment control.
- Failed authentication attempts are logged as structured audit entries including the source IP and timestamp.
- **Brute-force lockout:** After `market.admin.rest.max-auth-failures` (default 5) consecutive failed authentication attempts from the same source IP within 60 seconds, the endpoint returns `HTTP 429 Too Many Requests` for that IP for `market.admin.rest.auth-lockout-seconds` (default 900 seconds / 15 minutes). This prevents credential enumeration on the management interface.

### Rule AD-9 — AdminCommand Message

`AdminCommand` is an SBE-encoded message sent from the admin process to a target market process.

| Field | Type | Description |
|-------|------|-------------|
| `commandType` | uint8 | Operation to perform (see enum below) |
| `correlationId` | int64 | Unique ID for request/response matching. Generated by the admin process via a monotonic `AtomicLong` counter — callers (REST and FIX) do not provide this value. This guarantees uniqueness across concurrent FIX and REST sessions without a namespace scheme |
| `instrumentId` | int32 | Target instrument (0 if not applicable) |
| `sessionId` | uint16 | Target session (0 if not applicable) |
| `firmId` | int32 | Target firm (0 if not applicable) |
| `accountId` | int32 | Target account (0 if not applicable) |
| `parameter` | int32 | Command-specific parameter (e.g., target state) |

AdminCommand type enum:

| Value | Name | Route |
|-------|------|-------|
| 1 | `HALT_INSTRUMENT` | Sequencer |
| 2 | `RESUME_INSTRUMENT` | Sequencer |
| 3 | `RESUME_INSTRUMENT_AUCTION` | Sequencer |
| 4 | `SUSPEND_INSTRUMENT` | Sequencer |
| 5 | `UNSUSPEND_INSTRUMENT` | Sequencer |
| 6 | `TRIGGER_INTRADAY_AUCTION` | Sequencer |
| 7 | `KILL_SWITCH_SESSION` | Sequencer |
| 8 | `KILL_SWITCH_FIRM` | Sequencer |
| 9 | `KILL_SWITCH_ACCOUNT` | Sequencer |
| 10 | `SUSPEND_PARTICIPANT` | Session |
| 11 | `UNSUSPEND_PARTICIPANT` | Session |
| 12 | `BLOCK_TARGET`          | Session (direct). **Internal only** — issued by the admin process as part of the two-step kill switch flow (Rule KS-14); not exposed on REST or FIX interfaces |
| 13 | `UNBLOCK_TARGET`        | Session (direct) |
| 14 | `QUERY_BLOCKED`         | Session (direct) |
| 20 | `QUERY_INSTRUMENT_STATE` | Matching |
| 21 | `QUERY_INSTRUMENT_BOOK` | Matching |
| 22 | `QUERY_ALL_INSTRUMENTS` | Matching |
| 23 | `QUERY_ALL_SESSIONS` | Session |
| 24 | `QUERY_SESSION_DETAIL` | Session |
| 25 | `QUERY_PARTICIPANT` | Session |
| 26 | `QUERY_SYSTEM_HEALTH` | All |

### Rule AD-10 — AdminResponse Message

`AdminResponse` is an SBE-encoded message returned from a target market process to the admin process.

| Field | Type | Description |
|-------|------|-------------|
| `correlationId` | int64 | Matches the originating `AdminCommand` |
| `status` | uint8 | 0=OK, 1=ERROR, 2=INVALID_STATE, 3=NOT_FOUND, 4=TIMEOUT, 5=NOT_LEADER, 6=UNAUTHORIZED, 7=BAD_REQUEST, 8=RATE_LIMITED |
| `sequenceNumber` | int64 | Sequence number assigned (for sequenced commands; 0 otherwise) |
| `payloadLength` | uint16 | Length of variable-length payload |
| `payload` | bytes | Command-specific response data (JSON-encoded for queries) |

**Error taxonomy:**

| Status | Value | Meaning | REST HTTP Mapping | FIX Mapping |
|--------|-------|---------|-------------------|-------------|
| `OK` | 0 | Command succeeded | 200 | `UserResponse` with result payload |
| `ERROR` | 1 | Unexpected internal failure (not a business condition) | 500 | `UserResponse` with error payload |
| `INVALID_STATE` | 2 | Operation is semantically invalid for the target's current state | 409 | `UserResponse` with descriptive payload |
| `NOT_FOUND` | 3 | Target instrument, session, firm, or account does not exist | 404 | `UserResponse` with descriptive payload |
| `TIMEOUT` | 4 | Target process did not respond within `timeout-ms` | 504 | `UserResponse` with timeout payload |
| `NOT_LEADER` | 5 | Command sent to a passive standby process (Topology B/C) | 503 | `UserResponse` with redirect payload |
| `UNAUTHORIZED` | 6 | Caller lacks required credentials or the CompID is not in the authorized list | 401 | `BusinessMessageReject` (35=j, BusinessRejectReason=6) |
| `BAD_REQUEST` | 7 | Malformed request: missing required field, invalid enum value, or unparseable input | 400 | `Reject` (35=3) |
| `RATE_LIMITED` | 8 | Admin command rate limit exceeded (Rule AD-17). Kill switch and read-only queries exempt | 429 | `BusinessMessageReject` (35=j, Text="Admin command rate limit exceeded") |

`ERROR` (1) must never be used for an expected business condition. All expected failure modes (invalid state, not found, unauthorized, bad request) have dedicated codes. If an operator receives `ERROR`, it indicates a bug or infrastructure failure.

### Rule AD-11 — Sequencer Integration

State-changing commands that affect matching are forwarded by the admin process to the sequencer via `AdminTransport`. The sequencer wraps the `AdminCommand` in a `SequencedCommand` (assigning it a sequence number) and appends it to the log, just like any `MatchingCommand`.

The matching layer's `MdSbeInstrumentRouter` inspects the command type: if it is an admin command (type 1–9), it dispatches to `AdminCommandProcessor` instead of `InstrumentProcessor`. `AdminCommandProcessor` applies the state change (e.g., updates `InstrumentStateStore`) and returns a result.

The sequencer returns an `AdminResponse` with the assigned sequence number to the admin process immediately after logging — the admin process does not wait for matching-layer application.

### Rule AD-12 — Standby Consistency

Because sequenced admin commands are written to the sequencer log, the standby matching process applies them at the same sequence position as the primary. No separate admin replication channel is needed.

### Rule AD-13 — State Transition Validation

Admin commands that change instrument state are validated against the state machine (Feature 016):

| Current State | Valid Admin Transitions |
|--------------|----------------------|
| `CONTINUOUS` | HALT, SUSPEND, TRIGGER_AUCTION |
| `PRE_OPEN` | HALT, SUSPEND |
| `PRE_CLOSE` | HALT, SUSPEND |
| `INTRADAY_AUCTION` | HALT, SUSPEND |
| `HALTED` | RESUME, RESUME_AUCTION, SUSPEND; a resume goes to the state the schedule gives for the moment (Feature 016 Rule PH-9, T-0250): CONTINUOUS (RESUME_AUCTION: the auction) in the session, the closing auction call in the closing window, CLOSED outside trading hours |
| `SUSPENDED` | UNSUSPEND, as RESUME (Feature 016 Rule PH-10; the venue never sent it to HALTED) |
| `POST_CLOSE` | HALT, SUSPEND |
| `CLOSED` | (none — instrument is closed) |
| `OPENING_AUCTION` | SUSPEND (aborts uncrossing; unfilled orders remain in book) |
| `CLOSING_AUCTION` | SUSPEND (aborts uncrossing; unfilled orders remain in book) |

Invalid transitions return `AdminResponse` with `status=INVALID_STATE` and a descriptive payload.

### Rule AD-15 — Admin Port HA Fencing (Topology B/C)

In Topology B/C each target market process (sequencer, matching, session, market data) runs an `AdminCommandHandler` that listens on a dedicated admin port. A passive standby process must not execute state-changing admin commands.

**Fencing mechanism:**

- Each `AdminCommandHandler` checks the process's etcd lease (`LeaseFacade.isHeld()`) before executing any state-changing command (types 1–13 per Rule AD-9). Types 12 (`BLOCK_TARGET`) and 13 (`UNBLOCK_TARGET`) modify `KillSwitchRegistry` state in the session layer and must be fenced identically to types 10–11.
- If the lease is not held (process is passive), the handler returns `AdminResponse` with `status=5` (`NOT_LEADER`) immediately without applying the command.
- Read-only commands (types 14, 20–26) may be served by any process regardless of lease state.

**Admin process responsibility:**

The `market-admin` process must route state-changing commands only to the process whose admin transport host/port corresponds to the current primary (resolved via etcd service-discovery or operator config). If `NOT_LEADER` is received, `market-admin` logs a WARNING and returns an error to the operator.

**Acceptance criteria:** See AC-AD-29 and AC-AD-30.

### Rule AD-14 — Admin Command Logging

Every admin command (both state-changing and read-only) is logged as a structured log entry with:
- Timestamp (nanosecond precision)
- Operator identity: FIX CompID for FIX admin commands; authenticated username **and** source IP for REST commands
- Command type and parameters
- Response status
- Sequence number (for sequenced commands)

Admin command logs are written via the standard async log appender and are separate from the trade audit trail (Feature 028).

## Phase 7.1 deferral — REST/FIX admin end-to-end system tests

The matching-layer admin command path
([`AdminCommandProcessor`](../../../../market-matching/src/main/java/com/soliscode/market/matching/AdminCommandProcessor.java))
is implemented and unit-tested for HALT/RESUME/SUSPEND/UNSUSPEND/RESUME_AUCTION/
TRIGGER_INTRADAY_AUCTION (see `AdminCommandProcessorHaltResumeTest`), but
**no end-to-end driver in Topology A reaches it**:

- [`AdminConfiguration.sequencerAdminTransport`](../../../../market-app/src/main/java/com/soliscode/market/app/config/AdminConfiguration.java)
  is a no-op stub that returns `STATUS_OK` with `sequenceNumber=0` for
  every command. Commands routed to the sequencer (HALT, RESUME, SUSPEND,
  UNSUSPEND, RESUME_AUCTION, TRIGGER_INTRADAY_AUCTION) are silently dropped
  before reaching `AdminCommandProcessor`.
- `AdminConfiguration.matchingAdminTransport` is also a no-op stub, so
  `QUERY_INSTRUMENT_STATE` / `QUERY_INSTRUMENT_BOOK` / `QUERY_ALL_INSTRUMENTS`
  return empty payloads in Topology A.
- The Spring Boot `MarketApplication` is started with `webEnvironment=NONE`
  in `TopologyASystemTest`, so the `AdminRestController` endpoints are not
  reachable over HTTP at all.
- [`AdminFIXAcceptor`](../../../../market-admin/src/main/java/com/soliscode/market/admin/fix/AdminFIXAcceptor.java)
  is wired only by the standalone `AdminApplication` Spring Boot main class
  in `market-admin`, not by `MarketApplication`. There is no admin FIX port
  exposed by the in-process trading application.
- There is no REST authentication implemented at all on
  `AdminRestController` (no Spring Security, no `AdminCompIdValidator`
  equivalent for HTTP). AC-AD-31..36 cannot be exercised against the live
  controller.
- There is no runtime config reload mechanism in `market-app` — `MarketProperties`
  is bound once at startup and never refreshed.

The Phase 7.1 system tests `adminHaltInstrumentBlocksFurtherOrders`,
`adminResumeInstrumentRestoresOrderEntry`, `adminUnauthorizedCallerRejected`,
and `adminRuntimeConfigReloadAppliesNewLimits` are therefore **deferred** until
either (a) `sequencerAdminTransport` is wired to inject sequenced admin commands
into the live `MdSbeInstrumentRouter` queue (so `AdminCommandProcessor.onCommand` is
actually called), (b) the embedded web server is enabled in test profiles
together with a real auth filter, and (c) a runtime config reload mechanism
lands.

## Phase 7.1 production bug — `senderCompId` propagated as the acceptor's own CompID — **FIXED in Phase A.1**

[`MarketAcceptor.fromApp`](../../../../market-session/src/main/java/com/soliscode/market/session/MarketAcceptor.java)
previously called `sessionId.getSenderCompID()` and passed the result down
through `SessionHandler.onMessage(..., senderCompId)` →
[`PreTradeValidator.validate`](../../../../market-session/src/main/java/com/soliscode/market/session/PreTradeValidator.java)
step A-1. On the acceptor side of a QFJ session the SessionID's
`getSenderCompID()` returns **the server's own CompID** (e.g. `MARKET`),
not the connecting client's CompID, so an operator running
`SUSPEND_PARTICIPANT(sessionId=N)` ended up suspending the string
`"MARKET"` and blocking every client at once. A symmetric bug existed in
[`SessionAdminCommandHandler`](../../../../market-session/src/main/java/com/soliscode/market/session/SessionAdminCommandHandler.java),
which called `participantSuspensionRegistry.suspend(info.senderCompId())`
where `info.senderCompId()` is the acceptor's CompID per the
`ParticipantRegistry` CompID convention.

**Fix (Phase A.1 of `docs/implementation-gap-plan.md`).** `MarketAcceptor.fromApp`
now derives `participantCompId = sessionId.getTargetCompID()` (the client's
CompID on the acceptor side) and passes it to the validator. The three call
sites in `SessionAdminCommandHandler` (`handleSuspendParticipant`,
`handleUnsuspendParticipant`, `handleQueryParticipant`) now read
`info.targetCompId()`. The class-level CompID convention is documented on
`ParticipantRegistry`. Both
[`SessionAdminCommandHandlerSuspendParticipantTest`](../../../../market-session/src/test/java/com/soliscode/market/session/SessionAdminCommandHandlerSuspendParticipantTest.java)
and
[`AdminApiSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/AdminApiSystemTest.java)
were updated to use the production convention (`SENDER="MARKET"`,
participant CompID = `"CLIENT1"`); the system test now suspends `"CLIENT1"`
end-to-end over the FIX wire and a regression guard asserts the
acceptor's CompID is **never** suspended.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-AD-01 | FIX admin Logon with authorized CompID accepted | Integration |
| AC-AD-02 | FIX admin Logon with unauthorized CompID rejected | Integration |
| AC-AD-03 | REST halt instrument: returns OK with sequence number; instrument transitions to HALTED | Integration + Unit[^ad03] |
| AC-AD-04 | REST resume instrument: HALTED → CONTINUOUS transition | Integration + Unit[^ad04] |
| AC-AD-05 | REST resume via auction: HALTED → INTRADAY_AUCTION transition | Integration + Unit[^ad05] |
| AC-AD-06 | REST suspend instrument: transitions to SUSPENDED | Integration + Unit[^ad06] |
| AC-AD-07 | REST unsuspend: SUSPENDED → HALTED transition | Integration + Unit[^ad07] |
| AC-AD-08 | REST trigger intraday auction: CONTINUOUS → INTRADAY_AUCTION | Integration + Unit[^ad08] |
| AC-AD-09 | REST kill switch by session: all orders for session cancelled | Integration |
| AC-AD-10 | REST kill switch by firm: all orders for all sessions in firm cancelled | Integration |
| AC-AD-11 | REST kill switch by account: all orders for account cancelled | Integration |
| AC-AD-12 | REST suspend participant: participant's new orders rejected | Integration + Unit + System[^ad12] |
| AC-AD-13 | REST unsuspend participant: participant can submit orders again | Integration + Unit + System[^ad13] |
| AC-AD-14 | FIX SecurityStatusRequest halt: instrument halted; SecurityStatus response received | Integration |
| AC-AD-15 | FIX UserRequest kill switch: orders cancelled; UserResponse received | Integration |
| AC-AD-16 | Invalid state transition returns INVALID_STATE error | Unit |
| AC-AD-17 | Query instrument state returns correct current state | Integration |
| AC-AD-18 | Query session detail returns rate limit utilization and open order count | Integration |
| AC-AD-19 | Query system health returns status of all processes | Integration |
| AC-AD-20 | Sequenced admin command: primary and standby apply at same sequence position | Integration |
| AC-AD-21 | Admin command timeout when target process is unavailable | Integration |
| AC-AD-22 | Concurrent halt from FIX and REST: first succeeds, second returns INVALID_STATE | Integration |
| AC-AD-23 | Admin process crash and restart: no impact on trading processes | Integration |
| AC-AD-24 | All admin commands produce structured audit log entries | Unit |
| AC-AD-25 | Topology A: admin commands via direct method calls (no socket) | Unit |
| AC-AD-26 | Kill switch for unknown session returns NOT_FOUND | Unit |
| AC-AD-27 | Halt during auction uncrossing returns INVALID_STATE | Unit |
| AC-AD-28 | Admin transport SBE encoding/decoding round-trip | Unit |
| AC-AD-29 | Topology B/C: state-changing admin command sent to passive standby returns `status=NOT_LEADER` | Integration |
| AC-AD-30 | Topology B/C: read-only query sent to passive standby returns a valid response | Integration |
| AC-AD-31 | REST request without Authorization header returns HTTP 401 with WWW-Authenticate header | Unit |
| AC-AD-32 | REST request with incorrect password returns HTTP 401 | Unit |
| AC-AD-33 | REST request with correct bcrypt credentials returns HTTP 200 for a read-only endpoint | Integration |
| AC-AD-34 | Failed authentication attempt produces a structured audit log entry with source IP and timestamp | Unit |
| AC-AD-35 | Plain HTTP (non-TLS) connection to the REST port is rejected | Integration |
| AC-AD-36 | REST request with invalid credentials returns HTTP 401 and AdminResponse status=UNAUTHORIZED | Unit |
| AC-AD-37 | FIX command from CompID not in authorized-comp-ids produces BusinessMessageReject | Unit |
| AC-AD-38 | REST request with missing required field returns HTTP 400 and AdminResponse status=BAD_REQUEST | Unit |
| AC-AD-39 | Suspend already-suspended participant returns INVALID_STATE (non-idempotent, Rule AD-16) | Unit |
| AC-AD-40 | Kill switch re-trigger on already-blocked target returns OK (idempotent exception, Rule AD-16) | Unit |
| AC-AD-41 | Unblock non-blocked target returns OK (idempotent exception, Rule AD-16) | Unit |
| AC-AD-42 | Admin audit log entry captures authenticated REST username and source IP | Unit |
| AC-AD-43 | Admin command rate limit exceeded: REST returns HTTP 429; command not dispatched | Unit |
| AC-AD-44 | Kill switch command is exempt from admin rate limit | Unit |
| AC-AD-45 | Read-only queries are exempt from admin rate limit | Unit |

[^ad03]: Unit: `AdminCommandProcessorHaltResumeTest.shouldHaltSingleInstrumentWhenHaltInstrumentReceived`.
    The matching-layer processor is wired and unit-tested; the REST →
    sequencer admin transport bridge is the deferred piece (see Phase 7.1
    deferral note above).
[^ad04]: Unit: `AdminCommandProcessorHaltResumeTest.shouldResumeHaltedInstrumentWhenResumeInstrumentReceived`.
[^ad05]: Unit: `AdminCommandProcessorHaltResumeTest.shouldResumeViaAuctionWhenResumeInstrumentAuctionReceived`.
[^ad06]: Unit: `AdminCommandProcessorHaltResumeTest.shouldSuspendInstrumentWhenSuspendInstrumentReceived`.
[^ad07]: Unit: `AdminCommandProcessorHaltResumeTest.shouldUnsuspendInstrumentWhenUnsuspendInstrumentReceived`.
[^ad08]: Unit: `AdminCommandProcessorHaltResumeTest.shouldTriggerIntradayAuctionWhenTriggerIntradayAuctionReceived`.
[^ad12]: Unit: `SessionAdminCommandHandlerSuspendParticipantTest.should_suspendParticipant_when_sessionIdMatchesRegisteredCompId`,
    `should_returnNotFound_when_suspendingUnknownSession`,
    `should_returnOk_when_suspendingAlreadySuspendedParticipant`.
    System: `AdminApiSystemTest.suspendParticipantBlocksFurtherOrders` —
    drives `ParticipantSuspensionRegistry` directly and asserts
    `PreTradeValidator` step A-1 rejects new orders end-to-end over the FIX
    wire while still permitting cancels (see the Phase 7.1 production-bug
    note above for the senderCompId issue the test exposes).
[^ad13]: Unit: `SessionAdminCommandHandlerSuspendParticipantTest.should_unsuspendParticipant_when_sessionIdMatchesRegisteredCompId`,
    `should_returnNotFound_when_unsuspendingUnknownSession`.
    System: `AdminApiSystemTest.unsuspendParticipantRestoresOrderEntry`.

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.admin.fix.port` | integer | required | FIX admin acceptor port |
| `market.admin.fix.authorized-comp-ids` | list | required | Authorized admin FIX session CompIDs |
| `market.admin.rest.port` | integer | required | REST management HTTP port |
| `market.admin.rest.bind-address` | string | `127.0.0.1` | Bind address for REST port |
| `market.admin.rest.credentials-path` | file path | required | Path to bcrypt credentials file (one `username:$2b$...` entry per line) |
| `market.admin.command-rate-limit` | integer >= 1 | 20 | Maximum state-changing admin commands per second per connection (token bucket). Kill switch commands are exempt |
| `market.admin.transport.type` | `IN_PROCESS`, `SOCKET` | matches topology | Admin transport type |
| `market.admin.transport.timeout-ms` | integer >= 1 | `5000` | Command timeout |
| `market.admin.transport.session-host` | string | `localhost` | Session process admin listen address |
| `market.admin.transport.session-port` | integer | required (Topo B/C) | Session process admin listen port |
| `market.admin.transport.sequencer-host` | string | `localhost` | Sequencer process admin listen address |
| `market.admin.transport.sequencer-port` | integer | required (Topo B/C) | Sequencer process admin listen port |
| `market.admin.transport.matching-host` | string | `localhost` | Matching process admin listen address |
| `market.admin.transport.matching-port` | integer | required (Topo B/C) | Matching process admin listen port |
| `market.admin.transport.marketdata-host` | string | `localhost` | Market data process admin listen address |
| `market.admin.transport.marketdata-port` | integer | required (Topo B/C) | Market data process admin listen port |

### Rule AD-16 — Idempotency Policy

Admin commands follow a **non-idempotent-by-default** policy: commands that encounter the target already in the requested state return `INVALID_STATE` to prevent masking operator errors and to provide clear feedback in automation scripts.

**Per-command idempotency contracts:**

| Command | Already in requested state | Response | Rationale |
|---------|--------------------------|----------|-----------|
| `HALT_INSTRUMENT` | Already `HALTED` | `INVALID_STATE` | Non-idempotent; prevents masking double-halt |
| `RESUME_INSTRUMENT` | Already `CONTINUOUS` | `INVALID_STATE` | Non-idempotent |
| `RESUME_INSTRUMENT_AUCTION` | Already in `INTRADAY_AUCTION` | `INVALID_STATE` | Non-idempotent |
| `SUSPEND_INSTRUMENT` | Already `SUSPENDED` | `INVALID_STATE` | Non-idempotent |
| `UNSUSPEND_INSTRUMENT` | Already `HALTED` (unsuspend target) | `INVALID_STATE` | Non-idempotent |
| `TRIGGER_INTRADAY_AUCTION` | Already in `INTRADAY_AUCTION` | `INVALID_STATE` | Non-idempotent |
| `KILL_SWITCH_*` | Target already blocked, no resting orders | `OK` | **Exception: idempotent.** Re-triggering a kill switch is a valid defensive action; the block remains active and any new resting orders are cancelled. Returning an error would force operators to check block state before issuing a kill switch, which adds dangerous latency in an emergency |
| `UNBLOCK_TARGET` | Target not currently blocked | `OK` | **Exception: idempotent.** Unblocking a non-blocked target is a no-op. Returning an error would complicate bulk-unblock scripts that iterate over all scopes |
| `SUSPEND_PARTICIPANT` | Already suspended | `INVALID_STATE` | Non-idempotent |
| `UNSUSPEND_PARTICIPANT` | Not currently suspended | `INVALID_STATE` | Non-idempotent |

The two idempotent exceptions (kill switch and unblock) are justified by operational safety: kill switch must never be delayed by a precondition check, and unblock must support bulk operations.

### Rule AD-17 — Admin Command Rate Limiting

The admin process enforces a per-connection command rate limit to prevent a runaway automation script from flooding the sequencer with `AdminCommand` frames.

- Each admin connection (REST TCP connection or FIX admin session) is subject to a token-bucket rate limit of `market.admin.command-rate-limit` commands per second (default: 20).
- When the rate limit is exceeded, the command is rejected immediately without being dispatched: REST returns `HTTP 429 Too Many Requests`; FIX returns `BusinessMessageReject` (35=j, BusinessRejectReason=4, Text="Admin command rate limit exceeded").
- Read-only queries (command types 14, 20–26) are **exempt** from the rate limit. Only state-changing commands (types 1–13) are rate-limited.
- The kill switch (`KILL_SWITCH_*`) is **exempt** from the rate limit. In an emergency, the operator must never be throttled from issuing a kill switch.

The default of 20 commands/second is generous for human operators (who rarely exceed 1 command/second) while providing a ceiling that prevents accidental script loops from saturating the sequencer. Operators managing large-scale incidents (e.g., suspending many instruments) may need to increase this limit.

## Edge Cases

- Halt command for instrument already in HALTED state: Return `INVALID_STATE` (Rule AD-16).
- Kill switch for session with no open orders: Return OK — command is forwarded to sequencer; matching layer no-ops (Rule AD-16, idempotent exception).
- Kill switch re-triggered while target is already blocked: Return `OK` — any new resting orders are cancelled; block remains active (Rule AD-16, idempotent exception).
- Unblock a target that is not blocked: Return `OK` — no-op (Rule AD-16, idempotent exception).
- Suspend participant that is already suspended: Return `INVALID_STATE` (Rule AD-16).
- Unsuspend participant that is not suspended: Return `INVALID_STATE` (Rule AD-16).
- Kill switch for unknown firm/session/account: Return `NOT_FOUND`.
- Admin command while sequencer is unavailable: Return `TIMEOUT` after `timeout-ms`; operator must retry.
- Admin command during matching-layer failover: Sequencer accepts and logs the command; standby applies it after acquiring lease.
- Concurrent admin commands from FIX and REST for same instrument: Both are sequenced; first-to-arrive is applied; second may see `INVALID_STATE` if the first changed state.
- Admin process crash between `BLOCK_TARGET` and `KILL_SWITCH_*`: Target is blocked but resting orders not cancelled. See Feature 020, Rule KS-15 for recovery procedure.
- Admin process crash (general): No impact on trading; admin process is stateless and restarts cleanly.
- Halt command during active auction uncrossing (`OPENING_AUCTION`, `CLOSING_AUCTION`): Return `INVALID_STATE` — uncrossing must complete atomically. However, `SUSPEND` is permitted during uncrossing (Rule AD-13) — it aborts the uncross as a more severe operator intervention. Unfilled orders remain in the book; operator must resume via `SUSPENDED → HALTED → CONTINUOUS` or `→ INTRADAY_AUCTION`.
- Resume from SUSPENDED: Always transitions to HALTED (per Feature 016 Rule PH-10); operator must then resume to CONTINUOUS or auction.
- Trigger intraday auction when daily cap reached: Return `OK` — operator-triggered auctions bypass the daily cap (Feature 016 Rule PH-5).
- Query during matching-layer recovery: Matching process returns `AdminResponse` with `status=ERROR` and payload `"Recovery in progress"`.
- Malformed admin request (missing required field, invalid enum): Return `BAD_REQUEST` (Rule AD-10).

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [016 — Market Phases/Auctions](../016-market-phases-auctions/requirements.md) | State transition validation uses Feature 016 state machine |
| [020 — Kill Switch](../020-kill-switch/requirements.md) | Kill switch commands routed through admin API |
| [027 — Rate Limiting](../027-rate-limiting/requirements.md) | Session query includes rate limit utilization |
