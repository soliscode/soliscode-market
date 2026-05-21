# Feature 008 — Cancel-on-Disconnect: Design

## Summary

Cancel-on-Disconnect (CoD) automatically cancels all open orders for a FIX session when that session disconnects. The design covers: how disconnects are detected, the CancelAll dispatch protocol, how the reconnect is gated until cancellation is complete, how the reconnecting client recovers its order state, and how the market-close CancelAll race is prevented.

## Scope

**In scope:**
- Disconnect detection (clean Logout and unexpected TCP disconnect)
- CancelAll dispatch protocol (ordering of MPSC enqueue and SPSC discard)
- Reconnect gating via PendingCancelAll registry
- Client state recovery via FIX ResendRequest
- Market-close CancelAll race prevention
- SessionId reuse and wrap-around safety
- BookChanged coalescing during CancelAll
- Fill routing for old-session orders after reconnect (CoD=false)

**Out of scope:**
- FIX session-level mechanics (see [../005-fix-session/](../005-fix-session/))
- Persistence of CoD Cancelled ExecutionReports (see [../009-persistence/](../009-persistence/))

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Disconnect trigger scope | Both clean Logout and unexpected TCP disconnect trigger CoD if configured | QuickFIX/J fires `onLogout` in both cases; session layer does not distinguish |
| CancelAll vs SPSC discard ordering | CancelAll is written to MPSC queue first; SPSC routing removed after | Ensures all in-flight orders are captured before any new events could be routed to a dead SPSC |
| Reconnect gating | New Logon is rejected until all non-terminal orders from the previous sessionId have been resolved | Prevents clOrdId collision and ensures OrderContextStore is consistent before the new session uses it |
| Client state recovery | Standard FIX ResendRequest; audit-path consumer stores Cancelled ExecutionReports in QFJ message store | No proprietary reconnect state-sync protocol; reuses the existing QFJ gap-fill mechanism |
| SessionId reuse | Fresh 16-bit sessionId assigned at every Logon | Isolates old CancelAll from new session; prevents market-close CancelAll race |
| cancel-on-disconnect: false at market close | GTC orders are still cancelled by TradingScheduler's market-close CancelAll | CoD=false means only that disconnect does not trigger cancellation; market close is an independent trigger that applies regardless |

## Implementation Approach

### Disconnect Detection

QuickFIX/J fires `SessionHandler.onLogout()` for:
- Clean `Logout` (35=5) from the participant
- TCP-level disconnect (RST, timeout, socket close detected by QFJ heartbeat timer)

Both are treated identically by the session layer. No distinction is needed or made.

**Detection latency:** For a clean `Logout` (35=5), `onLogout` fires immediately — CoD completes within the next matching drain cycle (< 1 ms). For an unexpected TCP disconnect where no RST is received (network failure, silent NIC hang, firewall state expiry), detection latency is bounded by `HeartBtInt + HeartBtInt` worst case: one full heartbeat interval passes without a message, QFJ sends `TestRequest` (35=1), and one more interval passes without a reply before QFJ fires `onLogout`. At `HeartBtInt=30 s` (default): up to 60 seconds. At `HeartBtInt=5 s` (minimum): up to 10 seconds. This window can be bounded independently of `HeartBtInt` by configuring `market.sessions.tcp-keepalive-idle-seconds` (see architecture §5.3), which sets `TCP_KEEPIDLE` on each accepted connection and enables OS-level keepalive detection as a shorter out-of-band path.

### CancelAll Dispatch Protocol

On `onLogout()` for a session with `cancel-on-disconnect=true`:

1. **Snapshot active order count.** The session layer counts all non-terminal `OrderContext` entries for this `sessionId` in `OrderContextStore` and records this as `pendingCount`. If `pendingCount == 0` there are no open orders; skip steps 2-4 and proceed directly to teardown.

2. **Remove SPSC routing.** The session layer removes this session's SPSC queue reference from `SessionDispatcher`'s routing table. Any `MatchingEvent` arriving for this `sessionId` from this point forward is routed to the audit queue only.

3. **Enqueue CancelAll.** A `CancelAll` command (command type=4, session identity=`sessionId`) is written to the MPSC inbound queue with the next command sequence number.

