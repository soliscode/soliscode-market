# Feature 020 — Kill Switch: Design

## Summary

The kill switch instantly cancels all resting orders (CLOB and RFQ) for a target session, firm, or account, blocks new order entry, and notifies affected participants. It is triggered by the operator via the admin API (Feature 021) and uses a two-step protocol: block first (session layer), then cancel (sequencer → matching layer). This guarantees no new orders slip through during the cancellation window.

## Scope

**In scope:**
- Session, firm, and account-level kill switch
- CLOB order cancellation and RFQ session cancellation
- Order entry blocking with operator-only unblock
- Participant notification via FIX `TradingSessionStatus`
- Distinct command types from cancel-on-disconnect

**Out of scope:**
- Automatic kill switch triggers (e.g., based on loss limits) — future feature, could be added to pre-trade risk limits (Feature 018)
- Market data subscription impact (kill switch does not affect market data)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Block after kill switch | Yes — block new order entry until operator unblocks | Without blocking, a misbehaving algo resubmits immediately; CME, NYSE, and most exchanges block |
| Block granularity | Matches kill switch granularity (session/firm/account) | Consistent mental model; operator targets the same entity for both cancel and block |
| Unblock mechanism | Operator-only via admin API | Automatic unblock is dangerous; operator must confirm the issue is resolved |
| RFQ cancellation | Yes — cancel in-flight RFQ sessions for affected targets | Kill switch should eliminate all risk exposure, not just CLOB |
| Distinct command type | Yes — separate from CancelAll | Audit trail must distinguish operator kill switch from disconnect-triggered cancellation |
| Notification | TradingSessionStatus before cancel reports | Industry standard (CME, NYSE); explains cause before flood of cancels |
| Block-then-cancel ordering | Block in session layer first, then cancel via sequencer | Prevents race window where new orders arrive between kill switch issuance and matching-layer processing |
| Registry persistence | In-memory only; lost on session layer restart | Session restart disconnects all clients; operator has full control during reconnection |

---

## Two-Step Protocol

The kill switch uses a two-step protocol to eliminate the race window between blocking and cancellation:

```mermaid
sequenceDiagram
    participant OP as Operator
    participant ADMIN as Admin Process
    participant SL as Session Layer
    participant SEQ as Sequencer
    participant ML as Matching Layer
    participant FC as Affected FIX Client(s)

    OP->>ADMIN: Kill switch (session/firm/account)
    ADMIN->>SL: BLOCK_TARGET (AdminTransport, direct)
    Note over SL: KillSwitchRegistry: add target to blocked set
    SL->>FC: TradingSessionStatus (TradSesStatus=3, Text="Kill switch activated")
    SL->>ADMIN: OK (block confirmed)
    ADMIN->>SEQ: KILL_SWITCH_* (AdminTransport, sequenced)
    Note over SEQ: assign seq# N, append to log
    SEQ->>ADMIN: OK (sequenced at N)
    Note over ML: process seq# N, cancel all resting orders for target
    ML->>SL: SPSC (ExecType=Cancelled per order)
    SL->>FC: ExecutionReport (ExecType=Cancelled, Text="Kill switch")
    Note over ML: route KILL_SWITCH_RFQ event to RFQ engine
```

**Step 1** (block) completes before **step 2** (cancel) is sent. Any orders arriving at the session layer after step 1 are rejected immediately; any orders already in the sequencer queue with a sequence number < N are processed normally by matching before the kill switch command at N.

---

## KillSwitchRegistry

```
class KillSwitchRegistry:
    blockedSessions: Set<SessionIdentity>      // (senderCompId, targetCompId)
    blockedFirms: Set<Integer>                  // firmId
    blockedAccounts: Set<Integer>               // accountId

    block(scope, id):
        switch scope:
            SESSION: blockedSessions.add(id)
            FIRM:    blockedFirms.add(id)
            ACCOUNT: blockedAccounts.add(id)

    unblock(scope, id):
        switch scope:
            SESSION: blockedSessions.remove(id)
            FIRM:    blockedFirms.remove(id)
            ACCOUNT: blockedAccounts.remove(id)

    isBlocked(sessionIdentity, firmId, accountId) -> BlockResult:
        if sessionIdentity in blockedSessions:
            return BLOCKED("session")
        if firmId in blockedFirms:
            return BLOCKED("firm " + firmId)
        if accountId in blockedAccounts:
            return BLOCKED("account " + accountId)
        return NOT_BLOCKED
```

`KillSwitchRegistry` is held in the session layer. It is checked in `PreTradeValidator` at a new step 0, before all other validation. The check is lightweight — three set lookups.

### Thread Safety

`KillSwitchRegistry` is accessed from multiple session threads (each QFJ thread calls `isBlocked`) and from the `AdminCommandHandler` thread (which calls `block`/`unblock`). The three sets use `ConcurrentHashMap.newKeySet()` for thread-safe access without blocking session threads.

---

## Pre-Trade Validation Integration

Kill switch blocking is inserted as step 0 in the `PreTradeValidator` pipeline (Feature 004), before all other checks:

```
PreTradeValidator step 0 (new):
    blockResult = killSwitchRegistry.isBlocked(
        session.identity, session.firmId, message.accountId)
    if blockResult.isBlocked():
        if message is OrderCancelRequest:
            return PASS  // cancels always allowed
        return REJECT("Kill switch active — order entry blocked for " + blockResult.scope())
```

