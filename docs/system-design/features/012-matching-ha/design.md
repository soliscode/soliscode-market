# Feature 012 — Matching Layer High Availability: Design

## Summary

This design covers the warm-standby protocol, lease lifecycle, planned handoff, unplanned failover, split-brain prevention, and standby replay failure handling for the matching layer. The sequence diagrams for all three phases live in [architecture.md §3.9](../../system/architecture.md). ADR 010 and ADR 011 document the sequencer and lease architecture that this feature depends on.

## Scope

**In scope:**
- Lease acquisition, heartbeat, and release protocol
- Standby warmup sequence and lag monitoring
- Planned handoff gate (lag bound enforcement)
- TRIGGERED_PENDING stop idempotency on promotion
- Split-brain prevention via etcd fencing token
- Standby replay failure handling and recovery
- Sequencer active-passive failover

**Out of scope:**
- RFQ engine HA — see [Feature 011](../011-rfq-engine/requirements.md)
- Market data layer HA — see [Feature 013](../013-marketdata-ha/requirements.md)
- Session layer HA — see [Feature 014](../014-session-ha/requirements.md)
- Persistence / crash recovery — see [Feature 009](../009-persistence/requirements.md)

## Derivation Notes

| Question | Decision | Rationale |
|----------|----------|-----------|
| Lease TTL default | 10 s | Short enough to bound failover time; long enough to survive a minor GC pause (< 200 ms p99) or brief network hiccup without false failover. Configurable. |
| Heartbeat interval default | 3 s | Satisfies TTL / 2 constraint with 3× safety margin. Configurable. |
| Fencing token mechanism | etcd revision number (monotonically increasing on every write) | Native etcd primitive; zero additional implementation; increases on every lease change of hands; authoritative split-brain guard without any extra coordination round-trip |
| Where fencing token is checked | Before every SPSC write and before every synthetic stop command submission | These are the only two outputs the matching primary produces; guarding both is sufficient to prevent any primary-after-promotion events from reaching the session layer |
| Handoff lag gate | Block handoff if standby lag > `market.matching.ha.handoff-max-lag-sequences` | A lagging standby that acquires the lease will produce a burst of event catching-up that could cause SPSC overflow; bounding lag before handoff prevents this |
| TRIGGERED_PENDING idempotency mechanism | `OrderManager` checks `orderId` against a terminal-states set; a stop order that has already been submitted (and applied) is silently skipped on re-submission | The OrderManager already maintains complete order state; no separate dedup table is required; the check is O(1) |
| Standby replay failure | FATAL + process exit; primary continues uninterrupted | A standby that cannot replay the sequencer log correctly is indistinguishable from a corrupt standby; it must not acquire the lease; the operator deploys a fresh standby from the latest snapshot |
| Sequencer failover replay gap | Matching layer primary and standby continue tailing from last confirmed position; commands accumulate in the log during the sequencer gap | The sequencer log is Chronicle Queue (append-only, memory-mapped); the matching layer's `SequencerLogTransport` tailer simply blocks on `poll()` until new entries appear; no special handling required |
| Split-brain detection at application level | `EtcdLeaseManager.isHeld()` is called before every SPSC write; if it returns false (lease lost due to missed heartbeat), the primary stops producing events | etcd revokes the lease if the heartbeat thread misses two consecutive keep-alives within TTL; `isHeld()` reflects this within one heartbeat interval; the gap between heartbeat miss and detection is bounded by `heartbeat-interval-seconds` |

## Implementation Approach

### Lease Lifecycle

`EtcdLeaseManager` manages three concurrent activities on separate threads:

1. **Heartbeat thread** — calls `LeaseKeepAlive` every `heartbeat-interval-seconds`. On failure (etcd unreachable), increments `matching.ha.heartbeat.miss.total` and logs WARN. After two consecutive misses within TTL, etcd revokes the lease automatically.
2. **Watcher thread** — watches the lease key for expiry or deletion events. Notifies the matching thread pool via a volatile flag (`leaseState`).
3. **tryAcquire loop (standby only)** — polls the lease key on a background thread at a fixed interval (default 1 s) until the lease is available. On acquisition, passes the etcd revision as the new fencing token.

