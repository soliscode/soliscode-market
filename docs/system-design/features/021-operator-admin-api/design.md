# Feature 021 — Operator Admin API: Design

## Summary

The Operator Admin API is a dedicated process (`market-admin`) that provides FIX 4.4 and REST interfaces for operators to control and monitor the running market. It communicates with market processes via a dedicated `AdminTransport` — direct method calls in Topology A, TCP sockets in Topology B/C. State-changing commands that affect matching flow through the sequencer for deterministic ordering; read-only queries go directly to the target process.

## Scope

**In scope:**
- Dedicated admin process with FIX acceptor and REST endpoints
- Admin transport (SBE-encoded request/response over TCP socket or in-process)
- State-changing commands routed through sequencer for ordering guarantees
- Read-only queries routed directly to target processes
- FIX admin sessions with authorized CompIDs
- Structured audit logging of all admin commands

**Out of scope:**
- REST authentication (network-level restriction only for v1)
- CLI tool (future version)
- Dynamic reconfiguration of non-state-machine config
- WebSocket / streaming subscriptions

## Derivation Notes

| Question | Answer | Rationale |
|----------|--------|-----------|
| Admin process vs. embedded | Dedicated `market-admin` process | Needs to reach all market processes; embedding in one process creates asymmetric coupling |
| Inter-process channel | Dedicated `AdminTransport` (TCP socket in B/C, direct calls in A) | Follows existing transport pattern; no new dependencies; request/response over TCP is simple |
| FIX vs. REST vs. both | Both on separate ports | FIX for operators with FIX tooling; REST for scripts, dashboards, and future CLI |
| Ordering of state-changing commands | Through sequencer | Guarantees deterministic ordering relative to order flow; primary and standby divergence is impossible |
| Sequencer ack vs. matching ack | Sequencer ack (command logged, sequence number assigned) | Waiting for matching-layer application adds latency and complexity; operators can query state to confirm |
| FIX message types | Standard where available, vendor-defined UserRequest/UserResponse for the rest | Recognizable for standard operations; flexible for custom operations |
| Authentication | FIX: CompID-based with admin-only CompIDs. REST: out of scope (bind to restricted interface) | FIX auth reuses existing QFJ mechanism; REST auth deferred to avoid premature design |
| CLI | Future version (thin REST wrapper) | REST endpoints provide the same functionality; CLI is a convenience |

## Implementation Approach

### Process Architecture

```mermaid
graph TD
    subgraph adminProcess["Admin Process (market-admin)"]
        FIXACC["FIX Admin Acceptor\n(dedicated port)"]
        REST["REST Controller\n(Actuator management port)"]
        ROUTER["AdminCommandRouter"]
        ATCLIENT["AdminTransport Client\n(per target process)"]
    end

    subgraph sessionProcess["Session Layer Process"]
        ATSERVER_S["AdminCommandHandler"]
        PTVAL["PreTradeValidator\n(participant state)"]
    end

    subgraph seqProcess["Sequencer Process"]
        ATSERVER_SEQ["AdminCommandHandler"]
        SEQPROC["SequencerProcessor"]
        CMDLOG["Command Log"]
    end

    subgraph matchProcess["Matching Layer Process"]
        ATSERVER_M["AdminCommandHandler"]
        ADMINPROC["AdminCommandProcessor"]
        ISS["InstrumentStateStore"]
    end

    subgraph mdProcess["Market Data Process"]
        ATSERVER_MD["AdminCommandHandler"]
    end

    OP["Operator"] -->|"FIX 4.4"| FIXACC
    OP -->|"HTTP REST"| REST
    FIXACC --> ROUTER
    REST --> ROUTER

    ROUTER -->|"state-changing\n(session)"| ATCLIENT
    ROUTER -->|"state-changing\n(matching)"| ATCLIENT
    ROUTER -->|"read-only"| ATCLIENT

    ATCLIENT -->|"AdminTransport"| ATSERVER_S
    ATCLIENT -->|"AdminTransport"| ATSERVER_SEQ
    ATCLIENT -->|"AdminTransport"| ATSERVER_M
    ATCLIENT -->|"AdminTransport"| ATSERVER_MD

    ATSERVER_SEQ --> SEQPROC
    SEQPROC --> CMDLOG
    CMDLOG -->|"SequencerLogTransport"| ADMINPROC
    ADMINPROC --> ISS
```

