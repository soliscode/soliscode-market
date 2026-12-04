# Feature 014 — Session Layer High Availability: Design

## Summary

> **On a matching cluster (T-0513, [ADR 056](../../system/decisions/056-gateways-read-state-back.md), 2026-12-03)** a session process recovers in another way: it replays no order-context log and catches up from no event log. It reads its state back from an aggregation replica at every start and at a takeover, its sessions start again at 1, and the reports that a session may lack are sent again at its Logon. See Rule 1 in [requirements.md](requirements.md), "On a matching cluster". This document describes Topologies B and C, which are unchanged.

The session layer does not use a warm standby. FIX clients always experience a TCP disconnect on session process restart — the inbound-connection model makes pre-accepted standbys impossible. HA is achieved through fast, complete restart: `OrderContextStore` replay, event log catch-up, and QFJ session state reload together ensure that no fill is silently lost and FIX sequence number continuity is restored via the standard `ResendRequest` / `SequenceReset` exchange. For planned updates, a quiescence-gated shutdown minimises in-flight activity at restart time.

## Scope

**In scope:**
- Crash recovery sequence: `OrderContextStore` replay, event log catch-up, QFJ state reload
- FIX sequence number reconciliation after failover (both crash and planned restart)
- Quiescence-gated planned shutdown: `QuiescenceMonitor`, timeout actions, watermark recording
- Logon gating until recovery is complete
- Reference price reload on restart

**Out of scope:**
- Base FIX session mechanics (heartbeat, gap-fill, `ResendRequest` semantics) — see [Feature 005](../005-fix-session/requirements.md)
- Persistence of `OrderContextStore` append log — see [Feature 009](../009-persistence/requirements.md)
- RFQ session HA (RFQ process restarts with its own recovery path) — see [Feature 011](../011-rfq-engine/requirements.md)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Warm standby | Not provided | FIX clients connect inbound; there is no way to pre-accept sessions on the standby; clients always experience TCP disconnect on failover regardless of standby readiness; fast single-instance restart achieves the same result with less complexity |
| FIX sequence number continuity source | QFJ file-backed `MessageStore` persisted to disk before restart | QFJ's `FileStore` persists both sent and received sequence numbers after every message; on restart, the session reloads these and presents the correct expected sequence numbers to reconnecting clients |
| Fills-during-outage delivery mechanism | `ExecutionReportBuilder` processes missed fills from the event log during catch-up; `Session.send()` allocates outbound sequence numbers and stores reports in `MessageStore` | No application-layer fills are lost; they are in the matching layer's durable event log; catch-up converts them to `ExecutionReport`s stored in the QFJ `MessageStore` for `ResendRequest` replay; clients receive them via standard gap-fill on reconnect |
| Sequence number allocation for fills-during-outage | Allocated by `Session.send()` during catch-up, in event log order | The QFJ `FileStore` persists the next outbound sequence number; `send()` increments it atomically; fill reports get sequential numbers starting from the last number used before the crash; no gaps in the outbound sequence |
| Event log catch-up scope | From `SessionEventLogWatermark` to current event log tail | Watermark records the last event log position successfully processed; on restart, replay begins from watermark+1; bound by the event log retention period |
| Logon gating | Gate all `Logon` requests until both `OrderContextStore` replay and event log catch-up are complete | Accepting a `Logon` before `OrderContextStore` is rebuilt risks `clOrdId` collisions and incorrect `leavesQty` / `cumQty` values in responses; both must be complete before clients are allowed in |
| Recovery duration target | Bounded by `OrderContextStore` log size and event log catch-up window | For a clean restart, catch-up window is near-zero (watermark was recorded at shutdown); for a crash, catch-up window is bounded by `crash-to-recovery-time × fill-rate`; at 10 000 fills/s and 30 s outage this is 300 000 events — typically < 5 s of replay |
| Quiescence definition | Zero commands + zero active RFQs + empty outbound queues for `min-quiet-seconds` | A system with no in-flight activity at shutdown produces zero catch-up events on restart; quiescence minimises the recovery window |

