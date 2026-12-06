# Feature 020 — Kill Switch: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/constitution.md](../../system/constitution.md) §2 for scope.
> Depends on: Feature 008 (cancel-on-disconnect), Feature 021 (operator admin API).
> Interacts with: Feature 004 (pre-trade checks), Feature 011 (RFQ engine).

---

## Rules

### Rule KS-1 — Kill Switch Overview

The kill switch is an operator-initiated action that instantly cancels all resting orders (CLOB and RFQ) for a target session, firm, or account, blocks new order entry from the target, and notifies affected participants. It is distinct from cancel-on-disconnect (Feature 008, triggered by session disconnect) and halt (Feature 016, instrument-level trading suspension).

The kill switch is triggered via the Operator Admin API (Feature 021) and flows through the sequencer for deterministic ordering relative to order flow.

### Rule KS-2 — Kill Switch Granularity

Three kill switch scopes are supported:

| Scope | Target | Cancels | Blocks |
|-------|--------|---------|--------|
| **Session** | Single FIX session (`sessionId`) | All resting orders for that session | New orders from that session |
| **Firm** | All sessions belonging to a firm (`firmId`) | All resting orders for all sessions in the firm | New orders from all sessions in the firm |
| **Account** | Single account (`accountId`) across all sessions | All resting orders with that accountId | New orders with that accountId (sessions remain open for other accounts) |

### Rule KS-3 — Distinct Command Type

The kill switch uses distinct command types (`KILL_SWITCH_SESSION`, `KILL_SWITCH_FIRM`, `KILL_SWITCH_ACCOUNT`) separate from the `CancelAll` command used by cancel-on-disconnect (Feature 008). This allows the matching layer and audit trail to distinguish operator-initiated kill switches from disconnect-triggered cancellations.

### Rule KS-4 — Sequencer Routing

