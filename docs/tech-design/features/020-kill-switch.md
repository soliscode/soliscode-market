# Feature Implementation Design: 020 — Kill Switch

> Source: docs/system-design/features/020-kill-switch/
> Status: Requirements and design complete.

---

## Summary

The kill switch allows an operator to instantly cancel all resting CLOB orders (and in-flight RFQ sessions) for a target session, firm, or account, and to block new order entry from that target. It is triggered via the Operator Admin API (Feature 021) using a two-step protocol: the session layer is blocked first (direct `BLOCK_TARGET` admin command), then the cancellation command is routed through the sequencer to the matching layer. This ordering guarantees no new orders from the target slip into the book after the kill switch is issued.

Three kill switch scopes are supported: session-level, firm-level, and account-level. Blocking is tracked in a new `KillSwitchRegistry` in `market-session`. Kill switch commands are distinct `MatchingCommand` types (`commandType` values 6, 7, 8) so that the audit trail clearly distinguishes them from disconnect-triggered `CancelAll` (value 4) and from `StateTransition` commands (value 5, Feature 016). The session layer is extended with a new step 0 in `PreTradeValidator`. The matching layer is extended with two new secondary indexes in `OrderManager` (`firmId → [orderId]`, `accountId → [orderId]`) to support firm-level and account-level bulk cancellation efficiently.

