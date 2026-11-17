# Feature 012 — Matching Layer High Availability: Requirements

> See [design.md](design.md) for design decisions and approach.
> See [../../system/architecture.md](../../system/architecture.md) §3.9 for the full three-phase rolling update sequence diagrams.
> See [../../system/decisions/010-sequencer.md](../../system/decisions/010-sequencer.md) and [../../system/decisions/011-lease-management.md](../../system/decisions/011-lease-management.md) for architectural rationale.
> Related persistence requirements (crash recovery, warm standby tailing): [../009-persistence/requirements.md](../009-persistence/requirements.md) §P-11..P-14.

---

## Rules

### Rule 1 — Warm Standby (Topology B/C)

In Topology B/C, both primary and standby matching processes continuously tail the same sequencer log via `SequencerLogTransport`. The standby maintains a complete, up-to-date order book, writes all produced events to its local event log, and routes events to a null SPSC sink (no session-layer delivery) until it acquires the matching-layer lease (HA-01). Writing to the local event log during standby operation ensures event log continuity across failover: events for commands applied during the standby window are present in the standby's local event log and available to the session layer and audit consumer after promotion. Because the matching engine is deterministic, the standby's event log is a byte-identical replica of the primary's.

The standby matching process pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints at startup. On lease acquisition no connection setup is required and event routing begins immediately (HA-02).

Stop orders whose trigger condition is met while the process is in standby role are held in `TRIGGERED_PENDING` state. On lease acquisition the new primary submits synthetic commands for all `TRIGGERED_PENDING` stops before processing further sequencer log entries. Duplicate synthetic commands are made idempotent by the `OrderManager` state machine (HA-03).