Kill switch commands are routed through the sequencer (via the admin API's `AdminTransport` → sequencer path defined in Feature 021, Rule AD-3). The sequencer assigns a sequence number and appends the command to the log. This guarantees:

- The kill switch is applied at a deterministic point in the order flow
- Primary and standby matching processes apply it at the same sequence position
- All orders submitted before the kill switch sequence number are processed normally
- All orders submitted after are rejected (if from a blocked target)

> **On a matching cluster (T-0587, ADR 059 §3):** the matching process holds no block and refuses nothing for one. The promise holds in this form: an order of a blocked target that a gateway admitted before it read the block's record, and that a shard accepted after the block, is accepted, and then cancelled by its own gateway as soon as the gateway reads the acceptance (the sweep, Rule KS-14). Between the two it is on the book and can trade. In log order the block is exact once each gateway has read it.

### Rule KS-5 — CLOB Order Cancellation

When the matching layer processes a kill switch command, `OrderManager` cancels all resting orders (in the order book and stop list) for the target:

| Scope | Index used |
|-------|-----------|
| Session | `sessionId → [orderId]` (existing, from Feature 008) |
| Firm | `firmId → [orderId]` (new, added by Feature 021) |
| Account | `accountId → [orderId]` (new, added by Feature 021) |

Each cancelled order produces an `ExecType=Cancelled` event. The engine's cancel carries no text; a cancel of the sweep (Rule KS-14) carries `Text="Kill switch"` (or `"Breach level"`) when its gateway builds the report live (T-0587). Events are routed to the session's SPSC queue (if the session is still connected) and to the audit queue.

### Rule KS-6 — RFQ Cancellation

When the kill switch fires, in-flight RFQ sessions involving the target are also cancelled:

| Target role | Action |
|------------|--------|
| Requester (session/firm/account matches) | RFQ session transitions to CANCELLED; all invited dealers receive `QuoteStatusReport` with `QuoteStatus=17` (Cancelled); requester receives `QuoteStatusReport` with `QuoteStatus=17` |
| Dealer (session/firm/account matches) | Dealer's quote is withdrawn from all RFQ sessions where they have an active quote; `QuoteStatusReport` with `QuoteStatus=11` (PassedDealerWithdrawn) sent to the dealer; remaining dealers and requester are unaffected (RFQ continues without the withdrawn dealer) |

RFQ cancellation is handled by routing a `KILL_SWITCH_RFQ` event from the matching layer to the RFQ engine via the session layer. The RFQ engine processes it on the RFQ command consumer thread.

> **Not built.** No `KILL_SWITCH_RFQ` event exists, and QuoteStatus 17 and 11 are not FIX 4.4's. What is built (T-0308, Feature 011 Rule RK): a killed or suspended party can't request, quote or accept, and a killed or suspended dealer's live quotes are withdrawn (QuoteStatusReport 297=6, "Withdrawn by the venue") when an acceptance or AUTO_BEST reaches one of them, not when the kill switch fires. A killed requester's open RFQs stay open; its acceptances are refused.

### Rule KS-7 — Cancellation Order

When the kill switch fires for a target with orders:

1. The `TradingSessionStatus` notification is sent first (Rule KS-10)
2. CLOB order cancellations are processed (producing individual `ExecType=Cancelled` events)
3. RFQ cancellations are processed

The notification is sent before cancellations so the participant understands the cause before receiving the flood of cancel reports.

### Rule KS-8 — Order Entry Blocking

After the kill switch fires, new order entry from the target is blocked. The blocking mechanism depends on the scope:

| Scope | Blocking mechanism |
|-------|-------------------|
| Session | `KillSwitchRegistry` in session layer adds `sessionId` to blocked set; `PreTradeValidator` rejects at a new step (before step 1) |
| Firm | `KillSwitchRegistry` adds `firmId` to blocked set; `PreTradeValidator` rejects based on `FirmRegistry` lookup |
| Account | `KillSwitchRegistry` adds `accountId` to blocked set; `PreTradeValidator` rejects based on `AccountRegistry` lookup |

Rejection: `ExecutionReport` with `ExecType=Rejected`, `OrdRejReason=0`, `Text="Kill switch active — order entry blocked for {scope}: {id}"`.

> **As built:** `OrdRejReason=2` (the FIX preset's code for `KILL_SWITCH_ACTIVE`, ADR 021) and `Text="Kill switch active: order entry blocked"`, with no scope or id; a replace gets an `OrderCancelReject` with `CxlRejReason=99` and the same text ([api-contracts.md](../../system/api-contracts.md), "Kill switch and breach-level refusals"; checked in T-0587).

For account-level blocking, the session remains connected and can submit orders for other accounts. Only orders with the blocked `accountId` are rejected.

### Rule KS-9 — Blocking Applies to All Order Types

When a target is blocked by the kill switch:

- `NewOrderSingle` → rejected
- `OrderCancelReplaceRequest` → rejected (`OrderCancelReject`)
- `QuoteRequest` → rejected (`BusinessMessageReject`)
- `Quote` → rejected (`BusinessMessageReject`)

`OrderCancelRequest` is **accepted** even when blocked — participants must be able to cancel any resting orders that were submitted between the kill switch command being issued and the block taking effect (race window).

### Rule KS-10 — Unblock via Admin API

Blocked targets are unblocked only via an explicit operator action through the admin API (Feature 021):

- `POST /admin/kill-switch/session/{compId}/unblock`
- `POST /admin/kill-switch/firm/{firmId}/unblock`
- `POST /admin/kill-switch/account/{accountId}/unblock`

Unblock commands are routed to the session layer directly (not through the sequencer — blocking is a session-layer concern). The `KillSwitchRegistry` removes the target from the blocked set.

There is no automatic unblock. The operator must explicitly re-enable order entry.

### Rule KS-11 — Participant Notification

> **Not built.** No `TradingSessionStatus` is sent when a kill switch fires: the notifier has no production wiring. Checked in T-0587, which adds no session notice for breach levels either (ADR 059 §5): FIX 4.4's `TradSesStatus` has no value for a firm's block, and the refusals' texts say why.

When the kill switch fires, each affected session receives a `TradingSessionStatus` (35=h) with:

- `TradSesStatus=3` (SecurityTradingNotAllowed)
- `Text` indicating scope and cause:
  - Session-level: `"Kill switch activated — order entry blocked for session"`
  - Firm-level: `"Kill switch activated — order entry blocked for firm {firmId}"`
  - Account-level: `"Kill switch activated — order entry blocked for account {accountId}"`

This notification is sent **before** the individual cancel reports (Rule KS-7).

### Rule KS-12 — Unblock Notification

> **Not built** (as Rule KS-11).

When an operator unblocks a target, each affected session receives a `TradingSessionStatus` (35=h) with:

- `TradSesStatus=17` (ReadyToTrade)
- `Text="Kill switch released — order entry resumed for {scope}: {id}"`

### Rule KS-13 — Registry Persistence

`KillSwitchRegistry` state (which sessions/firms/accounts are blocked) is held in memory in the session layer. On session layer restart:

- The registry starts empty (no targets are blocked)
- If a kill switch was active before the restart, the operator must re-issue it after restart if blocking is still required

This is acceptable because a session layer restart already disconnects all clients; the operator has full control during the reconnection window.

This holds for Topology A and the B and C command log. **On a matching cluster (T-0587, ADR 059 §6) blocks come from the log and outlive a restart:**

- After a kill switch, a release or a breach level is applied, each shard writes a record of it to its output, with session 0, so that every gateway reads it.
- Every gateway keeps, for each target and shard, what that shard's last record of it said. A target is blocked on a gateway if **any** shard holds it blocked. So a kill switch sent through one gateway holds on every gateway.
- The aggregation replicas keep the same blocks from the records, and a gateway's read-back carries them: a gateway that starts or takes over installs them before it opens its acceptor, without the operator.
- A local `BLOCK_TARGET` still blocks the gateway it reaches at once (Rule KS-14). A shard's release record of the target clears it there too: the record wins, so a release sent through another gateway ends it everywhere.
- Kill switches have no single writer: a kill switch through one gateway and a release through another can reach two shards in opposite orders, which leaves the target blocked (any shard). It fails safe; the operator sees it in `QUERY_BLOCKED` and sends the release again.

### Rule KS-14 — Registry and Kill Switch Command Synchronization

The kill switch command flows through the sequencer to the matching layer (for cancellation), and the block is applied in the session layer. These are separate processes in Topology B/C. The block must take effect **before** the matching layer processes the kill switch command, to prevent new orders from the target from being accepted during the cancellation window.

The admin process sends two messages in sequence:
1. `BLOCK_TARGET` → session layer (via `AdminTransport`, direct) — adds the target to `KillSwitchRegistry` and sends the `TradingSessionStatus` notification
2. `KILL_SWITCH_*` → sequencer (via `AdminTransport`) — cancels resting orders

Step 1 completes (blocking is active) before step 2 is sent. This guarantees no new orders slip through.

**On a matching cluster (T-0587, ADR 059 §3 and §5)** step 1 blocks only the gateway that the admin reached; other gateways learn of the block from the shards' records of step 2, each in its own time. So a second step closes the window:

1. **The block from the records.** Every gateway applies the block from the shards' records, as Rule KS-13 says.
2. **The sweep.** A shard holds a target blocked from the record that began its block, without a break (a repeat does not move it; a release ends it). Each gateway cancels at once each of **its own** orders of the target whose acceptance record in that shard comes after that record: it was admitted before the gateway knew of the block, and would have been refused in log order. The cancel is the venue's (as an expiry's): it does not go through step 0, so a firm at `halt` does not stop it. A cancel that cannot be queued is tried again; one the engine refuses while the client's replace is outstanding is sent again when the replace is answered. Only the order's own gateway cancels it, so nothing races with a release: an order accepted after a shard's release record is not swept. At a read-back the same rule runs over the open orders read back, against their origin records.

The order of each shard's records is the barrier: no time bound and no resend of the block are needed. Breach levels at `reject-new` or stronger (Feature 018 Rule BL-1) are swept the same way.

### Rule KS-15 — Partial Kill Switch Recovery

If the admin process crashes between step 1 (`BLOCK_TARGET` sent and acknowledged) and step 2 (`KILL_SWITCH_*` sent to sequencer), the system is left in an inconsistent state: the target is blocked at the session layer but resting orders have not been cancelled.

**Detection:** The admin audit log (Rule AD-14) records each step as a separate structured entry. On admin process restart, an operator (or automated recovery script) can detect the partial state by querying:
1. `GET /admin/kill-switch/blocked` — lists all currently blocked targets
2. For each blocked target, check whether a corresponding `KILL_SWITCH_*` command was sequenced (audit log or query matching-layer state)

If a target is blocked but no corresponding kill switch was sequenced, the kill switch is incomplete.

**Recovery procedure:**
1. Re-issue the kill switch for the affected target via the admin API (`POST /admin/kill-switch/{scope}/{id}`). This is safe because the kill switch command is idempotent at the matching layer — if there are no resting orders to cancel, the matching layer no-ops and returns `OK`.
2. Alternatively, if the operator determines the block is no longer needed (e.g., the incident has been resolved), issue an unblock (`POST /admin/kill-switch/{scope}/{id}/unblock`) to remove the stale block.

**Startup check (recommended):** On admin process startup, `AdminProcessStartupCheck` should query the blocked-targets list and emit a WARN-level log entry for each blocked target, prompting the operator to verify that the corresponding kill switch completed. This is a diagnostic aid, not an automatic recovery — the operator decides whether to re-issue the kill switch or unblock.

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-KS-01 | Session kill switch: all resting CLOB orders cancelled | Integration + Unit[^ks01] |
| AC-KS-02 | Session kill switch: new orders rejected with "Kill switch active" | Integration + System[^ks02] |
| AC-KS-03 | Session kill switch: OrderCancelRequest accepted while blocked | Unit + System[^ks03] |
| AC-KS-04 | Firm kill switch: all orders for all sessions in firm cancelled | Integration + Unit + System[^ks04] |
| AC-KS-05 | Firm kill switch: new orders from any session in firm rejected | Integration + System[^ks05] |
| AC-KS-06 | Account kill switch: all orders with that accountId cancelled | Integration + Unit[^ks06] |
| AC-KS-07 | Account kill switch: orders with different accountId on same session accepted | Unit |
| AC-KS-08 | TradingSessionStatus notification sent before cancel reports (**not built**, Rule KS-11) | Integration |
| AC-KS-09 | Notification Text includes scope and identifier (**not built**, Rule KS-11) | Unit |
| AC-KS-10 | Unblock via admin API: orders accepted again | Integration + System[^ks10] |
| AC-KS-11 | Unblock notification (TradSesStatus=17) sent to affected sessions (**not built**, Rule KS-12) | Integration |
| AC-KS-12 | No automatic unblock — block persists until operator action | Integration |
| AC-KS-13 | Kill switch cancels in-flight RFQ sessions for affected requester | Integration |
| AC-KS-14 | Kill switch withdraws quotes from affected dealer in active RFQs | Integration |
| AC-KS-15 | Kill switch uses distinct command type from CancelAll (Feature 008) | Unit |
| AC-KS-16 | Block applied before sequencer processes kill switch (no race window) | Integration |
| AC-KS-17 | Kill switch for already-blocked target is idempotent | Unit |
| AC-KS-18 | Firm block and session block are independent — unblocking one does not unblock the other | Unit |
| AC-KS-19 | Kill switch during auction: cancellation sequenced after uncrossing | Integration |
| AC-KS-20 | Concurrent fill in SPSC queue delivered normally; only resting orders cancelled | Integration |
| AC-KS-21 | Session reconnect after kill switch: session remains blocked | Integration |
| AC-KS-22 | Market close does not unblock a kill-switched target | Integration |
| AC-KS-23 | Kill switch for unknown target returns NOT_FOUND | Unit |
| AC-KS-24 | Kill switch blocking checked before all other pre-trade checks | Unit |
| AC-KS-25 | Topology A and the B and C command log: on session layer restart, `KillSwitchRegistry` contains no blocks; a WARN is emitted at startup listing the cleared state; all `kill-switch.blocked.*` gauges read zero | Integration |
| AC-KS-26 | Topology A and the B and C command log: a participant blocked before an unplanned session layer restart can reconnect via FIX Logon without being rejected — restart-cleared-block is a documented v1 limitation, not a silent failure | Integration |
| AC-KS-27 | Admin process startup emits WARN for each currently blocked target (partial kill switch detection) | Integration |
| AC-KS-28 | Audit log records both `BLOCK_TARGET` and `KILL_SWITCH_*` as separate entries so partial execution is diagnosable | Unit |
| AC-KS-29 | Kill switch isolation: blocking one firm does not block another firm — verified end-to-end with two FIX clients | System[^ks29] |
| AC-KS-30 | `OrderManager.cancelAllForSession/Firm/Account` indexes are emptied and the `OrderStatePool` releases entries cleanly so `liveOrderCount` returns to zero | Unit[^ks30] |
| AC-KS-31 | Matching cluster: a kill switch issued through gateway 1 holds on gateway 2, survives gateway 2's restart, and is released through gateway 2 (T-0587) | System |
| AC-KS-32 | Matching cluster: a gateway's own order of a blocked target accepted after the block's record in that shard is cancelled; one accepted after the release is not; another gateway's order is left to it; the same over a read-back (T-0587) | Unit |
| AC-KS-33 | Matching cluster: a shard's release record clears a local `BLOCK_TARGET` (T-0587) | Unit |

[^ks01]: Unit: `OrderManagerKillSwitchCancelTest.shouldCancelAllForSessionAndEmptyIndexes`.
[^ks02]: System: `KillSwitchSystemTest.killSwitchFirmBlocksNewOrdersAllowsCancels`
    (the firm-level block reaches PreTradeValidator step 0 the same way the
    session-level block does).
[^ks03]: System: `KillSwitchSystemTest.killSwitchFirmBlocksNewOrdersAllowsCancels`
    (the cancel half of the same scenario).
[^ks04]: Unit: `OrderManagerKillSwitchCancelTest.shouldCancelAllForFirmAcrossSessions`;
    System: `KillSwitchSystemTest.killSwitchFirmCancelsAllOpenFirmOrders`.
[^ks05]: System: `KillSwitchSystemTest.killSwitchFirmBlocksNewOrdersAllowsCancels`.
[^ks06]: Unit: `OrderManagerKillSwitchCancelTest.shouldCancelAllForAccountAcrossSessionsAndFirms`.
[^ks10]: System: `KillSwitchSystemTest.killSwitchLiftRestoresOrderEntry`.
[^ks29]: System: `KillSwitchSystemTest.killSwitchDoesNotAffectOtherFirms`.
[^ks30]: Unit: `OrderManagerKillSwitchCancelTest.shouldReleasePoolEntriesWhenCancelAllForSession`,
    `shouldHandleEmptyIndexWhenCancelAllForUnknownSession`.

## Configuration

No dedicated configuration keys. The kill switch is always available as an operator action via the admin API. The admin API configuration (Feature 021) governs access.

## Edge Cases

- Kill switch for session with no open orders: Block is applied; no cancel events produced; notification still sent.
- Kill switch for unknown session/firm/account: Admin API returns `NOT_FOUND`; no block applied.
- Kill switch for already-blocked target: Idempotent — block remains active; any new resting orders (from the race window) are cancelled; admin API returns OK.
- Firm-level kill switch when one session is already session-blocked: Firm block is added; both blocks are active; unblocking the session does not unblock the firm (and vice versa).
- Account-level kill switch when the account spans multiple firms: All sessions using that account are affected regardless of firm.
- OrderCancelRequest from a blocked session: Accepted (Rule KS-9).
- Kill switch during auction uncrossing: Cancellation is sequenced after the uncrossing completes (it has a later sequence number); orders that filled in the auction are not reversed.
- Kill switch and concurrent fill: If a fill is in flight (already in the SPSC queue) when the kill switch is processed, the fill is delivered normally; only resting orders at the time the matching layer processes the kill switch are cancelled.
- Session layer restart while kill switch is active: Block is lost in Topology A and the B and C command log; operator must re-issue if needed. On a matching cluster it holds, from the shards' records (Rule KS-13).
- Unblock a target that is not blocked: Admin API returns OK (idempotent).
- Kill switch for a session that then disconnects: Block remains in `KillSwitchRegistry` keyed by `(senderCompId, targetCompId)`; when the session reconnects, it is still blocked until explicitly unblocked.
- Market close while kill switch is active: `TradingScheduler` sends `CancelAll` per session as normal; kill switch block remains active (market close does not unblock).
- Admin process crash between `BLOCK_TARGET` and `KILL_SWITCH_*`: Target is blocked but resting orders not cancelled. On admin restart, operator must re-issue the kill switch or unblock the target (Rule KS-15).

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [008 — Cancel-on-Disconnect](../008-cancel-on-disconnect/requirements.md) | Kill switch uses distinct command types; both can fire for the same session; matching layer handles each idempotently |
| [016 — Market Phases](../016-market-phases-auctions/requirements.md) | Kill switch is independent of instrument state; targets participants, not instruments; both can be active simultaneously |
| [004 — Pre-Trade Checks](../004-pre-trade-checks/requirements.md) | Kill switch blocking is checked before all other pre-trade checks (new step 0 in validation order) |
| [021 — Operator Admin API](../021-operator-admin-api/requirements.md) | Kill switch is triggered via the admin API |
| [027 — Rate Limiting](../027-rate-limiting/requirements.md) | Kill switch blocking supersedes rate limiting; if blocked, the order is rejected before rate limit tokens are consumed |
| [011 — RFQ Engine](../011-rfq-engine/requirements.md) | Kill switch cancels in-flight RFQ sessions for affected targets |