When an `InstrumentProcessor` completes a kill switch mass cancel, it emits a `KillSwitchAck` event (`eventType=5 (KillSwitchAck)` to forward an RFQ cancellation signal to the RFQ engine.

---

## Affected Modules

| Module | Change Type | Summary |
|--------|-------------|---------|
| `market-api` | Modified | `CommandType` enum: add `KILL_SWITCH_SESSION` (6), `KILL_SWITCH_FIRM` (7), `KILL_SWITCH_ACCOUNT` (8) |
| `market-api` | Modified | `AdminCommandType` enum: add `BLOCK_TARGET` (12), `UNBLOCK_TARGET` (13), `QUERY_BLOCKED` (14) |
| `market-api` | Modified | `EventType` enum: add `KILL_SWITCH_ACK` (5) |
| `market-session` | New classes | `KillSwitchRegistry`, `KillSwitchNotifier` |
| `market-session` | Modified | `PreTradeValidator` — new step 0; constructor change |
| `market-session` | Modified | `AdminCommandHandler` — handle `BLOCK_TARGET`, `UNBLOCK_TARGET`, `QUERY_BLOCKED` |
| `market-session` | Modified | `MarketAcceptor` — inject `KillSwitchRegistry` |
| `market-session` | Modified | `SessionHandler` — handle `eventType=5 (KillSwitchAck)) to forward RFQ cancellation |
| `market-matching` | Modified | `OrderManager` — add `firmIndex` and `accountIndex`; new cancellation methods |
| `market-matching` | Modified | `InstrumentProcessor` — emit `KillSwitchAck` event after CLOB mass cancel |
| `market-matching` | Modified | `MdSbeInstrumentRouter` — broadcast kill switch commands to all processors |
| `market-matching` | Modified | `OrderState` — add `firmId` and `accountId` fields |
| `market-admin` | Modified | `AdminRestController` — add unblock endpoints and `GET /admin/kill-switch/blocked` |
| `market-admin` | Modified | `AdminCommandRouter` — route `BLOCK_TARGET`, `UNBLOCK_TARGET`, `QUERY_BLOCKED` to session |
| `market-admin` | Modified | `AdminFIXTranslator` — add `UserRequestType` mappings 8–13 |
| `market-rfq` | Modified | `RfqEngine` / `RfqRegistry` — handle RFQ cancellation forwarded from session layer via `KillSwitchAck` |

No new module dependencies are introduced. All changes stay within the layer boundaries defined by the constitution. `market-session` and `market-matching` remain annotation-free.

---

## SBE Wire Format Changes

### MatchingCommand `commandType` Extension

Three new `commandType` values are added to the existing `MatchingCommand` SBE schema (templateId=1, 72 bytes). The schema blockLength stays at 72 bytes; the three new command types reuse existing fields and padding.

| commandType value | Name | Fields used |
|-------------------|------|-------------|
| 6 | `KILL_SWITCH_SESSION` | `sessionId` (offset 1, uint16) |
| 7 | `KILL_SWITCH_FIRM` | `firmId` (offset 21, int32) |
| 8 | `KILL_SWITCH_ACCOUNT` | `accountId` (offset 17, int32) |

All other fields are set to zero. The schema `id="1"` and `blockLength="72"` are unchanged. Version bump is not required because the new command types use only pre-existing fields.

**Updated enum wire value table (`MatchingCommand.commandType`):**

| Value | Name |
|-------|------|
| 1 | NewOrder |
| 2 | Cancel |
| 3 | CancelReplace |
| 4 | CancelAll |
| 5 | StateTransition |
| 6 | KillSwitchSession |
| 7 | KillSwitchFirm |
| 8 | KillSwitchAccount |

### MatchingEvent `eventType` Extension — KillSwitchAck

A new `eventType` value is added to the existing `MatchingEvent` SBE schema (templateId=2, 52 bytes). When an `InstrumentProcessor` finishes processing a kill switch command and completes the mass cancel for its instrument partition, it emits a `KillSwitchAck` event back to the session layer.

| eventType value | Name | Description |
|-----------------|------|-------------|
| 4 | `KILL_SWITCH_ACK` | Signals completion of mass cancel for one instrument partition. Carries the kill switch scope and target identifier so the session layer can forward the RFQ cancellation signal. Also carries the count of cancelled orders and the command sequence number for audit/correlation. |

**KillSwitchAck field encoding (within the existing 52-byte `MatchingEvent` layout):**

| Field | Offset | Type | Kill switch meaning |
|-------|--------|------|---------------------|
| `eventType` | 0 | uint8 | 5 = KillSwitchAck |
| `orderId` | 1 | int64 | Target identifier cast to int64: sessionId (scope=Session), firmId (scope=Firm), or accountId (scope=Account) |
| `execType` | 9 | uint8 | Scope discriminator: 0=Session, 1=Firm, 2=Account |
| `fillQuantity` | 18 | int64 | Count of CLOB orders cancelled by this processor for this instrument partition |
| `eventSeqNo` | 42 | int64 | Sequence number of the originating `KILL_SWITCH_*` command (for audit correlation) |
| `fillPrice`, `leavesQuantity`, `cumulativeQuantity` | 10, 26, 34 | int64 | Zero (unused) |

This reuses the existing 52-byte `MatchingEvent` layout without any schema size change.

**Broadcasting semantics:** `InstrumentProcessor` broadcasts the `KillSwitchAck` event to **all** session SPSC queues (not only the affected session's queue) because a firm-level or account-level kill switch may span multiple sessions. Each `SessionHandler` inspects the scope and target identifier to determine whether it has relevant RFQ sessions; it discards the event if none are affected.

`KillSwitchAck` events are synthetic — they are not journaled to the matching event log and carry `eventSeqNo` equal to the originating command's sequence number (not a new event log sequence). `DuplicateEventFilter` must pass all events with an `eventSeqNo` that is not strictly greater than `lastSeen`; since `KillSwitchAck.eventSeqNo` is a command sequence number (a different namespace from the event log), the filter must treat `KillSwitchAck` events as always-deliver. The simplest implementation: check `eventType` first; if `eventType == KILL_SWITCH_ACK`, deliver unconditionally without updating `lastSeen`.

### AdminCommand SBE Extension

Three new `AdminCommandType` values are added to the `AdminCommand` SBE schema in `market-transport`. These commands target the session layer directly and are never routed through the sequencer.

| Value | Name | Route | Fields used |
|-------|------|-------|-------------|
| 12 | `BLOCK_TARGET` | Session (direct) | `sessionId` (uint16), `firmId` (int32), `accountId` (int32); scope encoded in `parameter` (int32): 0=Session, 1=Firm, 2=Account |
| 13 | `UNBLOCK_TARGET` | Session (direct) | Same as `BLOCK_TARGET` |
| 14 | `QUERY_BLOCKED` | Session (direct) | No fields; response payload contains JSON-encoded block list |

The existing `AdminCommand` fixed-field layout (22 bytes total) accommodates all three new commands without schema size changes.

---

## New Classes

### `AdminStartupChecker` (`market-admin`)

**Package:** `com.soliscode.market.admin`

On admin process startup, queries the session layer's blocked-targets list (`QUERY_BLOCKED`) and emits a WARN-level log entry for each blocked target, alerting the operator to verify whether the corresponding kill switch completed (Rule KS-15). This detects partial kill switch execution caused by an admin process crash between `BLOCK_TARGET` and `KILL_SWITCH_*`.

```java
public final class AdminStartupChecker {

    private final AdminTransport sessionTransport;

    public void check() {
        AdminCommand query = AdminCommand.of(QUERY_BLOCKED);
        AdminResponse response = sessionTransport.send(query);
        if (response.status() == OK) {
            BlockedTargets targets = parsePayload(response.payload());
            for (var session : targets.sessions()) {
                LOG.warn("Target session:{} is blocked — verify kill switch completed or re-issue/unblock", session);
            }
            for (var firm : targets.firms()) {
                LOG.warn("Target firm:{} is blocked — verify kill switch completed or re-issue/unblock", firm);
            }
            for (var account : targets.accounts()) {
                LOG.warn("Target account:{} is blocked — verify kill switch completed or re-issue/unblock", account);
            }
        }
    }
}
```

`AdminStartupChecker.check()` is called by `AdminConfiguration` as an `@PostConstruct` or `SmartInitializingSingleton` callback after all admin transport beans are connected.

### `KillSwitchRegistry` (`market-session`)

**Package:** `com.soliscode.market.session`
**Thread safety:** `ConcurrentHashMap.newKeySet()` for all three sets; safe for concurrent reads from multiple session threads and writes from the `AdminCommandHandler` thread.

Holds the in-memory set of blocked sessions, firms, and accounts. Initialized empty on every process start. Emits an unconditional WARN at construction.

```java
public final class KillSwitchRegistry {

    // Thread-safe sets backed by ConcurrentHashMap
    private final Set<SessionIdentity> blockedSessions  = ConcurrentHashMap.newKeySet();
    private final Set<Integer>         blockedFirms      = ConcurrentHashMap.newKeySet();
    private final Set<Integer>         blockedAccounts   = ConcurrentHashMap.newKeySet();

    // Micrometer gauges registered at construction
    private final MeterRegistry meterRegistry;

    public KillSwitchRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        registerGauges();
        LOG.warn("KillSwitchRegistry initialized empty — any kill switch blocks active before "
               + "this restart are no longer in effect. Re-issue via POST /admin/kill-switch/{scope}/{id} "
               + "if blocking is still required.");
    }

    public void block(KillSwitchScope scope, SessionIdentity sessionId, int firmId, int accountId) { ... }
    public void unblock(KillSwitchScope scope, SessionIdentity sessionId, int firmId, int accountId) { ... }
    public BlockResult isBlocked(SessionIdentity sessionId, int firmId, int accountId) { ... }
    public BlockedTargets queryBlocked() { ... }

    public int blockedSessionCount()  { return blockedSessions.size(); }
    public int blockedFirmCount()     { return blockedFirms.size(); }
    public int blockedAccountCount()  { return blockedAccounts.size(); }
}
```

`SessionIdentity` is a small value record `(String senderCompId, String targetCompId)` used as the session-level key, consistent with `PendingCancelAllRegistry` which also keys on the FIX CompID pair rather than the numeric `sessionId`.

`BlockResult` is a sealed interface with two implementations: `NotBlocked` and `Blocked(String scope)`. The `scope` string is used in the rejection message text.

`BlockedTargets` is an immutable snapshot record carrying three lists (for `QUERY_BLOCKED` response).

**Micrometer gauges (registered at construction):**

| Metric | Type | Description |
|--------|------|-------------|
| `kill-switch.blocked.sessions` | Gauge | Current count of blocked sessions |
| `kill-switch.blocked.firms` | Gauge | Current count of blocked firms |
| `kill-switch.blocked.accounts` | Gauge | Current count of blocked accounts |

### `KillSwitchNotifier` (`market-session`)

**Package:** `com.soliscode.market.session`

Encapsulates the FIX `TradingSessionStatus` (35=h) construction and send logic for kill switch activation and unblock notifications. This separation keeps `AdminCommandHandler` free of QFJ message construction.

```java
public final class KillSwitchNotifier {