### Admin Transport

#### AdminTransport Interface

```
interface AdminTransport:
    send(AdminCommand command) -> AdminResponse
    // Blocks until response received or timeout
```

#### Topology A — In-Process

`InProcessAdminTransport` holds direct references to each `AdminCommandHandler`. The `send()` method calls the handler directly on the calling thread.

#### Topology B/C — Socket

`SocketAdminTransport` maintains a persistent TCP connection to each target process's admin listen port. Protocol:

1. Admin process sends SBE-encoded `AdminCommand` frame (length-prefixed)
2. Target process receives, executes, returns SBE-encoded `AdminResponse` frame
3. Admin process reads response (blocking with timeout)

Each target process runs an `AdminCommandListener` thread that accepts one admin connection, reads commands, dispatches to `AdminCommandHandler`, and writes responses. Only one admin connection is accepted per target process (the admin process is the sole client).

#### Connection Lifecycle

| Event | Action |
|-------|--------|
| Admin process startup | Connect to all target processes; retry with backoff if unavailable |
| Target process unavailable | `send()` returns `AdminResponse(status=TIMEOUT)` |
| Connection lost | Automatic reconnect with backoff on next `send()` |
| Admin process shutdown | Close all connections |

### Command Router

`AdminCommandRouter` determines the target process for each command based on command type:

```
route(AdminCommand cmd) -> AdminTransport:
    switch cmd.commandType:
        // Sequenced commands → sequencer
        case HALT_INSTRUMENT, RESUME_INSTRUMENT, RESUME_INSTRUMENT_AUCTION,
             SUSPEND_INSTRUMENT, UNSUSPEND_INSTRUMENT, TRIGGER_INTRADAY_AUCTION,
             KILL_SWITCH_SESSION, KILL_SWITCH_FIRM, KILL_SWITCH_ACCOUNT:
            return sequencerTransport

        // Session-layer commands → session
        case SUSPEND_PARTICIPANT, UNSUSPEND_PARTICIPANT,
             BLOCK_TARGET, UNBLOCK_TARGET, QUERY_BLOCKED:
            return sessionTransport

        // Queries → target process
        case QUERY_INSTRUMENT_STATE, QUERY_INSTRUMENT_BOOK, QUERY_ALL_INSTRUMENTS:
            return matchingTransport
        case QUERY_ALL_SESSIONS, QUERY_SESSION_DETAIL, QUERY_PARTICIPANT:
            return sessionTransport
        case QUERY_SYSTEM_HEALTH:
            return ALL  // fan out to all processes, aggregate responses
```

#### System Health Fan-Out

`QUERY_SYSTEM_HEALTH` is sent to all target processes in parallel. `AdminCommandRouter` aggregates the responses into a single `AdminResponse` with a JSON payload containing each process's status.

### Sequencer Integration

#### AdminCommand in the Sequencer Log

When the sequencer receives an `AdminCommand` (command types 1–9), it:

1. Wraps it as a `SequencedCommand` with a sequence number
2. Appends to the Chronicle Queue log
3. Returns `AdminResponse(status=OK, sequenceNumber=N)` to the admin process

The `SequencedCommand` carries a flag distinguishing admin commands from regular `MatchingCommand` entries. The sequencer does not inspect or validate the admin command content — it is opaque, consistent with the sequencer's schema-agnostic design (ADR 010).

#### Matching-Layer Processing

`MdSbeInstrumentRouter` inspects each `SequencedCommand`:
- If it is a regular `MatchingCommand` → dispatch to `InstrumentProcessor` (existing path)
- If it is an `AdminCommand` → dispatch to `AdminCommandProcessor`

`AdminCommandProcessor` applies the command:

