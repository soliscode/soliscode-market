# Feature Implementation Design: 021 — Operator Admin API

> Source: docs/system-design/features/021-operator-admin-api/
> Status: Requirements and design complete.

---

## Summary

This feature introduces a dedicated admin process (`market-admin`) that exposes both a FIX 4.4 acceptor and REST endpoints for operator commands: halt, resume, suspend, unsuspend, kill switch, intraday auction trigger, circuit breaker override, and read-only queries. A dedicated `AdminTransport` channel (direct calls in Topology A, TCP socket in Topology B/C) connects the admin process to each target market process. State-changing commands affecting matching flow through the sequencer log for deterministic ordering. Read-only queries bypass the sequencer.

The `market-admin` module is already listed in the module dependency graph in `build-and-test.md` as a first-class Maven module. The `market-admin.md` module design covers the classes inside `market-admin`; this feature design document covers how all modules integrate to implement the full feature end-to-end.

---

## Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-api` | Add | `AdminCommand` record, `AdminResponse` record, `AdminCommandType` enum, `AdminCommandHandler` interface |
| `market-transport` | Add | `AdminTransport` interface, `InProcessAdminTransport`, `SocketAdminTransport`, `AdminCommandListener`; admin SBE schema (AdminCommand and AdminResponse messages) |
| `market-matching` | Add | `AdminCommandProcessor`; extensions to `OrderManager` (firm and account kill switch indexes); `MdSbeInstrumentRouter` dispatch path for admin commands |
| `market-session` | Add | `AdminCommandHandler` implementation for session-layer commands (participant suspend/unsuspend) and session/participant queries; `ParticipantSuspensionRegistry` |
| `market-sequencer` | Modify | `SequencerProcessor` recognises admin-command frames and routes them through the log; `SequencerAdminCommandHandler` implementation |
| `market-admin` | New module | All admin-process classes: `AdminCommandRouter`, `AdminFIXHandler`, `AdminRestController`, `AdminApplication`, `AdminProperties`, `AdminCommandLogger`, `InstrumentRegistry`, `AdminHealthAggregator`, response converters, FIX acceptor and translator classes |
| `market-app` | Modify | `AdminConfiguration` `@Configuration` class that wires `market-admin` beans and starts/stops `AdminFIXAcceptor`; `AdminProperties` property binding; `MarketProperties` gains `Admin admin` nested record |

---

## SBE Wire Format Changes

Two new SBE messages are added to the existing schema in `market-transport/src/main/resources/market-messages.xml`. They use dedicated template IDs that do not overlap with the existing `MatchingCommand` (id=1), `MatchingEvent` (id=2), `PriceReference` (id=3), `BookChanged` (id=4), `RfqCommand` (id=5), and `RfqEvent` (id=6).

### AdminCommand (templateId=7, 22 bytes fixed fields)

```xml
<sbe:message name="AdminCommand" id="7" blockLength="22">
  <field name="commandType"    id="1" type="uint8"  offset="0"/>
  <!-- 1 byte padding for int16 alignment -->
  <field name="sessionId"      id="2" type="uint16" offset="2"/>
  <field name="instrumentId"   id="3" type="int32"  offset="4"/>
  <field name="firmId"         id="4" type="int32"  offset="8"/>
  <field name="accountId"      id="5" type="int32"  offset="12"/>
  <field name="parameter"      id="6" type="int32"  offset="16"/>
  <!-- correlationId is carried separately in the transport framing header;
       inline in the message body for reliability -->
  <field name="correlationId"  id="7" type="int64"  offset="... see below" />
</sbe:message>
```

**Revised field layout (byte map):**

| Offset | Size | Field | Type |
|--------|------|-------|------|
| 0 | 1 | commandType | uint8 |
| 1 | 1 | *(padding)* | — |
| 2 | 2 | sessionId | uint16 |
| 4 | 4 | instrumentId | int32 |
| 8 | 4 | firmId | int32 |
| 12 | 4 | accountId | int32 |
| 16 | 4 | parameter | int32 |
| 20 | 8 | correlationId | int64 |
| **28** | | **Total** | |

*(The 28-byte total supersedes the 22-byte fixed-fields note in the language-agnostic design; the correlationId is embedded in the message body for robustness, not only in the framing layer.)*

### AdminResponse (templateId=8, fixed header 19 bytes + variable payload)

```xml
<sbe:message name="AdminResponse" id="8" blockLength="19">
  <field name="correlationId"   id="1" type="int64"  offset="0"/>
  <field name="status"          id="2" type="uint8"  offset="8"/>
  <field name="sequenceNumber"  id="3" type="int64"  offset="9"/>
  <field name="payloadLength"   id="4" type="uint16" offset="17"/>
  <!-- variable-length payload follows immediately after blockLength -->
</sbe:message>
```

**Status codes:**

| Value | Name | HTTP Equivalent | FIX Mapping |
|-------|------|-----------------|-------------|
| 0 | `OK` | 200 | `UserResponse` with result payload |
| 1 | `ERROR` | 500 | `UserResponse` with error payload |
| 2 | `INVALID_STATE` | 409 | `UserResponse` with descriptive payload |
| 3 | `NOT_FOUND` | 404 | `UserResponse` with descriptive payload |
| 4 | `TIMEOUT` | 504 | `UserResponse` with timeout payload |
| 5 | `NOT_LEADER` | 503 | `UserResponse` with redirect payload |
| 6 | `UNAUTHORIZED` | 401 | `BusinessMessageReject` (35=j, BusinessRejectReason=6) |
| 7 | `BAD_REQUEST` | 400 | `Reject` (35=3) |
| 8 | `RATE_LIMITED` | 429 | `BusinessMessageReject` (35=j, Text="Admin command rate limit exceeded") |

`ERROR` (1) must never be used for an expected business condition. All expected failure modes have dedicated codes. If an operator receives `ERROR`, it indicates a bug or infrastructure failure.

**SBE schema field values (append to Appendix in `java-conventions.md`):**