    public void notifyKillSwitchActivated(
            SessionIdentity target,
            KillSwitchScope scope,
            String scopeLabel,
            quickfix.SessionID fixSessionId) { ... }
    // Sends TradingSessionStatus: TradSesStatus=3, Text="Kill switch activated — order entry blocked for {scopeLabel}"

    public void notifyKillSwitchReleased(
            SessionIdentity target,
            KillSwitchScope scope,
            String scopeLabel,
            quickfix.SessionID fixSessionId) { ... }
    // Sends TradingSessionStatus: TradSesStatus=17, Text="Kill switch released — order entry resumed for {scopeLabel}"
}
```

`KillSwitchNotifier` is constructed by `market-app` and injected into `AdminCommandHandler`.

---

## Modified Classes

### `CommandType` enum (`market-api`)

Add three new values with updated wire codes to avoid collision with `StateTransition` (5):

```java
KILL_SWITCH_SESSION(6),
KILL_SWITCH_FIRM(7),
KILL_SWITCH_ACCOUNT(8);
```

These extend the existing `1=NewOrder … 5=StateTransition` sequence. `MdSbeInstrumentRouter.route()` must be updated to fan out `KILL_SWITCH_*` commands to all `InstrumentProcessor` instances (same broadcast semantics as `CANCEL_ALL` — the kill switch spans all instruments in the shard).

### `AdminCommandType` enum (`market-api`)

Add three new values:

```java
BLOCK_TARGET(12),
UNBLOCK_TARGET(13),
QUERY_BLOCKED(14);
```

These are session-layer-only commands (never routed to the sequencer).

### `EventType` enum (`market-api`)

Add one new value:

```java
KILL_SWITCH_ACK(5);
```

This extends the existing `1=ExecReport, 2=BookChanged, 3=PriceReference` sequence. The full updated table:

| Value | Name |
|-------|------|
| 1 | ExecReport |
| 2 | BookChanged |
| 3 | PriceReference |
| 4 | PhaseChange |
| 5 | KillSwitchAck |

### `PreTradeValidator` (`market-session`)

**New step 0 — Kill switch check** inserted before all existing steps:

```java
// Step 0: Kill switch block check (new)
BlockResult blockResult = killSwitchRegistry.isBlocked(
    session.sessionIdentity(),
    participantRegistry.firmIdFor(session.sessionIdentity()),
    accountRegistry.lookup(ctx.account())
);
if (blockResult instanceof Blocked blocked) {
    if (ctx.messageType() == MessageType.ORDER_CANCEL_REQUEST) {
        return null; // cancels always pass through
    }
    return "Kill switch active — order entry blocked for " + blocked.scope();
}
// ... steps 1–19 unchanged
```

`KillSwitchRegistry` is injected at construction. The existing 19-step validation order is unchanged (step numbers shift to 1–19 = steps 0–18 are now 0–19).

**Updated constructor:**

```java
public PreTradeValidator(
    InstrumentRegistry instrumentRegistry,
    LastTradePriceCache lastTradePriceCache,
    BestPriceCache bestPriceCache,
    MarketStateManager marketStateManager,
    KillSwitchRegistry killSwitchRegistry  // new
)
```

**Step 0 applies to:**
- `NewOrderSingle` (D) — reject with `ExecType=Rejected, OrdRejReason=0`
- `OrderCancelReplaceRequest` (G) — reject with `OrderCancelReject, CxlRejReason=0`
- `QuoteRequest` (R) — reject with `BusinessMessageReject, BusinessRejectReason=4`
- `Quote` (S) — reject with `BusinessMessageReject, BusinessRejectReason=4`

**Step 0 does NOT apply to:**
- `OrderCancelRequest` (F) — pass through unconditionally (Rule KS-9)

### `AdminCommandHandler` (`market-session`)

This class handles session-layer admin commands arriving via `AdminTransport`. Add handling for three new command types:

```
handle(AdminCommand command):
    switch command.type:
        BLOCK_TARGET:
            scope = KillSwitchScope.fromParameter(command.parameter())
            killSwitchRegistry.block(scope, ...)
            // Send TradingSessionStatus (TradSesStatus=3) to affected sessions
            killSwitchNotifier.notifyKillSwitchActivated(...)
            return AdminResponse(OK)

        UNBLOCK_TARGET:
            scope = KillSwitchScope.fromParameter(command.parameter())
            killSwitchRegistry.unblock(scope, ...)
            // Send TradingSessionStatus (TradSesStatus=17) to affected sessions
            killSwitchNotifier.notifyKillSwitchReleased(...)
            return AdminResponse(OK)

        QUERY_BLOCKED:
            BlockedTargets snapshot = killSwitchRegistry.queryBlocked()
            return AdminResponse(OK, payload = toJson(snapshot))

        // ... existing handlers unchanged
