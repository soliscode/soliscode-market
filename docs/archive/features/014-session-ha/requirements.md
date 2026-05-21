# Feature 014 — Session Layer High Availability: Requirements

> See [../../system/architecture.md](../../system/architecture.md) §3.12 for crash recovery and rolling update sequence diagrams.
> Related base session requirements: [../005-fix-session/requirements.md](../005-fix-session/requirements.md).
> Related persistence requirements: [../009-persistence/requirements.md](../009-persistence/requirements.md) §P-08, §P-10.

---

## Crash Recovery

| ID | Requirement |
|----|-------------|
| SL-01 | On restart, the session layer rebuilds `OrderContextStore` by replaying its Chronicle Queue append log from the beginning; this is a hard correctness requirement — partial recovery is not acceptable |
| SL-02 | The session layer maintains a durable event log watermark recording the last matching-layer event log position successfully processed; the watermark is updated and persisted after each event batch and survives process restart |
| SL-03 | On restart, after `OrderContextStore` rebuild, the session layer reads the matching layer's event log from the last-known watermark position and processes all `MatchingEvent`s that arrived during the outage; the resulting `ExecutionReport` messages are stored in the QFJ message store so that reconnecting clients can retrieve fills via standard `ResendRequest` |
| SL-04 | The session layer gates all new `Logon` requests until `OrderContextStore` rebuild and event log catch-up are both complete; the matching layer continues processing during this window and any fills produced accumulate in the event log for catch-up |
| SL-05 | QFJ FIX session state (sequence numbers, sent message store) is persisted by the QFJ file-backed session store; on restart the QFJ state is loaded before accepting `Logon` requests, enabling correct sequence number resynchronisation with `ResendRequest` / `SequenceReset` |

---

## Rolling Update — Quiescence-Gated Planned Shutdown

| ID | Requirement |
|----|-------------|
| SL-06 | For planned updates, the session layer supports a quiescence-gated mode: the operator signals update intent and the session layer waits for a quiescence window before initiating graceful shutdown |
| SL-07 | Upon entering quiescence-waiting mode, the session layer stops accepting new `Logon` requests; existing connected sessions continue operating normally and may continue submitting orders |
| SL-08 | Quiescence is defined as all of the following conditions holding simultaneously for at least `market.session.quiescence.min-quiet-seconds`: (a) zero new `MatchingCommand`s submitted to the sequencer; (b) zero active non-terminal `RfqSession`s; (c) all per-session outbound `MatchingEvent` queues empty |
| SL-09 | The `QuiescenceMonitor` reports which specific conditions are blocking quiescence (command rate, active RFQ count, queue depth) as observable metrics and structured log entries; this is the operator's primary diagnostic tool during the quiescence-waiting period |
| SL-10 | A configurable max-wait timeout governs how long the system waits for quiescence before taking fallback action: `market.session.quiescence.max-wait-seconds` (0 = unlimited); `market.session.quiescence.timeout-action` = `ALERT` (emit alert and continue waiting — operator must intervene) or `FORCE` (immediately proceed with graceful logout regardless of current activity) |
| SL-11 | When quiescence is achieved (or forced after timeout), the session layer sends FIX `Logout` to all active sessions, waits for all connections to close, records the current event log position as the new watermark, and shuts down cleanly |

---

## Rolling Update — Unplanned Failover (Primary Crash)

| ID | Requirement |
|----|-------------|
| SL-12 | A session layer crash does not affect the matching layer; resting orders and stop orders remain active in the matching layer and continue to match while the session layer is unavailable |
| SL-13 | On restart after crash, the session layer executes the standard crash recovery sequence (SL-01..SL-05) before accepting `Logon` requests; quiescence gating does not apply to crash recovery |
| SL-14 | Clients detect the crash via TCP disconnect; they reconnect after the session layer restarts and complete FIX sequence number resynchronisation; fills that arrived during the outage are available in the QFJ message store for `ResendRequest` delivery |
| SL-15 | If orders fill or stop orders trigger while the session layer is unavailable, those events are captured in the matching layer's durable event log; the event log catch-up on restart (SL-03) ensures no fill is silently lost |