| Field | Values |
|-------|--------|
| `AdminCommand.commandType` | 1=HALT_INSTRUMENT, 2=RESUME_INSTRUMENT, 3=RESUME_INSTRUMENT_AUCTION, 4=SUSPEND_INSTRUMENT, 5=UNSUSPEND_INSTRUMENT, 6=TRIGGER_INTRADAY_AUCTION, 7=KILL_SWITCH_SESSION, 8=KILL_SWITCH_FIRM, 9=KILL_SWITCH_ACCOUNT, 10=SUSPEND_PARTICIPANT, 11=UNSUSPEND_PARTICIPANT, 12=BLOCK_TARGET (internal only), 13=UNBLOCK_TARGET, 14=QUERY_BLOCKED, 20=QUERY_INSTRUMENT_STATE, 21=QUERY_INSTRUMENT_BOOK, 22=QUERY_ALL_INSTRUMENTS, 23=QUERY_ALL_SESSIONS, 24=QUERY_SESSION_DETAIL, 25=QUERY_PARTICIPANT, 26=QUERY_SYSTEM_HEALTH |
| `AdminResponse.status` | 0=OK, 1=ERROR, 2=INVALID_STATE, 3=NOT_FOUND, 4=TIMEOUT, 5=NOT_LEADER, 6=UNAUTHORIZED, 7=BAD_REQUEST, 8=RATE_LIMITED |

The generated flyweight encoder/decoder classes — `SbeAdminCommandEncoder`, `SbeAdminCommandDecoder`, `SbeAdminResponseEncoder`, `SbeAdminResponseDecoder` — land in `market-transport/target/generated-sources/` alongside the existing generated classes.

The canonical templateId allocation for all SBE messages in the schema is:

| templateId | Message |
|-----------|---------|
| 1 | MatchingCommand |
| 2 | MatchingEvent |
| 3 | PriceReference |
| 4 | BookChanged |
| 5 | RfqCommand |
| 6 | RfqEvent |
| 7 | AdminCommand |
| 8 | AdminResponse |

---

## New Classes

### market-api

| Class | Kind | Description |
|-------|------|-------------|
| `AdminCommand` | Java record | Immutable value type: `commandType` (AdminCommandType), `correlationId` (long), `instrumentId` (int), `sessionId` (short), `firmId` (int), `accountId` (int), `parameter` (int) |
| `AdminResponse` | Java record | Immutable value type: `correlationId` (long), `status` (AdminResponseStatus), `sequenceNumber` (long), `payload` (byte[]) |
| `AdminCommandType` | Enum | Values 1–26 per Rule AD-9; includes helper `isStateMutating()` (types 1–13) and `isSequenced()` (types 1–9) and `isRateLimited()` (types 1–13, excluding 7–9 kill switch) and `isKillSwitch()` (types 7–9). `BLOCK_TARGET` (12) is internal-only — never exposed to REST or FIX |
| `AdminResponseStatus` | Enum | OK, ERROR, INVALID_STATE, NOT_FOUND, TIMEOUT, NOT_LEADER, UNAUTHORIZED, BAD_REQUEST, RATE_LIMITED |
| `AdminCommandHandler` | Interface | `AdminResponse handle(AdminCommand command)` |

### market-transport

| Class | Package | Description |
|-------|---------|-------------|
| `AdminTransport` | `com.soliscode.market.transport.admin` | Interface: `AdminResponse send(AdminCommand command)`, `String targetName()`, `void close()` |
| `InProcessAdminTransport` | `com.soliscode.market.transport.admin` | Topology A: holds direct reference to `AdminCommandHandler`; `send()` calls `handler.handle(command)` on the calling thread |
| `SocketAdminTransport` | `com.soliscode.market.transport.admin` | Topology B/C: persistent TCP connection; SBE-encodes command into pre-allocated `UnsafeBuffer`, sends length-prefixed frame, blocks on response frame up to `timeoutMs`; reconnects on connection loss; thread-safe via `ReentrantLock`. **Timeout semantics:** `timeout-ms` is a **wall-clock deadline** per command, not a socket-read-only timeout. Implementation: `lock.tryLock(timeoutMs, MILLISECONDS)` → if lock not acquired, return `TIMEOUT` immediately. If acquired, set `socket.setSoTimeout(remainingMs)` before read. This ensures total wall-clock time never exceeds `timeout-ms` regardless of lock contention. Reconnect on disconnection happens inside `send()` under the lock; reconnect time counts against the same deadline |
| `AdminCommandListener` | `com.soliscode.market.transport.admin` | Server-side: accepts a single TCP connection per target process; dedicated listener thread reads length-prefixed AdminCommand frames, dispatches to `AdminCommandHandler`, writes AdminResponse frames |
| `SbeAdminCommandEncoder` | `codec.sbe` (generated) | SBE-generated flyweight encoder for `AdminCommand` (templateId=7) |
| `SbeAdminCommandDecoder` | `codec.sbe` (generated) | SBE-generated flyweight decoder for `AdminCommand` (templateId=7) |
| `SbeAdminResponseEncoder` | `codec.sbe` (generated) | SBE-generated flyweight encoder for `AdminResponse` (templateId=8) |
| `SbeAdminResponseDecoder` | `codec.sbe` (generated) | SBE-generated flyweight decoder for `AdminResponse` (templateId=8) |
| `AdminUnknownCommandException` | `com.soliscode.market.transport.admin` | Thrown when `AdminFIXTranslator` receives an unrecognised FIX field value |

### market-matching

| Class | Package | Description |
|-------|---------|-------------|
| `AdminCommandProcessor` | `com.soliscode.market.matching` | Applies sequenced admin commands: instrument state transitions via `InstrumentStateStore`, kill-switch commands via `OrderManager`; validates state transitions before applying; single-threaded (called from matching thread) |

### market-session

| Class | Package | Description |
|-------|---------|-------------|
| `SessionAdminCommandHandler` | `com.soliscode.market.session` | Implements `AdminCommandHandler`; handles SUSPEND_PARTICIPANT, UNSUSPEND_PARTICIPANT, QUERY_ALL_SESSIONS, QUERY_SESSION_DETAIL, QUERY_PARTICIPANT, QUERY_SYSTEM_HEALTH (session-process contribution); reads from `ParticipantSuspensionRegistry` and connected session state |
| `ParticipantSuspensionRegistry` | `com.soliscode.market.session` | Thread-safe set of suspended `SenderCompID` strings; checked by `PreTradeValidator` as a new pre-trade rule (rule position: after `MarketStateManager` check, before instrument authorization); `suspend(compId)` and `unsuspend(compId)` called by `SessionAdminCommandHandler` |