```

For `BLOCK_TARGET` and `UNBLOCK_TARGET`, the `AdminCommand` fields are interpreted as:
- `command.parameter()` = scope (0=Session, 1=Firm, 2=Account)
- `command.sessionId()` = numeric sessionId (scope=Session only, resolved from `ParticipantRegistry`)
- `command.firmId()` = firmId (scope=Firm)
- `command.accountId()` = accountId (scope=Account)

For session-scope, the `AdminCommandRouter` in `market-admin` resolves `senderCompId`/`targetCompId` from the REST or FIX request and looks up the numeric `sessionId` from `ParticipantRegistry` before constructing the `AdminCommand`. The `AdminCommandHandler` sends the FIX `TradingSessionStatus` only to sessions that are currently active; if the session is disconnected, only the registry block is applied (no FIX message sent).

**Dependencies added to constructor:**

```java
public AdminCommandHandler(
    // ... existing deps ...
    KillSwitchRegistry killSwitchRegistry,   // new
    KillSwitchNotifier killSwitchNotifier,   // new
    ParticipantRegistry participantRegistry  // already present
)
```

### `MarketAcceptor` (`market-session`)

`KillSwitchRegistry` is injected to allow `AdminCommandHandler` to access it. The `onLogon` callback does **not** check `KillSwitchRegistry` — a reconnecting session that is still blocked will have its first order attempt rejected by `PreTradeValidator` step 0. There is no Logon-level rejection (see AC-KS-21 and AC-KS-26).

### `SessionHandler` (`market-session`)

`SessionHandler.drainEvents()` must handle the new `eventType=5` (`KILL_SWITCH_ACK`) received on the SPSC queue from the matching layer:

```java
} else if (eventType == EventType.KILL_SWITCH_ACK.wireValue()) {
    // Re-interpret the MatchingEvent fields:
    // orderId field (int64) carries the target identifier
    // execType field (uint8) carries the scope (0=Session, 1=Firm, 2=Account)
    // fillQuantity field (int64) carries the count of cancelled orders
    // eventSeqNo field (int64) carries the originating command sequence number
    forwardKillSwitchToRfqEngine(event);
}
```

`forwardKillSwitchToRfqEngine` extracts the scope and target identifier from the `KillSwitchAck` event, constructs an `RfqCommand` of type `KILL_SWITCH_RFQ`, and enqueues it to the RFQ engine's `MpscArrayQueue`. This is the same mechanism used to forward RFQ commands from the session layer to the RFQ engine.

The session handler discards the `KillSwitchAck` if no relevant RFQ sessions exist for this session/firm/account; this is acceptable because `KillSwitchAck` events are rare.

### `OrderManager` (`market-matching`)

Two new secondary indexes are added alongside the existing `sessionOrders` index:

```java
// Existing
private final IntHashMap<LongArrayList> sessionOrders;   // sessionId -> [orderId]

// New (added by Feature 020/021)
private final IntHashMap<LongArrayList> firmOrders;      // firmId    -> [orderId]
private final IntHashMap<LongArrayList> accountOrders;   // accountId -> [orderId]
```

Both `IntHashMap` and `LongArrayList` are from Agrona — consistent with the existing `sessionOrders` pattern and allocation-free after initial population.

**Index maintenance:**

On `NEW_ORDER`, populate all three indexes:
```java
sessionOrders.computeIfAbsent(sessionId, k -> new LongArrayList()).add(orderId);
firmOrders.computeIfAbsent(firmId, k -> new LongArrayList()).add(orderId);
if (accountId != 0) {
    accountOrders.computeIfAbsent(accountId, k -> new LongArrayList()).add(orderId);
}
```

On order completion (cancelled, filled, rejected), remove from all three indexes:
```java
removeFromIndex(sessionOrders, sessionId, orderId);
removeFromIndex(firmOrders, firmId, orderId);
if (accountId != 0) removeFromIndex(accountOrders, accountId, orderId);
```

`firmId` and `accountId` are available from `OrderState` — `OrderState` must be extended to store `firmId` (int) and `accountId` (int) alongside the existing `sessionId`, `side`, `orderType` etc. Both are carried in the `MatchingCommand` payload (already present as `firmId` at offset 21 and `accountId` at offset 17).

**New methods on `OrderManager`:**

```java
/** Cancel all orders for sessionId. Emits ExecType=Cancelled per order with Text="Kill switch". Returns cancelled order count. */
int cancelAllForSession(int sessionId, Consumer<MatchingEvent> eventSink);

/** Cancel all orders for firmId across all sessions. Returns cancelled order count. */
int cancelAllForFirm(int firmId, Consumer<MatchingEvent> eventSink);

/** Cancel all orders for accountId across all sessions. Returns cancelled order count. */
int cancelAllForAccount(int accountId, Consumer<MatchingEvent> eventSink);
```

Each method iterates the relevant index, calls the single-order cancel path (which removes from book/stop list and returns the `OrderState` to the pool), and emits `ExecType=Cancelled` with `Text="Kill switch"` for each cancelled order. The return value (cancelled order count) is used by `InstrumentProcessor` when populating the `KillSwitchAck` event.

### `InstrumentProcessor` (`market-matching`)

`processCommand()` is extended to handle `KILL_SWITCH_*` command types:

```java
case KILL_SWITCH_SESSION:
    int cancelled = orderManager.cancelAllForSession(command.sessionId(), this::routeEvent);
    emitKillSwitchAck(SCOPE_SESSION, command.sessionId(), cancelled, seqNo);
    break;

case KILL_SWITCH_FIRM:
    int cancelled = orderManager.cancelAllForFirm(command.firmId(), this::routeEvent);
    emitKillSwitchAck(SCOPE_FIRM, command.firmId(), cancelled, seqNo);
    break;

case KILL_SWITCH_ACCOUNT:
    int cancelled = orderManager.cancelAllForAccount(command.accountId(), this::routeEvent);
    emitKillSwitchAck(SCOPE_ACCOUNT, command.accountId(), cancelled, seqNo);
    break;
```

`emitKillSwitchAck(scope, targetId, cancelledCount, commandSeqNo)` creates a `MatchingEvent` with:
- `eventType=5` (KILL_SWITCH_ACK)
- `execType` = scope discriminator (0=Session, 1=Firm, 2=Account)
- `orderId` = target identifier cast to int64
- `fillQuantity` = cancelled order count for this instrument partition
- `eventSeqNo` = originating command sequence number (for correlation)

It routes this event to **all** session SPSC queues (not just the affected session's queue) so every session handler can check whether it has relevant RFQ sessions. In practice, the session handler discards the event if no relevant RFQ sessions are affected; this is acceptable because `KillSwitchAck` events are rare.

The `TradingSessionStatus` notification (Rule KS-11) is sent by `AdminCommandHandler` in the `BLOCK_TARGET` handler (step 1 of the two-step protocol), before the kill switch command reaches the matching layer. The matching layer does not send FIX notifications.

### `MdSbeInstrumentRouter` (`market-matching`)

`route()` is updated to fan out `KILL_SWITCH_*` commands to all `InstrumentProcessor` instances, the same broadcast semantics as `CANCEL_ALL`:

```java
public void route(long seqNo, MatchingCommand command) {
    int commandType = command.commandType();
    if (commandType == CommandType.CANCEL_ALL.wireValue()
        || commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
        || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
        || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
        for (InstrumentProcessor processor : processors) {
            processor.processCommand(seqNo, command);
        }
    } else {
        int idx = command.instrumentId() % poolSize;
        processors[idx].processCommand(seqNo, command);
    }
}
```

### `AdminCommandRouter` (`market-admin`)

Updated routing table in `AdminCommandRouter`:

```java
// Session-layer direct commands (new)
case BLOCK_TARGET, UNBLOCK_TARGET, QUERY_BLOCKED -> sessionTransport;