| Command | Action |
|---------|--------|
| `HALT_INSTRUMENT` | `InstrumentStateStore.transition(instrumentId, HALTED)` |
| `RESUME_INSTRUMENT` | `InstrumentStateStore.transition(instrumentId, CONTINUOUS)` |
| `RESUME_INSTRUMENT_AUCTION` | `InstrumentStateStore.transition(instrumentId, INTRADAY_AUCTION)` |
| `SUSPEND_INSTRUMENT` | `InstrumentStateStore.transition(instrumentId, SUSPENDED)` |
| `UNSUSPEND_INSTRUMENT` | `InstrumentStateStore.transition(instrumentId, HALTED)` (per Feature 016 PH-10) |
| `TRIGGER_INTRADAY_AUCTION` | `InstrumentStateStore.transition(instrumentId, INTRADAY_AUCTION)` |
| `KILL_SWITCH_SESSION` | `OrderManager.cancelAll(sessionId)` |
| `KILL_SWITCH_FIRM` | `OrderManager.cancelAllForFirm(firmId)` |
| `KILL_SWITCH_ACCOUNT` | `OrderManager.cancelAllForAccount(accountId)` |

State transitions are validated against the state machine (Feature 016). Invalid transitions produce no state change; the matching layer logs a warning. Since the admin process already received an `OK` from the sequencer (the command was logged), validation failures at the matching layer are surfaced only via logs and metrics — the operator can query instrument state to confirm.

#### Kill Switch Extensions

`OrderManager` needs two new indexes for firm-level and account-level kill switch:

- `firmId → [orderId]` — populated from `MatchingCommand.accountId` → `FirmRegistry` lookup
- `accountId → [orderId]` — populated from `MatchingCommand.accountId`

These indexes add a small per-order overhead at insert/remove time. The indexes are maintained alongside the existing `sessionId → [orderId]` index used by cancel-on-disconnect.

### FIX Admin Session Handler

`AdminFIXHandler` extends QuickFIX/J's `MessageCracker` to handle admin-specific message types:

```
class AdminFIXHandler:
    onMessage(SecurityStatusRequest msg, SessionID id):
        symbol = msg.getSymbol()
        tradingStatus = msg.getSecurityTradingStatus()
        adminCmd = translateToAdminCommand(tradingStatus, symbol)
        response = router.route(adminCmd)
        sendSecurityStatus(id, symbol, response)

    onMessage(UserRequest msg, SessionID id):
        requestType = msg.getUserRequestType()
        adminCmd = translateUserRequest(requestType, msg)
        response = router.route(adminCmd)
        sendUserResponse(id, response)
```

### REST Controller

`AdminRestController` is a Spring `@RestController` in `market-admin`:

```
@RestController
@RequestMapping("/admin")
class AdminRestController:

    @PostMapping("/instruments/{symbol}/halt")
    ResponseEntity halt(@PathVariable symbol):
        instrumentId = instrumentRegistry.resolve(symbol)
        cmd = AdminCommand(HALT_INSTRUMENT, instrumentId)
        response = router.route(cmd)
        return toResponseEntity(response)

    @GetMapping("/instruments/{symbol}/state")
    ResponseEntity queryState(@PathVariable symbol):
        instrumentId = instrumentRegistry.resolve(symbol)
        cmd = AdminCommand(QUERY_INSTRUMENT_STATE, instrumentId)
        response = router.route(cmd)
        return toResponseEntity(response)

    // ... remaining endpoints follow same pattern
```

All endpoints follow the same pattern: translate HTTP request to `AdminCommand`, route, translate `AdminResponse` to JSON response.

## Data Flow