This runs before rate limiting (step 11), instrument state checks (step 3), and all other validation. The kill switch is the highest-priority rejection.

---

## Matching Layer Processing

### CLOB Cancellation

`OrderManager` processes the kill switch command using scope-specific indexes:

```
processKillSwitch(command):
    switch command.type:
        KILL_SWITCH_SESSION:
            orderIds = sessionIndex.get(command.sessionId)
        KILL_SWITCH_FIRM:
            orderIds = firmIndex.get(command.firmId)
        KILL_SWITCH_ACCOUNT:
            orderIds = accountIndex.get(command.accountId)

    for orderId in orderIds:
        cancel(orderId, "Kill switch")
        // produces ExecType=Cancelled event per order
```

The `firmIndex` and `accountIndex` are new indexes added by Feature 021. They are maintained alongside the existing `sessionIndex` (Feature 008) at insert/remove time with minimal overhead.

### RFQ Cancellation

After CLOB cancellation, the matching layer emits a `KILL_SWITCH_RFQ` event containing the kill switch scope and target ID. This event is routed to the session layer, which forwards it to the RFQ engine via the RFQ command queue.

The RFQ engine's `RfqRegistry` processes the event:

```
processKillSwitchRfq(scope, targetId):
    for rfqSession in activeRfqSessions:
        if scope == SESSION and rfqSession.requesterSessionId == targetId:
            rfqSession.cancel("Kill switch")
            // notify all dealers: QuoteStatusReport(QuoteStatus=17 Cancelled)

        if scope == FIRM and rfqSession.requesterFirmId == targetId:
            rfqSession.cancel("Kill switch")

        if scope == ACCOUNT and rfqSession.requesterAccountId == targetId:
            rfqSession.cancel("Kill switch")

        // Also check if target is a dealer with active quotes
        for quote in rfqSession.quotes:
            if matches(scope, targetId, quote):
                rfqSession.withdrawQuote(quote.dealerSessionId)
                // notify dealer: QuoteStatusReport(QuoteStatus=11 PassedDealerWithdrawn)
```

---

## Unblock Flow

```mermaid
sequenceDiagram
    participant OP as Operator
    participant ADMIN as Admin Process
    participant SL as Session Layer
    participant FC as Affected FIX Client(s)

    OP->>ADMIN: Unblock (session/firm/account)
    ADMIN->>SL: UNBLOCK_TARGET (AdminTransport, direct)
    Note over SL: KillSwitchRegistry: remove target from blocked set
    SL->>FC: TradingSessionStatus (TradSesStatus=17, Text="Kill switch released")
    SL->>ADMIN: OK
```

Unblock goes directly to the session layer — it does not flow through the sequencer because blocking is a session-layer concern. The matching layer has no concept of blocking.

---

## Admin API Extensions

Feature 021's admin API is extended with unblock operations:

### REST Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/admin/kill-switch/session/{compId}/unblock` | Unblock session |
| `POST` | `/admin/kill-switch/firm/{firmId}/unblock` | Unblock firm |
| `POST` | `/admin/kill-switch/account/{accountId}/unblock` | Unblock account |
| `GET` | `/admin/kill-switch/blocked` | List all currently blocked targets |

### FIX Admin Messages

| Operation | FIX Message |
|-----------|------------|
| Unblock session | `UserRequest` (35=BE), `UserRequestType=8` (vendor: UnblockSession) |
| Unblock firm | `UserRequest` (35=BE), `UserRequestType=9` (vendor: UnblockFirm) |
| Unblock account | `UserRequest` (35=BE), `UserRequestType=10` (vendor: UnblockAccount) |
| Query blocked targets | `UserRequest` (35=BE), `UserRequestType=11` (vendor: QueryBlocked) |

### AdminCommand Extensions

| Value | Name | Route |
|-------|------|-------|
| 12 | `BLOCK_TARGET` | Session (direct) |
| 13 | `UNBLOCK_TARGET` | Session (direct) |
| 14 | `QUERY_BLOCKED` | Session (direct) |

---

## Block Independence

Session, firm, and account blocks are independent. Overlapping blocks are additive:

| Scenario | Block state |
|----------|------------|
| Session kill switch, then firm kill switch for same firm | Both blocks active; unblocking the session does not unblock the firm |
| Firm kill switch, then unblock one session in the firm | Session unblocked, but firm block still applies; session is still blocked |
| Account kill switch on account A, same session submits order for account B | Account B order accepted; account A order rejected |

The `isBlocked` check evaluates all three levels; any match results in rejection.

---

## Class Summary

| Class | Module | Description |
|-------|--------|-------------|
| `KillSwitchRegistry` | `market-session` | In-memory registry of blocked sessions/firms/accounts; thread-safe concurrent sets |
| `KillSwitchPreTradeCheck` | `market-session` | Step 0 in `PreTradeValidator`; queries `KillSwitchRegistry` |

All other components (admin API routing, matching-layer cancellation, RFQ cancellation) are handled by existing classes extended with kill switch support.

---

## Acceptance Criteria

All acceptance criteria are defined in [requirements.md](requirements.md) (AC-KS-01 through AC-KS-24).
