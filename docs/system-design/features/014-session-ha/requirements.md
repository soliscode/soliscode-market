# Feature 014 — Session Layer High Availability: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/architecture.md](../../system/architecture.md) §3.12 for crash recovery and rolling update sequence diagrams.
> Related base session requirements: [../005-fix-session/requirements.md](../005-fix-session/requirements.md).
> Related persistence requirements: [../009-persistence/requirements.md](../009-persistence/requirements.md) §P-08, §P-10.

---

## Rules

### Rule 1 — Crash Recovery

> **On a matching cluster this rule does not hold (T-0513, [ADR 056](../../system/decisions/056-gateways-read-state-back.md), 2026-12-03).** What follows is the recovery of a session process in Topologies B and C, unchanged. "On a matching cluster", at the end of this rule, says what holds there.

On restart, the session layer rebuilds `OrderContextStore` by replaying its Chronicle Queue append log from the beginning. This is a hard correctness requirement — partial recovery is not acceptable (SL-01).

The session layer maintains a durable event log watermark recording the last matching-layer event log position (`eventSeqNo`) successfully processed. The watermark path is configured by `market.persistence.session-event-watermark-path` (default: `{market.persistence.session-log-dir}/session_event_watermark.dat`). The file contains a single 8-byte big-endian `long`, written via `FileChannel.write` + `FileChannel.force(false)` (data-only fsync — metadata durability is not required because the file already exists at a known path) and survives process restart (SL-02).

**Fsync trigger — dual threshold:** the watermark is fsynced when either of the following conditions is met, whichever fires first: (a) the number of events processed since the last fsync reaches `market.session.event.watermark.max-batch-events` (default: 500); or (b) the wall-clock time elapsed since the last fsync reaches `market.session.event.watermark.max-lag-ms` (default: 250 ms). The event count threshold bounds the maximum number of events re-processed (and `ExecutionReport`s re-stored in the QFJ `FileStore`) on crash; the wall-clock threshold ensures the watermark advances during low-throughput periods when the event count threshold would never fire. At 10,000 events/second the event count threshold fires every 50 ms; the wall-clock threshold is only active below 2,000 events/second.

**Write failure policy:** if the watermark fsync fails, the session process must log FATAL and terminate immediately. Continuing with an un-persisted watermark risks a stale restart: on the next crash-recovery, catch-up will re-process already-delivered fills, creating duplicate `ExecutionReport` messages in the QFJ `FileStore` that will be delivered to reconnecting clients via `ResendRequest`. This is a business-level duplicate-fill error with no FIX-protocol mitigation.

**Initialisation on startup:** if the watermark file is absent or corrupt (not exactly 8 bytes), log WARN and begin catch-up from the earliest available event log segment (the log may have been trimmed; fills before the earliest retained segment are unrecoverable per the existing edge case). If the file is present, use the stored value as the catch-up start position.

**Dependency on dedup guard (P-17d):** the watermark value also determines the initial value of `lastProcessedEventSeqNo[shard]` at the end of catch-up (P-17d). A stale watermark causes catch-up to end at a lower `eventSeqNo` than the true last-processed position, which leaves the in-memory dedup guard initialised too low — future matching-layer events that were already delivered in the previous session will not be filtered, compounding the duplicate delivery risk.

On restart, after `OrderContextStore` rebuild, the session layer reads the matching layer's event log from the last-known watermark position and processes all `MatchingEvent`s that arrived during the outage. The resulting `ExecutionReport` messages are stored in the QFJ message store so that reconnecting clients can retrieve fills via standard `ResendRequest` (SL-03).

**Topology B vs Topology C catch-up transport:** in Topology B (single machine), `ExecutionReportBuilder` opens a local `ChronicleQueueTailer` on the event log files co-located on the same host. In Topology C (multi-machine), the event log resides on the matching layer's host; `ExecutionReportBuilder` uses `EventLogRelayTransport` to connect to the `EventLogRelayServer` on that host and stream events from the watermark position. The consumer code is identical in both cases — topology is injected by `market-app`. See Feature 009 Rule P-18 for the relay specification.

**Ordering dependency:** event log catch-up begins only after the matching layer has emitted its `RECOVERED` signal (`RecoveryHealthIndicator = RECOVERED`). The `RECOVERED` signal guarantees that all fills produced by the matching layer's own recovery replay — commands in the command log that the crashed primary had not yet fully processed — are present in the event log before the session layer scans to the tail. Starting catch-up before this signal could cause the session layer to stop at an event log tail that does not yet include fills from the matching layer's in-progress replay, permanently missing those fills.

