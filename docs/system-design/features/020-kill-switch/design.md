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

| Question | Answer | Rationale |
|----------|--------|-----------|
| Block after kill switch | Yes — block new order entry until operator unblocks | Without blocking, a misbehaving algo resubmits immediately; CME, NYSE, and most exchanges block |
| Block granularity | Matches kill switch granularity (session/firm/account) | Consistent mental model; operator targets the same entity for both cancel and block |
| Unblock mechanism | Operator-only via admin API | Automatic unblock is dangerous; operator must confirm the issue is resolved |
| RFQ cancellation | Yes — cancel in-flight RFQ sessions for affected targets | Kill switch should eliminate all risk exposure, not just CLOB |
| Distinct command type | Yes — separate from CancelAll | Audit trail must distinguish operator kill switch from disconnect-triggered cancellation |
| Notification | TradingSessionStatus before cancel reports | Industry standard (CME, NYSE); explains cause before flood of cancels |
| Block-then-cancel ordering | Block in session layer first, then cancel via sequencer | Prevents race window where new orders arrive between kill switch issuance and matching-layer processing |
| Blocks on a matching cluster (T-0587) | From the shards' records, on every gateway and across restarts; each gateway sweeps its own orders accepted after a block | The matching process must hold no client rule (ADR 054); a resend of the block after a delay could neither catch an order held in an ingress queue nor avoid undoing a release sent through another gateway (ADR 059) |
| Registry persistence | In-memory only; lost on session layer restart (Topology A and the B and C command log) | Session restart disconnects all clients; operator has full control during reconnection. Unconditional startup WARN + `kill-switch.blocked.*` gauges make the cleared state immediately observable. A database-backed "hard kill switch" (persistent across restarts) is deferred to v1.1 — it would require adding DB dependency to `market-session`, a startup ordering constraint, and a Topology A fallback; cost exceeds v1 benefit given the operator runbook mitigates the risk. |

## Implementation Approach

### Two-Step Protocol

The kill switch uses a two-step protocol to eliminate the race window between blocking and cancellation. Step 1 (block) completes before step 2 (cancel) is sent. Any orders arriving at the session layer after step 1 are rejected immediately; any orders already in the sequencer queue with a sequence number < N are processed normally by matching before the kill switch command at N.

### KillSwitchRegistry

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

#### Thread Safety

`KillSwitchRegistry` is accessed from multiple session threads (each QFJ thread calls `isBlocked`) and from the `AdminCommandHandler` thread (which calls `block`/`unblock`). The three sets use `ConcurrentHashMap.newKeySet()` for thread-safe access without blocking session threads.

#### Startup Behavior and Restart Warning

`KillSwitchRegistry` is in-memory only. On every startup (planned or unplanned), the registry initializes empty and emits the following unconditional WARN:

```
WARN: KillSwitchRegistry initialized empty — any kill switch blocks active before
this restart are no longer in effect. Re-issue via POST /admin/kill-switch/{scope}/{id}
if blocking is still required.
```

This warning fires regardless of whether any blocks were actually active before the restart. Its purpose is to ensure the operator cannot miss the cleared-registry event in logs.

On a matching cluster the WARN still names the local blocks, which do start empty; the blocks of the shards' records are installed from the read-back before the acceptor opens (see "Blocks from the Log on a Matching Cluster" below), and the runbook below is not needed there.

#### Metrics

`KillSwitchRegistry` exposes three Micrometer gauges:

| Metric | Type | Description |
|--------|------|-------------|
| `kill-switch.blocked.sessions` | Gauge | Number of currently blocked sessions |
| `kill-switch.blocked.firms` | Gauge | Number of currently blocked firms |
| `kill-switch.blocked.accounts` | Gauge | Number of currently blocked accounts |

A drop from non-zero to zero on any gauge (observable via Grafana or alerting rules) signals that active blocks were cleared — typically by a restart. Ops dashboards should alert on this transition.

#### Post-Restart Operator Runbook

After any unplanned session layer restart where a kill switch may have been active:

1. Check application logs for `WARN: KillSwitchRegistry initialized empty` at the restart timestamp.
2. Check `kill-switch.blocked.*` gauge metrics — a drop to zero from a previously non-zero value confirms active blocks were cleared.
3. Re-issue all required kill switches via `POST /admin/kill-switch/{scope}/{id}` **before** re-opening FIX connectivity to potentially affected participants (e.g., before lifting a network-layer firewall rule or before acknowledging Logon from sessions known to have been blocked).

The operator must reconstruct which targets were blocked by searching prior application logs for `BLOCK_TARGET` admin commands or referencing incident records. There is no automatic recovery of block state.

### Blocks from the Log on a Matching Cluster (T-0587, ADR 059)

On a matching cluster a gateway's registry holds two kinds of block: the local ones (`BLOCK_TARGET`, step 1, on the gateway the admin reached) and those of the shards' records. Step 0 asks both.

```
on a shard's record (kill switch, release, or breach level; session 0):
    keep, for (shard, target), what this record says, and its record number
    if it blocks and the shard did not hold the target blocked: since[shard, target] = this record
    if it releases: remove since[shard, target]; clear a local block of the target too

isBlocked(session, firm, account):
    local sets contain any of them
    or any shard's last record holds any of them blocked

firm's breach action = the strongest over both limits and every shard
throttle gap         = the largest among the firm's throttle records

on one of the gateway's own orders accepted at record r of shard S:
    if since[S, its session, firm or account] < r, or S has held its firm refusing new orders from before r:
        send a venue cancel of it (not through step 0), text "Kill switch" or "Breach level"
        retry while it cannot be queued; send again after a client's replace is answered

on a firm's breach record at cancel-all or halt:
    end the gateway's own suspended orders of the firm
```