// Sequenced commands (existing, kill switch variants already present)
case KILL_SWITCH_SESSION, KILL_SWITCH_FIRM, KILL_SWITCH_ACCOUNT -> sequencerTransport;
```

The two-step protocol is enforced by `AdminCommandRouter.route()` when a kill switch is triggered:

```java
AdminResponse route(AdminCommand command, String operatorId) {
    if (isKillSwitchTrigger(command)) {
        // Step 1: Block in session layer
        AdminCommand blockCmd = buildBlockCommand(command);
        AdminResponse blockResp = sessionTransport.send(blockCmd);
        if (blockResp.status() != OK) return blockResp;
        // Step 2: Cancel via sequencer
        return sequencerTransport.send(command);
    }
    // Standard routing
    return route(command);
}
```

`buildBlockCommand` derives the `BLOCK_TARGET` `AdminCommand` from the kill switch command (same scope and target identifier, different `commandType`).

### `AdminRestController` (`market-admin`)

New endpoints for unblock operations and block query:

```java
@PostMapping("/kill-switch/session/{compId}/unblock")
ResponseEntity<?> unblockSession(@PathVariable String compId);

@PostMapping("/kill-switch/firm/{firmId}/unblock")
ResponseEntity<?> unblockFirm(@PathVariable @Positive int firmId);

@PostMapping("/kill-switch/account/{accountId}/unblock")
ResponseEntity<?> unblockAccount(@PathVariable @Positive int accountId);

@GetMapping("/kill-switch/blocked")
ResponseEntity<?> queryBlockedTargets();
```

These route `UNBLOCK_TARGET` and `QUERY_BLOCKED` to `sessionTransport` via `AdminCommandRouter`.

### `AdminFIXTranslator` (`market-admin`)

`fromUserRequestType()` is extended with mappings for `UserRequestType` values 8–13:

| `UserRequestType` | `AdminCommandType` |
|-------------------|--------------------|
| 8 | `UNBLOCK_TARGET` (session scope) |
| 9 | `UNBLOCK_TARGET` (firm scope) |
| 10 | `UNBLOCK_TARGET` (account scope) |
| 11 | `QUERY_BLOCKED` |

Kill switch activation via FIX is also extended. Firm and account variants are added:

| `UserRequestType` | `AdminCommandType` |
|-------------------|--------------------|
| 4 | `KILL_SWITCH_SESSION` (existing) |
| 12 | `KILL_SWITCH_FIRM` |
| 13 | `KILL_SWITCH_ACCOUNT` |

### `RfqEngine` / `RfqRegistry` (`market-rfq`)

A new command type `KILL_SWITCH_RFQ` is added to `RfqCommandType` (or handled as a special event type). The `RfqCommandConsumer` dispatches this to `RfqRegistry.processKillSwitch(scope, targetId)`:

```java
void processKillSwitch(KillSwitchScope scope, long targetId) {
    for (RfqProcessor rfq : activeRfqSessions.values()) {
        if (requesterMatches(rfq, scope, targetId)) {
            rfq.cancel("Kill switch");
            // sends QuoteStatusReport(QuoteStatus=17) to all dealers and requester
        } else {
            // Check each dealer's quote
            rfq.withdrawMatchingDealer(scope, targetId);
            // sends QuoteStatusReport(QuoteStatus=11 PassedDealerWithdrawn) to matching dealer
        }
    }
}
```

`RfqProcessor.withdrawMatchingDealer` withdraws the dealer's quote from the RFQ session (not cancel the whole session) and sends `QuoteStatusReport` with `QuoteStatus=11` to the affected dealer. The RFQ session continues with remaining dealers.

### `OrderState` (`market-matching`)

Extended with two new fields:

```java
private int firmId;     // copied from MatchingCommand.firmId() at NEW_ORDER time
private int accountId;  // copied from MatchingCommand.accountId() at NEW_ORDER time
```

These are needed for the `firmOrders` and `accountOrders` index maintenance at order removal time (when the original `MatchingCommand` is no longer available). The byte footprint of `OrderState` increases by 8 bytes (two int32 fields + alignment padding). The capacity planning formula in `java-conventions.md` must be updated to reflect the new size (~128–136 bytes instead of ~120 bytes).

---

## Data Flow

### Kill Switch Activation (Two-Step Protocol)

```
Operator
  |
  | POST /admin/kill-switch/session/{compId}
  v
AdminRestController (market-admin)
  |
  | AdminCommand(KILL_SWITCH_SESSION, sessionId=X)
  v
AdminCommandRouter.route()
  |
  +-- Step 1: AdminCommand(BLOCK_TARGET, scope=Session, sessionId=X)
  |     --> sessionTransport.send()
  |     --> AdminCommandHandler in market-session
  |         1. killSwitchRegistry.block(SESSION, sessionIdentity)
  |         2. killSwitchNotifier.notifyKillSwitchActivated(...)
  |            --> QFJ: TradingSessionStatus(35=h, TradSesStatus=3, Text="Kill switch activated — order entry blocked for session")
  |         3. return AdminResponse(OK)
  |
  +-- Step 2: AdminCommand(KILL_SWITCH_SESSION, sessionId=X)
        --> sequencerTransport.send()
        --> SequencerProcessor assigns seqNo N, appends to log
        --> Matching thread tails log, reads seqNo N
        --> MdSbeInstrumentRouter fans out to all InstrumentProcessors
        --> Each InstrumentProcessor.processCommand(N, KillSwitchSession):
              cancelled = OrderManager.cancelAllForSession(sessionId):
                for each orderId in sessionOrders[sessionId]:
                    cancel(orderId)
                    emit ExecType=Cancelled (Text="Kill switch")
                    --> routeEvent() --> session SPSC queue
              emitKillSwitchAck(SCOPE_SESSION, sessionId, cancelled, N)
                --> eventType=5 (KillSwitchAck) on all session SPSC queues
        --> SessionHandler drains SPSC:
              ExecType=Cancelled -> ExecutionReportBuilder -> FIX ExecutionReport to client
              eventType=KILL_SWITCH_ACK -> forwardKillSwitchToRfqEngine()
                --> RfqCommand(KILL_SWITCH_RFQ) -> RFQ engine MPSC queue
                --> RfqRegistry.processKillSwitch() -> cancel/withdraw affected RFQ sessions