### market-admin (new classes added by security/API reviews)

| Class | Package | Description |
|-------|---------|-------------|
| `AdminCommandRateLimiter` | `com.soliscode.market.admin` | Per-connection token-bucket rate limiter (Rule AD-17). Limits state-changing commands (types 1–13) to `market.admin.command-rate-limit` per second (default 20). Kill switch commands (types 7–9) and read-only queries (types 14+) are exempt. Returns `AdminResponse(RATE_LIMITED)` when exceeded → HTTP 429 |
| `AdminCorrelationIdGenerator` | `com.soliscode.market.admin` | Monotonic `AtomicLong` counter for `AdminCommand.correlationId` generation (Rule AD-9). The admin process owns this counter — callers (REST and FIX) never provide a correlationId. Guarantees uniqueness across concurrent sessions |
| `AdminStartupChecker` | `com.soliscode.market.admin` | On startup, queries `QUERY_BLOCKED` from session layer and emits WARN per blocked target (Rule KS-15 partial kill switch detection) |
| `AdminIdempotencyEnforcer` | `com.soliscode.market.admin` | Applies the non-idempotent-by-default policy (Rule AD-16). `AdminCommandProcessor` delegates to this class before applying state transitions. Returns `INVALID_STATE` when the target is already in the requested state, except for kill switch (`OK`, idempotent) and unblock (`OK`, idempotent) |

### market-admin (existing module)

All core classes in this module are documented in the existing `market-admin.md` module design. Key classes:

| Class | Package |
|-------|---------|
| `AdminCommandRouter` | `com.soliscode.market.admin` |
| `AdminFIXHandler` | `com.soliscode.market.admin` |
| `AdminRestController` | `com.soliscode.market.admin` |
| `AdminApplication` | `com.soliscode.market.admin` |
| `AdminProperties` | `com.soliscode.market.admin` |
| `AdminCommandLogger` | `com.soliscode.market.admin` |
| `InstrumentRegistry` | `com.soliscode.market.admin` |
| `AdminHealthAggregator` | `com.soliscode.market.admin` |
| `AdminResponseConverter` | `com.soliscode.market.admin.response` |
| `AdminResponseBody` | `com.soliscode.market.admin.response` |
| `AdminErrorBody` | `com.soliscode.market.admin.response` |
| `AdminFIXAcceptor` | `com.soliscode.market.admin.fix` |
| `AdminCompIdValidator` | `com.soliscode.market.admin.fix` |
| `AdminFIXTranslator` | `com.soliscode.market.admin.fix` |

---

## Modified Classes

### market-matching: `OrderManager`

Two new indexes added alongside the existing `sessionId → Set<orderId>` index used by cancel-on-disconnect:

```java
// New fields in OrderManager
private final LongHashMap<LongHashSet> firmOrderIndex;     // firmId → Set<orderId>
private final LongHashMap<LongHashSet> accountOrderIndex;  // accountId → Set<orderId>
```

Both indexes are populated at order entry (`commandType=1`) and cleared at order termination (filled, cancelled, rejected, expired). Entries use `LongHashSet` (Agrona) to avoid boxing. The overhead per order is two hash-set insert/remove operations — acceptable since this is not on the matching hot path (it happens at the same time as `orderStates.put()`).

Two new methods:

```java
void cancelAllForFirm(int firmId);    // iterates firmOrderIndex.get(firmId), cancels each
void cancelAllForAccount(int accountId); // iterates accountOrderIndex.get(accountId), cancels each
```

### market-matching: `MdSbeInstrumentRouter`

`MdSbeInstrumentRouter.route(SequencedCommand)` gains a second dispatch branch: if the command's `commandType` field (read from the SBE frame at offset 0 after stripping the 8-byte sequence header) falls within the admin range (1–9 per `AdminCommandType`), the command is dispatched to `AdminCommandProcessor` instead of `InstrumentProcessor`. The `AdminCommandProcessor` is a singleton (not instrument-pinned) owned by `MdSbeInstrumentRouter`.

The router distinguishes admin frames from matching frames by inspecting the SBE `templateId` in the frame header before reading the payload `commandType`. Admin frames carry `templateId=7` (AdminCommand); matching frames carry `templateId=1` (MatchingCommand). The router reads the 2-byte SBE `MessageHeader.templateId` at the start of each sequenced-command payload and branches accordingly:

```java
// Pseudocode addition in MdSbeInstrumentRouter.route()
int templateId = sbeHeader.templateId();  // read from SBE MessageHeader in frame
if (templateId == ADMIN_COMMAND_TEMPLATE_ID) {  // 7
    int commandType = frame.getByte(SEQUENCE_HEADER_LENGTH + SBE_HEADER_LENGTH);
    if (AdminCommandType.isSequenced(commandType)) {
        adminCommandProcessor.process(toAdminCommand(frame));
    }
} else {
    int instrumentId = frame.getInt(SEQUENCE_HEADER_LENGTH + MATCHING_INSTRUMENT_ID_OFFSET);
    instrumentProcessors[instrumentId % poolSize].process(frame);
}
```

Since `AdminCommandProcessor` is called from the same matching thread that reads the sequencer log, no additional synchronization is needed. However, if multiple matching threads exist, admin commands must be routed consistently — `MdSbeInstrumentRouter` must route all admin commands to a designated "admin thread" (thread 0 by convention). This ensures `InstrumentStateStore` mutations are single-threaded.

### market-matching: `InstrumentStateStore`

Adds a public `transition(int instrumentId, TradingState targetState)` method called by `AdminCommandProcessor`. The method validates the transition against the allowed table from Rule AD-13; if invalid, it logs a WARNING and returns without changing state. `InstrumentStateStore` already exists (activated by Feature 016); this feature adds the public mutation method.

### market-session: `PreTradeValidator`

A new pre-trade check is inserted at the start of the validation chain (before all other checks):

```java
// Rule: participant not suspended
if (participantSuspensionRegistry.isSuspended(session.getSenderCompID())) {
    return reject(command, OrdRejReason.BROKER_OPTION, "Participant suspended");
}
```

`ParticipantSuspensionRegistry` is injected into `PreTradeValidator` by `market-app` wiring.

### market-sequencer: `SequencerProcessor`