- **The read path** takes no lock and allocates nothing: the derived values are one immutable view, built again on each change and published through one volatile field. Changes are rare; reads are each order's.
- **Read-back.** The aggregation replica keeps the same records, by shard, in its state and checkpoint: for each blocked target its latest record and the record that began its block. The read-back's answer carries them, and each open order's origin record. The gateway installs them, sweeps its own open orders of a blocked target whose origin comes after the block's first record, and ends its suspended orders of a firm at `cancel-all` or `halt`, before it opens its acceptor.
- **Off a cluster** the records stay in the journal but are not taken into the gateway's blocks: there is one gateway, which applied the block before its command, and no sweep is due. Taking them would keep refusing orders after a successful unblock until the release's record was read; and a release record does not clear a local block there either: the local release comes before its record, and an earlier release's record would end a later block.

### Pre-Trade Validation Integration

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

### Matching Layer Processing — CLOB Cancellation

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

### Matching Layer Processing — RFQ Cancellation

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

### Admin API Extensions

Feature 021's admin API is extended with unblock operations:

#### REST Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/admin/kill-switch/session/{compId}/unblock` | Unblock session |
| `POST` | `/admin/kill-switch/firm/{firmId}/unblock` | Unblock firm |
| `POST` | `/admin/kill-switch/account/{accountId}/unblock` | Unblock account |
| `GET` | `/admin/kill-switch/blocked` | List all currently blocked targets |

#### FIX Admin Messages

| Operation | FIX Message |
|-----------|------------|
| Unblock session | `UserRequest` (35=BE), `UserRequestType=8` (vendor: UnblockSession) |
| Unblock firm | `UserRequest` (35=BE), `UserRequestType=9` (vendor: UnblockFirm) |
| Unblock account | `UserRequest` (35=BE), `UserRequestType=10` (vendor: UnblockAccount) |
| Query blocked targets | `UserRequest` (35=BE), `UserRequestType=11` (vendor: QueryBlocked) |

#### AdminCommand Extensions

| Value | Name | Route |
|-------|------|-------|
| 12 | `BLOCK_TARGET` | Session (direct) |
| 13 | `UNBLOCK_TARGET` | Session (direct) |
| 14 | `QUERY_BLOCKED` | Session (direct) |

### Block Independence

Session, firm, and account blocks are independent. Overlapping blocks are additive:

| Scenario | Block state |
|----------|------------|
| Session kill switch, then firm kill switch for same firm | Both blocks active; unblocking the session does not unblock the firm |
| Firm kill switch, then unblock one session in the firm | Session unblocked, but firm block still applies; session is still blocked |
| Account kill switch on account A, same session submits order for account B | Account B order accepted; account A order rejected |

The `isBlocked` check evaluates all three levels; any match results in rejection.

### Class Summary

| Class | Module | Description |
|-------|--------|-------------|
| `KillSwitchRegistry` | `market-session` | In-memory registry of blocked sessions/firms/accounts; thread-safe concurrent sets |
| `KillSwitchPreTradeCheck` | `market-session` | Step 0 in `PreTradeValidator`; queries `KillSwitchRegistry` |

All other components (admin API routing, matching-layer cancellation, RFQ cancellation) are handled by existing classes extended with kill switch support.

## Data Flow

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

### Unblock Flow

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

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Kill switch for unknown session/firm/account | Admin API returns NOT_FOUND; no block applied | Prevents operator errors from creating phantom blocks |
| Kill switch for already-blocked target | Idempotent — block remains active; resting orders cancelled; API returns OK | Safe for repeated invocation |
| Kill switch during auction uncrossing | Cancellation sequenced after uncross completes | Kill switch has a later sequence number; uncross is atomic |
| Kill switch and concurrent fill in SPSC queue | Fill delivered normally; only resting orders cancelled | Fill was already produced before kill switch was processed |
| Session layer restart while kill switch active | Topology A and the B and C command log: block lost; operator must re-issue. Matching cluster: the block is read back from a replica and holds | Session restart disconnects all clients; on a cluster the shards' records are the truth (ADR 059) |
| Matching cluster: an order of a blocked target accepted by a shard after the block | Its own gateway cancels it as soon as it reads the acceptance (the sweep) | The matching process refuses nothing for a block (ADR 054) |
| Matching cluster: a kill switch and its release sent through two gateways reach two shards in opposite orders | The target stays blocked (any shard holds it); `QUERY_BLOCKED` shows it; the operator releases again | Fails safe |

## Open Questions

- **Durable kill switch on a matching cluster: built (T-0587, ADR 059)** from the shards' records, with no database. Topology A and the B and C command log keep the in-memory registry.
- **v1.1 — Durable kill switch (hard kill), off a cluster:** Consider persisting `KillSwitchRegistry` state in a `kill_switch_blocks` Flyway-managed table (same DB as `market_trade_records`). This would make blocks survive unplanned session layer restarts and close the operator-reissue race window entirely. Not implemented in v1 because: (1) it adds a DB dependency to `market-session`, which is currently annotation-free and persistence-free; (2) it requires session layer startup to read DB before accepting FIX Logons; (3) Topology A has no DB and would need a fallback. Revisit when regulatory kill switch durability becomes a firm requirement. See dive analysis: `docs/reviews/2026-03-15-dives/T2-21-kill-switch-crash-recovery.md`.

## Acceptance Criteria

All acceptance criteria are defined in [requirements.md](requirements.md) (AC-KS-01 through AC-KS-33).