```

### Kill Switch Blocking (Subsequent Order Attempt)

```
Client session (blocked)
  |
  | FIX NewOrderSingle (35=D)
  v
SessionHandler.onMessage()
  |
FIXTranslator.translateNewOrder()
  |
PreTradeValidator.validate()
  |
  +-- Step 0: killSwitchRegistry.isBlocked(sessionIdentity, firmId, accountId)
        returns Blocked("session")
        message type != OrderCancelRequest
        --> return rejection: "Kill switch active — order entry blocked for session"
  |
FIXTranslator builds ExecutionReport(ExecType=Rejected, OrdRejReason=0, Text="Kill switch active — ...")
  |
  --> FIX ExecutionReport sent to client
```

### Unblock Flow

```
Operator
  |
  | POST /admin/kill-switch/session/{compId}/unblock
  v
AdminRestController
  |
  | AdminCommand(UNBLOCK_TARGET, scope=Session, sessionId=X)
  v
AdminCommandRouter --> sessionTransport
  |
AdminCommandHandler in market-session:
  1. killSwitchRegistry.unblock(SESSION, sessionIdentity)
  2. killSwitchNotifier.notifyKillSwitchReleased(...)
     --> QFJ: TradingSessionStatus(35=h, TradSesStatus=17, Text="Kill switch released — order entry resumed for session")
  3. return AdminResponse(OK)
