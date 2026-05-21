# Feature 008 — Cancel-on-Disconnect: Requirements

> See [design.md](design.md) for design decisions and approach.

---

## Rules

### Rule S-04 — Cancel-on-Disconnect

On `Logout`, the session is cleanly torn down and the participant's open orders are cancelled (cancel-on-disconnect).

### Rule C-03 — Per-Session CoD Configuration

Each FIX session has individual configuration for cancel-on-disconnect behaviour; can be disabled per-session (e.g. GTC orders survive brief disconnects).

## Additional Context

From the system architecture data flow (S3.5 in [../../system/architecture.md](../../system/architecture.md)):

- QuickFIX/J fires an `onLogout` callback when a session disconnects
- The session layer encodes a `CancelAll(sessionId)` `MatchingCommand` and sends it to the matching layer via the inbound MPSC queue
- The `OrderManager` maintains a `sessionId -> [orderId]` index and cancels each order in the list. **The `sessionId → [orderId]` index includes stop-list orders (orders resting in `StopList`) as well as CLOB book orders. A `CancelAll(sessionId)` command cancels all resting stop orders for the session in addition to all CLOB resting orders. This ensures stop orders are not orphaned when a session disconnects.**
- Resulting `MatchingEvent`s (ExecType=Cancelled) are routed only to the off-critical-path audit queue (the session's SPSC queue is discarded once the session is torn down)
- If `cancel-on-disconnect: false` for a session, the `CancelAll` command is not sent on logout; orders remain resting in the book

## Design Decisions (resolved in design.md)

| Question | Decision |
|----------|----------|
| Unexpected disconnect vs. clean Logout | Both trigger CoD if configured; QFJ fires `onLogout` in both cases |
| CancelAll vs SPSC discard ordering | CancelAll is written to MPSC queue first; SPSC routing removed after. The resulting `ExecType=Cancelled` reports are written to the QFJ FileStore as part of normal outbound message processing before the SPSC is discarded, making them available for `ResendRequest` replay at reconnect (see also AC-FS-19) |
| Reconnect and cancelled order visibility | New Logon deferred until all pending orders resolved; client recovers Cancelled reports via FIX ResendRequest |
| `cancel-on-disconnect: false` and market close | When `gtc-carry-over=false` (default): GTC orders still cancelled at market close by TradingScheduler; CoD=false only exempts disconnect-triggered cancellation. When `gtc-carry-over=true`: GTC orders survive both disconnect and market close; they remain in the book across the business-day boundary and are re-validated at PRE_OPEN. |

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-COD-01 | Clean Logout triggers CancelAll for all open orders when CoD=true | Integration |
| AC-COD-02a | TCP disconnect simulated by socket close (FIN/ACK, no Logout) triggers CancelAll when CoD=true | Integration |
| AC-COD-02b | TCP disconnect simulated by heartbeat timeout (socket left open, no data sent for `2 × HeartBtInt`) triggers CancelAll when CoD=true; cancellation fires after QFJ heartbeat detection cycle completes | Integration |
| AC-COD-03 | No CancelAll is sent on disconnect when CoD=false | Unit |
| AC-COD-04 | Reconnect attempt for a session with pending CancelAll receives a Logout (RejectLogon) | Integration + Unit[^cod04] |
| AC-COD-05 | Reconnect succeeds after all CoD Cancelled events have been processed by the audit consumer | Integration + Unit[^cod05] |
| AC-COD-06 | Reconnecting client receives ExecType=Cancelled reports for CoD-cancelled orders via ResendRequest | Integration |
| AC-COD-07 | A racing fill (arriving before CancelAll is processed) resolves the order correctly; pendingCount is decremented by the Fill event | Unit |
| AC-COD-08 | New session after reconnect is assigned a fresh sessionId; orders from the old session are not affected | Unit |
| AC-COD-09 | Two CancelAll commands for the same sessionId (CoD + market close) are handled idempotently; no duplicate reports | Integration |
| AC-COD-10 | Sessions with CoD=false and `gtc-carry-over=false`: GTC orders cancelled at market close by TradingScheduler | Integration |
| AC-COD-11 | Sessions with CoD=false and `gtc-carry-over=true`: GTC orders survive market close and remain in the book at next-day PRE_OPEN | Integration |
| AC-COD-12 | Sessions with CoD=true and `gtc-carry-over=true`: GTC orders are cancelled on session disconnect; they do not carry over | Integration |
| AC-COD-13 | `PendingCancelAllRegistry` blocks reconnection until `decrementAndClearIfZero` reaches zero (multi-shard CancelAll completion semantics) | Unit[^cod13] |
| AC-COD-14 | `PendingCancelAllRegistry.decrementBySessionId` follows the same blocking semantics as the CompID-based decrement | Unit[^cod14] |
| AC-COD-15 | Independent CompID pairs do not share blocking state in `PendingCancelAllRegistry` | Unit[^cod15] |

[^cod04]: Unit: `PendingCancelAllRegistryTest.should_blockReconnect_untilDecrementReachesZero`.
[^cod05]: Unit: `PendingCancelAllRegistryTest.should_blockReconnect_untilDecrementReachesZero`
    (final decrement clears the entry, unblocking reconnect).
[^cod13]: Unit: `PendingCancelAllRegistryTest.should_blockReconnect_untilDecrementReachesZero`.
[^cod14]: Unit: `PendingCancelAllRegistryTest.should_blockReconnect_untilDecrementBySessionIdReachesZero`.
[^cod15]: Unit: `PendingCancelAllRegistryTest.should_isolateBlocking_acrossCompIdPairs`.

## Configuration

> **CancelAll worst-case latency:** CancelAll for a session with N resting orders produces N `CancelledEvent` entries in the event log. At 10,000 orders, this is approximately 10,000 × 5 µs = 50 ms of matching thread time at the per-order cancel cost. Operators should be aware that CancelAll on a large book is a bulk operation and may briefly delay other commands in the sequencer queue.

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.sessions[].cancel-on-disconnect` | boolean | `true` | Whether disconnect triggers CancelAll for this session |
| `market.sessions.tcp-keepalive-idle-seconds` | integer | `10` | Sets `TCP_KEEPIDLE` on each accepted FIX connection; enables `SO_KEEPALIVE` when > 0. The OS sends keepalive probes after this many idle seconds and declares the peer dead within approximately `tcp-keepalive-idle-seconds + (tcp_keepalive_intvl × tcp_keepalive_probes)` — typically +3–5 s using OS defaults. Bounds unexpected-disconnect CoD latency to `min(2 × HeartBtInt, tcp-keepalive-idle-seconds + ~5 s)`. Set `0` to disable. For production deployments `tcp-keepalive-idle-seconds ≤ HeartBtInt` is recommended. |

## Edge Cases

- Logon during CancelAll processing: client receives Logout (RejectLogon); must retry after all pending orders resolved
- Racing fill arriving before CancelAll is processed: fill resolves the order; counts toward resolution of pendingCount
- Double CancelAll (CoD + market close for same sessionId): second CancelAll finds no remaining orders; produces no events; pendingCount still resolved correctly
- GTC orders with CoD=false and `gtc-carry-over=false`: remain in book after disconnect; cancelled at market close by TradingScheduler
- GTC orders with CoD=false and `gtc-carry-over=true`: remain in book after disconnect AND survive market close / EOD cut; re-validated at next-day PRE_OPEN
- GTC orders with CoD=true and `gtc-carry-over=true`: cancelled on disconnect (CoD takes precedence); carry-over is inactive when the session tears down
- Fill routing for old-session orders after reconnect (CoD=false): `ExecutionReportBuilder` looks up `OrderContext` by `orderId`; `SessionDispatcher` resolves active SPSC queue for `(senderCompId, targetCompId)` pair; report delivered to reconnected client on new session
- Disconnect during market-close CancelAll window: both CoD and market-close CancelAll may be in MPSC queue; processed sequentially; second finds no remaining orders
- **QFJ session identity vs. internal sessionId after reconnect:** QFJ FileStore keying and gap-fill replay are based on the `(SenderCompID, TargetCompID)` pair, not the internal 16-bit sessionId. After a CoD disconnect and reconnect, a new internal sessionId is assigned; however, the QFJ FileStore correctly associates stored `ExecType=Cancelled` reports with the reconnecting session because the `(SenderCompID, TargetCompID)` pair is unchanged. Implementers must not assume the internal sessionId change breaks FileStore replay.
- SessionId wrap-around (65,535 Logons): allocator skips any sessionId still in live session map or PendingCancelAll registry
- **CoD gate independence from RFQ PendingWithdrawAll:** The CoD `PendingCancelAll` gate (order-entry port) and the `PendingWithdrawAll` gate (RFQ port, Feature 011) are independent per-session states. A disconnect on the order-entry port triggers `PendingCancelAll` for that session's limit orders but does not affect any concurrent RFQ sessions from the same participant, and vice versa. No cross-gate dependency exists.
- **Stop trigger + CoD race (known, FIFO-correct):** If a stop order triggers at the same instant the session disconnects, both a `CancelAll(sessionId)` command and a stop-trigger synthetic command may be queued in the MPSC command channel concurrently. The MPSC queue is FIFO: whichever command reaches the matching thread first is processed first. Two orderings are possible: (a) stop trigger first — the client receives `ExecType=New` (stop converted to market/limit) followed by `ExecType=Cancelled` (CoD); (b) CancelAll first — the stop order is cancelled before it can trigger, and the client receives only `ExecType=Cancelled`. In both cases the resulting state is correct and fully reported. A client reconnecting via `ResendRequest` may see `ExecType=New` → `ExecType=Cancelled` for a stop that triggered but was then immediately CoD-cancelled — this sequence is valid FIX behaviour and does not indicate a matching error. **Client integration note (sequencing risk):** A client receiving `ExecType=Cancelled` immediately after `ExecType=New` must not interpret the Cancelled as an order rejection. Clients must inspect `Text` (tag 58) to distinguish CoD cancellations (`Text="Cancel on disconnect"`) from error-driven cancellations. CoD-cancelled `ExecutionReport` messages never carry `OrdRejReason` (tag 103); a Cancelled report with no `OrdRejReason` and `Text` indicating disconnect is the canonical CoD signal. See also Feature 007 for stop-trigger report ordering.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [005 -- FIX Session](../005-fix-session/) | CoD dispatch triggered from session layer on Logout/disconnect |
| [004 -- Pre-Trade Checks](../004-pre-trade-checks/) | TradingScheduler market-close CancelAll reuses same mechanism |
| [006 -- Market Data](../006-market-data/) | BookChanged coalescing during CancelAll (single event per instrument after all cancels) |
| [009 -- Persistence](../009-persistence/) | CoD Cancelled ExecutionReports stored in QFJ FileStore for gap-fill replay |