## Implementation Approach

### Crash Recovery Sequence

The following sequence executes on every session layer process startup (Topology B/C). On a matching cluster the read-back of ADR 056, section 4, takes its place. Steps run in order; each must complete before the next begins.

1. **Reference price load.** If `market.session.reference-price.store-type` is `FILE` or `JDBC`, `ReferencePriceStore.load()` populates `LastTradePriceCache` from durable storage. This must run before event log catch-up so that price band checks during recovery use the correct reference prices.

2. **QFJ `FileStore` load.** QuickFIX/J loads each FIX session's `FileStore` from disk. This restores the last-used inbound and outbound sequence numbers for every session. The QFJ acceptor is **not opened** at this point.

3. **`OrderContextStore` replay.** `OrderContextStore` reads its Chronicle Queue append log from the beginning and replays every entry, rebuilding the in-memory `orderId → OrderContext` map. TERMINAL entries are applied and the orders removed from the live map (retained only in the secondary `clOrdId → orderId` index for D-1 duplicate detection). No network I/O occurs during this step.

4. **Wait for matching layer `RECOVERED` signal.** The session layer polls the matching layer's `RecoveryHealthIndicator` endpoint (or equivalent health-check mechanism). Catch-up does not begin until `RECOVERED` is observed.

   **Why this ordering is required:** the matching layer's recovery replay may produce new `MatchingEvent`s in the event log — specifically for commands that the crashed primary had processed (watermark advanced) but whose events had not yet been written before the crash. If the session layer starts its event log scan before these events are written, it will scan to a stale tail and permanently miss those fills. The `RECOVERED` signal guarantees all recovery-replay events are present in the event log.

   During this wait the session layer does not accept `Logon` requests (Logon gate from SL-04 is still in effect). The matching layer continues processing live commands during this window; any new fills accumulate in the event log and are included in the subsequent catch-up scan.

5. **Event log catch-up.** `ExecutionReportBuilder` opens a Chronicle Queue tailer at the stored `SessionEventLogWatermark` position. For each `MatchingEvent` in the catch-up range:
   - Looks up the `OrderContext` by `orderId`.
   - Constructs the corresponding `ExecutionReport` (fill, cancel, reject, etc.).
   - Calls `Session.send()` on the QFJ session (which allocates an outbound sequence number and persists the report to the `FileStore`).
   - Updates `OrderContextStore` with the new `orderId` state (cumQty, leavesQty, ordStatus).

   After all events are processed, `SessionEventLogWatermark` is advanced to the current event log tail.

6. **`RecoveryHealthIndicator` → RECOVERED.** Steps 3 and 5 set internal flags; `RecoveryHealthIndicator` reports `RECOVERED` only when both flags are set.

7. **FIX acceptor opened.** `QuickFIXJAcceptor.start()` is called; the acceptor begins listening for `Logon` requests.

### FIX Sequence Number Reconciliation After Failover

This is the mechanism by which reconnecting clients and the server agree on a consistent FIX message stream despite the server outage.

**Server side (pre-connect):** By the time the FIX acceptor opens, the QFJ `FileStore` contains:
- The last received inbound sequence number from the client.
- The last sent outbound sequence number (including any fill reports written during catch-up).
- Every outbound FIX message since the start of the session (for resend replay).

**Client reconnects (Logon 35=A):**

| Client's expected server seqNo | Server's last sent seqNo | Outcome |
|-------------------------------|-------------------------|---------|
| Equal | Equal | Normal Logon; no resend needed |
| Less than server sent | Any | Server is ahead; server sends `SequenceReset(GapFill)` skipping to current expected |
| Greater than server sent | Any | Client expects a sequence number the server hasn't reached yet; server sends `Logout` (sequence number too high); client should reset and retry (or accept the lower number) |
| Equal, but client knows it missed messages | Server sent ahead | Client sends `ResendRequest` (35=2) for the gap range; QFJ replays from `FileStore` |