Before opening the transport endpoint (beginning to route events to the session layer), the newly promoted primary fsyncs `WatermarkStore` with `{ lastApplied = currentInMemoryLastApplied, safePos = currentEventLogTail }` via `FileChannel.force(true)`. This promotion-time write is required because the standby never writes `WatermarkStore` during standby operation (it writes events to its local event log but does not update the watermark per-command). The `safePos` written at promotion is the standby's own `currentEventLogTail`, which includes all events applied during standby operation. Without this fsync, a crash immediately after promotion would leave the disk watermark reflecting the old primary's last write rather than the standby's actual event log tail, causing `RECOVERY_FENCE` to misclassify valid events for commands applied during the standby window as orphans (HA-05). The exact promotion sequence is: *(Not built: there is no `WatermarkStore` since T-0210, and a standby writes no events (#406); see Feature 009 Rules P-03, P-04.)*
1. Acquire lease
2. Submit synthetic commands for `TRIGGERED_PENDING` stops
3. Fsync `WatermarkStore` with `{ lastApplied = inMemoryLastApplied, safePos = eventLogTail }` *(Not built: there is no `WatermarkStore` since T-0210, and a standby writes no events (#406); see Feature 009 Rules P-03, P-04.)*
4. Open transport endpoint and begin routing events to the session layer
5. Resume processing sequencer log entries

Standby lag (distance behind the primary in the sequencer log) is continuously monitored and exposed as a metric. An alertable threshold is configurable (HA-04).

### Rule 2 — Rolling Update: Planned Handoff (operator-initiated, zero client interruption)

Before a planned handoff can be initiated, a warm standby must be running and confirmed to be within the configured lag bound of the primary. The operator tooling must not allow handoff if the standby is absent or lagging beyond the bound (RU-01).

On planned handoff, the primary fully processes all cascading stop triggers from commands at or before the handoff sequence N. No `TRIGGERED_PENDING` stops remain in the stop list when the lease is released (RU-02).

The primary releases the lease at sequence N atomically with respect to the sequencer log. The standby acquires the lease and begins producing events from N+1. No sequence number is skipped and no event is double-produced (RU-03).

After lease release, the old primary shuts down cleanly. The operator deploys the updated binary. The updated process starts, loads the latest snapshot, replays the sequencer log, pre-establishes outbound connections, and registers as the new standby — re-entering steady-state warm-standby operation (RU-04).

The session layer and all FIX client connections remain intact throughout a planned update. No FIX Logout is sent and no sequence number reset is required (RU-05).

### Rule 3 — Rolling Update: Unplanned Failover (primary crash)

When the primary crashes, the etcd lease TTL bounds the time before the standby detects expiry and acquires the lease. During this window the sequencer continues accepting and logging commands, which accumulate in the log (RU-06).

On lease acquisition after primary crash, the standby submits synthetic commands for any stops in `TRIGGERED_PENDING` state before processing further sequencer log entries. These submissions are idempotent if the crashed primary had already submitted them (RU-07). Before opening the transport endpoint, the newly promoted primary fsyncs `WatermarkStore` with `{ lastApplied = inMemoryLastApplied, safePos = currentEventLogTail }` per the promotion sequence in Rule 1 (HA-05). This step is especially important after unplanned failover: the crashed primary may not have written its final watermark, so the disk watermark may lag the standby's applied position by an arbitrarily large number of commands. *(Not built: there is no `WatermarkStore` since T-0210, and a standby writes no events (#406); see Feature 009 Rules P-03, P-04.)*

FIX clients detect the primary crash via TCP disconnect. They reconnect and complete FIX sequence number resynchronisation via standard `ResendRequest` / `SequenceReset` exchange. No order state is lost (RU-08).

After the failed primary is repaired or replaced, the operator deploys it as a new standby. The system returns to warm-standby steady state without requiring a second disruption (RU-09).

### Rule 4 — Rolling Update: Sequencer

The sequencer itself may be updated via an active-passive failover. On lease acquisition, the passive sequencer determines the last assigned sequence number by reading the tail of the Chronicle Queue log — the `seqNo` field of the last appended `SequencedCommand` entry. This is the authoritative restart position (RU-10). The `SequenceNumberStore` is read as a consistency sentinel only: if the stored value exceeds the log-tail value, this indicates an interrupted append (the previous process crashed between writing the store and completing the log append); the sequencer logs a WARN and uses the log-tail value. The sequencer resumes appending from `logTailSeqNo + 1`. See also P-12.

`SequenceNumberStore` file format: single 8-byte big-endian `long`; path configured by `market.persistence.sequence-number-store-path` (default `{command-log-dir}/seqno.dat`); written on graceful shutdown only (not per-command) — the log tail is the authoritative restart source. See Feature 009 Rule P-12 for the full specification.

During sequencer failover, the matching layer (primary and standby) continues tailing from its last confirmed log position. Commands accumulate in the log during the brief sequencer gap and are applied in order when the new sequencer resumes (RU-11).

## Acceptance Criteria

| ID | Criterion | Verification |
|----|-----------|-------------|
| AC-HA-01 | Standby maintains a complete, up-to-date order book by tailing the sequencer log; events are written to the standby's local event log and routed to a null SPSC sink (no session-layer delivery) until lease acquisition | Integration |
| AC-HA-02 | Standby pre-establishes outbound Transport connections at startup; on lease acquisition event routing begins immediately with no connection setup | Integration |
| AC-HA-03 | Stop orders in TRIGGERED_PENDING state are submitted as synthetic commands on lease acquisition; duplicates are handled idempotently by OrderManager | Integration |
| AC-HA-04 | Standby lag metric is exposed and alertable threshold is configurable | Integration |
| AC-RU-01 | Planned handoff is blocked if standby is absent or lagging beyond configured bound | Integration |
| AC-RU-02 | On planned handoff, primary fully processes cascading stop triggers before lease release; no TRIGGERED_PENDING stops remain | Integration |
| AC-RU-03 | Lease release at sequence N is atomic; standby produces events from N+1; no skips or double-production | Integration |
| AC-RU-04 | After lease release, old primary shuts down; updated binary starts as new standby and re-enters warm-standby operation | Integration |
| AC-RU-05 | Session layer and FIX client connections remain intact throughout a planned update; no Logout or sequence reset | Integration |
| AC-RU-06 | On primary crash, standby detects lease expiry within TTL and acquires the lease; commands accumulate during the window | Integration |
| AC-RU-07 | After crash failover, standby submits synthetic commands for TRIGGERED_PENDING stops; idempotent if already submitted | Integration |
| AC-RU-08 | FIX clients reconnect after crash and complete sequence number resynchronisation; no order state is lost | Integration |
| AC-RU-09 | Failed primary is deployed as new standby; system returns to warm-standby steady state | Integration |
| AC-RU-10 | Sequencer active-passive failover: passive reads Chronicle Queue log tail as authoritative last-assigned seqNo; if SequenceNumberStore > log tail, WARN is logged and log tail is used; sequencer resumes from logTailSeqNo + 1 | Integration |
| AC-RU-11 | During sequencer failover, matching layer continues tailing and applies commands in order when new sequencer resumes | Integration |
| AC-RU-12 | *(Not built: no `WatermarkStore` since T-0210; #406.)* On lease acquisition (planned or unplanned), the newly promoted primary fsyncs `WatermarkStore` with `{ lastApplied = inMemoryLastApplied, safePos = currentEventLogTail }` before opening the transport endpoint; a crash immediately after promotion and before the first new command produces a watermark that correctly reflects the standby's applied position and prevents `RECOVERY_FENCE` from misclassifying valid events as orphans | Integration |

## Configuration

| Parameter | Values | Default | Description |
|-----------|--------|---------|-------------|
| `market.lease.etcd.ttl-seconds` | integer ≥ 1 | 10 | etcd lease TTL; governs unplanned failover detection window |
| `market.lease.etcd.heartbeat-interval-seconds` | integer ≥ 1 | 3 | Primary heartbeat renewal interval; must be ≤ `ttl-seconds / 2` |
| `market.matching.ha.standby-lag-alert-threshold` | integer ≥ 0 | 10000 | Standby lag (sequences behind primary) above which WARN is emitted and `matching.ha.standby.lag.alert.total` is incremented |
| `market.matching.ha.handoff-max-lag-sequences` | integer ≥ 0 | 100 | Maximum standby lag (sequences) for a planned handoff to proceed; handoff is rejected if exceeded |
| `market.sequencer.ha.failover-buffer-seconds` | integer ≥ 0 | 30 | Used to size the session layer's MPSC inbound queue to absorb commands during sequencer failover |

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Standby lags beyond handoff-max-lag-sequences at handoff time | Admin API rejects the request; operator waits for activity to subside or increases threshold |
| Standby fails to replay log (corrupt segment) | FATAL + process exit; primary continues uninterrupted; operator deploys new standby from latest snapshot |
| Both processes transiently believe they hold the lease (network partition) | Fencing token prevents stale primary from writing; old primary's `isHeld()` returns false on next volatile check; new primary produces events with higher-revision fencing token |
| TRIGGERED_PENDING stop submitted by both crashed primary and standby on promotion | Second submission is a no-op in `OrderManager`; no duplicate fill events |
| Sequencer failover coincides with matching primary failover | Matching layer primary tails from its last position; sequencer gap causes `SequencerLogTransport.poll()` to block briefly; commands accumulate in session layer MPSC; no ordering is violated |
| Planned handoff during high-throughput burst | Lag check at handoff request time blocks if standby cannot keep up; operator must wait for activity to subside |

## Phase 10 Test Coverage

Phase 10.2 system testing (Implementation Gap Plan Phase G) is **complete** as of 2026-04-28. [`MatchingHaFailoverSystemTest`](../../../../market-system-tests/src/test/java/com/soliscode/market/systemtest/MatchingHaFailoverSystemTest.java) runs four scenarios: `shouldPreserveOrdersAfterLeaseReleaseAndReacquire`, `shouldMatchOrdersAfterPromotion`, `shouldHandlePromotionWithNoRestingOrders`, and `standbyLagAlertEmittedAboveThreshold`. The last scenario constructs a `StandbyLagMonitor` with the live `InstrumentProcessor` list and a synthetic tail and verifies the Agrona lag-alert counter accumulates across `checkLag()` calls. True dual-process failover (two JVMs) is deferred to integration testing.

## Dependencies

| Feature | Relationship |
|---------|-------------|
| [009 — Persistence](../009-persistence/requirements.md) | Crash recovery, warm standby tailing (§P-11..P-14) |
| [010 — Sequencer](../../system/decisions/010-sequencer.md) | Sequencer log is the shared command stream for primary and standby |
| [011 — Lease Management](../../system/decisions/011-lease-management.md) | etcd lease governs primary/standby role assignment |