4. **Register in PendingCancelAll.** The session layer adds an entry to the `PendingCancelAll` registry: `(senderCompId, targetCompId) -> pendingCount`. This entry gates the next Logon for this FIX session.

5. **QFJ session teardown** proceeds normally after step 4.

For sessions with `cancel-on-disconnect=false`, steps 2-4 are skipped; the SPSC reference is removed and the session is torn down without a CancelAll.

### Audit-Path Consumer Processing

When the `OrderManager` processes the `CancelAll` command, it iterates all orders for the session and produces `ExecType=Cancelled` (or no event if an order is already terminal). These events flow to the audit queue.

**Latency profile:** `CancelAll` is processed in a single unbounded pass on the matching thread — all `N` resting orders for the session are cancelled before the thread returns to the inbound queue. Estimated cost: `CancelAll latency ≈ N_resting_orders × per-cancel-cost-µs` (approximately 0.5–2 µs per cancel on reference hardware). For sessions holding large resting books (e.g. 500 resting orders), this can produce a ~250–1000 µs matching-thread pause. Operators should monitor the `queue.inbound.depth` metric after kill-switch or disconnect events; sustained high depth indicates a large CancelAll batch is in progress. This is a known design boundary for v1 — per-cycle bounded CancelAll draining (analogous to `stop-trigger-batch-size`) is a v2 candidate if operator experience reveals unacceptable inbound queue stalls.

**BookChanged coalescing:** During `CancelAll` processing, `BookChanged` events are suppressed. Each individual cancel modifies the book but does not emit a `BookChanged` event. After all cancels for a given instrument are complete, a single `BookChanged` event is emitted reflecting the final post-cancel book state. This reduces the event volume from O(N) to O(instruments) and eliminates intermediate snapshots that would show a partially-cancelled book. The same coalescing applies to market-close `CancelAll` issued by `TradingScheduler`.

The `AuditConsumer` (running on the audit thread) processes each terminal event for a disconnected session:

1. Looks up the `OrderContext` for the `orderId`.
2. Updates `OrderContext.status` to Cancelled (or Filled, if a racing fill arrived first).
3. Constructs the `ExecutionReport` FIX message.
4. Stores the report in the QFJ `MessageStore` under the session's sequence number (enabling later ResendRequest replay).
5. Decrements the `pendingCount` in the `PendingCancelAll` registry for this session.
6. When `pendingCount` reaches zero: removes the entry from `PendingCancelAll`, signalling the Logon gate.

A racing `ExecType=Fill` that precedes the CancelAll in the matching queue produces a Fill report instead of a Cancelled report; it is processed by the same path and counts toward resolution of the pending count.

### Logon Gating

`MarketAcceptor.onLogon()` checks the `PendingCancelAll` registry for the incoming session's `(senderCompId, targetCompId)` pair:

- **Entry present:** throw `RejectLogon`; the participant receives a `Logout` and must retry. QuickFIX/J will retry on its reconnect timer. This repeats until the registry entry is cleared.
- **No entry:** Logon proceeds normally; a fresh 16-bit `sessionId` is assigned.

The new `sessionId` is always freshly assigned regardless of whether the previous session had CoD enabled or disabled. This guarantees that the old `CancelAll(sessionId)` command targeting the old 16-bit value cannot affect orders placed in the new session.

**Wrap-around safety:** The 16-bit sessionId counter wraps after 65,535 Logons. On wrap, the allocator skips any sessionId that is still present in the live session map or the `PendingCancelAll` registry. This prevents a newly assigned sessionId from colliding with a session that is still draining CoD cancellation events.

### Client State Recovery on Reconnect

After the Logon gate clears and the new session is established:

1. The participant's FIX sequence numbers may have a gap (ExecType=Cancelled reports were generated while the session was down).
2. The participant sends a `ResendRequest` (35=2) for the missed sequence range.
3. QuickFIX/J replays the stored messages from its `MessageStore`, including the Cancelled ExecutionReports stored in step 4 above.
4. The participant receives one `ExecType=Cancelled` report per order that was cancelled by CoD.

No application-layer state sync is required. This is the standard FIX gap-fill mechanism.

### Market-Close CancelAll Race Prevention

`TradingScheduler` sends a `CancelAll` command for every **active** sessionId at market close. Because:

- Each Logon assigns a fresh sessionId
- Logon is gated until the previous session's CancelAll is fully processed

...it is impossible for a reconnecting client's new-session orders to be cancelled by the old session's CoD CancelAll. The old `CancelAll` targets the old sessionId; new orders carry the new sessionId.

The TradingScheduler's market-close CancelAll sends one `CancelAll` per currently active sessionId at the time of close. If a client has reconnected and placed orders on the new sessionId, the market-close CancelAll will cancel those too (which is correct -- market close cancels all sessions).

**Edge case: disconnect during market-close CancelAll window.** If a client disconnects at the same instant the market-close CancelAll is in flight:
- The market-close `CancelAll(sessionId)` and the CoD `CancelAll(sessionId)` for the same sessionId may both be in the MPSC queue.
- The `OrderManager` processes them sequentially; the second `CancelAll` finds no remaining orders and produces no events.
- The `pendingCount` is still resolved correctly because both Cancelled events count toward the snapshot taken at disconnect time.

**GTC orders for cancel-on-disconnect: false sessions.** These orders remain in the book after a disconnect. They are still cancelled at market close by the TradingScheduler's `CancelAll`. On the client's reconnect, the `EventLogCatchUpReader` (Topology B/C) or the standard ResendRequest path (Topology A) delivers any fills or cancels that occurred while the session was disconnected.

**Fill routing for old-session orders after reconnect (CoD=false).** When a CoD=false session reconnects, it receives a new `sessionId`. However, resting orders from the previous session carry the old `sessionId` in their `orderId`. When these orders fill, the `MatchingEvent` contains the old `orderId`. The session layer routes these events as follows:

1. `ExecutionReportBuilder` looks up the `OrderContext` by `orderId`. The `OrderContext` stores the original `(senderCompId, targetCompId)` pair, not the `sessionId`.
2. `SessionDispatcher` resolves the active SPSC queue for the `(senderCompId, targetCompId)` pair -- which now points to the new session's SPSC queue.
3. The `ExecutionReport` is delivered to the reconnected client on its new session with the original `ClOrdID`, `OrderID`, and correct cumulative quantities.

This works because SPSC routing is keyed on the FIX session identity `(senderCompId, targetCompId)`, not on the internal `sessionId`. The new session inherits routing for all `OrderContext` entries belonging to that FIX session identity.

## Data Flow

```mermaid
sequenceDiagram
    participant C as FIX Client
    participant SH as SessionHandler
    participant MPSC as MPSC Queue
    participant OM as OrderManager
    participant AQ as Audit Queue
    participant AC as AuditConsumer
    participant PCA as PendingCancelAll

    C->>SH: Logout / TCP disconnect
    SH->>SH: snapshot pendingCount
    SH->>SH: remove SPSC routing
    SH->>MPSC: CancelAll(sessionId)
    SH->>PCA: register(senderCompId, targetCompId, pendingCount)
    MPSC->>OM: CancelAll
    OM->>AQ: ExecType=Cancelled (per order)
    AQ->>AC: process terminal events
    AC->>AC: store ExecutionReport in MessageStore
    AC->>PCA: decrement pendingCount
    Note over PCA: pendingCount reaches 0
    PCA->>PCA: remove entry
    C->>SH: Logon (retry)
    SH->>PCA: check registry
    Note over SH: no entry -> Logon proceeds
    SH->>C: Logon accepted (fresh sessionId)
    C->>SH: ResendRequest
    SH->>C: Cancelled ExecutionReports (gap-fill)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Logon attempt during CancelAll processing | RejectLogon; client receives Logout; must retry | Prevents clOrdId collision and ensures OrderContextStore consistency |
| Racing fill before CancelAll | Fill report produced instead of Cancelled; counts toward pendingCount resolution | Correct order resolution; no duplicate reports |
| Double CancelAll (CoD + market close) | Second CancelAll finds no orders; produces no events | Idempotent; pendingCount resolved correctly |
| SessionId wrap-around | Allocator skips sessionIds in live session map or PendingCancelAll registry | Prevents collision with sessions still draining CoD events |
| No open orders at disconnect | pendingCount = 0; skip CancelAll; proceed directly to teardown | No unnecessary commands or registry entries |

## Open Questions

None