The most common post-crash scenario: the server was at sequence N when it crashed; fills-during-outage advanced it to N+K during catch-up; the client's expected sequence is N+1. The client sends `ResendRequest` for seqNos N+1 through N+K; QFJ replays the stored fill reports.

**The client never sees a gap** — every outbound sequence number is backed by a stored message in the QFJ `FileStore` (fills from catch-up are stored before the acceptor opens; no sequence number is issued without a stored message).

### QuiescenceMonitor

`QuiescenceMonitor` runs on the session thread pool and samples the following three conditions every second:

1. **Command rate:** counts `MatchingCommand`s submitted to the sequencer MPSC queue in the past second. Quiescent when count = 0.
2. **Active RFQ count:** reads `ActiveRfqSet.size()`. Quiescent when = 0.
3. **Outbound queue depth:** sums `SpscArrayQueue.size()` across all per-session outbound queues. Quiescent when all = 0.

All three must be 0 simultaneously for `min-quiet-seconds` before the monitor declares quiescence.

**Metrics exposed:**
- `session.quiescence.command.rate` — current 1-second command rate
- `session.quiescence.active.rfqs` — current active RFQ count
- `session.quiescence.outbound.depth` — total outbound queue depth
- `session.quiescence.blocking.reason` — structured log entry naming which condition is blocking (useful for operator diagnosis)

**Timeout handling:**
- `ALERT` (default): after `max-wait-seconds`, emit a `session.quiescence.timeout.total` counter increment and a WARN log entry with the blocking condition. Continue waiting indefinitely. Operator must intervene.
- `FORCE`: after `max-wait-seconds`, proceed with graceful logout regardless of quiescence state. Equivalent to an operator-forced shutdown.

### Event Dedup on SPSC Hot Path

After an unplanned matching-layer failover, the new primary re-produces `MatchingEvent`s for commands whose events the old primary had already placed on session SPSC queues. Without a guard, the session layer would deliver duplicate `ExecutionReport`s to FIX clients.

Every `MatchingEvent` carries an `eventSeqNo` field — the Chronicle Queue index assigned by `EventLogWriter` at append time. This value is monotonically increasing per shard and unique per event. `ExecutionReportBuilder` uses it as a high-water dedup guard:

```
long[] lastProcessedEventSeqNo = new long[shardCount];  // initialised to 0

// on each event drained from SPSC queue:
if (event.eventSeqNo > 0 && event.eventSeqNo <= lastProcessedEventSeqNo[shard]) {
    session.event.duplicate.total.increment();
    continue;  // discard — already processed
}
if (event.eventSeqNo > lastProcessedEventSeqNo[shard]) {
    lastProcessedEventSeqNo[shard] = event.eventSeqNo;
}
// process event normally
```

`lastProcessedEventSeqNo` is owned exclusively by the session thread pool's event-draining path — no synchronization is required. In Topology A, `eventSeqNo = 0` and the guard is never triggered.

**Initialisation on restart:** during event-log catch-up (step 4 of crash recovery), `ExecutionReportBuilder` tracks the `eventSeqNo` of each processed event. At the end of catch-up, `lastProcessedEventSeqNo[shard]` is set to the highest `eventSeqNo` seen. This ensures the guard is correctly primed before the FIX acceptor opens and live events start arriving.

### Graceful Shutdown (Quiescence-Gated)

After quiescence is declared (or forced):

1. Send FIX `Logout` to all active sessions. Trigger cancel-on-disconnect for each session (standard CoD handling; see Feature 008).
2. Wait for all TCP connections to close (QFJ `onLogout()` callbacks confirm each).
3. Record the current event log tail position as the new `SessionEventLogWatermark`. This bounds catch-up on the next restart to only the events produced after this checkpoint.
4. Persist `LastTradePriceCache` to `ReferencePriceStore` if configured.
5. Shut down cleanly.

## Data Flow

