# Feature 021 — Operator Admin API: Requirements

> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Depends on: Feature 016 (market phases/auctions), Feature 020 (kill switch), Feature 027 (rate limiting).

---

## Overview

The Operator Admin API is a dedicated process (`market-admin`) that provides two interfaces — FIX 4.4 admin sessions and REST endpoints — for operators to control and monitor the running market. The admin process communicates with market processes (session, sequencer, matching, market data, audit) via a dedicated `AdminTransport` channel.

State-changing commands that affect matching are routed through the sequencer for ordering guarantees. Read-only queries go directly to the target process.

---

## Process Architecture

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
| Topology C (multi-machine) | TCP socket |

`AdminCommand` and `AdminResponse` messages are SBE-encoded using admin-specific schemas defined in `market-transport`.

Each target process (session, sequencer, matching, market data) runs an `AdminCommandHandler` that listens on a configured admin port, receives `AdminCommand` messages, executes them, and returns `AdminResponse` messages. The admin transport is request/response: the admin process sends a command and blocks (with a configurable timeout) until it receives a response.

### Rule AD-3 — Command Routing

| Command type | Route | Rationale |
|-------------|-------|-----------|
| State-changing (affects matching) | Admin → Sequencer → Matching (via sequencer log) | Guarantees deterministic ordering relative to order flow; primary and standby apply at the same sequence position |
| State-changing (session layer only) | Admin → Session | Participant suspension, rate limit changes apply immediately in the session layer |
| Read-only queries | Admin → Target process directly | No ordering requirement; immediate response |

State-changing commands routed through the sequencer are assigned a sequence number like any other command. The admin process receives a response only after the command has been sequenced (not after it has been applied by matching — the sequencer acknowledgement is sufficient).

---

## FIX Admin Interface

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
| Query session info | `UserRequest` (35=BE), `UserRequestType=7` (vendor: QuerySession) | `UserResponse` (35=BF) |

Vendor-defined `SecurityTradingStatus` and `UserRequestType` values are documented in the admin API specification and assigned values above 20 to avoid conflict with standard FIX values.

---

## REST Interface

### Rule AD-7 — REST Endpoints

All REST endpoints are served on the management HTTP port (`market.admin.rest.port`). Responses are JSON.

#### State-Changing Endpoints

| Method | Path | Description | Routed via |
|--------|------|-------------|-----------|
| `POST` | `/admin/instruments/{symbol}/halt` | Halt instrument | Sequencer |
| `POST` | `/admin/instruments/{symbol}/resume` | Resume to CONTINUOUS | Sequencer |
| `POST` | `/admin/instruments/{symbol}/resume-auction` | Resume via intraday auction | Sequencer |
| `POST` | `/admin/instruments/{symbol}/suspend` | Suspend instrument | Sequencer |
| `POST` | `/admin/instruments/{symbol}/unsuspend` | Unsuspend instrument | Sequencer |
| `POST` | `/admin/instruments/{symbol}/trigger-auction` | Trigger intraday auction | Sequencer |
| `POST` | `/admin/kill-switch/session/{compId}` | Cancel all orders for session | Sequencer |
| `POST` | `/admin/kill-switch/firm/{firmId}` | Cancel all orders for firm | Sequencer |
| `POST` | `/admin/kill-switch/account/{accountId}` | Cancel all orders for account | Sequencer |
| `POST` | `/admin/participants/{compId}/suspend` | Suspend participant | Session |
| `POST` | `/admin/participants/{compId}/unsuspend` | Unsuspend participant | Session |

#### Read-Only Endpoints

| Method | Path | Description | Target |
|--------|------|-------------|--------|
| `GET` | `/admin/instruments/{symbol}/state` | Current trading state | Matching |
| `GET` | `/admin/instruments/{symbol}/book` | Resting order count, top-of-book | Matching |
| `GET` | `/admin/instruments` | All instruments with current states | Matching |
| `GET` | `/admin/sessions` | All connected sessions with status | Session |
| `GET` | `/admin/sessions/{compId}` | Session detail (rate limit, open orders, OTR) | Session |
| `GET` | `/admin/participants/{compId}` | Participant state (suspended, authorized symbols) | Session |
| `GET` | `/admin/health` | All process statuses, sequencer lag, standby lag | All |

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