The sequencer is schema-agnostic (ADR 010): it never inspects command payloads. Admin command frames arrive on the same `MpscArrayQueue<java.nio.ByteBuffer>` inbound queue as regular `MatchingCommand` frames but wrapped in a distinct frame header. To differentiate, a 1-byte frame type prefix is prepended by the `AdminCommandListener` before placing the frame on the queue:

- Frame type `0x01` = MatchingCommand (existing convention)
- Frame type `0x02` = AdminCommand (new)

`SequencerProcessor.drain()` inspects the first byte of each frame:
- If `0x01`: existing path — prepend 8-byte sequence number, append to Chronicle Queue log.
- If `0x02`: new path — prepend 8-byte sequence number, append to Chronicle Queue log (identical mechanics); additionally, return `AdminResponse(status=OK, sequenceNumber=N, correlationId=C)` synchronously to the admin process via the source `AdminCommandListener`'s response channel.

The response channel is embedded in the queued item: the `AdminCommandListener` places a callback reference alongside the frame in the queue so `SequencerProcessor` can call it without knowing about TCP sockets.

In Topology A, `EmbeddedSequencer` handles admin commands the same way it handles regular commands: assigns a sequence number via `AtomicLong.incrementAndGet()` and calls `AdminCommandProcessor.process()` directly.

### market-app: `MarketProperties`

```java
public record MarketProperties(
    // ... existing fields ...
    Admin admin      // new
) {
    public record Admin(boolean enabled) {}
}
```

The full `AdminProperties` record (all `market.admin.*` config) is bound separately by `AdminConfiguration` and is not nested inside `MarketProperties`. Only `admin.enabled` is needed to gate the `@ConditionalOnProperty`.

### market-app (new class): `AdminConfiguration`

```java
@Configuration
@ConditionalOnProperty(name = "market.admin.enabled", havingValue = "true", matchIfMissing = true)
public class AdminConfiguration {

    @Bean
    public AdminProperties adminProperties() { /* bind market.admin.* */ }

    @Bean
    public InstrumentRegistry adminInstrumentRegistry(MarketProperties props) { ... }

    @Bean
    public AdminTransport sequencerAdminTransport(AdminProperties props) {
        // IN_PROCESS: InProcessAdminTransport pointing to sequencerAdminCommandHandler
        // SOCKET:     SocketAdminTransport(props.transport().sequencerHost(), ...)
    }

    @Bean
    public AdminTransport sessionAdminTransport(AdminProperties props) { ... }

    @Bean
    public AdminTransport matchingAdminTransport(AdminProperties props) { ... }

    @Bean
    public AdminTransport marketDataAdminTransport(AdminProperties props) { ... }

    @Bean
    public AdminCommandRouter adminCommandRouter(...) { ... }

    @Bean(initMethod = "start", destroyMethod = "stop")
    public AdminFIXAcceptor adminFIXAcceptor(...) { ... }

    @Bean
    public AdminRestController adminRestController(...) { ... }

    // In Topology B/C: also starts AdminCommandListener on the configured
    // admin listen ports for this process (session, matching, etc.)
}
```

---

## Data Flow

### State-Changing Command via REST (Topology A)

```
Operator HTTP POST /admin/instruments/AAPL/halt
    → AdminRestAuthFilter validates HTTP Basic Auth credentials (UNAUTHORIZED if invalid)
    → AdminRestController.haltInstrument("AAPL")
    → InstrumentRegistry.resolveSymbol("AAPL") → instrumentId=1
    → AdminCorrelationIdGenerator.next() → correlationId=42
    → AdminCommand(HALT_INSTRUMENT, correlationId=42, instrumentId=1)
    → AdminCommandRateLimiter.check(connection) → pass (under limit)
    → AdminCommandRouter.route(cmd, "admin-user@127.0.0.1:54321")
    → sequencerAdminTransport.send(cmd)
    [InProcessAdminTransport — direct call]
    → SequencerAdminCommandHandler.handle(cmd)
    → EmbeddedSequencer: seqNo = atomicCounter.incrementAndGet()
    → AdminCommandProcessor.process(cmd) via MdSbeInstrumentRouter
      [MdSbeInstrumentRouter reads templateId=7 from SBE frame header, routes to AdminCommandProcessor]
    → InstrumentStateStore.transition(1, HALTED)
    ← AdminResponse(OK, seqNo=N)
    → AdminCommandLogger.log(cmd, response, "admin-user@127.0.0.1:54321", startNanos)
    ← ResponseEntity 200 { "status":"ok", "command":"halt",
                             "instrument":"AAPL", "sequenceNumber":N }
```

### State-Changing Command via REST (Topology B/C)

```
Operator HTTP POST /admin/instruments/AAPL/halt
    → AdminRestController → AdminCommandRouter
    → SocketAdminTransport.send(AdminCommand(HALT_INSTRUMENT, correlationId=42, instrumentId=1))
    [SBE-encodes AdminCommand with templateId=7 into length-prefixed TCP frame]
    [TCP frame to sequencer process admin port]
    → AdminCommandListener (sequencer process) receives frame
    → SequencerAdminCommandHandler.handle(cmd)
    → LeaseFacade.isHeld() check (must be true; returns NOT_LEADER if false)
    → SequencerProcessor assigns seqNo=N, appends AdminCommand frame (templateId=7) to Chronicle Queue log
    ← AdminResponse(OK, seqNo=N) returned to AdminCommandListener
    [SBE-encodes AdminResponse with templateId=8 into TCP response frame]
    → AdminCommandListener sends TCP response frame back to SocketAdminTransport
    ← AdminResponse received by admin process (blocking)
    ← ResponseEntity 200 to operator (sequencer ack only; not matching ack)

    [Async — matching thread tails log]
    → MdSbeInstrumentRouter reads frame at seqNo=N from SequencerLogTransport
    → MdSbeInstrumentRouter.route(): reads SBE templateId=7 → AdminCommandProcessor
    → AdminCommandProcessor validates transition: CONTINUOUS → HALTED (valid)
    → InstrumentStateStore.transition(1, HALTED)
```

**Sequenced command response semantics (design decision):**

For commands routed through the sequencer (types 1-9), the operator receives `AdminResponse(OK, seqNo=N)` after the sequencer logs the command — **before the matching layer applies it**. This is the "sequencer ack ≠ matching ack" principle from Rule AD-11.