```

---

## Configuration

No new configuration keys are required. The kill switch is always available as an operator action via the admin API (Feature 021). No configuration flags exist to enable or disable it. The admin API configuration (`market.admin.*`) governs access.

**MarketConfigValidator** — no new validation rules required for kill switch.

---

## Error Handling

| Condition | Class | Behavior |
|-----------|-------|----------|
| Kill switch for unknown session compId | `AdminRestController` / `AdminCommandHandler` | `AdminResponse(NOT_FOUND)` → HTTP 404; no block applied; `KillSwitchRegistry` unchanged |
| Kill switch for already-blocked target | `AdminCommandHandler` | `killSwitchRegistry.block()` is idempotent; resting orders cancelled again (new orders since the original kill switch); `AdminResponse(OK)` |
| Kill switch during auction uncrossing | `InstrumentProcessor` | Cancellation command has a later sequence number than uncrossing commands; uncross completes first; then kill switch is applied. No special handling needed — sequencing guarantees it. |
| Concurrent fill in SPSC queue when kill switch is processed | `SessionHandler` | Fill event already in the SPSC queue is delivered normally to the client; only orders that are resting at the moment the matching thread processes the kill switch are cancelled. |
| Session layer restart while kill switch is active | `KillSwitchRegistry` | Registry initializes empty; WARN logged; gauges drop to zero. Operator must re-issue after restart. |
| Admin process crash between BLOCK_TARGET and KILL_SWITCH_* (Rule KS-15) | `AdminStartupChecker` | On admin process startup, queries `QUERY_BLOCKED` from session layer. For each blocked target, emits WARN: "Target {scope}:{id} is blocked but kill switch may not have completed — verify or re-issue". Operator must re-issue the kill switch (safe: idempotent at matching layer) or unblock the target. The audit log (Rule AD-14) records both `BLOCK_TARGET` and `KILL_SWITCH_*` as separate entries for forensic analysis. |
| Unblock for a target that is not blocked | `AdminCommandHandler` | `killSwitchRegistry.unblock()` is idempotent (set remove is a no-op); `AdminResponse(OK)` |
| Firm-level kill switch when one session in firm is already session-blocked | `KillSwitchRegistry` | Both blocks become active independently; `isBlocked` evaluates all three levels and returns on first match. |
| RFQ engine queue full when `KILL_SWITCH_RFQ` command is forwarded | `SessionHandler` | `offer()` on the RFQ command queue returns false; event is dropped and `queue.rfq.overflow` counter incremented. The RFQ sessions will not be cancelled. This is an acceptable degraded mode — the CLOB orders have already been cancelled. Operators should monitor `queue.rfq.overflow`. |
| `KillSwitchAck` event from standby matching process (Topology B/C) | `SessionHandler` | `DuplicateEventFilter` does not apply to `KillSwitchAck` events (always-deliver by eventType check). Each `KillSwitchAck` from primary and standby may both be delivered; `forwardKillSwitchToRfqEngine()` must be idempotent. Because RFQ engine processes the cancellation on its own consumer thread and RFQ sessions reach terminal state on first cancel, a duplicate `KILL_SWITCH_RFQ` command is a no-op for already-cancelled sessions. |

---

## Acceptance Criteria Mapping

| AC ID | Criterion | Implementation Point |
|-------|-----------|---------------------|
| AC-KS-01 | Session kill switch: all resting CLOB orders cancelled | `OrderManager.cancelAllForSession()` via `KILL_SWITCH_SESSION` (commandType=6) |
| AC-KS-02 | Session kill switch: new orders rejected with "Kill switch active" | `KillSwitchRegistry.isBlocked()` in `PreTradeValidator` step 0 |
| AC-KS-03 | OrderCancelRequest accepted while blocked | Step 0 returns `null` for `OrderCancelRequest` message type |
| AC-KS-04 | Firm kill switch: all orders for all sessions cancelled | `OrderManager.cancelAllForFirm()` + `firmOrders` index |
| AC-KS-05 | Firm kill switch: new orders from any session in firm rejected | `KillSwitchRegistry.blockedFirms` set; `isBlocked` checks firmId |
| AC-KS-06 | Account kill switch: all orders with that accountId cancelled | `OrderManager.cancelAllForAccount()` + `accountOrders` index |
| AC-KS-07 | Account kill switch: orders with different accountId on same session accepted | `isBlocked` checks all three levels; session and firm are not blocked |
| AC-KS-08 | TradingSessionStatus sent before cancel reports | Two-step protocol: `BLOCK_TARGET` (step 1) sends notification; `KILL_SWITCH_*` (step 2) produces cancel events |
| AC-KS-09 | Notification Text includes scope and identifier | `KillSwitchNotifier.notifyKillSwitchActivated()` constructs `Text` with scope label |
| AC-KS-10 | Unblock via admin API: orders accepted again | `UNBLOCK_TARGET` removes from `KillSwitchRegistry`; step 0 no longer rejects |
| AC-KS-11 | Unblock notification (TradSesStatus=17) sent | `KillSwitchNotifier.notifyKillSwitchReleased()` in `UNBLOCK_TARGET` handler |
| AC-KS-12 | No automatic unblock | `KillSwitchRegistry` has no timer or automatic removal path |
| AC-KS-13 | Kill switch cancels in-flight RFQ sessions for affected requester | `KillSwitchAck` event (eventType=5) → `SessionHandler.forwardKillSwitchToRfqEngine()` → `RfqRegistry.processKillSwitch()` → `RfqProcessor.cancel()` |
| AC-KS-14 | Kill switch withdraws quotes from affected dealer in active RFQs | `RfqProcessor.withdrawMatchingDealer()` called for dealer-role match |
| AC-KS-15 | Kill switch uses distinct command type from CancelAll (Feature 008) | `commandType` 6/7/8 vs. `commandType` 4; separate enum values in `CommandType` |
| AC-KS-16 | Block applied before sequencer processes kill switch | `AdminCommandRouter` sends `BLOCK_TARGET` (step 1) and waits for `OK` before sending to sequencer (step 2) |
| AC-KS-17 | Kill switch for already-blocked target is idempotent | `ConcurrentHashMap.newKeySet().add()` is idempotent; cancel methods iterate current resting orders |
| AC-KS-18 | Firm block and session block are independent | Three separate `ConcurrentHashMap.newKeySet()` collections in `KillSwitchRegistry` |
| AC-KS-19 | Kill switch during auction: cancellation sequenced after uncrossing | Sequencing guarantees; no special code needed |
| AC-KS-20 | Concurrent fill in SPSC queue delivered normally | Fill event already produced; matching layer does not retract events from SPSC |
| AC-KS-21 | Session reconnect after kill switch: session remains blocked | Block keyed on `SessionIdentity(senderCompId, targetCompId)`; Logon does not check or clear registry |
| AC-KS-22 | Market close does not unblock a kill-switched target | `TradingScheduler.marketClose()` sends `CancelAll` per session; does not touch `KillSwitchRegistry` |
| AC-KS-23 | Kill switch for unknown target returns NOT_FOUND | `AdminCommandHandler`: target existence validated before `killSwitchRegistry.block()` |
| AC-KS-24 | Kill switch blocking checked before all other pre-trade checks | `PreTradeValidator` step 0 — before all 19 existing steps |
| AC-KS-25 | On session layer restart, registry empty; WARN emitted; gauges read zero | `KillSwitchRegistry` constructor emits WARN and initializes empty sets; gauges are registered at construction time so they read zero immediately |
| AC-KS-26 | Participant blocked before unplanned restart can reconnect via FIX Logon without being rejected | `MarketAcceptor.onLogon()` does not check `KillSwitchRegistry`; first order attempt produces rejection from `PreTradeValidator` step 0 (not a Logon rejection) |
| AC-KS-29 | Kill switch isolation across firms | `KillSwitchRegistry.blockFirm(firmA)` does not affect `firmB` lookups; `PreTradeValidator` step 0 evaluates `isBlocked(sessionId, firmId, accountId)` per-call |
| AC-KS-30 | OrderManager pool/index hygiene on cancel cascade | `OrderManager.cancelAllForSession/Firm/Account` iterates a snapshot of the relevant index and calls `cancelOrderFromBook` per order, which removes from `orderStates`, all three indexes (`sessionOrders`, `firmOrders`, `accountOrders`), and releases the `OrderState` to the pool |

---

## Concurrency Notes

### `KillSwitchRegistry` Thread Safety

`KillSwitchRegistry` is accessed from:
- Multiple `session-oe-{N}` threads (T1) reading `isBlocked()` on the inbound FIX message path
- One `AdminCommandListener` thread (dedicated thread per target process in Topology B/C; inline in Topology A) calling `block()` and `unblock()`

All three sets use `ConcurrentHashMap.newKeySet()`. This provides lock-free reads via a concurrent hash map's volatile-based read path. `block()` and `unblock()` use `add()` / `remove()` which are non-blocking on the common path (one CAS per operation). No additional locking is required.

`isBlocked()` performs three set lookups in sequence (session, firm, account). Each lookup is a single `contains()` call on a `ConcurrentHashMap.KeySetView`. This is on the pre-trade check path for every inbound order, so it must be fast. The three `contains()` calls complete in O(1) expected time with no allocation.

### `OrderManager` Index Maintenance Thread Safety

`firmOrders` and `accountOrders` are `IntHashMap<LongArrayList>` instances owned exclusively by the `matching-{N}` thread (T5). There is no concurrent access — `OrderManager` is single-threaded per `InstrumentProcessor`. No locking is needed. This is consistent with the existing `sessionOrders` index.

### `KILL_SWITCH_*` Broadcast and Idempotency (Topology B/C)

Kill switch commands are broadcast to all `InstrumentProcessor` instances via `MdSbeInstrumentRouter.route()`. In Topology B/C, both the primary and standby matching processes tail the sequencer log and apply the same sequence of commands. The idempotency guard in `InstrumentProcessor.processCommand()` (`seqNo <= lastAppliedSeqNo? skip`) applies here too: if the same kill switch command is replayed after a crash, it is skipped if `lastAppliedSeqNo` already reflects it. However, since `cancelAllForSession/Firm/Account` is idempotent on empty indexes (iterating an empty list produces no events), this is safe even without the idempotency guard.

### `KillSwitchAck` (eventType=5) on SPSC Queues

`KillSwitchAck` events are written to all session SPSC queues from the matching thread. The SPSC guarantee (one writer per queue) is maintained because `InstrumentProcessor` is the sole writer to each session's SPSC queue. Broadcasting `KillSwitchAck` to all session queues is safe — each `SessionHandler` independently processes the event and discards it if no relevant RFQ sessions exist for that session.

The matching thread does not need to know which session is affected; the session layer performs this filtering. The matching thread simply broadcasts.

### `DuplicateEventFilter` and `KillSwitchAck`

`DuplicateEventFilter` discards events with `eventSeqNo <= lastSeen`. `KillSwitchAck` events carry `eventSeqNo` equal to the originating command's sequence number (a different namespace from the matching event log sequence). The filter must treat `KillSwitchAck` events as always-deliver: check `eventType` first; if `eventType == KILL_SWITCH_ACK`, deliver unconditionally without updating `lastSeen`. This avoids false-positives where a command sequence number happens to be ≤ the last seen event log sequence number.

In Topology B/C, both primary and standby may emit a `KillSwitchAck` for the same command. The `forwardKillSwitchToRfqEngine()` path must tolerate duplicate `KILL_SWITCH_RFQ` commands — the RFQ engine's cancel and withdraw operations are idempotent on terminal-state sessions.

---

## Dependencies on Other Features

| Feature | Dependency |
|---------|-----------|
| Feature 008 (Cancel-on-Disconnect) | Reuses the `sessionOrders` index in `OrderManager`. The kill switch adds `firmOrders` and `accountOrders` alongside it. Both features can fire for the same session; the matching layer handles each idempotently. |
| Feature 016 (Market Phases / State Transitions) | `StateTransition` commands use `commandType=5`. Kill switch commands use `commandType` 6/7/8. No overlap. |
| Feature 021 (Operator Admin API) | The kill switch is triggered via the admin API's `AdminCommandRouter` and `AdminTransport`. The `BLOCK_TARGET` / `UNBLOCK_TARGET` / `QUERY_BLOCKED` command types and the two-step protocol logic in `AdminCommandRouter` are part of Feature 021's infrastructure. Feature 020 adds these command types. |
| Feature 018 / 019 (Pre-Trade Risk Limits / Fat Finger) | Kill switch step 0 runs before all existing pre-trade checks, including rate limiting (step 11) and fat-finger (step 19). No rate limit tokens are consumed when an order is rejected at step 0. |
| Feature 011 (RFQ Engine) | `RfqRegistry.processKillSwitch()` and `RfqProcessor.withdrawMatchingDealer()` must be implemented as part of this feature. The `KILL_SWITCH_RFQ` signal is forwarded from the session layer to the RFQ engine after the session handler receives a `KillSwitchAck` event. |
| Feature 004 (Pre-Trade Checks) | Step 0 is inserted before step 1 in `PreTradeValidator`. The existing validation order (1–19) is unchanged. |

---

## Change Log

| Change | Reason |
|--------|--------|
| `CommandType` wire values updated: `KILL_SWITCH_SESSION` 5→6, `KILL_SWITCH_FIRM` 6→7, `KILL_SWITCH_ACCOUNT` 7→8 | CM-14: `commandType=5` is reserved for `StateTransition` (Feature 016). The canonical allocation in `java-conventions.md` Appendix is 5=StateTransition, 6=KillSwitchSession, 7=KillSwitchFirm, 8=KillSwitchAccount. |
| Summary and all references to commandType values updated throughout (SBE wire format table, `CommandType` enum section, `MdSbeInstrumentRouter` snippet, AC-KS-15) | Consistent with the commandType wire value correction above. |
| `eventType=5 (KillSwitchAck)` — an acknowledgment emitted by `InstrumentProcessor` upon completing mass cancel. |
| `KillSwitchAck` field encoding table added to SBE Wire Format section | CM-19: Document the fields carried in a `KillSwitchAck` event: target identifier in `orderId`, scope in `execType`, cancelled order count in `fillQuantity`, originating command sequence number in `eventSeqNo`. |
| `InstrumentProcessor.emitKillSwitchAck()` now accepts and populates `cancelledCount` and `commandSeqNo` | CM-19: `OrderManager.cancelAll*()` methods now return the cancelled order count; `InstrumentProcessor` passes `seqNo` (the command sequence number) into the ack. |
| `OrderManager.cancelAll*()` return type changed from `void` to `int` | CM-19: Required so `InstrumentProcessor` can populate `fillQuantity` in the `KillSwitchAck`. |
| `SessionHandler` section updated: `KILL_SWITCH_RFQ` event reference replaced with `KILL_SWITCH_ACK` | CM-19: The event the session handler receives is now named `KillSwitchAck`; it then derives the RFQ cancellation signal from the ack fields and forwards a `KILL_SWITCH_RFQ` `RfqCommand` to the RFQ engine. |
| `DuplicateEventFilter` handling updated for `KillSwitchAck` | CM-19: `KillSwitchAck.eventSeqNo` carries a command sequence number (not an event log sequence number); the filter must always-deliver by eventType rather than comparing sequence numbers. Duplicate acks from Topology B/C primary/standby are tolerated because RFQ cancellation is idempotent. |
| `EventType` enum section added to Modified Classes | CM-19: Explicitly documents the new `KILL_SWITCH_ACK(5)` enum value in `market-api` and the full updated `eventType` table. |
| Affected Modules table updated: `market-api EventType` row added; `MdSbeInstrumentRouter` and `OrderState` rows made explicit | Clarity: ensures all modified classes are visible in the summary table. |
| AC-KS-13 implementation point updated to reference `KillSwitchAck` flow | CM-19: Reflects the updated event name and forwarding chain. |
| Feature 016 dependency row added to Dependencies table | Explicit documentation that `commandType=5` is owned by Feature 016, motivating the 6/7/8 allocation for kill switch. |