The session layer gates all new `Logon` requests until `OrderContextStore` rebuild and event log catch-up are both complete. The matching layer continues processing during this window and any fills produced accumulate in the event log for catch-up (SL-04).

QFJ FIX session state (sequence numbers, sent message store) is persisted by the QFJ file-backed session store. On restart the QFJ state is loaded before accepting `Logon` requests, enabling correct sequence number resynchronisation with `ResendRequest` / `SequenceReset` (SL-05).

**Sequence numbers and missed reports — as implemented (T-0237, Artio).** The session layer is Artio's, not QuickFIX/J's. It follows the exchange model: a participant's order-entry session keeps its sequence numbers across logons within a trading day, and what the participant missed while logged off is fetched by its `ResendRequest`. This is the one mechanism for every execution report produced while its participant is offline: fills of resting orders, expiries (at recovery, at the close, at the order's own time), Day-order cancels, kill-switch cancels, busts, and a refused cancel's `OrderCancelReject`.

- **One session for each FIX version (T-0182, ADR 052).** A participant has an order-entry session of its own, with its own numbers and messages, for each version it has used. "Its session" below is its current one, in its current dialect's version. The others stay in the engine, and nothing is sent on them. `session-path` has a `session-format` marker: start-up is refused, and the store not changed, if it has data of another key format or with no marker. (A process with session replication had one version, FIX 4.4; T-0513 removed session replication, so every process has both.)
- **Kept.** The order-entry engine logs every message it sends and receives, in an Aeron Archive on the process's media driver (`OrderEntrySessionStore`). With `market.persistence.session-path` (a directory of the session process's own: an archive is one process's), the engine's state and the archive are kept across restarts, and a session's numbers continue after one. Without it, they are working files, and the numbers are kept for the process's life. A session process on a matching cluster keeps them in working files that are new at every start, whatever `session-path` says, and logs a warning if the setting is given (T-0513; "On a matching cluster", below).
- **Held offline.** When a participant disconnects, the session layer's library takes hold of its session as an Artio offline session (`OfflineSessions`). At start-up, before the acceptor is bound, it does the same for each participant's current session that the engine knows. An execution report for a logged-off participant is sent to that session. Artio does not send it; it numbers it in the session and keeps it in the archive.
- **Delivered.** When the participant logs on again, Artio reattaches the same session. Its numbers continue, so the venue's Logon is above the number the participant expects. The participant asks for the gap, and Artio answers from the archive: each missed report once, in order, with its original `ExecID`, marked `PossDupFlag=Y`. A later logon does not deliver them again: the participant's expected number has moved past them.
- **Starting afresh.** A Logon with `ResetSeqNumFlag=Y`, or at `MsgSeqNum=1`, starts the session afresh, and the participant gives up the resend of what it missed (it can still use `OrderMassStatusRequest` and drop copy). The one exception is the participant's first Logon after the daily reset, below, if it was logged off at the reset: that Logon is at 1 and continues the session.
- **The daily reset.** When a business day's `EOD_CUT` marker (Feature 029 Rule EOD-2; since T-0523, ADR 061, a shard's `DAY_CLOSED` record with outcome closed, once for the last date it closed) reaches the session layer, after every report of that day, every order-entry session, in every version, starts the next day at 1 (`DailySequenceReset`). A logged-on session is reset in the session: the venue sends a Logon with `ResetSeqNumFlag=Y`. A logged-off one is reset offline, and recorded as awaited, by its participant's CompID and its version (`SequenceResets`, kept beside the sessions). Only a Logon in that version ends the wait. The archive is then pruned to each session's current sequence (`FixEngine.pruneArchive`), which bounds it to about a day on disk. The day's reports that a logged-off participant had not fetched by then are no longer offered; this includes its Day orders' end-of-day cancels. A date is reset once: a cluster's other shards' markers, and a marker sent again after a restart, change nothing. Since T-0523 a `DAY_CLOSED` with outcome already or started (a re-run, a start-up's probe, a starting point) resets no session.
- **Memory.** The heap holds one Artio session per logged-off participant and the set of awaited participants, both bounded by the participants on file. The reports themselves are only in the archive (`OfflineExecutionReportSystemTest` checks that the live heap stays flat while 20 000 of them pile up).
- **A session spare** follows nothing of its active (T-0513 removed ADR 043's journal and replay). After a takeover every session starts afresh: "On a matching cluster", below.

**On a matching cluster (T-0513, ADR 056, sections 4 and 5).** A session process there (a gateway) keeps nothing that is not made from a shard's log. It has no order-context log to replay, no event log to catch up from, and no saved FIX session state.

- **At every start, and at a takeover by a cold spare,** before either acceptor (FIX or binary) is bound, the gateway chooses an aggregation replica that is ready and complete, opens an epoch in each shard (which fences the process before it), and reads its state back from the replica as of that fence: every open order with its terms and both `ClOrdID`s, the used `ClOrdID`s, each session's open exposure and resting-order counts, and the good-till-date expiries. With no replica that can serve, it waits and asks again; it never starts with nothing. `market.session.read-back.replicas` is required.
- **Each session starts again at 1.** A session's first Logon since the gateway started must be at `MsgSeqNum` 1, which a Logon with `ResetSeqNumFlag=Y` has. Any other is refused with a Logout whose `Text` says so. The venue sends no `ResendRequest`.
- **The reports that a session may lack are sent again at its Logon,** from at least 30 seconds before the loss, fetched from a replica before the Logon is answered: each with its original `ExecID`, those that the gateway before may have sent marked `PossResend=Y`. If no replica answers within 5 seconds the Logon is refused with a Logout that says to log on again shortly.
- **No session is held offline.** A report for a participant that is logged off from a running gateway is not kept in the gateway: it is sent at the participant's next Logon, from a replica, as a new message, unmarked. A later Logon to the same running gateway continues the session's numbers.
- **Rule D-1 holds across the loss:** a `ClOrdID` that is in the state read back is refused as a duplicate. A request that reached no log is a new request.
- **The daily reset** is done by the running gateway as above, and nothing of it is kept across a start, since every start resets. A shard's day end cuts a logged-off session's waiting reports, as the pruned archive does in B and C.
- A planned restart of a gateway does the same, until T-0531 hands sessions over. What a client sees, and what is lost, is in `api-contracts.md` ("Order entry on a matching cluster") and in ADR 056.


### Rule 2 — Rolling Update: Quiescence-Gated Planned Shutdown

For planned updates, the session layer supports a quiescence-gated mode: the operator signals update intent and the session layer waits for a quiescence window before initiating graceful shutdown (SL-06).

Upon entering quiescence-waiting mode, the session layer stops accepting new `Logon` requests. Existing connected sessions continue operating normally and may continue submitting orders (SL-07).

Quiescence is defined as all of the following conditions holding simultaneously for at least `market.session.quiescence.min-quiet-seconds`: (a) zero new `MatchingCommand`s submitted to the sequencer; (b) zero active non-terminal `RfqSession`s; (c) all per-session outbound `MatchingEvent` queues empty (SL-08).

The `QuiescenceMonitor` reports which specific conditions are blocking quiescence (command rate, active RFQ count, queue depth) as observable metrics and structured log entries. This is the operator's primary diagnostic tool during the quiescence-waiting period (SL-09).

A configurable max-wait timeout governs how long the system waits for quiescence before taking fallback action: `market.session.quiescence.max-wait-seconds` (0 = unlimited); `market.session.quiescence.timeout-action` = `ALERT` (emit alert and continue waiting — operator must intervene) or `FORCE` (immediately proceed with graceful logout regardless of current activity) (SL-10).

When quiescence is achieved (or forced after timeout), the session layer sends FIX `Logout` to all active sessions, waits for all connections to close, records the current event log position as the new watermark, and shuts down cleanly (SL-11).

### Rule 3 — Rolling Update: Unplanned Failover (Primary Crash)

A session layer crash does not affect the matching layer. Resting orders and stop orders remain active in the matching layer and continue to match while the session layer is unavailable (SL-12).

On restart after crash, the session layer executes the standard crash recovery sequence (SL-01..SL-05) before accepting `Logon` requests. Quiescence gating does not apply to crash recovery (SL-13).

Clients detect the crash via TCP disconnect. They reconnect after the session layer restarts and complete FIX sequence number resynchronisation. Fills that arrived during the outage are available in the QFJ message store for `ResendRequest` delivery (SL-14).

If orders fill or stop orders trigger while the session layer is unavailable, those events are captured in the matching layer's durable event log. The event log catch-up on restart (SL-03) ensures no fill is silently lost (SL-15).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-SL-01 | On restart, OrderContextStore is rebuilt by replaying Chronicle Queue append log from the beginning | Integration |
| AC-SL-02 | Durable event log watermark is fsynced after at most `market.session.event.watermark.max-batch-events` events OR `market.session.event.watermark.max-lag-ms` wall-clock time, whichever threshold fires first; the watermark position survives a process crash; fsync failure terminates the session process immediately | Integration |
| AC-SL-02b | Absent or corrupt (not exactly 8 bytes) session event watermark: WARN logged with path and detected byte count; catch-up begins from earliest available event log segment; no `ExecType` events are missed as long as the earliest segment still covers the session reconnect window | Integration |
| AC-SL-02c | `session.event.watermark.lag.events` reports the count of events processed since the last watermark fsync; `session.event.watermark.lag.ms` reports the wall-clock age of the current watermark in milliseconds; `session.event.watermark.fsyncs.total` reports the running count of watermark fsyncs | Integration |
| AC-SL-03 | On restart, session layer processes all MatchingEvents from last watermark; ExecutionReports stored for ResendRequest (T-0237: in the order-entry engine's archive, sent to the participant's session held offline; see Rule 1, "Sequence numbers and missed reports") | Integration |
| AC-SL-17 | Event log catch-up begins only after the matching layer emits RECOVERED; a session layer that starts catch-up before RECOVERED is received must block and wait | Integration |
| AC-SL-04 | Logon requests are gated until OrderContextStore rebuild and event log catch-up are complete | Integration |
| AC-SL-05 | QFJ session state is persisted and loaded on restart; sequence number resynchronisation works correctly | Integration |
| AC-SL-06 | Operator can signal update intent; session layer enters quiescence-waiting mode | Integration |
| AC-SL-07 | In quiescence-waiting mode, new Logon requests are rejected; existing sessions continue normally | Integration |
| AC-SL-08 | Quiescence is detected when zero commands, zero active RFQs, and empty queues hold for min-quiet-seconds | Integration |
| AC-SL-09 | QuiescenceMonitor reports blocking conditions as metrics and structured log entries | Integration |
| AC-SL-10 | Max-wait timeout triggers ALERT or FORCE fallback action as configured | Integration |
| AC-SL-11 | On quiescence (or force), session layer sends Logout, waits for close, records watermark, shuts down | Integration |
| AC-SL-12 | Session layer crash does not affect matching layer; resting orders continue to match | Integration |
| AC-SL-13 | After crash, session layer executes crash recovery before accepting Logon; quiescence gating does not apply | Integration |
| AC-SL-14 | Clients reconnect after crash and complete FIX sequence number resynchronisation; fills available via ResendRequest | Integration |
| AC-SL-15 | Fills during session layer outage are captured in event log and delivered via catch-up on restart | Integration |
| AC-SL-16 | After matching-layer unplanned failover, duplicate MatchingEvents on SPSC are discarded by eventSeqNo guard; no duplicate ExecutionReports delivered to FIX clients | Integration |
| AC-SL-18 | *(Superseded by T-0404: there is no orphan range to skip, Feature 009 Rule P-19a; the session layer reads the events after a fence as it reads every other.)* During event log catch-up, on encountering a `RECOVERY_FENCE` event, `EventLogCatchUpReader` skips all events in the orphan range `[safePosition, RECOVERY_FENCE_index)` and resumes from `RECOVERY_FENCE_index + 1`; no orphan-derived `ExecutionReport` messages are stored in the QFJ message store or delivered to reconnecting clients. See Feature 009 Rule P-19e item 5 and AC-P-19f for the authoritative specification. | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.session.recovery-timeout-seconds` | integer (0 = unlimited) | 0 | Maximum seconds allowed for **all session-layer cold-start recovery phases combined**: `OrderContextStore` rebuild, waiting for the matching-layer `RECOVERED` signal (AC-SL-17), and event log catch-up. Clock starts when `OrderContextStore` replay begins and stops when the Logon gate opens. On expiry the session process logs FATAL and exits. Set to a positive value to bound session RTO and page the operator if recovery is unexpectedly slow. **Cross-layer relationship:** if `market.persistence.matching-recovery-timeout-seconds > 0`, set this value to at least `matching-recovery-timeout-seconds + 60` to ensure the session layer outlives the matching-layer timeout and can detect the matching process exiting; `MarketConfigValidator` emits a WARN if this condition is not met (see startup validation in Feature 009). |
| `market.session.event.watermark.max-batch-events` | positive integer, 10–50,000 | 500 | Maximum events processed since the last watermark fsync before forcing a commit (SL-02 event count threshold). Bounds the number of events re-processed (and `ExecutionReport`s re-stored in the QFJ `FileStore`) on session layer crash. `MarketConfigValidator` rejects values below 10 and above 50,000. |
| `market.session.event.watermark.max-lag-ms` | positive integer, 50–30,000 | 250 | Maximum wall-clock time in milliseconds between watermark fsyncs (SL-02 wall-clock threshold). Ensures the watermark advances during low-throughput periods when the event count threshold would not fire. `MarketConfigValidator` rejects values below 50 and above 30,000. |
| `market.session.quiescence.min-quiet-seconds` | integer >= 0 | required (Topology B/C); optional (Topology A) | Minimum seconds all quiescence conditions must hold. Required in Topology B and C — `MarketConfigValidator` rejects startup with a `ConfigurationException` if absent. In Topology A (single node), this key is optional and ignored. |
| `market.session.quiescence.max-wait-seconds` | integer >= 0 | 0 (unlimited) | Maximum wait before fallback action; 0 = unlimited |
| `market.session.quiescence.timeout-action` | `ALERT`, `FORCE` | `ALERT` | Action on max-wait timeout: ALERT continues waiting, FORCE proceeds with logout |

### Startup Validation

**Startup validation:** `MarketConfigValidator` must reject startup with a `ConfigurationException` if `market.session.quiescence.min-quiet-seconds` is absent in Topology B or Topology C deployments. In Topology A (single node), this key is optional and ignored. This key governs the quiescence gate for planned session shutdown (Rule SL-3); without it, the shutdown drain sequence has no quiescence timeout and may hang indefinitely. The validator should log: `'market.session.quiescence.min-quiet-seconds is required for Topology B/C; set a positive value (recommended: 30)'`.

**Cross-layer recovery timeout WARN:** `MarketConfigValidator` emits a WARN at startup when `market.persistence.matching-recovery-timeout-seconds > 0` AND `market.session.recovery-timeout-seconds = 0`. In this combination, if the matching process exits due to its recovery timeout, the session layer will block indefinitely on the `RECOVERED` signal with no way to time out. Recommended minimum: `market.session.recovery-timeout-seconds >= matching-recovery-timeout-seconds + 60`. See Feature 009 Edge Cases for the full warning message text.

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Fills arrive while `OrderContextStore` is being replayed (crash recovery) | Matching layer continues producing events; they accumulate in the event log; event log catch-up (SL-03) processes them after `OrderContextStore` is ready |
| Client reconnects before `RecoveryHealthIndicator` = RECOVERED | `onLogon()` returns `RejectLogon`; client receives `Logout` and retries via reconnect timer |
| Event log catch-up position before earliest retained segment | Log ERROR with gap range; resume from earliest available; fills in the gap are absent from QFJ `MessageStore`; affected clients cannot retrieve those fills via `ResendRequest` |
| Client sends `Logon` with `ResetSeqNumFlag=Y` | QFJ resets both sequence number directions; all stored messages deleted; fills-during-outage are undeliverable via `ResendRequest` (client chose to reset) |
| Quiescence never reached (`timeout-action=ALERT`) | System waits indefinitely; `session.quiescence.blocking.reason` metric identifies blocking condition; operator must intervene |
| Stop order triggers during session outage | `ExecType=Cancelled` or `ExecType=Fill` events produced by matching layer; captured in event log; delivered via catch-up and `ResendRequest` on reconnect |

## Phase 10 Test Coverage

Phase 10.4 system testing (Implementation Gap Plan Phase G) is **complete** as of 2026-04-28. [`SessionHaFailoverSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/SessionHaFailoverSystemTest.java) runs `inFlightOrderSurvivesSessionFailover`, which places and matches orders to produce FILL events in the Chronicle Queue event log, then reads them back via `EventLogTailerSupplier` and asserts durability. Full context-restart recovery (stop → restart with same persistence dirs → reconnect FIX clients → verify recovered orders via catch-up) is deferred to a future integration test requiring a two-context harness.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [005 — FIX Session](../005-fix-session/requirements.md) | Base session requirements that this HA feature extends |
| [009 — Persistence](../009-persistence/requirements.md) | Event log persistence and crash recovery (§P-08, §P-10) |