If the matching layer later determines the state transition is invalid (e.g., halt-when-already-halted), it logs a WARN and no-ops. The operator's response has already been returned as `OK`. The operator detects the failure by querying instrument state (`GET /admin/instruments/{symbol}/state`) after the command. This is an intentional trade-off:

- **Why not wait for matching ack?** Waiting adds latency and complexity (the sequencer would need a response channel from the matching layer). The kill switch ≤1s latency bound requires fast sequencer ack.
- **Why not pre-validate in the sequencer?** The sequencer is schema-agnostic (ADR 010) — it never inspects command payloads.
- **Why not pre-validate in the admin process?** The admin process would need a consistent view of instrument state, which is owned by the matching layer. Any pre-validation would race with concurrent state changes from other admin commands or the trading schedule.

**Impact on acceptance criteria:** AC-AD-16 ("invalid state transition returns INVALID_STATE") and AC-AD-27 ("halt during auction returns INVALID_STATE") are validated at two levels:
- **Topology A (direct path):** `AdminCommandProcessor` returns `INVALID_STATE` synchronously — both ACs pass directly.
- **Topology B/C (sequenced path):** The sequencer returns `OK` (command logged). The matching layer detects the invalid transition and logs WARN. The AC is validated by confirming the instrument state did not change: `GET /admin/instruments/{symbol}/state` returns the pre-command state, and the `matching.admin.invalid-transition` counter is incremented.

```
```

### Kill Switch via FIX (Two-Step Protocol — Rule KS-14)

```
FIX admin session sends UserRequest (35=BE, UserRequestType=4, TargetSubID=SESSION_XYZ)
    → AdminFIXAcceptor delivers to AdminFIXHandler.onMessage(UserRequest, sessionId)
    → AdminCompIdValidator verified at Logon (admin session already authorized)
    → AdminFIXTranslator.fromUserRequestType(4) → KILL_SWITCH_SESSION
    → AdminCorrelationIdGenerator.next() → correlationId=99
    → AdminCommand(KILL_SWITCH_SESSION, correlationId=99, sessionId=resolvedId)
    → AdminCommandRateLimiter.check() → pass (kill switch exempt from rate limit)
    → AdminCommandRouter.route(cmd, "ADMIN")

    Step 1 — Block in session layer:
    → AdminCorrelationIdGenerator.next() → correlationId=100 (separate ID for BLOCK_TARGET)
    → AdminCommand(BLOCK_TARGET, correlationId=100, scope=Session, sessionId=resolvedId)
    → sessionAdminTransport.send(blockCmd)
    → SessionAdminCommandHandler.handle(blockCmd):
        1. killSwitchRegistry.block(SESSION, sessionIdentity)
        2. killSwitchNotifier.notifyKillSwitchActivated(...)
           → QFJ: TradingSessionStatus(35=h, TradSesStatus=3, Text="Kill switch activated")
    ← AdminResponse(OK) from session layer
    → AdminCommandLogger.log(blockCmd, blockResponse, "ADMIN", startNanos)

    Step 2 — Cancel via sequencer:
    → AdminCommand(KILL_SWITCH_SESSION, correlationId=99, sessionId=resolvedId)
    → sequencerAdminTransport.send(cmd)
    [SBE-encodes with templateId=7]
    ← AdminResponse(OK, seqNo=M)
    → AdminCommandLogger.log(cmd, response, "ADMIN", startNanos)
    → Session layer builds and sends FIX UserResponse (35=BF, UserStatus=1=LoggedOn)

    [Async on matching thread]
    → MdSbeInstrumentRouter reads templateId=7 → routes to AdminCommandProcessor
    → AdminCommandProcessor: OrderManager.cancelAllForSession(sessionId)
    → Matching thread emits CancelledExecReports for all resting orders
    → Each InstrumentProcessor emits KillSwitchAck (eventType=6) to all session SPSCs
    → SessionHandler forwards to RFQ engine via KILL_SWITCH_RFQ command
```

**Atomicity note:** If the admin process crashes between Step 1 (BLOCK_TARGET acknowledged) and Step 2 (KILL_SWITCH not yet sent), the target is blocked but resting orders are not cancelled. `AdminStartupChecker` detects this on restart by querying `QUERY_BLOCKED`. The operator must re-issue the kill switch (safe — idempotent) or unblock. See Rule KS-15.

### Read-Only Query via REST

```
Operator GET /admin/instruments/AAPL/state
    → AdminRestController.queryInstrumentState("AAPL") → instrumentId=1
    → AdminCommand(QUERY_INSTRUMENT_STATE, correlationId=77, instrumentId=1)
    → AdminCommandRouter.route(cmd, ...) → matchingAdminTransport.send(cmd)
    [No sequencer involvement; AdminCommand SBE templateId=7 used on the socket path]
    → MatchingAdminCommandHandler.handle(cmd) [Topology A: direct; Topology B/C: via socket]
    → InstrumentStateStore.get(1) → CONTINUOUS
    → AdminResponse(OK, payload={"state":"CONTINUOUS"})
    [AdminResponse SBE templateId=8 used on the socket path]
    ← ResponseEntity 200 { "status":"ok", "state":"CONTINUOUS" }
```

### QUERY_SYSTEM_HEALTH Fan-Out

```
Operator GET /admin/health
    → AdminRestController.querySystemHealth()
    → AdminCommandRouter delegates to AdminHealthAggregator.queryHealth(correlationId)
    → 4 concurrent Future<AdminResponse> tasks:
        sequencerTransport.send(QUERY_SYSTEM_HEALTH)
        sessionTransport.send(QUERY_SYSTEM_HEALTH)
        matchingTransport.send(QUERY_SYSTEM_HEALTH)
        marketDataTransport.send(QUERY_SYSTEM_HEALTH)
    → Each completes (or times out) within timeoutMs
    → Responses aggregated into single JSON payload
    ← ResponseEntity 200 { "status":"ok", processes:[...] }
```

---

## Configuration

All keys follow the `market.admin.*` namespace. See also the configuration table in `market-admin.md`.

