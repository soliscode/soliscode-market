# Feature 005 — FIX Session: Requirements

> Design, tasks, and progress are [MISSING - NEEDS AUTHORING].
> Source: requirements F-01..F-05, F-12, S-01..S-04 from `docs/archive/design/01-overview.md`.
> For crash recovery and rolling update requirements, see [../014-session-ha/requirements.md](../014-session-ha/requirements.md).

---

## Session Management Requirements

| ID | Requirement |
|----|-------------|
| S-01 | Each participant connects over TCP with a distinct FIX session (SenderCompID / TargetCompID pair) |
| S-02 | Sessions enforce message sequence numbers; gaps trigger `ResendRequest` |
| S-03 | Heartbeats are sent and expected on a configurable interval (default 30 s) |
| S-04 | On `Logout`, the session is cleanly torn down and the participant's open orders are cancelled (cancel-on-disconnect) |
| S-05 | A `Logon` message with `ResetSeqNumFlag=Y` (tag 141) resets the per-session `ClOrdID` registry (the `clOrdId → orderId` secondary index in `OrderContextStore`), allowing previously used `ClOrdID` values to be reused in the new sequence. All other session state (open orders) is unaffected by this reset. |

## Order Entry Requirements

| ID | Requirement |
|----|-------------|
| F-01 | Accept `NewOrderSingle` (MsgType=D) for limit, market, IOC, FOK, stop, and stop-limit orders; supported `TimeInForce` (tag 59) values: Day (0), GTC (1), IOC (3), FOK (4), GTD (6). `HandlInst` (tag 21) is required on every `NewOrderSingle`; accepted value: `1` (Automated, no intervention). Missing or unsupported values produce `ExecType=Rejected, OrdRejReason=0, Text="Invalid HandlInst"` |
| F-02 | Accept `OrderCancelRequest` (MsgType=F) to cancel a resting order |
| F-03 | Accept `OrderCancelReplaceRequest` (MsgType=G) to modify price or quantity; time-priority behaviour on modification is configurable |
| F-04 | Reject malformed or unrecognised messages with a `Reject` (MsgType=3) |
| F-05 | Reject order entry for unknown symbols with an `ExecutionReport` OrdStatus=Rejected |
| F-12 | Stop-IOC and Stop-FOK order combinations are rejected at entry |

## Execution Report Requirements

| ID | Requirement |
|----|-------------|
| E-01 | Send `ExecutionReport` (MsgType=8) for every order state change: New, Partially Filled, Filled, Cancelled, Rejected |
| E-02 | Fill reports must include LastPx, LastQty, CumQty, LeavesQty, and AvgPx |
| E-03 | Both sides of a match receive their own execution report |