```mermaid
sequenceDiagram
    participant QFJ as QFJ FileStore
    participant OCS as OrderContextStore
    participant ELR as EventLogCatchUp
    participant RHI as RecoveryHealthIndicator
    participant ACC as FIX Acceptor
    participant FC as FIX Client

    Note over QFJ: [startup] load sequence numbers from FileStore
    Note over OCS: replay Chronicle Queue append log from beginning
    OCS->>RHI: OrderContextStore READY
    Note over ELR: wait for matching layer RecoveryHealthIndicator = RECOVERED
    Note over ELR: tail event log from watermark → current tail
    ELR->>QFJ: Session.send() each missed ExecutionReport
    ELR->>OCS: update OrderContext for each event
    ELR->>RHI: EventLogCatchUp READY
    Note over RHI: both READY — set RECOVERED
    RHI->>ACC: open FIX acceptor
    FC->>ACC: Logon
    FC->>ACC: ResendRequest (N..N+K)
    ACC->>FC: ExecutionReport replay (from FileStore)
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| `OrderContextStore` Chronicle Queue read error | Log FATAL; process exits | Partial `OrderContextStore` rebuild is not acceptable (P-08); a corrupt log must be escalated |
| Event log catch-up position before earliest retained segment | Log ERROR with gap range; resume from earliest available segment; record gap in `session.event.log.gap.total` | Preserves service continuity; operator must audit for missed fills in the gap range |
| QFJ `FileStore` corrupted | QFJ creates a fresh `FileStore` with sequence number = 1; session starts fresh | QFJ's standard behaviour; clients detect the reset via unexpected `MsgSeqNum` and initiate `SequenceReset` exchange |
| Client sends `Logon` before `RecoveryHealthIndicator` = RECOVERED | `onLogon()` returns `RejectLogon`; client receives `Logout`; client retries | Gate enforced; no partial-state `OrderContextStore` ever handles a new Logon |
| `Session.send()` fails during event log catch-up | Log FATAL; process exits | A failed QFJ send during catch-up means the fill report cannot be stored; allowing the acceptor to open would leave an undeliverable gap that the client cannot recover via `ResendRequest` |
| Quiescence never reached (`timeout-action=ALERT`) | WARN logged every `max-wait-seconds`; blocking reason recorded; process waits indefinitely | Operator must decide: resolve blocking condition or switch to FORCE mode |
| Fills arrive during `OrderContextStore` replay | Matching layer continues producing events; they accumulate in the event log | Catch-up step (step 4) processes these events; no fills are missed |

## Configuration

See [architecture.md §5.3](../../system/architecture.md) for `market.session.quiescence.*` and `market.session.reference-price.*` configuration keys. No new configuration keys are required by this feature.

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Client reconnects during catch-up (before acceptor opens) | Connection refused; client retries; catch-up completes; acceptor opens; client connects successfully |
| Client's sequence number has diverged severely (FIX `Logon` with `ResetSeqNumFlag=Y`) | QFJ resets both inbound and outbound sequence numbers to 1; all stored messages are deleted; client receives fresh session; fills-during-outage cannot be replayed (client chose to reset) |
| Multiple sessions for the same firm; one session has a massive catch-up window | The QFJ FileStore and `OrderContextStore` replay are per-session; only the lagging session blocks its own Logon gate; other sessions open normally |
| Stop orders trigger during session outage | Matching layer processes trigger, produces `ExecType=Fill` or `ExecType=Cancelled` events; they accumulate in the event log; catch-up delivers them as `ExecutionReport`s to the QFJ `MessageStore`; client receives them via `ResendRequest` on reconnect |
| RFQ HIT/LIFT executes during session outage | Same as stop order above; `ExecType=Fill` events are in the event log and delivered via catch-up |
| Watermark file corrupted or missing | Catch-up replays from the beginning of the earliest retained event log segment; fill report sequence numbers may be re-allocated; if QFJ `FileStore` is also fresh (both lost), client receives a clean session |

## Open Questions

None