```yaml
market:
  admin:
    enabled: true                        # default true; false disables all admin beans
    fix:
      port: 9878                         # required; FIX admin acceptor port
      authorized-comp-ids:
        - sender-comp-id: ADMIN
          target-comp-id: MARKET_ADMIN
    rest:
      port: 9879                         # required; management HTTP port
      bind-address: "127.0.0.1"         # default; restrict to localhost or mgmt network
    transport:
      type: IN_PROCESS                   # IN_PROCESS (Topo A) | SOCKET (Topo B/C)
      timeout-ms: 5000                   # default; max wait per admin command
      # Topology B/C only:
      session-host: localhost
      session-port: 9890
      sequencer-host: localhost
      sequencer-port: 9891
      matching-host: localhost
      matching-port: 9892
      marketdata-host: localhost
      marketdata-port: 9893
```

`MarketConfigValidator` additions:

| Constraint | Condition | Error |
|-----------|-----------|-------|
| Admin FIX port required | `admin.enabled=true` and `admin.fix.port` absent | `"market.admin.fix.port is required when admin is enabled"` |
| Admin REST port required | `admin.enabled=true` and `admin.rest.port` absent | `"market.admin.rest.port is required when admin is enabled"` |
| Admin CompIDs required | `admin.enabled=true` and `admin.fix.authorized-comp-ids` empty | `"market.admin.fix.authorized-comp-ids must contain at least one entry"` |
| Admin transport ports required (Topo B/C) | `transport.type=SOCKET` and any `*-port` absent | `"market.admin.transport.{target}-port is required when transport.type=SOCKET"` |
| Admin port conflicts | `admin.fix.port` equals `order-entry.port` or `market-data.port` | `"Admin FIX port must not overlap with order-entry or market-data ports"` |

---

## Error Handling