Authentication is out of scope for v1. The management HTTP port should be bound to a restricted network interface (localhost or management network) via `market.admin.rest.bind-address`.

---

## Admin Command and Response

### Rule AD-9 — AdminCommand Message

`AdminCommand` is an SBE-encoded message sent from the admin process to a target market process.

| Field | Type | Description |
|-------|------|-------------|
| `commandType` | uint8 | Operation to perform (see enum below) |
| `correlationId` | int64 | Unique ID for request/response matching |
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
| `status` | uint8 | 0=OK, 1=ERROR, 2=INVALID_STATE, 3=NOT_FOUND, 4=TIMEOUT |
| `sequenceNumber` | int64 | Sequence number assigned (for sequenced commands; 0 otherwise) |
| `payloadLength` | uint16 | Length of variable-length payload |
| `payload` | bytes | Command-specific response data (JSON-encoded for queries) |

---

## Sequenced Admin Commands

### Rule AD-11 — Sequencer Integration

State-changing commands that affect matching are forwarded by the admin process to the sequencer via `AdminTransport`. The sequencer wraps the `AdminCommand` in a `SequencedCommand` (assigning it a sequence number) and appends it to the log, just like any `MatchingCommand`.

The matching layer's `MdSbeInstrumentRouter` inspects the command type: if it is an admin command (type 1–9), it dispatches to `AdminCommandProcessor` instead of `InstrumentProcessor`. `AdminCommandProcessor` applies the state change (e.g., updates `InstrumentStateStore`) and returns a result.

The sequencer returns an `AdminResponse` with the assigned sequence number to the admin process immediately after logging — the admin process does not wait for matching-layer application.

### Rule AD-12 — Standby Consistency

Because sequenced admin commands are written to the sequencer log, the standby matching process applies them at the same sequence position as the primary. No separate admin replication channel is needed.

---

## Admin Command Validation

### Rule AD-13 — State Transition Validation

Admin commands that change instrument state are validated against the state machine (Feature 016):

| Current State | Valid Admin Transitions |
|--------------|----------------------|
| `CONTINUOUS` | HALT, SUSPEND, TRIGGER_AUCTION |
| `PRE_OPEN` | HALT, SUSPEND |
| `PRE_CLOSE` | HALT, SUSPEND |
| `INTRADAY_AUCTION` | HALT, SUSPEND |
| `HALTED` | RESUME (→ CONTINUOUS), RESUME_AUCTION (→ INTRADAY_AUCTION), SUSPEND |
| `SUSPENDED` | UNSUSPEND (→ HALTED) |
| `POST_CLOSE` | HALT, SUSPEND |
| `CLOSED` | (none — instrument is closed) |
| `OPENING_AUCTION` | (none — uncrossing in progress) |
| `CLOSING_AUCTION` | (none — uncrossing in progress) |

Invalid transitions return `AdminResponse` with `status=INVALID_STATE` and a descriptive payload.

---

## Audit Trail

### Rule AD-14 — Admin Command Logging

Every admin command (both state-changing and read-only) is logged as a structured log entry with:
- Timestamp (nanosecond precision)
- Operator identity (FIX CompID or REST source address)
- Command type and parameters
- Response status
- Sequence number (for sequenced commands)

Admin command logs are written via the standard async log appender and are separate from the trade audit trail (Feature 028).

---

## Configuration

