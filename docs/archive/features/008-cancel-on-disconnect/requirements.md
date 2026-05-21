# Feature 008 — Cancel-on-Disconnect: Requirements

> Design: [design.md](design.md)
> Source: requirement S-04 from `docs/archive/design/01-overview.md`; TBD references in `docs/archive/design/feature-specs/02-order-lifecycle.md` §2.2.

---

## Cancel-on-Disconnect Requirements

| ID | Requirement |
|----|-------------|
| S-04 | On `Logout`, the session is cleanly torn down and the participant's open orders are cancelled (cancel-on-disconnect) |
| C-03 | Each FIX session has individual configuration for cancel-on-disconnect behaviour; can be disabled per-session (e.g. GTC orders survive brief disconnects) |

## Additional Context

From the system architecture data flow (§3.5 in [../../system/architecture.md](../../system/architecture.md)):

- QuickFIX/J fires an `onLogout` callback when a session disconnects
- The session layer encodes a `CancelAll(sessionId)` `MatchingCommand` and sends it to the matching layer via the inbound MPSC queue
- The `OrderManager` maintains a `sessionId → [orderId]` index and cancels each order in the list
- Resulting `MatchingEvent`s (ExecType=Cancelled) are routed only to the off-critical-path audit queue (the session's SPSC queue is discarded once the session is torn down)
- If `cancel-on-disconnect: false` for a session, the `CancelAll` command is not sent on logout; orders remain resting in the book

## Design Decisions (resolved in design.md)

| Question | Decision |
|----------|----------|
| Unexpected disconnect vs. clean Logout | Both trigger CoD if configured; QFJ fires `onLogout` in both cases |
| CancelAll vs SPSC discard ordering | CancelAll is written to MPSC queue first; SPSC routing removed after |
| Reconnect and cancelled order visibility | New Logon deferred until all pending orders resolved; client recovers Cancelled reports via FIX ResendRequest |
| `cancel-on-disconnect: false` and market close | GTC orders still cancelled at market close by TradingScheduler; CoD=false only exempts disconnect-triggered cancellation |