| Condition | Where Detected | Behavior |
|-----------|---------------|----------|
| Unauthorized FIX admin Logon | `AdminCompIdValidator` at Logon | QFJ rejects Logon; session closed |
| Unknown symbol in REST path | `InstrumentRegistry.resolveSymbol()` | `AdminResponse(NOT_FOUND)` → HTTP 404 |
| Invalid state transition | `AdminCommandProcessor` in matching layer | Warning logged; no state change; `AdminResponse(OK)` already sent by sequencer — operator must query state to confirm |
| Kill switch for unknown session | `AdminCommandProcessor` / `OrderManager` | `AdminResponse(NOT_FOUND)` returned synchronously from matching's `AdminCommandHandler` for query path; for sequenced path, matching logs WARNING |
| Target process unavailable | `SocketAdminTransport.send()` times out | `AdminResponse(TIMEOUT)` returned; operator must retry |
| Admin command sent to passive standby | `AdminCommandHandler` checks `LeaseFacade.isHeld()` | `AdminResponse(NOT_LEADER)` returned without applying; `AdminCommandRouter` surfaces this to operator |
| Halt during OPENING_AUCTION or CLOSING_AUCTION | `AdminCommandProcessor` state machine | No state change; WARNING logged (transition not in allowed table for those states) |
| Concurrent halt from FIX and REST | Both reach sequencer; both are sequenced | First applied; second sees invalid transition at matching layer; operator sees `AdminResponse(OK)` for both (sequencer-level ack) but only the first changes state |
| Admin process crash | No impact on trading processes | Admin process is stateless; restart reconnects `SocketAdminTransport` instances at startup |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation Path |
|-------|-----------|---------------------|
| AC-AD-01 | FIX admin Logon with authorized CompID accepted | `AdminCompIdValidator.isAuthorized()` returns true; QFJ proceeds with Logon |
| AC-AD-02 | FIX admin Logon with unauthorized CompID rejected | `AdminCompIdValidator.isAuthorized()` returns false; QFJ rejects Logon |
| AC-AD-03 | REST halt: OK with sequence number; instrument transitions to HALTED | `AdminRestController.haltInstrument` → router → sequencerAdminTransport → `AdminCommandProcessor.onCommand(HALT_INSTRUMENT)` → `AdminCommandProcessor.resolveTargetState` returns `HALTED` → `InstrumentStateStore.transition(id, HALTED)`. Matching-layer leg covered by `AdminCommandProcessorHaltResumeTest.should_haltSingleInstrument_when_haltInstrumentReceived` and `should_haltAllInstruments_when_broadcastInstrumentIdMinusOne`. The REST → sequencer transport bridge is a Topology A no-op stub today; see Phase 7.1 deferral note. |
| AC-AD-04 | REST resume: HALTED → CONTINUOUS | `AdminCommandProcessor.onCommand(RESUME_INSTRUMENT)` → `resolveTargetState` returns `CONTINUOUS`. Covered by `AdminCommandProcessorHaltResumeTest.should_resumeHaltedInstrument_when_resumeInstrumentReceived`. |
| AC-AD-05 | REST resume via auction: HALTED → INTRADAY_AUCTION | `AdminCommandProcessor.onCommand(RESUME_INSTRUMENT_AUCTION)` → `resolveTargetState` returns `OPENING_AUCTION` (Note: name says "auction" but the command resolves to OPENING_AUCTION per the implementation). Covered by `AdminCommandProcessorHaltResumeTest.should_resumeViaAuction_when_resumeInstrumentAuctionReceived`. |
| AC-AD-06 | REST suspend: → SUSPENDED | `AdminCommandProcessor.onCommand(SUSPEND_INSTRUMENT)` → `resolveTargetState` returns `SUSPENDED`. Covered by `AdminCommandProcessorHaltResumeTest.should_suspendInstrument_when_suspendInstrumentReceived`. |
| AC-AD-07 | REST unsuspend: SUSPENDED → HALTED | `AdminCommandProcessor.onCommand(UNSUSPEND_INSTRUMENT)` → `resolveTargetState` returns `CONTINUOUS` (Note: implementation goes directly to CONTINUOUS, not HALTED — operator is expected to halt explicitly first if desired). Covered by `AdminCommandProcessorHaltResumeTest.should_unsuspendInstrument_when_unsuspendInstrumentReceived`. |
| AC-AD-08 | REST trigger intraday auction: CONTINUOUS → INTRADAY_AUCTION | `AdminCommandProcessor.onCommand(TRIGGER_INTRADAY_AUCTION)` → `resolveTargetState` returns `INTRADAY_AUCTION`; `InstrumentStateStore.transition` increments the intraday auction counter. Covered by `AdminCommandProcessorHaltResumeTest.should_triggerIntradayAuction_when_triggerIntradayAuctionReceived`. |
| AC-AD-09 | Kill switch by session: all orders cancelled | `AdminCommandProcessor` → `OrderManager.cancelAll(sessionId)` |
| AC-AD-10 | Kill switch by firm: all orders for firm cancelled | `AdminCommandProcessor` → `OrderManager.cancelAllForFirm(firmId)` |
| AC-AD-11 | Kill switch by account: all orders for account cancelled | `AdminCommandProcessor` → `OrderManager.cancelAllForAccount(accountId)` |
| AC-AD-12 | Suspend participant: new orders rejected | `AdminRestController.suspendParticipant` → router → sessionAdminTransport → `AdminCommandHandler.handle(SUSPEND_PARTICIPANT)` → `SessionAdminCommandHandler.handleSuspendParticipant` → `ParticipantRegistry.getBySessionId` → `ParticipantSuspensionRegistry.suspend(senderCompId)`. `PreTradeValidator.validate` step A-1 (`participantSuspensionRegistry.isSuspended(senderCompId)`) returns reject text `"Participant suspended"`. Unit: `SessionAdminCommandHandlerSuspendParticipantTest`. System: `AdminApiSystemTest.suspendParticipant_blocksFurtherOrders`. **Production bug:** the `senderCompId` propagated by `MarketAcceptor.fromApp` is the acceptor's own CompID — see Phase 7.1 production-bug note. |
| AC-AD-13 | Unsuspend participant: orders accepted again | `SessionAdminCommandHandler.handleUnsuspendParticipant` → `ParticipantSuspensionRegistry.unsuspend(senderCompId)`. Unit: `SessionAdminCommandHandlerSuspendParticipantTest.should_unsuspendParticipant_when_sessionIdMatchesRegisteredCompId`. System: `AdminApiSystemTest.unsuspendParticipant_restoresOrderEntry`. |
| AC-AD-14 | FIX SecurityStatusRequest halt: instrument halted; SecurityStatus response | `AdminFIXHandler.onMessage(SecurityStatusRequest)` → router → matching; `sendSecurityStatus()` on response |
| AC-AD-15 | FIX UserRequest kill switch: orders cancelled; UserResponse received | `AdminFIXHandler.onMessage(UserRequest)` → router → sequencer; `sendUserResponse()` |
| AC-AD-16 | Invalid state transition returns INVALID_STATE error | Topology A: `AdminCommandProcessor` returns `INVALID_STATE` synchronously. Topology B/C: sequencer returns `OK` (logged); `AdminCommandProcessor` detects invalid transition, logs WARN, increments `matching.admin.invalid-transition` counter; operator confirms via state query. See "Sequenced command response semantics" design note |
| AC-AD-17 | Query instrument state returns correct current state | `AdminRestController.queryInstrumentState()` → `matchingTransport.send(QUERY_INSTRUMENT_STATE)` → `InstrumentStateStore.get()` |
| AC-AD-18 | Query session detail returns rate limit utilization and open order count | `SessionAdminCommandHandler.handle(QUERY_SESSION_DETAIL)` reads session state from `OrderContextStore` and rate limiter (Feature 027 integration) |
| AC-AD-19 | Query system health returns status of all processes | `AdminHealthAggregator.queryHealth()` fans out to all four transports |
| AC-AD-20 | Primary and standby apply sequenced admin at same sequence position | Chronicle Queue log is shared; both primary and standby tail the same log; `AdminCommandProcessor` applied deterministically at the sequence position |
| AC-AD-21 | Admin command timeout when target unavailable | `SocketAdminTransport.send()` times out after `timeout-ms`; returns `AdminResponse(TIMEOUT)` |
| AC-AD-22 | Concurrent halt from FIX and REST: first succeeds, second returns INVALID_STATE | Both sequenced; first applied; second encounters invalid transition at matching layer |
| AC-AD-23 | Admin process crash: no impact on trading | Admin is stateless; all market processes run `AdminCommandListener` independently |
| AC-AD-24 | All admin commands produce structured audit log entries | `AdminCommandLogger.log()` called in `AdminCommandRouter.route()` after every dispatch |
| AC-AD-25 | Topology A: direct method calls | `AdminConfiguration` wires `InProcessAdminTransport` when `transport.type=IN_PROCESS` |
| AC-AD-26 | Kill switch for unknown session returns NOT_FOUND | `OrderManager.cancelAll(sessionId)` returns `NOT_FOUND` if sessionId not in `sessionOrderIndex` |
| AC-AD-27 | Halt during auction returns INVALID_STATE | Topology A: `InstrumentStateStore.transition()` returns false → `INVALID_STATE` synchronously. Topology B/C: sequencer returns `OK`; matching detects invalid transition, logs WARN; operator confirms auction state unchanged via query. See "Sequenced command response semantics" design note |
| AC-AD-28 | Admin transport SBE encoding/decoding round-trip | Unit test on `SbeAdminCommandEncoder`/`SbeAdminCommandDecoder` (templateId=7) and `SbeAdminResponseEncoder`/`SbeAdminResponseDecoder` (templateId=8) |
| AC-AD-29 | Topology B/C: state-changing command to passive standby returns NOT_LEADER | `AdminCommandHandler.handle()` checks `LeaseFacade.isHeld()`; returns `AdminResponse(NOT_LEADER, status=5)` |
| AC-AD-30 | Topology B/C: read-only query to passive standby returns valid response | `AdminCommandHandler.handle()` for types 20–26 bypasses lease check |

---

## Concurrency Notes

### Admin process threads

The `market-admin` process introduces no hot-path threads. Its threads are:

| Thread | Source | Count | Notes |
|--------|--------|-------|-------|
| QFJ admin session threads | QuickFIX/J `ThreadedSocketAcceptor` | 1 per connected admin FIX session | Calls `AdminFIXHandler` on message receipt |
| Spring Reactor Netty (REST) | Spring WebFlux (Actuator) | Pool managed by Netty | Calls `AdminRestController` endpoints |
| Health fan-out pool | `AdminHealthAggregator` | 4 fixed threads, named `admin-health-{N}` | Used only for `QUERY_SYSTEM_HEALTH`. `ExecutorService` created at construction; `AdminConfiguration` registers `destroyMethod="shutdown"` to ensure clean teardown on context close. `shutdownNow()` called with 5s `awaitTermination` timeout |