```mermaid
sequenceDiagram
    participant OP as Operator
    participant ADMIN as Admin Process
    participant SEQ as Sequencer
    participant ML as Matching Layer

    OP->>ADMIN: REST POST /admin/instruments/AAPL/halt
    ADMIN->>SEQ: AdminCommand(HALT_INSTRUMENT, instrumentId=1)
    Note over SEQ: assign seq# N, append to log
    SEQ-->>ADMIN: AdminResponse(OK, sequenceNumber=N)
    ADMIN-->>OP: JSON {"status":"ok", "sequenceNumber":12345}
    Note over ML: process seq# N
    ML->>ML: InstrumentStateStore.transition(1, HALTED)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Invalid state transition | AdminResponse(INVALID_STATE) with descriptive payload | Matching layer validates against Feature 016 state machine |
| Command already in target state (non-idempotent) | AdminResponse(INVALID_STATE) | Prevents masking operator errors (Rule AD-16) |
| Kill switch re-trigger or unblock when not blocked | AdminResponse(OK) | Idempotent exceptions (Rule AD-16) |
| Unknown instrument/session | AdminResponse(NOT_FOUND) | Prevents operator errors |
| Target process unavailable | AdminResponse(TIMEOUT) after timeout-ms | Operator must retry |
| Command sent to passive standby | AdminResponse(NOT_LEADER) | Operator must route to primary (Rule AD-15) |
| Invalid credentials or unauthorized CompID | AdminResponse(UNAUTHORIZED) | Distinct from internal errors; operator can diagnose auth issues |
| Malformed request (missing field, invalid enum) | AdminResponse(BAD_REQUEST) | Distinct from business-logic errors |
| Admin process crash | No impact on trading processes | Admin is stateless; see Rule KS-15 for partial kill switch recovery |
| Halt during auction uncrossing | AdminResponse(INVALID_STATE) | Uncrossing must complete atomically |
| Recovery in progress | AdminResponse(ERROR) with payload "Recovery in progress" | Operator must wait for recovery to complete |

## Open Questions

None

## Module Structure

| Module | Contents |
|--------|----------|
| `market-api` | `AdminCommand`, `AdminResponse` record types; `AdminCommandType` enum |
| `market-transport` | `AdminTransport` interface; `SocketAdminTransport`; SBE schema for admin messages |
| `market-matching` | `AdminCommandProcessor` (applies state changes and kill switch commands) |
| `market-session` | `AdminCommandHandler` for session-layer commands (participant suspend/unsuspend, session queries) |
| `market-admin` | New module: `AdminFIXHandler`, `AdminRestController`, `AdminCommandRouter`, Spring Boot entry point |

`market-admin` depends on `market-api` and `market-transport`. It does not depend on `market-session`, `market-matching`, or any other business-logic module — consistent with the layer isolation laws.

## Class Summary

| Class | Module | Description |
|-------|--------|-------------|
| `AdminCommand` | `market-api` | Immutable record: commandType, correlationId, instrumentId, sessionId, firmId, accountId, parameter |
| `AdminResponse` | `market-api` | Immutable record: correlationId, status, sequenceNumber, payload |
| `AdminCommandType` | `market-api` | Enum of all admin command types (1–26) |
| `AdminTransport` | `market-transport` | Interface: `send(AdminCommand) -> AdminResponse` |
| `InProcessAdminTransport` | `market-transport` | Topology A implementation: direct method calls |
| `SocketAdminTransport` | `market-transport` | Topology B/C implementation: TCP socket with SBE encoding |
| `AdminCommandListener` | `market-transport` | Server-side socket listener; one per target process |
| `AdminCommandRouter` | `market-admin` | Routes commands to the correct target process |
| `AdminFIXHandler` | `market-admin` | QuickFIX/J message handler for FIX admin sessions |
| `AdminRestController` | `market-admin` | Spring REST controller for HTTP endpoints |
| `AdminCommandProcessor` | `market-matching` | Applies sequenced admin commands (state transitions, kill switch) |
| `AdminCommandHandler` | `market-session` | Handles session-layer admin commands and queries |

## Deployment

### Topology A

`market-admin` components are embedded in `market-app`. `InProcessAdminTransport` routes directly to handlers. The FIX admin port and REST port are served by the same process.

### Topology B/C

`market-admin` runs as a separate process. Each target process (session, sequencer, matching, market data) starts an `AdminCommandListener` on its configured admin port. The admin process connects to all of them at startup.

```mermaid
graph LR
    ADMIN["market-admin\n(FIX + REST)"]
    SESSION["Session Process\n(admin port)"]
    SEQ["Sequencer Process\n(admin port)"]
    MATCH["Matching Process\n(admin port)"]
    MD["Market Data Process\n(admin port)"]

    ADMIN -->|"AdminTransport"| SESSION
    ADMIN -->|"AdminTransport"| SEQ
    ADMIN -->|"AdminTransport"| MATCH
    ADMIN -->|"AdminTransport"| MD
```

## Acceptance Criteria

All acceptance criteria are defined in [requirements.md](requirements.md) (AC-AD-01 through AC-AD-30).