| Config Key | Type | Default | Description |
|-----------|------|---------|-------------|
| `market.admin.fix.port` | integer | required | FIX admin acceptor port |
| `market.admin.fix.authorized-comp-ids` | list | required | Authorized admin FIX session CompIDs |
| `market.admin.rest.port` | integer | required | REST management HTTP port |
| `market.admin.rest.bind-address` | string | `127.0.0.1` | Bind address for REST port |
| `market.admin.transport.type` | `IN_PROCESS`, `SOCKET` | matches topology | Admin transport type |
| `market.admin.transport.timeout-ms` | integer ≥ 1 | `5000` | Command timeout |
| `market.admin.transport.session-host` | string | `localhost` | Session process admin listen address |
| `market.admin.transport.session-port` | integer | required (Topo B/C) | Session process admin listen port |
| `market.admin.transport.sequencer-host` | string | `localhost` | Sequencer process admin listen address |
| `market.admin.transport.sequencer-port` | integer | required (Topo B/C) | Sequencer process admin listen port |
| `market.admin.transport.matching-host` | string | `localhost` | Matching process admin listen address |
| `market.admin.transport.matching-port` | integer | required (Topo B/C) | Matching process admin listen port |
| `market.admin.transport.marketdata-host` | string | `localhost` | Market data process admin listen address |
| `market.admin.transport.marketdata-port` | integer | required (Topo B/C) | Market data process admin listen port |

---

## Out of Scope

- REST authentication (network-level restriction only for v1)
- CLI tool (`market-admin-cli` — future version, thin wrapper over REST)
- Dynamic reconfiguration of rate limits or instrument parameters at runtime (read-only queries only for non-state-machine config)
- WebSocket or streaming subscriptions for state change notifications

---

## Edge Cases

| Case | Resolution |
|------|------------|
| Halt command for instrument already in HALTED state | Return `INVALID_STATE` — idempotent halts are not supported to avoid masking operator errors |
| Kill switch for session with no open orders | Return OK — command is forwarded to sequencer; matching layer no-ops |
| Kill switch for unknown firm/session/account | Return `NOT_FOUND` |
| Admin command while sequencer is unavailable | Return `TIMEOUT` after `timeout-ms`; operator must retry |
| Admin command during matching-layer failover | Sequencer accepts and logs the command; standby applies it after acquiring lease |
| Concurrent admin commands from FIX and REST for same instrument | Both are sequenced; first-to-arrive is applied; second may see `INVALID_STATE` if the first changed state |
| Admin process crash | No impact on trading; admin process is stateless and restarts cleanly |
| Halt command during active auction uncrossing | Return `INVALID_STATE` — uncrossing must complete first |
| Resume from SUSPENDED | Always transitions to HALTED (per Feature 016 Rule PH-9); operator must then resume to CONTINUOUS or auction |
| Trigger intraday auction when daily cap reached | Return `OK` — operator-triggered auctions bypass the daily cap (Feature 016 Rule PH-4) |
| Query during matching-layer recovery | Matching process returns a response indicating recovery is in progress |

---

## Acceptance Criteria

| ID | Test Description | Type |
|----|-----------------|------|
| AC-AD-01 | FIX admin Logon with authorized CompID accepted | Integration |
| AC-AD-02 | FIX admin Logon with unauthorized CompID rejected | Integration |
| AC-AD-03 | REST halt instrument: returns OK with sequence number; instrument transitions to HALTED | Integration |
| AC-AD-04 | REST resume instrument: HALTED → CONTINUOUS transition | Integration |
| AC-AD-05 | REST resume via auction: HALTED → INTRADAY_AUCTION transition | Integration |
| AC-AD-06 | REST suspend instrument: transitions to SUSPENDED | Integration |
| AC-AD-07 | REST unsuspend: SUSPENDED → HALTED transition | Integration |
| AC-AD-08 | REST trigger intraday auction: CONTINUOUS → INTRADAY_AUCTION | Integration |
| AC-AD-09 | REST kill switch by session: all orders for session cancelled | Integration |
| AC-AD-10 | REST kill switch by firm: all orders for all sessions in firm cancelled | Integration |
| AC-AD-11 | REST kill switch by account: all orders for account cancelled | Integration |
| AC-AD-12 | REST suspend participant: participant's new orders rejected | Integration |
| AC-AD-13 | REST unsuspend participant: participant can submit orders again | Integration |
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