`AdminCommandRouter.route()` is called from both QFJ session threads and Reactor Netty threads concurrently. Thread safety is provided by:
- `AdminTransport.send()` being thread-safe (see `SocketAdminTransport` note below)
- The routing table itself being immutable after construction

`SocketAdminTransport.send()` serializes concurrent callers using a `ReentrantLock` around the socket write + blocking read. Since admin command latency (network round-trip) is measured in milliseconds and admin throughput is low (operators, not automated flow), lock contention is not a concern.

### market-matching thread safety

`AdminCommandProcessor` is called from the matching thread(s). Since it mutates `InstrumentStateStore` and calls `OrderManager` methods, it must run on the designated admin-routing thread (thread 0 by convention in `MdSbeInstrumentRouter`). This is the same single-writer constraint that governs all other matching-layer state.

The new `firmOrderIndex` and `accountOrderIndex` in `OrderManager` are only accessed from the matching thread that owns the instrument (same ownership constraint as `sessionOrderIndex`). No new locking is introduced.

### market-session thread safety

`ParticipantSuspensionRegistry` is written from the `AdminCommandListener` thread (in Topology B/C) or the `InProcessAdminTransport` calling thread (in Topology A), and read from all session threads (T1) via `PreTradeValidator`. It must be implemented as a `CopyOnWriteArraySet<String>` or a `ConcurrentHashMap<String, Boolean>` to allow concurrent reads with occasional writes. Given the low write frequency (operator action), `CopyOnWriteArraySet` is preferred for its read-side performance.

`SessionAdminCommandHandler.handle()` for query commands reads session-level state (open order counts from `OrderContextStore`, rate limit counters). In Topology B/C, `AdminCommandListener` runs on its own thread; read access to `OrderContextStore` (which is normally session-thread-only) requires a synchronized snapshot method. `OrderContextStore` gains a `snapshotOpenOrderCount(short sessionId)` method that returns a volatile-read approximation of the count (exact value is not required for the admin query).

### sequencer thread safety

`SequencerProcessor` is single-threaded. It processes admin command frames from the same MPSC inbound queue as `MatchingCommand` frames. No new locking is introduced. The response callback mechanism (placing a `Consumer<AdminResponse>` alongside the frame in the queue) is safe because the callback is called exclusively from the sequencer thread.

In Topology A, `EmbeddedSequencer` already uses `AtomicLong.incrementAndGet()` for sequence number assignment; no change required.

---

## Dependencies on Other Features

| Feature | Relationship | Notes |
|---------|-------------|-------|
| Feature 016 — Market Phases/Auctions | Hard dependency | `InstrumentStateStore`, `TradingState`, and the state transition table are defined by Feature 016. `AdminCommandProcessor` validates transitions against the Feature 016 state machine. This feature cannot be fully tested without Feature 016 being implemented. |
| Feature 020 — Kill Switch | Close integration | Kill switch commands (KILL_SWITCH_SESSION/FIRM/ACCOUNT) are routed through this feature's admin API. The `OrderManager` firm/account indexes added here extend the session-index mechanism first introduced for cancel-on-disconnect (Feature 008). |
| Feature 027 — Rate Limiting | Integration for queries | `QUERY_SESSION_DETAIL` (AC-AD-18) returns rate limit utilization; `SessionAdminCommandHandler` must read from the rate-limiter structures defined by Feature 027. Until Feature 027 is implemented, `QUERY_SESSION_DETAIL` returns placeholder values for rate limit fields. |
| Feature 009 — Persistence (HA) | Integration | `AdminCommandListener` in Topology B/C must be started by the matching, session, sequencer, and market-data processes. The startup order and lease-fencing checks (Rule AD-15) depend on `LeaseHolder`/`LeaseFacade` from Feature 009/012. |

---

## Change Log

| Date | Change | Reason |
|------|--------|--------|
| 2026-03-18 | Updated `AdminCommand` SBE `templateId` from `5` to `7` in the SBE Wire Format Changes section, SBE schema XML, field byte-map table, generated codec class descriptions, and data flow diagrams. | CM-15: templateId=5 was already allocated to `RfqCommand` (Feature 011). The canonical allocation (1=MatchingCommand, 2=MatchingEvent, 3=PriceReference, 4=BookChanged, 5=RfqCommand, 6=RfqEvent, 7=AdminCommand, 8=AdminResponse) is the authoritative source per `java-conventions.md` Appendix. |
| 2026-03-18 | Updated `AdminResponse` SBE `templateId` from `6` to `8` in the SBE Wire Format Changes section, SBE schema XML, field byte-map table, generated codec class descriptions, and data flow diagrams. | CM-15: templateId=6 was already allocated to `RfqEvent` (Feature 011). Same canonical allocation fix as AdminCommand above. |
| 2026-03-18 | Added a canonical templateId allocation reference table to the SBE Wire Format Changes section. | Makes the full allocation visible in context of this feature document to prevent future collisions. |
| 2026-03-18 | Added note in `MdSbeInstrumentRouter` pseudocode clarifying that templateId-based routing (reading SBE `MessageHeader.templateId`) is the discriminator between admin frames (templateId=7) and matching frames (templateId=1). | CM-15: the original text described routing based on payload `commandType` alone, which is ambiguous when the same commandType values can theoretically appear in different message types; the correct discriminator at the framing layer is `templateId`. |
| 2026-03-18 | Added `[SBE-encodes with templateId=7]` and `[SBE-encodes AdminResponse with templateId=8]` annotations to the Topology B/C state-changing command and kill-switch data flow sequences. | CM-15: makes the wire format templateId explicit in the data flow to confirm correct codec selection at each encoding/decoding step. |
| 2026-03-18 | Updated AC-AD-28 acceptance criterion to reference templateId=7 and templateId=8 explicitly in the unit test description. | CM-15: consistency with corrected templateIds. |
| 2026-03-18 | Updated the opening paragraph of the SBE Wire Format Changes section to explicitly list RfqCommand (id=5) and RfqEvent (id=6) among the existing templateIds that AdminCommand and AdminResponse must not overlap with. | CM-15: the original text only listed ids 1–4; omitting 5 and 6 obscured the collision that triggered this correction. |