The matching thread reads `isHeld()` (a volatile flag set by the watcher thread) before every SPSC write. This is a single volatile read on the hot path — no contention, no allocation.

### Standby Warmup

On process startup (standby mode):

1. `SnapshotLoader` loads the latest valid snapshot per instrument (see Feature 009 §Snapshot Design).
2. `SequencerLogReplayer` replays from the snapshot's `seqNo` position to the current log tail.
3. `InstrumentProcessor` enters steady-state tailing — processing every new log entry and applying it to the order book and stop list.
4. Events produced during replay and steady-state tailing are written to the local event log and routed to a `NullSpscSink` — no SPSC writes, no session layer traffic. The event log write ensures the standby maintains a complete replica: events for commands applied during standby operation are present in the local event log and immediately available via `EventLogRelayServer` after promotion.
5. `EtcdLeaseManager` starts polling for lease availability.
6. The standby pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints. On promotion, event routing is reconfigured to use these live connections instantly.

### Standby Lag Monitoring

The `StandbyLagMonitor` reads the sequencer's current log tail position (available via `SequencerLogTransport.tailSequenceNo()`) and the standby's last-applied sequence number every second. Lag is computed as `tailSeqNo - lastAppliedSeqNo` and recorded as `matching.ha.standby.lag.sequences`. If lag exceeds `market.matching.ha.standby-lag-alert-threshold`, a WARN is emitted via the async logger and `matching.ha.standby.lag.alert.total` is incremented.

### Planned Handoff

Triggered by the operator via the admin API (see Feature 021). Protocol:

1. Admin API checks `matching.ha.standby.lag.sequences` against `market.matching.ha.handoff-max-lag-sequences`. Rejects the handoff request if exceeded.
2. Primary processes all commands up to the current sequencer log tail, fully resolving any `TRIGGERED_PENDING` stops (submitting synthetic commands as needed).
3. Primary verifies no `TRIGGERED_PENDING` stops remain.
4. Primary calls `EtcdLeaseManager.release(fencingToken)`. etcd revokes the lease immediately.
5. Standby's watcher thread sees the lease become available; `tryAcquire()` succeeds and returns a new fencing token (etcd revision +1).
6. Standby's matching thread reconfigures event routing from `NullSpscSink` to the pre-established SPSC queues. Event log writes continue unchanged — no routing change is needed for the event log path.
7. Standby submits any remaining `TRIGGERED_PENDING` stops (idempotent; see below).
8. Standby begins producing events from its current log position (which is within `handoff-max-lag-sequences` of the primary's last position).
9. Old primary exits. Operator deploys updated binary as new standby.

### Unplanned Failover

1. Primary crashes. etcd detects missed heartbeats and revokes the lease after TTL seconds.
2. Standby's watcher thread sees lease expiry; `tryAcquire()` succeeds.
3. Standby submits any `TRIGGERED_PENDING` stops.
4. Standby starts producing events from its current log position.
5. During the TTL window, the sequencer continues appending. New commands accumulate. The standby applies them after promotion as it catches up to the live tail.

### TRIGGERED_PENDING Stop Idempotency

When a stop order's trigger condition fires, `StopList.checkTriggers()` returns the triggered stop entries. `InstrumentProcessor` marks each one as `TRIGGERED_PENDING` and submits a synthetic `MatchingCommand` (type=Market or type=Limit based on the original stop order type).

If the crashed primary had already submitted the synthetic command before crashing, the command is already in the sequencer log with a sequence number. On standby promotion:

- The standby's `SequencerLogReplayer` has already applied this command (it tailed the full log).
- `OrderManager` has already transitioned the order out of `TRIGGERED_PENDING`.
- When the standby checks for `TRIGGERED_PENDING` stops on promotion, the `StopList` entry is gone; no synthetic command is submitted.

If the crashed primary had **not** submitted the synthetic command before crashing:

- The `StopList` entry remains in `TRIGGERED_PENDING` in the standby's state.
- On promotion, the standby submits the synthetic command through the sequencer.
- `OrderManager` applies it normally.

No seqNo comparison or external dedup table is required; the `StopList` and `OrderManager` state is authoritative.

### Standby Replay Failure

If `SequencerLogReplayer` encounters an irrecoverable error (corrupt entry, Chronicle Queue read exception, `InstrumentProcessor` invariant violation), the standby:

1. Logs `FATAL` with the shard, sequence number, and exception detail.
2. Increments `matching.ha.replay.failure.total`.
3. Exits the process immediately (`System.exit(1)`).

The primary is not notified and continues operating uninterrupted. The operator deploys a new standby process; it loads the latest valid snapshot and replays from there, bypassing the corrupt region.

### Sequencer Active-Passive Failover

The sequencer has no order book state — only a monotonic counter and a Chronicle Queue log. Its failover is simpler:

1. The passive sequencer starts; reads its Chronicle Queue log to determine the tail position.
2. `SequenceNumberStore` (a durable file updated after each sequence assignment) records the last assigned sequence number N.
3. The passive sequencer resumes appending from N+1.
4. During the gap between primary crash and passive startup, commands arriving from session threads accumulate in the session layer's MPSC queue (bounded by `market.pre-trade.max-resting-orders × session-count`).
5. Once the new sequencer is running, commands flow again.

## Data Flow

```mermaid
sequenceDiagram
    participant Op as Operator
    participant ADM as Admin API
    participant PRI as Matching (primary)
    participant SBY as Matching (standby)
    participant ETC as etcd

    Op->>ADM: initiate planned handoff
    ADM->>SBY: check lag <= handoff-max-lag-sequences
    Note over PRI: resolve all TRIGGERED_PENDING stops
    PRI->>ETC: release(fencingToken)
    ETC->>SBY: lease available
    SBY->>ETC: tryAcquire() → new fencingToken
    Note over SBY: reconfigure SPSC routing NullSpscSink → SPSC queues
    Note over SBY: submit remaining TRIGGERED_PENDING (idempotent)
    Note over SBY: produce events from current log position
```

## Error Handling

| Condition | Behavior | Rationale |
|-----------|----------|-----------|
| Standby lag > handoff-max-lag-sequences at handoff time | Admin API rejects handoff request; primary continues | Prevents burst of catch-up events causing SPSC overflow immediately after promotion |
| Heartbeat miss (etcd unreachable < TTL) | WARN log; increment counter; continue heartbeat attempts | Transient etcd unreachability should not cause false failover; TTL provides the safety window |
| Heartbeat miss (> TTL) | etcd revokes lease; `isHeld()` = false; primary stops writing to SPSC queues | Standby detects expiry and acquires within one polling interval (default 1 s); bounded outage window |
| Standby replay failure (corrupted log entry) | FATAL; process exits; primary unaffected | Corrupted standby must not acquire the lease; operator deploys new standby from latest snapshot |
| Both processes believe they hold the lease (network partition) | Fencing token check rejects stale token; only the higher-token holder writes | etcd revision is monotonically increasing; the process with the lower token has a stale lease |
| TRIGGERED_PENDING stop submitted twice | Second submission applies to an already-transitioned order; `OrderManager` silently skips (no-op) | OrderManager state machine is the authority; no duplicate synthetic command enters the sequencer log |
| Sequencer failover: gap between crash and passive startup | Commands accumulate in session layer MPSC queues | MPSC queue sizing must accommodate `failover-max-seconds × peak-commands-per-second`; sized via `market.sequencer.ha.failover-buffer-seconds` |

## Configuration

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `market.lease.etcd.ttl-seconds` | integer | 10 | etcd lease TTL; governs unplanned failover detection window |
| `market.lease.etcd.heartbeat-interval-seconds` | integer | 3 | Primary heartbeat renewal interval; must be ≤ ttl-seconds / 2 |
| `market.matching.ha.standby-lag-alert-threshold` | integer | 10000 | Standby lag (sequences) above which a WARN is emitted and a counter incremented |
| `market.matching.ha.handoff-max-lag-sequences` | integer | 100 | Maximum standby lag allowed for a planned handoff to proceed |
| `market.sequencer.ha.failover-buffer-seconds` | integer | 30 | Used to size MPSC inbound queue to absorb commands during sequencer failover |

## Edge Cases

| Scenario | Handling |
|----------|---------|
| Standby starts lagging faster than log trimming allows | The two-day command log retention floor (Feature 009) is the explicit standby protection guard: it is sized to exceed the maximum expected standby recovery time. A standby that cannot catch up within two days of log history has a more fundamental problem (hardware failure, sustained network partition) and should be redeployed from the latest snapshot. |
| Primary releases lease but standby fails to acquire (etcd down) | System has no active primary; the session layer's MPSC queue fills and new commands are rejected with throttle error; matching continues draining existing queue; etcd must be restored |
| New standby deployed while failover is in progress | New standby tails the same log; it does not acquire the lease while the promoted standby holds it; two standbys can co-exist (only one holds the lease) |
| Stop order triggers exactly at handoff sequence N | Primary resolves TRIGGERED_PENDING before releasing; the synthetic command is in the log; standby applies it on catchup; no race |
| Planned handoff during high-throughput burst | Handoff is blocked if lag > `handoff-max-lag-sequences`; operator waits for market activity to subside or increases the threshold |

## RTO Breakdown

The end-to-end recovery time objective (RTO) for unplanned failover is the sum of the following sequential steps:

| Step | Component | Typical duration | Bound |
|------|-----------|-----------------|-------|
| etcd lease TTL expiry detection | `EtcdLeaseManager` on standby | ≤ `ttl-seconds` (default 10 s) | Configurable; lower TTL reduces RTO at cost of false-failover risk |
| Standby lease acquisition polling | `tryAcquire` loop | ≤ 1 s | Configurable polling interval |
| `TRIGGERED_PENDING` stop submission | `OrderManager` | < 1 ms per stop × active stops | Bounded by `max-resting-orders` |
| Standby begins producing events | Lease acquired → SPSC routing active | < 1 ms | Negligible |
| Session layer detects primary loss | TCP disconnect or SPSC idle | ≤ session TCP keepalive timeout | Infrastructure-dependent |
| Session layer event log catch-up | `ExecutionReportBuilder` replays fills from watermark | Proportional to fills during outage | Bounded by outage duration × fill rate |
| FIX client reconnect + sequence resync | QuickFIX/J `ResendRequest` / `SequenceReset` | 1–5 s per client | Client-dependent |

**Typical unplanned failover RTO:** `ttl-seconds + 1 s acquisition + < 1 s routing` ≈ **12 seconds** with default configuration. Client-visible recovery (FIX reconnect) adds 1–5 seconds per client.

**`market.persistence.matching-recovery-timeout-seconds`** governs only the matching-layer cold-start phases (snapshot load + RECOVERY_FENCE check + command log replay) — not the lease-based failover path (which is bounded by the etcd `ttl-seconds`). Configure this to bound the cold-start recovery window and page the operator if replay is unexpectedly slow (e.g., disk degradation). Session-layer recovery is independently bounded by `market.session.recovery-timeout-seconds`; RFQ engine recovery by `market.rfq.recovery-timeout-seconds` once RQ-10 (#310) builds it (until then start-up refuses the key, T-0304). (`market.persistence.recovery-timeout-seconds` is a deprecated alias.)

## Open Questions

None
